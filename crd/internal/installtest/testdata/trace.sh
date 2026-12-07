# trace.sh: sourced by the test doubles of the crd installer tests. Numbers every call of a traced command in
# $TRACE_DIR/log and, at the call named in $TRACE_DIR/kill-at (or hup-at), signals the installer's own process
# group (the StdinScript launcher the test started, checked by its run tag and command line) before the call
# does anything.
own_pgid() {
	local s
	s=$(cat "/proc/$$/stat") || return 1
	s=${s##*) }
	set -- $s
	echo "$3"
}

trace() {
	[ -n "${TRACE_DIR-}" ] || return 0
	local n sig= pg
	n=$(($(cat "$TRACE_DIR/n" 2>/dev/null || echo 0) + 1))
	echo "$n" >"$TRACE_DIR/n"
	printf '%s %s\n' "$n" "$*" >>"$TRACE_DIR/log"
	[ "$(cat "$TRACE_DIR/kill-at" 2>/dev/null)" = "$n" ] && sig=KILL
	[ "$(cat "$TRACE_DIR/hup-at" 2>/dev/null)" = "$n" ] && sig=HUP
	[ -n "$sig" ] || return 0
	pg=$(own_pgid)
	if ! grep -qz "^CRD_TEST_TAG=${CRD_TEST_TAG:?}$" "/proc/$pg/environ" ||
		! grep -qa 'claude-remote-stdin-end' "/proc/$pg/cmdline"; then
		echo "trace: process group $pg is not the installer" >>"$TRACE_DIR/violations"
		return 0
	fi
	echo "$n $sig" >>"$TRACE_DIR/signalled"
	kill -s "$sig" -- "-$pg"
}
