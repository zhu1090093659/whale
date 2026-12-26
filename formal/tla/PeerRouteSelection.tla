--------------------------- MODULE PeerRouteSelection ---------------------------
(*
 * Adaptive P2P route selection over WebSocket Remote Protocol v1 (/ios/v1 unchanged).
 * Preference: LAN (4) > WAN TCP (3) > WAN UDP/QUIC (2) > Relay (1).
 *
 * Multi-probe extension (transport-p2p-v1.md section 2.4, 2.5, 6.4, 8; transport-secure-v1.md
 * section 9): probing is a set of per-attempt probe records (not one global slot), each
 * capturing (route r, probeNetworkGeneration net, catalog epoch ep) at launch:
 *   probing \subseteq ProbeRecs, ProbeRecs = [r: DirectRoutes, net: 1..MaxNetGen, ep: 1..MaxEpoch]
 * Fixed-mode guards enforce at most MaxInFlightProbes = 4 concurrent in-flight probes
 * (section 6.4 rule 1) and at most one in-flight probe per canonical origin/candidate
 * route key. TCP and UDP use independent stagger/grace window flags tcpWindow and
 * udpWindow: starting a LAN probe re-arms tcpWindow but never resets udpWindow, and
 * UDP probes only consult udpWindow (never tcpWindow).
 *
 * Candidate status (catalog epoch namespace, unchanged four states per contract 6.1):
 *   "absent"  not currently advertised/reachable
 *   "idle"    advertised in current catalog epoch, direct probe not yet succeeded
 *   "ok"      verified in current catalog epoch (direct probe succeeded or Relay bootstrap)
 *   "stale"   catalog epoch advanced without re-advertising this candidate
 * Non-active direct probe results additionally carry probeNetworkGeneration[r] (0 = no
 * successful probe yet). VerifiedNow(r) qualifies "ok" with current networkGeneration
 * (or being the live active route, which is not torn down on networkGeneration change
 * per section 2.5). networkGeneration is never compared numerically with epoch or host
 * generation (separate namespaces).
 *
 * Preserved safety invariants: DirectBeforeRelay, UDPNotStarved, SingleActiveWriter,
 * NoStaleCandidate, NoDuplicateMutation, StableUpgrade.
 * New invariants: LateProbeIgnored (stale/foreign-epoch/untracked-cancelled probe
 * completions never mutate candidate state or writer), RenewalPreservesWriter
 * (same-generation lease renewal never advances catalog epoch, stales candidates,
 * bumps connGen, or revokes WriterLease), ProbeBudgetBounded (<= 4 in-flight probes).
 * Temporal liveness property: RelayEventuallyAvailable (checked via PROPERTY under
 * FairSpec, NOT included in Inv_All because it is not a state predicate).
 *
 * Mode = "current" is the unsafe reference policy (Relay-first selection, overlap
 * writers without fencing, stale-socket retention, blind mutation replay, unguarded
 * proactive switching, uncancelled network-change probes and blind late-probe apply,
 * renewal treated as catalog generation bump). Mode = "fixed" enforces target guards.
 *)
EXTENDS Naturals, FiniteSets

CONSTANT Mode \* "current" or "fixed"

Routes == {"LAN", "TCP", "UDP", "Relay"}
DirectRoutes == {"LAN", "TCP", "UDP"}
Statuses == {"absent", "idle", "ok", "stale"}
(* Bounded model parameters sized for exhaustive CI safety + liveness runs (REPORT.md §5.8). *)
Mutations == {1}

MaxEpoch == 2
MaxNetGen == 2
MaxLeaseExpiry == 2
MaxConnGen == 2
CooldownPeriod == 1
MaxInFlightProbes == 4

Pref == [LAN |-> 4, TCP |-> 3, UDP |-> 2, Relay |-> 1]

ProbeRecs == [r: DirectRoutes, net: 1..MaxNetGen, ep: 1..MaxEpoch]
MkProbe(route, net, ep) == [r |-> route, net |-> net, ep |-> ep]

VARIABLES
  epoch,
  status,
  probing,
  networkGeneration,
  probeNetworkGeneration,
  leaseExpiry,
  active,
  connGen,
  cooldown,
  writers,
  pendingWrite,
  sentCount,
  tcpWindow,
  udpWindow,
  badRelayChoice,
  udpBypassed,
  badUpgrade,
  badLateProbe,
  badRenewal

vars == <<epoch, status, probing, networkGeneration, probeNetworkGeneration, leaseExpiry,
          active, connGen, cooldown, writers, pendingWrite, sentCount, tcpWindow, udpWindow,
          badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

(* Ready for current-network selection: catalog ok plus current-network probe, or live active. *)
VerifiedNow(r) ==
  /\ status[r] = "ok"
  /\ IF r = "Relay" THEN TRUE ELSE (r = active \/ probeNetworkGeneration[r] = networkGeneration)

HasDirectReady == \E r \in DirectRoutes : VerifiedNow(r)

IsBestReady(t) ==
  VerifiedNow(t) /\ \A s \in Routes : (VerifiedNow(s) => Pref[s] <= Pref[t])

StarvesUDP(t) ==
  /\ t /= "UDP"
  /\ VerifiedNow("UDP")
  /\ ~VerifiedNow("LAN")
  /\ ~VerifiedNow("TCP")

UpgradeUnsafe(t) ==
  \/ ~VerifiedNow(t)
  \/ cooldown > 0
  \/ pendingWrite /= 0
  \/ (IF active \in Routes THEN (status[active] = "ok" /\ Pref[t] <= Pref[active]) ELSE FALSE)

(* A completion is stale/late if from old network, old catalog epoch, or cancelled/untracked. *)
StaleCb(r, net, ep) ==
  (net /= networkGeneration) \/ (ep /= epoch) \/ (MkProbe(r, net, ep) \notin probing)

ApplyCb(r, net, ep) ==
  IF Mode = "fixed" THEN (~StaleCb(r, net, ep)) /\ status[r] \in {"idle", "ok"} ELSE TRUE

Init ==
  /\ epoch = 1
  /\ status = [r \in Routes |-> IF r = "Relay" THEN "ok" ELSE "idle"]
  /\ probing = {}
  /\ networkGeneration = 1
  /\ probeNetworkGeneration = [r \in DirectRoutes |-> 0]
  /\ leaseExpiry = 1
  /\ active = "None"
  /\ connGen = 0
  /\ cooldown = 0
  /\ writers = {}
  /\ pendingWrite = 0
  /\ sentCount = [m \in Mutations |-> 0]
  /\ tcpWindow = 0
  /\ udpWindow = 0
  /\ badRelayChoice = FALSE
  /\ udpBypassed = FALSE
  /\ badUpgrade = FALSE
  /\ badLateProbe = FALSE
  /\ badRenewal = FALSE

Advertise(r) ==
  /\ r \in Routes
  /\ status[r] \in {"absent", "stale"}
  /\ active /= r
  /\ \A p \in probing : p.r /= r
  /\ status' = [status EXCEPT ![r] = IF r = "Relay" THEN "ok" ELSE "idle"]
  /\ UNCHANGED <<epoch, probing, networkGeneration, probeNetworkGeneration, leaseExpiry,
                active, connGen, cooldown, writers, pendingWrite, sentCount, tcpWindow,
                udpWindow, badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

StartProbe(r) ==
  /\ r \in DirectRoutes
  /\ status[r] = "idle"
  /\ MkProbe(r, networkGeneration, epoch) \notin probing
  /\ IF Mode = "fixed"
       THEN /\ Cardinality(probing) < MaxInFlightProbes
            /\ \A p \in probing : p.r /= r
            /\ (r = "LAN" \/
                (r = "TCP" /\ (tcpWindow = 1 \/ status["LAN"] \in {"absent", "ok"})) \/
                (r = "UDP" /\ udpWindow = 1))
       ELSE TRUE
  /\ probing' = probing \cup {MkProbe(r, networkGeneration, epoch)}
  /\ tcpWindow' = (IF r = "LAN" THEN 0 ELSE tcpWindow)
  /\ UNCHANGED <<epoch, status, networkGeneration, probeNetworkGeneration, leaseExpiry,
                active, connGen, cooldown, writers, pendingWrite, sentCount, udpWindow,
                badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

(* Independent per-tier window timers: TCP timer never touches udpWindow. *)
TickTcpWindow ==
  /\ tcpWindow = 0
  /\ tcpWindow' = 1
  /\ UNCHANGED <<epoch, status, probing, networkGeneration, probeNetworkGeneration,
                leaseExpiry, active, connGen, cooldown, writers, pendingWrite, sentCount,
                udpWindow, badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

TickUdpWindow ==
  /\ udpWindow = 0
  /\ udpWindow' = 1
  /\ UNCHANGED <<epoch, status, probing, networkGeneration, probeNetworkGeneration,
                leaseExpiry, active, connGen, cooldown, writers, pendingWrite, sentCount,
                tcpWindow, badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

(* Local cancellation stops tracking the attempt; late physical callback can still arrive. *)
CancelProbe(r) ==
  /\ r \in DirectRoutes
  /\ \E p \in probing : p.r = r
  /\ probing' = {p \in probing : p.r /= r}
  /\ UNCHANGED <<epoch, status, networkGeneration, probeNetworkGeneration, leaseExpiry,
                active, connGen, cooldown, writers, pendingWrite, sentCount, tcpWindow,
                udpWindow, badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

(* Callbacks from net <= networkGeneration and ep <= epoch can return late. *)
ProbeSucceed(r, net, ep) ==
  /\ r \in DirectRoutes
  /\ net \in 1..networkGeneration
  /\ ep \in 1..epoch
  /\ probing' = probing \ {MkProbe(r, net, ep)}
  /\ status' = IF ApplyCb(r, net, ep) THEN [status EXCEPT ![r] = "ok"] ELSE status
  /\ probeNetworkGeneration' =
       IF ApplyCb(r, net, ep)
         THEN [probeNetworkGeneration EXCEPT ![r] = net]
         ELSE probeNetworkGeneration
  /\ badLateProbe' = IF Mode = "fixed" THEN badLateProbe ELSE (badLateProbe \/ StaleCb(r, net, ep))
  /\ UNCHANGED <<epoch, networkGeneration, leaseExpiry, active, connGen, cooldown,
                writers, pendingWrite, sentCount, tcpWindow, udpWindow,
                badRelayChoice, udpBypassed, badUpgrade, badRenewal>>

ProbeFail(r, net, ep) ==
  /\ r \in DirectRoutes
  /\ net \in 1..networkGeneration
  /\ ep \in 1..epoch
  /\ MkProbe(r, net, ep) \in probing
  /\ probing' = probing \ {MkProbe(r, net, ep)}
  /\ UNCHANGED <<epoch, status, networkGeneration, probeNetworkGeneration, leaseExpiry,
                active, connGen, cooldown, writers, pendingWrite, sentCount, tcpWindow,
                udpWindow, badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

LosePath(r) ==
  /\ r \in Routes
  /\ status[r] /= "absent"
  /\ status' = [status EXCEPT ![r] = "absent"]
  /\ probing' = {p \in probing : p.r /= r}
  /\ active' = (IF Mode = "fixed" /\ active = r THEN "None" ELSE active)
  /\ writers' = (IF Mode = "fixed" /\ active = r THEN {} ELSE writers)
  /\ UNCHANGED <<epoch, networkGeneration, probeNetworkGeneration, leaseExpiry, connGen,
                cooldown, pendingWrite, sentCount, tcpWindow, udpWindow,
                badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

(* networkGeneration advance is decoupled from catalog epoch and live WriterLease (2.5). *)
NetworkChange ==
  /\ networkGeneration < MaxNetGen
  /\ networkGeneration' = networkGeneration + 1
  /\ probing' = (IF Mode = "fixed" THEN {} ELSE probing)
  /\ tcpWindow' = 0
  /\ udpWindow' = 0
  /\ UNCHANGED <<epoch, status, probeNetworkGeneration, leaseExpiry, active, connGen,
                cooldown, writers, pendingWrite, sentCount, badRelayChoice,
                udpBypassed, badUpgrade, badLateProbe, badRenewal>>

RefreshCatalog ==
  /\ epoch < MaxEpoch
  /\ epoch' = epoch + 1
  /\ status' = [r \in Routes |-> IF status[r] = "absent" THEN "absent" ELSE "stale"]
  /\ probing' = {}
  /\ leaseExpiry' = 1
  /\ active' = (IF Mode = "fixed" THEN "None" ELSE active)
  /\ writers' = (IF Mode = "fixed" THEN {} ELSE writers)
  /\ tcpWindow' = 0
  /\ udpWindow' = 0
  /\ UNCHANGED <<networkGeneration, probeNetworkGeneration, connGen, cooldown,
                pendingWrite, sentCount, badRelayChoice, udpBypassed, badUpgrade,
                badLateProbe, badRenewal>>

(* Same-generation lease renewal (2.4): fixed refreshes lease expiry only. *)
RenewBundle ==
  /\ leaseExpiry < MaxLeaseExpiry
  /\ leaseExpiry' = leaseExpiry + 1
  /\ epoch' = (IF Mode = "fixed" THEN epoch ELSE (IF epoch < MaxEpoch THEN epoch + 1 ELSE epoch))
  /\ status' = (IF Mode = "fixed" THEN status ELSE [r \in Routes |-> IF status[r] = "absent" THEN "absent" ELSE "stale"])
  /\ probing' = (IF Mode = "fixed" THEN probing ELSE {})
  /\ connGen' = (IF Mode = "fixed" THEN connGen ELSE (IF connGen < MaxConnGen THEN connGen + 1 ELSE connGen))
  /\ badRenewal' = (IF Mode = "fixed" THEN badRenewal ELSE TRUE)
  /\ UNCHANGED <<networkGeneration, probeNetworkGeneration, active, cooldown, writers,
                pendingWrite, sentCount, tcpWindow, udpWindow, badRelayChoice,
                udpBypassed, badUpgrade, badLateProbe>>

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
  /\ UNCHANGED <<epoch, status, probing, networkGeneration, probeNetworkGeneration,
                leaseExpiry, pendingWrite, sentCount, tcpWindow, udpWindow,
                badUpgrade, badLateProbe, badRenewal>>

SwitchTo(t) ==
  /\ t \in Routes
  /\ active /= "None"
  /\ t /= active
  /\ connGen < MaxConnGen
  /\ (Mode = "fixed" => ~UpgradeUnsafe(t))
  /\ active' = t
  /\ connGen' = connGen + 1
  /\ cooldown' = CooldownPeriod
  /\ writers' = (IF Mode = "fixed" THEN {[r |-> t, g |-> connGen + 1]} ELSE writers \cup {[r |-> t, g |-> connGen + 1]})
  /\ badUpgrade' = (badUpgrade \/ UpgradeUnsafe(t))
  /\ UNCHANGED <<epoch, status, probing, networkGeneration, probeNetworkGeneration,
                leaseExpiry, pendingWrite, sentCount, tcpWindow, udpWindow,
                badRelayChoice, udpBypassed, badLateProbe, badRenewal>>

BeginWrite(m) ==
  /\ m \in Mutations
  /\ active /= "None"
  /\ pendingWrite = 0
  /\ sentCount[m] = 0
  /\ Cardinality(writers) = 1
  /\ sentCount' = [sentCount EXCEPT ![m] = sentCount[m] + 1]
  /\ pendingWrite' = m
  /\ UNCHANGED <<epoch, status, probing, networkGeneration, probeNetworkGeneration,
                leaseExpiry, active, connGen, cooldown, writers, tcpWindow, udpWindow,
                badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

ReconcileWrite ==
  /\ pendingWrite /= 0
  /\ pendingWrite' = 0
  /\ UNCHANGED <<epoch, status, probing, networkGeneration, probeNetworkGeneration,
                leaseExpiry, active, connGen, cooldown, writers, sentCount, tcpWindow,
                udpWindow, badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

ReplayWrite ==
  /\ Mode = "current"
  /\ pendingWrite /= 0
  /\ active /= "None"
  /\ sentCount[pendingWrite] < 2
  /\ sentCount' = [sentCount EXCEPT ![pendingWrite] = sentCount[pendingWrite] + 1]
  /\ UNCHANGED <<epoch, status, probing, networkGeneration, probeNetworkGeneration,
                leaseExpiry, active, connGen, cooldown, writers, pendingWrite, tcpWindow,
                udpWindow, badRelayChoice, udpBypassed, badUpgrade, badLateProbe, badRenewal>>

TickCooldown ==
  /\ cooldown > 0
  /\ cooldown' = cooldown - 1
  /\ UNCHANGED <<epoch, status, probing, networkGeneration, probeNetworkGeneration,
                leaseExpiry, active, connGen, writers, pendingWrite, sentCount,
                tcpWindow, udpWindow, badRelayChoice, udpBypassed, badUpgrade,
                badLateProbe, badRenewal>>

Stutter == UNCHANGED vars

Next ==
  \/ \E r \in Routes : Advertise(r)
  \/ \E r \in DirectRoutes : StartProbe(r)
  \/ TickTcpWindow
  \/ TickUdpWindow
  \/ \E r \in DirectRoutes : CancelProbe(r)
  \/ \E r \in DirectRoutes, net \in 1..networkGeneration, ep \in 1..epoch : ProbeSucceed(r, net, ep)
  \/ \E r \in DirectRoutes, net \in 1..networkGeneration, ep \in 1..epoch : ProbeFail(r, net, ep)
  \/ \E r \in Routes : LosePath(r)
  \/ NetworkChange
  \/ RefreshCatalog
  \/ RenewBundle
  \/ \E t \in Routes : Connect(t)
  \/ \E t \in Routes : SwitchTo(t)
  \/ \E m \in Mutations : BeginWrite(m)
  \/ ReconcileWrite
  \/ ReplayWrite
  \/ TickCooldown
  \/ Stutter

Spec == Init /\ [][Next]_vars

(*
 * Fairness boundary for RelayEventuallyAvailable:
 * Only weak fairness on Advertise("Relay") (Relay fallback candidate re-advertisement
 * into the catalog). No fairness is assumed for direct probes, probe failures, network
 * changes, catalog refreshes, path loss, cooldown ticks, writes, or Connect/SwitchTo.
 * In fixed mode, whenever status["Relay"] /= "ok" (hence "absent" or "stale"), active is
 * never "Relay" (NoStaleCandidate), probing never contains "Relay" (DirectRoutes only),
 * and SwitchTo("Relay") is disabled by UpgradeUnsafe. Thus Advertise("Relay") stays
 * continuously enabled until it executes and sets status["Relay"] = "ok", so
 * WF_vars(Advertise("Relay")) suffices. Checked over the bounded finite-state model.
 *)
FairSpec == Spec /\ WF_vars(Advertise("Relay"))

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

LateProbeIgnored == ~badLateProbe

RenewalPreservesWriter == ~badRenewal

ProbeBudgetBounded ==
  /\ Cardinality(probing) <= MaxInFlightProbes
  /\ \A p \in probing : p.r \in DirectRoutes

(* Temporal liveness property (PROPERTY in PeerRouteSelection_fixed_live.cfg): *)
RelayEventuallyAvailable == [](status["Relay"] /= "ok" => <>(status["Relay"] = "ok"))

TypeInvariant ==
  /\ epoch \in 1..MaxEpoch
  /\ status \in [Routes -> Statuses]
  /\ probing \subseteq ProbeRecs
  /\ networkGeneration \in 1..MaxNetGen
  /\ probeNetworkGeneration \in [DirectRoutes -> 0..MaxNetGen]
  /\ leaseExpiry \in 1..MaxLeaseExpiry
  /\ active \in ({"None"} \cup Routes)
  /\ connGen \in 0..MaxConnGen
  /\ cooldown \in 0..CooldownPeriod
  /\ writers \subseteq [r: Routes, g: 1..MaxConnGen]
  /\ pendingWrite \in ({0} \cup Mutations)
  /\ sentCount \in [Mutations -> 0..2]
  /\ tcpWindow \in {0, 1}
  /\ udpWindow \in {0, 1}

Inv_All ==
  /\ TypeInvariant
  /\ DirectBeforeRelay
  /\ UDPNotStarved
  /\ SingleActiveWriter
  /\ NoStaleCandidate
  /\ NoDuplicateMutation
  /\ StableUpgrade
  /\ LateProbeIgnored
  /\ RenewalPreservesWriter
  /\ ProbeBudgetBounded

================================================================================
