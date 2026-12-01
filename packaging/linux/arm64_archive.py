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
completely, it falls back to ports.ubuntu.com. The caller still unpacks
instead of downgrading the host when every readable archive is older.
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
RETRY_DELAYS = (2, 4, 8)
TIMEOUT_SECONDS = 60
PORTS_BASE = "https://ports.ubuntu.com/ubuntu-ports"
# Hours before the current UTC hour. The id is stable for the whole hour and
# is not a unique-to-the-second URL (those were the Nov 30 candidates).
SNAPSHOT_LAGS_HOURS = (1, 6, 24, 72)


class IndexIncomplete(Exception):
    """A pocket failed after retries. The index must not be classified."""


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
    raise IndexIncomplete(f"{url} ({last})")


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


def unpack_debs(
    codename: str,
    base: str,
    root: str,
    wanted: list[str],
    *,
    fetch=fetch_packages,
    delays: tuple[float, ...] = RETRY_DELAYS,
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
    for record in selected:
        filename = record.get("Filename", "")
        if not filename.endswith("_arm64.deb"):
            continue
        dest = os.path.join(root, os.path.basename(filename))
        url = f"{base}/{filename}"
        print(f"fetch {url}", file=sys.stderr)
        download_file(url, dest, delays=delays)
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


def self_test() -> None:
    _self_test_fetch_retries()
    _self_test_choose()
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
