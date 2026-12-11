#!/usr/bin/env python3
"""Choose and download Ubuntu arm64 packages for the linuxArm64 cross build.

snapshot.ubuntu.com intermittently returns 404/500/502/503 for indexes and
debs that exist (Launchpad bug 2173074). A failed pocket is not an empty
pocket: the Nov 25 nightly skipped resolute-updates after one 503, decided a
current snapshot was older than the host, and then aborted on an unretriable
503 while downloading a deb. The Nov 30 nightly discarded every guessed
timestamp because resolute/main 503'd and gcc-16-base looked absent.

This module retries those statuses, refuses to classify an incomplete index,
and asks for an hour-aligned snapshot id. If no snapshot index can be read
completely, it falls back to ports.ubuntu.com. Deb downloads retry 5xx for
longer than indexes. A snapshot deb that still fails is fetched from the
same pool path on ports.ubuntu.com, then from Launchpad's primary archive
by filename, and the rest of that unpack stays on the mirror that worked.
The caller still unpacks instead of downgrading the host when apt would.
"""

from __future__ import annotations

import gzip
import http.server
import os
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone

USER_AGENT = "klardrop-arm64-cross-deps"
# 404 is included because snapshot backends intermittently 404 indexes that
# exist; only a 404 that survives the retries means the pocket is unpublished.
RETRY_STATUS = {404, 408, 429, 500, 502, 503, 504}
# Statuses that mean the front end is unhealthy, not that the file is absent.
# A 404 that survives the retries stays a miss and is not fetched elsewhere.
SERVER_STATUS = {408, 429, 500, 502, 503, 504}
RETRY_DELAYS = (2, 4, 8)
# The Dec 10 nightly still got HTTP 503 for libssl-dev on the fourth try
# (backoff 2s, 4s, 8s). Debs wait through five retries before leaving
# snapshot.ubuntu.com. One file pays this; the rest follow the mirror that
# answered.
DEB_RETRY_DELAYS = (3, 6, 12, 24, 48)
FALLBACK_RETRY_DELAYS = (2, 5, 10)
TIMEOUT_SECONDS = 60
PORTS_BASE = "https://ports.ubuntu.com/ubuntu-ports"
# archive.ubuntu.com does not publish arm64. Launchpad's primary archive
# stores both architectures under +files/<deb name>.
LAUNCHPAD_FILES = "https://launchpad.net/ubuntu/+archive/primary/+files"
# Hours before the current UTC hour. The id is stable for the whole hour and
# is not a unique-to-the-second URL (those were the Nov 30 candidates).
SNAPSHOT_LAGS_HOURS = (1, 6, 24, 72)


class IndexIncomplete(Exception):
    """A pocket or deb failed after retries. An incomplete index is not classified."""

    def __init__(self, message: str, *, code: int | None = None, server: bool = False) -> None:
        super().__init__(message)
        self.code = code
        # True when the failure is a 5xx/429/timeout rather than a settled 404.
        self.server = server


def snapshot_ids(now: datetime) -> list[str]:
    hour = now.astimezone(timezone.utc).replace(minute=0, second=0, microsecond=0)
    return [
        (hour - timedelta(hours=hours)).strftime("%Y%m%dT%H%M%SZ")
        for hours in SNAPSHOT_LAGS_HOURS
    ]


def version_cmp(left: str, op: str, right: str) -> bool:
    return (
        subprocess.run(
            ["dpkg", "--compare-versions", left, op, right],
            check=False,
        ).returncode
        == 0
    )


def installed_version(pkg: str) -> str | None:
    result = subprocess.run(
        ["dpkg-query", "-W", "-f", "${Version}", pkg],
        capture_output=True,
        text=True,
        check=False,
    )
    version = result.stdout.strip()
    if result.returncode != 0 or not version:
        return None
    return version


def _fetch(
    url: str,
    *,
    delays: tuple[float, ...],
    allow_missing: bool,
    decode_gzip: bool,
) -> bytes | str | None:
    attempts = len(delays) + 1
    last = "unknown error"
    last_code: int | None = None
    for attempt in range(1, attempts + 1):
        request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        try:
            with urllib.request.urlopen(request, timeout=TIMEOUT_SECONDS) as response:
                raw = response.read()
            if not decode_gzip:
                return raw
            return gzip.decompress(raw).decode("utf-8", "replace")
        except urllib.error.HTTPError as exc:
            last_code = exc.code
            last = f"HTTP {exc.code} {exc.reason}"
            retryable = exc.code in RETRY_STATUS
        except Exception as exc:
            last_code = None
            last = f"{type(exc).__name__}: {exc}"
            retryable = True
        if not retryable or attempt == attempts:
            break
        print(
            f"note: {url} ({last}); retry {attempt}/{attempts - 1}",
            file=sys.stderr,
        )
        time.sleep(delays[attempt - 1])
    if allow_missing and last_code == 404:
        print(f"note: {url} (404 after retries, not published)", file=sys.stderr)
        return None
    server = last_code is None or last_code in SERVER_STATUS
    raise IndexIncomplete(f"{url} ({last})", code=last_code, server=server)


def fetch_packages(url: str, *, delays: tuple[float, ...] = RETRY_DELAYS) -> str | None:
    """Package index text, None when the pocket is unpublished, or raises."""
    payload = _fetch(url, delays=delays, allow_missing=True, decode_gzip=True)
    if payload is None:
        return None
    if not isinstance(payload, str):
        raise IndexIncomplete(f"{url} (not text)")
    return payload


def download_file(url: str, dest: str, *, delays: tuple[float, ...] = RETRY_DELAYS) -> None:
    payload = _fetch(url, delays=delays, allow_missing=False, decode_gzip=False)
    if not isinstance(payload, bytes) or not payload:
        raise IndexIncomplete(f"{url} (empty body)")
    with open(dest, "wb") as handle:
        handle.write(payload)


def parse_packages(payload: str) -> list[dict[str, str]]:
    records: list[dict[str, str]] = []
    record: dict[str, str] = {}
    last_key: str | None = None

    def store() -> None:
        if record.get("Package") and record.get("Version"):
            records.append(dict(record))

    for line in payload.splitlines():
        if line == "":
            store()
            record = {}
            last_key = None
            continue
        if line[:1].isspace():
            if last_key is not None and line.strip():
                record[last_key] = record.get(last_key, "") + " " + line.strip()
            continue
        if ":" not in line:
            continue
        key, value = line.split(":", 1)
        last_key = key
        record[key] = value.strip()
    store()
    return records


def load_records(
    base: str,
    codename: str,
    *,
    fetch=fetch_packages,
    delays: tuple[float, ...] = RETRY_DELAYS,
) -> dict[str, dict[str, str]]:
    """Highest-version arm64 record per package. Raises if any pocket fails."""
    index: dict[str, dict[str, str]] = {}
    pockets = (codename, f"{codename}-updates", f"{codename}-security")
    for pocket in pockets:
        for component in ("main", "universe"):
            url = f"{base}/dists/{pocket}/{component}/binary-arm64/Packages.gz"
            if fetch is fetch_packages:
                payload = fetch_packages(url, delays=delays)
            else:
                payload = fetch(url)
            if not payload:
                continue
            for record in parse_packages(payload):
                name = record["Package"]
                version = record["Version"]
                previous = index.get(name)
                if previous is None or version_cmp(version, "gt", previous["Version"]):
                    index[name] = record
    if not index:
        raise IndexIncomplete(f"{base} published no arm64 packages")
    return index


def classify(versions: dict[str, str], installed: dict[str, str]) -> str:
    """'ge' / 'eq' when arm64 is installable, 'older', or 'missing'."""
    if not installed:
        return "eq"
    any_newer = False
    for pkg, have in installed.items():
        arm = versions.get(pkg)
        if arm is None:
            print(f"archive missing {pkg}", file=sys.stderr)
            return "missing"
        if version_cmp(arm, "lt", have):
            print(f"{pkg}: arm64 {arm} < installed {have}", file=sys.stderr)
            return "older"
        if version_cmp(arm, "gt", have):
            any_newer = True
            print(f"{pkg}: arm64 {arm} > installed {have}", file=sys.stderr)
        else:
            print(f"{pkg}: arm64 {arm} == installed", file=sys.stderr)
    return "ge" if any_newer else "eq"


def choose_source(
    codename: str,
    packages: list[str],
    *,
    now: datetime | None = None,
    fetch=fetch_packages,
    delays: tuple[float, ...] = RETRY_DELAYS,
    installed_fn=installed_version,
) -> tuple[str, int] | None:
    """('snapshot <id>' | 'ports', 0 | 2), or None when nothing is readable.

    Exit-style 0 means the arm64 versions are >= installed (safe to apt-install).
    2 means the newest readable archive is older (unpack, do not downgrade).
    """
    installed: dict[str, str] = {}
    for pkg in packages:
        version = installed_fn(pkg)
        if version is not None:
            installed[pkg] = version
            print(f"installed {pkg} {version}", file=sys.stderr)

    older_snapshot: str | None = None
    for snapshot in snapshot_ids(now or datetime.now(timezone.utc)):
        base = f"https://snapshot.ubuntu.com/ubuntu/{snapshot}"
        print(f"checking snapshot {snapshot}", file=sys.stderr)
        try:
            records = load_records(base, codename, fetch=fetch, delays=delays)
        except IndexIncomplete as exc:
            print(f"snapshot {snapshot} incomplete: {exc}", file=sys.stderr)
            continue
        versions = {name: record["Version"] for name, record in records.items()}
        kind = classify(versions, installed)
        if kind == "missing":
            continue
        if kind == "older":
            # An earlier hour cannot be newer. ports still might be, because
            # it is the live arm64 archive rather than this timestamp.
            older_snapshot = snapshot
            break
        print(f"using snapshot {snapshot}", file=sys.stderr)
        return f"snapshot {snapshot}", 0

    print("checking ports.ubuntu.com", file=sys.stderr)
    ports_older = False
    try:
        records = load_records(PORTS_BASE, codename, fetch=fetch, delays=delays)
    except IndexIncomplete as exc:
        print(f"ports.ubuntu.com incomplete: {exc}", file=sys.stderr)
        records = None
    if records is not None:
        versions = {name: record["Version"] for name, record in records.items()}
        kind = classify(versions, installed)
        if kind in ("ge", "eq"):
            print("using ports.ubuntu.com", file=sys.stderr)
            return "ports", 0
        if kind == "older":
            ports_older = True

    if older_snapshot is not None:
        print(f"using older snapshot {older_snapshot}", file=sys.stderr)
        return f"snapshot {older_snapshot}", 2
    if ports_older:
        print("using older ports.ubuntu.com", file=sys.stderr)
        return "ports", 2
    print("no readable arm64 archive", file=sys.stderr)
    return None


def _depend_options(field: str) -> list[list[str]]:
    groups = []
    for part in field.split(","):
        options = []
        for alt in part.split("|"):
            token = alt.strip().split(" ", 1)[0]
            if token:
                options.append(token.split(":", 1)[0])
        if options:
            groups.append(options)
    return groups


def _is_ports(url: str) -> bool:
    return url.startswith(PORTS_BASE) or "ports.ubuntu.com" in url


def _is_launchpad(url: str) -> bool:
    return (
        url.startswith(LAUNCHPAD_FILES)
        or "launchpad.net" in url
        or "launchpadlibrarian.net" in url
    )


def _mirror_rank(url: str) -> int:
    """0 snapshot, 1 ports, 2 Launchpad. Higher ranks are the fallbacks."""
    if _is_ports(url):
        return 1
    if _is_launchpad(url):
        return 2
    return 0


def _mirror_label(url: str) -> str:
    if _is_ports(url):
        return "ports.ubuntu.com"
    if _is_launchpad(url):
        return "launchpad.net"
    return "snapshot.ubuntu.com"


def deb_candidates(base: str, filename: str) -> list[str]:
    """Snapshot pool URL, then the same path on ports, then Launchpad by name.

    A base that is already ports.ubuntu.com skips the snapshot URL and the
    duplicate ports URL. archive.ubuntu.com is not a candidate: it does not
    publish arm64 debs.
    """
    name = os.path.basename(filename)
    primary = f"{base.rstrip('/')}/{filename}"
    urls = [primary]
    if not _is_ports(primary):
        urls.append(f"{PORTS_BASE}/{filename}")
    launchpad = f"{LAUNCHPAD_FILES}/{name}"
    if not primary.startswith(LAUNCHPAD_FILES + "/"):
        urls.append(launchpad)
    deduped: list[str] = []
    for url in urls:
        if url not in deduped:
            deduped.append(url)
    return deduped


def acquire_deb(
    urls: list[str],
    dest: str,
    *,
    delays: tuple[float, ...] = DEB_RETRY_DELAYS,
    fallback_delays: tuple[float, ...] = FALLBACK_RETRY_DELAYS,
) -> str:
    """Download the first URL that works. Returns the URL that served the deb.

    The first URL gets the long deb backoff. A settled 404 there is fatal:
    the file is unpublished, and another host must not paper over that.
    A 5xx, 429, or transport error tries the remaining URLs. Those probes
    use the shorter fallback backoff.
    """
    if not urls:
        raise IndexIncomplete("no deb url")
    last: IndexIncomplete | None = None
    for index, url in enumerate(urls):
        try:
            download_file(url, dest, delays=delays if index == 0 else fallback_delays)
            return url
        except IndexIncomplete as exc:
            last = exc
            if index == 0 and not exc.server:
                raise
            if index + 1 < len(urls):
                print(
                    f"note: {url} failed ({exc}); trying {urls[index + 1]}",
                    file=sys.stderr,
                )
    if last is None:
        raise IndexIncomplete("no deb url")
    raise last


def unpack_debs(
    codename: str,
    base: str,
    root: str,
    wanted: list[str],
    *,
    fetch=fetch_packages,
    delays: tuple[float, ...] = RETRY_DELAYS,
    deb_delays: tuple[float, ...] = DEB_RETRY_DELAYS,
    fallback_delays: tuple[float, ...] = FALLBACK_RETRY_DELAYS,
) -> None:
    records = load_records(base, codename, fetch=fetch, delays=delays)
    selected: list[dict[str, str]] = []
    seen: set[str] = set()

    def walk(name: str) -> None:
        if name in seen:
            return
        record = records.get(name)
        if record is None:
            print(f"unresolved arm64 dependency {name}", file=sys.stderr)
            return
        seen.add(name)
        selected.append(record)
        for options in _depend_options(record.get("Depends", "")):
            for option in options:
                if option in records:
                    walk(option)
                    break

    for name in wanted:
        walk(name.split(":", 1)[0])

    os.makedirs(root, exist_ok=True)
    extracted = 0
    # Once snapshot.ubuntu.com 5xxs a deb, keep fetching the rest from the
    # mirror that answered. The next file does not pay the long backoff again.
    mirror_floor = 0
    for record in selected:
        filename = record.get("Filename", "")
        if not filename.endswith("_arm64.deb"):
            continue
        dest = os.path.join(root, os.path.basename(filename))
        candidates = [
            url for url in deb_candidates(base, filename) if _mirror_rank(url) >= mirror_floor
        ]
        print(f"fetch {candidates[0]}", file=sys.stderr)
        got = acquire_deb(
            candidates,
            dest,
            delays=deb_delays,
            fallback_delays=fallback_delays,
        )
        rank = _mirror_rank(got)
        if rank > mirror_floor:
            mirror_floor = rank
            print(
                f"note: remaining debs will be fetched from {_mirror_label(got)}",
                file=sys.stderr,
            )
        subprocess.run(["dpkg-deb", "-x", dest, root], check=True)
        extracted += 1
    print(f"unpacked {extracted} arm64 packages", file=sys.stderr)


def _packages_text(*packages: tuple[str, str]) -> str:
    blocks = []
    for name, version in packages:
        blocks.append(
            f"Package: {name}\nVersion: {version}\n"
            f"Filename: pool/main/x/{name}_{version}_arm64.deb\n"
        )
    return "\n".join(blocks) + "\n"


def _assert(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit(f"self-test failed: {message}")


def _self_test_fetch_retries() -> None:
    """A 503 and a transient 404 are retried; a lasting 404 is an empty pocket."""

    class Handler(http.server.BaseHTTPRequestHandler):
        paths: dict[str, list[int]] = {}

        def do_GET(self) -> None:  # noqa: N802
            plan = self.paths.get(self.path, [200])
            code = plan.pop(0) if plan else 200
            if code != 200:
                self.send_response(code)
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.end_headers()
                self.close_connection = True
                return
            body = gzip.compress(b"Package: libc6\nVersion: 2.43-0\n\n")
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)
            self.close_connection = True

        def log_message(self, fmt: str, *args: object) -> None:
            return

    Handler.paths = {
        "/retry503": [503, 503, 200],
        "/retry404": [404, 200],
        "/missing": [404, 404, 404, 404],
        "/hard500": [500, 500, 500, 500],
    }
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    port = server.server_address[1]
    delays = (0, 0, 0)
    try:
        text = fetch_packages(f"http://127.0.0.1:{port}/retry503", delays=delays)
        _assert(text is not None and "Version: 2.43-0" in text, "503 was not retried")
        _assert(Handler.paths["/retry503"] == [], "503 retry stopped early")
        text = fetch_packages(f"http://127.0.0.1:{port}/retry404", delays=delays)
        _assert(text is not None and "libc6" in text, "transient 404 was not retried")
        missing = fetch_packages(f"http://127.0.0.1:{port}/missing", delays=delays)
        _assert(missing is None, "lasting 404 should be an unpublished pocket")
        try:
            fetch_packages(f"http://127.0.0.1:{port}/hard500", delays=delays)
        except IndexIncomplete:
            pass
        else:
            raise SystemExit("self-test failed: lasting 500 should be incomplete")
    finally:
        server.shutdown()


def _self_test_choose() -> None:
    moment = datetime(2026, 11, 30, 7, 10, 57, tzinfo=timezone.utc)
    ids = snapshot_ids(moment)
    _assert(
        ids == ["20261130T060000Z", "20261130T010000Z", "20261129T070000Z", "20261127T070000Z"],
        f"snapshot ids {ids}",
    )
    installed = {"libsystemd0": "259.9-0ubuntu0.1"}

    def installed_fn(pkg: str) -> str | None:
        return installed.get(pkg)

    # Nov 30 shape: snapshot pockets keep failing, so the partial index that
    # would have looked "missing gcc-16-base" is never classified. ports is.
    def fetch_snapshot_down(url: str) -> str:
        if "snapshot.ubuntu.com" in url:
            raise IndexIncomplete(f"{url} (HTTP 503 Service Unavailable)")
        if "ports.ubuntu.com" in url:
            return _packages_text(("libsystemd0", "259.9-0ubuntu0.1"))
        raise AssertionError(url)

    chosen = choose_source(
        "resolute",
        ["libsystemd0"],
        now=moment,
        fetch=fetch_snapshot_down,
        installed_fn=installed_fn,
    )
    _assert(chosen == ("ports", 0), f"snapshot outage should use ports, got {chosen}")

    # Nov 25 shape: resolute-updates 503s. The other pockets still serve the
    # older libsystemd0. That snapshot must not be classified as older.
    def fetch_updates_down(url: str) -> str:
        if "snapshot.ubuntu.com" in url and "/resolute-updates/" in url:
            raise IndexIncomplete(f"{url} (HTTP 503 Service Unavailable)")
        if "snapshot.ubuntu.com" in url:
            return _packages_text(("libsystemd0", "259.5-0ubuntu3.4"))
        if "ports.ubuntu.com" in url:
            return _packages_text(("libsystemd0", "259.9-0ubuntu0.1"))
        raise AssertionError(url)

    chosen = choose_source(
        "resolute",
        ["libsystemd0"],
        now=moment,
        fetch=fetch_updates_down,
        installed_fn=installed_fn,
    )
    _assert(
        chosen == ("ports", 0),
        f"incomplete snapshot must not win as older, got {chosen}",
    )

    seen: list[str] = []

    def fetch_first_snapshot(url: str) -> str:
        seen.append(url)
        if "20261130T060000Z" in url:
            return _packages_text(("libsystemd0", "259.9-0ubuntu0.1"))
        raise AssertionError(url)

    chosen = choose_source(
        "resolute",
        ["libsystemd0"],
        now=moment,
        fetch=fetch_first_snapshot,
        installed_fn=installed_fn,
    )
    _assert(chosen == ("snapshot 20261130T060000Z", 0), f"fresh snapshot, got {chosen}")
    _assert(len(seen) == 6, f"expected 6 pocket reads, got {len(seen)}")
    _assert(all("ports.ubuntu.com" not in url for url in seen), "ports was fetched unnecessarily")

    def fetch_ports_newer(url: str) -> str:
        if "snapshot.ubuntu.com" in url:
            return _packages_text(("libsystemd0", "259.5-0ubuntu3.4"))
        return _packages_text(("libsystemd0", "259.9-0ubuntu0.1"))

    chosen = choose_source(
        "resolute",
        ["libsystemd0"],
        now=moment,
        fetch=fetch_ports_newer,
        installed_fn=installed_fn,
    )
    _assert(chosen == ("ports", 0), f"current ports should apt-install, got {chosen}")

    def fetch_both_older(url: str) -> str:
        if "20261130T060000Z" in url:
            return _packages_text(("libsystemd0", "259.5-0ubuntu3.4"))
        if "ports.ubuntu.com" in url:
            return _packages_text(("libsystemd0", "259.5-0ubuntu3.4"))
        raise AssertionError(url)

    chosen = choose_source(
        "resolute",
        ["libsystemd0"],
        now=moment,
        fetch=fetch_both_older,
        installed_fn=installed_fn,
    )
    _assert(
        chosen == ("snapshot 20261130T060000Z", 2),
        f"older snapshot should be unpacked, got {chosen}",
    )

    def fetch_nothing(url: str) -> str:
        raise IndexIncomplete(url)

    chosen = choose_source(
        "resolute",
        ["libsystemd0"],
        now=moment,
        fetch=fetch_nothing,
        installed_fn=installed_fn,
    )
    _assert(chosen is None, f"total outage should fail, got {chosen}")


def _deb_bytes(name: str) -> bytes:
    """A minimal arm64 deb whose data member contains usr/lib/.../<name>."""
    import shutil
    import tempfile

    work = tempfile.mkdtemp()
    dest = tempfile.NamedTemporaryFile(suffix=".deb", delete=False)
    dest.close()
    try:
        os.makedirs(os.path.join(work, "DEBIAN"))
        lib = os.path.join(work, "usr/lib/aarch64-linux-gnu")
        os.makedirs(lib)
        with open(os.path.join(work, "DEBIAN/control"), "w", encoding="utf-8") as handle:
            handle.write(
                f"Package: {name}\nVersion: 1\nArchitecture: arm64\n"
                "Maintainer: klardrop-test\nDescription: test\n"
            )
        with open(os.path.join(lib, name), "w", encoding="utf-8") as handle:
            handle.write(name)
        subprocess.run(
            ["dpkg-deb", "--build", work, dest.name],
            check=True,
            capture_output=True,
        )
        with open(dest.name, "rb") as handle:
            return handle.read()
    finally:
        shutil.rmtree(work)
        os.unlink(dest.name)


def _self_test_deb_urls() -> None:
    filename = "pool/main/o/openssl/libssl-dev_3.5.5-1ubuntu3.8_arm64.deb"
    base = "https://snapshot.ubuntu.com/ubuntu/20261210T120000Z"
    urls = deb_candidates(base, filename)
    _assert(
        urls
        == [
            f"{base}/{filename}",
            f"{PORTS_BASE}/{filename}",
            f"{LAUNCHPAD_FILES}/libssl-dev_3.5.5-1ubuntu3.8_arm64.deb",
        ],
        f"deb urls {urls}",
    )
    ports_urls = deb_candidates(PORTS_BASE, filename)
    _assert(ports_urls[0] == f"{PORTS_BASE}/{filename}", f"ports primary {ports_urls}")
    _assert(
        all("snapshot.ubuntu.com" not in url for url in ports_urls),
        "ports chain must not go back to snapshot",
    )
    _assert(ports_urls[-1] == f"{LAUNCHPAD_FILES}/libssl-dev_3.5.5-1ubuntu3.8_arm64.deb", "launchpad")
    _assert(len(DEB_RETRY_DELAYS) >= 5, f"deb retries {DEB_RETRY_DELAYS}")
    _assert(DEB_RETRY_DELAYS[-1] >= 30, f"deb backoff too short {DEB_RETRY_DELAYS}")
    _assert(sum(DEB_RETRY_DELAYS) > sum(RETRY_DELAYS) * 2, "deb backoff should outlast index retries")


def _self_test_deb_fallback() -> None:
    """Snapshot 5xx falls back to ports and the rest of the set follows.

    A settled 404 does not. When ports also 5xxs, Launchpad is next.
    """
    global PORTS_BASE, LAUNCHPAD_FILES
    import shutil
    import tempfile

    liba = _deb_bytes("liba")
    libb = _deb_bytes("libb")
    libc = _deb_bytes("libc")

    class Handler(http.server.BaseHTTPRequestHandler):
        routes: dict[str, list[object]] = {}
        seen: list[str] = []

        def do_GET(self) -> None:  # noqa: N802
            path = self.path.split("?", 1)[0]
            Handler.seen.append(path)
            plan = Handler.routes.get(path, [])
            item: object = plan.pop(0) if plan else 503
            if isinstance(item, int):
                self.send_response(item)
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.end_headers()
                self.close_connection = True
                return
            if not isinstance(item, bytes):
                raise AssertionError(type(item))
            self.send_response(200)
            self.send_header("Content-Length", str(len(item)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(item)
            self.close_connection = True

        def log_message(self, fmt: str, *args: object) -> None:
            return

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    port = server.server_address[1]
    root = f"http://127.0.0.1:{port}"
    snap = f"{root}/snapshot.ubuntu.com/ubuntu/20261210T120000Z"
    old_ports = PORTS_BASE
    old_launchpad = LAUNCHPAD_FILES
    # Point the module's mirror bases at this server for the duration.
    PORTS_BASE = f"{root}/ubuntu-ports"
    LAUNCHPAD_FILES = f"{root}/launchpad"
    fast = (0, 0, 0, 0, 0)
    short = (0, 0, 0)
    try:
        snap_a = "/snapshot.ubuntu.com/ubuntu/20261210T120000Z/pool/main/a/liba/liba_1_arm64.deb"
        ports_a = "/ubuntu-ports/pool/main/a/liba/liba_1_arm64.deb"
        snap_b = "/snapshot.ubuntu.com/ubuntu/20261210T120000Z/pool/main/b/libb/libb_1_arm64.deb"
        ports_b = "/ubuntu-ports/pool/main/b/libb/libb_1_arm64.deb"
        Handler.routes = {
            snap_a: [503] * 6,
            ports_a: [liba],
            snap_b: [503],
            ports_b: [libb],
        }
        Handler.seen = []
        index = (
            "Package: liba\nVersion: 1\nFilename: pool/main/a/liba/liba_1_arm64.deb\n\n"
            "Package: libb\nVersion: 1\nFilename: pool/main/b/libb/libb_1_arm64.deb\n\n"
        )

        def fetch(url: str) -> str:
            if url.endswith("/resolute/main/binary-arm64/Packages.gz"):
                return index
            return ""

        out = tempfile.mkdtemp()
        try:
            unpack_debs(
                "resolute",
                snap,
                out,
                ["liba", "libb"],
                fetch=fetch,
                delays=short,
                deb_delays=fast,
                fallback_delays=short,
            )
            with open(os.path.join(out, "usr/lib/aarch64-linux-gnu/liba"), encoding="utf-8") as handle:
                _assert(handle.read() == "liba", "liba was not unpacked from the ports deb")
            with open(os.path.join(out, "usr/lib/aarch64-linux-gnu/libb"), encoding="utf-8") as handle:
                _assert(handle.read() == "libb", "libb was not unpacked after the mirror switch")
        finally:
            shutil.rmtree(out)
        _assert(Handler.seen.count(snap_a) == 6, f"snapshot retries {Handler.seen}")
        _assert(Handler.seen.count(ports_a) == 1, f"ports fallback {Handler.seen}")
        _assert(snap_b not in Handler.seen, f"second deb still hit snapshot {Handler.seen}")
        _assert(Handler.seen.count(ports_b) == 1, f"second deb skipped ports {Handler.seen}")

        # Settled 404: do not ask ports for a file the snapshot says is absent.
        missing = "/snapshot.ubuntu.com/ubuntu/20261210T120000Z/pool/main/a/liba/missing_1_arm64.deb"
        Handler.routes = {missing: [404, 404, 404, 404], ports_a: [liba]}
        Handler.seen = []
        missing_dir = tempfile.mkdtemp()
        try:
            try:
                acquire_deb(
                    [
                        f"{snap}/pool/main/a/liba/missing_1_arm64.deb",
                        f"{root}/ubuntu-ports/pool/main/a/liba/liba_1_arm64.deb",
                    ],
                    os.path.join(missing_dir, "missing.deb"),
                    delays=(0, 0, 0),
                    fallback_delays=short,
                )
            except IndexIncomplete as exc:
                _assert(exc.code == 404, f"404 code {exc.code}")
                _assert(exc.server is False, "404 must not be a server failure")
            else:
                raise SystemExit("self-test failed: settled 404 should not fall back")
        finally:
            shutil.rmtree(missing_dir)
        _assert(ports_a not in Handler.seen, f"404 consulted ports {Handler.seen}")

        # Ports 5xx as well: Launchpad serves the deb, and the next file skips both.
        snap_c = "/snapshot.ubuntu.com/ubuntu/20261210T120000Z/pool/main/c/libc/libc_1_arm64.deb"
        ports_c = "/ubuntu-ports/pool/main/c/libc/libc_1_arm64.deb"
        lp_c = "/launchpad/libc_1_arm64.deb"
        snap_d = "/snapshot.ubuntu.com/ubuntu/20261210T120000Z/pool/main/d/libd/libd_1_arm64.deb"
        ports_d = "/ubuntu-ports/pool/main/d/libd/libd_1_arm64.deb"
        lp_d = "/launchpad/libd_1_arm64.deb"
        libd = _deb_bytes("libd")
        Handler.routes = {
            snap_c: [500] * 6,
            ports_c: [502, 502, 502, 502],
            lp_c: [libc],
            snap_d: [500],
            ports_d: [500],
            lp_d: [libd],
        }
        Handler.seen = []
        index_cd = (
            "Package: libc\nVersion: 1\nFilename: pool/main/c/libc/libc_1_arm64.deb\n\n"
            "Package: libd\nVersion: 1\nFilename: pool/main/d/libd/libd_1_arm64.deb\n\n"
        )

        def fetch_cd(url: str) -> str:
            if url.endswith("/resolute/main/binary-arm64/Packages.gz"):
                return index_cd
            return ""

        out = tempfile.mkdtemp()
        try:
            unpack_debs(
                "resolute",
                snap,
                out,
                ["libc", "libd"],
                fetch=fetch_cd,
                delays=short,
                deb_delays=fast,
                fallback_delays=short,
            )
            with open(os.path.join(out, "usr/lib/aarch64-linux-gnu/libd"), encoding="utf-8") as handle:
                _assert(handle.read() == "libd", "libd did not come from launchpad")
        finally:
            shutil.rmtree(out)
        _assert(lp_c in Handler.seen, f"launchpad was not tried {Handler.seen}")
        _assert(snap_d not in Handler.seen and ports_d not in Handler.seen, f"launchpad switch {Handler.seen}")
        _assert(Handler.seen.count(lp_d) == 1, f"second launchpad fetch {Handler.seen}")
    finally:
        PORTS_BASE = old_ports
        LAUNCHPAD_FILES = old_launchpad
        server.shutdown()


def self_test() -> None:
    _self_test_fetch_retries()
    _self_test_choose()
    _self_test_deb_urls()
    _self_test_deb_fallback()
    print("arm64 archive self-test passed", file=sys.stderr)


def main(argv: list[str]) -> int:
    if len(argv) < 2:
        print(
            "usage: arm64_archive.py choose|unpack|self-test ...",
            file=sys.stderr,
        )
        return 2
    command = argv[1]
    if command == "self-test":
        self_test()
        return 0
    if command == "choose":
        if len(argv) < 3:
            return 2
        chosen = choose_source(argv[2], argv[3:])
        if chosen is None:
            return 1
        spec, code = chosen
        print(spec)
        return code
    if command == "unpack":
        if len(argv) < 6:
            return 2
        unpack_debs(argv[2], argv[3], argv[4], argv[5:])
        return 0
    print(f"error: unknown command {command}", file=sys.stderr)
    return 2


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv))
    except IndexIncomplete as exc:
        print(f"error: {exc}", file=sys.stderr)
        sys.exit(1)
