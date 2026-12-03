<#
.SYNOPSIS
    Idempotent GCP + Firebase migration and setup script for NestInstant.

.DESCRIPTION
    1. Cleans up NestInstant resources (Firebase Android app, named Firestore DB, and cross-project IAM bindings)
       from the AI Studio default project (gen-lang-client-0924208083) without deleting the project itself.
    2. Consolidates and ensures all NestInstant infrastructure lives in your dedicated GCP/Firebase project
       (default: tillig-nest-instant):
         - Enables required GCP & Firebase APIs
         - Adds Firebase + Firestore Native database + deploys firestore.rules
         - Checks/configures Firebase Auth Google Sign-In
         - Registers the Android app (com.aistudio.nestinstant.xrtkqz) + release/debug SHA-1 fingerprints
         - Downloads app/google-services.json and updates app/src/main/res/values/firebase_applet_config.xml
         - Creates/reuses least-privilege service accounts for the Cloud Run relay and Pub/Sub push invoker
         - Deploys /backend/relay to Cloud Run (min-instances=0, --no-allow-unauthenticated)
         - Creates or updates the Pub/Sub Push subscription pointing to /pubsub-push with OIDC auth

.EXAMPLE
    .\scripts\setup-gcp.ps1 -SdmProjectId "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx" -ReleaseSha1 "AA:BB:..."
#>

[CmdletBinding()]
param(
    [string]$TargetProjectId = "tillig-nest-instant",
    [string]$OldProjectId = "gen-lang-client-0924208083",
    [string]$OldFirestoreDbId = "ai-studio-android-nestinst-96bf11a6-f40e-4236-a2f7-fd8f07bc199c",
    [string]$Region = "us-central1",
    [string]$FirestoreLocation = "nam5",
    [string]$PackageName = "com.aistudio.nestinstant.xrtkqz",
    [string]$AppDisplayName = "NestInstant",
    [string]$SdmProjectId = "",
    [string]$ReleaseSha1 = "",
    [string]$KeystorePath = "",
    [string]$KeyAlias = "upload",
    [string]$DebugSha1 = "CB:7D:2A:8C:C9:42:0B:09:97:50:9A:8D:D0:F9:EA:5A:29:52:39:F2",
    [string]$CloudRunServiceName = "nestinstant-push-relay",
    [string]$RelayServiceAccountId = "nestinstant-relay-sa",
    [string]$InvokerServiceAccountId = "nestinstant-pubsub-invoker",
    [string]$PubSubSubscriptionId = "nestinstant-doorbell",
    [string]$PubSubTopic = "",
    [switch]$SkipOldProjectCleanup,
    [switch]$DeployRulesOnly
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
# Never allow gcloud to pause on interactive [y/N] prompts (e.g., auto-enabling disabled APIs)
$env:CLOUDSDK_CORE_DISABLE_PROMPTS = "1"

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

function Invoke-GCloud {
    param(
        [Parameter(Mandatory = $true)][string[]]$Args,
        [switch]$AllowFailure,
        [switch]$StreamOutput
    )
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        if ($StreamOutput) {
            & gcloud @Args 2>&1 | Out-Host
            $exitCode = $LASTEXITCODE
            $text = ""
        } else {
            $output = & gcloud @Args 2>&1
            $exitCode = $LASTEXITCODE
            $text = ($output | Out-String).Trim()
        }
    } finally {
        $ErrorActionPreference = $prevPref
    }
    if (-not $AllowFailure -and $exitCode -ne 0) {
        if ([string]::IsNullOrWhiteSpace($text)) {
            throw "gcloud $($Args -join ' ') failed (exit $exitCode)."
        }
        throw "gcloud $($Args -join ' ') failed (exit $exitCode):`n$text"
    }
    return [PSCustomObject]@{
        ExitCode = $exitCode
        Output   = $text
    }
}

function Get-AccessToken {
    $res = Invoke-GCloud -Args @("auth", "print-access-token")
    if ([string]::IsNullOrWhiteSpace($res.Output)) {
        throw "Failed to obtain gcloud access token. Run 'gcloud auth login' first."
    }
    return $res.Output
}

function Invoke-GcpRest {
    param(
        [Parameter(Mandatory = $true)][string]$Method,
        [Parameter(Mandatory = $true)][string]$Uri,
        [Parameter(Mandatory = $true)][string]$QuotaProjectId,
        [object]$Body = $null,
        [switch]$AllowError
    )
    $token = Get-AccessToken
    $headers = @{
        "Authorization"       = "Bearer $token"
        "x-goog-user-project" = $QuotaProjectId
    }
    $params = @{
        Method  = $Method
        Uri     = $Uri
        Headers = $headers
    }
    if ($null -ne $Body) {
        $params["ContentType"] = "application/json; charset=utf-8"
        $params["Body"] = ($Body | ConvertTo-Json -Depth 15 -Compress)
    }
    try {
        $resp = Invoke-RestMethod @params
        return [PSCustomObject]@{
            Success    = $true
            StatusCode = 200
            Data       = $resp
            ErrorBody  = $null
        }
    } catch {
        $statusCode = $null
        $errBody = $_.Exception.Message
        if ($_.Exception.Response) {
            try { $statusCode = [int]$_.Exception.Response.StatusCode } catch {}
            try {
                $stream = $_.Exception.Response.GetResponseStream()
                if ($stream) {
                    $reader = New-Object System.IO.StreamReader($stream)
                    $errBody = $reader.ReadToEnd()
                }
            } catch {}
        }
        if (-not $AllowError) {
            throw "REST $Method $Uri failed (HTTP $statusCode): $errBody"
        }
        return [PSCustomObject]@{
            Success    = $false
            StatusCode = $statusCode
            Data       = $null
            ErrorBody  = $errBody
        }
    }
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

function Wait-FirebaseOperation {
    param(
        [Parameter(Mandatory = $true)][string]$OperationName,
        [Parameter(Mandatory = $true)][string]$ProjectId,
        [int]$TimeoutSeconds = 180
    )
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $opRes = Invoke-GcpRest -Method "GET" -Uri "https://firebase.googleapis.com/v1beta1/$OperationName" -QuotaProjectId $ProjectId
        $isDone = (Get-Prop $opRes.Data "done" $false) -eq $true
        if ($isDone) {
            $opError = Get-Prop $opRes.Data "error"
            if ($null -ne $opError) {
                throw "Operation $OperationName failed: $($opError | ConvertTo-Json -Compress)"
            }
            return $opRes.Data
        }
        Start-Sleep -Seconds 3
    }
    throw "Timed out waiting for Firebase operation: $OperationName"
}

function Normalize-ShaHex {
    param([string]$Sha)
    if ([string]::IsNullOrWhiteSpace($Sha)) { return "" }
    return ($Sha -replace "[:\s-]", "").ToLowerInvariant()
}

function Ensure-ProjectIamBinding {
    param(
        [string]$ProjectId,
        [string]$Member,
        [string]$Role
    )
    $res = Invoke-GCloud -AllowFailure -Args @(
        "projects", "add-iam-policy-binding", $ProjectId,
        "--member=$Member",
        "--role=$Role",
        "--condition=None",
        "--quiet"
    )
    if ($res.ExitCode -ne 0) {
        Write-Warn "Could not bind $Role to $Member on $ProjectId`: $($res.Output)"
        return $false
    }
    return $true
}

# ---------------------------------------------------------------------------
# 0. Pre-flight verification
# ---------------------------------------------------------------------------
Write-Step "Checking gcloud authentication and target project ($TargetProjectId)"
$null = Invoke-GCloud -Args @("--version")
$activeAccount = (Invoke-GCloud -Args @("auth", "list", "--filter=status:ACTIVE", "--format=value(account)")).Output
if ([string]::IsNullOrWhiteSpace($activeAccount)) {
    throw "No active gcloud account found. Run 'gcloud auth login' first."
}
Write-Ok "Authenticated as $activeAccount"

$targetProjInfo = (Invoke-GCloud -Args @("projects", "describe", $TargetProjectId, "--format=json")).Output | ConvertFrom-Json
$TargetProjectNumber = [string]$targetProjInfo.projectNumber
Write-Ok "Target project '$TargetProjectId' found (projectNumber=$TargetProjectNumber)"

# Resolve Pub/Sub topic if already passed or discoverable from existing subscription or project topics,
# and resolve SDM Project ID from parameter or .env (only strictly required for sdm-prod enterprise-<uuid> fallback).
if ([string]::IsNullOrWhiteSpace($SdmProjectId)) {
    $envFile = Join-Path $RepoRoot ".env"
    if (Test-Path $envFile) {
        $match = Select-String -Path $envFile -Pattern '^NEST_SDM_PROJECT_ID=(.+)$' | Select-Object -First 1
        if ($match) {
            $candidate = $match.Matches[0].Groups[1].Value.Trim()
            if ($candidate -and $candidate -ne "YOUR_DEVICE_ACCESS_PROJECT_ID") {
                $SdmProjectId = $candidate
                Write-Ok "Read NEST_SDM_PROJECT_ID from .env: $SdmProjectId"
            }
        }
    }
}
if ([string]::IsNullOrWhiteSpace($SdmProjectId)) {
    $existingSub = Invoke-GCloud -AllowFailure -Args @(
        "pubsub", "subscriptions", "describe", $PubSubSubscriptionId,
        "--project=$TargetProjectId", "--format=value(topic)"
    )
    if ($existingSub.ExitCode -eq 0 -and $existingSub.Output -match 'enterprise-([A-Za-z0-9\-]+)$') {
        $SdmProjectId = $Matches[1]
        Write-Ok "Detected NEST_SDM_PROJECT_ID from existing subscription '$PubSubSubscriptionId': $SdmProjectId"
    }
}

# Optionally extract Release SHA-1 from keystore if KeystorePath was given or default file exists
if ([string]::IsNullOrWhiteSpace($ReleaseSha1)) {
    if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
        $defaultJks = Join-Path $RepoRoot "my-upload-key.jks"
        if (Test-Path $defaultJks) { $KeystorePath = $defaultJks }
    }
    if (-not [string]::IsNullOrWhiteSpace($KeystorePath) -and (Test-Path $KeystorePath) -and (Get-Command keytool -ErrorAction SilentlyContinue)) {
        Write-Host "    Inspecting keystore '$KeystorePath' for SHA-1 (you may be prompted for keystore password)..." -ForegroundColor Gray
        $prevPref = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $ktOut = & keytool -list -v -keystore $KeystorePath -alias $KeyAlias 2>&1
        $ErrorActionPreference = $prevPref
        $ktText = ($ktOut | Out-String)
        if ($ktText -match 'SHA1:\s*([0-9A-Fa-f:]+)') {
            $ReleaseSha1 = $Matches[1].Trim()
            Write-Ok "Extracted Release SHA-1 from keystore: $ReleaseSha1"
        }
    }
}

if ($DeployRulesOnly) {
    Write-Step "DeployRulesOnly mode: resolving Firestore database in '$TargetProjectId'"
    $dbListRes = Invoke-GCloud -AllowFailure -Args @(
        "firestore", "databases", "list", "--project=$TargetProjectId", "--format=json"
    )
    $existingDbs = @()
    if ($dbListRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($dbListRes.Output)) {
        $parsedDbs = $dbListRes.Output | ConvertFrom-Json
        if ($parsedDbs) { $existingDbs = @($parsedDbs) }
    }
    $FirestoreDatabaseId = "(default)"
    $defaultDb = $existingDbs | Where-Object { $_.name -match '/databases/\(default\)$' } | Select-Object -First 1
    if ($defaultDb) {
        $FirestoreDatabaseId = "(default)"
    } elseif ($existingDbs.Count -gt 0) {
        $FirestoreDatabaseId = ([string]$existingDbs[0].name -split '/')[-1]
    }
    $rulesPath = Join-Path $RepoRoot "firestore.rules"
    if (-not (Test-Path $rulesPath)) {
        throw "firestore.rules not found at $rulesPath"
    }
    Write-Step "Deploying firestore.rules to '$TargetProjectId' ($FirestoreDatabaseId)"
    $rulesContent = Get-Content -Path $rulesPath -Raw -Encoding UTF8
    $rulesetRes = Invoke-GcpRest -Method "POST" `
        -Uri "https://firebaserules.googleapis.com/v1/projects/$TargetProjectId/rulesets" `
        -QuotaProjectId $TargetProjectId `
        -Body @{
            source = @{
                files = @(
                    @{
                        name    = "firestore.rules"
                        content = $rulesContent
                    }
                )
            }
        }
    $rulesetName = [string]$rulesetRes.Data.name
    $releaseId = if ($FirestoreDatabaseId -eq "(default)") { "cloud.firestore" } else { "cloud.firestore/$FirestoreDatabaseId" }
    $releaseFullName = "projects/$TargetProjectId/releases/$releaseId"
    $existingRelease = Invoke-GcpRest -AllowError -Method "GET" `
        -Uri "https://firebaserules.googleapis.com/v1/$releaseFullName" `
        -QuotaProjectId $TargetProjectId
    if ($existingRelease.Success) {
        $null = Invoke-GcpRest -Method "PATCH" `
            -Uri "https://firebaserules.googleapis.com/v1/${releaseFullName}?updateMask=rulesetName" `
            -QuotaProjectId $TargetProjectId `
            -Body @{
                release = @{
                    name        = $releaseFullName
                    rulesetName = $rulesetName
                }
            }
    } else {
        $null = Invoke-GcpRest -Method "POST" `
            -Uri "https://firebaserules.googleapis.com/v1/projects/$TargetProjectId/releases" `
            -QuotaProjectId $TargetProjectId `
            -Body @{
                name        = $releaseFullName
                rulesetName = $rulesetName
            }
    }
    Write-Ok "Deployed firestore.rules ($rulesetName) to '$TargetProjectId' ($FirestoreDatabaseId)"
    return
}

# ---------------------------------------------------------------------------
# 1. Clean up NestInstant resources from AI Studio project (gen-lang-client-0924208083)
# ---------------------------------------------------------------------------
if (-not $SkipOldProjectCleanup -and -not [string]::IsNullOrWhiteSpace($OldProjectId) -and ($OldProjectId -ne $TargetProjectId)) {
    Write-Step "Cleaning up NestInstant resources from '$OldProjectId' (leaving project itself intact)"
    $oldProjCheck = Invoke-GCloud -AllowFailure -Args @("projects", "describe", $OldProjectId, "--format=json")
    if ($oldProjCheck.ExitCode -ne 0) {
        Write-Warn "Cannot access '$OldProjectId'; skipping cleanup."
    } else {
        # 1a. Permanently remove Firebase Android app matching $PackageName (frees OAuth SHA-1 bindings immediately)
        $oldAppsRes = Invoke-GcpRest -AllowError -Method "GET" `
            -Uri "https://firebase.googleapis.com/v1beta1/projects/$OldProjectId/androidApps" `
            -QuotaProjectId $OldProjectId
        $oldAppsList = @(Get-Prop $oldAppsRes.Data "apps" @())
        $removedAnyOldApp = $false
        foreach ($app in $oldAppsList) {
            if ($null -eq $app) { continue }
            $appPkg = Get-Prop $app "packageName" ""
            $appState = Get-Prop $app "state" ""
            if ($appPkg -eq $PackageName -and $appState -ne "DELETED") {
                $removedAnyOldApp = $true
                $appName = [string](Get-Prop $app "name" "")
                $appId = [string](Get-Prop $app "appId" "")
                Write-Host "    Removing Firebase Android app $appName (immediate=true)..." -ForegroundColor Gray
                $rmRes = Invoke-GcpRest -AllowError -Method "POST" `
                    -Uri "https://firebase.googleapis.com/v1beta1/${appName}:remove" `
                    -QuotaProjectId $OldProjectId `
                    -Body @{ immediate = $true }
                if ($rmRes.Success) {
                    $opName = Get-Prop $rmRes.Data "name"
                    if ($opName) {
                        $null = Wait-FirebaseOperation -OperationName $opName -ProjectId $OldProjectId
                    }
                    Write-Ok "Removed Firebase Android app $appId from $OldProjectId"
                } else {
                    Write-Warn "Could not remove Firebase Android app ${appName}: $($rmRes.ErrorBody)"
                }
            }
        }
        if (-not $removedAnyOldApp) {
            Write-Ok "No NestInstant Firebase Android apps found in $OldProjectId"
        }

        # Discover which APIs are actually enabled in OldProjectId so we never trigger API-enable prompts on it
        $oldEnabledApis = @()
        $oldSvcRes = Invoke-GCloud -AllowFailure -Args @(
            "services", "list", "--enabled", "--project=$OldProjectId", "--format=value(config.name)"
        )
        if ($oldSvcRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($oldSvcRes.Output)) {
            $oldEnabledApis = @($oldSvcRes.Output -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
        }

        # 1b. Delete old named Firestore database if present
        if ("firestore.googleapis.com" -in $oldEnabledApis) {
            $oldDbsRes = Invoke-GCloud -AllowFailure -Args @(
                "firestore", "databases", "list", "--project=$OldProjectId", "--format=value(name)"
            )
            if ($oldDbsRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($oldDbsRes.Output)) {
                $oldDbLines = $oldDbsRes.Output -split "`r?`n"
                foreach ($dbPath in $oldDbLines) {
                    if ($dbPath -match "/databases/$([regex]::Escape($OldFirestoreDbId))$") {
                        Write-Host "    Deleting old Firestore database '$OldFirestoreDbId' from $OldProjectId..." -ForegroundColor Gray
                        $delDb = Invoke-GCloud -AllowFailure -Args @(
                            "firestore", "databases", "delete",
                            "--database=$OldFirestoreDbId",
                            "--project=$OldProjectId",
                            "--quiet"
                        )
                        if ($delDb.ExitCode -eq 0) {
                            Write-Ok "Deleted Firestore database '$OldFirestoreDbId' from $OldProjectId"
                        } else {
                            Write-Warn "Could not delete Firestore database '$OldFirestoreDbId': $($delDb.Output)"
                        }
                    }
                }
            }
        }

        # 1c. Delete Cloud Run / Pub/Sub if accidentally created in OldProjectId
        if ("run.googleapis.com" -in $oldEnabledApis) {
            $oldRunCheck = Invoke-GCloud -AllowFailure -Args @(
                "run", "services", "describe", $CloudRunServiceName,
                "--region=$Region", "--project=$OldProjectId", "--format=value(metadata.name)"
            )
            if ($oldRunCheck.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($oldRunCheck.Output)) {
                $null = Invoke-GCloud -AllowFailure -Args @(
                    "run", "services", "delete", $CloudRunServiceName,
                    "--region=$Region", "--project=$OldProjectId", "--quiet"
                )
                Write-Ok "Deleted Cloud Run service '$CloudRunServiceName' from $OldProjectId"
            }
        }

        if ("pubsub.googleapis.com" -in $oldEnabledApis) {
            $oldSubCheck = Invoke-GCloud -AllowFailure -Args @(
                "pubsub", "subscriptions", "describe", $PubSubSubscriptionId,
                "--project=$OldProjectId", "--format=value(name)"
            )
            if ($oldSubCheck.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($oldSubCheck.Output)) {
                $null = Invoke-GCloud -AllowFailure -Args @(
                    "pubsub", "subscriptions", "delete", $PubSubSubscriptionId,
                    "--project=$OldProjectId", "--quiet"
                )
                Write-Ok "Deleted Pub/Sub subscription '$PubSubSubscriptionId' from $OldProjectId"
            }
        }

        # 1d. Remove cross-project IAM bindings referencing $TargetProjectId service accounts on $OldProjectId
        Write-Host "    Checking cross-project IAM bindings in $OldProjectId..." -ForegroundColor Gray
        $oldPolicyRes = Invoke-GCloud -AllowFailure -Args @("projects", "get-iam-policy", $OldProjectId, "--format=json")
        if ($oldPolicyRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($oldPolicyRes.Output)) {
            $oldPolicy = $oldPolicyRes.Output | ConvertFrom-Json
            $rolesToPrune = @(
                "roles/datastore.user",
                "roles/firebasecloudmessaging.admin",
                "roles/firebase.sdkAdminServiceAgent"
            )
            $targetComputeSa = "serviceAccount:$TargetProjectNumber-compute@developer.gserviceaccount.com"
            $targetRelaySa = "serviceAccount:$RelayServiceAccountId@$TargetProjectId.iam.gserviceaccount.com"
            $oldBindings = @(Get-Prop $oldPolicy "bindings" @())
            foreach ($binding in $oldBindings) {
                if ($null -eq $binding) { continue }
                $bindingRole = Get-Prop $binding "role" ""
                if ($bindingRole -in $rolesToPrune) {
                    foreach ($member in @(Get-Prop $binding "members" @())) {
                        if ($member -eq $targetComputeSa -or $member -eq $targetRelaySa) {
                            $null = Invoke-GCloud -AllowFailure -Args @(
                                "projects", "remove-iam-policy-binding", $OldProjectId,
                                "--member=$member",
                                "--role=$bindingRole",
                                "--quiet"
                            )
                            Write-Ok "Removed $bindingRole for $member from $OldProjectId"
                        }
                    }
                }
            }
        }
        Write-Ok "Cleanup checks completed for $OldProjectId"
    }
}

# ---------------------------------------------------------------------------
# 2. Enable all required APIs in $TargetProjectId
# ---------------------------------------------------------------------------
Write-Step "Enabling required Google Cloud and Firebase APIs in '$TargetProjectId'"
$apisToEnable = @(
    "smartdevicemanagement.googleapis.com",
    "pubsub.googleapis.com",
    "run.googleapis.com",
    "cloudbuild.googleapis.com",
    "artifactregistry.googleapis.com",
    "firestore.googleapis.com",
    "firebase.googleapis.com",
    "firebaserules.googleapis.com",
    "fcm.googleapis.com",
    "identitytoolkit.googleapis.com",
    "iam.googleapis.com",
    "iamcredentials.googleapis.com"
)
$null = Invoke-GCloud -StreamOutput -Args (@("services", "enable") + $apisToEnable + @("--project=$TargetProjectId"))
Write-Ok "All required APIs enabled in $TargetProjectId"

# ---------------------------------------------------------------------------
# 3. Ensure Firebase + Firestore Native DB + Security Rules in $TargetProjectId
# ---------------------------------------------------------------------------
Write-Step "Ensuring Firebase & Firestore database exist in '$TargetProjectId'"
$fbProjCheck = Invoke-GcpRest -AllowError -Method "GET" `
    -Uri "https://firebase.googleapis.com/v1beta1/projects/$TargetProjectId" `
    -QuotaProjectId $TargetProjectId

if (-not $fbProjCheck.Success) {
    Write-Host "    Adding Firebase to GCP project '$TargetProjectId'..." -ForegroundColor Gray
    $addFbRes = Invoke-GcpRest -Method "POST" `
        -Uri "https://firebase.googleapis.com/v1beta1/projects/${TargetProjectId}:addFirebase" `
        -QuotaProjectId $TargetProjectId `
        -Body @{}
    $addFbOp = Get-Prop $addFbRes.Data "name"
    if ($addFbOp) {
        $null = Wait-FirebaseOperation -OperationName $addFbOp -ProjectId $TargetProjectId
    }
    Write-Ok "Firebase enabled on $TargetProjectId"
} else {
    Write-Ok "Firebase already enabled on $TargetProjectId"
}

# Discover or create Firestore database
$dbListRes = Invoke-GCloud -AllowFailure -Args @(
    "firestore", "databases", "list", "--project=$TargetProjectId", "--format=json"
)
$existingDbs = @()
if ($dbListRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($dbListRes.Output)) {
    $parsedDbs = $dbListRes.Output | ConvertFrom-Json
    if ($parsedDbs) { $existingDbs = @($parsedDbs) }
}

$FirestoreDatabaseId = ""
$defaultDb = $existingDbs | Where-Object { $_.name -match '/databases/\(default\)$' } | Select-Object -First 1
if ($defaultDb) {
    $FirestoreDatabaseId = "(default)"
    Write-Ok "Using existing Firestore database '(default)'"
} elseif ($existingDbs.Count -gt 0) {
    $firstDbName = [string]$existingDbs[0].name
    $FirestoreDatabaseId = ($firstDbName -split '/')[-1]
    Write-Ok "Using existing Firestore database '$FirestoreDatabaseId'"
} else {
    Write-Host "    Creating Firestore Native '(default)' database in $FirestoreLocation..." -ForegroundColor Gray
    $null = Invoke-GCloud -Args @(
        "firestore", "databases", "create",
        "--project=$TargetProjectId",
        "--database=(default)",
        "--location=$FirestoreLocation",
        "--type=firestore-native"
    )
    $FirestoreDatabaseId = "(default)"
    Write-Ok "Created Firestore '(default)' database"
}

# Deploy firestore.rules via Firebase Rules REST API
$rulesPath = Join-Path $RepoRoot "firestore.rules"
if (Test-Path $rulesPath) {
    Write-Step "Deploying firestore.rules to '$TargetProjectId' ($FirestoreDatabaseId)"
    $rulesContent = Get-Content -Path $rulesPath -Raw -Encoding UTF8
    $rulesetRes = Invoke-GcpRest -Method "POST" `
        -Uri "https://firebaserules.googleapis.com/v1/projects/$TargetProjectId/rulesets" `
        -QuotaProjectId $TargetProjectId `
        -Body @{
            source = @{
                files = @(
                    @{
                        name    = "firestore.rules"
                        content = $rulesContent
                    }
                )
            }
        }
    $rulesetName = [string]$rulesetRes.Data.name
    $releaseId = if ($FirestoreDatabaseId -eq "(default)") { "cloud.firestore" } else { "cloud.firestore/$FirestoreDatabaseId" }
    $releaseFullName = "projects/$TargetProjectId/releases/$releaseId"
    $existingRelease = Invoke-GcpRest -AllowError -Method "GET" `
        -Uri "https://firebaserules.googleapis.com/v1/$releaseFullName" `
        -QuotaProjectId $TargetProjectId

    if ($existingRelease.Success) {
        $null = Invoke-GcpRest -Method "PATCH" `
            -Uri "https://firebaserules.googleapis.com/v1/${releaseFullName}?updateMask=rulesetName" `
            -QuotaProjectId $TargetProjectId `
            -Body @{
                release = @{
                    name        = $releaseFullName
                    rulesetName = $rulesetName
                }
            }
    } else {
        $null = Invoke-GcpRest -Method "POST" `
            -Uri "https://firebaserules.googleapis.com/v1/projects/$TargetProjectId/releases" `
            -QuotaProjectId $TargetProjectId `
            -Body @{
                name        = $releaseFullName
                rulesetName = $rulesetName
            }
    }
    Write-Ok "Deployed firestore.rules ($rulesetName)"
} else {
    Write-Warn "firestore.rules not found at $rulesPath; skipped rules deploy."
}

# Check Firebase Auth initialization + Google Sign-In status
Write-Step "Checking Firebase Authentication & Google Sign-In provider on '$TargetProjectId'"
$authCfg = Invoke-GcpRest -AllowError -Method "GET" `
    -Uri "https://identitytoolkit.googleapis.com/admin/v2/projects/$TargetProjectId/config" `
    -QuotaProjectId $TargetProjectId
if (-not $authCfg.Success -and $authCfg.StatusCode -eq 404) {
    $null = Invoke-GcpRest -AllowError -Method "POST" `
        -Uri "https://identitytoolkit.googleapis.com/v2/projects/$TargetProjectId/identityPlatform:initializeAuth" `
        -QuotaProjectId $TargetProjectId `
        -Body @{}
}
$googleIdp = Invoke-GcpRest -AllowError -Method "GET" `
    -Uri "https://identitytoolkit.googleapis.com/admin/v2/projects/$TargetProjectId/defaultSupportedIdpConfigs/google.com" `
    -QuotaProjectId $TargetProjectId
$isGoogleAuthEnabled = ($googleIdp.Success -and ((Get-Prop $googleIdp.Data "enabled" $false) -eq $true))
if ($isGoogleAuthEnabled) {
    Write-Ok "Firebase Authentication Google Sign-In provider is enabled"
} else {
    Write-Warn "Firebase Authentication Google Sign-In provider is NOT enabled yet."
    Write-Warn "After this script finishes, enable 'Google' once at: https://console.firebase.google.com/project/$TargetProjectId/authentication/providers"
}

# ---------------------------------------------------------------------------
# 4. Register Firebase Android App, SHA-1s, and download google-services.json
# ---------------------------------------------------------------------------
Write-Step "Registering Firebase Android App ($PackageName) and SHA-1 fingerprints in '$TargetProjectId'"
$appsRes = Invoke-GcpRest -Method "GET" `
    -Uri "https://firebase.googleapis.com/v1beta1/projects/$TargetProjectId/androidApps" `
    -QuotaProjectId $TargetProjectId

$androidApp = $null
$targetAppsList = @(Get-Prop $appsRes.Data "apps" @())
if ($targetAppsList.Count -gt 0) {
    $androidApp = $targetAppsList | Where-Object {
        (Get-Prop $_ "packageName" "") -eq $PackageName -and (Get-Prop $_ "state" "") -ne "DELETED"
    } | Select-Object -First 1
}

if (-not $androidApp) {
    Write-Host "    Creating Firebase Android App for '$PackageName'..." -ForegroundColor Gray
    $createAppRes = Invoke-GcpRest -Method "POST" `
        -Uri "https://firebase.googleapis.com/v1beta1/projects/$TargetProjectId/androidApps" `
        -QuotaProjectId $TargetProjectId `
        -Body @{
            packageName = $PackageName
            displayName = $AppDisplayName
        }
    $createAppOp = Get-Prop $createAppRes.Data "name"
    if ($createAppOp) {
        $opResult = Wait-FirebaseOperation -OperationName $createAppOp -ProjectId $TargetProjectId
        $androidApp = Get-Prop $opResult "response"
    }
    if (-not $androidApp) {
        $appsRefresh = Invoke-GcpRest -Method "GET" `
            -Uri "https://firebase.googleapis.com/v1beta1/projects/$TargetProjectId/androidApps" `
            -QuotaProjectId $TargetProjectId
        $refreshAppsList = @(Get-Prop $appsRefresh.Data "apps" @())
        $androidApp = $refreshAppsList | Where-Object {
            (Get-Prop $_ "packageName" "") -eq $PackageName -and (Get-Prop $_ "state" "") -ne "DELETED"
        } | Select-Object -First 1
    }
    Write-Ok "Created Firebase Android App ($(Get-Prop $androidApp 'appId' ''))"
} else {
    Write-Ok "Found existing Firebase Android App ($(Get-Prop $androidApp 'appId' ''))"
}

$androidAppName = [string](Get-Prop $androidApp "name")
$existingShaRes = Invoke-GcpRest -Method "GET" `
    -Uri "https://firebase.googleapis.com/v1beta1/$androidAppName/sha" `
    -QuotaProjectId $TargetProjectId
$existingHashes = @()
$existingCerts = @(Get-Prop $existingShaRes.Data "certificates" @())
if ($existingCerts.Count -gt 0) {
    $existingHashes = @($existingCerts | ForEach-Object { Normalize-ShaHex (Get-Prop $_ "shaHash" "") })
}

$shaCandidates = @()
if (-not [string]::IsNullOrWhiteSpace($ReleaseSha1)) {
    $shaCandidates += [PSCustomObject]@{ Label = "Release SHA-1"; Value = $ReleaseSha1 }
}
if (-not [string]::IsNullOrWhiteSpace($DebugSha1)) {
    $shaCandidates += [PSCustomObject]@{ Label = "Debug SHA-1"; Value = $DebugSha1 }
}

$shaConflictEncountered = $false
foreach ($item in $shaCandidates) {
    $norm = Normalize-ShaHex $item.Value
    if ($norm -in $existingHashes) {
        Write-Ok "$($item.Label) ($($item.Value)) already registered on Firebase app"
    } else {
        Write-Host "    Adding $($item.Label) ($($item.Value))..." -ForegroundColor Gray
        $addShaRes = Invoke-GcpRest -AllowError -Method "POST" `
            -Uri "https://firebase.googleapis.com/v1beta1/$androidAppName/sha" `
            -QuotaProjectId $TargetProjectId `
            -Body @{
                shaHash  = $norm
                certType = "SHA_1"
            }
        if ($addShaRes.Success) {
            $existingHashes += $norm
            Write-Ok "Added $($item.Label)"
        } else {
            $shaConflictEncountered = $true
            Write-Warn "Could not add $($item.Label): $($addShaRes.ErrorBody)"
        }
    }
}

# Download google-services.json and write firebase_applet_config.xml
Write-Host "    Downloading google-services.json into app/google-services.json..." -ForegroundColor Gray
$cfgRes = Invoke-GcpRest -Method "GET" `
    -Uri "https://firebase.googleapis.com/v1beta1/$androidAppName/config" `
    -QuotaProjectId $TargetProjectId
$googleServicesBytes = [Convert]::FromBase64String([string](Get-Prop $cfgRes.Data "configFileContents"))
$googleServicesJson = [System.Text.Encoding]::UTF8.GetString($googleServicesBytes)
$googleServicesPath = Join-PathParts -Base $RepoRoot -Parts @("app", "google-services.json")
[System.IO.File]::WriteAllText($googleServicesPath, $googleServicesJson, (New-Object System.Text.UTF8Encoding($false)))
Write-Ok "Wrote $googleServicesPath"

$firebaseAppletConfigPath = Join-PathParts -Base $RepoRoot -Parts @("app", "src", "main", "res", "values", "firebase_applet_config.xml")
$appletXml = @"
<?xml version="1.0" encoding="utf-8" standalone="no"?>
<resources>
    <string name="firestore_database_id" translatable="false">$FirestoreDatabaseId</string>
</resources>
"@
[System.IO.File]::WriteAllText($firebaseAppletConfigPath, $appletXml, (New-Object System.Text.UTF8Encoding($false)))
Write-Ok "Wrote $firebaseAppletConfigPath (firestore_database_id=$FirestoreDatabaseId)"

$gsParsed = $googleServicesJson | ConvertFrom-Json
$firstClient = @(Get-Prop $gsParsed "client" @()) | Select-Object -First 1
$oauthClients = @(Get-Prop $firstClient "oauth_client" @())
$webClients = @($oauthClients | Where-Object { (Get-Prop $_ "client_type" 0) -eq 3 })
$hasWebClientId = ($webClients.Count -gt 0)
$androidClients = @($oauthClients | Where-Object { (Get-Prop $_ "client_type" 0) -eq 1 })

# ---------------------------------------------------------------------------
# 5. Service Accounts, IAM, Cloud Run Relay, and Pub/Sub Push in $TargetProjectId
# ---------------------------------------------------------------------------
Write-Step "Configuring Service Accounts & IAM in '$TargetProjectId'"
$RelaySaEmail = "$RelayServiceAccountId@$TargetProjectId.iam.gserviceaccount.com"
$relaySaCheck = Invoke-GCloud -AllowFailure -Args @("iam", "service-accounts", "describe", $RelaySaEmail, "--project=$TargetProjectId")
if ($relaySaCheck.ExitCode -ne 0) {
    $null = Invoke-GCloud -Args @(
        "iam", "service-accounts", "create", $RelayServiceAccountId,
        "--project=$TargetProjectId",
        "--display-name=NestInstant Cloud Run Push Relay"
    )
    Write-Ok "Created relay service account $RelaySaEmail"
} else {
    Write-Ok "Reusing existing relay service account $RelaySaEmail"
}

$null = Ensure-ProjectIamBinding -ProjectId $TargetProjectId -Member "serviceAccount:$RelaySaEmail" -Role "roles/datastore.user"
if (-not (Ensure-ProjectIamBinding -ProjectId $TargetProjectId -Member "serviceAccount:$RelaySaEmail" -Role "roles/firebasecloudmessaging.admin")) {
    $null = Ensure-ProjectIamBinding -ProjectId $TargetProjectId -Member "serviceAccount:$RelaySaEmail" -Role "roles/firebase.sdkAdminServiceAgent"
}
Write-Ok "Granted Firestore & FCM permissions to $RelaySaEmail"

$InvokerSaEmail = "$InvokerServiceAccountId@$TargetProjectId.iam.gserviceaccount.com"
$invokerSaCheck = Invoke-GCloud -AllowFailure -Args @("iam", "service-accounts", "describe", $InvokerSaEmail, "--project=$TargetProjectId")
if ($invokerSaCheck.ExitCode -ne 0) {
    $null = Invoke-GCloud -Args @(
        "iam", "service-accounts", "create", $InvokerServiceAccountId,
        "--project=$TargetProjectId",
        "--display-name=NestInstant Pub/Sub Push Invoker"
    )
    Write-Ok "Created Pub/Sub invoker service account $InvokerSaEmail"
} else {
    Write-Ok "Reusing existing Pub/Sub invoker service account $InvokerSaEmail"
}

$null = Invoke-GCloud -AllowFailure -Args @("beta", "services", "identity", "create", "--service=pubsub.googleapis.com", "--project=$TargetProjectId")
$pubsubServiceAgent = "serviceAccount:service-$TargetProjectNumber@gcp-sa-pubsub.iam.gserviceaccount.com"
$null = Invoke-GCloud -Args @(
    "iam", "service-accounts", "add-iam-policy-binding", $InvokerSaEmail,
    "--project=$TargetProjectId",
    "--member=$pubsubServiceAgent",
    "--role=roles/iam.serviceAccountTokenCreator",
    "--condition=None",
    "--quiet"
)
Write-Ok "Granted $pubsubServiceAgent token-creator rights on $InvokerSaEmail"

Write-Step "Deploying Cloud Run push relay ('$CloudRunServiceName') in '$TargetProjectId'"
$relaySourceDir = Join-PathParts -Base $RepoRoot -Parts @("backend", "relay")
if (-not (Test-Path $relaySourceDir)) {
    throw "Relay source directory not found: $relaySourceDir"
}
$null = Invoke-GCloud -StreamOutput -Args @(
    "run", "deploy", $CloudRunServiceName,
    "--project=$TargetProjectId",
    "--region=$Region",
    "--source=$relaySourceDir",
    "--service-account=$RelaySaEmail",
    "--ingress=all",
    "--no-allow-unauthenticated",
    "--min-instances=0",
    "--max-instances=3",
    "--memory=256Mi",
    "--set-env-vars=FIRESTORE_DATABASE_ID=$FirestoreDatabaseId,FIREBASE_PROJECT_ID=$TargetProjectId",
    "--quiet"
)
$RelayUrl = (Invoke-GCloud -Args @(
    "run", "services", "describe", $CloudRunServiceName,
    "--project=$TargetProjectId",
    "--region=$Region",
    "--format=value(status.url)"
)).Output
Write-Ok "Cloud Run relay deployed at $RelayUrl"

$null = Invoke-GCloud -Args @(
    "run", "services", "add-iam-policy-binding", $CloudRunServiceName,
    "--project=$TargetProjectId",
    "--region=$Region",
    "--member=serviceAccount:$InvokerSaEmail",
    "--role=roles/run.invoker",
    "--quiet"
)
Write-Ok "Granted roles/run.invoker on $CloudRunServiceName to $InvokerSaEmail"

$null = Invoke-GCloud -AllowFailure -Args @(
    "run", "services", "add-iam-policy-binding", $CloudRunServiceName,
    "--project=$TargetProjectId",
    "--region=$Region",
    "--member=user:$activeAccount",
    "--role=roles/run.invoker",
    "--quiet"
)
Write-Ok "Granted roles/run.invoker on $CloudRunServiceName to $activeAccount (for CLI health/wiring probes)"

Write-Step "Creating or updating Pub/Sub Push subscription ('$PubSubSubscriptionId') in '$TargetProjectId'"
$PushEndpoint = "$RelayUrl/pubsub-push"

$subCheck = Invoke-GCloud -AllowFailure -Args @(
    "pubsub", "subscriptions", "describe", $PubSubSubscriptionId,
    "--project=$TargetProjectId", "--format=json"
)

# Resolve the target Pub/Sub topic cleanly:
# 1. Explicit -PubSubTopic parameter (supports short name like "nest-events" or full "projects/.../topics/...")
# 2. Existing topics in $TargetProjectId (prefers "nest-events", or a single user topic)
# 3. Existing subscription's topic (if not already handled above)
# 4. Fallback to Google SDM-managed topic "projects/sdm-prod/topics/enterprise-$SdmProjectId"
$SdmTopic = ""
if (-not [string]::IsNullOrWhiteSpace($PubSubTopic)) {
    if ($PubSubTopic -match '^projects/[^/]+/topics/[^/]+$') {
        $SdmTopic = $PubSubTopic
    } else {
        $SdmTopic = "projects/$TargetProjectId/topics/$PubSubTopic"
    }
    Write-Ok "Using specified Pub/Sub topic: $SdmTopic"
}

if ([string]::IsNullOrWhiteSpace($SdmTopic)) {
    $topicsListRes = Invoke-GCloud -AllowFailure -Args @(
        "pubsub", "topics", "list", "--project=$TargetProjectId", "--format=value(name)"
    )
    if ($topicsListRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($topicsListRes.Output)) {
        $projTopics = @($topicsListRes.Output -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
        $preferred = $projTopics | Where-Object { $_ -eq "projects/$TargetProjectId/topics/nest-events" } | Select-Object -First 1
        if ($preferred) {
            $SdmTopic = $preferred
            Write-Ok "Discovered Pub/Sub topic in '$TargetProjectId': $SdmTopic"
        } elseif ($projTopics.Count -eq 1) {
            $SdmTopic = $projTopics[0]
            Write-Ok "Discovered Pub/Sub topic in '$TargetProjectId': $SdmTopic"
        } elseif ($projTopics.Count -gt 1) {
            Write-Warn "Multiple topics found in '$TargetProjectId': $($projTopics -join ', '). Pass -PubSubTopic to pick one explicitly."
        }
    }
}

if ([string]::IsNullOrWhiteSpace($SdmTopic) -and $subCheck.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($subCheck.Output)) {
    $existingSubTmp = $subCheck.Output | ConvertFrom-Json
    $existingSubTopic = [string](Get-Prop $existingSubTmp "topic" "")
    if (-not [string]::IsNullOrWhiteSpace($existingSubTopic)) {
        $SdmTopic = $existingSubTopic
        Write-Ok "Reusing existing subscription topic: $SdmTopic"
    }
}

if ([string]::IsNullOrWhiteSpace($SdmTopic)) {
    if ([string]::IsNullOrWhiteSpace($SdmProjectId)) {
        $SdmProjectId = (Read-Host "Enter your Google Device Access Project ID (UUID)").Trim()
    }
    if ([string]::IsNullOrWhiteSpace($SdmProjectId)) {
        throw "Could not auto-detect a Pub/Sub topic in '$TargetProjectId', and NEST_SDM_PROJECT_ID was not provided."
    }
    $SdmTopic = "projects/sdm-prod/topics/enterprise-$SdmProjectId"
    Write-Ok "Using Google SDM-managed topic: $SdmTopic"
}

$pubsubTopicNotFound = $false
$subActionArgs = $null
$subActionVerb = ""

if ($subCheck.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($subCheck.Output)) {
    $subObj = $subCheck.Output | ConvertFrom-Json
    $existingTopic = [string](Get-Prop $subObj "topic" "")
    if ($existingTopic -ne $SdmTopic) {
        Write-Warn "Existing subscription points to '$existingTopic' instead of '$SdmTopic'; recreating cleanly..."
        $null = Invoke-GCloud -Args @("pubsub", "subscriptions", "delete", $PubSubSubscriptionId, "--project=$TargetProjectId", "--quiet")
        $subActionVerb = "Recreated"
        $subActionArgs = @(
            "pubsub", "subscriptions", "create", $PubSubSubscriptionId,
            "--project=$TargetProjectId",
            "--topic=$SdmTopic",
            "--push-endpoint=$PushEndpoint",
            "--push-auth-service-account=$InvokerSaEmail",
            "--message-retention-duration=10m",
            "--expiration-period=never",
            "--ack-deadline=30"
        )
    } else {
        $null = Invoke-GCloud -Args @(
            "pubsub", "subscriptions", "modify-push-config", $PubSubSubscriptionId,
            "--project=$TargetProjectId",
            "--push-endpoint=$PushEndpoint",
            "--push-auth-service-account=$InvokerSaEmail"
        )
        $updateArgs = @(
            "pubsub", "subscriptions", "update", $PubSubSubscriptionId,
            "--project=$TargetProjectId",
            "--message-retention-duration=10m",
            "--expiration-period=never",
            "--ack-deadline=30"
        )
        if ($null -ne (Get-Prop $subObj "deadLetterPolicy")) {
            $updateArgs += "--clear-dead-letter-policy"
        }
        $null = Invoke-GCloud -Args $updateArgs
        Write-Ok "Updated existing Pub/Sub Push subscription '$PubSubSubscriptionId'"
    }
} else {
    $subActionVerb = "Created"
    $subActionArgs = @(
        "pubsub", "subscriptions", "create", $PubSubSubscriptionId,
        "--project=$TargetProjectId",
        "--topic=$SdmTopic",
        "--push-endpoint=$PushEndpoint",
        "--push-auth-service-account=$InvokerSaEmail",
        "--message-retention-duration=10m",
        "--expiration-period=never",
        "--ack-deadline=30"
    )
}

if ($null -ne $subActionArgs) {
    $subCreateRes = Invoke-GCloud -AllowFailure -Args $subActionArgs
    if ($subCreateRes.ExitCode -eq 0) {
        Write-Ok "$subActionVerb Pub/Sub Push subscription '$PubSubSubscriptionId'"
    } elseif ($subCreateRes.Output -match 'Resource not found') {
        $pubsubTopicNotFound = $true
        Write-Warn "SDM topic '$SdmTopic' does not exist yet (Pub/Sub Events is likely Disabled in Google Device Access Console)."
    } else {
        throw "gcloud $($subActionArgs -join ' ') failed (exit $($subCreateRes.ExitCode)):`n$($subCreateRes.Output)"
    }
}

# ---------------------------------------------------------------------------
# Summary & Remaining Manual OAuth Checks (cannot be scripted via gcloud)
# ---------------------------------------------------------------------------
Write-Host "`n============================================================" -ForegroundColor Green
Write-Host " NestInstant '$TargetProjectId' Setup Complete" -ForegroundColor Green
Write-Host "============================================================" -ForegroundColor Green
Write-Host "Project ID          : $TargetProjectId (#$TargetProjectNumber)"
Write-Host "Firestore Database  : $FirestoreDatabaseId (rules deployed)"
Write-Host "Cloud Run Relay URL : $RelayUrl"
if ($pubsubTopicNotFound) {
    Write-Host "Pub/Sub Subscription: PENDING (enable Pub/Sub topic in Device Access Console, then re-run)" -ForegroundColor Yellow
} else {
    Write-Host "Pub/Sub Subscription: projects/$TargetProjectId/subscriptions/$PubSubSubscriptionId"
}
Write-Host "Pub/Sub SDM Topic   : $SdmTopic"
Write-Host "Updated Repo Files  : app/google-services.json, app/src/main/res/values/firebase_applet_config.xml"

$primaryAndroidClientId = ""
if ($androidClients.Count -gt 0) {
    Write-Host "`nAndroid OAuth Client IDs in google-services.json:" -ForegroundColor Yellow
    foreach ($ac in $androidClients) {
        $cid = [string](Get-Prop $ac "client_id" "")
        if ([string]::IsNullOrWhiteSpace($primaryAndroidClientId)) { $primaryAndroidClientId = $cid }
        $info = Get-Prop $ac "android_info"
        $certHash = Get-Prop $info "certificate_hash" ""
        Write-Host "  - $cid (sha1=$certHash)"
    }
}

$envOAuthClientId = ""
$localEnvFile = Join-Path $RepoRoot ".env"
if (Test-Path $localEnvFile) {
    $mClient = Select-String -Path $localEnvFile -Pattern '^\s*NEST_OAUTH_CLIENT_ID\s*=\s*(.+?)\s*$' | Select-Object -First 1
    if ($mClient) { $envOAuthClientId = $mClient.Matches[0].Groups[1].Value.Trim() }
}

$manualItems = @()
if ($pubsubTopicNotFound) {
    $manualItems += "Enable 'Pub/Sub topic' (Events) in Device Access Console (https://console.nest.google.com/device-access/project/$SdmProjectId), then re-run this script so it creates the '$PubSubSubscriptionId' push subscription."
}
if (-not $isGoogleAuthEnabled) {
    $manualItems += "Enable Google Sign-In in Firebase Console: https://console.firebase.google.com/project/$TargetProjectId/authentication/providers (then re-run this script so google-services.json picks up default_web_client_id)."
} elseif (-not $hasWebClientId) {
    $manualItems += "google-services.json does not yet contain client_type=3 (default_web_client_id). Verify Google Sign-In is saved in Firebase Console and re-run this script."
}
if ($shaConflictEncountered) {
    $manualItems += "Release SHA-1 conflicted with an existing manual Android OAuth Client in '$TargetProjectId'. Delete the manual Android OAuth Client in Google Auth Platform -> Clients (https://console.cloud.google.com/auth/clients?project=$TargetProjectId), re-run this script so Firebase manages it cleanly, enable Custom URI Scheme on that client, and update NEST_OAUTH_CLIENT_ID in Device Access Console + GitHub Secrets."
}
if (-not [string]::IsNullOrWhiteSpace($envOAuthClientId) -and -not [string]::IsNullOrWhiteSpace($primaryAndroidClientId) -and $envOAuthClientId -ne $primaryAndroidClientId) {
    $manualItems += "Local .env NEST_OAUTH_CLIENT_ID ('$envOAuthClientId') differs from google-services.json ('$primaryAndroidClientId'). Update .env and run .\scripts\setup-github-secrets.ps1."
} else {
    $manualItems += "Run .\scripts\setup-github-secrets.ps1 so GitHub Secrets (NEST_OAUTH_CLIENT_ID + GOOGLE_SERVICES_JSON_BASE64) stay synced with '$TargetProjectId'."
}
$daInfoUrl = if (-not [string]::IsNullOrWhiteSpace($SdmProjectId)) { "https://console.nest.google.com/device-access/project/$SdmProjectId/information" } else { "https://console.nest.google.com/device-access/project-list" }
$manualItems += "Google exposes no API for these UI-only settings—confirm once: (a) Audience is 'Testing' with your Test Users (https://console.cloud.google.com/auth/audience?project=$TargetProjectId), (b) 'Enable custom URI scheme' is checked on $primaryAndroidClientId (https://console.cloud.google.com/auth/clients?project=$TargetProjectId), and (c) Device Access Console OAuth Client ID equals '$primaryAndroidClientId' ($daInfoUrl)."

if ($manualItems.Count -gt 0) {
    Write-Host "`nNext checks (Console / GitHub):" -ForegroundColor Yellow
    $idx = 1
    foreach ($item in $manualItems) {
        Write-Host "  $idx. $item"
        $idx++
    }
}
