#!/usr/bin/env python3
"""Assign an already-uploaded TestFlight build to an external beta group.

Why this exists: `xcodebuild -exportArchive ... -destination upload` only lands
the build in App Store Connect — it does not attach it to any tester group, so
it sits "Processing"/"Ready to Submit" and no external tester ever sees it.
This script waits for Apple to finish processing the just-uploaded build, then
adds it to the named external group and (if needed) submits it for Apple's
mandatory Beta App Review, which is required before external testers can
install a build for the first time on a given version.

Apple's builds list reports processingState=VALID before the beta-group
relationship endpoint will accept that build id. The assignment then returns
404 NOT_FOUND ("There is no resource of type 'builds'") for a few minutes and
succeeds on a later attempt. That 404 is retried until the processing timeout
(and for at least ten more minutes if processing used the timeout up). A 409
whose body says the build is already in the group is success, so a retry after
a lost response does not fail the job.

Same App Store Connect API auth xcodebuild already uses (the API key file);
same JWT/urllib approach as scripts/embed_devid_profiles.py.

Deps: pyjwt, cryptography. Usage:
  publish_testflight_build.py --p8 KEY.p8 --key-id KID --issuer ISS \
    --bundle-id com.carlom.Klardrop --build-number 1234 --marketing-version 1.0.1 \
    --group-name "Klardrop External Testers"
  publish_testflight_build.py --self-test
"""
import sys, time, json, argparse, urllib.request, urllib.error, urllib.parse

API = "https://api.appstoreconnect.apple.com"
# Floor on how long to keep retrying the post-VALID 404. The processing
# deadline is usually still in the future when the build flips to VALID; this
# only extends the wait when processing itself consumed the timeout.
ASSIGN_LAG_GRACE_SECONDS = 10 * 60


class AscHttpError(Exception):
    def __init__(self, method, path, code, body):
        super().__init__(f"ASC API {method} {path} -> {code}: {body}")
        self.method = method
        self.path = path
        self.code = code
        self.body = body


class AssignTimeout(Exception):
    def __init__(self, last_error):
        super().__init__(
            "timed out waiting for App Store Connect to accept this build on the beta group "
            "(the builds list showed processingState=VALID, and the group assignment kept "
            f"returning 404). Last response: {last_error}"
        )
        self.last_error = last_error


def make_token(p8_text, kid, iss):
    import jwt
    return jwt.encode(
        {"iss": iss, "iat": int(time.time()), "exp": int(time.time()) + 1200,
         "aud": "appstoreconnect-v1"},
        p8_text, algorithm="ES256", headers={"kid": kid, "typ": "JWT"})


def api(method, path, tok, body=None, retries=4, backoff=3.0, ok_statuses=(), sleep=time.sleep, opener=None):
    """Call the App Store Connect API.

    Relationship updates succeed with 204 and an empty body. 429 and 5xx are
    retried. Anything else raises AscHttpError so callers can decide whether a
    404/409 is transient.
    """
    opener = opener or urllib.request.urlopen
    data = json.dumps(body).encode() if body is not None else None
    for attempt in range(retries + 1):
        req = urllib.request.Request(API + path, data=data, method=method,
            headers={"Authorization": f"Bearer {tok}", "Content-Type": "application/json"})
        try:
            with opener(req) as response:
                raw = response.read()
                if not raw or not raw.strip():
                    return {}
                return json.loads(raw)
        except urllib.error.HTTPError as err:
            raw_err = err.read()
            err_body = raw_err.decode() if isinstance(raw_err, bytes) else raw_err
            if err.code in ok_statuses:
                print(f"ASC API {method} {path} -> {err.code} (treated as OK): {err_body}", file=sys.stderr)
                return {}
            if err.code in (429, 500, 502, 503, 504) and attempt < retries:
                wait_time = backoff * (2 ** attempt)
                print(f"ASC API {method} {path} -> {err.code}: retrying in {wait_time:.1f}s (attempt {attempt + 1}/{retries})...",
                      file=sys.stderr, flush=True)
                sleep(wait_time)
                continue
            raise AscHttpError(method, path, err.code, err_body) from err
    raise AscHttpError(method, path, 0, "exhausted retries without a response")


def must_api(method, path, tok, body=None, ok_statuses=()):
    try:
        return api(method, path, tok, body, ok_statuses=ok_statuses)
    except AscHttpError as err:
        sys.exit(str(err))


def is_build_catalog_lag(err):
    """True for the 404 Apple returns while a VALID build is not yet assignable."""
    if err.code != 404:
        return False
    body = err.body.lower()
    return (
        "no resource of type 'builds'" in body
        or 'no resource of type "builds"' in body
    )


def is_already_in_group(err):
    """True for a 409 that says this build is already linked to the group.

    Other 409s (the build cannot be added yet) stay failures. The response body
    is included in the error when it does not match.
    """
    if err.code != 409:
        return False
    body = err.body.lower()
    return any(phrase in body for phrase in (
        "already assigned",
        "already exists",
        "already been assigned",
        "is already",
        "duplicate",
    ))


def assignment_deadline(processing_deadline, now, grace_seconds):
    return max(processing_deadline, now + grace_seconds)


def assign_build_to_group(build_id, group_id, request, deadline, poll_seconds, sleep, now):
    """POST the build into the beta group, riding out Apple's catalog lag.

    `request(method, path, body)` returns a decoded body or raises AscHttpError.
    Returns "added" or "already".
    """
    path = f"/v1/builds/{build_id}/relationships/betaGroups"
    payload = {"data": [{"type": "betaGroups", "id": group_id}]}
    while True:
        try:
            request("POST", path, payload)
            return "added"
        except AscHttpError as err:
            if is_already_in_group(err):
                return "already"
            if not is_build_catalog_lag(err) or now() >= deadline:
                if is_build_catalog_lag(err):
                    raise AssignTimeout(err) from err
                raise
        print(
            f"build {build_id} is VALID, but adding it to the beta group returned 404 "
            "(App Store Connect has not published the build to that API yet); retrying",
            flush=True,
        )
        sleep(poll_seconds)


def find_app_id(bundle_id, tok):
    apps = must_api("GET", f"/v1/apps?filter[bundleId]={urllib.parse.quote(bundle_id)}&limit=1", tok)["data"]
    if not apps:
        sys.exit(f"no app registered for bundle id {bundle_id}")
    return apps[0]["id"]


def wait_for_build(app_id, build_number, marketing_version, platform, tok, deadline, timeout_minutes, poll_seconds):
    path = ("/v1/builds?filter[app]=" + app_id
            + "&filter[version]=" + urllib.parse.quote(build_number)
            + "&filter[preReleaseVersion.version]=" + urllib.parse.quote(marketing_version)
            # iOS and macOS share the bundle id (universal purchase) and the build number, so
            # without the platform the iOS run could pick up the macOS build or vice versa.
            + "&filter[preReleaseVersion.platform]=" + platform
            + "&limit=1")
    while True:
        found = must_api("GET", path, tok)["data"]
        if found:
            state = found[0]["attributes"]["processingState"]
            print(f"build {marketing_version} ({build_number}) processingState={state}", flush=True)
            if state == "VALID":
                return found[0]["id"]
            if state in ("FAILED", "INVALID"):
                sys.exit(f"build {marketing_version} ({build_number}) finished processing as {state} — cannot publish")
        else:
            print(f"build {marketing_version} ({build_number}) not visible in App Store Connect yet", flush=True)
        if time.time() >= deadline:
            sys.exit(f"timed out after {timeout_minutes}m waiting for build {marketing_version} ({build_number}) to finish processing")
        time.sleep(poll_seconds)


def find_group_id(app_id, group_name, tok):
    groups = must_api("GET", f"/v1/betaGroups?filter[app]={app_id}&filter[name]={urllib.parse.quote(group_name)}&limit=1", tok)["data"]
    if not groups:
        sys.exit(f'no beta group named "{group_name}" on this app — create it once in App Store Connect '
                  "(TestFlight > External Testing) before the next nightly run")
    return groups[0]["id"]


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    if args == ["--self-test"]:
        self_test()
        return

    ap = argparse.ArgumentParser()
    ap.add_argument("--p8", required=True)
    ap.add_argument("--key-id", required=True)
    ap.add_argument("--issuer", required=True)
    ap.add_argument("--bundle-id", required=True)
    ap.add_argument("--build-number", required=True, help="CFBundleVersion of the uploaded build")
    ap.add_argument("--marketing-version", required=True, help="CFBundleShortVersionString of the uploaded build")
    ap.add_argument("--group-name", required=True)
    ap.add_argument("--platform", default="IOS", choices=("IOS", "MAC_OS"),
                    help="App Store Connect platform of the uploaded build")
    ap.add_argument("--timeout-minutes", type=int, default=45,
                     help="how long to wait for Apple to finish processing the upload and to accept the group assignment")
    ap.add_argument("--poll-seconds", type=int, default=30)
    a = ap.parse_args(args)

    with open(a.p8) as key_file:
        tok = make_token(key_file.read(), a.key_id, a.issuer)
    app_id = find_app_id(a.bundle_id, tok)
    deadline = time.time() + a.timeout_minutes * 60
    build_id = wait_for_build(app_id, a.build_number, a.marketing_version, a.platform, tok,
                               deadline, a.timeout_minutes, a.poll_seconds)
    group_id = find_group_id(app_id, a.group_name, tok)
    assign_deadline = assignment_deadline(deadline, time.time(), ASSIGN_LAG_GRACE_SECONDS)

    def request(method, path, body):
        return api(method, path, tok, body)

    try:
        outcome = assign_build_to_group(
            build_id, group_id, request, assign_deadline, a.poll_seconds, time.sleep, time.time)
    except AssignTimeout as err:
        sys.exit(str(err))
    except AscHttpError as err:
        sys.exit(str(err))
    if outcome == "already":
        print(f'build {build_id} already in beta group "{a.group_name}"', flush=True)
    else:
        print(f'build {build_id} added to beta group "{a.group_name}"', flush=True)

    # First build of a version added to an external group needs Apple's Beta App Review.
    # A prior submission for this build (e.g. Apple auto-created one on group assignment)
    # is a 409/422 here — that's not a failure, the build is already in the review pipeline.
    must_api("POST", "/v1/betaAppReviewSubmissions", tok, {
        "data": {"type": "betaAppReviewSubmissions",
                 "relationships": {"build": {"data": {"type": "builds", "id": build_id}}}}},
        ok_statuses=(409, 422))
    print(f"build {build_id} submitted for Beta App Review (or already submitted)", flush=True)


def _check(cond, message):
    if not cond:
        raise SystemExit(f"self-test failed: {message}")


def self_test():
    import io

    # The body from nightly 190, job ios, build 1.0.0 (1997).
    nightly_404 = (
        '{"errors":[{"status":"404","code":"NOT_FOUND",'
        '"title":"The specified resource does not exist",'
        '"detail":"There is no resource of type \'builds\' with id \'37ccede9-31c7-4453-8cf9-f0564c2d3263\'"}]}'
    )
    already_409 = (
        '{"errors":[{"status":"409","code":"STATE_ERROR",'
        '"detail":"Build is already assigned to this beta group."}]}'
    )
    other_409 = (
        '{"errors":[{"status":"409","code":"STATE_ERROR",'
        '"detail":"Build cannot be added until export compliance is provided."}]}'
    )

    def run_assign(responses, deadline, poll_seconds=30, start=0):
        clock = {"t": start}
        calls = []
        sleeps = []
        pending = list(responses)

        def request(method, path, body):
            calls.append((method, path, body))
            item = pending.pop(0)
            if isinstance(item, Exception):
                raise item
            return item

        def sleep(seconds):
            sleeps.append(seconds)
            clock["t"] += seconds

        outcome = assign_build_to_group(
            "37ccede9-31c7-4453-8cf9-f0564c2d3263", "group-1", request,
            deadline, poll_seconds, sleep, lambda: clock["t"])
        return outcome, calls, sleeps, clock["t"]

    lag = AscHttpError("POST", "/v1/builds/x/relationships/betaGroups", 404, nightly_404)
    _check(is_build_catalog_lag(lag), "nightly 404 should count as catalog lag")
    _check(not is_already_in_group(lag), "404 is not already-in-group")

    outcome, calls, sleeps, _ = run_assign([lag, {}], deadline=100)
    _check(outcome == "added", f"404 then success should add, got {outcome}")
    _check(len(calls) == 2, f"expected 2 posts, got {len(calls)}")
    _check(sleeps == [30], f"expected one 30s sleep, got {sleeps}")
    _check(calls[0][0] == "POST", "assignment must POST")
    _check(calls[0][1] == "/v1/builds/37ccede9-31c7-4453-8cf9-f0564c2d3263/relationships/betaGroups",
           f"unexpected path {calls[0][1]}")
    _check(calls[0][2] == {"data": [{"type": "betaGroups", "id": "group-1"}]},
           f"unexpected body {calls[0][2]}")

    # Lost-response case: the first POST landed and the retry reports the duplicate.
    already = AscHttpError("POST", "/v1/builds/x/relationships/betaGroups", 409, already_409)
    outcome, calls, sleeps, _ = run_assign([lag, already], deadline=100)
    _check(outcome == "already", f"404 then 409 should be already, got {outcome}")
    _check(sleeps == [30], f"409 should not sleep again, got {sleeps}")

    try:
        run_assign([lag, lag, lag], deadline=50, poll_seconds=30)
        raise SystemExit("self-test failed: catalog lag past the deadline should time out")
    except AssignTimeout as err:
        _check("37ccede9" in str(err), "timeout should include the build id from the 404 body")

    try:
        run_assign([lag], deadline=0)
        raise SystemExit("self-test failed: a 404 at the deadline should not sleep")
    except AssignTimeout:
        pass

    other = AscHttpError("POST", "/v1/builds/x/relationships/betaGroups", 409, other_409)
    _check(not is_already_in_group(other), "unrelated 409 must stay a failure")
    try:
        run_assign([other], deadline=100)
        raise SystemExit("self-test failed: unrelated 409 should fail immediately")
    except AscHttpError as err:
        _check(err.code == 409, f"expected 409, got {err.code}")

    forbidden = AscHttpError("POST", "/v1/x", 403, "not authorized")
    try:
        outcome, calls, sleeps, _ = run_assign([forbidden], deadline=100)
        raise SystemExit("self-test failed: 403 should fail immediately")
    except AscHttpError as err:
        _check(err.code == 403, f"expected 403, got {err.code}")

    wrong_404 = AscHttpError("POST", "/v1/x", 404, "no resource of type 'betaGroups'")
    _check(not is_build_catalog_lag(wrong_404), "a 404 about a different resource is not catalog lag")
    try:
        run_assign([wrong_404], deadline=100)
        raise SystemExit("self-test failed: non-build 404 should fail immediately")
    except AscHttpError as err:
        _check("betaGroups" in err.body, "non-lag 404 should surface its body")

    _check(assignment_deadline(100, 0, 10) == 100, "grace must not shorten a longer processing deadline")
    _check(assignment_deadline(100, 95, 10) == 105, "grace must extend a nearly exhausted processing deadline")

    class FakeResp:
        def __init__(self, body):
            self._body = body
        def read(self):
            return self._body
        def __enter__(self):
            return self
        def __exit__(self, *args):
            return False

    class FakeHTTPError(urllib.error.HTTPError):
        def __init__(self, code, body):
            super().__init__("https://api.appstoreconnect.apple.com/v1/x", code, "error", None, io.BytesIO(body.encode()))

    # 204 No Content is the documented success response for the relationship POST.
    def open_204(req):
        _check(req.get_method() == "POST", "204 test should see a POST")
        _check(req.full_url.endswith("/v1/builds/b/relationships/betaGroups"), req.full_url)
        return FakeResp(b"")
    _check(api("POST", "/v1/builds/b/relationships/betaGroups", "tok",
               {"data": [{"type": "betaGroups", "id": "g"}]}, opener=open_204) == {},
           "204 empty body should decode as {}")

    def open_404(req):
        raise FakeHTTPError(404, nightly_404)
    try:
        api("POST", "/v1/builds/b/relationships/betaGroups", "tok", {}, opener=open_404, retries=4)
        raise SystemExit("self-test failed: api() should raise the nightly 404")
    except AscHttpError as err:
        _check(is_build_catalog_lag(err), "api() should preserve the nightly 404 body")

    slept = []
    state = {"n": 0}
    def open_429_then_204(req):
        state["n"] += 1
        if state["n"] == 1:
            raise FakeHTTPError(429, "Too Many Requests")
        return FakeResp(b"")
    api("POST", "/v1/x", "tok", {}, retries=2, backoff=1.5, sleep=slept.append, opener=open_429_then_204)
    _check(slept == [1.5], f"429 should backoff once, got {slept}")
    _check(state["n"] == 2, f"429 should be retried, calls={state['n']}")

    def open_409(req):
        raise FakeHTTPError(409, already_409)
    _check(api("POST", "/v1/betaAppReviewSubmissions", "tok", {}, ok_statuses=(409, 422), opener=open_409) == {},
           "review submission should treat 409 as OK")

    print("publish_testflight_build self-test passed")


if __name__ == "__main__":
    main()
