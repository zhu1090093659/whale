------------------------------ MODULE DiscordBot -------------------------------
(*
 * Formal model of discord/bot/lib/{gateway.mjs, feedback.mjs, state.mjs}:
 *   - BOT-01: pre-READY zombie hang & stale #seq on reconnect (gateway.mjs:176-195, 238-252)
 *   - BOT-02: concurrent reply cap > 3 & state.json.tmp collision (feedback.mjs:544-572, state.mjs:118-124)
 *   - BOT-04: stale tag overwrite & > 5 forum tags (feedback.mjs:457-476, 572, 788)
 *)
EXTENDS Naturals, FiniteSets

CONSTANT Mode \* "current" or "fixed"

VARIABLES
  scenario,
  \* BOT-01
  gwState, seq, unanswered, zombieHung, sentStaleSeq,
  \* BOT-02
  replyCount, e1, e2, tmpBusy, tmpCollision, threadLock, saveLock,
  \* BOT-04
  serverTags, snapTags, botStep, modAdded

vars == <<scenario,
          gwState, seq, unanswered, zombieHung, sentStaleSeq,
          replyCount, e1, e2, tmpBusy, tmpCollision, threadLock, saveLock,
          serverTags, snapTags, botStep, modAdded>>

Init ==
  /\ scenario \in {"BOT01", "BOT02", "BOT04_stale", "BOT04_cap"}
  \* BOT-01
  /\ gwState = "wait_ready" /\ seq = 0 /\ unanswered = 0
  /\ zombieHung = FALSE /\ sentStaleSeq = FALSE
  \* BOT-02
  /\ replyCount = 2 /\ e1 = "idle" /\ e2 = "idle"
  /\ tmpBusy = FALSE /\ tmpCollision = FALSE
  /\ threadLock = "none" /\ saveLock = "none"
  \* BOT-04
  /\ serverTags = IF scenario = "BOT04_cap" THEN {1, 2, 3, 4, 5} ELSE {1, 2, 3, 4}
  /\ snapTags = {} /\ botStep = "idle" /\ modAdded = FALSE

\* ---- BOT-01: Pre-READY zombie hang & stale #seq ----

BOT01_RecvReady ==
  /\ scenario = "BOT01" /\ gwState = "wait_ready"
  /\ gwState' = "ready" /\ seq' = 1 /\ unanswered' = 0
  /\ UNCHANGED <<scenario, zombieHung, sentStaleSeq,
                 replyCount, e1, e2, tmpBusy, tmpCollision, threadLock, saveLock,
                 serverTags, snapTags, botStep, modAdded>>

BOT01_Reconnect ==
  /\ scenario = "BOT01" /\ gwState = "ready"
  /\ gwState' = "wait_ready" /\ unanswered' = 0
  /\ IF Mode = "current" THEN
       \* Bug (gateway.mjs:176-195): #startReconnect does not reset #seq = null
       UNCHANGED seq
     ELSE
       \* Fix: reset #seq = null on fresh IDENTIFY reconnect
       seq' = 0
  /\ UNCHANGED <<scenario, zombieHung, sentStaleSeq,
                 replyCount, e1, e2, tmpBusy, tmpCollision, threadLock, saveLock,
                 serverTags, snapTags, botStep, modAdded>>

BOT01_HeartbeatNoAck ==
  /\ scenario = "BOT01" /\ gwState = "wait_ready"
  /\ IF Mode = "current" THEN
       \* Bug (gateway.mjs:239): if (this.#ready) skips zombie detection pre-READY
       /\ zombieHung' = TRUE
       /\ sentStaleSeq' = (sentStaleSeq \/ seq # 0)
       /\ UNCHANGED <<gwState, unanswered>>
     ELSE
       \* Fix: count unanswered ticks even pre-READY, reconnect at >= 2
       IF unanswered + 1 >= 2 THEN
         /\ gwState' = "reconnected" /\ unanswered' = 0
         /\ UNCHANGED <<zombieHung, sentStaleSeq>>
       ELSE
         /\ unanswered' = unanswered + 1
         /\ UNCHANGED <<gwState, zombieHung, sentStaleSeq>>
  /\ UNCHANGED <<scenario, seq,
                 replyCount, e1, e2, tmpBusy, tmpCollision, threadLock, saveLock,
                 serverTags, snapTags, botStep, modAdded>>

\* ---- BOT-02: Concurrent reply cap > 3 & state.json.tmp collision ----

BOT02_E1Decide ==
  /\ scenario = "BOT02" /\ e1 = "idle" /\ replyCount < 3
  /\ (Mode = "fixed" => threadLock = "none")
  /\ e1' = "checked"
  /\ threadLock' = IF Mode = "fixed" THEN "e1" ELSE threadLock
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e2, tmpBusy, tmpCollision, saveLock,
                 serverTags, snapTags, botStep, modAdded>>

BOT02_E1Post ==
  /\ scenario = "BOT02" /\ e1 = "checked"
  /\ e1' = "replied" /\ replyCount' = replyCount + 1
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 e2, tmpBusy, tmpCollision, threadLock, saveLock,
                 serverTags, snapTags, botStep, modAdded>>

BOT02_E1SaveTmp ==
  /\ scenario = "BOT02" /\ e1 = "replied"
  /\ (Mode = "fixed" => saveLock = "none")
  /\ e1' = "writing_tmp"
  /\ tmpCollision' = (tmpCollision \/ (Mode = "current" /\ tmpBusy))
  /\ tmpBusy' = TRUE
  /\ saveLock' = IF Mode = "fixed" THEN "e1" ELSE saveLock
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e2, threadLock,
                 serverTags, snapTags, botStep, modAdded>>

BOT02_E1SaveRename ==
  /\ scenario = "BOT02" /\ e1 = "writing_tmp"
  /\ e1' = "done" /\ tmpBusy' = FALSE
  /\ saveLock' = IF Mode = "fixed" THEN "none" ELSE saveLock
  /\ threadLock' = IF Mode = "fixed" THEN "none" ELSE threadLock
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e2, tmpCollision,
                 serverTags, snapTags, botStep, modAdded>>

BOT02_E2Decide ==
  /\ scenario = "BOT02" /\ e2 = "idle" /\ replyCount < 3
  /\ (Mode = "fixed" => threadLock = "none")
  /\ e2' = "checked"
  /\ threadLock' = IF Mode = "fixed" THEN "e2" ELSE threadLock
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e1, tmpBusy, tmpCollision, saveLock,
                 serverTags, snapTags, botStep, modAdded>>

BOT02_E2Post ==
  /\ scenario = "BOT02" /\ e2 = "checked"
  /\ e2' = "replied" /\ replyCount' = replyCount + 1
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 e1, tmpBusy, tmpCollision, threadLock, saveLock,
                 serverTags, snapTags, botStep, modAdded>>

BOT02_E2SaveTmp ==
  /\ scenario = "BOT02" /\ e2 = "replied"
  /\ (Mode = "fixed" => saveLock = "none")
  /\ e2' = "writing_tmp"
  /\ tmpCollision' = (tmpCollision \/ (Mode = "current" /\ tmpBusy))
  /\ tmpBusy' = TRUE
  /\ saveLock' = IF Mode = "fixed" THEN "e2" ELSE saveLock
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e1, threadLock,
                 serverTags, snapTags, botStep, modAdded>>

BOT02_E2SaveRename ==
  /\ scenario = "BOT02" /\ e2 = "writing_tmp"
  /\ e2' = "done" /\ tmpBusy' = FALSE
  /\ saveLock' = IF Mode = "fixed" THEN "none" ELSE saveLock
  /\ threadLock' = IF Mode = "fixed" THEN "none" ELSE threadLock
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e1, tmpCollision,
                 serverTags, snapTags, botStep, modAdded>>

\* ---- BOT-04: Stale tag overwrite & > 5 forum tags ----

BOT04_ReadTags ==
  /\ scenario \in {"BOT04_stale", "BOT04_cap"} /\ botStep = "idle"
  /\ botStep' = "read" /\ snapTags' = serverTags
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e1, e2, tmpBusy, tmpCollision, threadLock, saveLock,
                 serverTags, modAdded>>

BOT04_ModAddsTag5 ==
  /\ scenario = "BOT04_stale" /\ ~modAdded /\ 5 \notin serverTags /\ Cardinality(serverTags) < 5
  /\ modAdded' = TRUE /\ serverTags' = serverTags \cup {5}
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e1, e2, tmpBusy, tmpCollision, threadLock, saveLock,
                 snapTags, botStep>>

BOT04_ApplyBotTag6 ==
  /\ scenario \in {"BOT04_stale", "BOT04_cap"} /\ botStep = "read"
  /\ botStep' = "done"
  /\ IF Mode = "current" THEN
       \* Bug (feedback.mjs:457-476): uses stale snapTags and does not cap at 5 tags
       serverTags' = snapTags \cup {6}
     ELSE
       \* Fix: re-read fresh serverTags and cap at Discord's 5-tag limit
       LET fresh == serverTags IN
       serverTags' = IF Cardinality(fresh) < 5 THEN fresh \cup {6} ELSE fresh
  /\ UNCHANGED <<scenario, gwState, seq, unanswered, zombieHung, sentStaleSeq,
                 replyCount, e1, e2, tmpBusy, tmpCollision, threadLock, saveLock,
                 snapTags, modAdded>>

Stutter == UNCHANGED vars

Next ==
  \/ BOT01_RecvReady \/ BOT01_Reconnect \/ BOT01_HeartbeatNoAck
  \/ BOT02_E1Decide \/ BOT02_E1Post \/ BOT02_E1SaveTmp \/ BOT02_E1SaveRename
  \/ BOT02_E2Decide \/ BOT02_E2Post \/ BOT02_E2SaveTmp \/ BOT02_E2SaveRename
  \/ BOT04_ReadTags \/ BOT04_ModAddsTag5 \/ BOT04_ApplyBotTag6
  \/ Stutter

Spec == Init /\ [][Next]_vars

\* ---- Invariants ----

Inv_BOT01_GatewayLivenessAndSeq ==
  scenario = "BOT01" => (~zombieHung /\ ~sentStaleSeq)

Inv_BOT02_ReplyCapAndStateSave ==
  scenario = "BOT02" => (replyCount <= 3 /\ ~tmpCollision)

Inv_BOT04_TagsFreshAndBounded ==
  (scenario \in {"BOT04_stale", "BOT04_cap"}) =>
    (Cardinality(serverTags) <= 5 /\ (modAdded => 5 \in serverTags))

Inv_All ==
  /\ Inv_BOT01_GatewayLivenessAndSeq
  /\ Inv_BOT02_ReplyCapAndStateSave
  /\ Inv_BOT04_TagsFreshAndBounded

================================================================================
