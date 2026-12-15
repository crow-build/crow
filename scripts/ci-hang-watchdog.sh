#!/usr/bin/env bash
# Background watchdog for long CI Gradle steps.
#
# Waits for an initial delay (sized below Gradle's per-Test task timeout so dumps are captured
# before Gradle kills a hung worker JVM), then dumps every live Java process's stack trace via
# `jcmd <pid> Thread.print` (falling back to `jstack`) to both stdout and an output file that the
# workflow uploads on failure or cancellation. Stops immediately on SIGTERM/SIGINT/SIGHUP and
# never alters the caller's exit code.

set -uo pipefail

DELAY_SECONDS=$((14 * 60))
INTERVAL_SECONDS=$((5 * 60))
MAX_DUMPS=6
PARENT_PID=""
OUT_FILE="build/ci-hang-dumps/thread-dump.txt"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --delay-minutes)
      DELAY_SECONDS=$(($2 * 60))
      shift 2
      ;;
    --delay-seconds)
      DELAY_SECONDS="$2"
      shift 2
      ;;
    --interval-minutes)
      INTERVAL_SECONDS=$(($2 * 60))
      shift 2
      ;;
    --interval-seconds)
      INTERVAL_SECONDS="$2"
      shift 2
      ;;
    --max-dumps)
      MAX_DUMPS="$2"
      shift 2
      ;;
    --parent-pid)
      PARENT_PID="$2"
      shift 2
      ;;
    --out)
      OUT_FILE="$2"
      shift 2
      ;;
    *)
      echo "ci-hang-watchdog: unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

SLEEP_PID=""
cleanup() {
  if [ -n "$SLEEP_PID" ]; then
    kill "$SLEEP_PID" 2>/dev/null || true
    wait "$SLEEP_PID" 2>/dev/null || true
  fi
  exit 0
}
trap cleanup TERM INT HUP

sleep_interruptible() {
  local secs="$1"
  if [ "$secs" -le 0 ]; then
    return 0
  fi
  sleep "$secs" &
  SLEEP_PID=$!
  wait "$SLEEP_PID" 2>/dev/null || true
  SLEEP_PID=""
}

parent_alive() {
  if [ -z "$PARENT_PID" ]; then
    return 0
  fi
  kill -0 "$PARENT_PID" 2>/dev/null
}

find_tool() {
  local name="$1"
  if command -v "$name" >/dev/null 2>&1; then
    command -v "$name"
    return 0
  fi
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/$name" ]; then
    printf '%s\n' "$JAVA_HOME/bin/$name"
    return 0
  fi
  return 1
}

dump_all_jvms() {
  local dump_num="$1"
  local elapsed_s="$2"
  local jcmd_bin=""
  local jstack_bin=""
  jcmd_bin="$(find_tool jcmd || true)"
  jstack_bin="$(find_tool jstack || true)"

  mkdir -p "$(dirname "$OUT_FILE")"

  {
    printf '\n================================================================================\n'
    printf '[ci-hang-watchdog] Dump #%s at %s (step still running after %ss)\n' \
      "$dump_num" "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "$elapsed_s"
    printf '================================================================================\n'

    local pids=""
    if [ -n "$jcmd_bin" ]; then
      printf '\n--- jcmd -l ---\n'
      local jcmd_list=""
      jcmd_list="$("$jcmd_bin" -l 2>&1 || true)"
      printf '%s\n' "$jcmd_list"
      pids="$(printf '%s\n' "$jcmd_list" | awk '$1 ~ /^[0-9]+$/ && $0 !~ /sun\.tools\.jcmd\.JCmd/ { print $1 }')"
    fi

    if command -v pgrep >/dev/null 2>&1; then
      local pgrep_pids=""
      pgrep_pids="$(pgrep -x java 2>/dev/null || true)"
      if [ -n "$pgrep_pids" ]; then
        pids="$(printf '%s\n%s\n' "$pids" "$pgrep_pids" | awk 'NF && !seen[$0]++')"
      fi
    fi

    if [ -z "$pids" ]; then
      printf '[ci-hang-watchdog] No java processes found.\n'
    else
      local pid
      for pid in $pids; do
        printf '\n--- Java PID %s ---\n' "$pid"
        ps -o pid=,ppid=,etime=,args= -p "$pid" 2>/dev/null || true
        if [ -n "$jcmd_bin" ]; then
          if ! "$jcmd_bin" "$pid" Thread.print 2>&1; then
            if [ -n "$jstack_bin" ]; then
              "$jstack_bin" -l "$pid" 2>&1 || true
            fi
          fi
        elif [ -n "$jstack_bin" ]; then
          "$jstack_bin" -l "$pid" 2>&1 || true
        else
          printf '[ci-hang-watchdog] Neither jcmd nor jstack is available in PATH/JAVA_HOME.\n'
        fi
      done
    fi
  } | tee -a "$OUT_FILE"
}

START_EPOCH="$(date +%s)"
sleep_interruptible "$DELAY_SECONDS"

dump_idx=1
while [ "$dump_idx" -le "$MAX_DUMPS" ]; do
  parent_alive || exit 0
  NOW_EPOCH="$(date +%s)"
  dump_all_jvms "$dump_idx" "$((NOW_EPOCH - START_EPOCH))"
  dump_idx=$((dump_idx + 1))
  if [ "$dump_idx" -le "$MAX_DUMPS" ]; then
    sleep_interruptible "$INTERVAL_SECONDS"
  fi
done
