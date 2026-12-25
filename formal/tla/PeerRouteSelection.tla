--------------------------- MODULE PeerRouteSelection ---------------------------
(*
 * Adaptive P2P route selection over WebSocket Remote Protocol v1 (/ios/v1 unchanged).
 * Preference: LAN (4) > WAN TCP (3) > WAN UDP/QUIC (2) > Relay (1).
 *
 * Candidate identity is the stable route key in Routes. `status[r]` encodes the
 * candidate catalog generation and probe capability snapshot for route r:
 *   "absent"  not currently advertised/reachable
 *   "idle"    advertised in current catalog epoch, direct probe not yet succeeded
 *   "ok"      verified in current epoch (direct probe succeeded, or Relay bootstrap)
 *   "stale"   catalog epoch advanced without re-advertising this candidate
 *
 * Safety properties modeled (no NAT traversal, QUIC, or liveness claim):
 *   DirectBeforeRelay  choosing Relay is forbidden while any direct candidate is "ok"
 *   UDPNotStarved      Relay never selected over verified UDP when LAN/TCP not ready
 *   SingleActiveWriter at most one writer, on active route and current connGen
 *   NoStaleCandidate   active route and writers stay on current verified generation
 *   NoDuplicateMutation client never dispatches the same mutation ID twice
 *   StableUpgrade      proactive upgrade only after probe success, cooldown expired,
 *                      no in-flight/unreconciled write, and strictly higher preference
 *
 * Mode = "current" is the unsafe reference policy (Relay-first selection, overlap
 * writers without fencing, stale-socket retention, blind mutation replay, unguarded
 * proactive switching). Mode = "fixed" enforces the target guards.
 *)
EXTENDS Naturals, FiniteSets

CONSTANT Mode \* "current" or "fixed"

Routes == {"LAN", "TCP", "UDP", "Relay"}
DirectRoutes == {"LAN", "TCP", "UDP"}
Statuses == {"absent", "idle", "ok", "stale"}
Mutations == {1, 2}

MaxEpoch == 2
MaxConnGen == 4
CooldownPeriod == 2

Pref == [LAN |-> 4, TCP |-> 3, UDP |-> 2, Relay |-> 1]

VARIABLES
  epoch,
  status,
  probing,
  active,
  connGen,
  cooldown,
  writers,
  pendingWrite,
  sentCount,
  badRelayChoice,
  udpBypassed,
  badUpgrade

vars == <<epoch, status, probing, active, connGen, cooldown, writers, pendingWrite,
          sentCount, badRelayChoice, udpBypassed, badUpgrade>>

HasDirectReady == \E r \in DirectRoutes : status[r] = "ok"

IsBestReady(t) ==
  status[t] = "ok" /\ \A s \in Routes : (status[s] = "ok" => Pref[s] <= Pref[t])

StarvesUDP(t) ==
  /\ t /= "UDP"
  /\ status["UDP"] = "ok"
  /\ status["LAN"] /= "ok"
  /\ status["TCP"] /= "ok"

UpgradeUnsafe(t) ==
  \/ status[t] /= "ok"
  \/ cooldown > 0
  \/ pendingWrite /= 0
  \/ (active /= "None" /\ status[active] = "ok" /\ Pref[t] <= Pref[active])

Init ==
  /\ epoch = 1
  /\ status = [r \in Routes |-> IF r = "Relay" THEN "ok" ELSE "idle"]
  /\ probing = "None"
  /\ active = "None"
  /\ connGen = 0
  /\ cooldown = 0
  /\ writers = {}
  /\ pendingWrite = 0
  /\ sentCount = [m \in Mutations |-> 0]
  /\ badRelayChoice = FALSE
  /\ udpBypassed = FALSE
  /\ badUpgrade = FALSE

Advertise(r) ==
  /\ r \in Routes
  /\ status[r] \in {"absent", "stale"}
  /\ active /= r
  /\ probing /= r
  /\ status' = [status EXCEPT ![r] = IF r = "Relay" THEN "ok" ELSE "idle"]
  /\ UNCHANGED <<epoch, probing, active, connGen, cooldown, writers, pendingWrite,
               sentCount, badRelayChoice, udpBypassed, badUpgrade>>

StartProbe(r) ==
  /\ r \in DirectRoutes
  /\ status[r] = "idle"
  /\ probing = "None"
  /\ probing' = r
  /\ UNCHANGED <<epoch, status, active, connGen, cooldown, writers, pendingWrite,
               sentCount, badRelayChoice, udpBypassed, badUpgrade>>

ProbeSucceed(r) ==
  /\ r \in DirectRoutes
  /\ probing = r
  /\ status' = [status EXCEPT ![r] = "ok"]
  /\ probing' = "None"
  /\ UNCHANGED <<epoch, active, connGen, cooldown, writers, pendingWrite,
               sentCount, badRelayChoice, udpBypassed, badUpgrade>>

ProbeFail(r) ==
  /\ r \in DirectRoutes
  /\ probing = r
  /\ probing' = "None"
  /\ UNCHANGED <<epoch, status, active, connGen, cooldown, writers, pendingWrite,
               sentCount, badRelayChoice, udpBypassed, badUpgrade>>

LosePath(r) ==
  /\ r \in Routes
  /\ status[r] /= "absent"
  /\ status' = [status EXCEPT ![r] = "absent"]
  /\ probing' = IF probing = r THEN "None" ELSE probing
  /\ IF Mode = "fixed"
       THEN IF active = r
              THEN /\ active' = "None"
                   /\ writers' = {}
              ELSE /\ UNCHANGED active
                   /\ UNCHANGED writers
       ELSE /\ UNCHANGED active
            /\ UNCHANGED writers
  /\ UNCHANGED <<epoch, connGen, cooldown, pendingWrite, sentCount,
               badRelayChoice, udpBypassed, badUpgrade>>

RefreshCatalog ==
  /\ epoch < MaxEpoch
  /\ epoch' = epoch + 1
  /\ status' = [r \in Routes |-> IF status[r] = "absent" THEN "absent" ELSE "stale"]
  /\ probing' = "None"
  /\ IF Mode = "fixed"
       THEN /\ active' = "None"
            /\ writers' = {}
       ELSE /\ UNCHANGED <<active, writers>>
  /\ UNCHANGED <<connGen, cooldown, pendingWrite, sentCount,
               badRelayChoice, udpBypassed, badUpgrade>>

Connect(t) ==
  /\ t \in Routes
  /\ active = "None"
  /\ status[t] = "ok"
  /\ connGen < MaxConnGen
  /\ (Mode = "fixed" => IsBestReady(t))
  /\ active' = t
  /\ connGen' = connGen + 1
  /\ cooldown' = CooldownPeriod
  /\ writers' = {[r |-> t, g |-> connGen + 1]}
  /\ badRelayChoice' = (badRelayChoice \/ (t = "Relay" /\ HasDirectReady))
  /\ udpBypassed' = (udpBypassed \/ StarvesUDP(t))
  /\ UNCHANGED <<epoch, status, probing, pendingWrite, sentCount, badUpgrade>>

SwitchTo(t) ==
  /\ t \in Routes
  /\ active /= "None"
  /\ t /= active
  /\ connGen < MaxConnGen
  /\ (Mode = "fixed" => ~UpgradeUnsafe(t))
  /\ active' = t
  /\ connGen' = connGen + 1
  /\ cooldown' = CooldownPeriod
  /\ IF Mode = "fixed"
       THEN writers' = {[r |-> t, g |-> connGen + 1]}
       ELSE writers' = writers \cup {[r |-> t, g |-> connGen + 1]}
  /\ badUpgrade' = (badUpgrade \/ UpgradeUnsafe(t))
  /\ UNCHANGED <<epoch, status, probing, pendingWrite, sentCount,
               badRelayChoice, udpBypassed>>

BeginWrite(m) ==
  /\ m \in Mutations
  /\ active /= "None"
  /\ pendingWrite = 0
  /\ sentCount[m] = 0
  /\ Cardinality(writers) = 1
  /\ sentCount' = [sentCount EXCEPT ![m] = sentCount[m] + 1]
  /\ pendingWrite' = m
  /\ UNCHANGED <<epoch, status, probing, active, connGen, cooldown, writers,
               badRelayChoice, udpBypassed, badUpgrade>>

ReconcileWrite ==
  /\ pendingWrite /= 0
  /\ pendingWrite' = 0
  /\ UNCHANGED <<epoch, status, probing, active, connGen, cooldown, writers,
               sentCount, badRelayChoice, udpBypassed, badUpgrade>>

ReplayWrite ==
  /\ Mode = "current"
  /\ pendingWrite /= 0
  /\ active /= "None"
  /\ sentCount[pendingWrite] < 2
  /\ sentCount' = [sentCount EXCEPT ![pendingWrite] = sentCount[pendingWrite] + 1]
  /\ pendingWrite' = pendingWrite
  /\ UNCHANGED <<epoch, status, probing, active, connGen, cooldown, writers,
               badRelayChoice, udpBypassed, badUpgrade>>

TickCooldown ==
  /\ cooldown > 0
  /\ cooldown' = cooldown - 1
  /\ UNCHANGED <<epoch, status, probing, active, connGen, writers, pendingWrite,
               sentCount, badRelayChoice, udpBypassed, badUpgrade>>

Stutter == UNCHANGED vars

Next ==
  \/ \E r \in Routes : Advertise(r)
  \/ \E r \in DirectRoutes : StartProbe(r)
  \/ \E r \in DirectRoutes : ProbeSucceed(r)
  \/ \E r \in DirectRoutes : ProbeFail(r)
  \/ \E r \in Routes : LosePath(r)
  \/ RefreshCatalog
  \/ \E t \in Routes : Connect(t)
  \/ \E t \in Routes : SwitchTo(t)
  \/ \E m \in Mutations : BeginWrite(m)
  \/ ReconcileWrite
  \/ ReplayWrite
  \/ TickCooldown
  \/ Stutter

Spec == Init /\ [][Next]_vars

DirectBeforeRelay == ~badRelayChoice

UDPNotStarved == ~udpBypassed

SingleActiveWriter ==
  /\ Cardinality(writers) <= 1
  /\ \A w \in writers : (w.r = active /\ w.g = connGen)

NoStaleCandidate ==
  /\ (active /= "None" => status[active] = "ok")
  /\ \A w \in writers : w.g = connGen

NoDuplicateMutation ==
  \A m \in Mutations : sentCount[m] <= 1

StableUpgrade ==
  /\ ~badUpgrade
  /\ (active \in DirectRoutes => status[active] = "ok")

Inv_All ==
  /\ DirectBeforeRelay
  /\ UDPNotStarved
  /\ SingleActiveWriter
  /\ NoStaleCandidate
  /\ NoDuplicateMutation
  /\ StableUpgrade

================================================================================
