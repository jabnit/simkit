#!/bin/bash
# =====================================================================================================
# SimKit batch validation on a licensed STAR-CCM+ installation, Linux (RHEL 7 and RHEL 9).
# Runs the same steps and writes the same PASTE_THIS.txt as tests/Run-SimKitTests.ps1 on Windows:
#   00 version, 01 test sim build (tests/BuildSimKitTestSim.java), 02 SimKitCalc self-check,
#   07 SimKit tools, 08 toolbar buttons, 09 short solver run (optional), 10-11 save as new run and tracker.
# Needs bash 4.2 or later, GNU coreutils, grep, sed, awk and tar, all standard on RHEL 7 and 9.
#
# Usage:
#   bash run-simkit-tests.sh --star /opt/Siemens/21.04.009 [--license 1999@licserver | /path/license.dat]
#        [--sim /path/real.sim] [--test-root ~/SimKitTest] [--np 1] [--star-args "-power -podkey XXX"]
#        [--run-solver] [--interactive] [--kit-source /path/_SIMKIT]
#   --star     launcher (.../star/bin/starccm+) or an installation root that contains star/bin/starccm+
#   --license  sets CDLMD_LICENSE_FILE for the STAR-CCM+ processes of this script only. The licence file is
#              never read or printed; its location is masked as <licence> in PASTE_THIS.txt and the archive.
# Output: <test-root>/results/PASTE_THIS.txt and <test-root>/simkit_test_results_<timestamp>.tar.gz
# =====================================================================================================
set -u
STAR=""; SIM=""; LICENSE=""; STAR_ARGS=""; TEST_ROOT="$HOME/SimKitTest"; NP=1
RUN_SOLVER=0; INTERACTIVE=0; KIT_SOURCE=""

die() { echo "ERROR: $*" >&2; exit 1; }
while [ $# -gt 0 ]; do
  case "$1" in
    --star) STAR="$2"; shift 2 ;;
    --sim) SIM="$2"; shift 2 ;;
    --license|--licence) LICENSE="$2"; shift 2 ;;
    --star-args) STAR_ARGS="$2"; shift 2 ;;
    --test-root) TEST_ROOT="$2"; shift 2 ;;
    --np) NP="$2"; shift 2 ;;
    --run-solver) RUN_SOLVER=1; shift ;;
    --interactive) INTERACTIVE=1; shift ;;
    --kit-source) KIT_SOURCE="$2"; shift 2 ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) die "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$STAR" ] || die "--star is required (launcher or installation root)"

STAMP=$(date +%Y%m%d-%H%M%S)
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
[ -n "$KIT_SOURCE" ] || KIT_SOURCE=$(dirname "$SCRIPT_DIR")
[ -f "$KIT_SOURCE/SimKit.java" ] || die "SimKit.java not found in kit source '$KIT_SOURCE'"
[ -z "$SIM" ] || [ -f "$SIM" ] || die "sim file not found: $SIM"

# ------------------------------------------------------------------ launcher
if [ -f "$STAR" ]; then
  LAUNCHER="$STAR"
elif [ -d "$STAR" ]; then
  LAUNCHER=$(find "$STAR" -path '*/star/bin/starccm+' -type f 2>/dev/null | head -n 1)
  [ -n "$LAUNCHER" ] || die "no star/bin/starccm+ found under $STAR"
else
  die "STAR-CCM+ path not found: $STAR"
fi

# ------------------------------------------------------------------ test share
if [ -e "$TEST_ROOT" ]; then
  mv "$TEST_ROOT" "${TEST_ROOT}_backup_${STAMP}" || die "cannot move the existing $TEST_ROOT"
  echo "Existing test share moved to ${TEST_ROOT}_backup_${STAMP}"
fi
RESULTS="$TEST_ROOT/results"
mkdir -p "$RESULTS" || die "cannot create $RESULTS"

log() { echo "$*"; echo "$*" >> "$RESULTS/script.log"; }

# invoke_star <name> <action> <args...> runs the launcher with SIMKIT_ACTION=<action> and sets RC to its exit code.
invoke_star() {
  local name="$1" action="$2"; shift 2
  local lg="$RESULTS/$name.log" t0 t1
  log "--- $name: starccm+ $*   (SIMKIT_ACTION='$action')"
  t0=$(date +%s)
  SIMKIT_ACTION="$action" "$LAUNCHER" "$@" > "$lg" 2>&1
  RC=$?
  t1=$(date +%s)
  log "    exit code $RC, $((t1 - t0)) s, log $lg"
}

log "SimKit batch validation  $STAMP"
log "launcher      : $LAUNCHER"
log "test sim      : ${SIM:-built by BuildSimKitTestSim.java}"
log "kit source    : $KIT_SOURCE"
log "test share    : $TEST_ROOT"
log "licence       : $([ -n "$LICENSE" ] && echo 'CDLMD_LICENSE_FILE set by script' || echo 'not set by script (existing environment)')"
log "extra args    : $STAR_ARGS"
log "linux / bash  : $(cat /etc/redhat-release 2>/dev/null || uname -sr) / $BASH_VERSION"

[ -n "$LICENSE" ] && export CDLMD_LICENSE_FILE="$LICENSE"
unset SIMKIT_HOME   # the kit finds its own root
export SIMKIT_GUI=""

"$LAUNCHER" -version > "$RESULTS/00_version.log" 2>&1
log "star version  : $(grep -m1 -E '[0-9]+\.[0-9]+\.[0-9]+' "$RESULTS/00_version.log")"

# ------------------------------------------------------------------ 1. kit copy and test case
cp -R "$KIT_SOURCE" "$TEST_ROOT/_SIMKIT" || die "cannot copy the kit"
KIT="$TEST_ROOT/_SIMKIT"

COMMON=()
[ "$NP" -gt 1 ] 2>/dev/null && COMMON+=(-np "$NP")
# shellcheck disable=SC2206
[ -n "$STAR_ARGS" ] && COMMON+=($STAR_ARGS)

if [ -z "$SIM" ]; then
  mkdir -p "$TEST_ROOT/scratch"
  SIM="$TEST_ROOT/scratch/SimKit_testcase.sim"
  export SIMKIT_TESTSIM="$SIM"
  invoke_star 01_build_testsim "" ${COMMON[@]+"${COMMON[@]}"} -new -batch "$KIT/tests/BuildSimKitTestSim.java"
  unset SIMKIT_TESTSIM
  if [ ! -f "$SIM" ]; then
    log "ERROR: the test sim was not created; see results/01_build_testsim.log."
    tail -n 60 "$RESULTS/01_build_testsim.log" > "$RESULTS/PASTE_THIS.txt"
    die "test sim build failed - paste $RESULTS/PASTE_THIS.txt"
  fi
  log "test sim      : built $SIM ($(du -h "$SIM" | cut -f1))"
fi

# Test project cases/SIMKIT_TEST with simkit_project.txt and the run R001_base (R001_base.sim, run.txt).
CASE="$TEST_ROOT/cases/SIMKIT_TEST"
RUN_DIR="$CASE/R001_base"
mkdir -p "$RUN_DIR"
CASE_SIM="$RUN_DIR/R001_base.sim"
cp "$SIM" "$CASE_SIM" || die "cannot copy the sim"
NOW=$(date '+%Y-%m-%d %H:%M:%S')
cat > "$CASE/simkit_project.txt" <<EOF
project=SIMKIT_TEST
description=SimKit batch validation ($STAMP)
created=$NOW
created_by=${USER:-unknown}
EOF
cat > "$RUN_DIR/run.txt" <<EOF
run=R001
name=base
comment=
based_on=
created=$NOW
created_by=${USER:-unknown}
file=R001_base/R001_base.sim
EOF
log "test run      : $CASE_SIM"

# ------------------------------------------------------------------ batch runs
declare -A RCS
invoke_star 02_SimKitCalc_selfcheck "" ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/lib/generic/SimKitCalc.java" "$CASE_SIM"; RCS[calc]=$RC
invoke_star 07a_SimKit_reports reports ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[reports]=$RC
invoke_star 07b_SimKit_reports_again reports ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[reports2]=$RC
invoke_star 07c_SimKit_meshparams meshparams ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[meshpar]=$RC
invoke_star 07e_SimKit_meshstudy meshstudy ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[meshstudy]=$RC
invoke_star 07f_SimKit_names names ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[names]=$RC
invoke_star 07g_SimKit_presubmit presubmit ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[presubmit]=$RC
invoke_star 07h_SimKit_chttest chttest ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[chttest]=$RC
invoke_star 07i_SimKit_cadtest cadtest ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[cadtest]=$RC
invoke_star 07j_SimKit_objtest objtest ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[objtest]=$RC
invoke_star 08_button_Tracker "" ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/buttons/SimKit_CaseTracker.java" "$CASE_SIM"; RCS[button]=$RC

# Toolbar buttons are installed, then removed. STAR-CCM+ keeps them in settings.props of the user, which also
# holds licence keys. Every settings.props under ~/.star-* is copied aside first and restored afterwards, and
# only the MacroPlayFavoriteAction lines are logged.
star_settings() { find "$HOME" -maxdepth 3 -path "$HOME/.star-*/config/settings.props" -type f 2>/dev/null; }
log_buttons() {
  local f n ok
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    n=$(grep -c '^MacroPlayFavoriteAction[0-9]=' "$f")
    # STAR-CCM+ reads "macro ; icon ; tooltip". A button is shown only when the first field is a macro file.
    ok=$(grep '^MacroPlayFavoriteAction[0-9]=' "$f" | sed 's/^[^=]*=//' | awk -F';' '{gsub(/[ \t]+$/, "", $1)} $1 ~ /\.java$/' | wc -l)
    log "    $1: $n favourite-macro line(s), $ok with a macro file first (button shown), in $f"
    grep '^MacroPlayFavoriteAction[0-9]=' "$f" | while IFS= read -r l; do log "      $l"; done
    tb="$(dirname "$f")/Toolbars/SimKit"
    log "    $1: SimKit toolbar $([ -d "$tb" ] && echo present || echo absent), $(ls "$tb"/*.shadow 2>/dev/null | wc -l) button link(s)"
  done < <(star_settings)
}
# An open STAR-CCM+ window reads these settings, and its buttons would change while the steps run. The steps
# are skipped when a starccm+ process without -batch or -server is running.
if ps -eo args 2>/dev/null | grep -E '(^|/)(starccm\+|star-ccm\+)( |$)' | grep -v -E -- '-batch|-server' | grep -q .; then
  log "    08b / 08c skipped: a STAR-CCM+ window is open (these steps write the user's toolbar settings)"
  RCS[buttons]=skip; RCS[buttonsrm]=skip
else
BK="$TEST_ROOT/_settings_backup"
mkdir -p "$BK"
declare -A SAVED=()
declare -A TBSAVED=()
i=0
while IFS= read -r f; do
  [ -n "$f" ] || continue
  cp -p "$f" "$BK/settings_$i.props" && SAVED["$f"]="$BK/settings_$i.props"
  tb="$(dirname "$f")/Toolbars/SimKit"   # the SimKit toolbar the installer makes
  if [ -d "$tb" ]; then cp -rp "$tb" "$BK/toolbar_$i" && TBSAVED["$tb"]="$BK/toolbar_$i"; else TBSAVED["$tb"]=""; fi
  i=$((i + 1))
done < <(star_settings)
invoke_star 08b_buttons_install installbuttons ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/buttons/SimKit_InstallButtons.java" "$CASE_SIM"; RCS[buttons]=$RC
log_buttons "after install"
invoke_star 08c_buttons_remove removebuttons ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/buttons/SimKit_InstallButtons.java" "$CASE_SIM"; RCS[buttonsrm]=$RC
log_buttons "after remove"
for f in "${!SAVED[@]}"; do cp -p "${SAVED[$f]}" "$f"; done
for tb in "${!TBSAVED[@]}"; do rm -rf "$tb"; [ -n "${TBSAVED[$tb]}" ] && cp -rp "${TBSAVED[$tb]}" "$tb"; done
while IFS= read -r f; do
  [ -n "$f" ] && [ -z "${SAVED[$f]+x}" ] && log "    new settings file left by the test (not removed): $f"
done < <(star_settings)
rm -rf "$BK"
log "    user STAR-CCM+ settings restored (${#SAVED[@]} file(s))"
fi
if [ "$RUN_SOLVER" -eq 1 ]; then
  invoke_star 09_SimKit_run "" ${COMMON[@]+"${COMMON[@]}"} -batch "run,$KIT/SimKit.java" -batch-report "$CASE_SIM"; RCS[run]=$RC
fi
# Heat map: run R002_heat with a solved conjugate heat transfer case.
HEAT_DIR="$CASE/R002_heat"
HEAT_SIM="$HEAT_DIR/R002_heat.sim"
mkdir -p "$HEAT_DIR"
printf 'run=R002\nname=heat\ncomment=\nbased_on=\ncreated=%s\ncreated_by=%s\nfile=R002_heat/R002_heat.sim\n' "$NOW" "${USER:-unknown}" > "$HEAT_DIR/run.txt"
export SIMKIT_TESTSIM="$HEAT_SIM" SIMKIT_TESTCASE=heat
invoke_star 09b_build_heatsim "" ${COMMON[@]+"${COMMON[@]}"} -new -batch "$KIT/tests/BuildSimKitTestSim.java"; RCS[heatsim]=$RC
unset SIMKIT_TESTSIM SIMKIT_TESTCASE
invoke_star 09c_SimKit_heatmap heatmap ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$HEAT_SIM"; RCS[heatmap]=$RC
invoke_star 10b_SimKit_saverun saverun ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[saverun]=$RC
invoke_star 11_SimKit_tracker tracker ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[tracker]=$RC
invoke_star 11b_SimKit_opensim opensim ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[opensim]=$RC
invoke_star 11c_SimKit_study studytest ${COMMON[@]+"${COMMON[@]}"} -batch "$KIT/SimKit.java" "$CASE_SIM"; RCS[study]=$RC

# ------------------------------------------------------------------ PASTE_THIS.txt, redacted below
PASTE="$RESULTS/PASTE_THIS.txt"
RAW="$RESULTS/.paste_raw.txt"
PATTERNS='\[BuildTestSim\]|error:|Exception|Error:|\[SimKit\]|\[SimKitCalc\]|n/a \(|FAIL|WARN|PASS|batch:|licen|License|Could not|cannot|Self-check|GCI|Gamma|X=|p=|written|wrote|saved|exported|set-up record|case card|list of changes|case list|plots exported|scenes exported|report values|=> |names|expected|button|kit |created|monitors|not proposed|already exists|boundary types|report\(s\)|READY|averaged|key results|solution|residuals|mass balance|monitors stable|y\+ vs|p_mesh|follow|Relative to the base|mesh size|boundary values|scene|case report|cells|case tracker|new version|forked|toolbar buttons|favourite|study|run R|submit|separator'
{
  echo "===== SIMKIT BATCH VALIDATION (LINUX) ====="
  echo "date $STAMP | launcher $LAUNCHER | $(cat /etc/redhat-release 2>/dev/null || uname -sr)"
  echo "star version: $(grep -m1 -E 'STAR-CCM\+|Simcenter' "$RESULTS/00_version.log")"
  printf 'exit codes:'; for k in $(printf '%s\n' "${!RCS[@]}" | sort); do printf '  %s=%s' "$k" "${RCS[$k]}"; done; echo
  echo
  for f in $(ls "$RESULTS"/0*.log "$RESULTS"/1*.log 2>/dev/null | sort); do
    n=$(wc -l < "$f")
    echo "----- $(basename "$f")  ($n lines) -----"
    hits=$(grep -E "$PATTERNS" "$f" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' | grep -v '^$' | awk '!seen[$0]++')
    cnt=$(printf '%s\n' "$hits" | grep -c .)
    if [ "$cnt" -eq 0 ]; then tail -n 25 "$f"
    elif [ "$cnt" -gt 80 ]; then printf '%s\n' "$hits" | head -n 70; echo "... ($((cnt - 70)) more matching lines in the log)"
    else printf '%s\n' "$hits"; fi
    echo
  done
  echo "----- [Unn] tags seen with n/a or errors -----"
  tags=$(cat "$RESULTS"/0*.log "$RESULTS"/1*.log 2>/dev/null | grep -E 'n/a|FAIL|Exception|error:' | grep -v 'warning:' \
         | grep -oE '\[U[0-9]+\]' | sort | uniq -c | awk '{print $2" x"$1}')
  if [ -n "$tags" ]; then echo "$tags"; else echo "(none)"; fi
  echo
  echo "----- deprecation warnings (compile OK; API deviation to note vs 2402) -----"
  dep=$(cat "$RESULTS"/0*.log "$RESULTS"/1*.log 2>/dev/null | grep 'warning: \[deprecation\]' \
        | sed 's/^.*warning: \[deprecation\] //' | awk '!seen[$0]++')
  if [ -n "$dep" ]; then echo "$dep"; else echo "(none)"; fi
  echo
  echo "----- files produced in the test case -----"
  (cd "$CASE" && find . -type f ! -name '*.sim' ! -name '*.sim~' -printf '%P  %s B\n' | sort)
  echo
  echo "===== END ====="
} > "$RAW" 2>&1

# ------------------------------------------------------------------ licence redaction
# The licence file is never read. Its location, its folder and any path in a folder named 'confidential' are
# masked, and licence FEATURE and SIGN lines that a tool echoes are dropped. The secrets reach awk through the
# environment so that they never appear on a command line.
redact() {   # redact <in> <out>
  SK_SECRET1="$LICENSE" SK_SECRET2="$( [ -n "$LICENSE" ] && [ -e "$LICENSE" ] && dirname "$LICENSE" )" \
  awk '
    function rep(s, x, t,   i) { if (x == "") return s
      while ((i = index(s, x)) > 0) s = substr(s, 1, i - 1) t substr(s, i + length(x)); return s }
    { s = $0
      s = rep(s, ENVIRON["SK_SECRET1"], "<licence>")
      s = rep(s, ENVIRON["SK_SECRET2"], "<licence>")
      gsub(/\/[^ \t"'"'"']*\/[Cc]onfidential(\/[^ \t"'"'"']*)?/, "<confidential path>", s)
      gsub(/[A-Za-z]:\\[^ \t"'"'"']*\\[Cc]onfidential(\\[^ \t"'"'"']*)?/, "<confidential path>", s)
      if (s ~ /(^|[ \t])(FEATURE|INCREMENT|SERVER|VENDOR|USE_SERVER)[ \t]|SIGN=|vendor_info=|HOSTID=/) s = "<licence line removed>"
      print s }' "$1" > "$2"
}
redact "$RAW" "$PASTE"; rm -f "$RAW"

# archive of the logs and case outputs, without .sim files, with every text file redacted
TMP=$(mktemp -d "${TMPDIR:-/tmp}/simkit_tar_XXXXXX")
cp -R "$RESULTS" "$TMP/results"; cp -R "$TEST_ROOT/cases" "$TMP/cases"
find "$TMP" \( -name '*.sim' -o -name '*.sim~' \) -type f -delete
find "$TMP" -type f \( -name '*.log' -o -name '*.txt' -o -name '*.csv' -o -name '*.html' \) | while read -r f; do
  redact "$f" "$f.red" && mv "$f.red" "$f"
done
ARCHIVE="$TEST_ROOT/simkit_test_results_$STAMP.tar.gz"
tar -czf "$ARCHIVE" -C "$TMP" results cases
rm -rf "$TMP"

echo
echo "==================================================================="
echo " Done. Paste the content of:"
echo "   $PASTE"
echo " Full logs and outputs (no .sim files): $ARCHIVE"
echo "==================================================================="
head -n 40 "$PASTE"; echo "   ... (see the file for the rest)"

if [ "$INTERACTIVE" -eq 1 ]; then
  echo "Opening STAR-CCM+ with the SimKit menu on the test case (section C of TESTING.txt)..."
  "$LAUNCHER" ${COMMON[@]+"${COMMON[@]}"} -macro "$KIT/SimKit.java" "$CASE_SIM"
fi
