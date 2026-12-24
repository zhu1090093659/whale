# Agent Note: The Whale App as the team hub's human client

Status: implemented

## Problem

Whale is the remote control for the owner's own DSH host: it speaks protocol v1 over one socket,
and every fact it holds arrives from that socket. Team collaboration is a different product with a
different authority: issues, assignments, review gates, questions and mentions live in a cloud
service (team-hub), which no single host owns.

The design record for that product (in the dsh-web repository, proposed note
2026-10-29-task-board-team-collaboration) makes this App the human member's main entrance: the
inbox, assignments, comments, review decisions and answering an agent's question. So the App has to
carry a second client — HTTPS plus one WebSocket to a deployable cloud hub, with GitHub login — while
staying exactly what it was for the owner's own host.

## Decision

A second client lives in RemoteKit, beside the bridge client and sharing nothing with it:

- TeamHubWire.swift: the frozen protocol's vocabulary — team-hub/PROTOCOL.md in the dsh-web
  repository, commit 67fd994, plus the five member routes and the identity change of addendum A1.
  Members, issues, comments, questions, activity, tokens and the four push categories, in the
  service's own snake_case spellings.
- TeamHubClient.swift: one method per route, with the §1 version header on every request and the
  bearer as a value on the instance. The Host half of §9 (claim, renew-lease, settle, question
  submission and withdrawal) is deliberately absent: a phone is never a Host, and §11 gives a member
  session no access to it. The channel handshake follows the same rule after addendum A4: the bearer
  is an `Authorization` header on the WebSocket request and the URL carries only `protocol_version`
  and `since_seq`, because a credential in a query string is copied into every log, proxy trace and
  crash report that sees the URL.
- TeamHubAuth.swift: PKCE (RFC 7636, S256), the dual-token pair in one Keychain record, and one
  refresh per 401. §2 rotates the refresh token on every refresh, so the pair is stored as one value;
  a second 401 ends the session and clears the item. One refresh is also one flight (A4): a caller
  arriving while a refresh is in the air waits for that answer, because two flights would spend the
  same rotated token and the loser's `INVALID_REFRESH_TOKEN` would end a session that was never in
  trouble.
- TeamHubChannel.swift: §9's frames, the sequence cursor, and the resumption rule ("reconnect with
  the last sequence this client applied"). A resync_required puts the cursor back to zero.
- TeamHubStore.swift: the inbox, the issue list, one issue's comments, activity and questions, and
  the four rules a screen must not get wrong — first response wins a question, an expired or
  withdrawn question stops being offered, a rejection carries instructions, and a socket event is a
  hint to re-read rather than a second source of truth.

The App gains a fifth tab (App/Team) whose traffic never touches the bridge: the inbox, the issue
list, one issue's page with the review gate and the comment thread, and a sheet that creates an issue
and assigns it. The hub's address is a setting in Settings, and a different address ends the session
that belonged to the old one. Push reuses the existing registrar: the same APNs token is registered
with the hub's push_tokens route as well as with the bridge, and §10's four categories are resolved
from the payload's own event_type, issue_id and question_id keys — the hub's payload carries no URL.

Four decisions inside that shape, and the alternative each one rejected:

- **The inbox, the question list and the activity stream are REST answers.** Addendum A1 made all
  three routes; before it, this client derived them from the issue list and the socket. The derived
  version was dropped rather than kept beside the routes, because two answers to "what needs me now"
  diverge the first time a filter changes.
- **The signed-in member comes from GET /api/v1/me.** The member list alone cannot say which row is
  the person holding the phone, and the token grant does not carry an identity in the frozen spec.
  A1 added the route and the grant's member field; the App asks nobody who they are.
- **An agent assignee is named by its id, typed in.** §9 publishes no agent roster route, so the
  create sheet offers the member list the hub answers and a text field for an agent id. This is the
  one place the App shows a raw identifier, and it goes away the day a roster route exists.
- **A hub that is not deployed is a DEBUG fixture, not a stub server.** App/Team/TeamFixture.swift
  fills the store through its own seam with the same types the routes decode into, so the screens
  are proven against the shapes and not against a second model.

## Alternatives considered

**Put the team traffic on the existing bridge socket as new topics.** Rejected: the bridge is the
owner's host, one paired device to one Mac. The hub is a cloud service authoritative over
collaboration fields, and routing one through the other would make every team feature depend on a
Mac being awake and paired.

**Keep deriving the inbox from the issue list and the stream.** Rejected once A1 defined the route.
The derivation needed three client-side joins (reviewer, question recipients by §6, unread mentions)
that no client can keep in step with the hub's own filters; the route is one request and one answer.

**Ask the person which member they are, and remember it.** Rejected: it makes an identity claim into
a preference, and a wrong answer spends one member's session on another's inbox. GET /api/v1/me was
added instead.

**Reuse the existing account session for the hub.** Rejected: the account service and team-hub are
different authorities with different tokens and different lifetimes (2 hours against §2's 30-day
refresh). One token for both would mean one revocation breaking the other.

**An ephemeral browser session for GitHub login.** Rejected: the hub binds a member to the GitHub
account, and an ephemeral session would ask for a password on a phone — a second credential system
this App must not have.

## Consequences

- The hub is not deployed, so the layer's evidence is a URLProtocol fake plus JSON fixtures written
  from the specification (Tests/RemoteKitTests/TeamHub*.swift), and the App's evidence is the DEBUG
  fixture. Nothing in this change has spoken to a real Worker.
- The two seams this record's first draft called open are settled by addendum A2 and implemented as
  written: the agent roster is its own route, and a question and an activity row travel in the shapes
  A2 fixed (object options, an answer object with a selected list, one actor id per activity). This
  client keeps no compatibility branch for the D1 column spellings, so a hub that sent them would be
  a hub this build refuses rather than one it half-reads.
- Two of the hub's landing decisions changed the App rather than only the service: the four human
  transitions (submit for review, complete, retry, cancel) all ride one patch carrying a status, so
  the issue page draws an action only where §4's matrix allows it; and the review gate is drawn for
  the reviewer or an admin, which is the pair the hub enforces on its two review routes. A close code
  of 1008 or 1009 is read as the hub ending the channel on purpose rather than as a network drop.
- The tab is a fifth one. The four existing tabs, the bridge, the transcript, the board and the
  squads are untouched: no existing file's behaviour changed except RootView's tab list, Settings'
  one new row, and the push registrar's second registration and second tap route.
- An agent whose host is offline is still offered by the create sheet, labelled with that state: §5
  keeps the issue on that machine (waiting_host) rather than moving it, so hiding the agent would
  hide the only correct choice.
- A signed-out phone still runs everything else. The team tab is the only screen that asks for a
  hub session, and the hub's absence is one empty state rather than a failure of the app.
- Rate limits are §11's (120 member requests a minute), which is why a burst of socket events is
  coalesced into one read instead of one read per event.
- Addendum A4 corrected four things this layer had read wrong, and each is now a rule with a test:
  `expires_in` is seconds (7,200, two hours) rather than milliseconds, so an access token stops
  looking live for 83 days; a handshake carries its bearer in a header and its version both as a
  query parameter and as §1's header, matching team-hub/contract/ws-handshake.json; the six error
  codes A4 added each have their own sentence rather than one NOT_FOUND standing in for all of them;
  and the Keychain default is `AfterFirstUnlockThisDeviceOnly`, so a bearer never rides a backup
  onto a second phone. Nothing already stored becomes unreadable — `load` matches on class, service
  and account, never on the accessibility attribute, which is a write attribute — and a phone
  restored from a backup answers nil and pairs or signs in again, which is the right answer for a
  device-bound token.
- Not verified: any real hub, any real APNs delivery from the hub, and any on-device run. The
  simulator and device lanes are untouched by this change beyond the build.
