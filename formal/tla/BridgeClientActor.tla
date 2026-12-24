--------------------------- MODULE BridgeClientActor ---------------------------
(*
 * Formal model of Remote/Sources/RemoteKit/{BridgeClient.swift, OriginFailover.swift}
 * and Remote/App/{Team/TeamHubModel.swift, UISurfacePool.swift}:
 *   - RK-03: duplicate seq emitted (BridgeClient.swift:1491-1497)
 *   - RK-04: transmit actor reentrancy & timeout/sentFrames leak (BridgeClient.swift:937-987)
 *   - RK-05: failover mid-epoch reset & LAN hijack (BridgeClient.swift:604-610, OriginFailover.swift:64-67,339-342)
 *   - RK-06: overlapping foregroundProbe orphan task (BridgeClient.swift:1585-1640)
 *   - APP-01: TeamHubModel setHub signs out new account & channel clobber (TeamHubModel.swift:175-198,313-365)
 *   - APP-03: UISurfacePool capacity overflow (UISurfacePool.swift:217-291)
 *)
EXTENDS Naturals, FiniteSets

CONSTANT Mode \* "current" or "fixed"

VARIABLES
  scenario,
  \* RK-03
  expSeq, emitCnt,
  \* RK-04
  pending, txState, sentLeaked, timeoutAlive,
  \* RK-05
  walkRole, midEpoch, walkResetMid, lanHijacked,
  \* RK-06
  fp1, fp2, storedTask, aliveTasks,
  \* APP-01
  acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
  \* APP-03
  poolEntries, poolVisible

vars == <<scenario,
          expSeq, emitCnt,
          pending, txState, sentLeaked, timeoutAlive,
          walkRole, midEpoch, walkResetMid, lanHijacked,
          fp1, fp2, storedTask, aliveTasks,
          acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
          poolEntries, poolVisible>>

Seqs == {1, 2}
PoolKeys == {"k1", "k2", "k3"}
PoolCap == 2

Init ==
  /\ scenario \in {"RK03", "RK04", "RK05", "RK06", "APP01", "APP03"}
  \* RK-03
  /\ expSeq = 1 /\ emitCnt = [s \in Seqs |-> 0]
  \* RK-04
  /\ pending = FALSE /\ txState = "idle" /\ sentLeaked = FALSE /\ timeoutAlive = FALSE
  \* RK-05
  /\ walkRole = "relay" /\ midEpoch = FALSE /\ walkResetMid = FALSE /\ lanHijacked = FALSE
  \* RK-06
  /\ fp1 = "idle" /\ fp2 = "idle" /\ storedTask = "none" /\ aliveTasks = {}
  \* APP-01
  /\ acctGen = 1 /\ signOutPending = FALSE /\ capturedAcct = 0 /\ signedOutNew = FALSE
  /\ chanGen = 1 /\ curChan = 1 /\ oldChanClosing = FALSE
  \* APP-03
  /\ poolEntries = {} /\ poolVisible = {}

\* ---- RK-03: Duplicate seq emitted ----

RK03_RecvEvent(s) ==
  /\ scenario = "RK03"
  /\ emitCnt[s] < 2
  /\ IF s < expSeq THEN
       \* Duplicate verdict
       IF Mode = "current" THEN
         \* Bug (BridgeClient.swift:1497): emits event even when verdict is .duplicate
         /\ emitCnt' = [emitCnt EXCEPT ![s] = @ + 1]
         /\ UNCHANGED expSeq
       ELSE
         \* Fix: drop duplicate event before emit
         UNCHANGED <<emitCnt, expSeq>>
     ELSE
       /\ expSeq' = s + 1
       /\ emitCnt' = [emitCnt EXCEPT ![s] = @ + 1]
  /\ UNCHANGED <<scenario, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

\* ---- RK-04: transmit actor reentrancy & timeout/sentFrames leak ----

RK04_StartReq ==
  /\ scenario = "RK04" /\ txState = "idle"
  /\ pending' = TRUE /\ txState' = "sending"
  /\ UNCHANGED <<scenario, expSeq, emitCnt, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

RK04_Settle ==
  /\ scenario = "RK04" /\ pending
  /\ pending' = FALSE /\ timeoutAlive' = FALSE /\ sentLeaked' = FALSE
  /\ UNCHANGED <<scenario, expSeq, emitCnt, txState,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

RK04_TransmitResume ==
  /\ scenario = "RK04" /\ txState = "sending"
  /\ txState' = "done"
  /\ IF Mode = "current" THEN
       \* Bug (BridgeClient.swift:947-956): no check that pending[id] is still live after await socket.send
       /\ timeoutAlive' = TRUE
       /\ sentLeaked' = ~pending
     ELSE
       \* Fix: guard pending[id] != nil after await socket.send
       IF pending THEN
         /\ timeoutAlive' = TRUE /\ sentLeaked' = FALSE
       ELSE
         /\ UNCHANGED <<timeoutAlive, sentLeaked>>
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

\* ---- RK-05: Failover epoch reset & LAN hijack ----

RK05_FailToLAN ==
  /\ scenario = "RK05" /\ walkRole = "relay"
  /\ walkRole' = "lan" /\ midEpoch' = TRUE
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

RK05_SetLANAddress ==
  /\ scenario = "RK05"
  /\ IF Mode = "current" THEN
       \* Bug (BridgeClient.swift:608): overwrites walk = FailoverWalk(pair) mid-epoch
       /\ walkRole' = "relay"
       /\ walkResetMid' = (walkResetMid \/ midEpoch)
     ELSE
       \* Fix: keep current mid-epoch walk; rearm at epoch start only
       UNCHANGED <<walkRole, walkResetMid>>
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 midEpoch, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

RK05_AdoptAnnouncementOnLANOnly ==
  /\ scenario = "RK05"
  /\ IF Mode = "current" THEN
       \* Bug (OriginFailover.swift:64-67): namesSameHost returns TRUE when base has no hostID (LAN-only)
       lanHijacked' = TRUE
     ELSE
       \* Fix: refuse announcement when base relay has no matching hostID
       UNCHANGED lanHijacked
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

\* ---- RK-06: Overlapping foregroundProbe orphan task ----

RK06_Probe1Start ==
  /\ scenario = "RK06" /\ fp1 = "idle"
  /\ fp1' = "sending"
  /\ aliveTasks' = aliveTasks \ {storedTask}
  /\ storedTask' = "none"
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp2,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

RK06_Probe2Start ==
  /\ scenario = "RK06" /\ fp2 = "idle"
  /\ fp2' = "sending"
  /\ aliveTasks' = aliveTasks \ {storedTask}
  /\ storedTask' = "none"
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

RK06_Probe1Resume ==
  /\ scenario = "RK06" /\ fp1 = "sending"
  /\ fp1' = "done"
  /\ IF Mode = "current" THEN
       \* Bug (BridgeClient.swift:1603): overwrites foregroundProbe without cancelling concurrent task
       /\ storedTask' = "t1"
       /\ aliveTasks' = aliveTasks \cup {"t1"}
     ELSE
       \* Fix: cancel any existing foregroundProbe again after await socket.send
       /\ storedTask' = "t1"
       /\ aliveTasks' = (aliveTasks \ {storedTask}) \cup {"t1"}
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp2,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

RK06_Probe2Resume ==
  /\ scenario = "RK06" /\ fp2 = "sending"
  /\ fp2' = "done"
  /\ IF Mode = "current" THEN
       /\ storedTask' = "t2"
       /\ aliveTasks' = aliveTasks \cup {"t2"}
     ELSE
       /\ storedTask' = "t2"
       /\ aliveTasks' = (aliveTasks \ {storedTask}) \cup {"t2"}
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

\* ---- APP-01: TeamHubModel setHub signs out new account & channel clobber ----

APP01_SetHub ==
  /\ scenario = "APP01" /\ acctGen = 1
  /\ acctGen' = 2
  /\ signOutPending' = TRUE
  /\ capturedAcct' = IF Mode = "current" THEN 0 ELSE 1
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

APP01_RunSignOutTask ==
  /\ scenario = "APP01" /\ signOutPending
  /\ signOutPending' = FALSE
  /\ LET target == IF capturedAcct = 0 THEN acctGen ELSE capturedAcct IN
     signedOutNew' = (signedOutNew \/ target = 2)
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, capturedAcct, chanGen, curChan, oldChanClosing,
                 poolEntries, poolVisible>>

APP01_ReconnectChannel ==
  /\ scenario = "APP01" /\ chanGen = 1
  /\ chanGen' = 2 /\ curChan' = 2 /\ oldChanClosing' = TRUE
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew,
                 poolEntries, poolVisible>>

APP01_OldChannelCatch ==
  /\ scenario = "APP01" /\ oldChanClosing
  /\ oldChanClosing' = FALSE
  /\ IF Mode = "current" THEN
       \* Bug (TeamHubModel.swift:346): unconditionally sets currentChannel = nil
       curChan' = 0
     ELSE
       \* Fix: only clear if currentChannel === oldChannel (1)
       curChan' = IF curChan = 1 THEN 0 ELSE curChan
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen,
                 poolEntries, poolVisible>>

\* ---- APP-03: UISurfacePool capacity overflow ----

APP03_Acquire(k) ==
  /\ scenario = "APP03" /\ k \notin poolEntries
  /\ LET hidden == poolEntries \ poolVisible IN
     IF Cardinality(poolEntries) < PoolCap THEN
       /\ poolEntries' = poolEntries \cup {k}
       /\ poolVisible' = poolVisible \cup {k}
     ELSE IF hidden # {} THEN
       \E v \in hidden :
         /\ poolEntries' = (poolEntries \ {v}) \cup {k}
         /\ poolVisible' = poolVisible \cup {k}
     ELSE
       IF Mode = "current" THEN
         \* Bug (UISurfacePool.swift:231-236): inserts even when all slots are visible
         /\ poolEntries' = poolEntries \cup {k}
         /\ poolVisible' = poolVisible \cup {k}
       ELSE
         \* Fix: enforce hard capacity cap (evict oldest or refuse allocation)
         UNCHANGED <<poolEntries, poolVisible>>
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing>>

APP03_Hide(k) ==
  /\ scenario = "APP03" /\ k \in poolVisible
  /\ poolVisible' = poolVisible \ {k}
  /\ UNCHANGED <<scenario, expSeq, emitCnt, pending, txState, sentLeaked, timeoutAlive,
                 walkRole, midEpoch, walkResetMid, lanHijacked,
                 fp1, fp2, storedTask, aliveTasks,
                 acctGen, signOutPending, capturedAcct, signedOutNew, chanGen, curChan, oldChanClosing,
                 poolEntries>>

Stutter == UNCHANGED vars

Next ==
  \/ (\E s \in Seqs : RK03_RecvEvent(s))
  \/ RK04_StartReq \/ RK04_Settle \/ RK04_TransmitResume
  \/ RK05_FailToLAN \/ RK05_SetLANAddress \/ RK05_AdoptAnnouncementOnLANOnly
  \/ RK06_Probe1Start \/ RK06_Probe2Start \/ RK06_Probe1Resume \/ RK06_Probe2Resume
  \/ APP01_SetHub \/ APP01_RunSignOutTask \/ APP01_ReconnectChannel \/ APP01_OldChannelCatch
  \/ (\E k \in PoolKeys : APP03_Acquire(k)) \/ (\E k \in PoolKeys : APP03_Hide(k))
  \/ Stutter

Spec == Init /\ [][Next]_vars

\* ---- Invariants ----

Inv_RK03_NoDuplicateEmit ==
  scenario = "RK03" => \A s \in Seqs : emitCnt[s] <= 1

Inv_RK04_NoOrphanTimeout ==
  scenario = "RK04" => (~pending => (~timeoutAlive /\ ~sentLeaked))

Inv_RK05_FailoverSafe ==
  scenario = "RK05" => (~walkResetMid /\ ~lanHijacked)

Inv_RK06_SingleForegroundProbe ==
  scenario = "RK06" => (Cardinality(aliveTasks) <= 1 /\ (aliveTasks = {} \/ aliveTasks = {storedTask}))

Inv_APP01_TeamHubSafety ==
  scenario = "APP01" => (~signedOutNew /\ ~(chanGen = 2 /\ curChan = 0))

Inv_APP03_PoolBounded ==
  scenario = "APP03" => Cardinality(poolEntries) <= PoolCap

Inv_All ==
  /\ Inv_RK03_NoDuplicateEmit
  /\ Inv_RK04_NoOrphanTimeout
  /\ Inv_RK05_FailoverSafe
  /\ Inv_RK06_SingleForegroundProbe
  /\ Inv_APP01_TeamHubSafety
  /\ Inv_APP03_PoolBounded

================================================================================
