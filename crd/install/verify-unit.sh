#!/usr/bin/env bash
# verify-unit.sh UNIT [RESTORE_UNIT]: the CI gate over the crd unit template (docs/crd.md "Installer").
#
# systemd-analyze exits 0 on "Unknown key ... ignoring" and on an ordering cycle, so the gate reads its output:
# it fails on a non-zero exit or on any line with Unknown, ignoring, Failed, ordering cycle, not executable or
# Invalid. It checks the unit alone and default.target with the unit and the restore unit (a byte copy of the
# box's, crd/install/testdata) both wanted by it, in a private HOME and runtime directory with a placeholder
# binary at the unit's ExecStart path. Its output is always printed.
set -uo pipefail
unit=${1:?usage: verify-unit.sh UNIT [RESTORE_UNIT]}
restore=${2:-$(dirname "$0")/testdata/claude-remote-restore.service}
d=$(mktemp -d)
trap 'rm -rf "${d:?}"' EXIT
h=$d/h
x=$d/x
u=$h/.config/systemd/user
mkdir -p "$h/.claude-remote/crd/bin" "$u/default.target.wants" "$x"
chmod 700 "$x"
printf '#!/bin/sh\nexit 0\n' >"$h/.claude-remote/crd/bin/crd"
chmod 755 "$h/.claude-remote/crd/bin/crd"
cp -- "$unit" "$u/claude-remote-crd.service"
cp -- "$restore" "$u/claude-remote-restore.service"
ln -s "$u/claude-remote-crd.service" "$u/default.target.wants/claude-remote-crd.service"
ln -s "$u/claude-remote-restore.service" "$u/default.target.wants/claude-remote-restore.service"
systemd-analyze --version | head -n1
fail=0
for what in "$u/claude-remote-crd.service" default.target; do
	out=$(env -i PATH=/usr/bin:/bin HOME="$h" XDG_RUNTIME_DIR="$x" systemd-analyze --user verify --man=no "$what" 2>&1)
	rc=$?
	echo "== systemd-analyze --user verify ${what##*/}: rc=$rc"
	[ -z "$out" ] || printf '%s\n' "$out"
	if [ "$rc" != 0 ] || grep -Eq 'Unknown|ignoring|Failed|ordering cycle|not executable|Invalid' <<<"$out"; then
		echo "FAIL: ${what##*/}"
		fail=1
	fi
done
exit "$fail"
