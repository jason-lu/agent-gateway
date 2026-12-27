#!/bin/bash
# Usage: run-limited.sh OUTPUT_LIMIT_BYTES TIMEOUT_SECONDS COMMAND
#
# Runs COMMAND and exits with its code.
# - Prints at most OUTPUT_LIMIT_BYTES. The rest is read and dropped, so a command with a lot
#   of output still runs to its end.
# - On timeout (exit code 124 or 137) every process the command started is killed, also those
#   that left its process group. They are found by an environment marker.
# - Returns when COMMAND ends, even if a background process still holds its output.
unset RUNNER_TOKEN
limit=$1 seconds=$2 command=$3
id=$(cat /proc/sys/kernel/random/uuid)
dir=$(mktemp -d) || exit 1
trap 'rm -rf "$dir"' EXIT
mkfifo "$dir/pipe" || exit 1

{ head -c "$limit" >&3; wc -c >&4; } <"$dir/pipe" 3>"$dir/output" 4>"$dir/dropped" >/dev/null 2>&1 &
reader=$!

timeout --kill-after=5 "$seconds" env SHELL_CALL_ID="$id" bash -c "$command" \
    </dev/null >"$dir/pipe" 2>&1
code=$?

if [ "$code" = 124 ] || [ "$code" = 137 ]; then
    pids=$(grep -lsz "^SHELL_CALL_ID=$id\$" /proc/[0-9]*/environ | cut -d/ -f3)
    [ -n "$pids" ] && kill -9 $pids 2>/dev/null
    stopped=1
fi

# The reader ends with the last writer. One that is still going belongs to a background process.
for _ in {1..20}; do
    kill -0 "$reader" 2>/dev/null || break
    sleep 0.05
done

cat "$dir/output"
dropped=$(cat "$dir/dropped")
[ "${dropped:-0}" -gt 0 ] && printf '\n[output cut: %s more bytes]' "$dropped"
[ -n "$stopped" ] && printf '\n[stopped after %s seconds]' "$seconds"
exit "$code"
