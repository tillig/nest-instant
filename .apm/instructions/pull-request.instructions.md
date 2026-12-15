---
name: pull-request
description: >-
  How to prepare and describe a pull request to NestInstant.
applyTo: "**"
---

# Pull Requests

Whatever merges to `main` ships to installed phones in the next release, so a pull request is the last check before users get the change.

- Keep the change to one purpose. Do not bundle reformatting, renames, dependency upgrades, or "while I was here" fixes.
- Include tests that fail without the change and pass with it.
- Run every test suite locally and fix all errors and warnings before asking for review.
- Review your own diff first. Remove debugging code, unrelated edits, and generated files that do not belong.
- The title becomes the commit subject when the pull request is squashed, so it follows the commit message rules.
- The description says what problem this solves, how, and how you know it works, including how it was checked on a real phone when that matters. Call out anything that needs a manual step after merging, such as rerunning a script in `scripts/` or reconnecting the Nest account.
- Leave out the implementation walkthrough, the list of files or tests changed, and test pass counts. The diff and CI show those.
- If an AI tool wrote or substantially shaped the change, say so in one line.
