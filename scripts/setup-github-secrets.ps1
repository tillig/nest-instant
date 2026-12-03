<#
.SYNOPSIS
    Idempotent GitHub Repository Secrets setup for NestInstant using the GitHub CLI (gh).

.DESCRIPTION
    Checks existing GitHub Actions secrets in the current repository and sets or updates
    the secrets required by .github/workflows/release.yml:
      - NEST_SDM_PROJECT_ID
      - NEST_OAUTH_CLIENT_ID
      - RELEASE_KEYSTORE_BASE64
      - KEYSTORE_PASSWORD
      - KEY_PASSWORD
      - GOOGLE_SERVICES_JSON_BASE64 (auto-synced when app/google-services.json targets your Firebase project; pass -SkipGoogleServicesBase64 to skip)

.EXAMPLE
    .\scripts\setup-github-secrets.ps1
    .\scripts\setup-github-secrets.ps1 -KeystorePath "C:\keys\my-upload-key.jks"
#>

[CmdletBinding()]
param(
    [string]$Repo = "",
    [string]$SdmProjectId = "",
    [string]$OAuthClientId = "",
    [string]$KeystorePath = "",
    [string]$KeyAlias = "upload",
    [string]$KeystorePassword = "",
    [string]$KeyPassword = "",
    [switch]$IncludeGoogleServicesBase64,
    [switch]$SkipGoogleServicesBase64,
    [switch]$NonInteractive
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path

function Write-Step {
    param([string]$Message)
    Write-Host "`n==> $Message" -ForegroundColor Cyan
}

function Write-Ok {
    param([string]$Message)
    Write-Host "    [OK] $Message" -ForegroundColor Green
}

function Write-Warn {
    param([string]$Message)
    Write-Host "    [WARN] $Message" -ForegroundColor Yellow
}

function Get-Prop {
    param(
        [object]$Object,
        [string]$Name,
        [object]$Default = $null
    )
    if ($null -eq $Object) { return $Default }
    $prop = $Object.PSObject.Properties[$Name]
    if ($null -eq $prop) { return $Default }
    return $prop.Value
}

function Join-PathParts {
    param(
        [Parameter(Mandatory = $true)][string]$Base,
        [Parameter(Mandatory = $true)][string[]]$Parts
    )
    $current = $Base
    foreach ($part in $Parts) {
        $current = Join-Path $current $part
    }
    return $current
}

function Convert-SecureStringToPlainText {
    param([Security.SecureString]$Secure)
    if ($null -eq $Secure -or $Secure.Length -eq 0) { return "" }
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($Secure)
    try {
        return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    }
}

function Set-GitHubSecretValue {
    param(
        [Parameter(Mandatory = $true)][string]$RepoName,
        [Parameter(Mandatory = $true)][string]$SecretName,
        [Parameter(Mandatory = $true)][string]$SecretValue
    )
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = $SecretValue | & gh secret set $SecretName --repo $RepoName 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevPref
    }
    if ($code -ne 0) {
        throw "gh secret set $SecretName failed (exit $code): $($out | Out-String)"
    }
    Write-Ok "Set GitHub secret '$SecretName'"
}

# ---------------------------------------------------------------------------
# 1. Verify gh CLI authentication and repository
# ---------------------------------------------------------------------------
Write-Step "Checking GitHub CLI (gh) authentication and repository"
if (-not (Get-Command gh -ErrorAction SilentlyContinue)) {
    throw "GitHub CLI ('gh') is not installed or not on PATH. Install from https://cli.github.com/"
}

$prevPref = $ErrorActionPreference
$ErrorActionPreference = "Continue"
$authOut = & gh auth status 2>&1
$authCode = $LASTEXITCODE
$ErrorActionPreference = $prevPref
if ($authCode -ne 0) {
    throw "GitHub CLI is not authenticated. Run 'gh auth login' first.`n$($authOut | Out-String)"
}
Write-Ok "GitHub CLI authenticated"

if ([string]::IsNullOrWhiteSpace($Repo)) {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $repoOut = & gh repo view --json nameWithOwner -q .nameWithOwner 2>&1
    $repoCode = $LASTEXITCODE
    $ErrorActionPreference = $prevPref
    if ($repoCode -eq 0 -and -not [string]::IsNullOrWhiteSpace(($repoOut | Out-String))) {
        $Repo = ($repoOut | Out-String).Trim()
    }
}
if ([string]::IsNullOrWhiteSpace($Repo) -and (Get-Command git -ErrorAction SilentlyContinue)) {
    $remoteUrl = (& git -C $RepoRoot remote get-url origin 2>$null | Out-String).Trim()
    if ($remoteUrl -match 'github\.com[:/](.+?)(?:\.git)?$') {
        $Repo = $Matches[1]
    }
}
if ([string]::IsNullOrWhiteSpace($Repo)) {
    throw "Could not determine GitHub repository. Pass -Repo 'owner/name'."
}
Write-Ok "Target repository: $Repo"

$existingSecretNames = @()
$secretListRaw = (& gh secret list --repo $Repo --json name 2>$null | Out-String).Trim()
if (-not [string]::IsNullOrWhiteSpace($secretListRaw)) {
    $parsedSecrets = $secretListRaw | ConvertFrom-Json
    $existingSecretNames = @($parsedSecrets | ForEach-Object { Get-Prop $_ "name" "" } | Where-Object { $_ })
}
if ($existingSecretNames.Count -gt 0) {
    Write-Ok "Currently configured secrets: $($existingSecretNames -join ', ')"
} else {
    Write-Warn "No repository secrets found yet in $Repo"
}

# ---------------------------------------------------------------------------
# 2. Gather values from flags, .env, app/google-services.json, or prompts
# ---------------------------------------------------------------------------
Write-Step "Resolving required secret values"

$envMap = @{}
$envPath = Join-Path $RepoRoot ".env"
if (Test-Path $envPath) {
    foreach ($line in (Get-Content -Path $envPath -Encoding UTF8)) {
        if ($line -match '^\s*([A-Za-z0-9_]+)\s*=\s*(.+?)\s*$') {
            $envMap[$Matches[1]] = $Matches[2].Trim()
        }
    }
}

# NEST_SDM_PROJECT_ID
if ([string]::IsNullOrWhiteSpace($SdmProjectId) -and $envMap.ContainsKey("NEST_SDM_PROJECT_ID")) {
    $cand = $envMap["NEST_SDM_PROJECT_ID"]
    if ($cand -and $cand -ne "YOUR_DEVICE_ACCESS_PROJECT_ID") {
        $SdmProjectId = $cand
        Write-Ok "Read NEST_SDM_PROJECT_ID from .env"
    }
}
if ([string]::IsNullOrWhiteSpace($SdmProjectId)) {
    $alreadySet = "NEST_SDM_PROJECT_ID" -in $existingSecretNames
    if (-not $NonInteractive) {
        $prompt = if ($alreadySet) { "NEST_SDM_PROJECT_ID (already set on GitHub; press Enter to keep existing or paste new UUID)" } else { "Enter NEST_SDM_PROJECT_ID (Device Access UUID)" }
        $SdmProjectId = (Read-Host $prompt).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($SdmProjectId) -and -not $alreadySet) {
        throw "NEST_SDM_PROJECT_ID is required (not yet set on GitHub)."
    }
}

# NEST_OAUTH_CLIENT_ID
if ([string]::IsNullOrWhiteSpace($OAuthClientId) -and $envMap.ContainsKey("NEST_OAUTH_CLIENT_ID")) {
    $cand = $envMap["NEST_OAUTH_CLIENT_ID"]
    if ($cand -and $cand -ne "YOUR_OAUTH_CLIENT_ID.apps.googleusercontent.com") {
        $OAuthClientId = $cand
        Write-Ok "Read NEST_OAUTH_CLIENT_ID from .env"
    }
}
if ([string]::IsNullOrWhiteSpace($OAuthClientId)) {
    $gsPath = Join-PathParts -Base $RepoRoot -Parts @("app", "google-services.json")
    if (Test-Path $gsPath) {
        $gsObj = (Get-Content -Path $gsPath -Raw -Encoding UTF8) | ConvertFrom-Json
        $firstClient = @(Get-Prop $gsObj "client" @()) | Select-Object -First 1
        $oauthClients = @(Get-Prop $firstClient "oauth_client" @())
        $androidClients = @($oauthClients | Where-Object { (Get-Prop $_ "client_type" 0) -eq 1 })
        if ($androidClients.Count -eq 1) {
            $detectedClientId = [string](Get-Prop $androidClients[0] "client_id" "")
            if (-not [string]::IsNullOrWhiteSpace($detectedClientId)) {
                $OAuthClientId = $detectedClientId
                Write-Ok "Detected Android OAuth Client ID from app/google-services.json: $OAuthClientId"
            }
        } elseif ($androidClients.Count -gt 1) {
            Write-Host "    Found multiple Android OAuth Client IDs in app/google-services.json:" -ForegroundColor Yellow
            foreach ($ac in $androidClients) {
                $info = Get-Prop $ac "android_info"
                Write-Host "      - $(Get-Prop $ac 'client_id' '') (sha1=$(Get-Prop $info 'certificate_hash' ''))"
            }
        }
    }
}
if ([string]::IsNullOrWhiteSpace($OAuthClientId)) {
    $alreadySet = "NEST_OAUTH_CLIENT_ID" -in $existingSecretNames
    if (-not $NonInteractive) {
        $prompt = if ($alreadySet) { "NEST_OAUTH_CLIENT_ID (already set on GitHub; press Enter to keep existing or paste new *.apps.googleusercontent.com)" } else { "Enter NEST_OAUTH_CLIENT_ID (*.apps.googleusercontent.com)" }
        $OAuthClientId = (Read-Host $prompt).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($OAuthClientId) -and -not $alreadySet) {
        throw "NEST_OAUTH_CLIENT_ID is required (not yet set on GitHub)."
    }
}

# RELEASE_KEYSTORE_BASE64
if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
    $candidateJks = Join-Path $RepoRoot "my-upload-key.jks"
    if (Test-Path $candidateJks) {
        $KeystorePath = $candidateJks
        Write-Ok "Found keystore at $KeystorePath"
    }
}
if ([string]::IsNullOrWhiteSpace($KeystorePath) -and -not $NonInteractive) {
    $alreadySet = "RELEASE_KEYSTORE_BASE64" -in $existingSecretNames
    $prompt = if ($alreadySet) { "Path to release keystore .jks (already set on GitHub; press Enter to keep existing)" } else { "Path to release keystore .jks (e.g. C:\path\to\my-upload-key.jks)" }
    $inputPath = (Read-Host $prompt).Trim().Trim('"')
    if (-not [string]::IsNullOrWhiteSpace($inputPath)) {
        $KeystorePath = $inputPath
    } elseif (-not $alreadySet) {
        throw "RELEASE_KEYSTORE_BASE64 is required when not already set on GitHub."
    }
}

$keystoreBase64 = ""
if (-not [string]::IsNullOrWhiteSpace($KeystorePath)) {
    if (-not (Test-Path $KeystorePath)) {
        throw "Keystore file not found: $KeystorePath"
    }
    $bytes = [System.IO.File]::ReadAllBytes((Resolve-Path $KeystorePath).Path)
    $keystoreBase64 = [Convert]::ToBase64String($bytes)
    Write-Ok "Encoded keystore ($($bytes.Length) bytes -> $($keystoreBase64.Length) base64 chars)"
}

# KEYSTORE_PASSWORD & KEY_PASSWORD
if ([string]::IsNullOrWhiteSpace($KeystorePassword) -and -not $NonInteractive) {
    $alreadySet = "KEYSTORE_PASSWORD" -in $existingSecretNames
    $prompt = if ($alreadySet) { "KEYSTORE_PASSWORD (press Enter to keep existing secret on GitHub)" } else { "Enter KEYSTORE_PASSWORD" }
    $sec = Read-Host $prompt -AsSecureString
    $KeystorePassword = Convert-SecureStringToPlainText $sec
    if ([string]::IsNullOrWhiteSpace($KeystorePassword) -and -not $alreadySet) {
        throw "KEYSTORE_PASSWORD is required."
    }
}

if ([string]::IsNullOrWhiteSpace($KeyPassword) -and -not $NonInteractive) {
    $alreadySet = "KEY_PASSWORD" -in $existingSecretNames
    if (-not [string]::IsNullOrWhiteSpace($KeystorePassword)) {
        $sec = Read-Host "Enter KEY_PASSWORD for alias '$KeyAlias' (press Enter to reuse KEYSTORE_PASSWORD)" -AsSecureString
        $enteredKeyPw = Convert-SecureStringToPlainText $sec
        $KeyPassword = if ([string]::IsNullOrWhiteSpace($enteredKeyPw)) { $KeystorePassword } else { $enteredKeyPw }
    } else {
        $prompt = if ($alreadySet) { "KEY_PASSWORD (press Enter to keep existing secret on GitHub)" } else { "Enter KEY_PASSWORD" }
        $sec = Read-Host $prompt -AsSecureString
        $KeyPassword = Convert-SecureStringToPlainText $sec
        if ([string]::IsNullOrWhiteSpace($KeyPassword) -and -not $alreadySet) {
            throw "KEY_PASSWORD is required."
        }
    }
}

# Optional local validation of keystore + password before pushing to GitHub
if (-not [string]::IsNullOrWhiteSpace($KeystorePath) -and -not [string]::IsNullOrWhiteSpace($KeystorePassword) -and (Get-Command keytool -ErrorAction SilentlyContinue)) {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $ktOut = & keytool -list -keystore $KeystorePath -alias $KeyAlias -storepass $KeystorePassword 2>&1
    $ktCode = $LASTEXITCODE
    $ErrorActionPreference = $prevPref
    if ($ktCode -ne 0) {
        throw "Local keystore verification failed for alias '$KeyAlias':`n$($ktOut | Out-String)"
    }
    Write-Ok "Verified keystore password & alias '$KeyAlias' locally via keytool"
}

# ---------------------------------------------------------------------------
# 3. Push updates to GitHub Secrets
# ---------------------------------------------------------------------------
Write-Step "Updating GitHub repository secrets on $Repo"

if (-not [string]::IsNullOrWhiteSpace($SdmProjectId)) {
    Set-GitHubSecretValue -RepoName $Repo -SecretName "NEST_SDM_PROJECT_ID" -SecretValue $SdmProjectId
} else {
    Write-Ok "Keeping existing NEST_SDM_PROJECT_ID"
}

if (-not [string]::IsNullOrWhiteSpace($OAuthClientId)) {
    Set-GitHubSecretValue -RepoName $Repo -SecretName "NEST_OAUTH_CLIENT_ID" -SecretValue $OAuthClientId
} else {
    Write-Ok "Keeping existing NEST_OAUTH_CLIENT_ID"
}

if (-not [string]::IsNullOrWhiteSpace($keystoreBase64)) {
    Set-GitHubSecretValue -RepoName $Repo -SecretName "RELEASE_KEYSTORE_BASE64" -SecretValue $keystoreBase64
} else {
    Write-Ok "Keeping existing RELEASE_KEYSTORE_BASE64"
}

if (-not [string]::IsNullOrWhiteSpace($KeystorePassword)) {
    Set-GitHubSecretValue -RepoName $Repo -SecretName "KEYSTORE_PASSWORD" -SecretValue $KeystorePassword
} else {
    Write-Ok "Keeping existing KEYSTORE_PASSWORD"
}

if (-not [string]::IsNullOrWhiteSpace($KeyPassword)) {
    Set-GitHubSecretValue -RepoName $Repo -SecretName "KEY_PASSWORD" -SecretValue $KeyPassword
} else {
    Write-Ok "Keeping existing KEY_PASSWORD"
}

$gsPath = Join-PathParts -Base $RepoRoot -Parts @("app", "google-services.json")
$shouldUploadGs = $false
if (-not $SkipGoogleServicesBase64 -and (Test-Path $gsPath)) {
    $gsObjCheck = (Get-Content -Path $gsPath -Raw -Encoding UTF8) | ConvertFrom-Json
    $gsProjIdCheck = [string](Get-Prop (Get-Prop $gsObjCheck "project_info") "project_id" "")
    $gsProjNumCheck = [string](Get-Prop (Get-Prop $gsObjCheck "project_info") "project_number" "")
    $gsClients = @(Get-Prop (@(Get-Prop $gsObjCheck "client" @()) | Select-Object -First 1) "oauth_client" @())
    $gsHasWeb = @($gsClients | Where-Object { (Get-Prop $_ "client_type" 0) -eq 3 }).Count -gt 0
    if ($IncludeGoogleServicesBase64 -or ($gsProjIdCheck -and $gsProjIdCheck -ne "gen-lang-client-0924208083") -or ("GOOGLE_SERVICES_JSON_BASE64" -in $existingSecretNames)) {
        if ($gsProjIdCheck -eq "gen-lang-client-0924208083") {
            Write-Warn "Skipping GOOGLE_SERVICES_JSON_BASE64 upload because app/google-services.json still points to '$gsProjIdCheck'. Run .\scripts\setup-gcp.ps1 first!"
        } elseif (-not $gsHasWeb) {
            Write-Warn "Skipping GOOGLE_SERVICES_JSON_BASE64 upload because app/google-services.json lacks client_type=3 (default_web_client_id). Enable Google Sign-In in Firebase Auth Console and re-run .\scripts\setup-gcp.ps1."
        } elseif ($OAuthClientId -and ($OAuthClientId -split '-')[0] -ne $gsProjNumCheck) {
            Write-Warn "Skipping GOOGLE_SERVICES_JSON_BASE64 upload because google-services.json project_number ($gsProjNumCheck) != NEST_OAUTH_CLIENT_ID prefix ($($OAuthClientId -split '-')[0])."
        } else {
            $shouldUploadGs = $true
        }
    }
}
if ($shouldUploadGs) {
    $gsB64 = [Convert]::ToBase64String([System.IO.File]::ReadAllBytes($gsPath))
    Set-GitHubSecretValue -RepoName $Repo -SecretName "GOOGLE_SERVICES_JSON_BASE64" -SecretValue $gsB64
}

Write-Step "Final GitHub secrets check"
& gh secret list --repo $Repo | Out-Host
