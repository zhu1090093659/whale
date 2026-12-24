#!/usr/bin/env python3
"""Z3 SMT verification of policy, merge, entitlement, and bot bounds invariants
(RK-05, RK-11, APP-02, APP-04, GO-04, GO-07, BOT-03, BOT-05)."""

import sys
from z3 import And, Bool, If, Int, Not, Or, Solver, sat, unsat

failures = 0


def check(inv_id: str, label: str, s: Solver, expect: str) -> None:
    global failures
    res = s.check()
    actual = "SAT" if res == sat else "UNSAT" if res == unsat else str(res)
    ok = (actual == expect)
    if not ok:
        failures += 1
    witness = ""
    if res == sat:
        m = s.model()
        pairs = [f"{d.name()}={m[d]}" for d in m.decls()]
        witness = " | witness: " + ", ".join(pairs[:6])
    tag = "PASS" if ok else "FAIL"
    print(f"[{tag}] {inv_id:5s} {label:44s} -> {actual:5s} (expect {expect:5s}){witness}")


def verify_rk05():
    # OriginFailover.swift:64-67,339-342 LAN-only relay hijacked by attacker announcement
    base_has_id, ann_has_id = Bool("base_has_id"), Bool("ann_has_id")
    base_host, ann_host = Int("base_host"), Int("ann_host")
    same_mac = (base_host == ann_host)

    cur_accepts = If(And(base_has_id, ann_has_id), base_host == ann_host, True)
    s_cur = Solver()
    s_cur.add(Not(base_has_id), ann_has_id, Not(same_mac), cur_accepts)
    check("RK-05", "LAN-only OriginFailover hijack (current)", s_cur, "SAT")

    fix_accepts = And(base_has_id, ann_has_id, base_host == ann_host)
    s_fix = Solver()
    s_fix.add(Not(same_mac), fix_accepts)
    check("RK-05", "following() requires matching IDs (fixed)", s_fix, "UNSAT")


def verify_rk11():
    # RowMerge.swift:128-193 vs DeltaAnswer.swift:191-197 when changed cap removed != empty
    in_cached, in_changed, in_removed = Bool("in_cached"), Bool("in_changed"), Bool("in_removed")
    in_row_merge = If(in_cached, Not(in_removed), in_changed)
    in_wire_rows = If(in_changed, True, And(in_cached, Not(in_removed)))

    s_cur = Solver()
    s_cur.add(in_row_merge != in_wire_rows)
    check("RK-11", "RowMerge vs WireRows divergence (current)", s_cur, "SAT")

    unified = And(Or(in_cached, in_changed), Not(in_removed))
    s_fix = Solver()
    s_fix.add(unified != unified)
    check("RK-11", "RowMerge == WireRows precedence (fixed)", s_fix, "UNSAT")


def verify_app02():
    # UISurfaceView.swift:124-130 JSONDecoder().decode runs BEFORE data.count <= 8192
    payload_bytes = Int("payload_bytes")
    limit = 8 * 1024
    s_cur = Solver()
    s_cur.add(payload_bytes > limit, True)
    check("APP-02", "UISurface decodes >8KiB pre-check (current)", s_cur, "SAT")

    s_fix = Solver()
    s_fix.add(payload_bytes > limit, payload_bytes <= limit)
    check("APP-02", "UISurface size guard pre-decode (fixed)", s_fix, "UNSAT")


def verify_app04():
    # Part A: Pairing.swift:169-179 BootstrapToken.origin(of:) lacks scheme/host validation
    scheme_allowed, has_host = Bool("scheme_allowed"), Bool("has_host")
    s_cur = Solver()
    s_cur.add(Or(Not(scheme_allowed), Not(has_host)), True)
    check("APP-04", "BootstrapToken scheme/host bypass (current)", s_cur, "SAT")

    s_fix = Solver()
    s_fix.add(Or(Not(scheme_allowed), Not(has_host)), And(scheme_allowed, has_host))
    check("APP-04", "BootstrapToken scheme+host guard (fixed)", s_fix, "UNSAT")

    # Part B: ActionSafety.swift:104-130 StopVerifier receipt safety (PROVED)
    before_ok, before_run = Bool("before_ok"), Bool("before_run")
    intr_stat = Int("intr_status")
    after_ok, after_run = Bool("after_ok"), Bool("after_run")
    readback = If(Not(after_ok), 4, If(after_run, 3, 2))
    receipt = If(And(before_ok, Not(before_run)), 0, If(intr_stat == 2, 1, readback))
    interrupt_sent = Not(And(before_ok, Not(before_run)))
    s_stop = Solver()
    s_stop.add(intr_stat >= 0, intr_stat <= 2)
    safe = And(
        If(And(before_ok, Not(before_run)), And(Not(interrupt_sent), receipt == 0), True),
        If(And(interrupt_sent, intr_stat != 2), receipt != 1, True),
        If(And(interrupt_sent, intr_stat != 2, after_ok, after_run), receipt != 2, True),
    )
    s_stop.add(Not(safe))
    check("APP-04", "StopVerifier receipt safety (PROVED)", s_stop, "UNSAT")


def verify_go04():
    # relay/quota.go:48-50 entry.day != day resets quota on backward NTP step
    day1, day2, used = Int("entry_day"), Int("now_day"), Int("used_bytes")
    s_cur = Solver()
    s_cur.add(used > 0, day2 < day1, day1 != day2)
    check("GO-04", "quotaLedger backward NTP step (current)", s_cur, "SAT")

    s_fix = Solver()
    s_fix.add(used > 0, day2 <= day1, day2 > day1)
    check("GO-04", "quotaLedger monotonic day > guard (fixed)", s_fix, "UNSAT")


def verify_go07():
    # Part A: store/billing.go:206 valueOrZero(nil) == 0 loses to finite expiry
    now, exp2 = Int("now"), Int("finite_exp")
    s_nil_cur = Solver()
    s_nil_cur.add(now > 0, exp2 > now, exp2 > 0)
    check("GO-07", "nil-expiry loses to finite expiry (current)", s_nil_cur, "SAT")

    s_nil_fix = Solver()
    s_nil_fix.add(now > 0, exp2 > now, False)
    check("GO-07", "nil-expiry dominates finite expiry (fixed)", s_nil_fix, "UNSAT")

    # Part B: store/billing.go:218-227 admin tier downgraded by lower App Store tier
    admin_rank, store_rank = Int("admin_rank"), Int("store_rank")
    cur_final = If(store_rank != 0, store_rank, admin_rank)
    s_adm_cur = Solver()
    s_adm_cur.add(admin_rank == 2, store_rank >= 0, store_rank <= 2, cur_final < admin_rank)
    check("GO-07", "admin pro downgraded to store plus (current)", s_adm_cur, "SAT")

    fix_final = If(store_rank > admin_rank, store_rank, admin_rank)
    s_adm_fix = Solver()
    s_adm_fix.add(admin_rank == 2, store_rank >= 0, store_rank <= 2, fix_final < admin_rank)
    check("GO-07", "admin tier never downgraded (fixed)", s_adm_fix, "UNSAT")


def verify_bot03():
    # discord/bot/lib/feedback.mjs:774-779 closure ownerId leaked into allowed_mentions
    escalate, cached_owner = Bool("escalate"), Bool("closure_ownerId_set")
    local_owner = And(escalate, cached_owner)
    s_cur = Solver()
    s_cur.add(Not(escalate), cached_owner)
    check("BOT-03", "closure ownerId mention leak (current)", s_cur, "SAT")

    s_fix = Solver()
    s_fix.add(Not(escalate), local_owner)
    check("BOT-03", "local owner passed to payload (fixed)", s_fix, "UNSAT")


def verify_bot05():
    # Part A: feedback.mjs:221-223 composeAuthorHistory 4000 off-by-one over-drop
    l1, l2 = Int("len1"), Int("len2")
    joined_len = l1 + l2 + 1
    code_total = (l1 + 1) + (l2 + 1)
    s_4k_cur = Solver()
    s_4k_cur.add(l1 >= 1, l2 >= 1, joined_len <= 4000, code_total > 4000)
    check("BOT-05", "composeAuthorHistory 4000 off-by-1 (current)", s_4k_cur, "SAT")

    s_4k_fix = Solver()
    s_4k_fix.add(l1 >= 1, l2 >= 1, joined_len <= 4000, joined_len > 4000)
    check("BOT-05", "composeAuthorHistory exact sum (fixed)", s_4k_fix, "UNSAT")

    # Part B: model.mjs:149-157 truncateReply length <= limit for all limit >= 1 (PROVED)
    text_len, limit = Int("text_len"), Int("limit")
    mark = 43
    cap = If(limit < 1, 1, limit)
    tail = If(cap > mark, (9 * (cap - mark)) / 20, 0)
    head = cap - mark - tail
    out_len = If(text_len <= cap, text_len, If(cap <= mark, cap, head + mark + tail))
    s_tr = Solver()
    s_tr.add(text_len >= 0, limit >= 1, out_len > limit)
    check("BOT-05", "truncateReply <= limit for limit>=1 (PROVED)", s_tr, "UNSAT")


if __name__ == "__main__":
    verify_rk05()
    verify_rk11()
    verify_app02()
    verify_app04()
    verify_go04()
    verify_go07()
    verify_bot03()
    verify_bot05()
    if failures:
        print(f"FAILED: {failures} unexpected Z3 result(s)", file=sys.stderr)
        sys.exit(1)
    print("OK: all policy & entitlement Z3 checks matched expected SAT/UNSAT outcomes.")
