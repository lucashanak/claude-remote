# crd-install.sh: installs, upgrades, rolls back, removes and reports the crd user unit (docs/crd.md "Installer").
#
# The app sends this file as the body of a StdinScript exec. Its first line, written by the app in front of this
# file, sets four variables (values single-quoted by the app):
#   CRD_MODE=install|upgrade|rollback|remove|status CRD_VER=<crd semver x.y.z> CRD_SHA=<64 hex> CRD_SRC=upload|https://...
# The lines up to CRD_BASH are plain POSIX shell, so the body works from an eval in bash, dash or zsh alike: they
# ignore SIGPIPE and SIGHUP, export the four values and hand the rest, read from the heredoc, to bash. The bash part
# validates the values before it touches the disk or the manager, prints only tokens, all of them at its end, the
# last one CRD_END; the launcher prints the end marker after it. systemctl is called with --user and the verbs show,
# start, stop, restart and reset-failed only; the manager never loads anything again: a unit file is written once,
# under a name that was never loaded, and a changed template goes to the next generation's name.
#
# Every run takes ~/.claude-remote/crd/install.lock first (status only when it is a regular file there, read-only and
# creating nothing; a lock that is a symlink, or no regular file in any other mode, ends the run with CRD_FAILED
# fs); install, upgrade, rollback and remove finish a transaction an earlier run left behind (install.txn) and keep
# their result in ~/.claude-remote/crd/install.last. status only reads: it never changes a file or a unit, and names
# a transaction left behind with CRD_PENDING.
#
# With CRD_TEST_ROOT set (tests only), the systemctl found on PATH and XDG_RUNTIME_DIR must both lie under it, else
# the run ends with CRD_FAILED test-guard before it calls anything.

trap '' PIPE HUP
export CRD_MODE CRD_VER CRD_SHA CRD_SRC
CRD_BODY=$(cat <<'CRD_BASH'
umask 077

OUT=()
LOCKED=
KEEP=1
FETCHED=0
tok() { OUT+=("$*"); }

# finish STATUS: keeps the result (only while holding the lock), then prints every token.
finish() {
	tok CRD_END
	if [ -n "$LOCKED" ]; then
		if [ "$KEEP" = 1 ]; then
			{ printf 'CRD_AT=%s\n' "$(date +%s)"; printf '%s\n' "${OUT[@]}"; } >"${CRD:?}/.install.last.$$" 2>/dev/null &&
				mv -f -T "${CRD:?}/.install.last.$$" "${CRD:?}/install.last" 2>/dev/null
		fi
		rm -f "${TMPL:?}" 2>/dev/null
	fi
	printf '%s\n' "${OUT[@]}"
	exit "$1"
}

fail() {
	tok "CRD_FAILED $1"
	[ -n "$LOCKED" ] && report
	finish 1
}

# --- arguments: validated before anything touches the disk or the manager ---
RE_VER='^(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})$'
RE_SHA='^[0-9a-f]{64}$'
RE_URL='^https://[A-Za-z0-9._~:/?=&%+@-]+$'
ok_ver() { [[ $1 =~ $RE_VER ]]; }
ok_sha() { [[ $1 =~ $RE_SHA ]]; }
ok_src() { [ "$1" = upload ] || { [ ${#1} -le 2048 ] && [[ $1 =~ $RE_URL ]]; }; }

args_ok() {
	case "${CRD_MODE-}" in
	install | upgrade)
		ok_ver "${CRD_VER-}" && ok_sha "${CRD_SHA-}" && ok_src "${CRD_SRC-}"
		;;
	rollback | remove | status)
		{ [ -z "${CRD_VER-}" ] || ok_ver "$CRD_VER"; } && { [ -z "${CRD_SHA-}" ] || ok_sha "$CRD_SHA"; } &&
			{ [ -z "${CRD_SRC-}" ] || ok_src "$CRD_SRC"; }
		;;
	*) return 1 ;;
	esac
}
# --- test guard: shell builtins only, before anything else runs ---
real_dir() { (cd -P -- "$1" 2>/dev/null && pwd -P); }
under_root() { case "$1/" in "$ROOT"/*) return 0 ;; esac; return 1; }
if [ -n "${CRD_TEST_ROOT+x}" ]; then
	case "$CRD_TEST_ROOT" in /?*) ;; *) fail test-guard ;; esac
	ROOT=$(real_dir "$CRD_TEST_ROOT") && [ "$ROOT" != / ] || fail test-guard
	SCP=$(command -v systemctl) || fail test-guard
	case "$SCP" in /*) ;; *) fail test-guard ;; esac
	[ -f "$SCP" ] && [ ! -L "$SCP" ] || fail test-guard
	d=${SCP%/*}
	d=$(real_dir "${d:-/}") && under_root "$d" || fail test-guard
	case "${XDG_RUNTIME_DIR-}" in /?*) ;; *) fail test-guard ;; esac
	d=$(real_dir "$XDG_RUNTIME_DIR") && under_root "$d" || fail test-guard
fi

args_ok || fail args
case "${HOME-}" in /?*) [ -d "$HOME" ] || fail home ;; *) fail home ;; esac

# the user manager's runtime directory: filled in only when the environment has none (a set one is never replaced)
[ -n "${XDG_RUNTIME_DIR-}" ] || XDG_RUNTIME_DIR=/run/user/$(id -u)
export XDG_RUNTIME_DIR
CRD=$HOME/.claude-remote/crd
BIN=$CRD/bin
UD=$HOME/.config/systemd/user
WANTS=$UD/default.target.wants
TXN=$CRD/install.txn
TMPL=$CRD/.unit.$$
MAXGEN=99
RE_UNIT='^claude-remote-crd(-([2-9]|[1-9][0-9]))?\.service$'

if [ "$CRD_MODE" = status ]; then
	# status creates nothing, not even bin/ or the lock: it takes the lock (read-only) only when it is a regular file
	# there already; without one no run ever took it, so nothing is installed. A symlink there is refused, never
	# followed (test -f follows it).
	[ ! -L "$CRD/install.lock" ] || fail fs
	if [ -f "$CRD/install.lock" ]; then
		exec 9<"$CRD/install.lock" || fail fs
		flock -w 5 9 || {
			tok "CRD_FAILED locked"
			finish 1
		}
		LOCKED=1
	fi
	BINP=$(cd "$BIN" 2>/dev/null && pwd -P) || BINP=$BIN
else
	# a lock that is a symlink (the open would follow it, a dangling one would create its target) or not a regular file
	# (a FIFO would block the open itself, before flock's timeout) is refused
	[ ! -L "$CRD/install.lock" ] || fail fs
	[ ! -e "$CRD/install.lock" ] || [ -f "$CRD/install.lock" ] || fail fs
	mkdir -p "$BIN" 2>/dev/null || fail fs
	exec 9<>"$CRD/install.lock" || fail fs
	flock -w 5 9 || {
		tok "CRD_FAILED locked"
		finish 1
	}
	LOCKED=1
	BINP=$(cd "$BIN" && pwd -P) || fail fs
fi
# status only reads: it skips the clean-up, the template and the transaction below
if [ "$CRD_MODE" != status ]; then
	# temp files of a run that was cut off (under the lock no other run is writing them)
	rm -f "${CRD:?}"/.unit.* "${CRD:?}"/.install.last.* "${CRD:?}"/install.txn.* "${BIN:?}"/.dl-* "${BIN:?}"/.crd.* \
		"${UD:?}"/.claude-remote-crd* "${WANTS:?}"/.claude-remote-crd* 2>/dev/null

	cat >"$TMPL" <<'CRD_UNIT' || fail fs
[Unit]
Description=claude-remote relay daemon (crd)
After=default.target claude-remote-restore.service
StartLimitIntervalSec=300
StartLimitBurst=10
[Service]
Type=notify
ExecStart=%h/.claude-remote/crd/bin/crd serve
EnvironmentFile=-%h/.claude-remote/crd/crd.env
Restart=always
RestartSec=2
WatchdogSec=30
KillMode=process
TimeoutStopSec=15
OOMPolicy=continue
Nice=5
MemoryMax=256M
TasksMax=256
Environment=PATH=%h/.local/bin:%h/.npm-global/bin:/usr/local/bin:/usr/bin:/bin
UnsetEnvironment=TMUX TMUX_PANE
[Install]
WantedBy=default.target
CRD_UNIT
fi

# --- the manager ---
sc() { timeout --foreground 60 systemctl --user "$@" 9>&- </dev/null; }

declare -A P
# show UNIT PROP...: fills P[PROP]; the output is read by key, never by position.
show() {
	local u=$1 a=() p line k
	shift
	for p; do a+=(-p "$p"); done
	P=()
	while IFS= read -r line; do
		k=${line%%=*}
		for p; do [ "$k" = "$p" ] && P[$k]=${line#*=}; done
	done < <(sc show "${a[@]}" -- "$u" 2>/dev/null)
	[ -n "${P[$1]+x}" ]
}

unit_name() { if [ "$1" -eq 1 ]; then echo claude-remote-crd.service; else echo "claude-remote-crd-$1.service"; fi; }
same_as_tmpl() { [ -f "$1" ] && [ ! -L "$1" ] && cmp -s "$TMPL" "$1"; }

# our unit names: files in the unit directory and entries of the wants directory
our_units() {
	local f b
	for f in "$UD"/claude-remote-crd*.service "$WANTS"/claude-remote-crd*.service; do
		[ -e "$f" ] || [ -L "$f" ] || continue
		b=${f##*/}
		[[ $b =~ $RE_UNIT ]] && echo "$b"
	done | sort -u
}

wanted_units() {
	local f b
	for f in "$WANTS"/claude-remote-crd*.service; do
		[ -e "$f" ] || [ -L "$f" ] || continue
		b=${f##*/}
		[[ $b =~ $RE_UNIT ]] && echo "$b"
	done
}

# ensure_wants UNIT: the only wants entry of ours is UNIT, pointing at its file (temp + rename).
ensure_wants() {
	local u=$1 w
	mkdir -p "$WANTS" || fail fs
	if [ ! -L "$WANTS/$u" ] || [ "$(readlink "$WANTS/$u")" != "$UD/$u" ]; then
		rm -f "${WANTS:?}/.$u.$$"
		ln -s "$UD/$u" "$WANTS/.$u.$$" && mv -f -T "$WANTS/.$u.$$" "$WANTS/$u" || fail fs
	fi
	for w in $(wanted_units); do
		[ "$w" = "$u" ] || rm -f "${WANTS:?}/$w"
	done
}

drop_wants() {
	local w
	for w in $(wanted_units); do rm -f "${WANTS:?}/$w"; done
}

# --- versions ---
ver_of_target() { # FILE (a symlink in bin) -> version of the crd-<ver> it points at, or nothing
	local t
	t=$(readlink "$1" 2>/dev/null) || return 0
	t=${t##*/}
	case "$t" in crd-*) ok_ver "${t#crd-}" && echo "${t#crd-}" ;; esac
	return 0
}

# vergt A B: A is a higher version than B (numeric per field, never as strings)
vergt() {
	local a1 a2 a3 b1 b2 b3
	IFS=. read -r a1 a2 a3 <<<"$1"
	IFS=. read -r b1 b2 b3 <<<"$2"
	((10#$a1 != 10#$b1)) && {
		((10#$a1 > 10#$b1))
		return
	}
	((10#$a2 != 10#$b2)) && {
		((10#$a2 > 10#$b2))
		return
	}
	((10#$a3 > 10#$b3))
}

# state UNIT: ACTIVE (0|1), RV (version of the binary the main process runs, from /proc, never the symlink),
# RPID, NR (NRestarts), AS (ActiveState)
state() {
	local exe v
	ACTIVE=0 RV= RPID=0 NR=0 AS=
	show "$1" ActiveState SubState MainPID NRestarts || return 1
	AS=${P[ActiveState]}
	NR=${P[NRestarts]:-0}
	[[ $NR =~ ^[0-9]+$ ]] || NR=0
	RPID=${P[MainPID]:-0}
	[[ $RPID =~ ^[0-9]+$ ]] || RPID=0
	[ "$AS" = active ] && [ "${P[SubState]}" = running ] && ACTIVE=1
	if [ "$ACTIVE" = 1 ] && [ "$RPID" -gt 0 ]; then
		exe=$(readlink "/proc/$RPID/exe" 2>/dev/null)
		case "$exe" in "$BINP"/crd-*)
			v=${exe#"$BINP"/crd-}
			ok_ver "$v" && RV=$v
			;;
		esac
	fi
	return 0
}

need_reload() { show "$1" NeedDaemonReload && [ "${P[NeedDaemonReload]}" = yes ]; }

# watch UNIT VER OLDPID BASE: up to 15 s, until the unit runs crd-VER in one main process (not OLDPID) for five
# polls in a row with NRestarts still BASE. Sets WHY on failure. ActiveState=failed is the crash loop (systemd
# 252 reports Result=exit-code there, never start-limit-hit).
watch() {
	local u=$1 v=$2 old=$3 base=$4 good=0 last=0 i
	for ((i = 0; i < 30; i++)); do
		sleep 0.5
		state "$u" || {
			WHY=manager
			return 1
		}
		[ "$AS" = failed ] && {
			WHY=failed
			return 1
		}
		[ "$NR" -gt "$base" ] && {
			WHY=restarts
			return 1
		}
		if [ "$ACTIVE" = 1 ] && [ "$RV" = "$v" ] && [ "$RPID" != "$old" ] && { [ "$good" = 0 ] || [ "$RPID" = "$last" ]; }; then
			good=$((good + 1))
			last=$RPID
			[ "$good" -ge 5 ] && return 0
		else
			good=0
		fi
	done
	WHY=timeout
	return 1
}

# restart_watch UNIT VER: reset-failed, the NRestarts base read after it, a restart that does not wait for the
# job, then watch.
restart_watch() {
	local u=$1 v=$2 old base
	need_reload "$u" && {
		WHY=needs-reload
		return 1
	}
	sc reset-failed "$u" >/dev/null 2>&1 || true
	state "$u" || {
		WHY=manager
		return 1
	}
	old=$RPID
	[ "$AS" = active ] || old=0
	base=$NR
	sc restart --no-block "$u" >/dev/null 2>&1 || {
		WHY=start
		return 1
	}
	watch "$u" "$v" "$old" "$base"
}

# stable UNIT VER: the unit already runs crd-VER and keeps running it (nothing restarted by us).
stable() {
	state "$1" || return 1
	[ "$ACTIVE" = 1 ] && [ "$RV" = "$2" ] || return 1
	watch "$1" "$2" 0 "$NR"
}

stop_unit() {
	show "$1" LoadState ActiveState || return 0
	[ "${P[LoadState]}" = loaded ] || return 0
	case "${P[ActiveState]}" in inactive | failed) return 0 ;; esac
	sc stop "$1" >/dev/null 2>&1
}

# --- binaries ---
sha_ok() {
	local s _
	read -r s _ < <(sha256sum -- "$1" 2>/dev/null)
	[ "$s" = "$2" ]
}

# set_link NAME VER: bin/NAME -> crd-VER, by temp + rename
set_link() {
	rm -f "${BIN:?}/.$1.$$"
	ln -s "crd-$2" "$BIN/.$1.$$" && mv -f -T "$BIN/.$1.$$" "$BIN/$1" || fail fs
}

# fetch VER SHA SRC: bin/crd-VER with the pinned SHA-256, checked on a temp copy of our own before it is renamed
# into place; nothing of it runs before. FETCHED=1 when the file was (re)written.
fetch() {
	local v=$1 sha=$2 src=$3
	local f=$BIN/crd-$v tmp=$BIN/.dl-$v.$$ up=$BIN/.upload-$v
	if [ -f "$f" ] && [ ! -L "$f" ] && sha_ok "$f" "$sha"; then
		return 0
	fi
	rm -f "${tmp:?}"
	if [ "$src" = upload ]; then
		[ -f "$up" ] && [ ! -L "$up" ] && [ -O "$up" ] || fail upload
		cp -- "$up" "$tmp" 2>/dev/null || {
			rm -f "${tmp:?}"
			fail upload
		}
	else
		curl -q --proto =https --proto-redir =https -L --fail -sS --connect-timeout 20 --max-time 600 \
			--max-filesize 67108864 -o "$tmp" "$src" 9>&- </dev/null >/dev/null 2>&1 || {
			rm -f "${tmp:?}"
			fail download
		}
	fi
	sha_ok "$tmp" "$sha" || {
		rm -f "${tmp:?}"
		fail sha
	}
	chmod 755 "$tmp" && mv -f -T "$tmp" "$f" || fail fs
	FETCHED=1
	[ "$src" = upload ] && rm -f "${up:?}"
	return 0
}

# check_bin VER: `crd version` of the binary prints exactly "crd VER" and its selftest passes
check_bin() {
	local f=$BIN/crd-$1 out
	out=$(timeout --foreground 20 "$f" version 9>&- </dev/null 2>/dev/null)
	[ "$out" = "crd $1" ] || fail version
	timeout --foreground 30 "$f" selftest 9>&- </dev/null >/dev/null 2>&1 || fail selftest
}

# prune: at most three binaries; never the target of crd or crd.prev, nor what a unit of ours runs.
prune() {
	local prot=() k v f u total
	rm -f "${BIN:?}"/.dl-*
	for k in "$(ver_of_target "$BIN/crd")" "$(ver_of_target "$BIN/crd.prev")" $(for u in $(our_units); do
		state "$u" && [ -n "$RV" ] && echo "$RV"
	done); do
		[ -n "$k" ] && [ -f "$BIN/crd-$k" ] || continue
		case " ${prot[*]} " in *" $k "*) ;; *) prot+=("$k") ;; esac
	done
	total=${#prot[@]}
	for v in $(for f in "$BIN"/crd-*; do
		[ -f "$f" ] && [ ! -L "$f" ] || continue
		v=${f##*/crd-}
		ok_ver "$v" && echo "$v"
	done | sort -t. -k1,1nr -k2,2nr -k3,3nr); do
		case " ${prot[*]} " in *" $v "*) continue ;; esac
		if [ "$total" -lt 3 ]; then
			total=$((total + 1))
		else
			rm -f "${BIN:?}/crd-$v"
		fi
	done
}

# --- units ---
# pick_unit [NOT]: a unit file equal to the template (reused, never written again), else the first free name
# (no file and never loaded). Sets PICK, and PICK_NEW=1 when the file still has to be written.
pick_unit() {
	local n u f
	for ((n = 1; n <= MAXGEN; n++)); do
		u=$(unit_name "$n")
		[ "$u" = "${1-}" ] && continue
		same_as_tmpl "$UD/$u" && {
			PICK=$u PICK_NEW=0
			return 0
		}
	done
	for ((n = 1; n <= MAXGEN; n++)); do
		u=$(unit_name "$n")
		f=$UD/$u
		[ -e "$f" ] || [ -L "$f" ] && continue
		show "$u" LoadState || return 1
		[ "${P[LoadState]}" = not-found ] || continue
		PICK=$u PICK_NEW=1
		return 0
	done
	return 1
}

write_unit() {
	local u=$1
	mkdir -p "$UD" || fail fs
	[ -e "$UD/$u" ] || [ -L "$UD/$u" ] && fail unit-conflict
	cp -- "$TMPL" "$UD/.$u.$$" && chmod 644 "$UD/.$u.$$" && mv -T "$UD/.$u.$$" "$UD/$u" || {
		rm -f "${UD:?}/.$u.$$"
		fail fs
	}
}

# current_unit: the unit of ours the wants directory names with an entry pointing at its file (several only
# after an interrupted switch: the running one, else the last). An entry pointing elsewhere is not an install.
current_unit() {
	local w best= t
	CUR=
	for w in $(wanted_units); do
		t=$(readlink "$WANTS/$w")
		[ "$t" = "$UD/$w" ] || [ "$t" = "../$w" ] || continue
		[ -f "$UD/$w" ] || continue
		state "$w" && [ "$ACTIVE" = 1 ] && {
			CUR=$w
			return
		}
		best=$w
	done
	CUR=$best
}

report() {
	local u=${CUR:-}
	ACTIVE=0 RV= NR=0
	[ -n "$u" ] && state "$u"
	tok "CRD_VERSION=$RV"
	tok "CRD_ACTIVE=$ACTIVE"
	tok "CRD_RESTARTS=$NR"
	tok "CRD_UNIT=$u"
}

txn_write() { printf '%s\n' "$*" >"$TXN.$$" && mv -f -T "$TXN.$$" "$TXN" || fail fs; }

# --- a transaction an earlier run left behind ---
recover() {
	[ -f "$TXN" ] || return 0
	local kind a b c d
	read -r kind a b c d <"$TXN"
	[[ $a =~ $RE_UNIT ]] || {
		rm -f "${TXN:?}"
		return 0
	}
	case "$kind" in
	bin) # unit from to crd.prev-before ("-" = none)
		if ok_ver "$c" && stable "$a" "$c"; then
			set_link crd "$c"
			[ "$b" != - ] && [ "$b" != "$c" ] && set_link crd.prev "$b"
			ensure_wants "$a"
			tok "CRD_RECOVERED committed"
		elif ! ok_ver "$b" || [ ! -f "$BIN/crd-$b" ]; then
			stop_unit "$a"
			tok "CRD_RECOVERED stopped"
		else
			set_link crd "$b"
			ok_ver "$d" && set_link crd.prev "$d"
			if stable "$a" "$b" || restart_watch "$a" "$b"; then
				ensure_wants "$a"
				tok "CRD_RECOVERED rolled-back"
			else
				rm -f "${TXN:?}"
				fail rollback
			fi
		fi
		;;
	gen) # old new version
		if [[ $b =~ $RE_UNIT ]] && ok_ver "$c" && stable "$b" "$c"; then
			stop_unit "$a"
			ensure_wants "$b"
			tok "CRD_RECOVERED committed"
		else
			[[ $b =~ $RE_UNIT ]] && {
				stop_unit "$b"
				sc reset-failed "$b" >/dev/null 2>&1 || true
			}
			if ok_ver "$c" && { stable "$a" "$c" || restart_watch "$a" "$c"; }; then
				ensure_wants "$a"
				tok "CRD_RECOVERED rolled-back"
			else
				rm -f "${TXN:?}"
				fail rollback
			fi
		fi
		;;
	esac
	rm -f "${TXN:?}"
	KEEP=1
}

# --- operations ---
# switch_bin UNIT TO: point crd at crd-TO and restart; on failure the binary it ran before goes back (crd.prev
# when TO was already the target). 0 = runs TO, 2 = rolled back (token written). CHANGED=1 when crd moved.
switch_bin() {
	local u=$1 to=$2 from prev0 rb why
	from=$(ver_of_target "$BIN/crd")
	prev0=$(ver_of_target "$BIN/crd.prev")
	CHANGED=0
	[ "$from" != "$to" ] && CHANGED=1
	txn_write bin "$u" "${from:--}" "$to" "${prev0:--}"
	[ -n "$from" ] && [ "$from" != "$to" ] && set_link crd.prev "$from"
	set_link crd "$to"
	if restart_watch "$u" "$to"; then
		rm -f "${TXN:?}"
		return 0
	fi
	why=$WHY
	if [ "$why" = needs-reload ]; then
		[ -n "$from" ] && set_link crd "$from"
		[ -n "$prev0" ] && set_link crd.prev "$prev0"
		rm -f "${TXN:?}"
		fail needs-reload
	fi
	rb=$from
	[ "$from" = "$to" ] && rb=$prev0
	if [ -z "$rb" ] || [ ! -f "$BIN/crd-$rb" ]; then
		stop_unit "$u"
		rm -f "${TXN:?}"
		fail start
	fi
	set_link crd "$rb"
	[ "$rb" = "$from" ] && [ -n "$prev0" ] && set_link crd.prev "$prev0"
	if restart_watch "$u" "$rb"; then
		rm -f "${TXN:?}"
		tok "CRD_ROLLED_BACK $why"
		return 2
	fi
	rm -f "${TXN:?}"
	fail rollback
}

# switch_unit OLD: the template changed: the next generation, stop old -> start new -> watch -> wants; on
# failure the old one runs again.
switch_unit() {
	local old=$1 v new why
	v=$(ver_of_target "$BIN/crd")
	[ -n "$v" ] || fail no-binary
	pick_unit "$old" || fail unit-conflict
	new=$PICK
	[ "$PICK_NEW" = 1 ] && write_unit "$new"
	need_reload "$new" && fail needs-reload
	txn_write gen "$old" "$new" "$v"
	stop_unit "$old"
	if restart_watch "$new" "$v"; then
		ensure_wants "$new"
		rm -f "${TXN:?}"
		CUR=$new
		tok "CRD_UNIT_NEW $new"
		return 0
	fi
	why=$WHY
	stop_unit "$new"
	sc reset-failed "$new" >/dev/null 2>&1 || true
	if restart_watch "$old" "$v"; then
		ensure_wants "$old"
		rm -f "${TXN:?}"
		tok "CRD_ROLLED_BACK unit"
		return 2
	fi
	rm -f "${TXN:?}"
	fail rollback
}

do_install() {
	local to=$CRD_VER iv u w rc
	current_unit
	[ "$CRD_MODE" = upgrade ] && [ -z "$CUR" ] && fail not-installed
	iv=$(ver_of_target "$BIN/crd")
	if [ -n "$CUR" ]; then
		state "$CUR" || fail manager
		[ -n "$RV" ] && iv=$RV
	fi
	if [ -n "$iv" ] && vergt "$iv" "$to"; then
		tok CRD_NEWER
		report
		finish 0
	fi

	if [ -z "$CUR" ]; then
		# first install, or again after remove: a unit file equal to the template is reused
		pick_unit || fail unit-conflict
		u=$PICK
		for w in $(our_units); do [ "$w" = "$u" ] || stop_unit "$w"; done
		[ "$PICK_NEW" = 1 ] && write_unit "$u"
		need_reload "$u" && fail needs-reload
		fetch "$to" "$CRD_SHA" "$CRD_SRC"
		CUR=$u
		if ! stable "$u" "$to"; then
			check_bin "$to"
			switch_bin "$u" "$to"
			rc=$?
			ensure_wants "$u"
			if [ "$rc" = 2 ]; then
				prune
				report
				finish 1
			fi
		fi
		ensure_wants "$u"
		tok CRD_INSTALLED
		prune
		report
		finish 0
	fi

	need_reload "$CUR" && fail needs-reload
	if ! same_as_tmpl "$UD/$CUR"; then
		switch_unit "$CUR"
		if [ $? = 2 ]; then
			report
			finish 1
		fi
	fi
	# the same version with other bytes (a build of changed sources without a new crd/VERSION) is not OK
	if stable "$CUR" "$to" && sha_ok "$BIN/crd-$to" "$CRD_SHA"; then
		ensure_wants "$CUR"
		tok CRD_OK
		prune
		report
		finish 0
	fi
	fetch "$to" "$CRD_SHA" "$CRD_SRC"
	check_bin "$to"
	switch_bin "$CUR" "$to"
	if [ $? = 2 ]; then
		prune
		report
		finish 1
	fi
	ensure_wants "$CUR"
	if [ "$CHANGED" = 1 ] || [ "$FETCHED" = 1 ]; then tok CRD_UPGRADED; else tok CRD_OK; fi
	prune
	report
	finish 0
}

do_rollback() {
	local pv
	current_unit
	[ -n "$CUR" ] || fail not-installed
	pv=$(ver_of_target "$BIN/crd.prev")
	[ -n "$pv" ] && [ -f "$BIN/crd-$pv" ] || fail no-prev
	[ -z "${CRD_VER-}" ] || [ "$CRD_VER" = "$pv" ] || fail no-prev
	[ -z "${CRD_SHA-}" ] || sha_ok "$BIN/crd-$pv" "$CRD_SHA" || fail sha
	need_reload "$CUR" && fail needs-reload
	if stable "$CUR" "$pv"; then
		tok CRD_OK
		report
		finish 0
	fi
	check_bin "$pv"
	switch_bin "$CUR" "$pv"
	if [ $? = 2 ]; then
		report
		finish 1
	fi
	tok CRD_UPGRADED
	prune
	report
	finish 0
}

do_remove() {
	local u
	for u in $(our_units); do stop_unit "$u"; done
	drop_wants
	# without this a later install would open the port by itself; the paired devices stay, they open nothing alone
	rm -f "${CRD:?}-net.on" || fail fs
	CUR=
	tok CRD_OK
	report
	finish 0
}

# do_status: reads only; a transaction left behind is named by its kind (bin|gen, else unknown), never finished.
do_status() {
	local l kind
	current_unit
	tok CRD_OK
	report
	if [ -f "$TXN" ]; then
		kind=
		read -r kind _ <"$TXN" 2>/dev/null
		case "$kind" in bin | gen) ;; *) kind=unknown ;; esac
		tok "CRD_PENDING $kind"
	fi
	if [ -f "$CRD/install.last" ]; then
		while IFS= read -r l; do tok "CRD_LAST $l"; done <"$CRD/install.last"
	fi
	finish 0
}

if [ "$CRD_MODE" = status ]; then KEEP=0; else recover; fi
case "$CRD_MODE" in
install | upgrade) do_install ;;
rollback) do_rollback ;;
remove) do_remove ;;
status) do_status ;;
esac
CRD_BASH
)
exec bash --noprofile --norc -c "$CRD_BODY"
