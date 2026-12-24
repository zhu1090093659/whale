# Agent Note: Icon-only composer controls

Status: implemented

## Problem

The two chips under the composer field spelled out their current value:
`danger-full-access` and `deepseek… High`. Together with the attach and send
buttons they filled the row edge to edge (screenshot: the row was already at its
limit). Any control added later would have had to fight the text for width, and
the text was the part the opened sheets already spell out.

The bar decided its density with `ViewThatFits` over `full` / `compact` /
`icon`: it only reached `icon` after the text had already failed twice. So the
layout fell back to icons exactly when there was no room left, which is the
opposite of a row that wants to keep room for what comes next.

## Decision

The density is fixed at `icon`: the chips always render their glyph alone, and
the words live in the sheets they open.

`ChipButton` gained an `iconOnly` flag that gives the control a square target
(`DS.Metric.iconOnlyTarget`) and drops the horizontal padding, and the glyph
switches to `DS.Metric.iconOnlyGlyph` when it stands alone. Both sizes already
existed in the design system for the icon-only action key, so this borrows the
spec instead of inventing a second one.

What did not change: the accessibility labels (`Permission mode`, `Model and
thinking effort`) — the composer UI tests locate the controls by them — and the
`accessibilityValue` that reports the current setting, which is now the only way
to know the value without opening anything.

## Alternatives considered

- Keep `ViewThatFits` and add a fourth layout: the fallback order still spends
  width on words first, which is the thing that was in the way.
- Drop the model name but keep the effort text: keeps a variable-width chip, so
  the row still cannot be planned around.
- Shorten the labels (`danger`, `v4 High`): invents abbreviations the host never
  said, and the abbreviation still grows with the value.

## Consequences

The row's width no longer depends on the current permission or model, so a third
control takes a slot rather than squeezing text. The cost is that neither value
is visible at rest: reading it means opening the sheet, unless VoiceOver is
telling you.

Evidence: simulator screenshot showing the two glyphs and the free space beside
them; the three composer UI tests still pass against the fixture host
(testComposerCarriesFourHittableControls, testPermissionChipOpensPresetsWithCurrentMarked,
testModelChipOpensGroupsAndTheEffortLadderBelow).
