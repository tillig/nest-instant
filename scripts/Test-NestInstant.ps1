#Requires -Version 7.2
<#
.SYNOPSIS
    Validates NestInstant's local build configuration, cloud resources, push path, and GitHub secrets without changing anything.
.DESCRIPTION
    Each check reports Pass, Warn, or Fail, and the script exits 1 when any check fails. Deploy-NestInstant.ps1 runs the Local and Cloud checks after every deployment.

    The Push check replays a synthetic doorbell chime: first straight to the relay, which proves the relay can read Firestore, then through the Pub/Sub topic when -SendTestChime is set, which sends a real notification to every phone registered for that doorbell.
.PARAMETER ProjectId
    The Google Cloud project. Defaults to the project in app/google-services.json.
.PARAMETER SdmProjectId
    The Device Access project ID. Defaults to NEST_SDM_PROJECT_ID in .env.
.PARAMETER Region
    The Cloud Run region.
.PARAMETER FirestoreDatabaseId
    The Firestore database for push registrations.
.PARAMETER Check
    Which groups of checks to run: Local, Cloud, Push, GitHub. Defaults to all.
.PARAMETER Repository
    The GitHub repository as owner/name. Defaults to the origin remote.
.PARAMETER SendTestChime
    Publish a synthetic chime to the Pub/Sub topic so registered phones show a real doorbell notification.
.PARAMETER DeviceId
    The doorbell to use for -SendTestChime. Defaults to the first registered doorbell.
.PARAMETER LogMinutes
    How far back to look in the relay logs.
.EXAMPLE
    ./scripts/Test-NestInstant.ps1

    Runs every check.
.EXAMPLE
    ./scripts/Test-NestInstant.ps1 -Check Push -SendTestChime

    Sends a test doorbell notification to registered phones and shows what the relay logged.
#>
[CmdletBinding()]
param(
    [string]$ProjectId,

    [string]$SdmProjectId,

    [string]$Region = 'us-central1',

    [string]$FirestoreDatabaseId = '(default)',

    [ValidateSet('Local', 'Cloud', 'Push', 'GitHub')]
    [string[]]$Check = @('Local', 'Cloud', 'Push', 'GitHub'),

    [string]$Repository,

    [switch]$SendTestChime,

    [string]$DeviceId,

    [int]$LogMinutes = 60
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
Import-Module -Name (Join-Path -Path $PSScriptRoot -ChildPath 'NestInstant.psm1') -Force

$config = Resolve-NestInstantConfiguration -ProjectId $ProjectId -SdmProjectId $SdmProjectId -Region $Region -FirestoreDatabaseId $FirestoreDatabaseId
$project = $config.ProjectId
$results = [System.Collections.Generic.List[object]]::new()

function Add-Check {
    param([string]$Resource, [ValidateSet('Pass', 'Warn', 'Fail')][string]$Status, [string]$Detail = '')
    $record = Write-NestInstantResult -Resource $Resource -Status $Status -Detail $Detail
    $results.Add($record)
    $record
}

$relaySa = "$($config.RelayServiceAccount)@$project.iam.gserviceaccount.com"
$invokerSa = "$($config.InvokerServiceAccount)@$project.iam.gserviceaccount.com"

# --- Local -------------------------------------------------------------------------------------

$googleServices = $null
$androidClients = @()
$dotEnv = Read-DotEnv -Path $config.Paths.DotEnv
if ('Local' -in $Check) {
    if (-not (Test-Path -LiteralPath $config.Paths.GoogleServices)) {
        Add-Check -Resource 'app/google-services.json' -Status 'Fail' -Detail 'Missing. Run Deploy-NestInstant.ps1.'
    }
    else {
        $googleServices = Get-Content -LiteralPath $config.Paths.GoogleServices -Raw | ConvertFrom-Json
        $fileProject = $googleServices.project_info.project_id
        if ($fileProject -eq $project) {
            Add-Check -Resource 'app/google-services.json project' -Status 'Pass' -Detail $project
        }
        else {
            Add-Check -Resource 'app/google-services.json project' -Status 'Fail' -Detail "Is '$fileProject', expected '$project'."
        }
        $androidClients = @(Get-AndroidOAuthClient -GoogleServices $googleServices -PackageName $config.PackageName)
        if ($androidClients.Count -gt 0) {
            Add-Check -Resource 'Android OAuth clients' -Status 'Pass' -Detail (($androidClients | ForEach-Object { "$($_.ClientId) (sha1 $($_.CertificateHash))" }) -join '; ')
        }
        else {
            Add-Check -Resource 'Android OAuth clients' -Status 'Fail' -Detail "None for $($config.PackageName). Register the signing certificate with Deploy-NestInstant.ps1 -KeystorePassword."
        }
    }

    $sdmId = Get-PropertyValue -InputObject $dotEnv -Name 'NEST_SDM_PROJECT_ID' -Default ''
    $clientId = Get-PropertyValue -InputObject $dotEnv -Name 'NEST_OAUTH_CLIENT_ID' -Default ''
    if ($sdmId -and $sdmId -ne 'YOUR_DEVICE_ACCESS_PROJECT_ID') {
        Add-Check -Resource '.env NEST_SDM_PROJECT_ID' -Status 'Pass' -Detail $sdmId
    }
    else {
        Add-Check -Resource '.env NEST_SDM_PROJECT_ID' -Status 'Fail' -Detail 'Not set.'
    }
    if (-not $clientId -or $clientId -eq 'YOUR_GOOGLE_OAUTH_CLIENT_ID') {
        Add-Check -Resource '.env NEST_OAUTH_CLIENT_ID' -Status 'Fail' -Detail 'Not set.'
    }
    elseif ($androidClients.Count -gt 0 -and $clientId -notin $androidClients.ClientId) {
        # Firebase sign-in rejects ID tokens from a client in another project.
        Add-Check -Resource '.env NEST_OAUTH_CLIENT_ID' -Status 'Fail' -Detail "$clientId is not an Android client in google-services.json."
    }
    else {
        Add-Check -Resource '.env NEST_OAUTH_CLIENT_ID' -Status 'Pass' -Detail $clientId
    }

    $xml = Get-Content -LiteralPath $config.Paths.FirebaseConfig -Raw
    $appDatabase = [regex]::Match($xml, 'name="firestore_database_id"[^>]*>([^<]+)<').Groups[1].Value
    if ($appDatabase -eq $config.FirestoreDatabaseId) {
        Add-Check -Resource 'App Firestore database' -Status 'Pass' -Detail $appDatabase
    }
    else {
        Add-Check -Resource 'App Firestore database' -Status 'Fail' -Detail "App uses '$appDatabase', expected '$($config.FirestoreDatabaseId)'."
    }
}

# --- Cloud -------------------------------------------------------------------------------------

$relayUrl = ''
$topic = ''
if ($Check | Where-Object { $_ -in 'Cloud', 'Push' }) {
    if ([string]::IsNullOrWhiteSpace($project)) {
        throw 'Pass -ProjectId. There is no app/google-services.json to read it from.'
    }
    $projectInfo = Invoke-GCloud -Json -AllowFailure -ArgumentList @('projects', 'describe', $project)
    if ($null -eq $projectInfo) {
        throw "Cannot read project '$project' as the active gcloud account."
    }
    $projectNumber = [string]$projectInfo.projectNumber

    $service = Invoke-GCloud -Json -AllowFailure -ArgumentList @('run', 'services', 'describe', $config.ServiceName, "--project=$project", "--region=$($config.Region)")
    $relayUrl = [string](Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $service -Name 'status') -Name 'url' -Default '')
    $subscription = Invoke-GCloud -Json -AllowFailure -ArgumentList @('pubsub', 'subscriptions', 'describe', $config.SubscriptionName, "--project=$project")
    $topic = [string](Get-PropertyValue -InputObject $subscription -Name 'topic' -Default '')
}

if ('Cloud' -in $Check) {
    $enabled = @((Invoke-GCloud -ArgumentList @('services', 'list', '--enabled', "--project=$project", '--format=value(config.name)')).Output -split "`n" | ForEach-Object { $_.Trim() })
    $missingApi = @($config.RequiredApi | Where-Object { $_ -notin $enabled })
    if ($missingApi.Count -eq 0) { Add-Check -Resource 'APIs' -Status 'Pass' } else { Add-Check -Resource 'APIs' -Status 'Fail' -Detail "Disabled: $($missingApi -join ', ')" }

    $provider = Invoke-GcpRest -Method Get -Uri "https://identitytoolkit.googleapis.com/admin/v2/projects/$project/defaultSupportedIdpConfigs/google.com" -ProjectId $project
    if ($provider.IsSuccess -and (Get-PropertyValue -InputObject $provider.Data -Name 'enabled' -Default $false)) {
        Add-Check -Resource 'Firebase Auth Google provider' -Status 'Pass'
    }
    else {
        Add-Check -Resource 'Firebase Auth Google provider' -Status 'Fail' -Detail 'Not enabled, so phones cannot register for push.'
    }

    $apps = Invoke-GcpRest -Method Get -Uri "https://firebase.googleapis.com/v1beta1/projects/$project/androidApps?showDeleted=false" -ProjectId $project
    $androidApp = @(Get-PropertyValue -InputObject $apps.Data -Name 'apps' -Default @()) | Where-Object { $_.packageName -eq $config.PackageName } | Select-Object -First 1
    if ($null -eq $androidApp) {
        Add-Check -Resource 'Firebase Android app' -Status 'Fail' -Detail "No app for $($config.PackageName)."
    }
    else {
        $shas = Invoke-GcpRest -Method Get -Uri "https://firebase.googleapis.com/v1beta1/$($androidApp.name)/sha" -ProjectId $project
        $count = @(Get-PropertyValue -InputObject $shas.Data -Name 'certificates' -Default @()).Count
        if ($count -gt 0) { Add-Check -Resource 'Firebase Android app' -Status 'Pass' -Detail "$count signing certificate(s)" } else { Add-Check -Resource 'Firebase Android app' -Status 'Fail' -Detail 'No signing certificates registered.' }
    }

    $database = Invoke-GCloud -Json -AllowFailure -ArgumentList @('firestore', 'databases', 'describe', "--database=$($config.FirestoreDatabaseId)", "--project=$project")
    if ($null -ne $database) { Add-Check -Resource 'Firestore database' -Status 'Pass' -Detail $config.FirestoreDatabaseId } else { Add-Check -Resource 'Firestore database' -Status 'Fail' -Detail "'$($config.FirestoreDatabaseId)' does not exist." }

    $releaseName = if ($config.FirestoreDatabaseId -eq '(default)') { 'cloud.firestore' } else { "cloud.firestore/$($config.FirestoreDatabaseId)" }
    $release = Invoke-GcpRest -Method Get -Uri "https://firebaserules.googleapis.com/v1/projects/$project/releases/$releaseName" -ProjectId $project
    if ($release.IsSuccess) {
        $ruleset = Invoke-GcpRest -Method Get -Uri "https://firebaserules.googleapis.com/v1/$($release.Data.rulesetName)" -ProjectId $project
        $deployed = ([string]($ruleset.Data.source.files | Select-Object -First 1).content).Replace("`r`n", "`n").Trim()
        $local = (Get-Content -LiteralPath $config.Paths.FirestoreRules -Raw).Replace("`r`n", "`n").Trim()
        if ($deployed -eq $local) { Add-Check -Resource 'Firestore rules' -Status 'Pass' } else { Add-Check -Resource 'Firestore rules' -Status 'Fail' -Detail 'Deployed rules differ from firestore.rules.' }
    }
    else {
        Add-Check -Resource 'Firestore rules' -Status 'Fail' -Detail 'No rules released.'
    }

    $policy = Invoke-GCloud -Json -ArgumentList @('projects', 'get-iam-policy', $project)
    foreach ($role in $config.RelayProjectRole) {
        $has = @($policy.bindings) | Where-Object { $_.role -eq $role -and "serviceAccount:$relaySa" -in @($_.members) }
        if ($has) { Add-Check -Resource "Relay role $role" -Status 'Pass' } else { Add-Check -Resource "Relay role $role" -Status 'Fail' -Detail "Missing on $relaySa." }
    }

    $invokerPolicy = Invoke-GCloud -Json -AllowFailure -ArgumentList @('iam', 'service-accounts', 'get-iam-policy', $invokerSa, "--project=$project")
    $agent = "serviceAccount:service-$projectNumber@gcp-sa-pubsub.iam.gserviceaccount.com"
    $hasTokenCreator = @(Get-PropertyValue -InputObject $invokerPolicy -Name 'bindings' -Default @()) | Where-Object { $_.role -eq 'roles/iam.serviceAccountTokenCreator' -and $agent -in @($_.members) }
    if ($hasTokenCreator) { Add-Check -Resource 'Pub/Sub may sign as invoker' -Status 'Pass' } else { Add-Check -Resource 'Pub/Sub may sign as invoker' -Status 'Fail' -Detail "$agent lacks Token Creator on $invokerSa." }

    if ($null -eq $service) {
        Add-Check -Resource 'Cloud Run relay' -Status 'Fail' -Detail "$($config.ServiceName) not found in $($config.Region)."
    }
    else {
        $container = @($service.spec.template.spec.containers)[0]
        $envMap = @{}
        foreach ($variable in @(Get-PropertyValue -InputObject $container -Name 'env' -Default @())) { $envMap[$variable.name] = Get-PropertyValue -InputObject $variable -Name 'value' }
        if ($envMap['FIRESTORE_DATABASE_ID'] -eq $config.FirestoreDatabaseId -and $envMap['FIREBASE_PROJECT_ID'] -eq $project) {
            Add-Check -Resource 'Relay configuration' -Status 'Pass' -Detail "$project/$($config.FirestoreDatabaseId)"
        }
        else {
            Add-Check -Resource 'Relay configuration' -Status 'Fail' -Detail "Relay reads $($envMap['FIREBASE_PROJECT_ID'])/$($envMap['FIRESTORE_DATABASE_ID']), app writes $project/$($config.FirestoreDatabaseId)."
        }
        $deployedHash = Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $service.metadata -Name 'labels') -Name 'source-hash'
        if ($deployedHash -eq (Get-RelaySourceHash -Path $config.Paths.Relay)) { Add-Check -Resource 'Relay source' -Status 'Pass' -Detail 'Matches backend/relay' } else { Add-Check -Resource 'Relay source' -Status 'Warn' -Detail 'Deployed relay differs from backend/relay. Run Deploy-NestInstant.ps1.' }

        $runPolicy = Invoke-GCloud -Json -ArgumentList @('run', 'services', 'get-iam-policy', $config.ServiceName, "--project=$project", "--region=$($config.Region)")
        $invokers = @(@(Get-PropertyValue -InputObject $runPolicy -Name 'bindings' -Default @()) | Where-Object { $_.role -eq 'roles/run.invoker' } | ForEach-Object { $_.members })
        if ("serviceAccount:$invokerSa" -in $invokers) { Add-Check -Resource 'Pub/Sub may call relay' -Status 'Pass' } else { Add-Check -Resource 'Pub/Sub may call relay' -Status 'Fail' -Detail "$invokerSa lacks run.invoker." }
        if ($invokers | Where-Object { $_ -in 'allUsers', 'allAuthenticatedUsers' }) { Add-Check -Resource 'Relay is private' -Status 'Fail' -Detail 'Anyone can call the relay.' } else { Add-Check -Resource 'Relay is private' -Status 'Pass' }
    }

    if ($null -eq $subscription) {
        Add-Check -Resource 'Pub/Sub subscription' -Status 'Fail' -Detail "$($config.SubscriptionName) not found."
    }
    else {
        $push = Get-PropertyValue -InputObject $subscription -Name 'pushConfig'
        $oidc = Get-PropertyValue -InputObject $push -Name 'oidcToken'
        $problems = @()
        if ((Get-PropertyValue -InputObject $push -Name 'pushEndpoint') -ne "$relayUrl/pubsub-push") { $problems += 'endpoint' }
        if ((Get-PropertyValue -InputObject $oidc -Name 'serviceAccountEmail') -ne $invokerSa) { $problems += 'OIDC account' }
        if ((Get-PropertyValue -InputObject $oidc -Name 'audience') -ne $relayUrl) { $problems += 'OIDC audience' }
        if ($problems) { Add-Check -Resource 'Pub/Sub subscription' -Status 'Fail' -Detail "Wrong $($problems -join ', '). Run Deploy-NestInstant.ps1." } else { Add-Check -Resource 'Pub/Sub subscription' -Status 'Pass' -Detail $topic }

        $allSubscriptions = @(Invoke-GCloud -Json -ArgumentList @('pubsub', 'subscriptions', 'list', "--project=$project"))
        $duplicates = @(Get-DuplicateRelaySubscription -Subscription $allSubscriptions -Topic $topic -ServiceName $config.ServiceName -KeepName $config.SubscriptionName)
        if ($duplicates.Count -gt 0) {
            Add-Check -Resource 'Duplicate subscriptions' -Status 'Fail' -Detail "$(($duplicates | ForEach-Object { $_.name.Split('/')[-1] }) -join ', ') also push $topic to the relay, so every ring is sent twice. Run Deploy-NestInstant.ps1."
        }
        else {
            Add-Check -Resource 'Duplicate subscriptions' -Status 'Pass'
        }

        $expected = "projects/sdm-prod/topics/enterprise-$($config.SdmProjectId)"
        if ($topic -ne $expected -and $topic -notlike "projects/$project/topics/*") {
            Add-Check -Resource 'Device Access topic' -Status 'Warn' -Detail "Subscribed to $topic; the Device Access managed topic would be $expected. Confirm it matches the Device Access Console."
        }
    }
}

# --- Push --------------------------------------------------------------------------------------

if ('Push' -in $Check) {
    $documents = Invoke-GcpRest -Method Get -Uri "https://firestore.googleapis.com/v1/projects/$project/databases/$($config.FirestoreDatabaseId)/documents/pushRegistrations?pageSize=100" -ProjectId $project
    $registered = @()
    if (-not $documents.IsSuccess) {
        Add-Check -Resource 'Phone registrations' -Status 'Fail' -Detail "Cannot read pushRegistrations (HTTP $($documents.StatusCode))."
    }
    else {
        foreach ($document in @(Get-PropertyValue -InputObject $documents.Data -Name 'documents' -Default @())) {
            $fields = $document.fields
            $enabled = [bool](Get-PropertyValue -InputObject $fields.alertsEnabled -Name 'booleanValue' -Default $false)
            $ids = @(Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $fields.cameraIds -Name 'arrayValue') -Name 'values' -Default @()) | ForEach-Object { $_.stringValue }
            $registered += [pscustomobject]@{ Enabled = $enabled; CameraIds = @($ids); Updated = $document.updateTime }
        }
        $active = @($registered | Where-Object { $_.Enabled -and $_.CameraIds.Count -gt 0 })
        if ($active.Count -gt 0) {
            Add-Check -Resource 'Phone registrations' -Status 'Pass' -Detail "$($active.Count) phone(s) with alerts on; last update $(($registered.Updated | Sort-Object)[-1])"
        }
        else {
            # Usually the phone never finished Firebase sign-in, so the app shows the reason in Settings.
            Add-Check -Resource 'Phone registrations' -Status 'Fail' -Detail "$($registered.Count) registration(s), none with alerts on and cameras. Open Settings in the app to see why it has not registered."
        }
    }

    if ($relayUrl) {
        $identity = Invoke-GCloud -AllowFailure -ArgumentList @('auth', 'print-identity-token')
        if ($identity.ExitCode -ne 0) {
            Add-Check -Resource 'Relay probe' -Status 'Warn' -Detail "No identity token for the active account: $($identity.Error)"
        }
        else {
            $probe = @{
                timestamp      = [DateTime]::UtcNow.ToString('o')
                resourceUpdate = @{
                    name   = 'enterprises/probe/devices/probe-device-without-registrations'
                    events = @{ 'sdm.devices.events.DoorbellChime.Chime' = @{ eventId = 'probe' } }
                }
            } | ConvertTo-Json -Depth 10 -Compress
            $body = @{ message = @{ data = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($probe)); messageId = "probe-$([guid]::NewGuid())" } } | ConvertTo-Json -Depth 5 -Compress
            $response = Invoke-WebRequest -Method Post -Uri "$relayUrl/pubsub-push" -Body $body -ContentType 'application/json' -Headers @{ Authorization = "Bearer $($identity.Output)" } -SkipHttpErrorCheck
            if ($response.StatusCode -eq 204) {
                Add-Check -Resource 'Relay probe' -Status 'Pass' -Detail 'Relay accepted a chime and queried Firestore.'
            }
            else {
                Add-Check -Resource 'Relay probe' -Status 'Fail' -Detail "HTTP $($response.StatusCode): $($response.Content)"
            }
        }
    }

    if ($SendTestChime) {
        $target = if ($DeviceId) { $DeviceId } else { @($registered | Where-Object Enabled | ForEach-Object CameraIds) | Select-Object -First 1 }
        if (-not $target -or -not $topic) {
            Add-Check -Resource 'Test chime' -Status 'Fail' -Detail 'Needs a registered doorbell (or -DeviceId) and a subscription topic.'
        }
        else {
            $chime = @{
                eventId        = "test-$([guid]::NewGuid())"
                timestamp      = [DateTime]::UtcNow.ToString('o')
                resourceUpdate = @{
                    name   = "enterprises/$($config.SdmProjectId)/devices/$target"
                    events = @{ 'sdm.devices.events.DoorbellChime.Chime' = @{ eventId = "test-$([guid]::NewGuid())" } }
                }
            } | ConvertTo-Json -Depth 10 -Compress
            # Publishing to the Device Access managed topic is not allowed, so send straight to the relay instead.
            if ($topic -like 'projects/sdm-prod/*') {
                $identity = Invoke-GCloud -ArgumentList @('auth', 'print-identity-token')
                $body = @{ message = @{ data = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($chime)); messageId = "test-$([guid]::NewGuid())" } } | ConvertTo-Json -Depth 5 -Compress
                $response = Invoke-WebRequest -Method Post -Uri "$relayUrl/pubsub-push" -Body $body -ContentType 'application/json' -Headers @{ Authorization = "Bearer $($identity.Output)" } -SkipHttpErrorCheck
                $sent = $response.StatusCode -eq 204
            }
            else {
                $publish = Invoke-GcpRest -Method Post -Uri "https://pubsub.googleapis.com/v1/${topic}:publish" -ProjectId $project -Body @{ messages = @(@{ data = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($chime)) }) }
                $sent = $publish.IsSuccess
            }
            if ($sent) { Add-Check -Resource 'Test chime' -Status 'Pass' -Detail "Sent for $target. A notification should appear on registered phones within seconds." } else { Add-Check -Resource 'Test chime' -Status 'Fail' -Detail 'Could not send the test chime.' }
            Start-Sleep -Seconds 8
        }
    }

    $since = [DateTime]::UtcNow.AddMinutes(-$LogMinutes).ToString('yyyy-MM-ddTHH:mm:ssZ')
    $filter = "resource.type=`"cloud_run_revision`" AND resource.labels.service_name=`"$($config.ServiceName)`" AND timestamp>=`"$since`" AND (jsonPayload.message:`"Chime`" OR severity>=WARNING)"
    $logs = Invoke-GCloud -Json -AllowFailure -ArgumentList @('logging', 'read', $filter, "--project=$project", '--limit=20')
    $entries = @($logs | Where-Object { $_ })
    if ($entries.Count -eq 0) {
        Add-Check -Resource 'Relay activity' -Status 'Warn' -Detail "No chimes reached the relay in the last $LogMinutes minutes. If the doorbell rang, Device Access is not publishing to $topic."
    }
    else {
        foreach ($entry in $entries) {
            $payload = Get-PropertyValue -InputObject $entry -Name 'jsonPayload'
            $message = if ($payload) {
                $text = "$(Get-PropertyValue -InputObject $payload -Name 'message') $(Get-PropertyValue -InputObject $payload -Name 'deviceId')"
                $age = Get-PropertyValue -InputObject $payload -Name 'receivedAgeMs'
                if ($null -ne $age) {
                    $text += " (arrived $age ms after the ring, sent to $(Get-PropertyValue -InputObject $payload -Name 'tokens') phone(s) in $(Get-PropertyValue -InputObject $payload -Name 'handledMs') ms)"
                }
                $text
            }
            else {
                Get-PropertyValue -InputObject $entry -Name 'textPayload'
            }
            [pscustomobject]@{ Time = $entry.timestamp; Severity = $entry.severity; Message = $message }
        }
        $failures = @($entries | Where-Object { $_.severity -in 'ERROR', 'CRITICAL' })
        if ($failures.Count -gt 0) { Add-Check -Resource 'Relay activity' -Status 'Fail' -Detail "$($failures.Count) error(s) in the last $LogMinutes minutes." } else { Add-Check -Resource 'Relay activity' -Status 'Pass' -Detail "$($entries.Count) event(s) in the last $LogMinutes minutes." }
    }
}

# --- GitHub ------------------------------------------------------------------------------------

if ('GitHub' -in $Check) {
    if (-not $Repository) {
        $Repository = Get-GitHubRepository -RepositoryRoot $config.Paths.Root
    }
    $fix = 'Run Set-NestInstantGitHubConfiguration.ps1.'

    $secrets = Invoke-NativeCommand -FilePath 'gh' -AllowFailure -ArgumentList @('secret', 'list', '--repo', $Repository, '--json', 'name')
    if ($secrets.ExitCode -ne 0) {
        Add-Check -Resource 'GitHub secrets' -Status 'Fail' -Detail "Cannot list secrets for ${Repository}: $($secrets.Error)"
    }
    else {
        $names = @(($secrets.Output | ConvertFrom-Json).name)
        $missing = @($config.RequiredGitHubSecret | Where-Object { $_ -notin $names })
        if ($missing.Count -eq 0) {
            Add-Check -Resource 'GitHub secrets' -Status 'Pass' -Detail 'Signing secrets are set. GitHub cannot return their values to check them.'
        }
        else {
            Add-Check -Resource 'GitHub secrets' -Status 'Fail' -Detail "Missing on ${Repository}: $($missing -join ', '). $fix"
        }
        $legacy = @($config.LegacyGitHubSecret | Where-Object { $_ -in $names })
        if ($legacy.Count -gt 0) {
            Add-Check -Resource 'Legacy GitHub secrets' -Status 'Warn' -Detail "$($legacy -join ', ') are now variables; the workflow ignores these secrets. $fix"
        }
    }

    $variables = Invoke-NativeCommand -FilePath 'gh' -AllowFailure -ArgumentList @('variable', 'list', '--repo', $Repository, '--json', 'name,value')
    if ($variables.ExitCode -ne 0) {
        Add-Check -Resource 'GitHub variables' -Status 'Fail' -Detail "Cannot list variables for ${Repository}: $($variables.Error)"
    }
    else {
        $remote = @{}
        foreach ($variable in @($variables.Output | ConvertFrom-Json)) {
            $remote[$variable.name] = ConvertTo-NormalizedText -Text $variable.value
        }
        $local = Get-NestInstantGitHubVariable -DotEnvPath $config.Paths.DotEnv -GoogleServicesPath $config.Paths.GoogleServices
        foreach ($name in $config.RequiredGitHubVariable) {
            if (-not $remote.ContainsKey($name)) {
                Add-Check -Resource "GitHub variable $name" -Status 'Fail' -Detail "Not set on $Repository. $fix"
            }
            elseif (-not $local.Contains($name)) {
                Add-Check -Resource "GitHub variable $name" -Status 'Warn' -Detail 'Set, but there is no local value to compare it with.'
            }
            elseif ($remote[$name] -ne $local[$name]) {
                # CI would build a release that does not match this project.
                Add-Check -Resource "GitHub variable $name" -Status 'Fail' -Detail "Differs from the local build configuration. $fix"
            }
            else {
                Add-Check -Resource "GitHub variable $name" -Status 'Pass' -Detail 'Matches the local build configuration'
            }
        }
    }

    try {
        $drift = Get-NestInstantGitHubDrift -Repository $Repository -Setting $config.GitHubRepositorySetting -Ruleset $config.GitHubMainRuleset
        if ($drift.DifferentSetting.Count -eq 0) {
            Add-Check -Resource 'GitHub merge settings' -Status 'Pass' -Detail 'Squash only; merged branches deleted'
        }
        else {
            Add-Check -Resource 'GitHub merge settings' -Status 'Fail' -Detail "Wrong $($drift.DifferentSetting -join ', '). $fix"
        }
        if ($drift.RulesetMatches) {
            Add-Check -Resource 'GitHub main protection' -Status 'Pass' -Detail 'Pull request and passing Test required'
        }
        elseif ($null -eq $drift.Ruleset) {
            Add-Check -Resource 'GitHub main protection' -Status 'Fail' -Detail "No '$($config.GitHubMainRuleset.name)' ruleset. $fix"
        }
        else {
            Add-Check -Resource 'GitHub main protection' -Status 'Fail' -Detail "'$($config.GitHubMainRuleset.name)' differs from the desired ruleset or is disabled. $fix"
        }
    }
    catch {
        Add-Check -Resource 'GitHub main protection' -Status 'Fail' -Detail "Cannot read settings for ${Repository}: $($_.Exception.Message)"
    }
}

$failed = @($results | Where-Object Status -eq 'Fail').Count
$warned = @($results | Where-Object Status -eq 'Warn').Count
Write-Information -MessageData "`n$failed failed, $warned warning(s), $(@($results | Where-Object Status -eq 'Pass').Count) passed." -InformationAction Continue
if ($failed -gt 0) {
    exit 1
}
