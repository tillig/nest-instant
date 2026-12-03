---
name: documentation
description: >-
  Keeps comments, documentation, commit messages, and pull request
  descriptions short enough to be read.
applyTo: "**"
---

# Writing for People

Writing that is twice as long as it needs to be gets read half as carefully. These rules apply to code comments, KDoc, Markdown, script help, commit messages, and pull request descriptions.

- Lead with why. The code shows what changed and how it works.
- Comment only where the reason for the code is not evident from the code: a constraint, a trade-off, a platform limit with its source, or something a future reader might "fix" and break.
- Say each thing once. No summary that repeats the bullet list, and no closing paragraph that repeats the summary.
- Prefer a sentence to a paragraph, and a paragraph to a new section. A heading over two lines of text is not needed.
- Do not copy the code into prose. No lists of files, functions, parameters, configuration values, or resource names. They go stale, and the code already shows them.
- Point to things instead of repeating them: "the resource names are parameters of `scripts/Deploy-NestInstant.ps1`" rather than a table of every name.
- No preamble, no restating the request, and no wrap-up.
- Do not use bold for emphasis in prose, and do not mark things "CRITICAL" or "IMPORTANT". If something matters, say why it matters.
- Use US English spelling: behavior, color, canceled, initialize.

Length should follow how hard the change is. Repetition never earns length.

Before presenting any of this writing, reread the draft against these rules and cut what they say to cut. A first draft almost always has something to remove.
