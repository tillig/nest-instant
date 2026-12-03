---
name: github-actions
description: >-
  Conventions for the GitHub Actions workflow that tests, signs, and
  publishes NestInstant releases.
applyTo: "**/.github/workflows/*.yml,**/.github/workflows/*.yaml"
---

# GitHub Actions

`release.yml` publishes a signed APK that installed phones update to automatically, so a broken workflow ships a broken app.

- Run every test suite before building the release, and fail the build rather than publish on a failed check.
- Pass secrets and untrusted event data, such as titles, branch names, and bodies, through `env:` rather than interpolating `${{ }}` into a `run:` script.
- Give each job the narrowest `permissions:` it needs.
- Validate configuration in `scripts/`, not in inline workflow scripts, so the same checks run locally and in CI.
- Comment the reason for anything that is not obvious, such as an event filter or a skipped step.
