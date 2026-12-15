#!/usr/bin/env bash
# The crd pin compiled into a built app, checked against the pin the build-crd job produced (dodatek B2bc-1 K6.3, RA-3).
#
#   crd-pin-check.sh check   VERSION SHA256 URL RECEIPT ARTIFACT...
#   crd-pin-check.sh compare VERSION SHA256 URL RECEIPT...
#
# check: every ARTIFACT is the built app, an apk/jar/zip file or a directory (searched for *.apk and *.jar at any depth).
# The pin is `CrdReleaseGenerated`, a Kotlin object whose `const val`s are strings in the pool of constants of the
# compiled code: in an APK in the `classes*.dex` that DEFINES the class (its class_defs, RTG-4: a dex of a class that
# only calls into it, e.g. CrdInstaller, names its type too and is no carrier), where each value must be a whole entry
# of the string pool (string_ids, RTG-5: "0.2.1" inside "10.2.1" does not count); in a jar in
# `.../CrdReleaseGenerated.class` (KBK-23: not a field of a class `CrdRelease`), where each value must be a whole
# CONSTANT_Utf8 entry of the class file's pool of constants (RKGb-2: the class also holds the installer's text).
# VERSION, SHA256 and URL must all be in every such carrier; no carrier at all, or a carrier that
# lacks one of the three, fails. Only what is inside an archive counts: a source file or a text next to it never does.
# On success RECEIPT is written: the three values as they were read from the carriers, and per carrier the artifact,
# the entry and the sha256 of the entry's bytes (what was inspected, RKG-7).
#
# compare: the receipts of the app builds (one per build job, uploaded as artifacts) are read by the release job and must
# say exactly the VERSION, SHA256 and URL of build-crd's outputs. A check refuses any carrier whose values differ, so a
# receipt that exists says the same three values as the build's arguments: what compare adds is that every app build
# ran its check (a skipped or failed check leaves no receipt) and was given build-crd's values (RKG-7).
#
# Exit: 0 pin found / receipts agree, 1 pin missing or different, 2 usage (an empty value is a usage error: an empty
# pin would be found in everything).
set -uo pipefail
mode="${1:-}"; shift || true
usage() { echo "usage: crd-pin-check.sh check|compare VERSION SHA256 URL RECEIPT [ARTIFACT...]" >&2; exit 2; }
case "$mode" in check) min=5 ;; compare) min=4 ;; *) usage ;; esac
[ "$#" -ge "$min" ] || usage
VER="$1"; SHA="$2"; URL="$3"; shift 3
[ -n "$VER" ] && [ -n "$SHA" ] && [ -n "$URL" ] || { echo "empty pin value (version '$VER', sha '$SHA', url '$URL')" >&2; exit 2; }
[[ $SHA =~ ^[0-9a-f]{64}$ ]] || { echo "SHA256 '$SHA' is not 64 lowercase hex digits" >&2; exit 2; }
case "$mode" in
  check)
    receipt="$1"; shift
    exec python3 -I - "$VER" "$SHA" "$URL" "$receipt" "$@" <<'PY'
import hashlib, os, struct, sys, zipfile
ver, sha, url, receipt, *arts = sys.argv[1:]
want = [("version", ver), ("sha256", sha), ("url", url)]
files = []
for a in arts:
    if os.path.isdir(a):
        for root, _, names in os.walk(a):
            files += [os.path.join(root, n) for n in sorted(names) if n.endswith((".apk", ".jar"))]
    elif os.path.isfile(a):
        files.append(a)
    else:
        sys.exit("crd pin: %s is not a file or directory" % a)
if not files:
    sys.exit("crd pin: no apk or jar in %s" % " ".join(arts))
PIN = b"CrdReleaseGenerated;"

def uleb(d, i):
    r = s = 0
    while True:
        x = d[i]
        i += 1
        r |= (x & 0x7F) << s
        s += 7
        if x < 0x80:
            return r, i

def dex_pool(d):
    """The dex's string pool (string_ids, MUTF-8 bytes) and the descriptors of the classes it defines (class_defs)."""
    if d[:4] != b"dex\n":
        raise ValueError("no dex magic")
    sn, so = struct.unpack_from("<II", d, 0x38)
    tn, to = struct.unpack_from("<II", d, 0x40)
    cn, co = struct.unpack_from("<II", d, 0x60)
    strs = []
    for k in range(sn):
        _, i = uleb(d, struct.unpack_from("<I", d, so + 4 * k)[0])
        strs.append(d[i:d.index(b"\0", i)])
    types = [struct.unpack_from("<I", d, to + 4 * k)[0] for k in range(tn)]
    defs = [strs[types[struct.unpack_from("<I", d, co + 32 * k)[0]]] for k in range(cn)]
    return strs, defs

# bytes after the tag of each constant of a class file other than CONSTANT_Utf8 (JVMS 4.4); Long and Double take two slots
CP_SIZE = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}

def class_pool(d):
    """The CONSTANT_Utf8 entries (modified UTF-8 bytes) of a class file's pool of constants."""
    if d[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError("no class magic")
    count, i, k, strs = struct.unpack_from(">H", d, 8)[0], 10, 1, []
    while k < count:
        tag = d[i]
        if tag == 1:
            n = struct.unpack_from(">H", d, i + 1)[0]
            if i + 3 + n > len(d):
                raise ValueError("constant %d cut" % k)
            strs.append(d[i + 3:i + 3 + n])
            i += 3 + n
        elif tag in CP_SIZE:
            i += 1 + CP_SIZE[tag]
            k += tag in (5, 6)
        else:
            raise ValueError("constant %d has tag %d" % (k, tag))
        k += 1
    return strs

errs, found = [], []
for f in files:
    try:
        z = zipfile.ZipFile(f)
    except zipfile.BadZipFile:
        errs.append("%s is not a zip archive" % f)
        continue
    with z:
        for n in z.namelist():
            base = n.rsplit("/", 1)[-1]
            if base.startswith("classes") and base.endswith(".dex"):
                data = z.read(n)
                try:
                    pool, defs = dex_pool(data)
                except (ValueError, IndexError, struct.error) as e:
                    errs.append("%s!%s is not a dex file (%s)" % (os.path.basename(f), n, e))
                    continue
                if not any(c == b"L" + PIN or c.endswith(b"/" + PIN) for c in defs):
                    continue
                pool = set(pool)
                got = {k: v for k, v in want if v.encode() in pool}
            elif n.endswith("/CrdReleaseGenerated.class") or n == "CrdReleaseGenerated.class":
                data = z.read(n)
                try:
                    pool = set(class_pool(data))
                except (ValueError, IndexError, struct.error) as e:
                    errs.append("%s!%s is not a class file (%s)" % (os.path.basename(f), n, e))
                    continue
                got = {k: v for k, v in want if v.encode() in pool}
            else:
                continue
            lacks = [k for k, _ in want if k not in got]
            if lacks:
                errs.append("%s!%s carries the pin class but not the expected %s" % (os.path.basename(f), n, ", ".join(lacks)))
            else:
                found.append((os.path.basename(f), n, got, hashlib.sha256(data).hexdigest()))
if errs:
    sys.exit("crd pin: " + "; ".join(errs))
if not found:
    sys.exit("crd pin: no carrier of CrdReleaseGenerated in %s: the app was built without the pin" % " ".join(arts))
with open(receipt, "w") as r:
    for k, _ in want:
        r.write("%s=%s\n" % (k, found[0][2][k]))
    for a, n, _, h in found:
        r.write("carrier=%s!%s entry-sha256=%s\n" % (a, n, h))
print("crd pin %s sha256 %s found in %s" % (ver, sha, ", ".join("%s!%s" % c[:2] for c in found)))
PY
    ;;
  compare)
    bad=0
    for r in "$@"; do
      if [ ! -f "$r" ]; then echo "crd pin: no receipt $r: that app build did not check its pin" >&2; bad=1; continue; fi
      for kv in "version=$VER" "sha256=$SHA" "url=$URL"; do
        grep -qxF -- "$kv" "$r" || { echo "crd pin: $r does not say $kv (it says: $(grep -E '^(version|sha256|url)=' "$r" | tr '\n' ' '))" >&2; bad=1; }
      done
    done
    [ "$bad" = 0 ] && echo "crd pin: every app build carries $VER $SHA"
    exit "$bad"
    ;;
  *) usage ;;
esac
