# Private eval data in public Git history (for a separate, owner-approved purge)

Files that quote the private wiki corpus: `coordination/eval/results/**` and `coordination/eval/page/data.json`.

Reachable from these public refs (checked 2026-12-11):

- `main`: introduced by the 2026-12-11 eval commits; removed from the tree by PR 26.
- PR 22 (`refs/pull/22/head`, closed): carried the same files.
- `feat/batch-mac` (#23) and `feat/batch-backend-web` (#24): branched from `main`, so their tips include the files until `main` (after PR 26) is merged in.
- `feat/batch-docs-eval` (#25): earlier commits included eval tools and the generated page data before the branch was rebuilt on PR 26.
- `feat/remove-private-eval` (#26): its parent commit is `main`.

Local only, never pushed: `task/T-008-lookup-sse` (commit `6220864` adds results and page data).

A purge (for example with `git filter-repo`) rewrites `main` and every ref above, needs force-pushes, and GitHub support to drop cached PR refs; see GitHub's guide to removing sensitive data. Maxim decides whether to do it or to make the repository private.
