#!/usr/bin/env bash
# Runs one shard of the instrumented tests on the booted emulator:
#   run-emulator-shard.sh <shard index> <number of shards> <directory for the result files>
#
# About one run in twelve, Android fails to start a test's process: nothing happens for some ten
# seconds and the orchestrator reports "Test instrumentation process crashed", with no code of
# ours having run. Those tests, and only those, get one more try. A test that started is never
# run again, whatever became of it.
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

run() {
  local attempt=$1
  shift
  # Gradle leaves the last run's files in place when it stops before running anything.
  rm -rf "$OUTPUT"
  ./gradlew :app:connectedDebugAndroidTest --no-daemon "$@" | tee "$RESULTS/gradle-$attempt.txt"
  local status=$?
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

run first "$ARGUMENT.numShards=$SHARDS" "$ARGUMENT.shardIndex=$SHARD" && exit 0

NEVER_STARTED=$(python3 .github/scripts/find-unstarted-tests.py "$OUTPUT") || exit 1
echo "::warning::Android did not start the process for: $NEVER_STARTED. Running only that again."
run second "$ARGUMENT.class=$NEVER_STARTED"
