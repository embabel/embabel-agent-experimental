# A command can exit while a child keeps its output streams open. Keep the deadline armed until both streams drain.
duration=$1
marker=$2
shift 2
pipes=$(mktemp -d /tmp/embabel-exec.XXXXXXXX) || exit 1
trap 'rm -rf "$pipes"' 0
mkfifo "$pipes/out" "$pipes/err" || exit 1

cat "$pipes/out" &
stdout_reader=$!
cat "$pipes/err" >&2 &
stderr_reader=$!
# An asynchronous command otherwise inherits /dev/null as stdin in POSIX sh.
exec 3<&0
setsid "$@" <&3 3<&- >"$pipes/out" 2>"$pipes/err" &
command_pid=$!
setsid sh -c 'sleep "$1" && { : > "$3"; kill -KILL "-$2" 2>/dev/null; }' \
    watchdog "$duration" "$command_pid" "$pipes/expired" </dev/null 3<&- &
timer=$!
wait "$command_pid" 2>/dev/null
status=$?
wait "$stdout_reader" "$stderr_reader"
# If setsid has not run yet, timer still names the individual child.
kill -KILL "-$timer" 2>/dev/null || kill -KILL "$timer" 2>/dev/null
wait "$timer" 2>/dev/null
if test -e "$pipes/expired"; then printf "%s" "$marker" >&2; fi
exit "$status"
