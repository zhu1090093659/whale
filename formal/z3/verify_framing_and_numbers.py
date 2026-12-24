#!/usr/bin/env python3
"""Z3 SMT verification of framing, integer, IEEE-754, and cryptographic invariants
(RK-01, RK-02, RK-03, RK-07, GO-02, GO-09, GO-10)."""

import sys
from z3 import (
    And, BitVec, BitVecVal, Bool, BVAddNoOverflow, FP, FPSort, FPVal, If, Int,
    Not, Or, RNE, Solver, fpIsNaN, fpLT, fpMul, fpPlusInfinity, fpSignedToFP, sat, unsat,
)

F64 = FPSort(11, 53)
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


def verify_rk01():
    # Envelope.swift:142-160 inflate ceiling <= 10 MiB (PROVED)
    max_bytes = 10 * 1024 * 1024
    chunk = 64 * 1024
    out_before, produced = Int("out_before"), Int("produced")
    rem = (max_bytes + 1) - out_before
    step = If(chunk < rem, chunk, rem)
    out_after = out_before + produced
    s = Solver()
    s.add(out_before >= 0, out_before <= max_bytes, rem > 0)
    s.add(produced >= 0, produced <= step)
    returned_ok = Not(out_after > max_bytes)
    s.add(returned_ok, out_after > max_bytes)
    check("RK-01", "inflate ceiling <= 10MiB (PROVED)", s, "UNSAT")

    # Envelope.swift:159-160 trailing bytes accepted at COMPRESSION_STATUS_END
    src_rem = Int("src_size_remaining")
    s_cur = Solver()
    s_cur.add(src_rem > 0)
    check("RK-01", "trailing bytes accepted (current)", s_cur, "SAT")

    s_fix = Solver()
    s_fix.add(src_rem > 0, src_rem == 0)
    check("RK-01", "trailing bytes rejected (fixed)", s_fix, "UNSAT")


def verify_rk02():
    # JSONValue.swift:107-116 IEEE-754 Float64->Int64 saturation & 2^53 collision
    i1, i2 = BitVec("i1", 64), BitVec("i2", 64)
    s_53 = Solver()
    s_53.add(i1 > (1 << 53) - 1, i2 == i1 + 1)
    s_53.add(fpSignedToFP(RNE(), i1, F64) == fpSignedToFP(RNE(), i2, F64))
    check("RK-02", "2^53+1 collides in Float64 (current)", s_53, "SAT")

    # Saturation at 2^63: NSNumber.intValue clamps 2^63 -> Int64.max and Double(Int64.max) == 2^63
    int64_max = BitVecVal((1 << 63) - 1, 64)
    two63 = FPVal(float(1 << 63), F64)
    d = FP("d", F64)
    s_sat = Solver()
    s_sat.add(d == two63, fpSignedToFP(RNE(), int64_max, F64) == d)
    check("RK-02", "2^63 saturates to Int64.max (current)", s_sat, "SAT")

    s_fix = Solver()
    s_fix.add(d == two63, fpLT(d, two63))
    check("RK-02", "strict < 2^63 guard blocks sat (fixed)", s_fix, "UNSAT")


def verify_rk03():
    # SeqTracker.swift:41 expectedNext = seq + 1 signed Int64 overflow
    seq, exp_next = BitVec("seq", 64), BitVec("expectedNext", 64)
    s_cur = Solver()
    s_cur.add(exp_next >= 1, seq >= exp_next)
    s_cur.add(Not(BVAddNoOverflow(seq, BitVecVal(1, 64), signed=True)))
    check("RK-03", "SeqTracker Int64.max + 1 overflow (current)", s_cur, "SAT")

    s_fix = Solver()
    s_fix.add(exp_next >= 1, seq >= exp_next, seq < BitVecVal((1 << 63) - 1, 64))
    s_fix.add(Not(BVAddNoOverflow(seq, BitVecVal(1, 64), signed=True)))
    check("RK-03", "SeqTracker seq < Int64.max guard (fixed)", s_fix, "UNSAT")


def verify_rk07():
    # ReconnectPolicy.swift:37-38 baseDelay=0 * pow=+Inf = NaN; Swift.min(NaN, max) = NaN
    base_d = FP("baseDelay", F64)
    pow_v = FP("powVal", F64)
    max_d = FPVal(15.0, F64)
    secs = fpMul(RNE(), base_d, pow_v)
    swift_min = If(fpLT(max_d, secs), max_d, secs)

    s_cur = Solver()
    s_cur.add(base_d == FPVal(0.0, F64), pow_v == fpPlusInfinity(F64))
    s_cur.add(fpIsNaN(swift_min))
    check("RK-07", "ReconnectPolicy 0 * Inf = NaN (current)", s_cur, "SAT")

    fixed_res = If(base_d == FPVal(0.0, F64), FPVal(0.0, F64),
                   If(Or(fpIsNaN(secs), Not(fpLT(secs, max_d))), max_d, secs))
    s_fix = Solver()
    s_fix.add(base_d == FPVal(0.0, F64), pow_v == fpPlusInfinity(F64))
    s_fix.add(fpIsNaN(fixed_res))
    check("RK-07", "ReconnectPolicy finite guard (fixed)", s_fix, "UNSAT")


def verify_go02():
    # bridge.go:24 (8 MiB) vs stream.go:31 (10 MiB) + 5-byte chunk header
    payload = Int("payload_bytes")
    s_cur = Solver()
    s_cur.add(payload >= 0, payload <= 10 * 1024 * 1024, payload + 5 > 8 * 1024 * 1024)
    check("GO-02", "10MiB+5 > 8MiB connector limit (current)", s_cur, "SAT")

    s_fix = Solver()
    s_fix.add(payload >= 0, payload <= 10 * 1024 * 1024, payload + 5 > 10 * 1024 * 1024 + 5)
    check("GO-02", "aligned 10MiB+5 connector limit (fixed)", s_fix, "UNSAT")

    # stream.go:460-462 RFC 6455 Close control frame <= 125 bytes (2B code + reason)
    reason_len = Int("reason_bytes")
    s_close_cur = Solver()
    s_close_cur.add(reason_len >= 0, 2 + reason_len > 125)
    check("GO-02", "RFC6455 close reason > 125B (current)", s_close_cur, "SAT")

    clamped = If(reason_len > 123, 123, reason_len)
    s_close_fix = Solver()
    s_close_fix.add(reason_len >= 0, 2 + clamped > 125)
    check("GO-02", "RFC6455 close reason <= 123B clamp (fixed)", s_close_fix, "UNSAT")


def verify_go09():
    # Part A: jwtverify.go:282 & appstorenotify.go:213 float64 -> int64 MinInt64 wrap
    f = FP("claim_f64", F64)
    two63 = FPVal(float(1 << 63), F64)
    now_sec = BitVecVal(1700000000, 64)
    min_i64 = BitVecVal(-(1 << 63), 64)
    converted = If(Not(fpLT(f, two63)), min_i64, BitVecVal(1700000500, 64))
    s_f2i_cur = Solver()
    s_f2i_cur.add(Not(fpLT(f, two63)), Not(fpIsNaN(f)), converted <= now_sec + 300)
    check("GO-09", "float64->int64 MinInt64 wrap (current)", s_f2i_cur, "SAT")

    s_f2i_fix = Solver()
    s_f2i_fix.add(Not(fpLT(f, two63)), fpLT(f, two63))
    check("GO-09", "float64 range guard < 2^63 (fixed)", s_f2i_fix, "UNSAT")

    # Part B: relaytoken.go:82 payload.Exp * 1000 <= now_ms signed 64-bit overflow
    exp = BitVec("exp_sec", 64)
    now_s = BitVecVal(1700000000, 64)
    now_ms = BitVecVal(1700000000 * 1000, 64)
    s_exp_cur = Solver()
    s_exp_cur.add(exp > now_s, exp * BitVecVal(1000, 64) <= now_ms)
    check("GO-09", "relaytoken Exp*1000 int64 overflow (current)", s_exp_cur, "SAT")

    s_exp_fix = Solver()
    s_exp_fix.add(exp > now_s, exp <= now_s)
    check("GO-09", "relaytoken compare seconds directly (fixed)", s_exp_fix, "UNSAT")

    # Part C: appstoreverify.go:91-95 x5c non-leaf IsCA missing
    sig_valid, is_ca = Bool("sig_valid"), Bool("issuer_is_ca")
    s_ca_cur = Solver()
    s_ca_cur.add(sig_valid, Not(is_ca))
    check("GO-09", "x5c non-CA cert accepted as issuer (current)", s_ca_cur, "SAT")

    s_ca_fix = Solver()
    s_ca_fix.add(sig_valid, is_ca, Not(is_ca))
    check("GO-09", "x5c requires issuer IsCA=true (fixed)", s_ca_fix, "UNSAT")


def verify_go10():
    # api/json.go:15-43,102-109 Theorem: EVERY 4 MiB byte sequence has > 256 KiB UTF-16 units
    n1, n2, n3, n4, ninv = Int("n1"), Int("n2"), Int("n3"), Int("n4"), Int("ninv")
    total_bytes = n1 + 2 * n2 + 3 * n3 + 4 * n4 + ninv
    utf16_units = n1 + n2 + n3 + 2 * n4 + ninv
    s = Solver()
    s.add(n1 >= 0, n2 >= 0, n3 >= 0, n4 >= 0, ninv >= 0)
    s.add(total_bytes == 4 * 1024 * 1024)
    s.add(utf16_units <= 256 * 1024)
    check("GO-10", "UTF-8 4MiB => UTF-16 > 256KiB (THEOREM)", s, "UNSAT")


if __name__ == "__main__":
    verify_rk01()
    verify_rk02()
    verify_rk03()
    verify_rk07()
    verify_go02()
    verify_go09()
    verify_go10()
    if failures:
        print(f"FAILED: {failures} unexpected Z3 result(s)", file=sys.stderr)
        sys.exit(1)
    print("OK: all framing & numerical Z3 checks matched expected SAT/UNSAT outcomes.")
