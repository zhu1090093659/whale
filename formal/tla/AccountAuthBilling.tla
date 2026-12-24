-------------------------- MODULE AccountAuthBilling ---------------------------
(*
 * Formal model of Server/go/internal/{api,store}:
 *   - GO-05: 0-identity lockout & duplicate provider TOCTOU (api/auth.go:215-241, 280-303)
 *   - GO-06: suspended user retains paid relay tier (api/relaygrant.go:131-140, 175-205)
 *   - GO-08: App Store webhook non-atomic dedup crash & out-of-order resurrection (api/appstorenotify.go:73-174)
 *   - GO-11: SQLite TakeRateLimit split-statement false-429 / rollover leak (store/ratelimit.go:13-31)
 *   - GO-12: push dedup TOCTOU & Live Activity RMW race (api/push.go:295-312, store/push.go:134-160)
 *)
EXTENDS Naturals, FiniteSets

CONSTANT Mode \* "current" or "fixed"

VARIABLES
  scenario,
  \* GO-05
  ids, u1, u2, l1, l2,
  \* GO-06
  suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
  \* GO-08
  dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
  \* GO-11
  rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
  \* GO-12
  markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added

vars == <<scenario,
          ids, u1, u2, l1, l2,
          suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
          dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
          rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
          markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

Init ==
  /\ scenario \in {"GO05_unlink", "GO05_link", "GO06", "GO08_crash", "GO08_order", "GO11", "GO12_dedup", "GO12_la"}
  \* GO-05
  /\ ids = IF scenario = "GO05_unlink" THEN {"apple1", "github1"} ELSE {"github1"}
  /\ u1 = "idle" /\ u2 = "idle" /\ l1 = "idle" /\ l2 = "idle"
  \* GO-06
  /\ suspended = FALSE /\ entTier = "plus" /\ grantIssued = FALSE /\ relayTier = "none" /\ grantedWhileSuspended = FALSE
  \* GO-08
  /\ dedupSet = {} /\ subStatus = "active" /\ lastTs = 0
  /\ whStep = "idle" /\ retryDone = FALSE /\ refundSeen = FALSE
  \* GO-11
  /\ rlWin = 1 /\ dbWin = 1 /\ dbCount = 1
  /\ r1 = "idle" /\ r2 = "idle"
  /\ mySeq1 = 0 /\ mySeq2 = 0 /\ allow1 = "none" /\ allow2 = "none"
  \* GO-12
  /\ markRecorded = FALSE /\ p1 = "idle" /\ p2 = "idle" /\ delivered = 0
  /\ laSet = {"a1"} /\ laSnap = {} /\ laRetire = "idle" /\ a2Added = FALSE

\* ---- GO-05: 0-identity lockout & duplicate provider TOCTOU ----

GO05_Unlink1Check ==
  /\ scenario = "GO05_unlink" /\ u1 = "idle"
  /\ Cardinality(ids) > 1
  /\ IF Mode = "current" THEN
       /\ u1' = "checked" /\ UNCHANGED ids
     ELSE
       /\ u1' = "done" /\ ids' = ids \ {"apple1"}
  /\ UNCHANGED <<scenario, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO05_Unlink1Exec ==
  /\ scenario = "GO05_unlink" /\ Mode = "current" /\ u1 = "checked"
  /\ u1' = "done" /\ ids' = ids \ {"apple1"}
  /\ UNCHANGED <<scenario, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO05_Unlink2Check ==
  /\ scenario = "GO05_unlink" /\ u2 = "idle"
  /\ Cardinality(ids) > 1
  /\ IF Mode = "current" THEN
       /\ u2' = "checked" /\ UNCHANGED ids
     ELSE
       /\ u2' = "done" /\ ids' = ids \ {"github1"}
  /\ UNCHANGED <<scenario, u1, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO05_Unlink2Exec ==
  /\ scenario = "GO05_unlink" /\ Mode = "current" /\ u2 = "checked"
  /\ u2' = "done" /\ ids' = ids \ {"github1"}
  /\ UNCHANGED <<scenario, u1, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO05_Link1Check ==
  /\ scenario = "GO05_link" /\ l1 = "idle"
  /\ (ids \cap {"apple1", "apple2"}) = {}
  /\ IF Mode = "current" THEN
       /\ l1' = "checked" /\ UNCHANGED ids
     ELSE
       /\ l1' = "done" /\ ids' = ids \cup {"apple1"}
  /\ UNCHANGED <<scenario, u1, u2, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO05_Link1Exec ==
  /\ scenario = "GO05_link" /\ Mode = "current" /\ l1 = "checked"
  /\ l1' = "done" /\ ids' = ids \cup {"apple1"}
  /\ UNCHANGED <<scenario, u1, u2, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO05_Link2Check ==
  /\ scenario = "GO05_link" /\ l2 = "idle"
  /\ (ids \cap {"apple1", "apple2"}) = {}
  /\ IF Mode = "current" THEN
       /\ l2' = "checked" /\ UNCHANGED ids
     ELSE
       /\ l2' = "done" /\ ids' = ids \cup {"apple2"}
  /\ UNCHANGED <<scenario, u1, u2, l1, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO05_Link2Exec ==
  /\ scenario = "GO05_link" /\ Mode = "current" /\ l2 = "checked"
  /\ l2' = "done" /\ ids' = ids \cup {"apple2"}
  /\ UNCHANGED <<scenario, u1, u2, l1, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

\* ---- GO-06: Suspended user retains paid relay tier ----

GO06_IssueGrant ==
  /\ scenario = "GO06" /\ ~suspended /\ entTier = "plus" /\ ~grantIssued
  /\ grantIssued' = TRUE
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO06_SuspendUser ==
  /\ scenario = "GO06" /\ ~suspended
  /\ suspended' = TRUE
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO06_ExchangeGrant ==
  /\ scenario = "GO06" /\ grantIssued
  /\ LET resTier == IF Mode = "current" THEN entTier
                    ELSE IF suspended THEN "free" ELSE entTier IN
     /\ relayTier' = resTier
     /\ grantedWhileSuspended' = (grantedWhileSuspended \/ (suspended /\ resTier = "plus"))
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

\* ---- GO-08: App Store webhook non-atomic dedup crash & out-of-order resurrection ----

GO08_InsertDedup ==
  /\ scenario = "GO08_crash" /\ whStep = "idle"
  /\ IF Mode = "current" THEN
       \* Bug (appstorenotify.go:73): dedup row committed outside subscription tx
       /\ dedupSet' = dedupSet \cup {"e_refund"}
       /\ whStep' = "dedup_committed"
       /\ UNCHANGED <<subStatus, lastTs>>
     ELSE
       \* Fix: single transaction commits dedup + subscription + entitlement together
       /\ dedupSet' = dedupSet \cup {"e_refund"}
       /\ subStatus' = "refunded"
       /\ lastTs' = 2
       /\ whStep' = "applied"
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO08_CrashMidWebhook ==
  /\ scenario = "GO08_crash" /\ whStep = "dedup_committed"
  /\ whStep' = "crashed"
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO08_RetryWebhook ==
  /\ scenario = "GO08_crash" /\ whStep = "crashed" /\ ~retryDone
  /\ retryDone' = TRUE
  /\ IF "e_refund" \in dedupSet THEN
       UNCHANGED subStatus
     ELSE
       subStatus' = "refunded"
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, lastTs, whStep, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO08_ApplyRefundTs2 ==
  /\ scenario = "GO08_order" /\ "e_refund" \notin dedupSet
  /\ dedupSet' = dedupSet \cup {"e_refund"}
  /\ refundSeen' = TRUE
  /\ IF Mode = "current" \/ 2 >= lastTs THEN
       /\ subStatus' = "refunded" /\ lastTs' = 2
     ELSE
       UNCHANGED <<subStatus, lastTs>>
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 whStep, retryDone,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO08_ApplyStaleRenewTs1 ==
  /\ scenario = "GO08_order" /\ "e_renew" \notin dedupSet
  /\ dedupSet' = dedupSet \cup {"e_renew"}
  /\ IF Mode = "current" \/ 1 >= lastTs THEN
       \* Bug (billing.go:80-97): unconditional UPSERT resurrects refunded sub
       /\ subStatus' = "active" /\ lastTs' = 1
     ELSE
       UNCHANGED <<subStatus, lastTs>>
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

\* ---- GO-11: SQLite TakeRateLimit split-statement false-429 / rollover leak ----

GO11_RollWindow ==
  /\ scenario = "GO11" /\ rlWin = 1
  /\ rlWin' = 2
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO11_R1Upsert ==
  /\ scenario = "GO11" /\ r1 = "idle"
  /\ LET nextCnt == IF dbWin = rlWin THEN dbCount + 1 ELSE 1 IN
     /\ dbWin' = rlWin /\ dbCount' = nextCnt /\ mySeq1' = nextCnt
     /\ IF Mode = "current" THEN
          /\ r1' = "upserted" /\ UNCHANGED allow1
        ELSE
          \* Fix: INSERT ... ON CONFLICT DO UPDATE ... RETURNING count
          /\ r1' = "done" /\ allow1' = IF nextCnt <= 2 THEN "ok" ELSE "denied"
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, r2, mySeq2, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO11_R1Select ==
  /\ scenario = "GO11" /\ Mode = "current" /\ r1 = "upserted"
  /\ r1' = "done"
  /\ allow1' = IF dbCount <= 2 THEN "ok" ELSE "denied"
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r2, mySeq1, mySeq2, allow2,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO11_R2Upsert ==
  /\ scenario = "GO11" /\ r2 = "idle"
  /\ LET nextCnt == IF dbWin = rlWin THEN dbCount + 1 ELSE 1 IN
     /\ dbWin' = rlWin /\ dbCount' = nextCnt /\ mySeq2' = nextCnt
     /\ IF Mode = "current" THEN
          /\ r2' = "upserted" /\ UNCHANGED allow2
        ELSE
          /\ r2' = "done" /\ allow2' = IF nextCnt <= 2 THEN "ok" ELSE "denied"
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, r1, mySeq1, allow1,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

GO11_R2Select ==
  /\ scenario = "GO11" /\ Mode = "current" /\ r2 = "upserted"
  /\ r2' = "done"
  /\ allow2' = IF dbCount <= 2 THEN "ok" ELSE "denied"
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, mySeq1, mySeq2, allow1,
                 markRecorded, p1, p2, delivered, laSet, laSnap, laRetire, a2Added>>

\* ---- GO-12: Push dedup TOCTOU & Live Activity RMW race ----

GO12_P1Check ==
  /\ scenario = "GO12_dedup" /\ p1 = "idle" /\ ~markRecorded
  /\ IF Mode = "current" THEN
       /\ p1' = "clear" /\ UNCHANGED <<markRecorded, delivered>>
     ELSE
       /\ p1' = "done" /\ markRecorded' = TRUE /\ delivered' = delivered + 1
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 p2, laSet, laSnap, laRetire, a2Added>>

GO12_P1Send ==
  /\ scenario = "GO12_dedup" /\ Mode = "current" /\ p1 = "clear"
  /\ p1' = "done" /\ markRecorded' = TRUE /\ delivered' = delivered + 1
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 p2, laSet, laSnap, laRetire, a2Added>>

GO12_P2Check ==
  /\ scenario = "GO12_dedup" /\ p2 = "idle" /\ ~markRecorded
  /\ IF Mode = "current" THEN
       /\ p2' = "clear" /\ UNCHANGED <<markRecorded, delivered>>
     ELSE
       /\ p2' = "done" /\ markRecorded' = TRUE /\ delivered' = delivered + 1
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 p1, laSet, laSnap, laRetire, a2Added>>

GO12_P2Send ==
  /\ scenario = "GO12_dedup" /\ Mode = "current" /\ p2 = "clear"
  /\ p2' = "done" /\ markRecorded' = TRUE /\ delivered' = delivered + 1
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 p1, laSet, laSnap, laRetire, a2Added>>

GO12_RetireRead ==
  /\ scenario = "GO12_la" /\ laRetire = "idle"
  /\ IF Mode = "current" THEN
       /\ laSnap' = laSet /\ laRetire' = "read" /\ UNCHANGED laSet
     ELSE
       \* Fix: transactional / atomic update removes only a1 from current laSet
       /\ laSet' = laSet \ {"a1"} /\ laRetire' = "done" /\ UNCHANGED laSnap
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, a2Added>>

GO12_RegisterA2 ==
  /\ scenario = "GO12_la" /\ ~a2Added
  /\ a2Added' = TRUE /\ laSet' = laSet \cup {"a2"}
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSnap, laRetire>>

GO12_RetireWrite ==
  /\ scenario = "GO12_la" /\ Mode = "current" /\ laRetire = "read"
  /\ laRetire' = "done"
  /\ laSet' = laSnap \ {"a1"}
  /\ UNCHANGED <<scenario, ids, u1, u2, l1, l2, suspended, entTier, grantIssued, relayTier, grantedWhileSuspended,
                 dedupSet, subStatus, lastTs, whStep, retryDone, refundSeen,
                 rlWin, dbWin, dbCount, r1, r2, mySeq1, mySeq2, allow1, allow2,
                 markRecorded, p1, p2, delivered, laSnap, a2Added>>

Stutter == UNCHANGED vars

Next ==
  \/ GO05_Unlink1Check \/ GO05_Unlink1Exec \/ GO05_Unlink2Check \/ GO05_Unlink2Exec
  \/ GO05_Link1Check \/ GO05_Link1Exec \/ GO05_Link2Check \/ GO05_Link2Exec
  \/ GO06_IssueGrant \/ GO06_SuspendUser \/ GO06_ExchangeGrant
  \/ GO08_InsertDedup \/ GO08_CrashMidWebhook \/ GO08_RetryWebhook
  \/ GO08_ApplyRefundTs2 \/ GO08_ApplyStaleRenewTs1
  \/ GO11_RollWindow \/ GO11_R1Upsert \/ GO11_R1Select \/ GO11_R2Upsert \/ GO11_R2Select
  \/ GO12_P1Check \/ GO12_P1Send \/ GO12_P2Check \/ GO12_P2Send
  \/ GO12_RetireRead \/ GO12_RegisterA2 \/ GO12_RetireWrite
  \/ Stutter

Spec == Init /\ [][Next]_vars

\* ---- Invariants ----

Inv_GO05_IdentityIntegrity ==
  (scenario \in {"GO05_unlink", "GO05_link"}) =>
    (Cardinality(ids) >= 1 /\ Cardinality(ids \cap {"apple1", "apple2"}) <= 1)

Inv_GO06_SuspendedNoPaidRelay ==
  scenario = "GO06" => ~grantedWhileSuspended

Inv_GO08_WebhookConsistency ==
  /\ (scenario = "GO08_crash" => ~(retryDone /\ subStatus = "active"))
  /\ (scenario = "GO08_order" => ~(refundSeen /\ subStatus = "active"))

Inv_GO11_RateLimitExact ==
  scenario = "GO11" =>
    ((r1 = "done" => (allow1 = "ok" <=> mySeq1 <= 2))
     /\ (r2 = "done" => (allow2 = "ok" <=> mySeq2 <= 2)))

Inv_GO12_PushAndLA ==
  /\ (scenario = "GO12_dedup" => delivered <= 1)
  /\ (scenario = "GO12_la" => ~(a2Added /\ laRetire = "done" /\ "a2" \notin laSet))

Inv_All ==
  /\ Inv_GO05_IdentityIntegrity
  /\ Inv_GO06_SuspendedNoPaidRelay
  /\ Inv_GO08_WebhookConsistency
  /\ Inv_GO11_RateLimitExact
  /\ Inv_GO12_PushAndLA

================================================================================
