# Local changes and a workspace out of step with the mapping

With `checkLocalChanges` on, Tia selects tests for the work in a developer's workspace that the
mapping doesn't reflect: in Git, their commits the mapping doesn't have plus their uncommitted edits;
in Perforce, the files opened in it. The mapping it selects from is usually built by a CI job,
so the developer's workspace and the stored mapping commit are rarely in step. This chapter covers
what local mode diffs, why a workspace behind or ahead of the mapping can make it miss tests, and
what Tia does about it.

### What local mode diffs

Local mode diffs each changed file's base revision against its working copy. How the base is chosen
differs between the two VCSs.

**Git** diffs from the merge base of `HEAD` and the stored mapping commit: the point where the
workspace's history and the mapping's history split. Diffing from `HEAD` would see only uncommitted
edits, so a developer who committed their change (pushed to a feature branch or not) would get no
tests for it. What the merge base works out to depends on where the workspace is:

| Workspace | Base | What the diff holds |
|---|---|---|
| At the stored commit | `HEAD` | Uncommitted edits. |
| Ahead (descends from the stored commit) | The stored commit | Every commit since the mapping, the developer's own and other people's, plus uncommitted edits. The "before" side of each file is the mapped version, so line numbers match the mapping exactly. |
| Behind (an ancestor of the stored commit) | `HEAD` | Uncommitted edits. |
| A branch off an older commit | The fork point | The branch's commits plus uncommitted edits. |

Other people's commits since the mapping select tests in the ahead case. That runs more tests than
the developer's own changes need, bounded by how far the mapping lags (usually one CI cycle), and in
return the commits the mapping hasn't seen yet are tested before the developer submits on top of
them. Tia logs the base at INFO when it isn't `HEAD`. With no stored commit, a stored commit that
isn't in the local repository, or two histories with no common ancestor, the base falls back to
`HEAD`.

**Perforce** diffs only the opened files, each against its synced revision (`#have`). There is no
equivalent of a local commit (work in progress stays in opened files), and changelists submitted by
other people never select tests in local mode, whether the workspace is ahead of the stored
changelist or behind it.

Perforce reads the base at `#have` rather than at the workspace's highest synced changelist. A
workspace can have files synced to different changelists, and printing an opened file at the
highest one would add every change between its real base and that changelist to the diff, reversed.

### Why a workspace out of step with the mapping can miss tests

Tia matches a diff to tracked methods by line number (see
[Matching a diff to tracked methods](method-diff-matching.md)). The diff's line numbers come from
the developer's base revision, but the stored method line ranges come from the file at the stored
mapping commit (the mapped version). When the two versions of the file differ, the line numbers can
disagree. That happens in either direction:

- **Behind:** the mapped version has changes the developer's base doesn't. The developer hasn't
  synced since the mapping was built, or (Git) is on a branch off a commit older than the mapping.
- **Ahead (Perforce only):** the developer's base has changes the mapped version doesn't. The
  developer synced past the mapping changelist while the mapping job hasn't caught up yet. This is
  the common case for a developer who syncs to the latest before starting work. In Git an ahead
  workspace diffs from the stored commit itself, so its base is the mapped version and it never
  drifts.

For example, a Perforce workspace is at CL 580 and the mapping is at CL 600. CL 590 added ten lines near
the top of `OrderService.java`, so every method below them sits ten lines lower in the mapping than
in the developer's copy:

| Method | Lines in the workspace (580) | Stored lines (600) |
|---|---|---|
| `calculateTotal()` | 50-65 | 60-75 |
| `applyDiscount()` | 70-85 | 80-95 |

An edit to line 72 is inside `applyDiscount()` in the developer's copy, but line 72 is inside the
stored range of `calculateTotal()`. Tia would run the tests for `calculateTotal()` and skip the ones
for `applyDiscount()`. Swap the numbers (the workspace at 600, the mapping at 580) and the same
mismatch happens the other way round.

### What Tia does

In local mode, after the diff has been filtered to tracked source files, `TestSelector` asks the
VCS provider (`VCSReader.findMappingDrift`) which of those files have drifted: their base version
differs from their mapped version. For each file that has, every tracked method in it is treated as
impacted instead of being matched by line, and the file's content isn't loaded. Tia logs a WARN that
names each file, its tracked method count and the changes on each side ("in the mapping but not your
copy", "in your copy but not the mapping"), explains why, and says how to get a precise selection
back: sync for a file that is behind, or wait for the mapping to be rebuilt for one that is ahead.

- **Perforce:** one batched `p4 files -a` call with two ranges per file. `<depotPath>#>have,@<storedCL>`
  lists the revisions the stored changelist has after the synced one (behind), and
  `<depotPath>@>storedCL,#have` lists the synced revisions after the stored changelist (ahead). The
  check is per file, so it also catches a single file synced to a different revision than the rest
  of the workspace.
- **Git:** one tree walk compares each file's blob at the local base (the merge base above) with its
  blob at the stored commit. Only a file whose blob differs has drifted, so a file changed and then
  changed back since the mapping was built is still matched by line. The base is always an ancestor
  of the stored commit, so drift is only ever behind: for each drifted file the commits that touched
  it are listed from the base up to the stored commit. A workspace at or ahead of the stored commit
  has the stored commit as its base and never drifts. The "in your copy but not the mapping" side
  appears only when the two histories share no common ancestor.
- **Stored commit not in the repository (Git):** a clone that hasn't fetched since the mapping was
  built doesn't have the stored commit. The workspace is then almost certainly behind it, but the
  files can't be checked, so every tracked locally changed file is treated as fully impacted and the
  WARN says to fetch.

The check only runs when at least one tracked source file is locally modified, and costs at most one
VCS round trip.

### Known limitations

- **Whole-file widening.** Every tracked method in a drifted file is selected, which can run more
  tests than the edit needs. A more precise alternative would translate the edit's line numbers
  through a diff of the base version against the mapped version, at the cost of fetching both. A
  behind file gets a precise selection back once it is synced, and an ahead file once the mapping is
  rebuilt with its changes.
- **Call paths changed outside the edited files.** The coverage edges come from the code at the
  stored commit. When a change the developer has but the mapping doesn't (or the other way round)
  adds or removes a call into code the developer then edits, the mapping doesn't know which tests
  reach that code now. For example, `CheckoutTest` covers `Checkout.pay()`, which doesn't call
  `Discount.apply()` at the mapping commit. A later change makes `pay()` call `apply()`, and the
  developer edits `apply()` with that change in their workspace. The mapping has no edge from
  `CheckoutTest` to `apply()`, so `CheckoutTest` isn't selected. The drift check doesn't help:
  `Discount.java` hasn't drifted, and the change that matters is in `Checkout.java`, which the
  developer didn't edit. The behind case is the mirror image: a call removed upstream, and the
  mapping rebuilt without the edge, while the developer's copy still has it. A Git workspace ahead
  of the mapping isn't affected, because the change to `Checkout.java` is in its diff and selects
  `CheckoutTest`. It applies to a Perforce workspace either side of the mapping, and to a Git
  workspace behind it or on a branch off an older commit. It takes a call into the edited code
  changed in another file, within the window the mapping lags (or the workspace is out of date), so
  it is rare. The primary build after submit diffs from the stored commit and selects the test.
