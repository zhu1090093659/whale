------------------------- MODULE SessionStoreLifecycle -------------------------
(*
 * Formal model of Remote/Sources/RemoteKit/{SessionStore.swift, Outbox.swift, LaunchCache.swift}:
 *   - RK-08: aligning boolean latch inversion & pager overwrite (SessionStore.swift:5882-5912, 6198, 6323)
 *   - RK-09: outbox permanent deadlock on transient disconnect (SessionStore.swift:3615, 3701-3740)
 *   - RK-10: pending-card reconciliation TOCTOU deleting live card (SessionStore.swift:1932-1990)
 *   - RK-11: LaunchCache concurrent meta.json.tmp race & lost update (LaunchCache.swift:313-372)
 *)
EXTENDS Naturals, FiniteSets

CONSTANT Mode \* "current" or "fixed"

VARIABLES
  scenario,
  \* RK-08
  s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
  \* RK-09
  link, entryState, lastErr,
  \* RK-10
  liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
  \* RK-11
  w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock

vars == <<scenario,
          s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
          link, entryState, lastErr,
          liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
          w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

Cards == {"c1", "c2"}

Init ==
  /\ scenario \in {"RK08", "RK09", "RK10", "RK11"}
  \* RK-08
  /\ s1 = "idle" /\ s2 = "idle"
  /\ was1 = FALSE /\ was2 = FALSE
  /\ aligning = FALSE /\ alignDepth = 0
  /\ pagerInFlight = FALSE /\ pagerClobbered = FALSE
  \* RK-09
  /\ link = "live" /\ entryState = "queued" /\ lastErr = "none"
  \* RK-10
  /\ liveCards = {} /\ localCards = {}
  /\ recState = "idle" /\ recSnap = {}
  /\ recStartGen = 0 /\ cardGen = [c \in Cards |-> 0] /\ gen = 0
  \* RK-11
  /\ w1 = "idle" /\ w2 = "idle"
  /\ tmpOwner = "none" /\ metaScopes = {}
  /\ snap1 = {} /\ snap2 = {}
  /\ tmpRace = FALSE /\ cacheLock = "none"

\* ---- RK-08: aligning boolean latch & pager overwrite ----

RK08_StartSnap1 ==
  /\ scenario = "RK08" /\ s1 = "idle"
  /\ s1' = "running"
  /\ was1' = aligning
  /\ aligning' = TRUE
  /\ alignDepth' = alignDepth + 1
  /\ UNCHANGED <<scenario, s2, was2, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK08_StartSnap2 ==
  /\ scenario = "RK08" /\ s2 = "idle"
  /\ s2' = "running"
  /\ was2' = aligning
  /\ aligning' = TRUE
  /\ alignDepth' = alignDepth + 1
  /\ UNCHANGED <<scenario, s1, was1, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK08_FinishSnap1 ==
  /\ scenario = "RK08" /\ s1 = "running"
  /\ s1' = "done"
  /\ IF Mode = "current" THEN
       /\ aligning' = was1
       /\ alignDepth' = alignDepth - 1
       /\ pagerClobbered' = (pagerClobbered \/ pagerInFlight)
     ELSE
       /\ alignDepth' = alignDepth - 1
       /\ aligning' = (alignDepth - 1 > 0)
       /\ UNCHANGED pagerClobbered
  /\ UNCHANGED <<scenario, s2, was1, was2, pagerInFlight,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK08_FinishSnap2 ==
  /\ scenario = "RK08" /\ s2 = "running"
  /\ s2' = "done"
  /\ IF Mode = "current" THEN
       /\ aligning' = was2
       /\ alignDepth' = alignDepth - 1
       /\ pagerClobbered' = (pagerClobbered \/ pagerInFlight)
     ELSE
       /\ alignDepth' = alignDepth - 1
       /\ aligning' = (alignDepth - 1 > 0)
       /\ UNCHANGED pagerClobbered
  /\ UNCHANGED <<scenario, s1, was1, was2, pagerInFlight,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK08_TogglePager ==
  /\ scenario = "RK08"
  /\ pagerInFlight' = ~pagerInFlight
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

\* ---- RK-09: Outbox permanent deadlock on transient disconnect ----

RK09_PumpStart ==
  /\ scenario = "RK09" /\ link = "live" /\ entryState = "queued"
  /\ entryState' = "sending"
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK09_SendOk ==
  /\ scenario = "RK09" /\ link = "live" /\ entryState = "sending"
  /\ entryState' = "delivered" /\ lastErr' = "none"
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK09_TransientDisconnect ==
  /\ scenario = "RK09" /\ entryState = "sending"
  /\ link' = "down"
  /\ lastErr' = "transient_disconnect"
  /\ IF Mode = "current" THEN
       \* Bug (SessionStore.swift:3715): marks entry.failure permanently on transient disconnect
       entryState' = "failed_permanent"
     ELSE
       \* Fix: leave entry queued (failure = nil) for retry on reconnect
       entryState' = "queued"
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK09_HostRefused ==
  /\ scenario = "RK09" /\ entryState = "sending"
  /\ entryState' = "failed_permanent" /\ lastErr' = "host_refused"
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK09_LinkRecover ==
  /\ scenario = "RK09" /\ link = "down"
  /\ link' = "live"
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

\* ---- RK-10: Pending-card reconciliation TOCTOU ----

RK10_StartReconcile ==
  /\ scenario = "RK10" /\ recState = "idle"
  /\ recState' = "inflight"
  /\ recSnap' = liveCards
  /\ recStartGen' = gen
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr, liveCards, localCards, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK10_NewLiveCard(c) ==
  /\ scenario = "RK10" /\ c \notin liveCards /\ gen < 2
  /\ liveCards' = liveCards \cup {c}
  /\ localCards' = localCards \cup {c}
  /\ gen' = gen + 1
  /\ cardGen' = [cardGen EXCEPT ![c] = gen + 1]
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr, recState, recSnap, recStartGen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

RK10_FinishReconcile ==
  /\ scenario = "RK10" /\ recState = "inflight"
  /\ recState' = "idle"
  /\ IF Mode = "current" THEN
       \* Bug (SessionStore.swift:1975-1979): retires held \ listed regardless of arrival time
       localCards' = recSnap
     ELSE
       \* Fix: only retire cards whose arrival predates the reconcile request
       localCards' = recSnap \cup {c \in localCards : cardGen[c] > recStartGen}
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr, liveCards, recSnap, recStartGen, cardGen, gen,
                 w1, w2, tmpOwner, metaScopes, snap1, snap2, tmpRace, cacheLock>>

\* ---- RK-11: LaunchCache concurrent meta.json.tmp race & lost update ----

RK11_W1Read ==
  /\ scenario = "RK11" /\ w1 = "idle"
  /\ (Mode = "fixed" => cacheLock = "none")
  /\ w1' = "read" /\ snap1' = metaScopes
  /\ cacheLock' = IF Mode = "fixed" THEN "w1" ELSE cacheLock
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w2, tmpOwner, metaScopes, snap2, tmpRace>>

RK11_W1WriteTmp ==
  /\ scenario = "RK11" /\ w1 = "read"
  /\ w1' = "tmp"
  /\ tmpRace' = (tmpRace \/ (Mode = "current" /\ tmpOwner # "none"))
  /\ tmpOwner' = "w1"
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w2, metaScopes, snap1, snap2, cacheLock>>

RK11_W1Rename ==
  /\ scenario = "RK11" /\ w1 = "tmp"
  /\ w1' = "done"
  /\ tmpRace' = (tmpRace \/ (Mode = "current" /\ tmpOwner # "w1"))
  /\ metaScopes' = snap1 \cup {"sessions"}
  /\ tmpOwner' = "none"
  /\ cacheLock' = IF Mode = "fixed" THEN "none" ELSE cacheLock
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w2, snap1, snap2>>

RK11_W2Read ==
  /\ scenario = "RK11" /\ w2 = "idle"
  /\ (Mode = "fixed" => cacheLock = "none")
  /\ w2' = "read" /\ snap2' = metaScopes
  /\ cacheLock' = IF Mode = "fixed" THEN "w2" ELSE cacheLock
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, tmpOwner, metaScopes, snap1, tmpRace>>

RK11_W2WriteTmp ==
  /\ scenario = "RK11" /\ w2 = "read"
  /\ w2' = "tmp"
  /\ tmpRace' = (tmpRace \/ (Mode = "current" /\ tmpOwner # "none"))
  /\ tmpOwner' = "w2"
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, metaScopes, snap1, snap2, cacheLock>>

RK11_W2Rename ==
  /\ scenario = "RK11" /\ w2 = "tmp"
  /\ w2' = "done"
  /\ tmpRace' = (tmpRace \/ (Mode = "current" /\ tmpOwner # "w2"))
  /\ metaScopes' = snap2 \cup {"board"}
  /\ tmpOwner' = "none"
  /\ cacheLock' = IF Mode = "fixed" THEN "none" ELSE cacheLock
  /\ UNCHANGED <<scenario, s1, s2, was1, was2, aligning, alignDepth, pagerInFlight, pagerClobbered,
                 link, entryState, lastErr,
                 liveCards, localCards, recState, recSnap, recStartGen, cardGen, gen,
                 w1, snap1, snap2>>

Stutter == UNCHANGED vars

Next ==
  \/ RK08_StartSnap1 \/ RK08_StartSnap2 \/ RK08_FinishSnap1 \/ RK08_FinishSnap2 \/ RK08_TogglePager
  \/ RK09_PumpStart \/ RK09_SendOk \/ RK09_TransientDisconnect \/ RK09_HostRefused \/ RK09_LinkRecover
  \/ RK10_StartReconcile \/ (\E c \in Cards : RK10_NewLiveCard(c)) \/ RK10_FinishReconcile
  \/ RK11_W1Read \/ RK11_W1WriteTmp \/ RK11_W1Rename
  \/ RK11_W2Read \/ RK11_W2WriteTmp \/ RK11_W2Rename
  \/ Stutter

Spec == Init /\ [][Next]_vars

\* ---- Invariants ----

Inv_RK08_AligningAndPager ==
  scenario = "RK08" => ((aligning <=> (s1 = "running" \/ s2 = "running")) /\ ~pagerClobbered)

Inv_RK09_NoTransientDeadlock ==
  scenario = "RK09" => ~(entryState = "failed_permanent" /\ lastErr = "transient_disconnect")

Inv_RK10_LiveCardNotDeleted ==
  scenario = "RK10" => (liveCards \subseteq localCards)

Inv_RK11_LaunchCacheIntegrity ==
  scenario = "RK11" => (~tmpRace /\ (w1 = "done" => "sessions" \in metaScopes) /\ (w2 = "done" => "board" \in metaScopes))

Inv_All ==
  /\ Inv_RK08_AligningAndPager
  /\ Inv_RK09_NoTransientDeadlock
  /\ Inv_RK10_LiveCardNotDeleted
  /\ Inv_RK11_LaunchCacheIntegrity

================================================================================
