---
name: powershell
description: >-
  PowerShell conventions for the provisioning and validation scripts.
applyTo: "**/*.ps1,**/*.psm1,**/*.psd1"
---

# PowerShell

The scripts in `scripts/` provision and validate everything outside the APK: the Google Cloud project, Firebase, the relay, Pub/Sub, and the GitHub Actions variables and secrets. They run under PowerShell 7 on Windows, macOS, and Linux, and nobody is around to answer prompts.

## Idempotence

- Every provisioning script converges the target to the desired state. Running it twice in a row makes no changes the second time, and running it after someone changed something by hand puts it back.
- Check the current state before every change, and change only what differs. Report each resource as created, updated, or unchanged.
- Never delete and recreate a resource to update it unless the API offers no update. Say so in a comment where that happens.
- Validation is separate from provisioning, never mutates anything, and exits nonzero when any check fails. Provisioning ends by running validation.
- Take project, repository, and resource names from parameters with sensible defaults. Never hard-code a project ID, project number, or developer path, so the setup can be rebuilt in a new project or repository.

## Style

- Name functions and scripts with an approved verb from `Get-Verb` and a singular noun: `Deploy-NestInstant`, not `setup-gcp`.
- Use full cmdlet and parameter names. No aliases such as `%`, `?`, `ls`, or `gci`, and no positional parameters except the first argument of a well-known cmdlet.
- Name parameters in `PascalCase` and locals in `camelCase`. Reuse common parameter names such as `Path`, `Force`, and `PassThru` when they mean what the built-in cmdlets mean.
- Build paths with `Join-Path`, never by concatenating strings with `/` or `\`.
- Indent four spaces, with opening braces on the same line.
- Put shared helpers in a module in `scripts/` rather than copying them between scripts.

## Behavior

- Start scripts with `[CmdletBinding()]` and a `param()` block, and use `Set-StrictMode -Version Latest`.
- Take all input through parameters. Never call `Read-Host` or otherwise prompt. Accept secrets as `[SecureString]` parameters.
- Add `SupportsShouldProcess` to anything that changes files or remote state, and call `$PSCmdlet.ShouldProcess()` right before each change so `-WhatIf` works.
- Use `-ErrorAction Stop` on calls whose failure must stop the script. Check `$LASTEXITCODE` after every native command, such as `gcloud`, `gh`, or `keytool`, because PowerShell does not stop on their failure.
- Write data to the output stream as objects. Use `Write-Verbose` for progress, `Write-Warning` for problems, and `Write-Error` or `throw` for failures. Reserve `Write-Host` for the final human-readable summary.
- Never print a secret or a token, including in error messages built from native command output.
- Restore any global state you change, such as the current location or an environment variable, in a `finally` block.

## Help and Checks

- Give every script and exported function comment-based help with `.SYNOPSIS`, `.DESCRIPTION`, every `.PARAMETER`, and at least one `.EXAMPLE`.
- Run PSScriptAnalyzer with `PSScriptAnalyzerSettings.psd1` and fix what it reports rather than suppressing it.
- Test logic that does not need the cloud, such as parsing and comparison, with Pester 5.
