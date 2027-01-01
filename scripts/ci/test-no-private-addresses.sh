#!/usr/bin/env bash
# Local test of no-private-addresses.sh: a throwaway git repo per case, no network. The bad values are put together here,
# so this file holds none.
# usage: test-no-private-addresses.sh [CHECK_SCRIPT]   (mutation runs pass a mutant)
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECK="${1:-$HERE/no-private-addresses.sh}"
TMP="$(mktemp -d)"
trap 'rm -rf "${TMP:?}"' EXIT
fail=0
n=0

# check WANT_RC CONTENT
check() {
  local want="$1" d rc out
  n=$((n + 1)); d="$TMP/$n"
  mkdir "$d" && git -C "$d" init -q && printf '%s\n' "$2" > "$d/f" && git -C "$d" add f || { echo "setup failed" >&2; exit 2; }
  out="$(bash "$CHECK" "$d" 2>&1)"; rc=$?
  if [ "$rc" != "$want" ]; then printf 'FAIL case %s (rc %s, want %s): %s\n%s\n' "$n" "$rc" "$want" "$2" "$out"; fail=1; fi
}

A=@
H=/home
for ip in 10.1.2 10.0.0 192.168.7 172.16.4 172.31.9 100.64.3 100.127.1; do
  check 1 "host: $ip.77:22"
done
check 1 "http://192.168"".7.7:8080/v1"
check 0 "10.0.0"".1 10.0.0.5 192.168.0.0/16 100.64.0.0/10 172.16.0.0/12"
check 0 "192.0.2.77 172.32.0.1 172.15.0.1 100.63.255.255 100.128.0.1 8.8.8.8 v10.1.2 10.1.2.3.4"
check 1 "mail someone${A}mailbox.org"
check 1 "SOMEONE${A}Firm.CZ"
check 1 "a${A}example.com.firm.cz"
check 1 "git${A}github.org"
check 0 "a@example.com b@x.xx c@sub.example.org d@y.invalid e@z.test f@w.xx git@github.com keepalive@openssh.com"
check 0 'icon_16x16@2x.png user@0.service a@b.xx.json'
check 0 "x"
d="$TMP/$n"; printf 'return this%sFoo.bar\n' "$A" > "$d/a.kt"; git -C "$d" add a.kt
bash "$CHECK" "$d" >/dev/null 2>&1 || { echo "FAIL this@Label in Kotlin reported"; fail=1; }
check 1 "cd $H/somebody/repo"
check 1 "cd $H/userother"
check 0 "cd $H/user/repo $H/u/x $H/uzivo. $H/"
check 1 "cd /Us""ers/somebody/repo"
check 0 "cd /Us""ers/user/repo"
check 1 "projects/-ho""me-somebody-repo/x.jsonl"
check 0 "projects/-ho""me-user-repo/x.jsonl"
for ip in fd12 fc00 fdab; do check 1 "http://[$ip:""1234::7]:22"; done
check 0 "fc00::/7 fd00:: 2001:db8::1 fe80::1 a:fd:12"
check 1 "to=someone%""40mailbox.org"
check 1 "this${A}mailbox.org"
check 0 "cd $H/somebody no-private-ok"
# a NUL after what git looks at: text for git, so for the check too
check 1 "$(head -c 9000 /dev/zero | tr '\0' a)
$H/somebody"
d="$TMP/$n"; printf '\0' >> "$d/f"; bash "$CHECK" "$d" >/dev/null 2>&1; [ $? = 1 ] || { echo "FAIL a late NUL hides the file"; fail=1; }
# the name of a file counts
check 0 "x"
d="$TMP/$n"; : > "$d/someone${A}mailbox.org"; git -C "$d" add -A
bash "$CHECK" "$d" >/dev/null 2>&1; [ $? = 1 ] || { echo "FAIL a file name passes"; fail=1; }
# on CI the value is not printed
out="$(CI=1 bash "$CHECK" "$d" 2>&1)"
case "$out" in *"mailbox.org"*) echo "FAIL CI prints the value"; fail=1 ;; *"e-mail address: name of"*) ;; *) echo "FAIL CI names no place: $out"; fail=1 ;; esac
# the owner's names come from outside: any case, inside a word, in a file name; blank lines and short ones find nothing
check 0 "see wiki.Some-Firm.org and someFirmy"
d="$TMP/$n"
own() { OWN_NAMES="$1" CI="${2:-}" GITHUB_ACTIONS="" bash "$CHECK" "$d" 2>&1; }
out="$(own $'\n  some-firm.org \n\n' 1)" && { echo "FAIL an own name passes"; fail=1; }
case "$out" in *[Ff]irm*) echo "FAIL CI prints the own name"; fail=1 ;; *"own name: f:1"*) ;; *) echo "FAIL own name without a place: $out"; fail=1 ;; esac
own $'somefirm\r\n' >/dev/null && { echo "FAIL a name inside a word passes"; fail=1; }
own $'\n \nsee\nother-firm.org' >/dev/null || { echo "FAIL blank or short lines find something"; fail=1; }
: > "$d/Some-Firm.org.txt"; printf 'x\n' > "$d/f"; git -C "$d" add -A
out="$(own some-firm.org 1)" && { echo "FAIL an own name in a file name passes"; fail=1; }
case "$out" in *[Ff]irm*) echo "FAIL CI prints the own name of a file: $out"; fail=1 ;; esac
# a JPEG with EXIF
check 0 "x"
d="$TMP/$n"; printf '\377\330\377\340\0\20JFIF\0\377\331' > "$d/a.jpeg"; git -C "$d" add a.jpeg
bash "$CHECK" "$d" >/dev/null 2>&1 || { echo "FAIL a JPEG without EXIF reported"; fail=1; }
printf '\377\330\377\341\0\20Exif\0\0\377\331' > "$d/a.jpeg"; git -C "$d" add a.jpeg
bash "$CHECK" "$d" >/dev/null 2>&1; [ $? = 1 ] || { echo "FAIL EXIF passes"; fail=1; }
# a binary file is left alone, an untracked one too
check 0 "$(printf 'x')"
d="$TMP/$n"; printf '\0 %s\n' "$H/somebody" > "$d/bin"; git -C "$d" add bin; printf '%s\n' "$H/somebody" > "$d/untracked"
bash "$CHECK" "$d" >/dev/null 2>&1 || { echo "FAIL binary or untracked file reported"; fail=1; }
# the repo itself passes, and tests.yml runs both
bash "$CHECK" "$HERE/../.." >/dev/null || { echo "FAIL the repo itself"; fail=1; }
grep -qF 'OWN_NAMES: ${{ secrets.OWN_NAMES }}' "$HERE/../../.github/workflows/tests.yml" || { echo "FAIL tests.yml passes no OWN_NAMES"; fail=1; }
for s in no-private-addresses test-no-private-addresses; do
  grep -qF "bash scripts/ci/$s.sh" "$HERE/../../.github/workflows/tests.yml" || { echo "FAIL tests.yml does not run $s.sh"; fail=1; }
done

[ "$fail" = 0 ] && echo "test-no-private-addresses: ok ($n cases)"
exit "$fail"
