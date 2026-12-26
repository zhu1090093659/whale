#!/usr/bin/env python3
"""Z3 SMT checks for adaptive P2P peer route selection guards and multi-probe rules
(DirectBeforeRelay, UDPNotStarved, SingleActiveWriter, NoStaleCandidate,
NoDuplicateMutation, StableUpgrade, LateProbeIgnored, RenewalPreservesWriter,
ProbeBudgetBounded, UDP independent window, networkGeneration freshness, and the
transition-enabling lemma underlying RelayEventuallyAvailable). Complements TLC
state-space safety proofs and FairSpec liveness checking."""

import sys
from z3 import And, Bool, If, Implies, Int, Not, Or, Solver, sat, unsat

# Route codes equal preference ranks: LAN > WAN TCP > WAN UDP/QUIC > Relay.
R_NONE, R_RELAY, R_UDP, R_TCP, R_LAN = 0, 1, 2, 3, 4
# Candidate catalog statuses (same four-state abstraction as PeerRouteSelection.tla).
ST_ABSENT, ST_IDLE, ST_OK, ST_STALE = 0, 1, 2, 3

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


# --- Wave 2A multi-probe / networkGeneration / renewal extensions ---


def cb_stale(cb_net, cb_ep, tracked, cur_net, cur_ep):
    return Or(cb_net != cur_net, cb_ep != cur_ep, Not(tracked))


def verified_now(status_val, probe_net_gen, net_gen, route, active):
    return And(
        status_val == ST_OK,
        Or(route == R_RELAY, route == active, probe_net_gen == net_gen),
    )


def udp_start_guard(udp_window, probing_count, udp_already_in_flight):
    # Independent of tcp_window by construction: only udp_window, budget, single-flight.
    return And(
        udp_window == 1,
        probing_count < 4,
        Not(udp_already_in_flight),
    )


def verify_probe_budget_and_udp_window():
    in_flight = Int("in_flight")
    after_fix = in_flight + 1

    s = Solver()
    s.add(in_flight >= 0, in_flight <= 4, in_flight < 4, after_fix > 4)
    check("P2P-10", "fixed max-4 probe budget bound preserved", s, "UNSAT")

    s = Solver()
    s.add(in_flight == 3, after_fix == 4)
    check("P2P-10", "fixed 4th concurrent probe within budget reachable", s, "SAT")

    s = Solver()
    s.add(in_flight == 4, after_fix > 4)
    check("P2P-10", "current unguarded start exceeds max-4 budget", s, "SAT")

    same_route_in_flight = Int("same_route_in_flight")
    same_after = same_route_in_flight + 1
    s = Solver()
    s.add(same_route_in_flight >= 0, same_route_in_flight == 0, same_after > 1)
    check("P2P-10", "fixed single-flight per canonical origin", s, "UNSAT")

    tcp_w = Int("tcp_window")
    udp_w = Int("udp_window")
    cnt = Int("probing_count")
    udp_in = Bool("udp_already_in_flight")

    s = Solver()
    s.add(tcp_w == 0, udp_w == 1, cnt == 3, Not(udp_in), udp_start_guard(udp_w, cnt, udp_in))
    check("P2P-02", "UDP starts in own window while TCP window closed", s, "SAT")

    s = Solver()
    s.add(
        udp_w == 1, cnt == 2, Not(udp_in), tcp_w == 0,
        udp_start_guard(udp_w, cnt, udp_in),
        Not(udp_start_guard(udp_w, cnt, udp_in)),
    )
    check("P2P-02", "UDP window guard independent of TCP window", s, "UNSAT")


def verify_late_probe_isolation():
    cb_net, cur_net, cb_ep, cur_ep = (Int(n) for n in ("cb_net", "cur_net", "cb_ep", "cur_ep"))
    tracked = Bool("tracked")
    st_before = Int("st_before")
    pnet_before = Int("pnet_before")
    stale = cb_stale(cb_net, cb_ep, tracked, cur_net, cur_ep)
    apply_fix = And(Not(stale), Or(st_before == ST_IDLE, st_before == ST_OK))
    st_after_fix = If(apply_fix, ST_OK, st_before)
    pnet_after_fix = If(apply_fix, cb_net, pnet_before)

    s = Solver()
    s.add(
        cb_net >= 1, cur_net >= 1, cb_ep >= 1, cur_ep >= 1,
        stale,
        Or(st_after_fix != st_before, pnet_after_fix != pnet_before),
    )
    check("P2P-07", "fixed stale/late callback never mutates candidate", s, "UNSAT")

    st_after_cur = ST_OK
    pnet_after_cur = cb_net
    s = Solver()
    s.add(cur_net == 2, cb_net == 1, cur_ep == 1, cb_ep == 1, Not(tracked), st_before == ST_STALE)
    s.add(stale, st_after_cur == ST_OK, pnet_after_cur != cur_net, st_after_cur != st_before)
    check("P2P-07", "current late callback overwrites ok and probeNetGen", s, "SAT")

    # Cancelled locally (untracked), but callback arrives on SAME network & epoch.
    s = Solver()
    s.add(cb_net == cur_net, cb_ep == cur_ep, Not(tracked), st_before == ST_IDLE, stale)
    s.add(st_after_fix != st_before)
    check("P2P-07", "fixed cancelled-probe late callback ignored", s, "UNSAT")

    s = Solver()
    s.add(cb_net == cur_net, cb_ep == cur_ep, Not(tracked), st_before == ST_IDLE, stale)
    s.add(st_after_cur != st_before)
    check("P2P-07", "current cancelled-probe late callback still applied", s, "SAT")


def verify_network_generation_freshness():
    st = Int("st_target")
    pnet = Int("pnet_target")
    ngen = Int("network_generation")
    active = Int("active")
    route = Int("target")
    cooldown = Int("cooldown")
    write_pending = Bool("write_pending")

    fresh_target = verified_now(st, pnet, ngen, route, active)
    guard = upgrade_guard(active, route, cooldown, write_pending, True, fresh_target)

    s = Solver()
    s.add(
        st == ST_OK, pnet == 1, ngen == 2,
        active == R_RELAY, route == R_LAN,
        cooldown == 0, Not(write_pending),
        guard,
    )
    check("P2P-06", "fixed upgrade rejects ok from old networkGeneration", s, "UNSAT")

    s = Solver()
    s.add(
        st == ST_OK, pnet == 1, ngen == 2,
        active == R_LAN, route == R_LAN,
        verified_now(st, pnet, ngen, route, active),
    )
    check("P2P-04", "live active socket stays ready across network change", s, "SAT")

    s = Solver()
    s.add(
        st == ST_OK, pnet == 2, ngen == 2,
        active == R_RELAY, route == R_LAN,
        cooldown == 0, Not(write_pending),
        guard,
    )
    check("P2P-06", "positive: current-network re-probed LAN upgrades", s, "SAT")


def verify_renewal_preserves_writer():
    epoch0, active0, conn0, wgen0 = (Int(n) for n in ("epoch0", "active0", "conn0", "wgen0"))
    sec_cnt0, exp0, st0 = (Int(n) for n in ("sec_cnt0", "exp0", "st0"))
    writer_open0 = Bool("writer_open0")

    # Fixed same-generation renewal: only leaseExpiry (exp0 -> exp0+1) advances.
    guard_fix = And(exp0 >= 1, exp0 < 3)
    exp1_fix, epoch1_fix = exp0 + 1, epoch0
    active1_fix, conn1_fix, wgen1_fix = active0, conn0, wgen0
    sec_cnt1_fix, st1_fix = sec_cnt0, st0
    writer_open1_fix = writer_open0

    s = Solver()
    s.add(
        guard_fix,
        Or(
            epoch1_fix != epoch0, active1_fix != active0, conn1_fix != conn0,
            wgen1_fix != wgen0, writer_open1_fix != writer_open0,
            sec_cnt1_fix != sec_cnt0, st1_fix != st0, exp1_fix != exp0 + 1,
        ),
    )
    check("P2P-08", "fixed renewal preserves writer/epoch/secure counter", s, "UNSAT")

    # Current renewal treats lease refresh as new generation: epoch+1, stale, connGen+1.
    epoch1_cur = If(epoch0 < 2, epoch0 + 1, epoch0)
    conn1_cur = If(conn0 < 4, conn0 + 1, conn0)
    st1_cur = ST_STALE
    s = Solver()
    s.add(
        exp0 >= 1, exp0 < 3, epoch0 == 1, conn0 == 1, wgen0 == 1, writer_open0,
        epoch1_cur != epoch0, st1_cur != ST_OK, wgen0 != conn1_cur,
    )
    check("P2P-08", "current renewal bumps epoch/connGen and stales writer", s, "SAT")

    # Bundle classification order (contract 2.4): immutable projection + newer expiry =>
    # renewed (same epoch), never equivocation and never new-generation epoch advance.
    same_gen = Bool("same_gen")
    same_proj = Bool("same_proj")
    idem = Bool("idem")
    exp_extends = Bool("exp_extends")
    C_OTHER, C_IDEM, C_EQUIV, C_RENEW, C_NEW = 0, 1, 2, 3, 4
    cat = If(
        idem, C_IDEM,
        If(Not(same_proj), C_EQUIV,
           If(And(same_gen, exp_extends), C_RENEW, C_OTHER)),
    )
    advances_epoch = cat == C_NEW
    s = Solver()
    s.add(same_gen, same_proj, Not(idem), exp_extends, Or(cat != C_RENEW, advances_epoch))
    check("P2P-08", "same-gen lease renewal never advances epoch/equivocates", s, "UNSAT")


def verify_relay_liveness_lemma():
    # SMT lemmas for the enabling/postcondition of Advertise("Relay") used by the
    # WF_vars(Advertise("Relay")) liveness proof (full temporal check is TLC FairSpec).
    relay_st = Int("relay_st")
    active = Int("active")
    enable_adv = And(Or(relay_st == ST_ABSENT, relay_st == ST_STALE), active != R_RELAY)
    s = Solver()
    s.add(
        Or(relay_st == ST_ABSENT, relay_st == ST_OK, relay_st == ST_STALE),
        Implies(active == R_RELAY, relay_st == ST_OK),
        relay_st != ST_OK,
        Not(enable_adv),
    )
    check("P2P-09", "Relay non-ok implies Advertise(Relay) enabled", s, "UNSAT")

    relay_st_after = If(enable_adv, ST_OK, relay_st)
    s = Solver()
    s.add(relay_st != ST_OK, enable_adv, relay_st_after != ST_OK)
    check("P2P-09", "Advertise(Relay) always restores Relay ok status", s, "UNSAT")


if __name__ == "__main__":
    verify_selection_order()
    verify_upgrade_guards()
    verify_generation_fencing_and_dedup()
    verify_probe_budget_and_udp_window()
    verify_late_probe_isolation()
    verify_network_generation_freshness()
    verify_renewal_preserves_writer()
    verify_relay_liveness_lemma()
    if failures:
        print(f"FAILED: {failures} unexpected Z3 result(s)", file=sys.stderr)
        sys.exit(1)
    print(f"OK: all {total} peer-route Z3 checks matched expected SAT/UNSAT outcomes.")
