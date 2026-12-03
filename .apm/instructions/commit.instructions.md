---
name: commit
description: >-
  Commit message format: one plain-English subject that says why, no
  conventional-commit prefixes, and no AI trailers.
applyTo: "**"
---

# Commit Messages

The subject line says what the change accomplishes or prevents, in plain English. It is what shows in `git log` and in the generated release notes.

- Use the imperative mood and start with a capital letter: "Prevent", "Allow", "Keep", not "Prevented" or "Fixes".
- Keep it to 72 characters or fewer, with no trailing period.
- Do not use conventional-commit prefixes such as `feat:`, `fix:`, `chore:`, or `refactor(scope):`.
- Do not name files, classes, or methods unless they are the point of the change. Describe the effect.

| Good | Bad |
| --- | --- |
| `Post doorbell notifications before the push service stops` | `fix: notification bug` |
| `Open the doorbell stream when a notification is tapped` | `Update MainActivity.kt` |
| `Start camera streams without waiting for the device list` | `perf(stream): optimizations` |

Most commits need no body. Add one, after a blank line, when the reason or a trade-off is not obvious from the subject and the diff. Never retell the diff.

- Do not add `Co-authored-by` or similar trailers naming an AI tool or model.
- If the repository has a `.pre-commit-config.yaml`, run `pre-commit run --all-files` and fix what it reports before committing. Do not skip hooks.
- Do not rewrite, amend, or force-push commits that are already pushed unless asked to.
