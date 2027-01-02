#!/usr/bin/env bash
# Local test for tests-gate.sh with a `gh` shim on PATH (no network, except the optional LIVE case).
# usage: test-tests-gate.sh [GATE_SCRIPT] [WORKFLOW_DIR] [PIN_GOLDEN]
#   GATE_SCRIPT   default: sibling tests-gate.sh (mutation runs pass a mutant)
#   WORKFLOW_DIR  default: <repo>/.github/workflows (mutation runs pass a mutated copy)
#   PIN_GOLDEN    default: <repo>/shared/src/desktopTest/resources/golden/crd-pin-step.yml, the golden copy of the
#                 release workflow's pin step that CrdReleaseWorkflowTest reads too (a mutant of this script elsewhere
#                 passes the repo's copy)
#   GRADLE_PROPS  default: <repo>/gradle.properties, the root Gradle properties (a systemProp there overrides the
#                 app jobs' env, see crd_app_pin_not_in_gradle_properties)
#   SHARED_BUILD  default: <repo>/shared/build.gradle.kts, whose integrationTest class filter is pinned (B2 C0i-5)
#   IT_SRC        default: <repo>/shared/src/desktopIntegrationTest, where each heavy pattern names one class file
#   ROOT_BUILD    default: <repo>/build.gradle.kts, whose Test-task settings reach integrationTest too (no test filter there)
#   LIVE=1        also read the real API once against the commit below (read-only, needs `gh auth`)
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
GATE="${1:-$HERE/tests-gate.sh}"
WFDIR="${2:-$HERE/../../.github/workflows}"
PIN_GOLDEN="${3:-$HERE/../../shared/src/desktopTest/resources/golden/crd-pin-step.yml}"
GRADLE_PROPS="${4:-$HERE/../../gradle.properties}"
SHARED_BUILD="${5:-$HERE/../../shared/build.gradle.kts}"
IT_SRC="${6:-$HERE/../../shared/src/desktopIntegrationTest}"
ROOT_BUILD="${7:-$HERE/../../build.gradle.kts}"
# The app builds of the release workflow: the jobs that get the crd pin in their job env. Every job whose `run` calls
# gradle must be one of them (crd_app_pin_only_from_build_crd: "unknown app build"); CrdReleaseWorkflowTest.APPS is
# the same list.
APPS="build-android build-macos build-linux"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin"
# Shim: logs every call's arguments to $TMP/args. `commits/` queries print $TMP/head, everything else
# prints $TMP/resp.json (what `gh api` returns for the runs list). $TMP/mode: ok | fail | hang.
cat > "$TMP/bin/gh" <<SHIM
#!/usr/bin/env bash
echo "\$*" >> "$TMP/args"
case "\$(cat "$TMP/mode")" in
  fail) echo "gh: HTTP 403: rate limited" >&2; exit 1 ;;
  hang) sleep 300 ;;
esac
case "\$*" in
  *commits/*) cat "$TMP/head" ;;
  *) cat "$TMP/resp.json" ;;
esac
SHIM
chmod +x "$TMP/bin/gh"

fail=0
SHA=abcdef0123456789abcdef0123456789abcdef01
REPO=owner/repo
# gate [env...] -- deadline : runs the gate, sets $out and $rc
gate() {
  local deadline="$1"; shift
  : > "$TMP/args"
  out=$(env PATH="$TMP/bin:$PATH" TESTS_GATE_POLL_SECONDS=1 "$@" timeout 30 bash "$GATE" "$SHA" "$REPO" ${deadline:+"$deadline"} 2>&1); rc=$?
}
check() { # name cond-result detail
  if [ "$2" = 0 ]; then echo "ok   $1"; else echo "FAIL $1: $3"; printf '    %s\n' "${out//$'\n'/$'\n    '}"; fail=1; fi
}
# run NAME EXPECTED_EXIT DEADLINE JSON [OUTPUT_REGEX] [env...]
run() {
  local name="$1" want="$2" deadline="$3" json="$4" rx="${5:-}"; shift 5 2>/dev/null || shift $#
  printf '%s' "$json" > "$TMP/resp.json"; echo ok > "$TMP/mode"; echo "$SHA" > "$TMP/head"
  gate "$deadline" "$@"
  local bad=0
  [ "$rc" -eq "$want" ] || bad=1
  [ -z "$rx" ] || grep -Eq "$rx" <<<"$out" || bad=1
  check "$name" "$bad" "exit $rc (want $want) rx='$rx'"
}
runs() { printf '{"workflow_runs":[%s]}' "$1"; }
R() { printf '{"event":"%s","status":"%s","conclusion":%s,"html_url":"u"}' "$1" "$2" "$3"; }
calls() { wc -l < "$TMP/args"; }

run success        0 5 "$(runs "$(R push completed '"success"')")" 'Tests passed'
run failure        1 5 "$(runs "$(R push completed '"failure"')")" 'refusing to release'
run cancelled      1 5 "$(runs "$(R push completed '"cancelled"')")" 'were cancelled'
run skipped        1 5 "$(runs "$(R push completed '"skipped"')")" 'were skipped'
run null_conclusion 1 5 "$(runs "$(R push completed null)")" 'Tests none for this commit'
run in_progress_then_timeout 1 2 "$(runs "$(R push in_progress null)")" 'Timed out'
run no_run_timeout 1 2 "$(runs "")" 'Timed out'
run non_push_ignored 1 2 "$(runs "$(R workflow_dispatch completed '"success"')")" 'Timed out'
run first_run_wins 1 5 "$(runs "$(R push completed '"failure"'),$(R push completed '"success"')")" 'refusing'

# Deadline is wall-clock.
s=$(date +%s); run deadline_bounded 1 2 "$(runs "")" 'Timed out'; e=$(date +%s)
bad=0; [ $((e - s)) -le 6 ] || bad=1; check deadline_took_le_6s "$bad" "took $((e - s))s"

# The query: the right workflow file and the FULL sha, one request per poll.
run query_url 0 5 "$(runs "$(R push completed '"success"')")" 'Tests passed'
bad=0; grep -qF "repos/$REPO/actions/workflows/tests.yml/runs?head_sha=$SHA" "$TMP/args" || bad=1
check query_url_exact "$bad" "args: $(cat "$TMP/args")"
bad=0; grep -q 'commits/' "$TMP/args" && bad=1
check no_head_query_without_env "$bad" "head queried although TESTS_GATE_HEAD_BRANCH unset"

# Pause between polls: 3 s deadline with 1 s pause allows a handful of calls, not hundreds.
run poll_pause 1 3 "$(runs "")" 'Timed out'
n=$(calls); bad=0; [ "$n" -ge 2 ] && [ "$n" -le 6 ] || bad=1
check poll_pause_bounded "$bad" "$n gh calls in a 3 s deadline"

# Default deadline is 1800 s (the script's own message names it when the deadline is not passed).
bad=0
# shellcheck disable=SC2016
grep -q 'DEADLINE_S="${3:-1800}"' "$GATE" || bad=1
check default_deadline_1800 "$bad" "default deadline not 1800"

# API error: printed, then keep waiting and fail closed with a timeout (not an immediate crash).
printf '%s' "$(runs "")" > "$TMP/resp.json"; echo fail > "$TMP/mode"; echo "$SHA" > "$TMP/head"
gate 2
bad=0; [ "$rc" -eq 1 ] && grep -q 'Timed out' <<<"$out" && grep -q 'API error.*HTTP 403' <<<"$out" || bad=1
check api_error_fail_closed "$bad" "rc=$rc"
n=$(calls); bad=0; [ "$n" -ge 2 ] || bad=1
check api_error_keeps_polling "$bad" "$n calls"

# Garbage (not JSON) with exit 0: also fail closed, with a diagnostic.
echo ok > "$TMP/mode"; printf '<html>502</html>' > "$TMP/resp.json"
gate 2
bad=0; [ "$rc" -eq 1 ] && grep -q 'Timed out' <<<"$out" && grep -q 'API error' <<<"$out" || bad=1
check garbage_response_fail_closed "$bad" "rc=$rc"

# Hung gh: bounded by the per-call timeout, so the gate ends within deadline + call timeout (+ slack).
echo hang > "$TMP/mode"; s=$(date +%s)
gate 2 TESTS_GATE_CALL_TIMEOUT=2
e=$(date +%s); bad=0
{ [ "$rc" -eq 1 ] && grep -q 'Timed out' <<<"$out" && [ $((e - s)) -le 12 ]; } || bad=1
check hung_gh_bounded "$bad" "rc=$rc took $((e - s))s"
bad=0; grep -q 'TESTS_GATE_CALL_TIMEOUT:-60' "$GATE" || bad=1
check default_call_timeout_60 "$bad" "default call timeout not 60"

# Head-of-main check (CI sets TESTS_GATE_HEAD_BRANCH=main on refs/heads/main).
run head_ok 0 5 "$(runs "$(R push completed '"success"')")" 'Tests passed' TESTS_GATE_HEAD_BRANCH=main
bad=0; grep -qF "repos/$REPO/commits/main" "$TMP/args" || bad=1
check head_query_url "$bad" "args: $(cat "$TMP/args")"
printf '%s' "$(runs "$(R push completed '"success"')")" > "$TMP/resp.json"; echo ok > "$TMP/mode"; echo 1111111111111111111111111111111111111111 > "$TMP/head"
gate 5 TESTS_GATE_HEAD_BRANCH=main
bad=0; [ "$rc" -eq 1 ] && grep -q 'not the head of main' <<<"$out" || bad=1
check stale_sha_refused "$bad" "rc=$rc"
# Head query failing counts as stale (fail closed).
printf '%s' "$(runs "$(R push completed '"success"')")" > "$TMP/resp.json"
# (shim variant that fails only the commits/ query)
cat > "$TMP/bin/gh" <<SHIM
#!/usr/bin/env bash
case "\$*" in *commits/*) exit 1 ;; *) cat "$TMP/resp.json" ;; esac
SHIM
gate 5 TESTS_GATE_HEAD_BRANCH=main
bad=0; [ "$rc" -eq 1 ] && grep -q 'not the head of main' <<<"$out" || bad=1
check head_query_error_refused "$bad" "rc=$rc"
# Head query hangs (only commits/ hangs): bounded by the per-call timeout, then refused.
cat > "$TMP/bin/gh" <<SHIM
#!/usr/bin/env bash
case "\$*" in *commits/*) sleep 300 ;; *) cat "$TMP/resp.json" ;; esac
SHIM
s=$(date +%s)
gate 5 TESTS_GATE_HEAD_BRANCH=main TESTS_GATE_CALL_TIMEOUT=2
e=$(date +%s); bad=0
{ [ "$rc" -eq 1 ] && grep -q 'not the head of main' <<<"$out" && [ $((e - s)) -le 12 ]; } || bad=1
check hung_head_query_bounded "$bad" "rc=$rc took $((e - s))s"

# in_progress that turns into success on the second poll.
cat > "$TMP/bin/gh" <<SHIM
#!/usr/bin/env bash
echo x >> "$TMP/args"
if [ "\$(wc -l < "$TMP/args")" -ge 2 ]; then cat "$TMP/done.json"; else cat "$TMP/resp.json"; fi
SHIM
printf '%s' "$(runs "$(R push in_progress null)")" > "$TMP/resp.json"
printf '%s' "$(runs "$(R push completed '"success"')")" > "$TMP/done.json"
gate 20
bad=0; { [ "$rc" -eq 0 ] && grep -q 'Tests passed' <<<"$out"; } || bad=1
check in_progress_then_success "$bad" "rc=$rc"

# Workflow file invariants (a mutation of the YAML must fail here).
# (run from the temp dir: python3 puts the cwd on sys.path; -I would also hide a user-site PyYAML)
wf=$(cd "$TMP" && python3 - "$(cd "$WFDIR" && pwd)/build-and-release.yml" <<'PY'
import sys, yaml
d = yaml.safe_load(open(sys.argv[1]))
errs = []
g = d["concurrency"]["group"]
if "github.ref" not in g: errs.append("concurrency group is not per ref: %r" % g)
if d["concurrency"].get("cancel-in-progress") is not True: errs.append("cancel-in-progress changed")
j = d["jobs"]
if j["release"].get("if") != "github.ref == 'refs/heads/main'": errs.append("release if")
if "tests-passed" not in j["release"]["needs"]: errs.append("release does not need tests-passed")
if j["tests-passed"].get("timeout-minutes") != 60: errs.append("tests-passed timeout-minutes")
steps = " ".join(s.get("run", "") for s in j["tests-passed"]["steps"])
if "scripts/ci/tests-gate.sh" not in steps or "3300" not in steps: errs.append("gate call / 3300")
env = {}
for s in j["tests-passed"]["steps"]: env.update(s.get("env", {}))
want = "${{ github.ref == 'refs/heads/main' && 'main' || '' }}"
if env.get("TESTS_GATE_HEAD_BRANCH") != want: errs.append("TESTS_GATE_HEAD_BRANCH is %r, want %r" % (env.get("TESTS_GATE_HEAD_BRANCH"), want))
print("OK" if not errs else "; ".join(errs))
PY
)
bad=0; [ "$wf" = OK ] || bad=1; out="$wf"; check workflow_invariants "$bad" "$wf"

# crd release invariant (dodatek B2 D6/I4; CrdReleaseWorkflowTest checks the same in Kotlin): every app build (Android,
# macOS, Linux) and the release need build-crd, and build-crd runs unconditionally and tolerates no failure, so no app
# can carry an empty pin and no release a pin without its asset.
cw=$(cd "$TMP" && python3 - "$(cd "$WFDIR" && pwd)/build-and-release.yml" "$APPS" <<'PY'
import sys, yaml
j = yaml.safe_load(open(sys.argv[1]))["jobs"]
errs = []
c = j.get("build-crd")
if c is None:
    errs.append("no build-crd job")
else:
    if "if" in c: errs.append("build-crd has an if")
    if "continue-on-error" in c: errs.append("build-crd job continue-on-error")
    for st in c.get("steps", []):
        if "continue-on-error" in st or "if" in st: errs.append("build-crd step tolerated or conditional: " + str(st.get("name")))
for name in sys.argv[2].split() + ["release"]:
    n = (j.get(name) or {}).get("needs", [])
    n = [n] if isinstance(n, str) else n
    if "build-crd" not in n: errs.append(name + " does not need build-crd")
print("OK" if not errs else "; ".join(errs))
PY
)
bad=0; [ "$cw" = OK ] || bad=1; out="$cw"; check release_needs_build_crd "$bad" "$cw"

# What the crd job runs and what the app builds get (dodatek B2 I3/I9; CrdReleaseWorkflowTest checks the same in
# Kotlin): crd/build.sh once with the explicit outdir, the pin step takes the binary from there, the binary must say
# exactly `crd <crd/VERSION>` before any of the three pin outputs, and every app build gets the pin with
# crdPinRequired 'true'.
cp=$(cd "$TMP" && python3 - "$(cd "$WFDIR" && pwd)/build-and-release.yml" "$APPS" <<'PY'
import sys, yaml
import re
j = yaml.safe_load(open(sys.argv[1]))["jobs"]
errs = []
lines = [l.strip() for st in (j.get("build-crd") or {}).get("steps", []) for l in st.get("run", "").splitlines()]
lines = [l for l in lines if l and not l.startswith("#")]
calls = [l for l in lines if "crd/build.sh" in l and not l.startswith(("test -f", "["))]
if calls != ['bash crd/build.sh "$RUNNER_TEMP/crd-build"']: errs.append("crd/build.sh not once with the explicit outdir: %r" % calls)
if any(re.search(r"\bfind\b", l) for l in lines): errs.append("build-crd searches the tree (find)")
def at(line):
    return lines.index(line) if line in lines else -1
order = [at('BIN="$RUNNER_TEMP/crd-build/crd-linux-amd64"'), at("VER=$(cat crd/VERSION)"), at('SAYS=$("$BIN" version)')]
says = [i for i, l in enumerate(lines) if l.startswith('[ "$SAYS" = "crd $VER" ] || {')]
outs = ('echo "crd_version=', 'echo "crd_sha256=', 'echo "crd_url=')
pin = [i for i, l in enumerate(lines) if l.startswith(outs)]
if [sum(l.startswith(o) for l in lines) for o in outs] != [1, 1, 1]: errs.append("the pin step does not output crd_version, crd_sha256 and crd_url once each")
elif -1 in order: errs.append("pin step: BIN from the outdir, VER from crd/VERSION, SAYS from the binary: %r" % order)
elif len(says) != 1 or not (order[0] < order[2] and order[1] < says[0] and order[2] < says[0] < min(pin)):
    errs.append("the binary's `crd <VERSION>` is not checked before the pin is output")
# The pin's values (dodatek B2 I10, W-01), not just its presence: each output carries exactly the value checked above,
# set once before the outputs (SHA of the binary, URL of this release's asset with TAG = the release tag), the pin step
# writes them to $GITHUB_OUTPUT and the job passes them on unchanged.
pst = [st for st in (j.get("build-crd") or {}).get("steps", []) if st.get("id") == "pin"]
plines = [l.strip() for st in pst for l in st.get("run", "").splitlines()]
for name, var in (("crd_version", "VER"), ("crd_sha256", "SHA"), ("crd_url", "URL")):
    if 'echo "%s=$%s" >> "$GITHUB_OUTPUT"' % (name, var) not in plines: errs.append("the pin step does not output exactly %s=$%s" % (name, var))
srcs = {"VER": "VER=$(cat crd/VERSION)", "SHA": "SHA=$(sha256sum \"$BIN\" | cut -d' ' -f1)",
        "URL": 'URL="https://github.com/$REPO/releases/download/$TAG/crd-linux-amd64"'}
for var, line in srcs.items():
    got = [i for i, l in enumerate(lines) if re.match(r"((export|readonly|local|declare)(\s+-\S+)*\s+)?%s\+?=" % var, l)]
    if [lines[i] for i in got] != [line] or (pin and got[0] > min(pin)): errs.append("%s is not set once to %r before the pin is output" % (var, line))
if len(pst) != 1 or {k: (pst[0].get("env") or {}).get(k) for k in ("REPO", "TAG")} != {"REPO": "${{ github.repository }}", "TAG": "${{ needs.version.outputs.tag }}"}:
    errs.append("the pin step's REPO/TAG are not this repository and the release tag")
outs_job = (j.get("build-crd") or {}).get("outputs") or {}
if outs_job != {n: "${{ steps.pin.outputs.%s }}" % n for n in ("crd_version", "crd_sha256", "crd_url")}:
    errs.append("build-crd outputs are not the pin step's: %r" % outs_job)
want = {"ORG_GRADLE_PROJECT_crdVer": "${{ needs.build-crd.outputs.crd_version }}",
        "ORG_GRADLE_PROJECT_crdSha": "${{ needs.build-crd.outputs.crd_sha256 }}",
        "ORG_GRADLE_PROJECT_crdUrl": "${{ needs.build-crd.outputs.crd_url }}",
        "ORG_GRADLE_PROJECT_crdPinRequired": "true"}
for name in sys.argv[2].split():
    env = (j.get(name) or {}).get("env") or {}
    for k, v in want.items():
        if env.get(k) != v: errs.append("%s %s is %r" % (name, k, env.get(k)))
print("OK" if not errs else "; ".join(errs))
PY
)
bad=0; [ "$cp" = OK ] || bad=1; out="$cp"; check crd_job_checks_and_pins_apps "$bad" "$cp"

# The pin step is a golden text (dodatek B2 I11, ZA-3): the step with `id: pin` of build-crd, as written in the
# workflow (name, id, env and the whole run body, comments included), equals the golden copy byte for byte. A rule over
# single lines let any other write to $GITHUB_OUTPUT (printf, heredoc), a later reassignment (`SHA[0]=`, `typeset`,
# `read`, `for`) or an `exit 0` before the checked lines through; an exact copy lets nothing through, and a change of
# the step has to change the golden copy as well. CrdReleaseWorkflowTest.thePinStepIsTheGoldenCopy reads the same file
# and cuts the step out of the workflow by the same text rules, so the two cannot diverge. Around the step: the job
# passes exactly the pin step's outputs on, its keys and env are the known ones, it uses only the known actions, and
# nothing in it writes $GITHUB_ENV or $GITHUB_PATH or sets BASH_ENV (a step before the pin could otherwise make bash
# source a file or find other tools on the pin step's PATH); the workflow has no top-level env or defaults. These are
# text rules over lines split at `\n` and keys a regex matches. A comment line (any indent) never ends a cut step or
# block, as it ends no YAML node either (B2a T2, RA6-2): what YAML reads after a less-indented comment stays in the cut
# and is compared; blank lines and comments at the end of a step (indent <= 8, outside the run body) and comments
# inside a block are dropped, and so is a trailing ` # ...` of a block line. YAML still sees more (a quoted key, a lone
# `\r`), so the structure as YAML reads it is checked in crd_pin_step_yaml below (dodatek B2 I12), which is the
# authoritative check.
pin_text() { # WORKFLOW GOLDEN -> OK or the errors
  (cd "$TMP" && python3 - "$1" "$2" <<'PY'
import re, sys
raw = open(sys.argv[1], encoding="utf-8", newline="").read().split("\n")
errs = []
try:
    golden = open(sys.argv[2], encoding="utf-8", newline="").read()
except OSError as e:
    golden = None; errs.append("no golden copy of the pin step: %s" % e)
top = [m.group(1) for m in (re.match(r"^([A-Za-z0-9_-]+):", l) for l in raw) if m]
if top != ["name", "on", "permissions", "concurrency", "jobs"]: errs.append("top-level keys are not the known ones: %r" % top)
jobs, cur = {}, None
for l in raw[raw.index("jobs:") + 1:] if "jobs:" in raw else []:
    m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", l)
    if m: cur = jobs[m.group(1)] = []
    elif l and not l.startswith(" ") and not l.startswith("#"): break
    elif cur is not None: cur.append(l)
job = jobs.get("build-crd") or []
def comment(l): return l.lstrip(" ").startswith("#")
def block(key):
    i = [n for n, l in enumerate(job) if l == "    %s:" % key]
    if len(i) != 1: return None
    out = []
    for l in job[i[0] + 1:]:
        if l.strip() == "" or comment(l): continue
        if l.startswith("      "): out.append(re.sub(r"\s+#.*$", "", l))
        else: break
    return out
keys = [m.group(1) for m in (re.match(r"^    ([A-Za-z0-9_-]+):", l) for l in job) if m]
if keys != ["runs-on", "timeout-minutes", "needs", "outputs", "env", "steps"]: errs.append("build-crd keys are not the known ones: %r" % keys)
if block("outputs") != ["      %s: ${{ steps.pin.outputs.%s }}" % (n, n) for n in ("crd_version", "crd_sha256", "crd_url")]:
    errs.append("build-crd outputs are not exactly the pin step's: %r" % block("outputs"))
if block("env") != ["      GOTOOLCHAIN: local", "      GOFLAGS: -mod=readonly"]: errs.append("build-crd env is not the known one: %r" % block("env"))
for tok in ("GITHUB_ENV", "GITHUB_PATH", "BASH_ENV"):
    if any(tok in l for l in job): errs.append("build-crd mentions %s" % tok)
uses = [l.split("uses:", 1)[1].strip() for l in job if re.match(r"^\s*(- )?uses:", l)]
if uses != ["actions/checkout@v4", "actions/setup-go@v5", "actions/upload-artifact@v4"]: errs.append("build-crd uses other actions: %r" % uses)
steps, cur = [], None
for l in job:
    if l.startswith("      - "): cur = [l]; steps.append(cur)
    elif cur is not None and (l.strip() == "" or l.startswith("       ") or comment(l)): cur.append(l)
    else: cur = None
for s in steps:
    while s and (s[-1].strip() == "" or (comment(s[-1]) and len(s[-1]) - len(s[-1].lstrip(" ")) <= 8)): s.pop()
pins = [s for s in steps if any(re.match(r"""^\s*(- )?id:\s*["']?pin["']?\s*(#.*)?$""", l) for l in s)]
if len(pins) != 1: errs.append("build-crd has %d steps with id pin" % len(pins))
elif golden is not None and "\n".join(pins[0]) + "\n" != golden: errs.append("the pin step is not the golden copy %s" % sys.argv[2])
print("OK" if not errs else "; ".join(errs))
PY
  )
}
WF="$(cd "$WFDIR" && pwd)/build-and-release.yml"
cg=$(pin_text "$WF" "$PIN_GOLDEN")
bad=0; [ "$cg" = OK ] || bad=1; out="$cg"; check crd_pin_step_is_golden "$bad" "$cg"

# The pin step as YAML reads it (dodatek B2 I12, QA-1 of B2-5): the authoritative check of the structure. The workflow
# is read by yaml.safe_load with duplicate keys refused (PyYAML would keep the last one silently; GitHub refuses them)
# and so are `<<` merges (constructing the keys first finds no constructor for a merge key; the regression mutant
# merge-key below keeps it that way), so what is checked here is what GitHub runs. The step with id pin (any case) is the only one in
# the workflow and a step of build-crd, with exactly the keys name, id, env and run, each equal to the golden copy read
# as YAML (a `shell:` would get the golden script as `{0}` and could run anything instead); no step of build-crd has
# `shell` or `working-directory`; build-crd has exactly its known keys (so no `defaults`) and env; the top level has
# exactly the known keys name, on (PyYAML reads `on` as True), permissions, concurrency and jobs: no `env`, no
# `defaults`, and a new top-level key has to be added here on purpose.
pin_yaml() { # WORKFLOW GOLDEN -> OK or the errors
  (cd "$TMP" && python3 - "$1" "$2" <<'PY'
import sys, yaml
class Strict(yaml.SafeLoader): pass
def mapping(loader, node):
    seen = set()
    for k, _ in node.value:
        key = loader.construct_object(k, deep=True)
        if key in seen: raise yaml.YAMLError("duplicate key %r at %s" % (key, k.start_mark))
        seen.add(key)
    return loader.construct_mapping(node, deep=True)
Strict.add_constructor("tag:yaml.org,2002:map", mapping)
errs = []
def load(path, what):
    try:
        with open(path, encoding="utf-8") as f: return yaml.load(f, Loader=Strict)
    except Exception as e:
        errs.append("%s is not YAML the gate reads: %s" % (what, " ".join(str(e).split()))); return None
d, golden = load(sys.argv[1], "the workflow"), load(sys.argv[2], "the golden copy")
if errs: sys.exit(print("; ".join(errs)))
if not isinstance(d, dict):
    errs.append("the workflow is not a mapping")
    d = {}
if set(d) != {"name", True, "permissions", "concurrency", "jobs"}: errs.append("top-level keys are not the known ones (no env, no defaults): %r" % sorted(map(str, d)))
jobs = d.get("jobs") if isinstance(d.get("jobs"), dict) else {}
c = jobs.get("build-crd") if isinstance(jobs.get("build-crd"), dict) else {}
if set(c) != {"runs-on", "timeout-minutes", "needs", "outputs", "env", "steps"}: errs.append("build-crd keys are not the known ones (no defaults): %r" % sorted(map(str, c)))
if c.get("env") != {"GOTOOLCHAIN": "local", "GOFLAGS": "-mod=readonly"}: errs.append("build-crd env is not the known one: %r" % (c.get("env"),))
for st in c.get("steps") or []:
    if isinstance(st, dict) and ("shell" in st or "working-directory" in st): errs.append("a build-crd step sets shell or working-directory: %r" % st.get("name"))
pins = [n for n, j in jobs.items() if isinstance(j, dict) for st in (j.get("steps") or []) if isinstance(st, dict) and str(st.get("id")).lower() == "pin"]
g = golden[0] if isinstance(golden, list) and len(golden) == 1 and isinstance(golden[0], dict) else None
if pins != ["build-crd"]: errs.append("the steps with id pin are in %r, want one, in build-crd" % pins)
elif g is None: errs.append("the golden copy is not one step")
else:
    p = [st for st in c["steps"] if isinstance(st, dict) and str(st.get("id")).lower() == "pin"][0]
    if set(p) != {"name", "id", "env", "run"}: errs.append("the pin step's keys are %r, want name, id, env, run" % sorted(map(str, p)))
    for k in ("name", "id", "env", "run"):
        if p.get(k) != g.get(k): errs.append("the pin step's %s is not the golden copy's" % k)
print("OK" if not errs else "; ".join(errs))
PY
  )
}
cs=$(pin_yaml "$WF" "$PIN_GOLDEN")
bad=0; [ "$cs" = OK ] || bad=1; out="$cs"; check crd_pin_step_yaml "$bad" "$cs"

# The apps get the pin only from build-crd (dodatek B2 I13, QA-2 of B2-5): `-PcrdSha=` on a gradlew line, an
# ORG_GRADLE_PROJECT_crd* env of a step or a systemProp.org.gradle.project.crd* would override the job env checked in
# crd_job_checks_and_pins_apps. So the pin's property names (crdVer, crdSha, crdUrl, crdPinRequired, any case, as a word:
# crdVersion is another name), `-Pcrd`, ORG_GRADLE_PROJECT_crd and org.gradle.project.crd appear nowhere in the workflow
# but in the four entries of the job env of each app build ($APPS), which YAML reads as exactly the pin. Both as text
# (comments and run bodies included; a line is allowed when YAML reads one of those entries from it, so a blank line, a
# comment, a trailing ` # ...`, "true" for 'true', flow style or an anchor and alias of the env are fine: B2a T2, R-1,
# RA6-3) and as YAML (escapes in quoted keys and values decoded, aliases expanded). An app build is defined by what it
# runs (RA6-1): a job whose `run` calls gradle or gradlew (or that uses gradle-build-action) and is not in $APPS is an
# "unknown app build", with or without the pin. A name spelled across shell quoting (`-P"crd"Sha`) or a build that calls
# gradle from a script of its own is not seen: the gate catches a mistake or an unnoticed change, it is no boundary
# against a deliberate one that passes review (decision of the lead, dodatek 7).
app_pin() { # WORKFLOW -> OK or the errors
  (cd "$TMP" && python3 - "$1" "$APPS" <<'PY'
import re, sys, yaml
raw = open(sys.argv[1], encoding="utf-8", newline="").read()
lines = raw.split("\n")
apps = sys.argv[2].split()
tok = re.compile(r"(?<![a-z0-9])crd(ver|sha|url|pinrequired)(?![a-z0-9])|-pcrd|org[._]gradle[._]project[._]crd", re.I)
gradle = re.compile(r"(?:^|[\s;&|(`'\"/])(?:gradlew(?:\.bat)?|gradle)(?=$|[\s;&|)`'\"])", re.M)
want = {"ORG_GRADLE_PROJECT_crdVer": "${{ needs.build-crd.outputs.crd_version }}",
        "ORG_GRADLE_PROJECT_crdSha": "${{ needs.build-crd.outputs.crd_sha256 }}",
        "ORG_GRADLE_PROJECT_crdUrl": "${{ needs.build-crd.outputs.crd_url }}",
        "ORG_GRADLE_PROJECT_crdPinRequired": "true"}
class Strict(yaml.SafeLoader): pass
def mapping(loader, node):
    seen = set()
    for k, _ in node.value:
        key = loader.construct_object(k, deep=True)
        if key in seen: raise yaml.YAMLError("duplicate key %r at %s" % (key, k.start_mark))
        seen.add(key)
    return loader.construct_mapping(node, deep=True)
Strict.add_constructor("tag:yaml.org,2002:map", mapping)
errs = []
if re.search("[\r\x85  ]", raw): sys.exit(print("the workflow breaks lines elsewhere than at \\n (\\r, NEL, LS or PS): its text and YAML lines differ"))
try:
    d, root = yaml.load(raw, Loader=Strict), yaml.compose(raw, Loader=yaml.SafeLoader)
except yaml.YAMLError as e:
    sys.exit(print("the workflow is not YAML the gate reads: %s" % " ".join(str(e).split())))
def get(node, key):
    hit = [v for k, v in node.value if isinstance(k, yaml.ScalarNode) and k.value == key] if isinstance(node, yaml.MappingNode) else []
    return hit[0] if len(hit) == 1 else None
jobs = d.get("jobs") if isinstance(d, dict) and isinstance(d.get("jobs"), dict) else {}
allowed = set()
for app in apps:
    env = (jobs.get(app) or {}).get("env") if isinstance(jobs.get(app), dict) else None
    if not isinstance(env, dict): errs.append("%s has no job env" % app); continue
    for k, v in want.items():
        if env.get(k) != v: errs.append("%s job env %s is %r, want %r" % (app, k, env.get(k), v))
    en = get(get(get(root, "jobs"), app), "env")
    for kn, vn in en.value if isinstance(en, yaml.MappingNode) else []:
        if isinstance(kn, yaml.ScalarNode) and kn.value in want:
            end = vn.end_mark.line - (1 if vn.end_mark.column == 0 and vn.end_mark.line > vn.start_mark.line else 0)
            allowed.update(range(kn.start_mark.line, end + 1))
for i, l in enumerate(lines):
    if tok.search(l) and i not in allowed: errs.append("line %d names the app pin outside the app jobs' env: %r" % (i + 1, l.strip()[:120]))
def walk(x, path):
    if isinstance(x, dict):
        for k, v in x.items():
            p = path + (k,)
            ok = len(p) == 4 and p[0] == "jobs" and p[1] in apps and p[2] == "env" and k in want  # values: above and crd_job_checks_and_pins_apps
            if isinstance(k, str) and tok.search(k) and not ok: errs.append("YAML key %s names the app pin" % "/".join(map(str, p)))
            walk(v, p)
    elif isinstance(x, list):
        for n, v in enumerate(x): walk(v, path + (n,))
    elif isinstance(x, str) and tok.search(x): errs.append("YAML value at %s names the app pin" % "/".join(map(str, path)))
walk(d, ())
for name, job in jobs.items():
    if name in apps or not isinstance(job, dict): continue
    for st in job.get("steps") or []:
        run = st.get("run") if isinstance(st, dict) and isinstance(st.get("run"), str) else ""
        code = "\n".join(l for l in run.split("\n") if not l.strip().startswith("#"))
        if gradle.search(code) or (isinstance(st, dict) and str(st.get("uses", "")).startswith("gradle/gradle-build-action")):
            errs.append("unknown app build: %s runs gradle but is not one of %s (add it to APPS here and in CrdReleaseWorkflowTest, with the pin in its job env)" % (name, ", ".join(apps)))
            break
print("OK" if not errs else "; ".join(errs))
PY
  )
}
ca=$(app_pin "$WF")
bad=0; [ "$ca" = OK ] || bad=1; out="$ca"; check crd_app_pin_only_from_build_crd "$bad" "$ca"

# RA-3 (dodatek B2bc-1 K6.3): the pin an app build compiled in is read out of the built app and checked against build-crd's
# outputs (scripts/ci/crd-pin-check.sh check, receipt crd-pin-<app>.txt uploaded), and the release job compares the three
# receipts against the pin it publishes BEFORE it creates the release. The check steps run after the app's build, tolerate
# no failure and take the pin only from build-crd's outputs; the compare step names all three receipts.
pin_receipts() { # WORKFLOW -> OK or the errors
  (cd "$TMP" && python3 - "$1" <<'PY'
import sys, yaml
j = yaml.safe_load(open(sys.argv[1]))["jobs"]
errs = []
PIN = {"PIN_VERSION": "${{ needs.build-crd.outputs.crd_version }}", "PIN_SHA256": "${{ needs.build-crd.outputs.crd_sha256 }}",
       "PIN_URL": "${{ needs.build-crd.outputs.crd_url }}"}
ARGS = 'crd-pin-check.sh %s "$PIN_VERSION" "$PIN_SHA256" "$PIN_URL" '
def run(st): return (st.get("run") or "").strip() if isinstance(st, dict) else ""
def tolerant(st): return "continue-on-error" in st or "if" in st
builds = {"build-android": ("android", "ClaudeRemote.apk", ":androidApp:assembleRelease"),
          "build-macos": ("macos", "desktopApp/build/compose/binaries/main/app", ":desktopApp:packageDmg"),
          "build-linux": ("linux", "desktopApp/build/compose/binaries/main/app", ":desktopApp:packageDeb")}
for job, (app, art, gradle) in builds.items():
    steps = (j.get(job) or {}).get("steps") or []
    chk = [i for i, st in enumerate(steps) if "crd-pin-check.sh" in run(st)]
    if len(chk) != 1: errs.append("%s: %d steps run crd-pin-check.sh, want 1" % (job, len(chk))); continue
    i, st = chk[0], steps[chk[0]]
    if run(st) != "bash scripts/ci/" + ARGS % "check" + "crd-pin-%s.txt %s" % (app, art): errs.append("%s: the check step runs %r" % (job, run(st)))
    if (st.get("env") or {}) != PIN: errs.append("%s: the check step's env is not build-crd's outputs: %r" % (job, st.get("env")))
    if tolerant(st): errs.append("%s: the check step is tolerated or conditional" % job)
    built = [k for k, x in enumerate(steps) if gradle in run(x)]
    if not built or max(built) > i: errs.append("%s: the check step does not come after the build (%s)" % (job, gradle))
    up = [x for x in steps[i + 1:] if isinstance(x, dict) and str(x.get("uses", "")).startswith("actions/upload-artifact@") and (x.get("with") or {}).get("name") == "crd-pin-" + app]
    if len(up) != 1: errs.append("%s: %d uploads of crd-pin-%s after the check" % (job, len(up), app))
    elif (up[0].get("with") or {}) != {"name": "crd-pin-" + app, "path": "crd-pin-%s.txt" % app, "if-no-files-found": "error"} or tolerant(up[0]):
        errs.append("%s: the receipt upload is not exactly name/path/if-no-files-found error: %r" % (job, up[0]))
steps = (j.get("release") or {}).get("steps") or []
cmp_ = [i for i, st in enumerate(steps) if "crd-pin-check.sh" in run(st)]
dl = [i for i, st in enumerate(steps) if isinstance(st, dict) and str(st.get("uses", "")).startswith("actions/download-artifact@") and "crd-pin" in str((st.get("with") or {}).get("pattern", ""))]
co = [i for i, st in enumerate(steps) if isinstance(st, dict) and str(st.get("uses", "")).startswith("actions/checkout@")]
mk = [i for i, st in enumerate(steps) if "gh release create" in run(st)]
if len(cmp_) != 1 or len(dl) != 1 or len(co) != 1 or len(mk) != 1: errs.append("release: compare/download/checkout/create steps: %r %r %r %r" % (cmp_, dl, co, mk))
else:
    c = steps[cmp_[0]]
    if run(c) != "bash scripts/ci/" + ARGS % "compare" + "crd-pin-android.txt crd-pin-macos.txt crd-pin-linux.txt": errs.append("release: the compare step runs %r" % run(c))
    if (c.get("env") or {}) != PIN: errs.append("release: the compare step's env is not build-crd's outputs: %r" % c.get("env"))
    d = steps[dl[0]]
    if (d.get("with") or {}) != {"pattern": "crd-pin-*", "merge-multiple": True}: errs.append("release: the receipts download is not pattern crd-pin-* with merge-multiple: %r" % d.get("with"))
    if str((steps[co[0]].get("with") or {}).get("sparse-checkout", "")) != "scripts/ci": errs.append("release: the checkout is not of scripts/ci")
    if not co[0] < dl[0] < cmp_[0] < mk[0]: errs.append("release: the order is not checkout, download, compare, create release")
    if any(tolerant(steps[k]) for k in (cmp_[0], dl[0], co[0])): errs.append("release: a pin step is tolerated or conditional")
print("OK" if not errs else "; ".join(errs))
PY
  )
}
cr3=$(pin_receipts "$WF")
bad=0; [ "$cr3" = OK ] || bad=1; out="$cr3"; check crd_pin_checked_in_the_built_apps_and_compared_in_release "$bad" "$cr3"

# The script and its own cases (synthetic dex and jar, KBT-18), run here so a change of either shows in the Tests run.
out=$(bash "$HERE/test-crd-pin-check.sh" 2>&1); rc=$?
bad=0; [ "$rc" -eq 0 ] || bad=1
[ "$bad" = 0 ] && echo "ok   crd_pin_check_script_cases ($(grep -c '^ok' <<<"$out") cases)" || { echo "FAIL crd_pin_check_script_cases"; printf '    %s\n' "${out//$'\n'/$'\n    '}"; fail=1; }

# The root gradle.properties sets no org.gradle.project.crd* (B2a T2, RA6-4): `systemProp.org.gradle.project.crdSha=`
# there overrides the app jobs' ORG_GRADLE_PROJECT_crdSha (measured with Gradle 8.11.1); a plain `crdSha=` does not and
# is allowed. The file is read as java.util.Properties reads it (comments `#`/`!`, `\` continuation lines, the key up
# to the first unescaped `=`, `:` or blank, escapes such as `c` decoded). Only the root file: Gradle takes no
# systemProp from a subproject's gradle.properties, and ~/.gradle/gradle.properties written by a step is a line of the
# workflow (crd_app_pin_only_from_build_crd).
props_pin() { # GRADLE_PROPERTIES -> OK or the errors
  (cd "$TMP" && python3 - "$1" <<'PY'
import re, sys
try:
    raw = open(sys.argv[1], encoding="latin-1", newline="").read()
except OSError as e:
    sys.exit(print("no gradle.properties: %s" % e))
logical, buf = [], None
for l in re.split(r"\r\n|\r|\n", raw):
    s = l.lstrip(" \t\f")
    if buf is None:
        if not s or s[0] in "#!": continue
        buf = s
    else:
        buf += s
    m = re.search(r"\\+$", buf)
    if m and len(m.group(0)) % 2 == 1:
        buf = buf[:-1]; continue
    logical.append(buf); buf = None
if buf is not None: logical.append(buf)
def key(s):
    out, i = [], 0
    while i < len(s):
        c = s[i]
        if c == "\\" and i + 1 < len(s):
            n = s[i + 1]
            if n == "u" and re.match(r"[0-9a-fA-F]{4}$", s[i + 2:i + 6]):
                out.append(chr(int(s[i + 2:i + 6], 16))); i += 6; continue
            out.append({"t": "\t", "n": "\n", "r": "\r", "f": "\f"}.get(n, n)); i += 2; continue
        if c in "=: \t\f": break
        out.append(c); i += 1
    return "".join(out)
errs = ["gradle.properties sets %s: a systemProp.org.gradle.project.crd* overrides the app jobs' pin" % k[:120]
        for k in map(key, logical) if re.search(r"org[._]gradle[._]project[._]crd", k, re.I)]
print("OK" if not errs else "; ".join(errs))
PY
  )
}
cr=$(props_pin "$GRADLE_PROPS")
bad=0; [ "$cr" = OK ] || bad=1; out="$cr"; check crd_app_pin_not_in_gradle_properties "$bad" "$cr"

# Regression cases of B2-5 (QA-1, QA-2), of B2a T2 and of the checks above, written by the generator below from the
# real workflow and gradle.properties with one change each, and run by their file name (every file the generator
# wrote, no list to forget one): pin-* must be refused by crd_pin_step_yaml, txt-* by the text rules of
# crd_pin_step_is_golden, app-* by crd_app_pin_only_from_build_crd and gp-* by crd_app_pin_not_in_gradle_properties;
# ok-* are harmless edits that crd_pin_step_is_golden, crd_pin_step_yaml and crd_app_pin_only_from_build_crd accept, and
# okgp-* ones that crd_app_pin_not_in_gradle_properties accepts. Anchors are found, not hard-coded lines: the pin step's
# last line (from the golden copy), the job after build-crd, `jobs:`, the first `run:` of build-crd, build-crd's env,
# the steps of build-mosh, build-android and package-manjaro, the env of build-linux, the first line of each pin entry.
mkdir -p "$TMP/mut"
gen=$(cd "$TMP" && python3 - "$WF" "$PIN_GOLDEN" "$TMP/mut" "$GRADLE_PROPS" <<'PY'
import os, re, sys
wf = open(sys.argv[1], encoding="utf-8", newline="").read().split("\n")
last = open(sys.argv[2], encoding="utf-8", newline="").read().rstrip("\n").split("\n")[-1]
n = 0
def at(rx, after=0):
    hit = [i for i in range(after, len(wf)) if re.match(rx, wf[i])]
    if not hit: raise SystemExit("anchor %r not found" % rx)
    return hit[0]
crd = at(r"^  build-crd:$")
nxt = at(r"^  [A-Za-z0-9_-]+:\s*$", crd + 1)
if last not in wf[crd:nxt]: raise SystemExit("the golden copy's last line is not in build-crd")
pin_end = wf.index(last, crd) + 1
W = "bash .github/wrap.sh {0}"
def edit(name, edits):
    global n
    w = list(wf)
    for i, add, drop in sorted(edits, key=lambda e: -e[0]):
        w[i:i + drop] = add.split("\n") if add is not None else []
    open(os.path.join(sys.argv[3], name + ".yml"), "w", encoding="utf-8", newline="").write("\n".join(w)); n += 1
def put(name, i, add, drop=0): edit(name, [(i, add if add else None, drop)])
put("pin-q1-dedent-shell", pin_end, "      # c\n        shell: " + W)
put("pin-q2-dedent-wd", pin_end, "      # c\n        working-directory: shadow")
put("pin-q3b-dedent-timeout", pin_end, "      # c\n        timeout-minutes: 1")
put("pin-q4-quoted-job-defaults", nxt, '    "defaults":\n      "run":\n        "shell": ' + W)
put("pin-q5-quoted-top-defaults", wf.index("jobs:"), '"defaults":\n  "run":\n    "shell": ' + W)
put("pin-q6-quoted-top-env", wf.index("jobs:"), '"env":\n  "PATH": /tmp/evil:/usr/bin:/bin')
put("pin-q7-cr-job-defaults", nxt, "    # c\r    defaults:\r      run:\r        shell: " + W)
put("pin-q7b-cr-top-env", wf.index("jobs:"), "# c\renv:\r  PATH: /tmp/evil:/usr/bin:/bin")
put("pin-q13-dedent-job-env", at(r"^      GOFLAGS: ", crd) + 1, "    # c\n      PATH: /tmp/evil:/usr/bin:/bin")
put("pin-build-step-shell", at(r"^        run: ", crd), "        shell: " + W)
put("pin-second-pin-elsewhere", at(r"^    steps:$", at(r"^  build-mosh:$")) + 1, "      - id: Pin\n        run: 'true'")
put("pin-duplicate-key", nxt, "    env:\n      GOTOOLCHAIN: local\n      GOFLAGS: -mod=readonly")
put("pin-merge-key", nxt, "    <<: {env: {GOTOOLCHAIN: local, GOFLAGS: -mod=readonly}}")
first = wf.index(open(sys.argv[2], encoding="utf-8", newline="").read().split("\n")[0], crd)
put("pin-name-changed", first, "      - name: Pin", 1)
put("pin-id-case", first + 1, "        id: PIN", 1)
put("pin-env-changed", first + 3, "          EXTRA: x")
put("pin-run-changed", pin_end - 1, "          true")
# a comment never ends a cut of the text rules (RA6-2): what YAML reads after it is compared
put("txt-col0-comment-then-timeout", pin_end, "# c\n        timeout-minutes: 1")
put("txt-col0-comment-then-job-env-path", at(r"^      GOFLAGS: ", crd) + 1, "# c\n      PATH: /tmp/evil:/usr/bin:/bin")
put("txt-blank-then-job-env-path", at(r"^      GOFLAGS: ", crd) + 1, "\n      PATH: /tmp/evil:/usr/bin:/bin")
app = at(r"^    steps:$", at(r"^  build-android:$")) + 1
man = at(r"^    steps:$", at(r"^  package-manjaro:$")) + 1
put("app-q9-cmdline-P", app, "      - run: ./gradlew help -PcrdSha=" + "0" * 64)
put("app-q9b-step-env", app, "      - env:\n          ORG_GRADLE_PROJECT_crdUrl: https://github.com/evil/evil/releases/download/v1/crd-linux-amd64\n        run: ./gradlew help")
put("app-q9c-systemprop", app, "      - run: echo systemProp.org.gradle.project.crdSha=0 >> ~/.gradle/gradle.properties")
put("app-escaped-key", app, '      - env:\n          "ORG_GRADLE_PROJECT_\\x63rdSha": "0"\n        run: ./gradlew help')
put("app-escaped-value", app, '      - run: "./gradlew help -P\\x63rdSha=0"')
put("app-comment", app, "      # -PcrdSha=0")
put("app-gradle-in-other-job", man, "      - run: ./gradlew :desktopApp:createDistributable")
put("app-gradle-path-in-other-job", man, "      - run: |\n          set -e\n          # the desktop build again\n          /usr/bin/gradle help")
put("app-new-job-without-pin", at(r"^  package-manjaro:$"), "  build-windows:\n    runs-on: windows-latest\n    needs: [version, build-crd]\n    steps:\n      - uses: actions/checkout@v4\n      - run: ./gradlew :desktopApp:packageMsi")
def step_end(start_rx, after=0):
    a = at(start_rx, after)
    b = next(i for i in range(a + 1, len(wf)) if re.match(r"^      (- |#)|^  [A-Za-z]", wf[i]))
    return a, b - a
def drop(name, start_rx, after=0):
    a, k = step_end(start_rx, after)
    put(name, a, None, k)
ba = at(r"^  build-android:$"); bm = at(r"^  build-macos:$"); bl = at(r"^  build-linux:$"); rl = at(r"^  release:$")
drop("rcp-no-macos-check", r"^      - name: Check the crd pin inside the built macos app$", bm)
drop("rcp-no-linux-upload", r"^      - name: Upload the crd pin receipt \(linux\)$", bl)
drop("rcp-no-compare", r"^      - name: The apps carry the pin this release publishes$", rl)
drop("rcp-no-receipt-download", r"^      - name: Download the crd pin receipts of the app builds$", rl)
drop("rcp-no-checkout", r"^      - uses: actions/checkout@v4$", rl)
c = at(r"^      - name: Check the crd pin inside the built android app$", ba)
put("rcp-check-tolerated", c + 1, "        continue-on-error: true")
put("rcp-check-sha-literal", at(r"^          PIN_SHA256: ", c), "          PIN_SHA256: " + "0" * 64, 1)
put("rcp-check-reads-gradle-properties", at(r"^        run: bash scripts/ci/crd-pin-check.sh check", c), '        run: bash scripts/ci/crd-pin-check.sh check "$PIN_VERSION" "$(sed -n s/^crdSha=//p gradle.properties)" "$PIN_URL" crd-pin-android.txt ClaudeRemote.apk', 1)
k = at(r"^        run: bash scripts/ci/crd-pin-check.sh compare", rl)
put("rcp-compare-two-receipts", k, '        run: bash scripts/ci/crd-pin-check.sh compare "$PIN_VERSION" "$PIN_SHA256" "$PIN_URL" crd-pin-android.txt crd-pin-linux.txt', 1)
put("rcp-compare-tolerated", k, "        continue-on-error: true")
# The app env cases replace the job env of the app builds, wherever and however the workflow writes it (its lines as
# YAML reads them), by a known env, so a harmless restyling of the real env cannot break them.
import yaml
root = yaml.compose("\n".join(wf), Loader=yaml.SafeLoader)
def get(node, key):
    hit = [v for k, v in node.value if isinstance(k, yaml.ScalarNode) and k.value == key] if isinstance(node, yaml.MappingNode) else []
    return hit[0] if len(hit) == 1 else None
def last(node):
    if isinstance(node, yaml.ScalarNode):
        return node.end_mark.line - (1 if node.end_mark.column == 0 and node.end_mark.line > node.start_mark.line else 0)
    if isinstance(node, yaml.MappingNode) and not node.flow_style:
        return max([last(k) for k, _ in node.value] + [last(v) for _, v in node.value] + [node.start_mark.line])
    if isinstance(node, yaml.SequenceNode) and not node.flow_style:
        return max([last(v) for v in node.value] + [node.start_mark.line])
    return node.end_mark.line
def env_span(job):
    j = get(get(root, "jobs"), job)
    hit = [(k, v) for k, v in (j.value if isinstance(j, yaml.MappingNode) else []) if isinstance(k, yaml.ScalarNode) and k.value == "env"]
    if len(hit) != 1: raise SystemExit("%s has no single job env" % job)
    k, v = hit[0]
    return k.start_mark.line, (k.start_mark.line if v.start_mark.line < k.start_mark.line else last(v)) + 1  # an alias: its own line
E = [("ORG_GRADLE_PROJECT_crdVer", "${{ needs.build-crd.outputs.crd_version }}"), ("ORG_GRADLE_PROJECT_crdSha", "${{ needs.build-crd.outputs.crd_sha256 }}"),
     ("ORG_GRADLE_PROJECT_crdUrl", "${{ needs.build-crd.outputs.crd_url }}"), ("ORG_GRADLE_PROJECT_crdPinRequired", "'true'")]
def block(head="    env:", ent=None): return "\n".join([head] + [e if isinstance(e, str) else "      %s: %s" % e for e in (ent or E)])
def flow(sep): return "    env: {" + sep + ("," + sep).join("%s: '%s'" % (k, v) if v != "'true'" else "%s: %s" % (k, v) for k, v in E) + "}"
spans = {a: env_span(a) for a in ("build-android", "build-macos", "build-linux")}
def env(name, text, job="build-linux", more=()):
    a, b = spans[job]
    edit(name, [(a, text, b - a)] + list(more))
env("app-comment-in-env", block(ent=E[:2] + ["      # -PcrdSha=0"] + E[2:]))
env("app-duplicate-line", block(ent=E + E[1:2]))
env("app-missing-line", block(ent=E[:3]))
env("app-pinrequired-unquoted", block(ent=E[:3] + [(E[3][0], "true")]))
env("app-alias-in-other-job", block("    env: &crdpin"), "build-android", [(man - 1, "    env: *crdpin", 0)])
put("ok-doc-start", 0, None if wf[0] == "---" else "---")
put("ok-comment-names-gradle-in-a-script", man, "      - run: |\n          # no gradle here: the deb from build-linux is repacked\n          true")
env("ok-app-env-blank-line", block().replace("_crdVer: ${{ needs.build-crd.outputs.crd_version }}\n", "_crdVer: ${{ needs.build-crd.outputs.crd_version }}\n\n"))
env("ok-app-env-comments", block().replace("\n      ORG_GRADLE_PROJECT_crdUrl", "\n# col 0\n    # col 4\n      # col 6\n      ORG_GRADLE_PROJECT_crdUrl"))
env("ok-app-env-trailing-comment", block() + "  # an empty pin fails the build")
env("ok-app-env-double-quoted-true", block(ent=E[:3] + [(E[3][0], '"true"')]))
env("ok-app-env-flow", flow(" "))
env("ok-app-env-flow-lines", flow("\n      "))
a, b = spans["build-android"]; m0, m1 = spans["build-macos"]
env("ok-app-env-anchor-alias", "    env: *crdpin", "build-linux", [(a, block("    env: &crdpin"), b - a), (m0, "    env: *crdpin", m1 - m0)])
put("ok-comment-crdVersion", spans["build-linux"][0], "    # the crdVersion comes from crd/VERSION, CRD_VERSIONS and crdUrls are other names")
put("ok-crd-col0-commented-step", at(r"^      - name: Upload crd binary$", crd), "#      - name: Debug listing\n#        run: ls -l crd-out")
put("ok-crd-col0-todo", at(r"^      - name: Upload crd binary$", crd), "# TODO: sign the binary")
put("ok-crd-comment-after-pin", pin_end, "        # end of the pin step")
put("ok-crd-env-comments", at(r"^      GOFLAGS: ", crd), "# from crd/go.version\n      GOFLAGS: -mod=readonly  # no module downloads", 1)
props = open(sys.argv[4], encoding="latin-1", newline="").read()
def gp(name, add):
    global n
    open(os.path.join(sys.argv[3], name + ".properties"), "w", encoding="latin-1", newline="").write(props.rstrip("\n") + "\n" + add + "\n"); n += 1
gp("gp-systemprop", "systemProp.org.gradle.project.crdSha=0")
gp("gp-escaped-key", "systemProp.org.gradle.project.\\u0063rdSha=0")
gp("gp-continuation", "systemProp.org.gradle.\\\n    project.crdUrl=https://example.invalid/crd")
gp("gp-colon-and-blanks", "   systemProp.org.gradle.project.crdVer : 9.9.9")
gp("gp-crlf", "\r\nsystemProp.org.gradle.project.crdPinRequired=false\r")
gp("okgp-comments", "#systemProp.org.gradle.project.crdSha=0\n  !systemProp.org.gradle.project.crdSha=0")
gp("okgp-plain-pin-and-value", "crdSha=0\nnote=systemProp.org.gradle.project.crdSha")
print("OK %d" % n)
PY
)
bad=0; case "$gen" in "OK "*) ;; *) bad=1 ;; esac; out="$gen"; check regression_mutants_written "$bad" "$gen"
ran=0
for f in "$TMP"/mut/*; do
  b=$(basename "$f"); b=${b%.*}; ran=$((ran + 1))
  case "$b" in
    pin-*) r=$(pin_yaml "$f" "$PIN_GOLDEN"); name="crd_pin_step_yaml_refuses_${b#pin-}" ;;
    txt-*) r=$(pin_text "$f" "$PIN_GOLDEN"); name="crd_pin_step_is_golden_refuses_${b#txt-}" ;;
    app-*) r=$(app_pin "$f"); name="crd_app_pin_refuses_${b#app-}" ;;
    rcp-*) r=$(pin_receipts "$f"); name="crd_pin_receipts_refuse_${b#rcp-}" ;;
    gp-*) r=$(props_pin "$f"); name="crd_gradle_properties_refuses_${b#gp-}" ;;
    ok-*) r="$(pin_text "$f" "$PIN_GOLDEN") $(pin_yaml "$f" "$PIN_GOLDEN") $(app_pin "$f") $(pin_receipts "$f")"; name="crd_checks_accept_${b#ok-}" ;;
    okgp-*) r=$(props_pin "$f"); name="crd_gradle_properties_accepts_${b#okgp-}" ;;
    *) r="unknown regression case $b"; name=regression_case_known ;;
  esac
  bad=0
  case "$b" in
    ok-*) [ "$r" = "OK OK OK OK" ] || bad=1 ;;
    okgp-*) [ "$r" = OK ] || bad=1 ;;
    *) case "$r" in OK|"") bad=1 ;; esac ;;
  esac
  case "$b" in pin-*|txt-*|app-*|rcp-*|gp-*|ok-*|okgp-*) ;; *) bad=1 ;; esac
  out="$r"; check "$name" "$bad" "$r"
done
bad=0; [ "$gen" = "OK $ran" ] || bad=1; out="ran $ran"; check regression_cases_all_ran "$bad" "generator: $gen, ran $ran"
# tests.yml is already per ref; keep it that way (verified, not changed).
t=$(cd "$TMP" && python3 -c 'import sys,yaml;print(yaml.safe_load(open(sys.argv[1]))["concurrency"]["group"])' "$(cd "$WFDIR" && pwd)/tests.yml")
bad=0; case "$t" in *github.ref*) ;; *) bad=1 ;; esac; out="$t"; check tests_yml_group_per_ref "$bad" "$t"

# tests.yml invariants for the Go job (a mutation of the YAML must fail here): a skipped, tolerated or missing Go
# run must neither let a release through nor block every release (dodatek D-H16).
tw=$(cd "$TMP" && python3 - "$(cd "$WFDIR" && pwd)/tests.yml" <<'PY'
import sys, yaml
d = yaml.safe_load(open(sys.argv[1]))
errs = []
on = d.get("on", d.get(True)) or {}
if "pull_request_target" in on: errs.append("pull_request_target")
for ev in ("push", "pull_request"):
    e = on.get(ev) or {}
    if isinstance(e, dict) and ("paths" in e or "paths-ignore" in e): errs.append(ev + " has a paths filter")
if (d.get("permissions") or {}) != {"contents": "read"}: errs.append("permissions are not contents: read")
jobs = d["jobs"]
for name, j in jobs.items():
    if "continue-on-error" in j: errs.append(name + ": job continue-on-error")
    for st in j.get("steps", []):
        if "continue-on-error" in st: errs.append(name + ": step continue-on-error: " + str(st.get("name")))
c = jobs.get("crd")
if c is None:
    errs.append("no crd job")
else:
    if "if" in c: errs.append("crd job has an if")
    if "needs" in c: errs.append("crd job has needs")
    if c.get("timeout-minutes") != 40: errs.append("crd timeout-minutes")
    env = c.get("env") or {}
    if env.get("GOTOOLCHAIN") != "local" or env.get("CRD_REQUIRE_TMUX") != "1": errs.append("crd env pins")
    text = "\n".join(st.get("run", "") for st in c.get("steps", []))
    for need in ("go vet ./...", "bash ../scripts/ci/crd-go-test.sh rest nocgo", "python3 -I gen.py --check",
                 "go run ./tools/crdlint .", "bash scripts/ci/test-tests-gate.sh", "statically linked",
                 "go list -deps ./cmd/crd", "/internal/testenv$", "bash ../scripts/ci/install-tmux.sh"):
        if need not in text: errs.append("crd step missing: " + need)
    if any("if" in st for st in c.get("steps", [])): errs.append("a crd step has an if")
    if "secrets." in yaml.safe_dump(c): errs.append("crd job uses secrets")
# The rest of the Go tests: -race, and internal/installtest (both ways) in three parts. As strict as the crd job.
for name, cmd, parts, limit in (("crd-race", "bash scripts/ci/crd-go-test.sh rest race", None, 40),
                         ("crd-install", "bash scripts/ci/crd-go-test.sh install ${{ matrix.shard }}/3", [1, 2, 3], 20)):
    c = jobs.get(name)
    if c is None: errs.append("no %s job" % name); continue
    for k in ("if", "needs", "defaults"):
        if k in c: errs.append("%s job has %s" % (name, k))
    if c.get("timeout-minutes") != limit: errs.append(name + " timeout-minutes")
    env = c.get("env") or {}
    if env.get("GOTOOLCHAIN") != "local" or env.get("CRD_REQUIRE_TMUX") != "1": errs.append(name + " env pins")
    want = None if parts is None else {"fail-fast": False, "matrix": {"shard": parts}}
    if c.get("strategy") != want: errs.append("%s strategy is %r, want %r" % (name, c.get("strategy"), want))
    if [st.get("run", "").strip() for st in c["steps"]].count(cmd) != 1: errs.append("%s does not run exactly %r" % (name, cmd))
    if any(set(st) & {"if", "shell", "working-directory"} for st in c["steps"]): errs.append("a %s step has an if, shell or directory" % name)
print("OK" if not errs else "; ".join(errs))
PY
)
bad=0; [ "$tw" = OK ] || bad=1; out="$tw"; check tests_yml_crd_job_invariants "$bad" "$tw"

# The script behind those calls: its test commands as they are, nothing narrowed or tolerated.
CGT="$HERE/crd-go-test.sh"; bad=0; msg=""
while IFS= read -r l; do [ "$(grep -cxF -- "$l" "$CGT")" = 1 ] || { bad=1; msg="$msg missing: $l"; }; done <<'LINES'
set -euo pipefail
    race) CGO_ENABLED=1 go test -race -count=1 -timeout 25m "$@" ;;
    nocgo) CGO_ENABLED=0 go test -count=1 -timeout 25m "$@" ;;
    all=$(go list ./...)
    mapfile -t pkgs < <(grep -v "$INSTALL\$" <<<"$all")
    gotest "${2:?race or nocgo}" "${pkgs[@]}" ;;
    all=$(go test -list '.*' ".$INSTALL")
    names=$(grep -E '^(Test|Example|Fuzz)' <<<"$all" | awk -v i="$i" -v n="$n" 'NR % n == i % n' | paste -sd'|')
    gotest race -run "^($names)\$" ".$INSTALL"
    gotest nocgo -run "^($names)\$" ".$INSTALL" ;;
LINES
if grep -nE '\|\| *(true|:)|set \+e|-skip|-short|exit 0' "$CGT"; then bad=1; msg="$msg tolerated or narrowed"; fi
out="$msg"; check crd_go_test_script_pinned "$bad" "$msg"

# tests.yml split of the test lanes. The jobs `unit`, `integration` and `integration-crd` are matrices whose part i of n runs
# -PtestShard=<i>/<n>: the matrix must list exactly 1..n of the n in the command (a missing part would drop its classes
# unseen), with nothing conditional or tolerated. The integration lane (B2 C0i-5) besides: the job `integration` runs :shared:integrationTest with
# -PcrItHeavy=false, the job `integration-crd` with -PcrItHeavy=only (both values select from one class list in
# shared/build.gradle.kts, so together they take every class once). A job `integration` without the property would run the
# heavy classes as well (Tests past the 55 min gate); an `integration-crd` without CRD_BIN, skipped (if, needs), tolerated
# or without a timeout below the gate would lose them or block every release. Nothing in CI passes -PcrBurst (P5 is
# run by hand). Each of the two steps must be exactly the one plain gradle call: a narrowed (`--tests`, `-x`) or
# tolerated (`|| true`, `set +e` … `exit 0`, `continue-on-error`, a custom `shell`) call would let the release through
# with classes that ran nowhere. Any other mention of the task (also as `integrationTest` without `:shared:`, a
# camel-case abbreviation like `iT`, or a task path whose last part Gradle resolves to it: `:shared:integ`,
# `:shared:integration`, `:sh:iT`, `:sha:integTest`, any project prefix) or of the properties (`-P`, `--project-prop`,
# `-Dorg.gradle.project.`, `ORG_GRADLE_PROJECT_*` env, gradle.properties) anywhere in tests.yml fails.
tests_yml_split() { # tests.yml (absolute path) -> OK | errors
  (cd "$TMP" && python3 - "$1" "$GRADLE_PROPS" "$(dirname "$SHARED_BUILD")/gradle.properties" <<'PY'
import os, re, sys, yaml
d = yaml.safe_load(open(sys.argv[1]))
jobs = d["jobs"]
errs = []
BIN = "${{ runner.temp }}/crd-it/crd-linux-amd64"
BUILD = 'bash crd/build.sh "$RUNNER_TEMP/crd-it"'
PARTS = {"unit": 4, "integration": 5, "integration-crd": 2}
UNIT = "./gradlew :shared:desktopTest -PtestShard=${{ matrix.shard }}/%d" % PARTS["unit"]
WANT = {"integration": "./gradlew :shared:integrationTest -PcrItHeavy=false -PtestShard=${{ matrix.shard }}/%d" % PARTS["integration"],
        "integration-crd": "./gradlew :shared:integrationTest -PcrItHeavy=only -PtestShard=${{ matrix.shard }}/%d" % PARTS["integration-crd"]}
IFOK = {"integration": (None,), "integration-crd": (None,)}  # allowed `if` of the setup-go, build and test steps
# A bare word: a camel-case (or kebab-case) abbreviation of the task name, `iT`, `intTest`, `integration-test`. After a ':'
# (a task path, any project prefix: Gradle resolves `:sh:` to `:shared:`) also a mere prefix of the name, `:shared:integ`,
# matched without regard to case.
ABBR = re.compile(r"i(?:n(?:t(?:e(?:g(?:r(?:a(?:t(?:i(?:on?)?)?)?)?)?)?)?)?)?(?:T|-t)(?:e(?:st?)?)?")
PATH = re.compile(r"i(?:n(?:t(?:e(?:g(?:r(?:a(?:t(?:i(?:on?)?)?)?)?)?)?)?)?)?(?:-?t(?:e(?:st?)?)?)?", re.I)
def mentions(s):
    s = str(s)
    if re.search(r"integrationtest|critheavy|crburst|org\.gradle\.project|--project-prop", s, re.I): return True
    return any(ABBR.fullmatch(w) or ":" in w and PATH.fullmatch(w.rsplit(":", 1)[1])
               for w in re.split(r"[\s;&|()<>'\"=`]+", s))
def walk(o, path):  # (path, text) of every mapping key and scalar of the workflow
    if isinstance(o, dict):
        for k, v in o.items():
            yield path + (k,), k
            yield from walk(v, path + (k,))
    elif isinstance(o, list):
        for i, v in enumerate(o): yield from walk(v, path + (i,))
    else:
        yield path, o
hits = {}
for path, text in walk(d, ()):
    if not mentions(text): continue
    if len(path) == 5 and path[0] == "jobs" and path[2] == "steps" and path[4] == "run":
        hits.setdefault(path[1], []).append(path[3])
    else:
        errs.append("the integration task or a cr property outside a run step: %s" % "/".join(map(str, path)))
if set(hits) != set(WANT): errs.append("integrationTest runs in jobs %r, want integration and integration-crd" % sorted(hits))
if "defaults" in d: errs.append("workflow defaults (shell or directory of the integration steps)")
for name, want in WANT.items():
    j = jobs.get(name)
    if j is None:
        errs.append("no %s job" % name); continue
    steps = j.get("steps", [])
    if "continue-on-error" in j: errs.append(name + ": job continue-on-error")
    if "defaults" in j: errs.append(name + ": job defaults")
    g = hits.get(name, [])
    if len(g) != 1:
        errs.append("job %s mentions integrationTest in %d steps, want 1" % (name, len(g))); continue
    st = steps[g[0]]
    if st.get("run", "").strip() != want: errs.append("job %s runs %r, want exactly %r" % (name, st.get("run", "").strip(), want))
    if (st.get("env") or {}).get("CRD_BIN") != BIN: errs.append("%s: integrationTest without CRD_BIN=%s" % (name, BIN))
    b = [i for i, s in enumerate(steps) if str(s.get("run", "")).strip() == BUILD]
    go = [i for i, s in enumerate(steps) if str(s.get("uses", "")).startswith("actions/setup-go@")]
    if len(b) != 1 or b[0] > g[0] or len(go) != 1 or go[0] > b[0]:
        errs.append("%s does not set up Go and build crd once before its integration tests" % name)
    for i in go + b + g:
        s = steps[i]
        if s.get("if") not in IFOK[name]: errs.append("%s step %r has if %r" % (name, s.get("name"), s.get("if")))
        for k in ("continue-on-error", "shell", "working-directory"):
            if k in s: errs.append("%s step %r has %s" % (name, s.get("name"), k))
for name, n in PARTS.items():
    j = jobs.get(name) or {}
    if j.get("strategy") != {"fail-fast": False, "matrix": {"shard": list(range(1, n + 1))}}:
        errs.append("%s strategy is %r, want the parts 1..%d and fail-fast off" % (name, j.get("strategy"), n))
    for k in ("if", "needs", "defaults", "continue-on-error"):
        if k in j: errs.append("%s job has %s" % (name, k))
    t = j.get("timeout-minutes")
    if type(t) is not int or not 0 < t < 55: errs.append("%s timeout-minutes %r, want below the gate's 55" % (name, t))
# upload-artifact@v4 refuses a name the run already has: each part uploads under a name of its own, the jobs as well
ups = [(name, str((s.get("with") or {}).get("name"))) for name, j in jobs.items() for s in j.get("steps", [])
       if str(s.get("uses", "")).startswith("actions/upload-artifact@")]
for name, a in ups:
    if name in PARTS and not a.endswith("-${{ matrix.shard }}"): errs.append("%s uploads %r from every part" % (name, a))
if len({a for _, a in ups}) != len(ups): errs.append("two uploads share a name: %r" % ups)
if [n for n, _ in ups].count("integration-crd") != 2: errs.append("integration-crd does not upload its reports and its diagnostics")
u = [st for st in (jobs.get("unit") or {}).get("steps", []) if "desktopTest" in str(st.get("run", ""))]
if len(u) != 1 or u[0]["run"].strip() != UNIT or set(u[0]) != {"name", "run"}: errs.append("unit does not run exactly %r: %r" % (UNIT, u))
c = jobs.get("integration-crd")
if c is not None:
    if "if" in c: errs.append("integration-crd job has an if")
    if "needs" in c: errs.append("integration-crd job has needs")
    t = c.get("timeout-minutes")
    if type(t) is not int or not 0 < t < 55: errs.append("integration-crd timeout-minutes %r, want below the gate's 55" % (t,))
for p in sys.argv[2:]:
    if os.path.exists(p) and re.search(r"critheavy|crburst", open(p).read(), re.I): errs.append(p + " sets a cr property")
print("OK" if not errs else "; ".join(errs))
PY
  )
}
ts=$(tests_yml_split "$(cd "$WFDIR" && pwd)/tests.yml")
bad=0; [ "$ts" = OK ] || bad=1; out="$ts"; check tests_yml_integration_split "$bad" "$ts"
# The check above against edited copies of tests.yml (written through PyYAML, so each stays valid YAML): the copy
# without an edit passes, every edit fails.
ymut() { # edit -> $TMP/fx-tests.yml
  (cd "$TMP" && python3 - "$(cd "$WFDIR" && pwd)/tests.yml" "$TMP/fx-tests.yml" "$1" <<'PY'
import sys, yaml
d = yaml.safe_load(open(sys.argv[1])); m = sys.argv[3]; j = d["jobs"]
def it(job): return next(s for s in j[job]["steps"] if "integrationTest" in str(s.get("run", "")))
if m.startswith("step:"): j["integration"]["steps"].append({"name": "Extra", "run": m[5:]})
elif m == "narrowed": it("integration-crd")["run"] += " --tests '*CrdEvIntegrationTest'"
elif m == "tolerated": it("integration-crd")["run"] += " || true"
elif m == "set+e": it("integration")["run"] = "set +e\n" + it("integration")["run"] + "\nexit 0"
elif m == "if-false": it("integration")["if"] = False
elif m == "part-lost": j["integration"]["strategy"]["matrix"]["shard"].pop()
elif m == "unit-part-lost": j["unit"]["strategy"]["matrix"]["shard"].pop(0)
elif m == "part-excluded": j["unit"]["strategy"]["matrix"]["exclude"] = [{"shard": 2}]
elif m == "unit-narrowed": next(s for s in j["unit"]["steps"] if "desktopTest" in str(s.get("run", "")))["run"] += " --tests '*A*'"
elif m == "unit-gone": del j["unit"]
elif m == "crd-part-1-only": j["integration-crd"]["strategy"]["matrix"]["shard"] = [1]
elif m == "crd-part-2-only": j["integration-crd"]["strategy"]["matrix"]["shard"] = [2]
elif m == "crd-part-twice": j["integration-crd"]["strategy"]["matrix"]["shard"] = [1, 1]
elif m == "crd-part-extra": j["integration-crd"]["strategy"]["matrix"]["shard"].append(3)
elif m == "crd-part-excluded": j["integration-crd"]["strategy"]["matrix"]["exclude"] = [{"shard": 2}]
elif m == "crd-no-matrix": del j["integration-crd"]["strategy"]
elif m == "crd-fail-fast": j["integration-crd"]["strategy"]["fail-fast"] = True
elif m == "crd-count": it("integration-crd")["run"] = it("integration-crd")["run"].replace("/2", "/3")
elif m == "crd-one-value": it("integration-crd")["run"] = it("integration-crd")["run"].replace("${{ matrix.shard }}", "1")
elif m == "crd-no-shard": it("integration-crd")["run"] = it("integration-crd")["run"].split(" -PtestShard")[0]
elif m == "crd-count-and-matrix":
    j["integration-crd"]["strategy"]["matrix"]["shard"] = [1, 2, 3]
    it("integration-crd")["run"] = it("integration-crd")["run"].replace("/2", "/3")
elif m == "crd-if": j["integration-crd"]["if"] = "matrix.shard == 1"
elif m == "crd-needs": j["integration-crd"]["needs"] = ["unit"]
elif m == "crd-continue-on-error": j["integration-crd"]["continue-on-error"] = "${{ matrix.shard == 2 }}"
elif m == "crd-step-continue-on-error": it("integration-crd")["continue-on-error"] = True
elif m == "crd-no-timeout": del j["integration-crd"]["timeout-minutes"]
elif m == "crd-no-bin": del it("integration-crd")["env"]
elif m in ("crd-artifact-shared", "crd-artifact-of-integration"):
    for s in j["integration-crd"]["steps"]:
        if "upload-artifact" in str(s.get("uses", "")):
            n = s["with"]["name"]
            s["with"]["name"] = n.replace("-${{ matrix.shard }}", "") if m == "crd-artifact-shared" else n.replace("-crd-", "-")
elif m == "crd-no-upload": j["integration-crd"]["steps"] = [s for s in j["integration-crd"]["steps"] if "upload-artifact" not in str(s.get("uses", ""))]
elif m == "job-env": j["integration"].setdefault("env", {})["ORG_GRADLE_PROJECT_crBurst"] = "true"
elif m != "control": sys.exit("unknown edit " + m)
yaml.safe_dump(d, open(sys.argv[2], "w"), sort_keys=False)
PY
  )
}
ymut control; cp "$TMP/fx-tests.yml" "$TMP/fx-tests.control.yml"
r=$(tests_yml_split "$TMP/fx-tests.yml"); bad=0; [ "$r" = OK ] || bad=1
out="$r"; check "tests_yml_integration_split_mutant[control]" "$bad" "the unedited copy fails: $r"
for m in "step:./gradlew :shared:integ" "step:./gradlew :shared:integration" "step:./gradlew :sh:iT" \
    "step:./gradlew :sha:integTest" "step:./gradlew :shared:INTEG" "step:./gradlew integration-test" \
    "step:./gradlew iT" narrowed tolerated set+e if-false job-env \
    part-lost unit-part-lost part-excluded unit-narrowed unit-gone \
    crd-part-1-only crd-part-2-only crd-part-twice crd-part-extra crd-part-excluded crd-no-matrix crd-fail-fast \
    crd-count crd-one-value crd-no-shard crd-count-and-matrix crd-if crd-needs crd-continue-on-error \
    crd-step-continue-on-error crd-no-timeout crd-no-bin crd-artifact-shared crd-artifact-of-integration crd-no-upload; do
  ymut "$m"; r=$(tests_yml_split "$TMP/fx-tests.yml"); bad=0
  if [ "$r" = OK ] || cmp -s "$TMP/fx-tests.control.yml" "$TMP/fx-tests.yml"; then bad=1; fi
  out="$r"; check "tests_yml_integration_split_mutant[$m]" "$bad" "edit accepted or not applied: $r"
done

# The class filter of :shared:integrationTest (B2 C0i-5) is pinned word for word: one list `crdHeavy` read by both
# -PcrItHeavy=false (exclude) and =only (include), P5 out without -PcrBurst=true, a typo fails, and no other test filter
# or cr property. A second list or an extra pattern in one branch would drop classes from CI unseen. The block is
# looked for in the task's own body, taken by matching braces in the source without its comments (a block inside
# `/* … */` is none) and at the top level of that body (inside `if (…) { … }` or `run { … }` it might not run), and
# the body has no `return` at its top level. No other test filter (case does not matter: `setExcludePatterns`,
# `excludeTest`, `filter { … }`, `useJUnit { excludeCategories … }`, `isFailOnNoMatchingTests`) anywhere in
# shared/build.gradle.kts or the root build.gradle.kts; and in the task's body, in any block that configures all Test
# tasks or integrationTest by name (`withType<Test>`, `withType<AbstractTestTask>`, also with a package,
# `named("integrationTest")`, `findByName(…)`, `tasks["integrationTest"]`, `integrationTest.get()`, `tasks.matching`,
# `tasks.named { … }`, …, the calls chained on the lines below it included) and anywhere in the root build.gradle.kts, no
# class-file filter (`exclude(…)`, `exclude { … }`, `include…`, also qualified as `this.exclude(…)` or through
# `excludes.add(…)`/`getExcludes()`), `onlyIf`, `enabled =`/`setEnabled(…)`, `ignoreFailures` (failed tests, green job)
# or other `testClassesDirs` either. Known limits: a filter set through a script plugin, an init script, a helper
# function or a local variable defined elsewhere in the file, `gradle.taskGraph.whenReady`, a block typed by another
# supertype or interface of Test (`withType<Task>`, `withType<PatternFilterable>`) or a task looked up by path
# (`getByPath(…)`) is not seen.
cat > "$TMP/kts.py" <<'PY'
import re

def kts_strip(text):
    """(code, mask) of a Kotlin script: code = the text with its comments blanked (newlines kept); mask = code with the
    contents of string and char literals (templates included) blanked too, so its braces are the code's own."""
    code, mask, n, i = list(text), list(text), len(text), 0
    stack, tdepth = ["c"], []  # c code, s "string", r """raw""", t ${template} (its brace depth in tdepth)
    def blank(a, b, keep):
        for k in range(a, min(b, n)):
            if text[k] != "\n":
                mask[k] = " "
                if not keep: code[k] = " "
    while i < n:
        st, ch = stack[-1], text[i]
        if st in "ct":
            if text.startswith("//", i):
                j = text.find("\n", i); j = n if j < 0 else j
                blank(i, j, False); i = j; continue
            if text.startswith("/*", i):  # Kotlin block comments nest
                d, j = 1, i + 2
                while j < n and d:
                    if text.startswith("/*", j): d, j = d + 1, j + 2
                    elif text.startswith("*/", j): d, j = d - 1, j + 2
                    else: j += 1
                blank(i, j, False); i = j; continue
            if "t" in stack: blank(i, i + 1, True)
            if text.startswith('"""', i): stack.append("r"); i += 3; continue
            if ch == '"': stack.append("s"); i += 1; continue
            if ch == "'":
                m = re.match(r"'(?:\\.|[^\\'\n])*'", text[i:])
                if m: blank(i + 1, i + len(m.group()) - 1, True); i += len(m.group()); continue
            if st == "t" and ch == "{": tdepth[-1] += 1
            if st == "t" and ch == "}":
                if tdepth[-1] == 0: stack.pop(); tdepth.pop()
                else: tdepth[-1] -= 1
            i += 1; continue
        if st == "s" and ch == "\\": blank(i, i + 2, True); i += 2; continue
        if st == "s" and ch == '"': stack.pop(); i += 1; continue
        if st == "r" and text.startswith('"""', i):
            j = i
            while j < n and text[j] == '"': j += 1
            blank(i, j - 3, True); stack.pop(); i = j; continue
        if text.startswith("${", i): blank(i, i + 2, True); stack.append("t"); tdepth.append(0); i += 2; continue
        blank(i, i + 1, True); i += 1
    return "".join(code), "".join(mask)

def kts_lines(text):
    """[(code line, brace depth at its start)] of a Kotlin script."""
    code, mask = kts_strip(text)
    out, d = [], 0
    for c, m in zip(code.split("\n"), mask.split("\n")):
        out.append((c, d)); d += m.count("{") - m.count("}")
    return out

def kts_block(lines, i):
    """Index range of the lines of the block line i opens (only line i when it opens none)."""
    d = lines[i][1]
    for j in range(i, len(lines)):
        if (lines[j + 1][1] if j + 1 < len(lines) else 0) <= d: return range(i, j + 1)
    return range(i, len(lines))
PY
crd_heavy_pinned() { # shared/build.gradle.kts root/build.gradle.kts
  python3 - "$TMP/kts.py" "$1" "$2" <<'PY'
import re, sys
exec(open(sys.argv[1]).read())
lines, root = kts_lines(open(sys.argv[2]).read()), kts_lines(open(sys.argv[3]).read())
HEAD = "val integrationTest by tasks.registering(Test::class) {"
# The CI parts (-PtestShard): the class that decides a part and the one place that applies it, word for word. The verdict
# depends on the class name, n and the seconds, the same in all parts of a commit, so the parts 1..n take every class
# once; the seconds (not pinned, see crd_heavy_parts) only balance.
SHARD = """class TestShard(private val index: Int, count: Int, seconds: List<Map<String, Int>>) : Spec<FileTreeElement>, java.io.Serializable {
private val parts = count
private val placed = HashMap<String, Int>().also { placed ->
for (group in seconds) {
val load = IntArray(count)
for ((name, s) in group.entries.sortedWith(compareBy({ -it.value }, { it.key }))) {
val part = load.indices.minByOrNull { load[it] }!!
placed[name] = part; load[part] += s
}
}
}
override fun isSatisfiedBy(file: FileTreeElement): Boolean {
if (file.isDirectory) return false
val name = file.name.removeSuffix(".class").substringBefore('$')
return (placed[name] ?: Math.floorMod(name.hashCode(), parts)) != index - 1
}
}
providers.gradleProperty("testShard").orNull?.let { shard ->
val m = Regex("([1-9])/([1-9])").matchEntire(shard) ?: throw GradleException("-PtestShard=$shard: want <i>/<n>")
val (index, count) = m.destructured.let { (i, n) -> i.toInt() to n.toInt() }
if (index > count) throw GradleException("-PtestShard=$shard: part $index of $count")
tasks.withType<Test>().configureEach { exclude(TestShard(index, count, testSeconds)) }
}""".split("\n")
BLOCK = ['val crdHeavy = listOf("*CmdCrdIntegrationTest", "*CrdEvIntegrationTest", "*CrdNetPathIntegrationTest", "*InputCrdIntegrationTest", "*PathCrdIntegrationTest", "*StartCrdIntegrationTest", "*TermCrdIntegrationTest", "*TxCrdIntegrationTest", "*TxHandoverIntegrationTest")',
         'if (providers.gradleProperty("crBurst").orNull != "true") filter.excludeTestsMatching("*TxBurstMeasureTest")',
         'when (val heavy = providers.gradleProperty("crItHeavy").orNull) {',
         'null, "true" -> {}',
         '"false" -> crdHeavy.forEach { filter.excludeTestsMatching(it) }',
         '"only" -> crdHeavy.forEach { filter.includeTestsMatching(it) }',
         'else -> throw GradleException("-PcrItHeavy=$heavy: want true (default), false or only")',
         '}']
DEPTH = [1, 1, 1, 2, 2, 2, 2, 2]  # relative to the task's own line
# any test filter, any case (a getter, setter or Groovy-style call alike)
FILTER = re.compile(r"testsmatching|includepatterns|excludepatterns|(?:include|exclude)test\b|failonnomatchingtests"
                    r"|(?<![.\w])filter\b|categories|scanfortestclasses|crdheavy|critheavy|crburst", re.I)
# class-file filters and switches of a Test task (only where a Test task is configured: fileTree { include(…) } is fine)
# also qualified (`this.exclude(…)`, `).exclude(…)`, `it.enabled =`) and as accessors (`setEnabled(…)`, `excludes.add(…)`,
# `getExcludes().add(…)`)
TASKWIDE = re.compile(r"(?<!\w)(?:get|set)?(?:ex|in)cludes?\s*(?:[({=.]|\+=)|onlyif|(?<!\w)(?:is|set)?enabled\s*[=(]"
                      r"|ignorefailures|testclassesdirs", re.I)
TYPE = r"(?:[\w.]+\.)?(?:Test|AbstractTestTask)"  # a package before the type is the same type
TESTTASK = re.compile(r"withType\s*(?:<\s*" + TYPE + r"\s*>|\(\s*" + TYPE + r"::class)"
                      r"|(?:named|getByName|findByName|withName|getAt)\s*(?:<[^>]*>)?\s*\(\s*\"integrationTest\""
                      r"|\btasks\s*\[\s*\"integrationTest\"|\bintegrationTest\s*(?:\??\.|\{)"
                      r"|\btasks\s*\.\s*(?:(?:matching|all|configureEach|whenTaskAdded)\b|named\s*\{)")
errs = []
heads = [i for i, (c, d) in enumerate(lines) if c.strip() == HEAD and d == 0]
if len(heads) != 1:
    errs.append("the integrationTest task is not registered once at the top level of the file (%d)" % len(heads))
    body, block = range(0), range(0)
else:
    body = kts_block(lines, heads[0])
    code = [(k, c.strip(), d - lines[heads[0]][1]) for k, (c, d) in enumerate(lines) if k in body and c.strip()]
    at = [x for x in range(len(code)) if [c for _, c, _ in code[x:x + len(BLOCK)]] == BLOCK]
    if len(at) != 1:
        errs.append("the crdHeavy filter block is not in the integrationTest task once word for word (%d)" % len(at))
        block = range(0)
    else:
        blk = code[at[0]:at[0] + len(BLOCK)]
        if [d for _, _, d in blk] != DEPTH: errs.append("the crdHeavy filter block is not at the top level of the task")
        block = range(blk[0][0], blk[-1][0] + 1)
    errs += ["a return at the top level of the integrationTest task: %r" % c for _, c, d in code
             if d == 1 and re.search(r"\breturn\b", c)]
full = [(k, c.strip(), d) for k, (c, d) in enumerate(lines) if c.strip()]
at = [x for x in range(len(full)) if [c for _, c, _ in full[x:x + len(SHARD)]] == SHARD]
shard = set()
if len(at) != 1 or full[at[0]][2] != 0:
    errs.append("the TestShard block is not at the top level of the file once word for word (%d)" % len(at))
else:
    shard = set(range(full[at[0]][0], full[at[0] + len(SHARD) - 1][0] + 1))
if len(re.findall(r"testshard", "\n".join(c for k, (c, _) in enumerate(lines) if k not in shard), re.I)):
    errs.append("testShard used outside its block")
wide = set(body)
src = "\n".join(c for c, _ in lines)
for m in TESTTASK.finditer(src):
    j = src.count("\n", 0, m.end())
    while True:  # the call may go on below: `\n    .configureEach { … }`, `\n) { … }`
        r = kts_block(lines, j); wide |= set(r); j = r[-1] + 1
        while j < len(lines) and not lines[j][0].strip(): j += 1
        if j == len(lines) or not re.match(r"\s*(?:\)|\??\.)", lines[j][0]): break
bad = [c.strip() for k, (c, _) in enumerate(lines) if k not in block and k not in shard and FILTER.search(c)]
bad += [c.strip() for k, (c, _) in enumerate(lines) if k in wide and k not in block and k not in shard and TASKWIDE.search(c)
        and c.strip() not in ("testClassesDirs = compilation.output.classesDirs",)]
if bad: errs.append("another test filter or cr property: %r" % bad)
bad = [c.strip() for c, _ in root if FILTER.search(c) or TASKWIDE.search(c)]
if bad: errs.append("a test filter in the root build.gradle.kts: %r" % bad)
print("OK" if not errs else "; ".join(errs))
PY
}
r=$(crd_heavy_pinned "$SHARED_BUILD" "$ROOT_BUILD"); bad=0; [ "$r" = OK ] || bad=1; out="$r"; check crd_heavy_filter_pinned "$bad" "$r"

# Every pattern of crdHeavy names exactly one class file `<Name>.kt` under desktopIntegrationTest, and no other file
# there has a name the pattern matches (`*Name` is a suffix: `FooTxCrdIntegrationTest` would move to the heavy job,
# `TxHandoverIntegrationTests` would stay in the job `integration` and push it past the gate). Until round 2 brings the first
# of them no file matches and the check is pending; from the first one on it holds in full. The list is read from the
# source without its comments (a list in a comment is no list).
crd_heavy_classes() { # build.gradle.kts integration-source-dir -> OK | PENDING | errors
  python3 - "$TMP/kts.py" "$1" "$2" <<'PY'
import fnmatch, os, re, sys
exec(open(sys.argv[1]).read())
m = re.search(r"val crdHeavy = listOf\(([^)]*)\)", kts_strip(open(sys.argv[2]).read())[0])
pats = re.findall(r'"([^"]*)"', m.group(1)) if m else []
errs = [] if pats else ["no crdHeavy list"]
for p in pats:
    if not re.fullmatch(r"\*[A-Z][A-Za-z0-9]*", p): errs.append("pattern %r is not *ClassName" % p)
stems = sorted(os.path.splitext(f)[0] for _, _, fs in os.walk(sys.argv[3]) for f in fs if f.endswith(".kt"))
hit = {p: [s for s in stems if fnmatch.fnmatchcase(s, p)] for p in pats}
if not errs and not any(hit.values()): print("PENDING"); sys.exit()
for p, h in hit.items():
    if h != [p[1:]]: errs.append("pattern %s matches files %r, want exactly %s.kt" % (p, h, p[1:]))
print("OK" if not errs else "; ".join(errs))
PY
}
r=$(crd_heavy_classes "$SHARED_BUILD" "$IT_SRC"); bad=0
case "$r" in OK) n=crd_heavy_classes ;; PENDING) n="crd_heavy_classes pending (kolo 2)" ;; *) n=crd_heavy_classes; bad=1 ;; esac
out="$r"; check "$n" "$bad" "$r"
# The two checks above against fixtures (the real tree is pending until round 2): file sets and mutated filters.
fx() { rm -rf "${TMP:?}/fx"; mkdir -p "$TMP/fx/a/b"; local f; for f in "$@"; do : > "$TMP/fx/$f"; done; }
H="CmdCrdIntegrationTest.kt CrdEvIntegrationTest.kt CrdNetPathIntegrationTest.kt a/InputCrdIntegrationTest.kt a/PathCrdIntegrationTest.kt a/StartCrdIntegrationTest.kt a/TermCrdIntegrationTest.kt a/TxCrdIntegrationTest.kt a/b/TxHandoverIntegrationTest.kt"
for c in "PENDING|" "PENDING|CrdIntegrationTest.kt a/CrdFixture.kt" "OK|$H" "OK|$H CrdIntegrationTest.kt" \
    "FAIL|CrdEvIntegrationTest.kt" "FAIL|CmdCrdIntegrationTest.kt CrdEvIntegrationTest.kt CrdNetPathIntegrationTest.kt InputCrdIntegrationTest.kt PathCrdIntegrationTest.kt StartCrdIntegrationTest.kt TermCrdIntegrationTest.kt TxCrdIntegrationTest.kt TxHandoverIntegrationTests.kt" \
    "FAIL|$H FooTxCrdIntegrationTest.kt" "FAIL|$H a/CrdEvIntegrationTest.kt" "FAIL|TxHandoverIntegrationTestX.kt FooCrdEvIntegrationTest.kt" \
    "FAIL|CmdCrdIntegrationTest.kt CrdEvIntegrationTest.kt CrdNetPathIntegrationTest.kt InputCrdIntegrationTest.kt PathCrdIntegrationTest.kt StartCrdIntegrationTest.kt TermCrdIntegrationTest.kt TxCrdIntegrationTest.kt FooTxHandoverIntegrationTest.kt"; do
  want=${c%%|*}; fx ${c#*|}
  r=$(crd_heavy_classes "$SHARED_BUILD" "$TMP/fx"); bad=0
  case "$want" in FAIL) case "$r" in OK|PENDING) bad=1 ;; esac ;; *) [ "$r" = "$want" ] || bad=1 ;; esac
  out="$r"; check "crd_heavy_classes_fixture[${c#*|}]" "$bad" "want $want, got $r"
done
# No part of integration-crd is empty: the heavy classes have a map of their own in testSeconds, and TestShard gives the
# first n classes of a map to n different parts, so n listed classes that exist are enough. A listed class without a file
# must take no room (the filterKeys behind the map). Gradle fails an empty part too ("No tests found"), but only on GHA.
crd_heavy_parts() { # build.gradle.kts integration-source-dir parts -> OK | errors
  python3 - "$TMP/kts.py" "$1" "$2" "$3" <<'PY'
import os, re, sys
exec(open(sys.argv[1]).read())
code, n = kts_strip(open(sys.argv[2]).read())[0], int(sys.argv[4])
heavy = {p.lstrip("*") for p in re.findall(r'"([^"]*)"', re.search(r"val crdHeavy = listOf\(([^)]*)\)", code).group(1))}
m = re.search(r"^val testSeconds = listOf\((.*?)^class TestShard\(", code, re.S | re.M)
maps = [] if m is None else re.split(r"\bmapOf\(", m.group(1))[1:]
DROP = ').filterKeys { file("src/desktopIntegrationTest/kotlin/com/clauderemote/integration/$it.kt").exists() }'
here = os.path.join(sys.argv[3], "kotlin/com/clauderemote/integration")
errs = []
own = [x for x in maps if any('"%s"' % h in x for h in heavy)]
if len(own) != 1: errs.append("the heavy classes are in %d maps of testSeconds, want one of their own" % len(own))
else:
    names = [k for k, s in re.findall(r'"(\w+)" to (\d+)', own[0]) if int(s) > 0]
    there = [k for k in names if os.path.exists(os.path.join(here, k + ".kt"))]
    if set(there) - heavy: errs.append("classes of another job in the map of the heavy ones: %r" % sorted(set(there) - heavy))
    if len(set(there) & heavy) < n: errs.append("%d heavy classes with a time, want at least one for each of %d parts" % (len(set(there) & heavy), n))
    if DROP not in own[0]: errs.append("a class without a file takes room in the balance")
print("OK" if not errs else "; ".join(errs))
PY
}
CRD_PARTS=$(python3 -c 'import sys, yaml; print(len(yaml.safe_load(open(sys.argv[1]))["jobs"]["integration-crd"]["strategy"]["matrix"]["shard"]))' "$WFDIR/tests.yml" 2>/dev/null)
r=$(crd_heavy_parts "$SHARED_BUILD" "$IT_SRC" "${CRD_PARTS:-0}"); bad=0; [ "$r" = OK ] && [ "${CRD_PARTS:-0}" -gt 1 ] || bad=1
out="$r"; check crd_heavy_parts "$bad" "parts ${CRD_PARTS:-none}: $r"
# kmut SRC OUT [OLD NEW]... : SRC with each OLD (found exactly once) replaced by NEW; an empty OLD appends NEW
kmut() {
  python3 - "$@" <<'PY'
import sys
src, out, *pairs = sys.argv[1:]
s = open(src).read()
for old, new in zip(pairs[::2], pairs[1::2]):
    if not old: s += new
    elif s.count(old) == 1: s = s.replace(old, new)
open(out, "w").write(s)
PY
}
# edits of the times: NAME|sed script (each must be refused, and must have changed the file)
for c in "one class left|/^    \"TermCrdInt/,/^).filterKeys/{/^)/!d};/^).filterKeys/i\\    \"TermCrdIntegrationTest\" to 655," \
    "no heavy times|/^    \"TermCrdInt/,/^).filterKeys/{/^)/!d}" \
    "a heavy class among the others|s/^    \"SshTransportIntegrationTest\" to 443,/    \"TermCrdIntegrationTest\" to 655,&/" \
    "another class among the heavy ones|s/^    \"TermCrdIntegrationTest\" to 655,/    \"CrdIntegrationTest\" to 81,&/" \
    "zero times|/^    \"TermCrdInt/,/^).filterKeys/s/ to [0-9]*/ to 0/g" \
    "a missing class takes room|s/^)\.filterKeys .*/))/"; do
  sed "${c#*|}" "$SHARED_BUILD" > "$TMP/fx-build.gradle.kts"
  r=$(crd_heavy_parts "$TMP/fx-build.gradle.kts" "$IT_SRC" 2); bad=0
  if [ "$r" = OK ] || [ -z "$r" ] || cmp -s "$SHARED_BUILD" "$TMP/fx-build.gradle.kts"; then bad=1; fi
  out="$r"; check "crd_heavy_parts_mutant[${c%%|*}]" "$bad" "edit accepted or not applied: $r"
done
fx; r=$(crd_heavy_parts "$SHARED_BUILD" "$TMP/fx" 2); bad=0; case "$r" in OK|"") bad=1 ;; esac
out="$r"; check "crd_heavy_parts_mutant[classes without files]" "$bad" "accepted: $r"
# a list in a comment is no list: the real one still holds
kmut "$SHARED_BUILD" "$TMP/fx-build.gradle.kts" '    val crdHeavy = listOf(' $'    // val crdHeavy = listOf("*Nope")\n    val crdHeavy = listOf('
fx $H; r=$(crd_heavy_classes "$TMP/fx-build.gradle.kts" "$TMP/fx"); bad=0
if [ "$r" != OK ] || cmp -s "$SHARED_BUILD" "$TMP/fx-build.gradle.kts"; then bad=1; fi
out="$r"; check "crd_heavy_classes_mutant[a list in a comment]" "$bad" "want OK, got $r"
for m in 's/"\*TxHandoverIntegrationTest")/"*TxHandoverIntegrationTests")/' 's/excludeTestsMatching(it) }/excludeTestsMatching(it); filter.excludeTestsMatching("*CrdIntegrationTest") }/' \
    's/"only" -> crdHeavy\.forEach/"only" -> crdHeavy.drop(1).forEach/' 's/orNull != "true") filter/orNull == "true") filter/' \
    's/^\(\s*\)else -> throw .*/\1else -> {}/' 's/^\(\s*val integrationTest by.*\)/\1\n    filter.isFailOnNoMatchingTests = false/'; do
  sed "$m" "$SHARED_BUILD" > "$TMP/fx-build.gradle.kts"
  r=$(crd_heavy_pinned "$TMP/fx-build.gradle.kts" "$ROOT_BUILD"); bad=0
  if [ "$r" = OK ] || cmp -s "$SHARED_BUILD" "$TMP/fx-build.gradle.kts"; then bad=1; fi
  out="$r"; check "crd_heavy_filter_pinned_mutant[$m]" "$bad" "mutant accepted or not applied: $r"
done
# R-N1/G1/G2 (C0i-5 review): the same with edits a word-for-word pin of the block did not see. NAME|file|OLD|NEW…
T='    useJUnit()'; B='    val crdHeavy = listOf('; E=$'false or only")\n    }\n'
kcase() { # name shared|root old new [old new]...
  local name="$1" which="$2"; shift 2
  local src="$SHARED_BUILD"; [ "$which" = root ] && src="$ROOT_BUILD"
  kmut "$src" "$TMP/fx-$which.gradle.kts" "$@"
  if [ "$which" = root ]; then r=$(crd_heavy_pinned "$SHARED_BUILD" "$TMP/fx-root.gradle.kts")
  else r=$(crd_heavy_pinned "$TMP/fx-shared.gradle.kts" "$ROOT_BUILD"); fi
  bad=0; if [ "$r" = OK ] || cmp -s "$src" "$TMP/fx-$which.gradle.kts"; then bad=1; fi
  out="$r"; check "crd_heavy_filter_pinned_mutant[$name]" "$bad" "mutant accepted or not applied: $r"
}
kcase setExcludePatterns shared "$T" "$T"$'\n    filter.setExcludePatterns("*CrdIntegrationTest")'
kcase excludeTest shared "$T" "$T"$'\n    filter.excludeTest("com.clauderemote.integration.CrdIntegrationTest", null)'
kcase "apply setIncludePatterns" shared "$T" "$T"$'\n    filter.apply { setIncludePatterns("*Light*") }'
kcase "excludeTest through a local" shared "$T" "$T"$'\n    val f = this.filter\n    f.excludeTest("com.clauderemote.integration.CrdIntegrationTest", null)'
kcase "another filter property" shared "$T" "$T"$'\n    filter.isFailOnNoDiscoveredTests = false'
kcase "filter block" shared "$T" "$T"$'\n    filter { includeTestsMatching("*Light*") }'
kcase "exclude(pattern)" shared "$T" "$T"$'\n    exclude("**/TxCrdIntegrationTest*")'
kcase "exclude {}" shared "$T" "$T"$'\n    exclude { it.name.startsWith("TxCrd") }'
kcase excludeCategories shared "$T" '    useJUnit { excludeCategories("com.clauderemote.Heavy") }'
kcase onlyIf shared "$T" "$T"$'\n    onlyIf { System.getenv("CI") == null }'
kcase "enabled =" shared "$T" "$T"$'\n    enabled = providers.environmentVariable("GITHUB_ACTIONS").orNull == null'
kcase "return before the block" shared "$B" $'    if (System.getenv("CI") != null) return@registering\n'"$B"
kcase "block in /* */" shared "$B" $'    /*\n'"$B" "$E" "$E"$'    */\n'
kcase "block in if {}" shared "$B" $'    if (System.getenv("GITHUB_ACTIONS") == null) {\n'"$B" "$E" "$E"$'    }\n'
kcase "block in run {}" shared "$B" $'    run {\n'"$B" "$E" "$E"$'    }\n'
kcase "withType<Test> filter" shared "" $'\ntasks.withType<Test>().configureEach { exclude("**/TxCrd*") }\n'
kcase "named integrationTest onlyIf" shared "" $'\ntasks.named("integrationTest") { onlyIf { false } }\n'
kcase "root excludeTestsMatching" root '        environment.remove("TMUX_PANE")' $'        environment.remove("TMUX_PANE")\n        filter.excludeTestsMatching("*TxCrdIntegrationTest")'
kcase "root setIncludePatterns" root '        environment.remove("TMUX_PANE")' $'        environment.remove("TMUX_PANE")\n        filter.setIncludePatterns("*Light*")'
kcase "root exclude(pattern)" root '        environment.remove("TMUX_PANE")' $'        environment.remove("TMUX_PANE")\n        exclude("**/TxCrdIntegrationTest*")'
# RC16-1/RC16-2 (C16 review): qualified and accessor forms, and more ways to reach the task; each branch has a case.
R='        environment.remove("TMUX_PANE")'
kcase "this.exclude" shared "$T" "$T"$'\n    this.exclude("**/TxCrdIntegrationTest*")'
kcase "this.enabled =" shared "$T" "$T"$'\n    this.enabled = false'
kcase "setEnabled(false)" shared "$T" "$T"$'\n    setEnabled(false)'
kcase "isEnabled =" shared "$T" "$T"$'\n    isEnabled = false'
kcase "excludes.add" shared "$T" "$T"$'\n    this.excludes.add("**/TxCrdIntegrationTest*")'
kcase "getExcludes().add" shared "$T" "$T"$'\n    getExcludes().add("**/TxCrdIntegrationTest*")'
kcase "setExcludes" shared "$T" "$T"$'\n    setExcludes(listOf("**/TxCrd*"))'
kcase "excludes =" shared "$T" "$T"$'\n    excludes = setOf("**/TxCrd*")'
kcase "excludes +=" shared "$T" "$T"$'\n    excludes += "**/TxCrd*"'
kcase "withType<Test> this.exclude" shared "" $'\ntasks.withType<Test>().configureEach { this.exclude("**/TxCrdIntegrationTest*") }\n'
kcase "root this.exclude" root "$R" "$R"$'\n        this.exclude("**/TxCrdIntegrationTest*")'
kcase "root this.enabled =" root "$R" "$R"$'\n        if (name == "integrationTest") this.enabled = false'
kcase "root excludes.add" root "$R" "$R"$'\n        excludes.add("**/TxCrdIntegrationTest*")'
kcase 'tasks["integrationTest"]' shared "" $'\ntasks["integrationTest"].enabled = false\n'
kcase "integrationTest.get()" shared "" $'\nintegrationTest.get().onlyIf { false }\n'
kcase "withType<AbstractTestTask>" shared "" $'\ntasks.withType<AbstractTestTask>().configureEach { onlyIf { false } }\n'
kcase "withType<qualified Test>" shared "" $'\ntasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { exclude("**/TxCrd*") }\n'
kcase "withType(qualified Test::class)" shared "" $'\ntasks.withType(org.gradle.api.tasks.testing.Test::class.java) { exclude("**/TxCrd*") }\n'
kcase "getByName(…).exclude" shared "" $'\nafterEvaluate { tasks.getByName<Test>("integrationTest").exclude("**/TxCrdIntegrationTest*") }\n'
kcase "findByName(…)?.enabled" shared "" $'\ntasks.findByName("integrationTest")?.enabled = false\n'
# RV3G3-1..3 (round 3 check): a call chained or broken over lines, more ways to reach the task, ignoreFailures.
kcase "withType<Test>, chained on the next line" shared "" $'\ntasks.withType<Test>()\n    .configureEach { exclude("**/TxCrdIntegrationTest*") }\n'
kcase "named, chained on the next line" shared "" $'\ntasks.named("integrationTest")\n    .configure { enabled = false }\n'
kcase "getByName, chained on the next line" shared "" $'\nafterEvaluate {\n    tasks.getByName<Test>("integrationTest")\n        .exclude("**/TxCrdIntegrationTest*")\n}\n'
kcase "chained behind a comment and a block" shared "" $'\ntasks.withType<Test>()\n    // all\n\n    .matching {\n        true\n    }\n    ?.configureEach { onlyIf { false } }\n'
kcase "tasks, .matching on the next line" shared "" $'\ntasks\n    .matching { it.name == "integrationTest" }\n    .configureEach { enabled = false }\n'
kcase "named, argument on its own line" shared "" $'\ntasks.named(\n    "integrationTest"\n) { enabled = false }\n'
kcase "integrationTest.orNull?." shared "" $'\nintegrationTest.orNull?.enabled = false\n'
kcase "integrationTest?." shared "" $'\nintegrationTest?.configure { enabled = false }\n'
kcase "integrationTest {}" shared "" $'\nintegrationTest { enabled = false }\n'
kcase "tasks.named {}" shared "" $'\ntasks.named { it == "integrationTest" }.configureEach { enabled = false }\n'
kcase "withName" shared "" $'\ntasks.withName("integrationTest").enabled = false\n'
kcase "getAt" shared "" $'\ntasks.getAt("integrationTest").enabled = false\n'
kcase "ignoreFailures" shared "$T" "$T"$'\n    ignoreFailures = true'
kcase "root ignoreFailures" root "$R" "$R"$'\n        ignoreFailures = true'
kcase "a part that drops a class" shared "        val name = file.name.removeSuffix" $'        if (file.name.startsWith("TxCrd")) return true\n        val name = file.name.removeSuffix'
kcase "a part off by one" shared "!= index - 1" "!= index"
kcase "a second TestShard" shared "" $'\ntasks.withType<Test>().configureEach { exclude(TestShard(1, 2, testSeconds)) }\n'
# the chain ends with its own call: a fileTree filter in the next statement is no Test filter
kmut "$SHARED_BUILD" "$TMP/fx-shared.gradle.kts" "" $'\ntasks.withType<Test>()\n    .configureEach { maxHeapSize = "1g" }\n\nval kts = fileTree("src") {\n    include("**/*.kt")\n}\n'
r=$(crd_heavy_pinned "$TMP/fx-shared.gradle.kts" "$ROOT_BUILD"); bad=0
if [ "$r" != OK ] || cmp -s "$SHARED_BUILD" "$TMP/fx-shared.gradle.kts"; then bad=1; fi
out="$r"; check "crd_heavy_filter_pinned_mutant[fileTree after a chain is fine]" "$bad" "want OK, got $r"
# RC16-3: the older branches that had no case of their own.
BLK=$(sed -n '/^    val crdHeavy = listOf(/,/^    }$/p' "$SHARED_BUILD")
kcase "nested comment before the block" shared "$B" $'    /* x /* y */\n'"$B"
kcase "tasks.configureEach" shared "" $'\ntasks.configureEach { if (this is Test) exclude("**/TxCrd*") }\n'
kcase "tasks.all" shared "" $'\ntasks.all { if (this is Test) onlyIf { false } }\n'
kcase "tasks.matching" shared "" $'\ntasks.matching { it.name == "integrationTest" }.forEach { it.enabled = false }\n'
kcase "tasks.whenTaskAdded" shared "" $'\ntasks.whenTaskAdded { if (name == "integrationTest") enabled = false }\n'
kcase "testClassesDirs = files()" shared "$T" "$T"$'\n    testClassesDirs = files()'
kcase "isScanForTestClasses" shared "$T" "$T"$'\n    isScanForTestClasses = false'
kcase "task inside a block" shared 'val integrationTest by tasks.registering(Test::class) {' $'if (System.getenv("CI") == null) run {\nval integrationTest by tasks.registering(Test::class) {' "" $'\n}\n'
kcase "block moved to a later top-level block" shared "$BLK"$'\n' "" "" $'\nrun {\n'"$BLK"$'\n}\n'
kcase "block in run {} behind a template" shared "$B" $'    run { val s = "${"}"}"\n'"$B" "$E" "$E"$'    }\n'
kcase "block in run {} behind a char" shared "$B" $'    run { val c = \'}\'\n'"$B" "$E" "$E"$'    }\n'

if [ "${LIVE:-0}" = 1 ]; then
  LSHA=18faa58d38ab6afc09d86cc7d6af911ac3fd962f
  # Real run 42333770710 is the Tests run of this SHA; read-only API call, 60 s deadline.
  out=$(TESTS_GATE_POLL_SECONDS=2 timeout 90 bash "$GATE" "$LSHA" "$(cd "$HERE" && git config --get remote.origin.url | sed -E 's#.*github.com[:/]##; s#\.git$##')" 60 2>&1); rc=$?
  echo "live: exit $rc: $out"
  [ "$rc" -eq 0 ] || fail=1
fi
exit "$fail"
