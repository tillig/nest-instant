#Requires -Version 7.2
<#
.SYNOPSIS
    Sets the GitHub Actions secrets the release workflow needs from the local build configuration, then validates them.
.DESCRIPTION
    Reads NEST_SDM_PROJECT_ID and NEST_OAUTH_CLIENT_ID from .env, the Firebase configuration from app/google-services.json, and the release keystore, all of which Deploy-NestInstant.ps1 maintains. It checks that they agree with each other and that the keystore password opens the key before writing anything.

    GitHub never returns secret values, so drift cannot be detected; every run rewrites the secrets it has values for. A keystore password that is not passed is left as it is on GitHub.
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
    ./scripts/Set-NestInstantGitHubSecret.ps1 -KeystorePassword (Read-Host -AsSecureString -Prompt 'Keystore password')
.EXAMPLE
    ./scripts/Set-NestInstantGitHubSecret.ps1 -Repository someone/nest-instant-fork -WhatIf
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
    $remote = (Invoke-NativeCommand -FilePath 'git' -ArgumentList @('-C', $config.Paths.Root, 'remote', 'get-url', 'origin')).Output
    $Repository = [regex]::Match($remote, 'github\.com[:/](.+?)(\.git)?$').Groups[1].Value
    if (-not $Repository) {
        throw "Cannot find a GitHub repository in origin '$remote'. Pass -Repository."
    }
}
if ($null -ne $KeystorePassword -and $null -eq $KeyPassword) {
    $KeyPassword = $KeystorePassword
}

$existing = Invoke-NativeCommand -FilePath 'gh' -ArgumentList @('secret', 'list', '--repo', $Repository, '--json', 'name')
$existingNames = @(($existing.Output | ConvertFrom-Json).name)

# Everything is checked before anything is written, so a bad value never reaches CI.
$dotEnv = Read-DotEnv -Path $config.Paths.DotEnv
$sdmProjectId = [string](Get-PropertyValue -InputObject $dotEnv -Name 'NEST_SDM_PROJECT_ID' -Default '')
$clientId = [string](Get-PropertyValue -InputObject $dotEnv -Name 'NEST_OAUTH_CLIENT_ID' -Default '')
if (-not $sdmProjectId -or -not $clientId) {
    throw '.env needs NEST_SDM_PROJECT_ID and NEST_OAUTH_CLIENT_ID. Run Deploy-NestInstant.ps1 first.'
}
if (-not (Test-Path -LiteralPath $config.Paths.GoogleServices)) {
    throw 'app/google-services.json is missing. Run Deploy-NestInstant.ps1 first.'
}
$googleServicesText = Get-Content -LiteralPath $config.Paths.GoogleServices -Raw
$androidClients = @(Get-AndroidOAuthClient -GoogleServices ($googleServicesText | ConvertFrom-Json) -PackageName $config.PackageName)
$matchingClient = $androidClients | Where-Object { $_.ClientId -eq $clientId } | Select-Object -First 1
if ($null -eq $matchingClient) {
    throw "NEST_OAUTH_CLIENT_ID $clientId is not an Android client in app/google-services.json. Run Deploy-NestInstant.ps1 -KeystorePassword to align them."
}

$keystoreBase64 = $null
if (Test-Path -LiteralPath $KeystorePath) {
    if ($null -ne $KeystorePassword) {
        $fingerprint = Get-KeystoreFingerprint -Path $KeystorePath -Alias $KeyAlias -Password $KeystorePassword
        if ($fingerprint.Sha1 -ne $matchingClient.CertificateHash) {
            throw "The keystore's certificate ($($fingerprint.Sha1)) is not the one NEST_OAUTH_CLIENT_ID is registered for ($($matchingClient.CertificateHash)). Sign-in would fail on release builds."
        }
    }
    $keystoreBase64 = [Convert]::ToBase64String([System.IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $KeystorePath).Path))
}
elseif ('RELEASE_KEYSTORE_BASE64' -notin $existingNames) {
    throw "Keystore not found at $KeystorePath and RELEASE_KEYSTORE_BASE64 is not set on $Repository. Pass -KeystorePath."
}

foreach ($name in 'KEYSTORE_PASSWORD', 'KEY_PASSWORD') {
    if ($null -eq $KeystorePassword -and $name -notin $existingNames) {
        throw "$name is not set on $Repository. Pass -KeystorePassword."
    }
}

$secrets = [ordered]@{
    NEST_SDM_PROJECT_ID         = $sdmProjectId
    NEST_OAUTH_CLIENT_ID        = $clientId
    GOOGLE_SERVICES_JSON_BASE64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($googleServicesText))
}
if ($null -ne $keystoreBase64) {
    $secrets.RELEASE_KEYSTORE_BASE64 = $keystoreBase64
}
if ($null -ne $KeystorePassword) {
    $secrets.KEYSTORE_PASSWORD = ConvertFrom-SecureString -SecureString $KeystorePassword -AsPlainText
    $secrets.KEY_PASSWORD = ConvertFrom-SecureString -SecureString $KeyPassword -AsPlainText
}

foreach ($name in $config.RequiredGitHubSecret) {
    if (-not $secrets.Contains($name)) {
        Write-NestInstantResult -Resource $name -Status 'Unchanged' -Detail 'Kept existing value'
        continue
    }
    if ($PSCmdlet.ShouldProcess("$Repository $name", 'Set GitHub secret')) {
        # The value goes through standard input so it never appears in the process list.
        $null = Invoke-NativeCommand -FilePath 'gh' -InputString $secrets[$name] -ArgumentList @('secret', 'set', $name, '--repo', $Repository)
    }
    Write-NestInstantResult -Resource $name -Status 'Updated'
}

if (-not $WhatIfPreference) {
    & (Join-Path -Path $PSScriptRoot -ChildPath 'Test-NestInstant.ps1') -Check Local, GitHub -Repository $Repository
    exit $LASTEXITCODE
}
