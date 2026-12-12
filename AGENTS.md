## Agent rules and project memory

The real agent rules and project memory live in the private repository `max402/phrase-match-llm-wiki`, which has a single `main` branch. Every branch of this repository uses the wiki's **current `main`**. Nothing here pins a wiki commit.

Before starting work, make sure `phrase-match-llm-wiki/` is a clone of that repository's `main`, then read and follow `phrase-match-llm-wiki/AGENTS.md`:

- If the folder is missing: `git clone https://github.com/max402/phrase-match-llm-wiki.git phrase-match-llm-wiki`
- If it exists: `git -C phrase-match-llm-wiki pull --ff-only`

The folder is ignored by this repository's git. If the wiki is unavailable, continue using the public repository context.

## Working principles

- Always follow Occam's razor: don't pile on extra assumptions or entities without a good reason. Prefer the simplest explanation, design and change that fits the facts.
