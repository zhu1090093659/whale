--------------------------- MODULE RelayBridgeStream ---------------------------
(*
 * Formal model of Server/go/internal/relay/{bridge.go, stream.go, server.go, control.go}:
 *   - GO-01: Single-reader deadlock on downstream close (bridge.go:305-329, stream.go:178-183,405-427)
 *   - GO-03: Released lease stays attached / can re-attach (control.go:224-250, server.go:130-180)
 *)
EXTENDS Naturals

CONSTANT Mode \* "current" or "fixed"

VARIABLES
  scenario,
  \* GO-01 variables
  qLen,
  ended,
  readerState,
  dsState,
  \* GO-03 variables
  leaseState,
  connectorAttached

vars == <<scenario, qLen, ended, readerState, dsState, leaseState, connectorAttached>>

QCap == 2

Init ==
  /\ scenario \in {"GO01", "GO03"}
  /\ qLen = 0
  /\ ended = FALSE
  /\ readerState = "idle"
  /\ dsState = "open"
  /\ leaseState = "none"
  /\ connectorAttached = FALSE

\* ---- GO-01: Single connector reader goroutine vs downstream WS stream ----

GO01_ConnectorPushStart ==
  /\ scenario = "GO01"
  /\ readerState = "idle"
  /\ dsState = "open"
  /\ IF qLen < QCap THEN
       /\ qLen' = qLen + 1
       /\ readerState' = "idle"
     ELSE IF ended THEN
       /\ UNCHANGED <<qLen, readerState>>
     ELSE
       /\ readerState' = "blocked_push"
       /\ UNCHANGED qLen
  /\ UNCHANGED <<scenario, ended, dsState, leaseState, connectorAttached>>

GO01_ConnectorPushUnblock ==
  /\ scenario = "GO01"
  /\ readerState = "blocked_push"
  /\ IF qLen < QCap THEN
       /\ qLen' = qLen + 1
       /\ readerState' = "idle"
     ELSE IF ended THEN
       /\ readerState' = "idle"
       /\ UNCHANGED qLen
     ELSE FALSE
  /\ UNCHANGED <<scenario, ended, dsState, leaseState, connectorAttached>>

GO01_DownstreamDrain ==
  /\ scenario = "GO01"
  /\ dsState = "open"
  /\ qLen > 0
  /\ qLen' = qLen - 1
  /\ UNCHANGED <<scenario, ended, readerState, dsState, leaseState, connectorAttached>>

GO01_DownstreamClose ==
  /\ scenario = "GO01"
  /\ dsState = "open"
  /\ dsState' = "exited"
  /\ IF Mode = "current" THEN
       \* Bug (stream.go:412-425): serveDownstreamSocket returns without closing stream.ended
       UNCHANGED ended
     ELSE
       \* Fix: defer stream.closeEnded() closes s.ended on every exit path
       ended' = TRUE
  /\ UNCHANGED <<scenario, qLen, readerState, leaseState, connectorAttached>>

\* ---- GO-03: Lease release vs connector attachment ----

GO03_ClaimLease ==
  /\ scenario = "GO03"
  /\ leaseState \in {"none", "released"}
  /\ leaseState' = "claimed"
  /\ UNCHANGED <<scenario, qLen, ended, readerState, dsState, connectorAttached>>

GO03_AttachConnector ==
  /\ scenario = "GO03"
  /\ ~connectorAttached
  /\ IF Mode = "current" THEN
       \* Bug (server.go:150-161): handleConnector never checks lease.ReleasedAt != nil
       leaseState \in {"claimed", "released"}
     ELSE
       \* Fix: reject attach if lease.ReleasedAt != nil
       leaseState = "claimed"
  /\ connectorAttached' = TRUE
  /\ UNCHANGED <<scenario, qLen, ended, readerState, dsState, leaseState>>

GO03_ReleaseLease ==
  /\ scenario = "GO03"
  /\ leaseState = "claimed"
  /\ leaseState' = "released"
  /\ IF Mode = "current" THEN
       \* Bug (control.go:244-249): handleRelease only updates SQLite, never closes live connector
       UNCHANGED connectorAttached
     ELSE
       \* Fix: handleRelease also closes/evicts the active connector socket
       connectorAttached' = FALSE
  /\ UNCHANGED <<scenario, qLen, ended, readerState, dsState>>

GO03_DetachConnector ==
  /\ scenario = "GO03"
  /\ connectorAttached
  /\ connectorAttached' = FALSE
  /\ UNCHANGED <<scenario, qLen, ended, readerState, dsState, leaseState>>

Stutter == UNCHANGED vars

Next ==
  \/ GO01_ConnectorPushStart
  \/ GO01_ConnectorPushUnblock
  \/ GO01_DownstreamDrain
  \/ GO01_DownstreamClose
  \/ GO03_ClaimLease
  \/ GO03_AttachConnector
  \/ GO03_ReleaseLease
  \/ GO03_DetachConnector
  \/ Stutter

Spec == Init /\ [][Next]_vars

\* ---- Invariants ----

Inv_GO01_NoReaderDeadlock ==
  scenario = "GO01" => ~(dsState = "exited" /\ readerState = "blocked_push" /\ ~ended)

Inv_GO03_ReleasedNotAttached ==
  scenario = "GO03" => ~(leaseState = "released" /\ connectorAttached)

Inv_All ==
  /\ Inv_GO01_NoReaderDeadlock
  /\ Inv_GO03_ReleasedNotAttached

================================================================================
