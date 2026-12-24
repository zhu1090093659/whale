# Agent Note: the composer lane's host fixture lives in the repository

Status: implemented

## Problem

`WhaleUITests/ComposerUITests` drives the composer against a protocol v1 fixture host. That host
was `Remote/build/fixture_bridge.py` — gitignored, and gone by 2026-11-02. Fourteen of the class's
cases were red at HEAD, and nine of them failed on the fixture's absence rather than on the app:
`missing: "Presets"`, `missing: "DeepSeek V4"`, `0 ask rows`, `missing: "Turn 1"`, and so on. A
transcript of that run is `Remote/build/kbd-test6.log` (not committed; the numbers are quoted in
`docs/feedback-2026-11-02-ui-group.md`, which this note does not restate).

Two things were never written down, and both cost a run: which fields each answer has to carry for
these cases, and the fact that the app only dials the fixture when the phone is not already paired
to a real host — a paired phone dials that host's rendezvous, so neither fixture port sees a request
even though `-WhaleOrigin` named one.

## Decision

The fixture is a repository file: [composer-parity-bridge.mjs](../../../../scripts/fixtures/composer-parity-bridge.mjs),
in the same zero-dependency, hand-rolled RFC 6455 shape as
[waiting-sheet-bridge.mjs](../../../../scripts/fixtures/waiting-sheet-bridge.mjs). One process
listens twice: 19395 serves the roster, six turns and both catalogs, 19396 refuses the catalogs the
way a host older than the contract does. Its header is the field list, the two dials and the run
recipe; the class header in ComposerUITests.swift (`Remote/UITests/ComposerUITests.swift`, retired)
names the file and the pairing precondition instead of the path that no longer exists.

The turns carry `data.turn` on the assistant row. Without that stamp every row is unnumbered and
`TurnAnchors.turnKeys` reads the whole window as one turn — measured: the turn list held one row
(`XCTAssertGreaterThan failed: ("1") is not greater than ("1")`), and with the stamp the same two
cases pass.

The one stale assertion this change also fixes is the send key's width in
`testComposerCarriesFourHittableControls`: 48 pt was the width before e4929e0 gave the four composer
controls `DS.Metric.composerSlot` (36), and the key is 36 wide by 48 tall. The height assertion is
untouched.

## Alternatives considered

**Keep it in `Remote/build/`, beside the run's logs.** Rejected: that is exactly where the previous
fixture died, and build/ is gitignored by design — a fixture a reviewer cannot read is a fixture the
next round has to reinvent.

**Answer the catalogs from the app's own seeds, as `CommandsFixture` does for the slash panel.**
Rejected for these two reads: `session.permissions` and `session.models` are the host's words, and
the sheets draw them verbatim. A seed would make the case prove the seed, not the host.

**Write it in Python, as the previous one was, or under `docs/evidence/`.** Rejected: this
repository's fixtures are node scripts under `scripts/fixtures/` with no dependencies, and evidence
directories hold recordings of runs, not programs.

## Consequences

The nine fixture-shaped reds split into readings instead of guesses: five go green with the fixture
alone (three catalog sheets, two turn-list cases), and the four that remain have their own causes
recorded on the task this note was written for — a copy assertion the app deliberately dropped, two
seeded-question surfaces, and one case whose launch names no host at all.

The lane now has two preconditions it did not state before, both in the fixture header: the fixture
must be running before the class is, and the phone must be dialling it (unpaired, or paired to it).
Neither is enforced by anything — a run that skips them fails on "missing", which is what this whole
record is about.
