#!/usr/bin/env python3
"""Z3 SMT checks for adaptive P2P peer route selection guards
(DirectBeforeRelay, UDPNotStarved, SingleActiveWriter, NoStaleCandidate,
NoDuplicateMutation, StableUpgrade). Complements TLC state-space proofs."""

import sys
from z3 import And, Bool, If, Int, Not, Or, Solver, sat, unsat

# Route codes equal preference ranks: LAN > WAN TCP > WAN UDP/QUIC > Relay.
R_NONE, R_RELAY, R_UDP, R_TCP, R_LAN = 0, 1, 2, 3, 4

failures = 0
total = 0


def check(inv_id: str, label: str, s: Solver, expect: str) -> None:
    global failures, total
    total += 1
    res = s.check()
    actual = "SAT" if res == sat else "UNSAT" if res == unsat else str(res)
    ok = actual == expect
    if not ok:
        failures += 1
    witness = ""
    if res == sat:
        m = s.model()
        pairs = [f"{d.name()}={m[d]}" for d in m.decls()]
        witness = " | witness: " + ", ".join(pairs[:6])
    tag = "PASS" if ok else "FAIL"
    print(f"[{tag}] {inv_id:6s} {label:48s} -> {actual:5s} (expect {expect:5s}){witness}")


def best_ready(lan, tcp, udp, relay):
    return If(lan, R_LAN, If(tcp, R_TCP, If(udp, R_UDP, If(relay, R_RELAY, R_NONE))))


def verify_selection_order():
    lan, tcp, udp, relay = (Bool(n) for n in ("lan", "tcp", "udp", "relay"))
    sel_fix = best_ready(lan, tcp, udp, relay)
    sel_cur = If(relay, R_RELAY, best_ready(lan, tcp, udp, False))

    s = Solver()
    s.add(sel_fix == R_RELAY, Or(lan, tcp, udp))
    check("P2P-01", "fixed best-ready never selects Relay over direct", s, "UNSAT")

    s = Solver()
    s.add(sel_cur == R_RELAY, lan)
    check("P2P-01", "current Relay-first selects Relay over ready LAN", s, "SAT")

    s = Solver()
    s.add(udp, Not(lan), Not(tcp), sel_fix == R_RELAY)
    check("P2P-02", "fixed Relay never starves verified UDP", s, "UNSAT")

    s = Solver()
    s.add(udp, Not(lan), Not(tcp), sel_cur == R_RELAY)
    check("P2P-02", "current Relay-first starves verified UDP", s, "SAT")


def upgrade_guard(active, target, cooldown, write_pending, probe_ok, target_fresh):
    return And(
        target >= 1, target <= 4,
        probe_ok,
        target_fresh,
        cooldown == 0,
        Not(write_pending),
        Or(active == R_NONE, target > active),
    )


def upgrade_vars():
    active = Int("active")
    target = Int("target")
    cooldown = Int("cooldown")
    write_pending = Bool("write_pending")
    probe_ok = Bool("probe_ok")
    target_fresh = Bool("target_fresh")
    base = And(
        active >= 0, active <= 4,
        target >= 1, target <= 4,
        cooldown >= 0, cooldown <= 2,
        upgrade_guard(active, target, cooldown, write_pending, probe_ok, target_fresh),
    )
    return active, target, cooldown, write_pending, probe_ok, target_fresh, base


def verify_upgrade_guards():
    active, target, cooldown, write_pending, probe_ok, target_fresh, base = upgrade_vars()

    s = Solver()
    s.add(base, target >= 2, Not(probe_ok))
    check("P2P-06", "fixed direct upgrade requires probe success", s, "UNSAT")

    s = Solver()
    s.add(base, cooldown >= 1)
    check("P2P-06", "fixed cooldown debounce blocks proactive switch", s, "UNSAT")

    s = Solver()
    s.add(base, write_pending)
    check("P2P-06", "fixed write/unreconciled mutation blocks switch", s, "UNSAT")

    s = Solver()
    s.add(base, active >= 1, target <= active)
    check("P2P-06", "fixed connected upgrade strictly improves preference", s, "UNSAT")

    s = Solver()
    s.add(base, Not(target_fresh))
    check("P2P-04", "fixed upgrade rejects stale candidate generation", s, "UNSAT")

    cur_accept = And(target >= 1, target <= 4, active != target)
    s = Solver()
    s.add(cur_accept, write_pending, cooldown == 2, Not(probe_ok), active == R_RELAY, target == R_TCP)
    check("P2P-06", "current unguarded switch during write/cooldown/unprobed", s, "SAT")

    s = Solver()
    s.add(
        base,
        active == R_RELAY, target == R_UDP,
        probe_ok, target_fresh, cooldown == 0, Not(write_pending),
    )
    check("P2P-06", "positive: Relay safely upgrades to verified UDP", s, "SAT")

    s = Solver()
    s.add(
        base,
        active == R_RELAY, target == R_LAN,
        probe_ok, target_fresh, cooldown == 0, Not(write_pending),
    )
    check("P2P-06", "positive: Relay safely upgrades to verified LAN", s, "SAT")


def open_writers_after(old_was_open, close_old, open_new):
    return If(And(old_was_open, Not(close_old)), 1, 0) + If(open_new, 1, 0)


def verify_generation_fencing_and_dedup():
    old_open, close_old = Bool("old_open"), Bool("close_old")
    old_gen, new_gen = Int("old_gen"), Int("new_gen")
    open_after = open_writers_after(old_open, close_old, True)

    fixed_handoff = And(old_open, close_old, new_gen == old_gen + 1, new_gen <= 4)
    s = Solver()
    s.add(fixed_handoff, open_after > 1)
    check("P2P-03", "fixed handoff closes old writer before new writer", s, "UNSAT")

    cur_overlap = And(old_open, Not(close_old), new_gen == old_gen + 1)
    s = Solver()
    s.add(cur_overlap, old_gen >= 1, old_gen < 4, open_after > 1)
    check("P2P-03", "current overlap switch leaves two open writers", s, "SAT")

    prior_sends = Int("prior_sends")
    unresolved = Bool("unresolved")
    can_send_fix = And(prior_sends == 0, Not(unresolved))
    sends_after_fix = prior_sends + If(can_send_fix, 1, 0)
    s = Solver()
    s.add(prior_sends >= 0, prior_sends <= 1, sends_after_fix > 1)
    check("P2P-05", "fixed dispatch guard keeps mutation sends <= 1", s, "UNSAT")

    can_send_cur = unresolved
    sends_after_cur = prior_sends + If(can_send_cur, 1, 0)
    s = Solver()
    s.add(prior_sends == 1, unresolved, sends_after_cur > 1)
    check("P2P-05", "current blind retry sends unresolved mutation twice", s, "SAT")


if __name__ == "__main__":
    verify_selection_order()
    verify_upgrade_guards()
    verify_generation_fencing_and_dedup()
    if failures:
        print(f"FAILED: {failures} unexpected Z3 result(s)", file=sys.stderr)
        sys.exit(1)
    print(f"OK: all {total} peer-route Z3 checks matched expected SAT/UNSAT outcomes.")
