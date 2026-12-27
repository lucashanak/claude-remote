#!/usr/bin/env bash
# The Go tests of crd/, split for the CI matrix (.github/workflows/tests.yml). Together the calls below run every test
# of every package twice: with -race and with CGO_ENABLED=0 (the shipped configuration).
#   crd-go-test.sh rest race|nocgo   every package but internal/installtest
#   crd-go-test.sh install <i>/<n>   the i-th of n parts of internal/installtest (one package, ~8 min under -race), both ways
# A part takes every n-th test of `go test -list`, so a new test is in exactly one part without being listed anywhere.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../../crd"
INSTALL='/internal/installtest'
gotest() { # race|nocgo args...
  local mode="$1"; shift
  case "$mode" in
    race) CGO_ENABLED=1 go test -race -count=1 -timeout 25m "$@" ;;
    nocgo) CGO_ENABLED=0 go test -count=1 -timeout 25m "$@" ;;
    *) echo "mode $mode: want race or nocgo" >&2; exit 2 ;;
  esac
}
case "${1:-}" in
  rest)
    all=$(go list ./...)
    grep -q "$INSTALL\$" <<<"$all" || { echo "no $INSTALL package: the install parts would run nothing" >&2; exit 1; }
    mapfile -t pkgs < <(grep -v "$INSTALL\$" <<<"$all")
    gotest "${2:?race or nocgo}" "${pkgs[@]}" ;;
  install)
    [[ "${2:-}" =~ ^([1-9])/([1-9])$ ]] && i="${BASH_REMATCH[1]}" n="${BASH_REMATCH[2]}" && [ "$i" -le "$n" ] \
      || { echo "part '${2:-}': want <i>/<n>" >&2; exit 2; }
    all=$(go test -list '.*' ".$INSTALL")
    names=$(grep -E '^(Test|Example|Fuzz)' <<<"$all" | awk -v i="$i" -v n="$n" 'NR % n == i % n' | paste -sd'|')
    [ -n "$names" ] || { echo "part $2 has no tests" >&2; exit 1; }
    echo "part $2: $names"
    gotest race -run "^($names)\$" ".$INSTALL"
    gotest nocgo -run "^($names)\$" ".$INSTALL" ;;
  *) sed -n 2,7p "${BASH_SOURCE[0]}" >&2; exit 2 ;;
esac
