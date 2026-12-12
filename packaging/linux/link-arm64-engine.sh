#!/usr/bin/env bash
#
# Cross-compile the linuxArm64 engine from an x64 host.
#
# Maven Central answers a burst of linuxArm64 klib downloads with HTTP 429.
# Gradle 9 retries that status only org.gradle.internal.repository.max.tentatives
# times — default 3, including the first try — with a 1s initial backoff.
# Nightly 190 printed the 429s, then a --refresh-dependencies retry died
# resolving the sqldelight plugin: the refresh throws away cached artifacts
# and asks for all of them again while the limit is still in effect.
#
# Gradle 9.9 reports a failed plugin download (429, 5xx, or a dropped
# connection) as "Plugin was not found" / "could not resolve plugin artifact"
# and drops the cause. --stacktrace does not print it:
# ArtifactRepositoriesPluginResolver.exists treats any artifact-view failure
# as "not found" and builds UnknownPluginException with no cause. Nightly 198
# failed that way. The first attempt lost io.sentry.android.gradle 6.29.0
# after the root plugins, including sqldelight, had already resolved. The
# three refresh retries then lost sqldelight. The android and linuxX64 jobs
# in that run resolved the same plugins, and both marker POMs are on Maven
# Central, so the versions are not missing. PR 719's arm64 unpack had already
# finished; Kotlin 2.5.0 and Compose 1.13 were on the last green nightly.
#
# Retry the link three more times, waiting 60s, then 120s, then 240s. A
# visible rate limit and that hidden plugin-resolution failure are retried
# without --refresh-dependencies. Any other failure is retried with it, in
# case a truncated download is what is cached.
#
# The -D flags are that job's HTTP settings. Gradle 9 reads max.tentatives;
# the older max.retries name is ignored. Timeouts are milliseconds.
#
# KLARDROP_ENGINE_GRADLE and KLARDROP_ENGINE_SLEEP override the commands so
# --self-test can run the decision without Gradle or a real sleep.

set -euo pipefail

gradle=${KLARDROP_ENGINE_GRADLE:-./gradlew}
sleep_cmd=${KLARDROP_ENGINE_SLEEP:-sleep}
# Attempts include the first try: one run, plus three backed-off retries.
max_attempts=4
backoffs=(60 120 240)
http_opts=(
  -Dorg.gradle.internal.http.connectionTimeout=120000
  -Dorg.gradle.internal.http.socketTimeout=120000
  -Dorg.gradle.internal.repository.max.tentatives=5
  -Dorg.gradle.internal.repository.initial.backoff=2000
)

is_rate_limit() {
  grep -Eiq 'status code 429|too many requests|rate limit' "$1"
}

# Gradle hides the HTTP status of a failed plugin download behind this phrase.
# Refreshing would discard plugins this attempt already resolved.
is_hidden_plugin_failure() {
  grep -Eiq 'could not resolve plugin artifact' "$1"
}

link_once() {
  local log=$1
  shift
  # tee keeps the Gradle log in the job output. The pipeline status is
  # Gradle's because pipefail is on and tee succeeds.
  set +e
  "$gradle" "${http_opts[@]}" :cli:linkReleaseExecutableLinuxArm64 ${GRADLE_VERSION_ARGS:-} "$@" 2>&1 | tee "$log"
  local status=${PIPESTATUS[0]}
  set -e
  return "$status"
}

link_with_retries() {
  local log attempt wait refresh
  log=$(mktemp)
  trap 'rm -f "$log"' RETURN
  refresh=()
  attempt=1
  while [[ "$attempt" -le "$max_attempts" ]]; do
    if link_once "$log" "${refresh[@]}"; then
      return 0
    fi
    if [[ "$attempt" -eq "$max_attempts" ]]; then
      echo "cross-compile failed after ${attempt} attempts" >&2
      return 1
    fi
    wait=${backoffs[$((attempt - 1))]}
    if is_rate_limit "$log"; then
      refresh=()
      echo "cross-compile hit a Maven Central rate limit (attempt ${attempt}/${max_attempts}); retrying in ${wait}s without --refresh-dependencies" >&2
    elif is_hidden_plugin_failure "$log"; then
      refresh=()
      echo "cross-compile could not resolve a plugin (attempt ${attempt}/${max_attempts}); Gradle hides the HTTP status, retrying in ${wait}s without --refresh-dependencies" >&2
    else
      refresh=(--refresh-dependencies)
      echo "cross-compile failed (attempt ${attempt}/${max_attempts}); retrying in ${wait}s with --refresh-dependencies" >&2
    fi
    "$sleep_cmd" "$wait"
    attempt=$((attempt + 1))
  done
}

self_test() {
  local root calls sleeps
  root=$(mktemp -d)
  calls=$root/calls
  sleeps=$root/sleeps
  trap 'rm -rf "$root"' RETURN

  cat > "$root/gradle" << 'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$CALLS"
n=$(grep -c . "$CALLS")
case "$MODE" in
  ok)
    exit 0
    ;;
  rate-then-ok)
    if [[ "$n" -lt 4 ]]; then
      echo "Received status code 429 from server: Too Many Requests" >&2
      exit 1
    fi
    exit 0
    ;;
  rate-forever)
    echo "Received status code 429 from server: Too Many Requests" >&2
    exit 1
    ;;
  plugin-then-ok)
    if [[ "$n" -eq 1 ]]; then
      echo "Plugin [id: 'app.cash.sqldelight', version: '2.4.1', apply: false] was not found in any of the following sources:" >&2
      echo "Plugin Repositories (could not resolve plugin artifact 'app.cash.sqldelight:app.cash.sqldelight.gradle.plugin:2.4.1')" >&2
      exit 1
    fi
    exit 0
    ;;
  plugin-forever)
    echo "could not resolve plugin artifact 'io.sentry.android.gradle:io.sentry.android.gradle.gradle.plugin:6.29.0'" >&2
    exit 1
    ;;
  plugin-then-rate)
    if [[ "$n" -eq 1 ]]; then
      echo "could not resolve plugin artifact 'app.cash.sqldelight:app.cash.sqldelight.gradle.plugin:2.4.1'" >&2
      exit 1
    fi
    if [[ "$n" -eq 2 ]]; then
      echo "Received status code 429 from server: Too Many Requests" >&2
      exit 1
    fi
    exit 0
    ;;
  compile-then-ok)
    if [[ "$n" -eq 1 ]]; then
      echo "e: Compilation failed: unresolved reference" >&2
      exit 1
    fi
    exit 0
    ;;
  *)
    echo "unknown MODE=$MODE" >&2
    exit 2
    ;;
esac
EOF
  cat > "$root/sleep" << 'EOF'
#!/usr/bin/env bash
printf '%s\n' "$1" >> "$SLEEPS"
EOF
  chmod +x "$root/gradle" "$root/sleep"

  fail() { echo "self-test failed: $*" >&2; exit 1; }

  run_case() {
    local mode=$1
    : > "$calls"
    : > "$sleeps"
    CALLS=$calls SLEEPS=$sleeps MODE=$mode \
      KLARDROP_ENGINE_GRADLE=$root/gradle \
      KLARDROP_ENGINE_SLEEP=$root/sleep \
      GRADLE_VERSION_ARGS="-Pklardrop.version=1.0.0" \
      bash "$script" && return 0
    return $?
  }

  local script status
  script=$0

  run_case ok
  [[ "$(grep -c . "$calls")" -eq 1 ]] || fail "success should run gradle once"
  [[ ! -s "$sleeps" ]] || fail "success should not sleep"
  grep -q 'max.tentatives=5' "$calls" || fail "gradle invocation should set max.tentatives"
  grep -q 'connectionTimeout=120000' "$calls" || fail "gradle invocation should set connectionTimeout"
  grep -q 'socketTimeout=120000' "$calls" || fail "gradle invocation should set socketTimeout"
  grep -q 'initial.backoff=2000' "$calls" || fail "gradle invocation should set initial.backoff"

  run_case rate-then-ok
  [[ "$(grep -c . "$calls")" -eq 4 ]] || fail "429s should be tried 4 times, got $(grep -c . "$calls")"
  [[ "$(paste -sd, "$sleeps")" == "60,120,240" ]] || fail "429 backoff was $(paste -sd, "$sleeps")"
  if grep -q -- '--refresh-dependencies' "$calls"; then
    fail "a 429 retry must not pass --refresh-dependencies"
  fi

  set +e
  run_case rate-forever
  status=$?
  set -e
  [[ "$status" -ne 0 ]] || fail "exhausted 429s should fail the step"
  [[ "$(grep -c . "$calls")" -eq 4 ]] || fail "exhausted 429s should stop after 4 tries"
  [[ "$(paste -sd, "$sleeps")" == "60,120,240" ]] || fail "exhausted backoff was $(paste -sd, "$sleeps")"

  run_case plugin-then-ok
  [[ "$(grep -c . "$calls")" -eq 2 ]] || fail "plugin failure should retry once and succeed"
  [[ "$(paste -sd, "$sleeps")" == "60" ]] || fail "plugin-failure sleep was $(paste -sd, "$sleeps")"
  local first second
  first=$(sed -n '1p' "$calls")
  second=$(sed -n '2p' "$calls")
  [[ "$first" != *--refresh-dependencies* ]] || fail "the first attempt should not refresh"
  [[ "$second" != *--refresh-dependencies* ]] || fail "a hidden plugin failure must not pass --refresh-dependencies"

  set +e
  run_case plugin-forever
  status=$?
  set -e
  [[ "$status" -ne 0 ]] || fail "exhausted plugin failures should fail the step"
  [[ "$(grep -c . "$calls")" -eq 4 ]] || fail "exhausted plugin failures should stop after 4 tries"
  [[ "$(paste -sd, "$sleeps")" == "60,120,240" ]] || fail "plugin-forever backoff was $(paste -sd, "$sleeps")"
  if grep -q -- '--refresh-dependencies' "$calls"; then
    fail "a hidden plugin failure must not pass --refresh-dependencies"
  fi

  run_case plugin-then-rate
  [[ "$(grep -c . "$calls")" -eq 3 ]] || fail "plugin-then-429 should take 3 tries"
  [[ "$(paste -sd, "$sleeps")" == "60,120" ]] || fail "plugin-then-429 sleeps were $(paste -sd, "$sleeps")"
  first=$(sed -n '1p' "$calls")
  second=$(sed -n '2p' "$calls")
  local third
  third=$(sed -n '3p' "$calls")
  [[ "$first" != *--refresh-dependencies* ]] || fail "first attempt refreshed"
  [[ "$second" != *--refresh-dependencies* ]] || fail "a hidden plugin failure should not refresh on the next try"
  [[ "$third" != *--refresh-dependencies* ]] || fail "a later 429 should not pass --refresh-dependencies"

  run_case compile-then-ok
  [[ "$(grep -c . "$calls")" -eq 2 ]] || fail "a compile failure should retry once and succeed"
  [[ "$(paste -sd, "$sleeps")" == "60" ]] || fail "compile-failure sleep was $(paste -sd, "$sleeps")"
  first=$(sed -n '1p' "$calls")
  second=$(sed -n '2p' "$calls")
  [[ "$first" != *--refresh-dependencies* ]] || fail "the first attempt should not refresh"
  [[ "$second" == *--refresh-dependencies* ]] || fail "a non-plugin failure should retry with --refresh-dependencies"

  echo "link-arm64-engine self-test passed"
}

if [[ "${1:-}" == "--self-test" ]]; then
  self_test
  exit 0
fi

link_with_retries
