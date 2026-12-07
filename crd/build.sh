#!/usr/bin/env bash
# build.sh [outdir]: the release binary of crd, reproducible: its bytes depend only on the sources under crd/ and the
# pinned Go (crd/go.version), never on the app version, the commit, the checkout path or the build machine. Writes
# <outdir>/crd-linux-amd64 and crd-linux-amd64.sha256 (default outdir crd/dist) and prints the checksum line. The
# version is what the binary says (`crd version`, the crd semver); the installer gets it from there (docs/crd.md
# "Installer").
set -euo pipefail
[ $# -le 1 ] || {
	echo "usage: build.sh [outdir]" >&2
	exit 2
}
case "${1-}" in
[0-9]*)
	# the former build.sh <appVersion>: the app version is no input of the binary any more
	echo "build.sh: takes no version (the binary depends on crd/ only); usage: build.sh [outdir]" >&2
	exit 2
	;;
esac
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
out=${1:-$here/dist}
GO=${GO:-go}
# GOENV=off: the user's go env file (go env -w) sets nothing either, e.g. GOEXPERIMENT or GOFLAGS; GOFIPS140=off:
# the FIPS module setting (environment only, since Go 1.24) changes the bytes too; GOWORK=off: a workspace file (GOWORK
# or a go.work above crd/) is no input either, its godebug lines change the binary's default GODEBUG
export CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOAMD64=v1 GOTOOLCHAIN=local GOFLAGS=-mod=readonly GOENV=off GOFIPS140=off GOWORK=off
unset GOEXPERIMENT
want="go$(cat "$here/go.version")"
got=$(cd "$here" && "$GO" env GOVERSION)
[ "$got" = "$want" ] || {
	echo "build.sh: Go is $got, crd/go.version wants $want" >&2
	exit 1
}
mkdir -p "$out"
(cd "$here" && "$GO" build -trimpath -buildvcs=false -ldflags "-buildid=" -o "$out/crd-linux-amd64" ./cmd/crd)
(cd "$out" && sha256sum crd-linux-amd64 >crd-linux-amd64.sha256 && cat crd-linux-amd64.sha256)
