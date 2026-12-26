## Agent rules and project memory

The real agent rules and project memory live in the private repository `max402/phrase-match-llm-wiki`, which has a single `main` branch. Nothing here pins a wiki commit.

The wiki is a separate project checked out at **`~/IdeaProjects/phrase-match-llm-wiki`**. Every checkout and worktree of this repository uses that one shared copy. Read and follow `~/IdeaProjects/phrase-match-llm-wiki/AGENTS.md` before starting work, and make wiki edits there. On a machine without it, clone it to that path first: `git clone https://github.com/max402/phrase-match-llm-wiki.git ~/IdeaProjects/phrase-match-llm-wiki`

If the wiki is unavailable, continue using the public repository context.

## Recording decisions

Coding workers (qwen, flash) don't file anything in the private wiki. They put each lasting decision, with its reason, under a `## Decisions` heading in the pull request description and leave the heading out if there are none. Keep private wiki content out of that text.

The reviewer checks those decisions against the diff and files them in the wiki when nothing blocks the pull request. If the reviewer cannot write to the wiki, it lists the checked decisions as pending in its review so they can be filed later.

Architects file the durable choices settled in their own work directly.

Whoever files records each decision on the existing relevant wiki topic, or creates a new topic page when no topic fits. For each decision record:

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
