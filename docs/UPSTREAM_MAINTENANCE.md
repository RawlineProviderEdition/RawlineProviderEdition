# Upstream Stable Maintenance & Synchronization

Rawline Provider Edition tracks the official **stable** channel of `ttrroyy/RawlineMobile` exclusively and keeps all Provider Edition customizations cleanly isolated on the maintained `stable` branch of this fork.

## Branch & Remote Policy

| Remote / Branch | Purpose | Push Policy |
|---|---|---|
| `upstream` (`ttrroyy/RawlineMobile`) | Official read-only upstream source | **NEVER push** |
| `origin/stable` (default branch) | Maintained Provider Edition branch based on `upstream/stable` | Clean logical commits & CI-verified merges only (no force-push) |
| `origin/dev` | Preserved upstream reference branch | Untouched |
| `upstream-sync/<shortsha>` | Ephemeral integration branch created during automated sync | Deleted automatically after verified promotion |
| `upstream-sync/conflict` | Single idempotent conflict-reporting branch when manual resolution is needed | Updated in place; never touches `stable` |

> **Never track `upstream/dev`**: Provider Edition must only synchronize official stable releases (`rawline-*`) or `upstream/stable`. The sync workflow explicitly rejects `UPSTREAM_REF=dev`.

## Automated Sync Workflow (`.github/workflows/upstream-sync.yml`)

The workflow runs on a 6-hour schedule (`0 */6 * * *`) and via `workflow_dispatch`.

### Repository Variables

Configure these in **Settings → Secrets and variables → Actions → Variables**:

| Variable | Default | Description |
|---|---|---|
| `UPSTREAM_REPOSITORY` | `ttrroyy/RawlineMobile` | Official upstream repository (`owner/repo`). |
| `UPSTREAM_SYNC_MODE` | `release` | `release` syncs every new official stable GitHub release (`rawline-*`); `branch` tracks `upstream/<UPSTREAM_REF>`. |
| `UPSTREAM_REF` | `stable` | Target upstream branch when `UPSTREAM_SYNC_MODE=branch`. |
| `UPSTREAM_INCLUDE_PRERELEASES` | `false` | Keep `false` to ignore beta/RC releases. |
| `UPSTREAM_BASE_BRANCH` | `stable` | Maintained Provider Edition branch in this fork. |
| `AUTO_MERGE_UPSTREAM` | `true` | Automatically promote verified integration commits to `stable` after CI passes (`false` opens a PR instead). |
| `AUTO_RELEASE_UPSTREAM` | `true` | Automatically dispatch `release.yml` on `stable` after verified promotion. |

### Optional Automation Token Secret

- `UPSTREAM_SYNC_TOKEN` (Repository Secret, optional but recommended): A fine-grained PAT or GitHub App token with `contents: write`, `pull_requests: write`, and `actions: write` on this fork.
- Even when falling back to `GITHUB_TOKEN`, the workflow explicitly dispatches `ci.yml` via `gh workflow run` and waits for the exact integration commit SHA to pass before promoting to `stable` or dispatching `release.yml`.

## Merge & Conflict Behavior

1. **Full history**: Always fetches with `fetch-depth: 0` and integrates via `git merge --no-ff` to preserve upstream history and commit authorship.
2. **No-op idempotency**: If `stable` already contains the resolved upstream commit, the workflow exits cleanly with no branch changes and no duplicate releases.
3. **CI gating**: Every clean merge is pushed to `upstream-sync/<shortsha>`, CI is dispatched on that branch, and promotion only occurs when the exact integration SHA completes with `conclusion == "success"`.
4. **Conflict safety**: On any merge conflict, the workflow aborts the merge immediately (`stable` is untouched) and opens or updates a single idempotent PR from `upstream-sync/conflict` listing the upstream ref/SHA, provider `stable` SHA, conflicted files, and exact manual resolution steps.
5. **Security review on manual conflict resolution**: Never weaken `groups.provider_managed`, `ManagedRuntimePolicy`, `SubscriptionAccessPolicy`, `ManagedBackupPolicy`, `IncyAutoroutingFetcher`, or fail-closed error handling when resolving conflicts.
