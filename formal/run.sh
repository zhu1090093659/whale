#!/usr/bin/env bash
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT" || exit 2

JAVA="${JAVA:-/opt/homebrew/opt/openjdk@21/bin/java}"
TLA_JAR="${TLA_JAR:-/tmp/formal-tools/tla2tools.jar}"
PYTHON="${PYTHON:-/tmp/formal-tools/.venv/bin/python}"
STATES_ROOT="${STATES_ROOT:-/tmp/formal-tools/states}"

mkdir -p "$STATES_ROOT"
fail=0

# Native Windows paths for Java/TLC (TLC parses module filename via backslash separator).
IS_WINDOWS_BASH=0
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) IS_WINDOWS_BASH=1 ;; esac
win_path() {
  local p="$1" dir base
  if [ "$IS_WINDOWS_BASH" -eq 0 ]; then
    printf "%s" "$p"
  elif [ -d "$p" ]; then
    dir="$(cd "$p" && pwd -W)"; printf "%s" "${dir//\//\\}"
  elif [ -f "$p" ]; then
    dir="$(cd "$(dirname "$p")" && pwd -W)"; base="$(basename "$p")"; printf "%s\\%s" "${dir//\//\\}" "$base"
  else
    case "$p" in /[a-zA-Z]/*) p="${p:1:1}:${p:2}" ;; esac
    printf "%s" "${p//\//\\}"
  fi
}

run_tlc_current() {
  local mod="$1" inv="$2" id="$3"
  local cfg="$STATES_ROOT/${mod}_${inv}_current.cfg"
  local mdir="$STATES_ROOT/${mod}_${inv}_cur_meta"
  rm -rf "$mdir" && mkdir -p "$mdir"
  printf "SPECIFICATION Spec\nCONSTANT Mode = \"current\"\nINVARIANT %s\n" "$inv" > "$cfg"
  local out rc states
  out=$("$JAVA" -XX:+UseParallelGC -Xmx2g -cp "$(win_path "$TLA_JAR")" tlc2.TLC -workers 1 -cleanup -noGenerateSpecTE -metadir "$(win_path "$mdir")" -config "$(win_path "$cfg")" "$(win_path "formal/tla/${mod}.tla")" 2>&1)
  rc=$?
  states=$(printf "%s\n" "$out" | grep -E "states generated" | tail -n 1)
  if [ "$rc" -eq 12 ] && printf "%s\n" "$out" | grep -q "Error: Invariant ${inv} is violated."; then
    printf "[PASS] %-6s %-24s current -> COUNTEREXAMPLE (%s)\n" "$id" "$mod" "$states"
  else
    printf "[FAIL] %-6s %-24s current -> unexpected rc=%d\n" "$id" "$mod" "$rc"
    printf "%s\n" "$out" | tail -n 15
    fail=1
  fi
}

run_tlc_module_cfgs() {
  local mod="$1"
  local mdir_c="$STATES_ROOT/${mod}_current_cfg_meta"
  local mdir_f="$STATES_ROOT/${mod}_fixed_cfg_meta"
  rm -rf "$mdir_c" "$mdir_f" && mkdir -p "$mdir_c" "$mdir_f"
  local out_c rc_c out_f rc_f states_f
  out_c=$("$JAVA" -XX:+UseParallelGC -Xmx2g -cp "$(win_path "$TLA_JAR")" tlc2.TLC -workers 1 -cleanup -noGenerateSpecTE -metadir "$(win_path "$mdir_c")" -config "$(win_path "formal/tla/${mod}_current.cfg")" "$(win_path "formal/tla/${mod}.tla")" 2>&1)
  rc_c=$?
  if [ "$rc_c" -ne 12 ]; then
    printf "[FAIL] %-24s _current.cfg -> expected rc=12, got %d\n" "$mod" "$rc_c"
    fail=1
  fi
  out_f=$("$JAVA" -XX:+UseParallelGC -Xmx4g -cp "$(win_path "$TLA_JAR")" tlc2.TLC -workers 4 -cleanup -noGenerateSpecTE -metadir "$(win_path "$mdir_f")" -config "$(win_path "formal/tla/${mod}_fixed.cfg")" "$(win_path "formal/tla/${mod}.tla")" 2>&1)
  rc_f=$?
  states_f=$(printf "%s\n" "$out_f" | grep -E "states generated" | tail -n 1)
  if [ "$rc_f" -eq 0 ] && printf "%s\n" "$out_f" | grep -q "Model checking completed. No error has been found."; then
    printf "[PASS] FIXED  %-24s fixed   -> PROVED 0 errors (%s)\n" "$mod" "$states_f"
  else
    printf "[FAIL] FIXED  %-24s fixed   -> unexpected rc=%d\n" "$mod" "$rc_f"
    printf "%s\n" "$out_f" | tail -n 15
    fail=1
  fi
}

run_tlc_fixed_live() {
  local mod="$1"
  local mdir="$STATES_ROOT/${mod}_fixed_live_cfg_meta"
  rm -rf "$mdir" && mkdir -p "$mdir"
  local out rc states
  out=$("$JAVA" -XX:+UseParallelGC -Xmx4g -cp "$(win_path "$TLA_JAR")" tlc2.TLC -workers 4 -cleanup -noGenerateSpecTE -metadir "$(win_path "$mdir")" -config "$(win_path "formal/tla/${mod}_fixed_live.cfg")" "$(win_path "formal/tla/${mod}.tla")" 2>&1)
  rc=$?
  states=$(printf "%s\n" "$out" | grep -E "states generated" | tail -n 1)
  if [ "$rc" -eq 0 ] && printf "%s\n" "$out" | grep -q "Model checking completed. No error has been found."; then
    printf "[PASS] LIVE   %-24s fixed_live -> PROVED 0 errors (%s)\n" "$mod" "$states"
  else
    printf "[FAIL] LIVE   %-24s fixed_live -> unexpected rc=%d\n" "$mod" "$rc"
    printf "%s\n" "$out" | tail -n 15
    fail=1
  fi
}

echo "=== 1. TLA+ Model Checking (TLC) ==="
run_tlc_current RelayBridgeStream Inv_GO01_NoReaderDeadlock GO-01
run_tlc_current RelayBridgeStream Inv_GO03_ReleasedNotAttached GO-03
run_tlc_module_cfgs RelayBridgeStream

run_tlc_current SessionStoreLifecycle Inv_RK08_AligningAndPager RK-08
run_tlc_current SessionStoreLifecycle Inv_RK09_NoTransientDeadlock RK-09
run_tlc_current SessionStoreLifecycle Inv_RK10_LiveCardNotDeleted RK-10
run_tlc_current SessionStoreLifecycle Inv_RK11_LaunchCacheIntegrity RK-11
run_tlc_module_cfgs SessionStoreLifecycle

run_tlc_current AccountAuthBilling Inv_GO05_IdentityIntegrity GO-05
run_tlc_current AccountAuthBilling Inv_GO06_SuspendedNoPaidRelay GO-06
run_tlc_current AccountAuthBilling Inv_GO08_WebhookConsistency GO-08
run_tlc_current AccountAuthBilling Inv_GO11_RateLimitExact GO-11
run_tlc_current AccountAuthBilling Inv_GO12_PushAndLA GO-12
run_tlc_module_cfgs AccountAuthBilling

run_tlc_current BridgeClientActor Inv_RK03_NoDuplicateEmit RK-03
run_tlc_current BridgeClientActor Inv_RK04_NoOrphanTimeout RK-04
run_tlc_current BridgeClientActor Inv_RK05_FailoverSafe RK-05
run_tlc_current BridgeClientActor Inv_RK06_SingleForegroundProbe RK-06
run_tlc_current BridgeClientActor Inv_APP01_TeamHubSafety APP-01
run_tlc_current BridgeClientActor Inv_APP03_PoolBounded APP-03
run_tlc_module_cfgs BridgeClientActor

run_tlc_current DiscordBot Inv_BOT01_GatewayLivenessAndSeq BOT-01
run_tlc_current DiscordBot Inv_BOT02_ReplyCapAndStateSave BOT-02
run_tlc_current DiscordBot Inv_BOT04_TagsFreshAndBounded BOT-04
run_tlc_module_cfgs DiscordBot

run_tlc_current PeerRouteSelection DirectBeforeRelay P2P-01
run_tlc_current PeerRouteSelection UDPNotStarved P2P-02
run_tlc_current PeerRouteSelection SingleActiveWriter P2P-03
run_tlc_current PeerRouteSelection NoStaleCandidate P2P-04
run_tlc_current PeerRouteSelection NoDuplicateMutation P2P-05
run_tlc_current PeerRouteSelection StableUpgrade P2P-06
run_tlc_module_cfgs PeerRouteSelection
run_tlc_fixed_live PeerRouteSelection

echo ""
echo "=== 2. Z3 SMT Verification: Framing & Numbers ==="
"$PYTHON" formal/z3/verify_framing_and_numbers.py || fail=1

echo ""
echo "=== 3. Z3 SMT Verification: Policy & Entitlements ==="
"$PYTHON" formal/z3/verify_policy_and_entitlements.py || fail=1

echo ""
echo "=== 4. Z3 SMT Verification: Peer Route Selection ==="
"$PYTHON" formal/z3/verify_peer_route_selection.py || fail=1

echo ""
if [ "$fail" -eq 0 ]; then
  echo "SUMMARY: ALL CHECKS PASSED (26 TLA+ current counterexamples + 6 TLA+ fixed exhaustive proofs + 1 TLA+ fixed live proof + 75 Z3 SMT checks)"
else
  echo "SUMMARY: VERIFICATION FAILED"
fi
exit "$fail"
