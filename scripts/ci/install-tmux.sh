#!/usr/bin/env bash
# tmux 3.5a into /usr/local, from its release tarball: crd carries a terminal (term.pty) only over the versions it was
# measured with (crd/internal/term, tmuxVersions), and the runner's apt has another one. It wins over
# apt's: /usr/local/bin is before /usr/bin.
set -euo pipefail
V=3.5a
SHA=16216bd0877170dfcc64157085ba9013610b12b082548c7c9542cc0103198951
sudo apt-get install -y -qq libevent-dev libncurses-dev bison pkg-config build-essential
d=$(mktemp -d)
curl -fsSL --retry 5 --retry-all-errors -o "$d/tmux.tar.gz" "https://github.com/tmux/tmux/releases/download/$V/tmux-$V.tar.gz"
echo "$SHA  $d/tmux.tar.gz" | sha256sum -c -
tar -xzf "$d/tmux.tar.gz" -C "$d"
cd "$d/tmux-$V"
./configure --prefix=/usr/local
make -j"$(nproc)"
sudo make install
hash -r
[ "$(tmux -V)" = "tmux $V" ]
