## Agent rules and project memory

The real agent rules and project memory live in the `phrase-match/` folder of the private repository `max402/llm-memory`, which has a single `main` branch. Nothing here pins a wiki commit.

The wiki is a separate project checked out at **`~/IdeaProjects/llm-memory`**, and this project's wiki is its **`phrase-match/`** folder. Every checkout and worktree of this repository uses that one shared copy. Read and follow `~/IdeaProjects/llm-memory/phrase-match/AGENTS.md` before starting work, and make wiki edits in `~/IdeaProjects/llm-memory/phrase-match/`. On a machine without it, clone it to that path first: `git clone https://github.com/max402/llm-memory.git ~/IdeaProjects/llm-memory`

If the wiki is unavailable, continue using the public repository context.

## Recording decisions

File durable choices settled during your work — as architect or as worker — in the private wiki. Record them on the existing relevant wiki topic, or create a new topic page when no topic fits. For each decision record:

- The date.
- The rationale, including what was chosen and why.
- The public issue or PR link. If a standalone brief has no issue or PR yet, flag the missing link in the private entry and add it when the public work item exists.
- Relevant `[[wiki links]]` to related pages.

Label supporting facts and unresolved hypotheses separately, following the wiki's Verified fact / Decision / Hypothesis / Deprecated labels. Never present a hypothesis as settled.

For every filing:

- Keep exactly one catalog entry for the affected page in `wiki/index.md`; reuse or update the entry when it already exists.
- Append one entry to `wiki/log.md` for the filing using the existing `## [YYYY-MM-DD HH:MM TZ] query | <durable analysis title>` format. Never rewrite prior entries.
- Leave the wiki edits local and uncommitted; the scheduled ingest handles committing.

A read-only consultation, or a ticket that settles no decision, needs no decision entry.

Name the pages you actually updated in public PR descriptions, using plain page names — the line format is `Wiki pages updated — <page name>[, <page name>...]` — plus a short original summary where useful. Keep wiki excerpts, phrase lists, private discussion references, and evaluation data out of public diffs and text. If wiki access prevents filing a settled decision, report it as pending and continue with public context.
