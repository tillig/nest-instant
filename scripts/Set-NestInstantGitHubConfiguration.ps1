#Requires -Version 7.2
<#
.SYNOPSIS
    Sets the GitHub Actions variables and secrets the release workflow needs from the local build configuration, protects main, then validates them.
.DESCRIPTION
    The public values, which ship inside the APK anyway, become Actions variables: NEST_SDM_PROJECT_ID and NEST_OAUTH_CLIENT_ID from .env and GOOGLE_SERVICES_JSON from app/google-services.json, all of which Deploy-NestInstant.ps1 maintains. Variables are readable, so only those that differ are updated. The same names left over as secrets from earlier versions are removed.

    Only the release keystore and its passwords are secrets. GitHub never returns secret values, so every run rewrites the secrets it has values for. A keystore password that is not passed is left as it is on GitHub.

    Releases build from main, so it is protected: changes arrive only through squash-merged pull requests whose Test job passed, it cannot be force-pushed or deleted, and merged branches are deleted. The desired settings live in NestInstant.psm1.

    Everything is checked before anything is written: the client ID must belong to google-services.json, and the keystore password must open a key whose certificate that client is registered for.
.PARAMETER Repository
    The GitHub repository as owner/name. Defaults to the origin remote.
.PARAMETER KeystorePath
    The release keystore. Defaults to my-upload-key.jks in the repository root.
.PARAMETER KeyAlias
    The release key alias. The workflow signs with "upload".
.PARAMETER KeystorePassword
    The keystore password.
.PARAMETER KeyPassword
    The key password. Defaults to KeystorePassword.
.EXAMPLE
    ./scripts/Set-NestInstantGitHubConfiguration.ps1 -KeystorePassword (Read-Host -AsSecureString -Prompt 'Keystore password')
.EXAMPLE
    ./scripts/Set-NestInstantGitHubConfiguration.ps1 -Repository someone/nest-instant-fork -WhatIf
#>
[CmdletBinding(SupportsShouldProcess)]
param(
    [string]$Repository,

    [string]$KeystorePath,

    [string]$KeyAlias = 'upload',

    [securestring]$KeystorePassword,

    [securestring]$KeyPassword
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
Import-Module -Name (Join-Path -Path $PSScriptRoot -ChildPath 'NestInstant.psm1') -Force

$config = Resolve-NestInstantConfiguration
if (-not $KeystorePath) {
    $KeystorePath = $config.Paths.Keystore
}
if (-not $Repository) {
    $Repository = Get-GitHubRepository -RepositoryRoot $config.Paths.Root
}
if ($null -ne $KeystorePassword -and $null -eq $KeyPassword) {
    $KeyPassword = $KeystorePassword
}

$existingSecretNames = @(((Invoke-NativeCommand -FilePath 'gh' -ArgumentList @('secret', 'list', '--repo', $Repository, '--json', 'name')).Output | ConvertFrom-Json).name)
$existingVariables = @{}
foreach ($variable in @((Invoke-NativeCommand -FilePath 'gh' -ArgumentList @('variable', 'list', '--repo', $Repository, '--json', 'name,value')).Output | ConvertFrom-Json)) {
    $existingVariables[$variable.name] = ConvertTo-NormalizedText -Text $variable.value
}

$variables = Get-NestInstantGitHubVariable -DotEnvPath $config.Paths.DotEnv -GoogleServicesPath $config.Paths.GoogleServices
$missing = @($config.RequiredGitHubVariable | Where-Object { -not $variables.Contains($_) })
if ($missing.Count -gt 0) {
    throw "The local build configuration has no $($missing -join ', '). Run Deploy-NestInstant.ps1 first."
}
$androidClients = @(Get-AndroidOAuthClient -GoogleServices ($variables.GOOGLE_SERVICES_JSON | ConvertFrom-Json) -PackageName $config.PackageName)
$matchingClient = $androidClients | Where-Object { $_.ClientId -eq $variables.NEST_OAUTH_CLIENT_ID } | Select-Object -First 1
if ($null -eq $matchingClient) {
    throw "NEST_OAUTH_CLIENT_ID $($variables.NEST_OAUTH_CLIENT_ID) is not an Android client in app/google-services.json. Run Deploy-NestInstant.ps1 -KeystorePassword to align them."
}

$secrets = [ordered]@{}
if (Test-Path -LiteralPath $KeystorePath) {
    if ($null -ne $KeystorePassword) {
        $fingerprint = Get-KeystoreFingerprint -Path $KeystorePath -Alias $KeyAlias -Password $KeystorePassword
        if ($fingerprint.Sha1 -ne $matchingClient.CertificateHash) {
            throw "The keystore's certificate ($($fingerprint.Sha1)) is not the one NEST_OAUTH_CLIENT_ID is registered for ($($matchingClient.CertificateHash)). Sign-in would fail on release builds."
        }
    }
    $secrets.RELEASE_KEYSTORE_BASE64 = [Convert]::ToBase64String([System.IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $KeystorePath).Path))
}
elseif ('RELEASE_KEYSTORE_BASE64' -notin $existingSecretNames) {
    throw "Keystore not found at $KeystorePath and RELEASE_KEYSTORE_BASE64 is not set on $Repository. Pass -KeystorePath."
}
if ($null -ne $KeystorePassword) {
    $secrets.KEYSTORE_PASSWORD = ConvertFrom-SecureString -SecureString $KeystorePassword -AsPlainText
    $secrets.KEY_PASSWORD = ConvertFrom-SecureString -SecureString $KeyPassword -AsPlainText
}
foreach ($name in 'KEYSTORE_PASSWORD', 'KEY_PASSWORD') {
    if (-not $secrets.Contains($name) -and $name -notin $existingSecretNames) {
        throw "$name is not set on $Repository. Pass -KeystorePassword."
    }
}

foreach ($name in $config.RequiredGitHubVariable) {
    if ($existingVariables.ContainsKey($name) -and $existingVariables[$name] -eq $variables[$name]) {
        Write-NestInstantResult -Resource "Variable $name" -Status 'Unchanged'
        continue
    }
    if ($PSCmdlet.ShouldProcess("$Repository $name", 'Set GitHub variable')) {
        # Standard input avoids quoting multi-line JSON as a command-line argument.
        $null = Invoke-NativeCommand -FilePath 'gh' -InputString $variables[$name] -ArgumentList @('variable', 'set', $name, '--repo', $Repository)
    }
    Write-NestInstantResult -Resource "Variable $name" -Status $(if ($existingVariables.ContainsKey($name)) { 'Updated' } else { 'Created' })
}

foreach ($name in $config.RequiredGitHubSecret) {
    if (-not $secrets.Contains($name)) {
        Write-NestInstantResult -Resource "Secret $name" -Status 'Unchanged' -Detail 'Kept existing value'
        continue
    }
    if ($PSCmdlet.ShouldProcess("$Repository $name", 'Set GitHub secret')) {
        # Standard input keeps the value out of the process list.
        $null = Invoke-NativeCommand -FilePath 'gh' -InputString $secrets[$name] -ArgumentList @('secret', 'set', $name, '--repo', $Repository)
    }
    Write-NestInstantResult -Resource "Secret $name" -Status 'Updated'
}

foreach ($name in $config.LegacyGitHubSecret | Where-Object { $_ -in $existingSecretNames }) {
    if ($PSCmdlet.ShouldProcess("$Repository $name", 'Remove secret now stored as a variable')) {
        $null = Invoke-NativeCommand -FilePath 'gh' -ArgumentList @('secret', 'delete', $name, '--repo', $Repository)
    }
    Write-NestInstantResult -Resource "Secret $name" -Status 'Removed' -Detail 'Now a variable'
}

$drift = Get-NestInstantGitHubDrift -Repository $Repository -Setting $config.GitHubRepositorySetting -Ruleset $config.GitHubMainRuleset
if ($drift.DifferentSetting.Count -eq 0) {
    Write-NestInstantResult -Resource 'Merge settings' -Status 'Unchanged'
}
else {
    if ($PSCmdlet.ShouldProcess($Repository, "Set $($drift.DifferentSetting -join ', ')")) {
        $null = Invoke-NativeCommand -FilePath 'gh' -InputString ($config.GitHubRepositorySetting | ConvertTo-Json) -ArgumentList @('api', '--method', 'PATCH', "repos/$Repository", '--input', '-')
    }
    Write-NestInstantResult -Resource 'Merge settings' -Status 'Updated' -Detail ($drift.DifferentSetting -join ', ')
}

$rulesetName = "Ruleset '$($config.GitHubMainRuleset.name)'"
if ($drift.RulesetMatches) {
    Write-NestInstantResult -Resource $rulesetName -Status 'Unchanged'
}
else {
    $body = $config.GitHubMainRuleset | ConvertTo-Json -Depth 10
    $isNew = $null -eq $drift.Ruleset
    $endpoint = if ($isNew) { "repos/$Repository/rulesets" } else { "repos/$Repository/rulesets/$($drift.Ruleset.id)" }
    if ($PSCmdlet.ShouldProcess($Repository, "$(if ($isNew) { 'Create' } else { 'Update' }) $rulesetName")) {
        $null = Invoke-NativeCommand -FilePath 'gh' -InputString $body -ArgumentList @('api', '--method', $(if ($isNew) { 'POST' } else { 'PUT' }), $endpoint, '--input', '-')
    }
    Write-NestInstantResult -Resource $rulesetName -Status $(if ($isNew) { 'Created' } else { 'Updated' })
}

if (-not $WhatIfPreference) {
    & (Join-Path -Path $PSScriptRoot -ChildPath 'Test-NestInstant.ps1') -Check Local, GitHub -Repository $Repository
    exit $LASTEXITCODE
}
