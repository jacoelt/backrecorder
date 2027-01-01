#!/usr/bin/env bash
# Runs one shard of the instrumented tests on the booted emulator:
#   run-emulator-shard.sh <shard index> <number of shards> <directory for the result files>
#
# About one run in twelve, Android fails to start a test's process: nothing happens for some ten
# seconds and the orchestrator reports "Test instrumentation process crashed", with no code of
# ours having run. Those tests, and only those, get one more try. A test that started is never
# run again, whatever became of it.
#
# `HiltTestRunner` ends a test that hangs. The limits here are for a hang it cannot see, in adb,
# Gradle or Android itself, and leave the job time to upload what was collected.
set -uo pipefail

SHARD=$1
SHARDS=$2
RESULTS=$3
OUTPUT=app/build/outputs/androidTest-results/connected
ARGUMENT=-Pandroid.testInstrumentationRunnerArguments

mkdir -p "$RESULTS"
# The per-test logs start with the test, so they never show why a process did not.
adb logcat -v threadtime > "$RESULTS/logcat.txt" &
LOGCAT=$!
trap 'kill "$LOGCAT" 2>/dev/null' EXIT

collect_hang_evidence() {
  local directory="$RESULTS/hang"
  mkdir -p "$directory"
  # adb may be what is stuck, so none of these may wait on it for long.
  timeout 20 adb shell ps -A -T > "$directory/threads.txt" 2>&1
  timeout 20 adb shell dumpsys activity > "$directory/activity.txt" 2>&1
  timeout 20 adb shell dumpsys window > "$directory/window.txt" 2>&1
  timeout 20 adb exec-out screencap -p > "$directory/screen.png"
}

run() {
  local attempt=$1 limit=$2
  shift 2
  # Gradle leaves the last run's files in place when it stops before running anything.
  rm -rf "$OUTPUT"
  # Not `timeout`, because the evidence has to be collected while the run still hangs. `set -m`
  # gives the run its own process group, so that stopping it stops everything it started.
  set -m
  (./gradlew :app:connectedDebugAndroidTest --no-daemon "$@" | tee "$RESULTS/gradle-$attempt.txt") &
  local group=$! deadline=$((SECONDS + limit)) status
  set +m
  while kill -0 "$group" 2>/dev/null; do
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "::error::The emulator tests were still running after $limit s. See hang/ in the test report."
      collect_hang_evidence
      kill -- "-$group" 2>/dev/null
      sleep 5
      kill -9 -- "-$group" 2>/dev/null
      exit 1
    fi
    sleep 1
  done
  wait "$group"
  status=$?
  # Without this, the check that keeps these tests off real phones (#282) could come unattached
  # and nothing would fail.
  if [ "$status" -eq 0 ] && ! grep -q "Instrumented test device check passed" "$RESULTS/gradle-$attempt.txt"; then
    echo "::error::The tests ran without the device check that keeps them off real phones."
    exit 1
  fi
  mkdir -p "$RESULTS/$attempt"
  find "$OUTPUT" -name 'TEST-*.xml' -exec cp {} "$RESULTS/$attempt/" \; 2>/dev/null
  return "$status"
}

run first "${FIRST_RUN_LIMIT:-900}" "$ARGUMENT.numShards=$SHARDS" "$ARGUMENT.shardIndex=$SHARD" && exit 0

NEVER_STARTED=$(python3 .github/scripts/find-unstarted-tests.py "$OUTPUT") || exit 1
echo "::warning::Android did not start the process for: $NEVER_STARTED. Running only that again."
run second "${SECOND_RUN_LIMIT:-300}" "$ARGUMENT.class=$NEVER_STARTED"
