#!/usr/bin/env bash
# Local test of crd-pin-check.sh (dodatek B2bc-1 K6.3, KBT-18): synthetic dex files (real header and tables) and jars,
# no gradle, no network.
# usage: test-crd-pin-check.sh [CHECK_SCRIPT]   (mutation runs pass a mutant)
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECK="${1:-$HERE/crd-pin-check.sh}"
TMP="$(mktemp -d)"
trap 'rm -rf "${TMP:?}"' EXIT
fail=0
VER=0.2.1
SHA=$(printf 'a%.0s' $(seq 64))
URL=https://github.com/o/r/releases/download/v1.0.9/crd-linux-amd64
OTHER=$(printf 'b%.0s' $(seq 64))
CLS=com/clauderemote/session/service/crp/install/CrdReleaseGenerated

# mk OUT ENTRY:CONTENT... : a zip with the entries (python3 for the zip; \n, \0 and \x.. in CONTENT are decoded)
mk() {
  local out="$1"; shift
  python3 -I - "$out" "$@" <<'PY'
import sys, zipfile
out, *ents = sys.argv[1:]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for e in ents:
        name, _, content = e.partition(":")
        z.writestr(name, content.encode("latin-1").decode("unicode_escape").encode("latin-1"))
PY
}
# dexb DEFINED STRING... : a dex (header, string_ids, type_ids, class_defs, string data; escaped for mk) whose pool holds
# the STRINGs and whose class_defs define the comma-separated descriptors DEFINED ("-" = none). Every L…; string is a type.
# BADMAGIC=1: the same bytes without the dex magic.
dexb() {
  python3 -I - "$@" <<'PY'
import os, struct, sys
defined, *strs = sys.argv[1:]
defined = [] if defined == "-" else defined.split(",")
strs = sorted(set(strs) | set(defined))
types = [i for i, x in enumerate(strs) if x.startswith("L") and x.endswith(";")]
hdr = 0x70
sid = hdr; tid = sid + 4 * len(strs); cdef = tid + 4 * len(types); data = cdef + 32 * len(defined)
def uleb(n):
    out = b""
    while True:
        out += bytes([(n & 0x7F) | (0x80 if n > 0x7F else 0)])
        n >>= 7
        if not n:
            return out
body, offs = b"", []
for x in strs:
    offs.append(data + len(body))
    b = x.encode()
    body += uleb(len(b)) + b + b"\0"
h = bytearray(hdr)
h[0:8] = b"dey\n035\0" if os.environ.get("BADMAGIC") else b"dex\n035\0"
struct.pack_into("<II", h, 0x38, len(strs), sid)
struct.pack_into("<II", h, 0x40, len(types), tid)
struct.pack_into("<II", h, 0x60, len(defined), cdef)
out = bytes(h) + b"".join(struct.pack("<I", o) for o in offs) + b"".join(struct.pack("<I", i) for i in types)
for d in defined:
    out += struct.pack("<I", types.index(strs.index(d))) + bytes(28)
out += body
sys.stdout.write("".join("\\x%02x" % c for c in out))
PY
}
dex() { dexb "L$CLS;" "Landroid/Foo;" "$1" "$2" "$3"; }   # the dex that defines the pin class, with the three values
# cls STRING... : a class file whose pool of constants holds the STRINGs as CONSTANT_Utf8 entries, each followed by a
# Class, an Integer and a Long (which takes two slots); escaped for mk. BADMAGIC=1: without the class magic.
# RTGc-2: the pool opens with what a real kotlinc class has before them (CrdReleaseGenerated.class: a Utf8 of 4 000 B, the
# installer's text, and String, Fieldref, Methodref and NameAndType constants) and a MethodHandle: a parser that takes one
# of their sizes wrong, or the length of a Utf8 from one byte, no longer reads the values.
cls() {
  python3 -I - "$@" <<'PY'
import os, struct, sys
strs = sys.argv[1:]
text = ("#!/bin/sh\n" + "x" * 300).encode()   # 310 B: the low byte of its length is 0x36
# 1 Utf8, 2 String -> 1, 3 Class -> 1, 4 NameAndType (1, 1), 5 Fieldref (3, 4), 6 Methodref (3, 4), 7 MethodHandle -> 6
pool = (b"\x01" + struct.pack(">H", len(text)) + text + b"\x08\x00\x01" + b"\x07\x00\x01" + b"\x0c\x00\x01\x00\x01"
        + b"\x09\x00\x03\x00\x04" + b"\x0a\x00\x03\x00\x04" + b"\x0f\x06\x00\x06")
for x in strs:
    b = x.encode()
    pool += b"\x01" + struct.pack(">H", len(b)) + b + b"\x07\x00\x01" + b"\x03" + bytes(4) + b"\x05" + bytes(8)
out = (b"\xca\xfe\xba\xbf" if os.environ.get("BADMAGIC") else b"\xca\xfe\xba\xbe") + b"\x00\x00\x00\x3d" + struct.pack(">H", 8 + 5 * len(strs)) + pool + bytes(8)
sys.stdout.write("".join("\\x%02x" % c for c in out))
PY
}

run() { # name want-rc rx -- args...
  local name="$1" want="$2" rx="$3"; shift 4
  out=$(bash "$CHECK" "$@" 2>&1); rc=$?
  local bad=0
  [ "$rc" -eq "$want" ] || bad=1
  [ -z "$rx" ] || grep -Eq -- "$rx" <<<"$out" || bad=1
  if [ "$bad" = 0 ]; then echo "ok   $name"; else echo "FAIL $name: rc $rc (want $want) rx='$rx'"; printf '    %s\n' "${out//$'\n'/$'\n    '}"; fail=1; fi
}
for d in d e f g h j k l; do mkdir -p "$TMP/$d"; done
rcpt() { echo "$TMP/receipt.$1"; }

# --- check: found
mk "$TMP/ok.apk" "classes.dex:$(dex "$VER" "$SHA" "$URL")" "AndroidManifest.xml:x"
run apk_with_the_pin_passes 0 'found in ok.apk!classes.dex' -- check "$VER" "$SHA" "$URL" "$(rcpt 1)" "$TMP/ok.apk"
bad=0; for kv in "version=$VER" "sha256=$SHA" "url=$URL"; do grep -qxF "$kv" "$(rcpt 1)" || bad=1; done
if [ "$bad" = 0 ]; then echo "ok   receipt_says_the_pin"; else echo "FAIL receipt_says_the_pin: $(cat "$(rcpt 1)" 2>&1)"; fail=1; fi
mk "$TMP/multi.apk" "classes.dex:$(dexb Landroid/Foo\;)" "classes2.dex:$(dex "$VER" "$SHA" "$URL")"
run multidex_apk_pin_in_classes2 0 'classes2.dex' -- check "$VER" "$SHA" "$URL" "$(rcpt 2)" "$TMP/multi.apk"
mk "$TMP/d/shared-desktop.jar" "$CLS.class:$(cls "$VER" "$SHA" "$URL")" "other/X.class:x"
mk "$TMP/d/skiko.jar" "org/jetbrains/skia/X.class:x"
run jar_in_a_directory_passes 0 'shared-desktop.jar' -- check "$VER" "$SHA" "$URL" "$(rcpt 3)" "$TMP/d"

# --- check: refused
mk "$TMP/badsha.apk" "classes.dex:$(dex "$VER" "$OTHER" "$URL")"
run apk_with_another_sha_fails 1 'but not the expected sha256' -- check "$VER" "$SHA" "$URL" "$(rcpt 4)" "$TMP/badsha.apk"
if [ ! -e "$(rcpt 4)" ]; then echo "ok   no_receipt_on_failure"; else echo "FAIL no_receipt_on_failure"; fail=1; fi
mk "$TMP/badver.apk" "classes.dex:$(dex 0.2.0 "$SHA" "$URL")"
run apk_with_another_version_fails 1 'expected version' -- check "$VER" "$SHA" "$URL" "$(rcpt 5)" "$TMP/badver.apk"
mk "$TMP/badurl.apk" "classes.dex:$(dex "$VER" "$SHA" "https://example.invalid/crd")"
run apk_with_another_url_fails 1 'expected url' -- check "$VER" "$SHA" "$URL" "$(rcpt 6)" "$TMP/badurl.apk"
mk "$TMP/nopin.apk" "classes.dex:$(dexb Landroid/Foo\;)" "res/raw/x:$SHA $VER $URL"
run apk_without_the_pin_class_fails 1 'no carrier' -- check "$VER" "$SHA" "$URL" "$(rcpt 7)" "$TMP/nopin.apk"
mk "$TMP/empty.apk" "classes.dex:$(dex "x" "y" "z")"
run apk_with_another_pin_fails 1 'carries the pin class but not' -- check "$VER" "$SHA" "$URL" "$(rcpt 8)" "$TMP/empty.apk"
# the values elsewhere in the app do not make up for the class that carries a different pin
mk "$TMP/split.apk" "classes.dex:$(dex "$VER" "$OTHER" "$URL")" "classes2.dex:$(dexb Landroid/Foo\; "$VER" "$SHA" "$URL")"
run values_in_another_dex_do_not_count 1 'but not the expected sha256' -- check "$VER" "$SHA" "$URL" "$(rcpt 9)" "$TMP/split.apk"
# the source or a text next to the archive is not the artifact
mk "$TMP/e/shared-desktop.jar" "$CLS.class:$(cls "$VER" "$OTHER" "$URL")"
printf 'internal object CrdReleaseGenerated { const val SHA256 = "%s"; const val VERSION = "%s"; const val URL = "%s" }\n' "$SHA" "$VER" "$URL" > "$TMP/e/CrdReleaseGenerated.kt"
run source_next_to_the_jar_does_not_count 1 'but not the expected sha256' -- check "$VER" "$SHA" "$URL" "$(rcpt 10)" "$TMP/e"
printf '%s %s %s\n' "$VER" "$SHA" "$URL" > "$TMP/f/pin.txt"
cp "$TMP/e/CrdReleaseGenerated.kt" "$TMP/f/CrdReleaseGenerated.kt"   # the generated source with the right pin is no artifact either
run a_text_is_no_artifact 1 'no apk or jar' -- check "$VER" "$SHA" "$URL" "$(rcpt 11)" "$TMP/f"
# every carrier, not one of them: a stale jar next to the right one fails the check
mk "$TMP/g/new.jar" "$CLS.class:$(cls "$VER" "$SHA" "$URL")"
mk "$TMP/g/old.jar" "$CLS.class:$(cls 0.2.0 "$OTHER" "$URL")"
run a_stale_carrier_next_to_the_right_one_fails 1 'old.jar' -- check "$VER" "$SHA" "$URL" "$(rcpt 12)" "$TMP/g"
printf 'not a zip' > "$TMP/h/broken.jar"
run a_file_that_is_no_archive_fails 1 'not a zip' -- check "$VER" "$SHA" "$URL" "$(rcpt 13)" "$TMP/h"
run a_missing_artifact_fails 1 'not a file or directory' -- check "$VER" "$SHA" "$URL" "$(rcpt 14)" "$TMP/none.apk"
# RTG-4: the class that calls into the pin (CrdInstaller) names its type in its own dex; only the dex that defines the
# class is a carrier (a multidex apk split between the two)
REF="com/clauderemote/session/service/crp/install/CrdInstaller"
mk "$TMP/ref.apk" "classes.dex:$(dexb "L$REF;" "L$CLS;" getINSTALL_SCRIPT)" "classes2.dex:$(dex "$VER" "$SHA" "$URL")"
run a_dex_that_only_names_the_pin_class_is_no_carrier 0 'found in ref.apk!classes2.dex$' -- check "$VER" "$SHA" "$URL" "$(rcpt 16)" "$TMP/ref.apk"
mk "$TMP/refonly.apk" "classes.dex:$(dexb "L$REF;" "L$CLS;" "$VER" "$SHA" "$URL")"
run the_values_beside_a_mere_reference_are_no_pin 1 'no carrier' -- check "$VER" "$SHA" "$URL" "$(rcpt 17)" "$TMP/refonly.apk"
# RTG-5: a value counts only as a whole string of the pool
mk "$TMP/ver.apk" "classes.dex:$(dexb "L$CLS;" 0.2.0 "$SHA" "$URL" "okio 1$VER-native")"
run a_version_inside_another_string_does_not_count 1 'expected version' -- check "$VER" "$SHA" "$URL" "$(rcpt 18)" "$TMP/ver.apk"
mk "$TMP/cut.apk" "classes.dex:dex\\n035\\x00"
run a_cut_dex_fails 1 'not a dex file' -- check "$VER" "$SHA" "$URL" "$(rcpt 19)" "$TMP/cut.apk"
# RKGb-2: in a jar too (the class also holds the installer's text, INSTALL_SCRIPT)
mk "$TMP/j/shared-desktop.jar" "$CLS.class:$(cls 0.2.0 "$SHA" "$URL" "okio 1$VER-native")"
run a_version_inside_another_string_does_not_count_in_a_jar 1 'expected version' -- check "$VER" "$SHA" "$URL" "$(rcpt 21)" "$TMP/j"
mk "$TMP/k/shared-desktop.jar" "$CLS.class:\\xca\\xfe\\xba\\xbe\\x00\\x00\\x00\\x3d\\x00\\x05\\x01\\x00\\x40ab"
run a_cut_class_fails 1 'not a class file' -- check "$VER" "$SHA" "$URL" "$(rcpt 22)" "$TMP/k"
# RTGb-7: a real d8 dex defines thousands of classes (the pin is rarely the first) and holds strings of 128 B and more
# (their length is a uleb128 of two bytes); a URL of a fork or of another host can be that long
LONG="https://github.com/$(printf 'o%.0s' $(seq 80))/r/releases/download/v1.0.9/crd-linux-amd64"
mk "$TMP/many.apk" "classes.dex:$(dexb "Landroid/A;,Landroid/B;,L$CLS;" "$VER" "$SHA" "$LONG" "$(printf 'x%.0s' $(seq 300))")"
run a_pin_class_after_others_and_a_long_url_pass 0 'found in many.apk!classes.dex' -- check "$VER" "$SHA" "$LONG" "$(rcpt 23)" "$TMP/many.apk"
# only the class itself is the carrier, not a class whose name merely ends the same way
mk "$TMP/like.apk" "classes.dex:$(dexb "Lcom/x/NotCrdReleaseGenerated;" "$VER" "$SHA" "$URL")"
run a_class_whose_name_only_ends_like_the_pin_is_no_carrier 1 'no carrier' -- check "$VER" "$SHA" "$URL" "$(rcpt 24)" "$TMP/like.apk"
# bytes laid out like a dex or a class file are none without the magic
mk "$TMP/nomagic.apk" "classes.dex:$(BADMAGIC=1 dex "$VER" "$SHA" "$URL")"
run a_dex_without_its_magic_fails 1 'not a dex file' -- check "$VER" "$SHA" "$URL" "$(rcpt 25)" "$TMP/nomagic.apk"
mk "$TMP/l/shared-desktop.jar" "$CLS.class:$(BADMAGIC=1 cls "$VER" "$SHA" "$URL")"
run a_class_without_its_magic_fails 1 'not a class file' -- check "$VER" "$SHA" "$URL" "$(rcpt 26)" "$TMP/l"
# RTG-6: the Compose distributable keeps its jars deep below the app (app/<Name>/lib/app, <Name>.app/Contents/app)
mkdir -p "$TMP/n/Claude Remote.app/Contents/app"
mk "$TMP/n/Claude Remote.app/Contents/app/shared-desktop.jar" "$CLS.class:$(cls "$VER" "$SHA" "$URL")"
run a_jar_deep_in_the_distributable_passes 0 'shared-desktop.jar' -- check "$VER" "$SHA" "$URL" "$(rcpt 20)" "$TMP/n"
# RKG-7: the receipt names the bytes it read (sha256 of each carrier entry), not only the values it was given
want_h=$(python3 -I -c 'import hashlib,sys,zipfile; print(hashlib.sha256(zipfile.ZipFile(sys.argv[1]).read("classes2.dex")).hexdigest())' "$TMP/ref.apk")
if grep -qxF "carrier=ref.apk!classes2.dex entry-sha256=$want_h" "$(rcpt 16)" && [ "$(grep -c '^carrier=' "$(rcpt 16)")" = 1 ]; then
  echo "ok   receipt_names_the_bytes_it_read"
else
  echo "FAIL receipt_names_the_bytes_it_read: $(cat "$(rcpt 16)" 2>&1)"; fail=1
fi
# usage errors: an empty pin would be found in everything
run empty_sha_is_a_usage_error 2 'empty pin value' -- check "$VER" "" "$URL" "$(rcpt 15)" "$TMP/ok.apk"
run empty_version_is_a_usage_error 2 'empty pin value' -- check "" "$SHA" "$URL" "$(rcpt 15)" "$TMP/ok.apk"
run non_hex_sha_is_a_usage_error 2 'not 64' -- check "$VER" "zz" "$URL" "$(rcpt 15)" "$TMP/ok.apk"
run no_artifact_is_a_usage_error 2 'usage' -- check "$VER" "$SHA" "$URL" "$(rcpt 15)"

# --- compare
for app in android macos linux; do printf 'version=%s\nsha256=%s\nurl=%s\ncarrier=x!y\n' "$VER" "$SHA" "$URL" > "$TMP/crd-pin-$app.txt"; done
R="$TMP/crd-pin-android.txt $TMP/crd-pin-macos.txt $TMP/crd-pin-linux.txt"
# shellcheck disable=SC2086
run receipts_that_agree_pass 0 'every app build carries' -- compare "$VER" "$SHA" "$URL" $R
printf 'version=%s\nsha256=%s\nurl=%s\n' "$VER" "$OTHER" "$URL" > "$TMP/crd-pin-macos.txt"
# shellcheck disable=SC2086
run one_receipt_with_another_sha_fails 1 'crd-pin-macos.txt does not say sha256=' -- compare "$VER" "$SHA" "$URL" $R
printf 'version=0.2.0\nsha256=%s\nurl=%s\n' "$SHA" "$URL" > "$TMP/crd-pin-macos.txt"
# shellcheck disable=SC2086
run one_receipt_with_another_version_fails 1 'does not say version=' -- compare "$VER" "$SHA" "$URL" $R
printf 'version=%s\nsha256=%s\nurl=https://example.invalid/crd\n' "$VER" "$SHA" > "$TMP/crd-pin-macos.txt"
# shellcheck disable=SC2086
run one_receipt_with_another_url_fails 1 'does not say url=' -- compare "$VER" "$SHA" "$URL" $R
: > "$TMP/crd-pin-macos.txt"; mv "$TMP/crd-pin-macos.txt" "$TMP/crd-pin-macos.gone"
# shellcheck disable=SC2086
run a_missing_receipt_fails 1 'no receipt' -- compare "$VER" "$SHA" "$URL" $R
printf 'version=%s\nsha256=%s\nurl=%s\n' "$VER" "$SHA" "$URL" | sed 's/^/x/' > "$TMP/crd-pin-macos.txt"
# shellcheck disable=SC2086
run a_value_inside_another_line_is_no_receipt 1 'does not say' -- compare "$VER" "$SHA" "$URL" $R
run unknown_mode_is_a_usage_error 2 'usage' -- frob "$VER" "$SHA" "$URL" x
exit "$fail"
