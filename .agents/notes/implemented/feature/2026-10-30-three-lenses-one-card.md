# Agent Note: Tasks, Squads and Team are three lenses on one card

Status: implemented

## Problem

Whale's Tasks, Agents and Team tabs each owned a separate object. A team issue lived only in the
Team tab, the mirror card the host makes for it lived only in Tasks, and the Agents tab listed
squads without any sign of what an agent was doing. One piece of work was two unrelated rows, the
Team tab let a person answer and review inline from a list, and signing in was a form that asked
for an internal team id. The owner rejected that version and set the product model: one card per
work item, three tabs as three lenses on it. A later naming decision fixed the words: a squad is
the host's roster (a lead preset and members bound to presets, the object squads.v1 serves), an
agent is one member, and the team is the hub's space of people and agents.

## Decision

- **The join is derived, not fetched.** `RemoteKit/WorkItems.swift` builds work items from the
  board snapshot and the hub store. The key is the hub issue id, and the card carries it as data:
  dsh-task-board-team stores the link under `integrations['task-board-team']` (its
  `toPayload`), and `BoardTask` decodes it into `BoardTeamPayload` — `issueId`,
  `issueNumber`, the lease instant and the agent record id are fields, so the join holds
  whatever the card's prose says. The first prompt line the provider also writes
  (`buildMirrorDraft`: `Team issue <id> (issue #<n>) claimed for agent <name>.`) is the
  fallback, used only for a card that carries no payload or a payload with no issue number; a
  prompt that opens with nothing of the sort is still a local card. A mirror whose issue the hub
  store does not hold stays a team card with an unknown stage; an issue with no mirror says
  whether the hub names a host, names none, or names one this phone cannot confirm because its own
  board was not read.
- **The lease deadline is shown; the lease credential is not.** A card that carries a payload says
  when the host's claim lapses, inside the run sentence the card page already prints
  ("Running, started 2m ago, lease ends in 5m") — a clause in an existing row, not a new element,
  and the same typography and slot as before. `leaseToken` travels in the same payload and is
  not decoded at all, so no later edit can render, log or cache it. The hub serves no host display
  name, so a host is still named by the id the payload and the issue carry.
- **Tasks lists every card.** Local cards keep the board's order and gestures; team cards with no
  card here slot into their hub stage's column by age. A row with a hub issue opens the card page;
  a local card keeps the board's sheet.
- **Squads lists rosters, then agents.** Squads first (name, description, member count); a squad's
  page shows each member's host state and the card the hub reports it running, matched to the hub
  agent by name, because the host binds an agent under the member's name and neither record carries
  the other's id. Team agents no squad here defines follow, since a teammate's agent is still an
  executor. The tab keeps the `agents` launch spelling and the `root-title-agents` identifier the
  audit UI test waits on.
- **Team lists obligations.** Review, questions, mentions and assignments are the hub inbox
  verbatim; every row opens the card page, which is the only place a review is decided or a
  question answered. The word squad does not appear there.
- **One card page, two zones.** Execution (the mirror card on this host, its last run, the run's
  session, the card's own sheet; or where the hub says it runs) comes first because it is a few
  rows; Team (review, questions, thread, activity, people) follows.
- **Connecting is one action.** Signed out, each lens shows one sentence and one button; the hub
  address lives in the connection sheet, the team id is adopted from the hub identity, and the
  sign-in shows progress and a readable failure with a retry.

## Alternatives considered

- **Match mirror cards to issues by title.** The mirror title is `#n title`, so a title match would
  usually work, but a renamed issue or two issues with one title would merge two objects. The
  prompt line carries the exact id; a title is a guess.
- **Keep the prompt line as the only key.** It needs no decoding, but it makes the join depend on
  the wording of a card a person can edit, and it cannot carry the lease or the agent id. Kept as
  the fallback instead, for a card the provider wrote before it stored a payload.
- **Decode the whole `integrations` container onto `BoardTask`.** It is the general shape, but the
  same container holds every other provider's payload — the GitHub provider puts a whole issue
  body on the card — and this client reads none of it. `BoardTeamPayload` keeps one provider's
  four fields and drops the lease credential on the way in.
- **Keep the Team tab's "All issues" screen.** It fetched the issue list with a status filter into
  the same store the Tasks lens reads, so visiting it would silently empty Tasks of team cards; and
  Tasks is now the all-cards lens. Removed.
- **Answer questions inline in the Team list.** Faster by one tap, but it makes two places where one
  decision can be made; the brief puts actions on the card page only.

## Consequences

- The join survives a rewrite of a mirror card's prompt: the payload is the key, and
  `WorkItemsTests` pins both paths — a card whose payload and prompt line disagree, a card with
  no payload at all, and the payload that names an id but no number.
- The lease deadline is as fresh as the last board snapshot; the phone never renews a lease or
  polls one. The hub's own record of a claim (`lease_token`, its expiry) stays host-only, which is
  why the card's payload is the one place a deadline reaches the phone.
- The hub agent record has no lease and no dsh-agents member id. "Running" is the issue state with
  the agent as assignee, and the squad member to agent match is by name.
- Supersedes the tab layout in [2026-10-21-ios-squads-agents-tab](2026-10-21-ios-squads-agents-tab.md)
  (squads are now the first section of the Squads tab, not the whole tab) and extends
  [2026-10-29-whale-team-hub-client](2026-10-29-whale-team-hub-client.md) on the App side.
