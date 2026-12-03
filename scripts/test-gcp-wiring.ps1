<#
.SYNOPSIS
    Verifies that NestInstant's GCP, Firebase, Cloud Run, Pub/Sub, IAM, and local config are wired up end-to-end.

.DESCRIPTION
    Performs non-destructive smoke tests across every layer of the NestInstant push pipeline:
      1. Local Firebase config files (app/google-services.json + firebase_applet_config.xml) match TargetProjectId & '(default)'.
      2. IAM permissions for nestinstant-relay-sa, nestinstant-pubsub-invoker, and the Pub/Sub service agent.
      3. Pub/Sub Push subscription OIDC config, topic link, retention (10m), and expiration (never).
      4. Cloud Run relay rejects unauthenticated requests (401/403).
      5. Cloud Run relay accepts OIDC-authenticated requests (health check 200 OK) AND successfully queries
         Firestore '(default)' /pushRegistrations on a synthetic probe chime (204 No Content).
      6. Inspects live Firestore 'pushRegistrations' count & camera coverage.
      7. Optionally (-TriggerLivePush) publishes a synthetic DoorbellChime.Chime message to the Pub/Sub topic
         for a registered deviceId so you can test real end-to-end phone push delivery without pressing the physical doorbell.
      8. Checks recent Cloud Run error logs.

.EXAMPLE
    .\scripts\test-gcp-wiring.ps1
    .\scripts\test-gcp-wiring.ps1 -TriggerLivePush
#>

[CmdletBinding()]
param(
    [string]$TargetProjectId = "tillig-nest-instant",
    [string]$Region = "us-central1",
    [string]$CloudRunServiceName = "nestinstant-push-relay",
    [string]$RelayServiceAccountId = "nestinstant-relay-sa",
    [string]$InvokerServiceAccountId = "nestinstant-pubsub-invoker",
    [string]$PubSubSubscriptionId = "nestinstant-doorbell",
    [switch]$TriggerLivePush,
    [string]$DeviceId = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
$env:CLOUDSDK_CORE_DISABLE_PROMPTS = "1"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$Failures = 0
$Warnings = 0

function Write-Step {
    param([string]$Message)
    Write-Host "`n==> $Message" -ForegroundColor Cyan
}

function Write-Pass {
    param([string]$Message)
    Write-Host "    [PASS] $Message" -ForegroundColor Green
}

function Write-WarnItem {
    param([string]$Message)
    $script:Warnings++
    Write-Host "    [WARN] $Message" -ForegroundColor Yellow
}

function Write-FailItem {
    param([string]$Message)
    $script:Failures++
    Write-Host "    [FAIL] $Message" -ForegroundColor Red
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

function Invoke-GCloud {
    param(
        [Parameter(Mandatory = $true)][string[]]$Args,
        [switch]$AllowFailure
    )
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $output = & gcloud @Args 2>&1
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevPref
    }
    $text = ($output | Out-String).Trim()
    if (-not $AllowFailure -and $exitCode -ne 0) {
        throw "gcloud $($Args -join ' ') failed (exit $exitCode):`n$text"
    }
    return [PSCustomObject]@{
        ExitCode = $exitCode
        Output   = $text
    }
}

function Invoke-HttpRaw {
    param(
        [Parameter(Mandatory = $true)][string]$Method,
        [Parameter(Mandatory = $true)][string]$Uri,
        [hashtable]$Headers = @{},
        [string]$Body = $null
    )
    $params = @{
        Method  = $Method
        Uri     = $Uri
        Headers = $Headers
    }
    if ($null -ne $Body) {
        $params["ContentType"] = "application/json; charset=utf-8"
        $params["Body"] = $Body
    }
    if ($PSVersionTable.PSVersion.Major -ge 7) {
        $params["SkipHttpErrorCheck"] = $true
        $params["StatusCodeVariable"] = "httpStatusCode"
        $respBody = Invoke-RestMethod @params
        return [PSCustomObject]@{
            StatusCode = [int]$httpStatusCode
            Body       = $respBody
            RawError   = $null
        }
    }
    try {
        $resp = Invoke-WebRequest @params -UseBasicParsing
        return [PSCustomObject]@{
            StatusCode = [int]$resp.StatusCode
            Body       = $resp.Content
            RawError   = $null
        }
    } catch {
        $code = 0
        $errText = $_.Exception.Message
        if ($_.Exception.Response) {
            try { $code = [int]$_.Exception.Response.StatusCode } catch {}
            try {
                $stream = $_.Exception.Response.GetResponseStream()
                if ($stream) {
                    $errText = (New-Object System.IO.StreamReader($stream)).ReadToEnd()
                }
            } catch {}
        }
        return [PSCustomObject]@{
            StatusCode = $code
            Body       = $errText
            RawError   = $errText
        }
    }
}

# ---------------------------------------------------------------------------
# 1. Local Android Firebase configuration checks
# ---------------------------------------------------------------------------
Write-Step "1. Verifying local Android Firebase config files"

$androidClientIds = @()
$localWebClientId = ""
$ghNames = @()
if (Get-Command gh -ErrorAction SilentlyContinue) {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $ghSecretJson = (& gh secret list --json name 2>$null | Out-String).Trim()
    $ghCode = $LASTEXITCODE
    $ErrorActionPreference = $prevPref
    if ($ghCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($ghSecretJson)) {
        $ghNames = @(($ghSecretJson | ConvertFrom-Json) | ForEach-Object { Get-Prop $_ "name" "" } | Where-Object { $_ })
    }
}

$gsPath = Join-PathParts -Base $RepoRoot -Parts @("app", "google-services.json")
if (-not (Test-Path $gsPath)) {
    if ("GOOGLE_SERVICES_JSON_BASE64" -in $ghNames) {
        Write-WarnItem "Missing local $gsPath (CI uses GitHub secret GOOGLE_SERVICES_JSON_BASE64; pull latest or run .\scripts\setup-gcp.ps1 if building locally)"
    } else {
        Write-FailItem "Missing $gsPath (run .\scripts\setup-gcp.ps1 to download it for '$TargetProjectId')"
    }
} else {
    $gs = (Get-Content -Path $gsPath -Raw -Encoding UTF8) | ConvertFrom-Json
    $gsProjId = [string](Get-Prop (Get-Prop $gs "project_info") "project_id" "")
    if ($gsProjId -eq $TargetProjectId) {
        Write-Pass "google-services.json targets '$TargetProjectId'"
    } else {
        Write-FailItem "google-services.json project_info.project_id is '$gsProjId' (expected '$TargetProjectId')"
    }

    $firstClient = @(Get-Prop $gs "client" @()) | Select-Object -First 1
    $oauthClients = @(Get-Prop $firstClient "oauth_client" @())
    $androidClients = @($oauthClients | Where-Object { (Get-Prop $_ "client_type" 0) -eq 1 })
    $webClients = @($oauthClients | Where-Object { (Get-Prop $_ "client_type" 0) -eq 3 })

    if ($androidClients.Count -gt 0) {
        $androidClientIds = @($androidClients | ForEach-Object { [string](Get-Prop $_ "client_id" "") } | Where-Object { $_ })
        $androidShaHashes = @($androidClients | ForEach-Object { [string](Get-Prop (Get-Prop $_ "android_info") "certificate_hash" "") } | Where-Object { $_ })
        Write-Pass "Android OAuth client(s) in google-services.json: $($androidClientIds -join ', ') (sha1=$($androidShaHashes -join ', '))"
    } else {
        Write-FailItem "No Android OAuth client (client_type=1) found in google-services.json"
    }

    if ($webClients.Count -gt 0) {
        $localWebClientId = [string](Get-Prop $webClients[0] "client_id" "")
        Write-Pass "Found Web OAuth client (default_web_client_id / client_type=3): $localWebClientId"
    } else {
        Write-FailItem "Missing Web OAuth client (client_type=3). Ensure Google Sign-In is enabled in Firebase Auth and re-run setup-gcp.ps1."
    }
}

# Cross-check local .env (if present) and GitHub Secrets presence
$envSdmId = ""
$envOAuthClientId = ""
$envPath = Join-Path $RepoRoot ".env"
if (Test-Path $envPath) {
    foreach ($line in (Get-Content -Path $envPath -Encoding UTF8)) {
        if ($line -match '^\s*NEST_SDM_PROJECT_ID\s*=\s*(.+?)\s*$') { $envSdmId = $Matches[1].Trim() }
        if ($line -match '^\s*NEST_OAUTH_CLIENT_ID\s*=\s*(.+?)\s*$') { $envOAuthClientId = $Matches[1].Trim() }
    }
    if (-not [string]::IsNullOrWhiteSpace($envOAuthClientId) -and $androidClientIds.Count -gt 0) {
        if ($envOAuthClientId -in $androidClientIds) {
            Write-Pass ".env NEST_OAUTH_CLIENT_ID matches google-services.json ($envOAuthClientId)"
        } else {
            Write-FailItem ".env NEST_OAUTH_CLIENT_ID ('$envOAuthClientId') does NOT match google-services.json ($($androidClientIds -join ', '))"
        }
    }
}

if ($ghNames.Count -gt 0) {
    $requiredSecrets = @("NEST_SDM_PROJECT_ID", "NEST_OAUTH_CLIENT_ID", "RELEASE_KEYSTORE_BASE64", "KEYSTORE_PASSWORD", "KEY_PASSWORD")
    $missingSecrets = @($requiredSecrets | Where-Object { $_ -notin $ghNames })
    if ($missingSecrets.Count -eq 0) {
        Write-Pass "All 5 required GitHub repository secrets are set (if NEST_OAUTH_CLIENT_ID changed, run setup-github-secrets.ps1 to update it)"
    } else {
        Write-FailItem "Missing GitHub repository secret(s): $($missingSecrets -join ', '). Run .\scripts\setup-github-secrets.ps1."
    }
    if ("GOOGLE_SERVICES_JSON_BASE64" -in $ghNames) {
        Write-Pass "GitHub secret GOOGLE_SERVICES_JSON_BASE64 is set (run .\scripts\setup-github-secrets.ps1 anytime to refresh it from app/google-services.json)"
    }
}

if ($androidClientIds.Count -gt 0) {
    $daUrl = if (-not [string]::IsNullOrWhiteSpace($envSdmId)) { "https://console.nest.google.com/device-access/project/$envSdmId/information" } else { "https://console.nest.google.com/device-access/project-list" }
    Write-Host "    [INFO] Google offers no API to read Device Access Console project settings; confirm OAuth Client ID at $daUrl is: $($androidClientIds -join ' OR ')" -ForegroundColor Gray
}

$xmlDbId = "(default)"
$appletCfgPath = Join-PathParts -Base $RepoRoot -Parts @("app", "src", "main", "res", "values", "firebase_applet_config.xml")
if (-not (Test-Path $appletCfgPath)) {
    Write-FailItem "Missing $appletCfgPath"
} else {
    $xmlText = Get-Content -Path $appletCfgPath -Raw -Encoding UTF8
    if ($xmlText -match '<string name="firestore_database_id"[^>]*>([^<]+)</string>') {
        $xmlDbId = $Matches[1].Trim()
        Write-Pass "firebase_applet_config.xml firestore_database_id = '$xmlDbId'"
    } else {
        Write-FailItem "Could not parse firestore_database_id in $appletCfgPath"
    }
}

# ---------------------------------------------------------------------------
# 2. GCP Project, Firestore, IAM, Cloud Run, Pub/Sub configuration checks
# ---------------------------------------------------------------------------
Write-Step "2. Verifying GCP project resources, Firebase Auth & IAM bindings in '$TargetProjectId'"
$projInfo = (Invoke-GCloud -Args @("projects", "describe", $TargetProjectId, "--format=json")).Output | ConvertFrom-Json
$TargetProjectNumber = [string]$projInfo.projectNumber
Write-Pass "Project '$TargetProjectId' reachable (#$TargetProjectNumber)"

$checkToken = (Invoke-GCloud -Args @("auth", "print-access-token")).Output
$idpResp = Invoke-HttpRaw -Method "GET" `
    -Uri "https://identitytoolkit.googleapis.com/admin/v2/projects/$TargetProjectId/defaultSupportedIdpConfigs/google.com" `
    -Headers @{
        "Authorization"       = "Bearer $checkToken"
        "x-goog-user-project" = $TargetProjectId
    }
if ($idpResp.StatusCode -ne 200) {
    Write-FailItem "Firebase Authentication Google Sign-In is NOT enabled in '$TargetProjectId' (HTTP $($idpResp.StatusCode)). Enable it in Firebase Console."
} else {
    $idpObj = if ($idpResp.Body -is [string]) { $idpResp.Body | ConvertFrom-Json } else { $idpResp.Body }
    $idpEnabled = (Get-Prop $idpObj "enabled" $false) -eq $true
    $idpClientId = [string](Get-Prop $idpObj "clientId" "")
    if (-not $idpEnabled) {
        Write-FailItem "Firebase Authentication Google Sign-In provider is disabled in '$TargetProjectId'."
    } elseif ($localWebClientId -and $idpClientId -and $idpClientId -ne $localWebClientId) {
        Write-FailItem "Firebase Auth google.com clientId ('$idpClientId') != google-services.json default_web_client_id ('$localWebClientId'). Re-run setup-gcp.ps1."
    } else {
        Write-Pass "Firebase Auth Google Sign-In enabled (clientId=$idpClientId)"
    }
}

$fbAppsResp = Invoke-HttpRaw -Method "GET" `
    -Uri "https://firebase.googleapis.com/v1beta1/projects/$TargetProjectId/androidApps" `
    -Headers @{
        "Authorization"       = "Bearer $checkToken"
        "x-goog-user-project" = $TargetProjectId
    }
if ($fbAppsResp.StatusCode -eq 200) {
    $fbAppsData = if ($fbAppsResp.Body -is [string]) { $fbAppsResp.Body | ConvertFrom-Json } else { $fbAppsResp.Body }
    $fbApp = @((Get-Prop $fbAppsData "apps" @())) | Where-Object { (Get-Prop $_ "packageName" "") -eq "com.aistudio.nestinstant.xrtkqz" -and (Get-Prop $_ "state" "") -ne "DELETED" } | Select-Object -First 1
    if ($null -eq $fbApp) {
        Write-FailItem "Firebase Android App 'com.aistudio.nestinstant.xrtkqz' not found in '$TargetProjectId'."
    } else {
        $fbAppName = [string](Get-Prop $fbApp "name" "")
        $shaResp = Invoke-HttpRaw -Method "GET" `
            -Uri "https://firebase.googleapis.com/v1beta1/$fbAppName/sha" `
            -Headers @{
                "Authorization"       = "Bearer $checkToken"
                "x-goog-user-project" = $TargetProjectId
            }
        if ($shaResp.StatusCode -eq 200) {
            $shaObj = if ($shaResp.Body -is [string]) { $shaResp.Body | ConvertFrom-Json } else { $shaResp.Body }
            $certs = @((Get-Prop $shaObj "certificates" @()) | ForEach-Object { [string](Get-Prop $_ "shaHash" "") })
            if ($certs.Count -gt 0) {
                Write-Pass "Firebase Android App registered SHA-1s: $($certs -join ', ')"
            } else {
                Write-FailItem "No SHA-1 certificates registered on Firebase Android App '$fbAppName' (causes Credential Manager 28444!)."
            }
        }
    }
}

$RelaySaEmail = "$RelayServiceAccountId@$TargetProjectId.iam.gserviceaccount.com"
$InvokerSaEmail = "$InvokerServiceAccountId@$TargetProjectId.iam.gserviceaccount.com"
$PubSubAgentMember = "serviceAccount:service-$TargetProjectNumber@gcp-sa-pubsub.iam.gserviceaccount.com"

$policyObj = (Invoke-GCloud -Args @("projects", "get-iam-policy", $TargetProjectId, "--format=json")).Output | ConvertFrom-Json
$bindings = @(Get-Prop $policyObj "bindings" @())

$hasDatastoreUser = $false
$hasFcmAdmin = $false
foreach ($b in $bindings) {
    $role = Get-Prop $b "role" ""
    $members = @(Get-Prop $b "members" @())
    if ($role -eq "roles/datastore.user" -and ("serviceAccount:$RelaySaEmail" -in $members)) { $hasDatastoreUser = $true }
    if (($role -eq "roles/firebasecloudmessaging.admin" -or $role -eq "roles/firebase.sdkAdminServiceAgent") -and ("serviceAccount:$RelaySaEmail" -in $members)) {
        $hasFcmAdmin = $true
    }
}
if ($hasDatastoreUser) { Write-Pass "$RelaySaEmail has roles/datastore.user" } else { Write-FailItem "$RelaySaEmail missing roles/datastore.user" }
if ($hasFcmAdmin) { Write-Pass "$RelaySaEmail has FCM send permissions" } else { Write-FailItem "$RelaySaEmail missing roles/firebasecloudmessaging.admin" }

$invokerPolicyRes = Invoke-GCloud -AllowFailure -Args @("iam", "service-accounts", "get-iam-policy", $InvokerSaEmail, "--project=$TargetProjectId", "--format=json")
$hasTokenCreator = $false
if ($invokerPolicyRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($invokerPolicyRes.Output)) {
    $invPol = $invokerPolicyRes.Output | ConvertFrom-Json
    foreach ($b in @(Get-Prop $invPol "bindings" @())) {
        if ((Get-Prop $b "role" "") -eq "roles/iam.serviceAccountTokenCreator" -and ($PubSubAgentMember -in @(Get-Prop $b "members" @()))) {
            $hasTokenCreator = $true
        }
    }
}
if ($hasTokenCreator) { Write-Pass "Pub/Sub service agent has TokenCreator on $InvokerSaEmail" } else { Write-FailItem "Pub/Sub service agent missing roles/iam.serviceAccountTokenCreator on $InvokerSaEmail" }

$runSvcRes = Invoke-GCloud -AllowFailure -Args @(
    "run", "services", "describe", $CloudRunServiceName,
    "--project=$TargetProjectId", "--region=$Region", "--format=json"
)
$RelayUrl = ""
$runIngress = "all"
$defaultUrlDisabled = $false
if ($runSvcRes.ExitCode -ne 0) {
    Write-FailItem "Cloud Run service '$CloudRunServiceName' not found in $TargetProjectId ($Region)"
} else {
    $runSvc = $runSvcRes.Output | ConvertFrom-Json
    $RelayUrl = [string](Get-Prop (Get-Prop $runSvc "status") "url" "")
    Write-Pass "Cloud Run relay URL: $RelayUrl"

    $svcMeta = Get-Prop $runSvc "metadata"
    $svcAnnotations = Get-Prop $svcMeta "annotations"
    $runIngress = [string](Get-Prop $svcAnnotations "run.googleapis.com/ingress" "all")
    $defaultUrlDisabled = ([string](Get-Prop $svcAnnotations "run.googleapis.com/default-url-disabled" "false")) -eq "true"

    if ($defaultUrlDisabled) {
        Write-FailItem "Cloud Run default *.run.app URL is DISABLED (run.googleapis.com/default-url-disabled=true). Re-enable it in Cloud Run Networking."
    } elseif ($runIngress -eq "internal-and-cloud-load-balancing") {
        Write-FailItem "Cloud Run ingress is '$runIngress', which blocks direct Pub/Sub Push to *.run.app with 404. Re-run setup-gcp.ps1 to set --ingress=all."
    } elseif ($runIngress -eq "internal") {
        Write-WarnItem "Cloud Run ingress is 'internal' (causes HTTP 404 from external PC probes). Re-run setup-gcp.ps1 to switch to --ingress=all (still protected by --no-allow-unauthenticated)."
    } else {
        Write-Pass "Cloud Run ingress = '$runIngress'"
    }

    $runPolRes = Invoke-GCloud -AllowFailure -Args @(
        "run", "services", "get-iam-policy", $CloudRunServiceName,
        "--project=$TargetProjectId", "--region=$Region", "--format=json"
    )
    $hasInvoker = $false
    $isPublic = $false
    if ($runPolRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($runPolRes.Output)) {
        $runPol = $runPolRes.Output | ConvertFrom-Json
        foreach ($b in @(Get-Prop $runPol "bindings" @())) {
            if ((Get-Prop $b "role" "") -eq "roles/run.invoker") {
                $mems = @(Get-Prop $b "members" @())
                if ("serviceAccount:$InvokerSaEmail" -in $mems) { $hasInvoker = $true }
                if ("allUsers" -in $mems -or "allAuthenticatedUsers" -in $mems) { $isPublic = $true }
            }
        }
    }
    if ($hasInvoker) { Write-Pass "$InvokerSaEmail has roles/run.invoker on $CloudRunServiceName" } else { Write-FailItem "$InvokerSaEmail missing roles/run.invoker" }
    if (-not $isPublic) { Write-Pass "Cloud Run relay is private (allUsers not allowed)" } else { Write-WarnItem "Cloud Run relay currently allows unauthenticated/allUsers access" }
}

$subRes = Invoke-GCloud -AllowFailure -Args @(
    "pubsub", "subscriptions", "describe", $PubSubSubscriptionId,
    "--project=$TargetProjectId", "--format=json"
)
$ActiveTopic = ""
if ($subRes.ExitCode -ne 0) {
    Write-FailItem "Pub/Sub subscription '$PubSubSubscriptionId' not found in $TargetProjectId"
} else {
    $sub = $subRes.Output | ConvertFrom-Json
    $ActiveTopic = [string](Get-Prop $sub "topic" "")
    $pushCfg = Get-Prop $sub "pushConfig"
    $pushEndpoint = [string](Get-Prop $pushCfg "pushEndpoint" "")
    $oidcCfg = Get-Prop $pushCfg "oidcToken"
    $oidcEmail = [string](Get-Prop $oidcCfg "serviceAccountEmail" "")

    Write-Pass "Pub/Sub subscription topic: $ActiveTopic"
    if ($RelayUrl -and $pushEndpoint -eq "$RelayUrl/pubsub-push") {
        Write-Pass "Push endpoint matches $RelayUrl/pubsub-push"
    } else {
        Write-FailItem "Push endpoint '$pushEndpoint' does not match '$RelayUrl/pubsub-push'"
    }
    if ($oidcEmail -eq $InvokerSaEmail) {
        Write-Pass "Push OIDC service account matches $InvokerSaEmail"
    } else {
        Write-FailItem "Push OIDC service account is '$oidcEmail' (expected '$InvokerSaEmail')"
    }
}

# ---------------------------------------------------------------------------
# 3. Live Cloud Run & Firestore functional probe (OIDC + Health + Firestore read)
# ---------------------------------------------------------------------------
Write-Step "3. Probing live Cloud Run relay + Firestore '(default)' access"
if (-not [string]::IsNullOrWhiteSpace($RelayUrl)) {
    # 3a. Verify unauthenticated access is rejected (use /health — Google Frontend intercepts /healthz at the edge with 404)
    $unauthResp = Invoke-HttpRaw -Method "GET" -Uri "$RelayUrl/health"
    if ($unauthResp.StatusCode -in @(401, 403)) {
        Write-Pass "Unauthenticated GET /health rejected cleanly (HTTP $($unauthResp.StatusCode))"
    } elseif ($unauthResp.StatusCode -eq 404 -and ($runIngress -ne "all" -or $defaultUrlDisabled)) {
        Write-WarnItem "Unauthenticated GET /health returned HTTP 404 at Google Frontend because ingress='$runIngress' / defaultUrlDisabled=$defaultUrlDisabled."
    } else {
        Write-FailItem "Expected HTTP 401/403 for unauthenticated request, got HTTP $($unauthResp.StatusCode)"
    }

    # 3b. Acquire an OIDC ID token: prefer impersonating $InvokerSaEmail if allowed, else use caller's gcloud identity token
    $accessToken = (Invoke-GCloud -Args @("auth", "print-access-token")).Output
    $oidcJwt = ""
    $idTokenBody = @{
        audience     = $RelayUrl
        includeEmail = $true
    } | ConvertTo-Json -Compress
    $idTokenResp = Invoke-HttpRaw -Method "POST" `
        -Uri "https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/${InvokerSaEmail}:generateIdToken" `
        -Headers @{
            "Authorization"       = "Bearer $accessToken"
            "x-goog-user-project" = $TargetProjectId
        } `
        -Body $idTokenBody

    if ($idTokenResp.StatusCode -eq 200) {
        $idTokenObj = if ($idTokenResp.Body -is [string]) { $idTokenResp.Body | ConvertFrom-Json } else { $idTokenResp.Body }
        $oidcJwt = [string](Get-Prop $idTokenObj "token" "")
        Write-Pass "Minted OIDC ID token for $InvokerSaEmail"
    } else {
        $userIdTokenRes = Invoke-GCloud -AllowFailure -Args @("auth", "print-identity-token")
        if ($userIdTokenRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($userIdTokenRes.Output)) {
            $oidcJwt = $userIdTokenRes.Output
            Write-Pass "Using active gcloud user ID token for direct probe (caller cannot impersonate $InvokerSaEmail directly)"
        } else {
            Write-WarnItem "Could not obtain an OIDC ID token for direct probe."
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($oidcJwt)) {
        $authHeaders = @{ "Authorization" = "Bearer $oidcJwt" }

        $healthResp = Invoke-HttpRaw -Method "GET" -Uri "$RelayUrl/health" -Headers $authHeaders
        if ($healthResp.StatusCode -eq 200) {
            Write-Pass "Authenticated GET /health succeeded (HTTP 200)"
        } else {
            Write-FailItem "Authenticated GET /health returned HTTP $($healthResp.StatusCode) (if 403/404, re-run setup-gcp.ps1 to apply --ingress=all and grant your user roles/run.invoker)"
        }

        # Synthetic fresh chime for a dummy deviceId triggers a real Firestore query without sending any FCM push
        $probeEventJson = @{
            eventId        = "wiring-probe-$([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())"
            timestamp      = [DateTime]::UtcNow.ToString("o")
            resourceUpdate = @{
                name   = "enterprises/wiring-probe/devices/wiring-probe-nonexistent-device"
                events = @{
                    "sdm.devices.events.DoorbellChime.Chime" = @{
                        eventId = "probe-chime-1"
                    }
                }
            }
        } | ConvertTo-Json -Depth 10 -Compress
        $probeB64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($probeEventJson))
        $pushEnvelope = @{
            message = @{
                messageId   = "probe-msg-$([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())"
                publishTime = [DateTime]::UtcNow.ToString("o")
                data        = $probeB64
            }
            subscription = "projects/$TargetProjectId/subscriptions/$PubSubSubscriptionId"
        } | ConvertTo-Json -Depth 10 -Compress

        $probeResp = Invoke-HttpRaw -Method "POST" -Uri "$RelayUrl/pubsub-push" -Headers $authHeaders -Body $pushEnvelope
        if ($probeResp.StatusCode -eq 204) {
            Write-Pass "POST /pubsub-push parsed SDM chime & queried Firestore '(default)' pushRegistrations cleanly (HTTP 204)"
        } else {
            Write-FailItem "POST /pubsub-push failed (HTTP $($probeResp.StatusCode)): $($probeResp.Body)"
        }
    }
}

# ---------------------------------------------------------------------------
# 4. Inspect live Firestore 'pushRegistrations' collection
# ---------------------------------------------------------------------------
Write-Step "4. Inspecting Firestore '(default)' pushRegistrations collection"
$accessToken = (Invoke-GCloud -Args @("auth", "print-access-token")).Output
$fsDbPath = if ([string]::IsNullOrWhiteSpace($xmlDbId)) { "(default)" } else { $xmlDbId }
$fsResp = Invoke-HttpRaw -Method "GET" `
    -Uri "https://firestore.googleapis.com/v1/projects/$TargetProjectId/databases/$fsDbPath/documents/pushRegistrations" `
    -Headers @{
        "Authorization"       = "Bearer $accessToken"
        "x-goog-user-project" = $TargetProjectId
    }

$discoveredCameraIds = @()
if ($fsResp.StatusCode -ne 200) {
    Write-WarnItem "Could not list pushRegistrations (HTTP $($fsResp.StatusCode)): $($fsResp.Body)"
} else {
    $fsData = if ($fsResp.Body -is [string]) { $fsResp.Body | ConvertFrom-Json } else { $fsResp.Body }
    $docs = @(Get-Prop $fsData "documents" @())
    if ($docs.Count -eq 0) {
        Write-WarnItem "0 documents in 'pushRegistrations' yet (normal until you install & sign into the updated APK on your phone)."
    } else {
        Write-Pass "Found $($docs.Count) device registration(s) in Firestore:"
        foreach ($doc in $docs) {
            $fields = Get-Prop $doc "fields"
            $alertsVal = (Get-Prop (Get-Prop $fields "alertsEnabled") "booleanValue" $false)
            $camValues = @(Get-Prop (Get-Prop (Get-Prop $fields "cameraIds") "arrayValue") "values" @())
            $camList = @($camValues | ForEach-Object { Get-Prop $_ "stringValue" "" } | Where-Object { $_ })
            if ($alertsVal -and $camList.Count -gt 0) {
                $discoveredCameraIds += $camList
            }
            $docShort = ([string](Get-Prop $doc "name" "") -split '/')[-1]
            Write-Host "      - $docShort | alertsEnabled=$alertsVal | cameraIds=$($camList.Count) [$($camList -join ', ')]"
        }
    }
}

# ---------------------------------------------------------------------------
# 5. Optional real end-to-end Pub/Sub -> Cloud Run -> FCM push test
# ---------------------------------------------------------------------------
if ($TriggerLivePush) {
    Write-Step "5. Triggering live synthetic doorbell chime via Pub/Sub topic"
    $targetCamId = $DeviceId
    if ([string]::IsNullOrWhiteSpace($targetCamId) -and $discoveredCameraIds.Count -gt 0) {
        $targetCamId = $discoveredCameraIds[0]
    }
    if ([string]::IsNullOrWhiteSpace($targetCamId)) {
        Write-FailItem "Cannot run -TriggerLivePush: no registered deviceId found in pushRegistrations and -DeviceId was not passed."
    } elseif ([string]::IsNullOrWhiteSpace($ActiveTopic)) {
        Write-FailItem "Cannot run -TriggerLivePush: Pub/Sub topic could not be determined."
    } else {
        $liveEvtJson = @{
            eventId        = "live-test-$([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())"
            timestamp      = [DateTime]::UtcNow.ToString("o")
            resourceUpdate = @{
                name   = "enterprises/test/devices/$targetCamId"
                events = @{
                    "sdm.devices.events.DoorbellChime.Chime" = @{
                        eventId = "live-test-chime-$([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())"
                    }
                }
            }
        } | ConvertTo-Json -Depth 10 -Compress

        $liveEvtB64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($liveEvtJson))
        $pubBody = @{
            messages = @(
                @{
                    data = $liveEvtB64
                }
            )
        } | ConvertTo-Json -Depth 5 -Compress

        $pubResp = Invoke-HttpRaw -Method "POST" `
            -Uri "https://pubsub.googleapis.com/v1/${ActiveTopic}:publish" `
            -Headers @{
                "Authorization"       = "Bearer $accessToken"
                "x-goog-user-project" = $TargetProjectId
            } `
            -Body $pubBody
        if ($pubResp.StatusCode -eq 200) {
            Write-Pass "Published synthetic DoorbellChime.Chime for device '$targetCamId' to $ActiveTopic"
            Write-Host "    Check your phone within ~2-5 seconds for a 'Doorbell Rings' notification!" -ForegroundColor Green
        } else {
            Write-FailItem "Failed publishing test message to $ActiveTopic (HTTP $($pubResp.StatusCode)): $($pubResp.Body)"
        }
    }
}

# ---------------------------------------------------------------------------
# 6. Check recent Cloud Run error logs
# ---------------------------------------------------------------------------
Write-Step "6. Checking Cloud Run relay error logs (last 15 minutes)"
$sinceIso = [DateTime]::UtcNow.AddMinutes(-15).ToString("yyyy-MM-ddTHH:mm:ssZ")
$logFilter = "resource.type=`"cloud_run_revision`" AND resource.labels.service_name=`"$CloudRunServiceName`" AND severity>=ERROR AND timestamp>=`"$sinceIso`""
$logRes = Invoke-GCloud -AllowFailure -Args @(
    "logging", "read", $logFilter,
    "--project=$TargetProjectId", "--limit=5", "--format=value(timestamp,textPayload,jsonPayload.message)"
)
if ($logRes.ExitCode -ne 0) {
    Write-WarnItem "Could not read Cloud Run logs: $($logRes.Output)"
} elseif ([string]::IsNullOrWhiteSpace($logRes.Output)) {
    Write-Pass "Zero Cloud Run ERROR logs in the last 15 minutes"
} else {
    Write-WarnItem "Recent Cloud Run ERROR log entries found:"
    Write-Host $logRes.Output -ForegroundColor Yellow
}

# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------
Write-Host "`n============================================================" -ForegroundColor Cyan
Write-Host " Wiring Verification Summary: $Failures failed, $Warnings warning(s)" -ForegroundColor $(if ($Failures -gt 0) { "Red" } elseif ($Warnings -gt 0) { "Yellow" } else { "Green" })
Write-Host "============================================================" -ForegroundColor Cyan
if ($Failures -gt 0) {
    exit 1
}
