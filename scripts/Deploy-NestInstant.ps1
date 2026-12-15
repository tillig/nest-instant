#Requires -Version 7.2
<#
.SYNOPSIS
    Creates or updates every Google Cloud and Firebase resource NestInstant needs, then validates the result.
.DESCRIPTION
    Converges the project to the desired state: required APIs, Firebase, the Firestore database and rules, the Firebase Android app and its signing certificates, the push relay on Cloud Run, its service accounts and IAM, and the Pub/Sub push subscription from the Device Access topic. Each resource is reported as Created, Updated, or Unchanged, so a second run with no drift changes nothing.

    It also writes the local build configuration: app/google-services.json, the Firestore database ID resource, and NEST_SDM_PROJECT_ID and NEST_OAUTH_CLIENT_ID in .env.

    A few settings have no API and are listed at the end as manual steps. Run Test-NestInstant.ps1 at any time to validate without changing anything.
.PARAMETER ProjectId
    The Google Cloud project that holds Firebase, the relay, and the Pub/Sub subscription. Defaults to the project in app/google-services.json.
.PARAMETER SdmProjectId
    The Device Access project ID, a UUID from the Device Access Console. Defaults to NEST_SDM_PROJECT_ID in .env.
.PARAMETER PubSubTopic
    The Pub/Sub topic shown in the Device Access Console, as a full name or a topic in ProjectId. Defaults to the existing subscription's topic, then to the Device Access managed topic for SdmProjectId.
.PARAMETER Region
    The Cloud Run region.
.PARAMETER FirestoreDatabaseId
    The Firestore database for push registrations. Created if missing.
.PARAMETER KeystorePath
    The release keystore whose certificate signs the APK. Defaults to my-upload-key.jks in the repository root.
.PARAMETER KeystorePassword
    The release keystore password. Without it the release certificate is not registered, unless passed through CertificateSha1.
.PARAMETER KeyAlias
    The release key alias.
.PARAMETER CertificateSha1
    Additional signing certificate SHA-1 fingerprints to register on the Firebase Android app.
.PARAMETER RemoveFromProjectId
    A previous project to remove NestInstant's resources from: its Firebase Android app, Cloud Run relay, Pub/Sub subscription, relay IAM bindings, and the Firestore database named by RemoveFirestoreDatabaseId. The project itself is kept.
.PARAMETER RemoveFirestoreDatabaseId
    The Firestore database to delete from RemoveFromProjectId. Nothing is deleted when omitted.
.PARAMETER SkipValidation
    Skip running Test-NestInstant.ps1 at the end.
.EXAMPLE
    ./scripts/Deploy-NestInstant.ps1 -ProjectId my-nest-project -SdmProjectId 00000000-0000-0000-0000-000000000000 -KeystorePassword (Read-Host -AsSecureString)

    First run in a new project.
.EXAMPLE
    ./scripts/Deploy-NestInstant.ps1 -WhatIf

    Shows what would change in the project from app/google-services.json, without changing it.
#>
[CmdletBinding(SupportsShouldProcess)]
param(
    [string]$ProjectId,

    [string]$SdmProjectId,

    [string]$PubSubTopic,

    [string]$Region = 'us-central1',

    [string]$FirestoreDatabaseId = '(default)',

    [string]$KeystorePath,

    [securestring]$KeystorePassword,

    [string]$KeyAlias = 'upload',

    [string[]]$CertificateSha1 = @(),

    [string]$RemoveFromProjectId,

    [string]$RemoveFirestoreDatabaseId,

    [switch]$SkipValidation
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
Import-Module -Name (Join-Path -Path $PSScriptRoot -ChildPath 'NestInstant.psm1') -Force

$config = Resolve-NestInstantConfiguration -ProjectId $ProjectId -SdmProjectId $SdmProjectId -Region $Region -FirestoreDatabaseId $FirestoreDatabaseId
if ([string]::IsNullOrWhiteSpace($config.ProjectId)) {
    throw 'Pass -ProjectId. There is no app/google-services.json to read it from.'
}
if ([string]::IsNullOrWhiteSpace($config.SdmProjectId)) {
    throw 'Pass -SdmProjectId, the Device Access project ID from https://console.nest.google.com/device-access. There is no NEST_SDM_PROJECT_ID in .env to read it from.'
}
if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
    $KeystorePath = $config.Paths.Keystore
}

$project = $config.ProjectId
$firebaseApi = 'https://firebase.googleapis.com/v1beta1'
$manualSteps = [System.Collections.Generic.List[string]]::new()

function Get-ProjectIamMember {
    param([string]$TargetProject)
    $policy = Invoke-GCloud -Json -ArgumentList @('projects', 'get-iam-policy', $TargetProject)
    $members = @{}
    foreach ($binding in @(Get-PropertyValue -InputObject $policy -Name 'bindings' -Default @())) {
        if ($null -ne (Get-PropertyValue -InputObject $binding -Name 'condition')) {
            continue
        }
        $members[$binding.role] = @($binding.members)
    }
    return $members
}

function Get-ResourceIamBinding {
    # Group is the gcloud command group, such as 'run services'; Scope holds flags such as --region.
    param([string[]]$Group, [string]$Name, [string[]]$Scope)
    $policy = Invoke-GCloud -Json -ArgumentList (@($Group) + @('get-iam-policy', $Name) + @($Scope))
    return @(Get-PropertyValue -InputObject $policy -Name 'bindings' -Default @())
}

function Set-ResourceIamBinding {
    [CmdletBinding(SupportsShouldProcess)]
    param([string]$Label, [string[]]$Group, [string]$Name, [string[]]$Scope, [string]$Member, [string]$Role)
    $bound = Get-ResourceIamBinding -Group $Group -Name $Name -Scope $Scope |
        Where-Object { $_.role -eq $Role -and $Member -in @($_.members) }
    if ($bound) {
        return Write-NestInstantResult -Resource $Label -Status 'Unchanged'
    }
    if ($PSCmdlet.ShouldProcess($Name, "Grant $Role to $Member")) {
        $null = Invoke-GCloud -ArgumentList (@($Group) + @('add-iam-policy-binding', $Name, "--member=$Member", "--role=$Role") + @($Scope))
    }
    return Write-NestInstantResult -Resource $Label -Status 'Updated' -Detail "Granted $Role"
}

# --- Preflight ---------------------------------------------------------------------------------

$account = (Invoke-GCloud -ArgumentList @('config', 'get-value', 'account')).Output
if ([string]::IsNullOrWhiteSpace($account)) {
    throw "No active gcloud account. Run 'gcloud auth login' first."
}
$projectInfo = Invoke-GCloud -Json -AllowFailure -ArgumentList @('projects', 'describe', $project)
if ($null -eq $projectInfo) {
    throw "Project '$project' does not exist or $account cannot access it. Create it at https://console.cloud.google.com/projectcreate first."
}
$projectNumber = [string]$projectInfo.projectNumber
Write-Verbose "Deploying to $project (#$projectNumber) as $account."
$accountMember = if ($account -like '*.gserviceaccount.com') { "serviceAccount:$account" } else { "user:$account" }

# --- APIs --------------------------------------------------------------------------------------

$enabled = @((Invoke-GCloud -ArgumentList @('services', 'list', '--enabled', "--project=$project", '--format=value(config.name)')).Output -split "`n" |
        ForEach-Object { $_.Trim() } | Where-Object { $_ })
$missingApi = @($config.RequiredApi | Where-Object { $_ -notin $enabled })
if ($missingApi.Count -eq 0) {
    Write-NestInstantResult -Resource 'APIs' -Status 'Unchanged'
}
else {
    if ($PSCmdlet.ShouldProcess($project, "Enable $($missingApi -join ', ')")) {
        $null = Invoke-GCloud -ArgumentList (@('services', 'enable') + $missingApi + @("--project=$project"))
    }
    Write-NestInstantResult -Resource 'APIs' -Status 'Updated' -Detail "Enabled $($missingApi -join ', ')"
}

# --- Firebase ----------------------------------------------------------------------------------

$firebaseProject = Invoke-GcpRest -Method Get -Uri "$firebaseApi/projects/$project" -ProjectId $project
if ($firebaseProject.IsSuccess) {
    Write-NestInstantResult -Resource 'Firebase' -Status 'Unchanged'
}
else {
    if ($PSCmdlet.ShouldProcess($project, 'Add Firebase')) {
        $operation = Invoke-GcpRest -Method Post -Uri "$firebaseApi/projects/${project}:addFirebase" -ProjectId $project -Body @{}
        if (-not $operation.IsSuccess) {
            throw "Adding Firebase to $project failed (HTTP $($operation.StatusCode)): $($operation.Data | ConvertTo-Json -Compress -Depth 10)"
        }
        $null = Wait-GcpOperation -OperationUri "$firebaseApi/$($operation.Data.name)" -ProjectId $project
    }
    Write-NestInstantResult -Resource 'Firebase' -Status 'Created'
}

# --- Firestore database and rules -------------------------------------------------------------

$databaseId = $config.FirestoreDatabaseId
$database = Invoke-GCloud -Json -AllowFailure -ArgumentList @('firestore', 'databases', 'describe', "--database=$databaseId", "--project=$project")
if ($null -ne $database) {
    Write-NestInstantResult -Resource "Firestore database $databaseId" -Status 'Unchanged'
}
else {
    if ($PSCmdlet.ShouldProcess("$project/$databaseId", 'Create Firestore database')) {
        $null = Invoke-GCloud -ArgumentList @(
            'firestore', 'databases', 'create', "--database=$databaseId", "--project=$project",
            "--location=$($config.FirestoreLocation)", '--type=firestore-native'
        )
    }
    Write-NestInstantResult -Resource "Firestore database $databaseId" -Status 'Created'
}

$rulesApi = "https://firebaserules.googleapis.com/v1/projects/$project"
$releaseName = if ($databaseId -eq '(default)') { 'cloud.firestore' } else { "cloud.firestore/$databaseId" }
$localRules = (Get-Content -LiteralPath $config.Paths.FirestoreRules -Raw).Replace("`r`n", "`n").Trim()
$release = Invoke-GcpRest -Method Get -Uri "$rulesApi/releases/$releaseName" -ProjectId $project
$deployedRules = $null
if ($release.IsSuccess) {
    $ruleset = Invoke-GcpRest -Method Get -Uri "https://firebaserules.googleapis.com/v1/$($release.Data.rulesetName)" -ProjectId $project
    $deployedRules = ([string]($ruleset.Data.source.files | Select-Object -First 1).content).Replace("`r`n", "`n").Trim()
}
if ($deployedRules -eq $localRules) {
    Write-NestInstantResult -Resource 'Firestore rules' -Status 'Unchanged'
}
elseif (-not $PSCmdlet.ShouldProcess("$project/$databaseId", 'Deploy firestore.rules')) {
    Write-NestInstantResult -Resource 'Firestore rules' -Status 'Updated' -Detail 'WhatIf'
}
else {
    $newRuleset = Invoke-GcpRest -Method Post -Uri "$rulesApi/rulesets" -ProjectId $project -Body @{
        source = @{ files = @(@{ name = 'firestore.rules'; content = $localRules }) }
    }
    if (-not $newRuleset.IsSuccess) {
        throw "firestore.rules was rejected (HTTP $($newRuleset.StatusCode)): $($newRuleset.Data | ConvertTo-Json -Compress -Depth 10)"
    }
    $fullReleaseName = "projects/$project/releases/$releaseName"
    $releaseBody = @{ name = $fullReleaseName; rulesetName = $newRuleset.Data.name }
    $releaseResult = if ($release.IsSuccess) {
        Invoke-GcpRest -Method Patch -Uri "https://firebaserules.googleapis.com/v1/${fullReleaseName}" -ProjectId $project -Body @{ release = $releaseBody }
    }
    else {
        Invoke-GcpRest -Method Post -Uri "$rulesApi/releases" -ProjectId $project -Body $releaseBody
    }
    if (-not $releaseResult.IsSuccess) {
        throw "Releasing firestore.rules failed (HTTP $($releaseResult.StatusCode))."
    }
    Write-NestInstantResult -Resource 'Firestore rules' -Status $(if ($release.IsSuccess) { 'Updated' } else { 'Created' })
}

# --- Firebase Authentication -------------------------------------------------------------------

# Enabling the Google provider needs the web client secret, which no API returns.
$googleProvider = Invoke-GcpRest -Method Get -Uri "https://identitytoolkit.googleapis.com/admin/v2/projects/$project/defaultSupportedIdpConfigs/google.com" -ProjectId $project
if ($googleProvider.IsSuccess -and (Get-PropertyValue -InputObject $googleProvider.Data -Name 'enabled' -Default $false)) {
    Write-NestInstantResult -Resource 'Firebase Auth Google provider' -Status 'Unchanged'
}
else {
    $manualSteps.Add("Enable the Google sign-in provider at https://console.firebase.google.com/project/$project/authentication/providers, then run this script again.")
    Write-NestInstantResult -Resource 'Firebase Auth Google provider' -Status 'ManualStep' -Detail 'Not enabled'
}

# --- Firebase Android app and signing certificates --------------------------------------------

$apps = Invoke-GcpRest -Method Get -Uri "$firebaseApi/projects/$project/androidApps?showDeleted=false" -ProjectId $project
$androidApp = @(Get-PropertyValue -InputObject $apps.Data -Name 'apps' -Default @()) |
    Where-Object { $_.packageName -eq $config.PackageName } | Select-Object -First 1
if ($null -ne $androidApp) {
    Write-NestInstantResult -Resource "Firebase Android app $($config.PackageName)" -Status 'Unchanged'
}
elseif ($PSCmdlet.ShouldProcess($config.PackageName, 'Create Firebase Android app')) {
    $operation = Invoke-GcpRest -Method Post -Uri "$firebaseApi/projects/$project/androidApps" -ProjectId $project -Body @{
        packageName = $config.PackageName
        displayName = 'NestInstant'
    }
    if (-not $operation.IsSuccess) {
        throw "Creating the Firebase Android app failed (HTTP $($operation.StatusCode)): $($operation.Data | ConvertTo-Json -Compress -Depth 10)"
    }
    $androidApp = (Wait-GcpOperation -OperationUri "$firebaseApi/$($operation.Data.name)" -ProjectId $project).response
    Write-NestInstantResult -Resource "Firebase Android app $($config.PackageName)" -Status 'Created'
}

$releaseSha1 = $null
$desiredSha1 = [System.Collections.Generic.List[string]]::new()
foreach ($fingerprint in $CertificateSha1) {
    $desiredSha1.Add((ConvertTo-CertificateHash -Fingerprint $fingerprint))
}
if ($null -ne $KeystorePassword -and (Test-Path -LiteralPath $KeystorePath)) {
    $releaseSha1 = (Get-KeystoreFingerprint -Path $KeystorePath -Alias $KeyAlias -Password $KeystorePassword).Sha1
    $desiredSha1.Add($releaseSha1)
}
elseif ($CertificateSha1.Count -eq 0) {
    Write-Warning "Release signing certificate not checked. Pass -KeystorePassword (and -KeystorePath if the keystore is not at $($config.Paths.Keystore))."
}
# The AI Studio debug keystore uses the standard, public Android debug password.
if (Test-Path -LiteralPath $config.Paths.DebugKeystore) {
    $debugPassword = [securestring]::new()
    foreach ($character in 'android'.ToCharArray()) {
        $debugPassword.AppendChar($character)
    }
    $desiredSha1.Add((Get-KeystoreFingerprint -Path $config.Paths.DebugKeystore -Alias 'androiddebugkey' -Password $debugPassword).Sha1)
}

if ($null -ne $androidApp) {
    $certificates = Invoke-GcpRest -Method Get -Uri "$firebaseApi/$($androidApp.name)/sha" -ProjectId $project
    $registered = @(Get-PropertyValue -InputObject $certificates.Data -Name 'certificates' -Default @()) |
        ForEach-Object { ConvertTo-CertificateHash -Fingerprint $_.shaHash }
    foreach ($sha in ($desiredSha1 | Select-Object -Unique)) {
        if ($sha -in $registered) {
            Write-NestInstantResult -Resource "Signing certificate $sha" -Status 'Unchanged'
            continue
        }
        if ($PSCmdlet.ShouldProcess($sha, 'Register signing certificate on the Firebase Android app')) {
            $added = Invoke-GcpRest -Method Post -Uri "$firebaseApi/$($androidApp.name)/sha" -ProjectId $project -Body @{ shaHash = $sha; certType = 'SHA_1' }
            if (-not $added.IsSuccess) {
                # Usually a hand-made OAuth client already claims this package and certificate.
                $manualSteps.Add("Firebase could not register certificate $sha (HTTP $($added.StatusCode)). Delete any hand-made Android OAuth client for $($config.PackageName) at https://console.cloud.google.com/auth/clients?project=$project, then run this script again.")
                Write-NestInstantResult -Resource "Signing certificate $sha" -Status 'ManualStep' -Detail "HTTP $($added.StatusCode)"
                continue
            }
        }
        Write-NestInstantResult -Resource "Signing certificate $sha" -Status 'Created'
    }
}

# --- Local build configuration -----------------------------------------------------------------

$androidClient = $null
if ($null -ne $androidApp) {
    $configFile = Invoke-GcpRest -Method Get -Uri "$firebaseApi/$($androidApp.name)/config" -ProjectId $project
    $googleServicesJson = [System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String($configFile.Data.configFileContents))
    $changed = Set-FileContentIfChanged -Path $config.Paths.GoogleServices -Content $googleServicesJson
    Write-NestInstantResult -Resource 'app/google-services.json' -Status $(if ($changed) { 'Updated' } else { 'Unchanged' })

    # The Nest OAuth client is the Android client Firebase created for the release certificate.
    $clients = @(Get-AndroidOAuthClient -GoogleServices ($googleServicesJson | ConvertFrom-Json) -PackageName $config.PackageName)
    $androidClient = if ($releaseSha1) {
        $clients | Where-Object { $_.CertificateHash -eq $releaseSha1 } | Select-Object -First 1
    }
    else {
        $current = Get-PropertyValue -InputObject (Read-DotEnv -Path $config.Paths.DotEnv) -Name 'NEST_OAUTH_CLIENT_ID'
        $clients | Where-Object { $_.ClientId -eq $current } | Select-Object -First 1
    }
}

$xml = @"
<?xml version="1.0" encoding="utf-8" standalone="no"?>
<resources>
    <string name="firestore_database_id" translatable="false">$databaseId</string>
</resources>

"@
$changed = Set-FileContentIfChanged -Path $config.Paths.FirebaseConfig -Content $xml
Write-NestInstantResult -Resource 'firebase_applet_config.xml' -Status $(if ($changed) { 'Updated' } else { 'Unchanged' })

$envValues = [ordered]@{ NEST_SDM_PROJECT_ID = $config.SdmProjectId }
if ($null -ne $androidClient) {
    $envValues.NEST_OAUTH_CLIENT_ID = $androidClient.ClientId
}
else {
    $manualSteps.Add("Set NEST_OAUTH_CLIENT_ID in .env to the Android OAuth client for the release certificate. Run this script with -KeystorePassword to set it automatically.")
}
$changed = Set-DotEnvValue -Path $config.Paths.DotEnv -Value $envValues
Write-NestInstantResult -Resource '.env' -Status $(if ($changed) { 'Updated' } else { 'Unchanged' })

# --- Service accounts and IAM ------------------------------------------------------------------

$relaySa = "$($config.RelayServiceAccount)@$project.iam.gserviceaccount.com"
$invokerSa = "$($config.InvokerServiceAccount)@$project.iam.gserviceaccount.com"
foreach ($sa in @(
        @{ Email = $relaySa; Id = $config.RelayServiceAccount; Name = 'NestInstant push relay' },
        @{ Email = $invokerSa; Id = $config.InvokerServiceAccount; Name = 'NestInstant Pub/Sub push invoker' })) {
    $existing = Invoke-GCloud -Json -AllowFailure -ArgumentList @('iam', 'service-accounts', 'describe', $sa.Email, "--project=$project")
    if ($null -ne $existing) {
        Write-NestInstantResult -Resource "Service account $($sa.Id)" -Status 'Unchanged'
        continue
    }
    if ($PSCmdlet.ShouldProcess($sa.Email, 'Create service account')) {
        $null = Invoke-GCloud -ArgumentList @('iam', 'service-accounts', 'create', $sa.Id, "--project=$project", "--display-name=$($sa.Name)")
    }
    Write-NestInstantResult -Resource "Service account $($sa.Id)" -Status 'Created'
}

$projectMembers = Get-ProjectIamMember -TargetProject $project
foreach ($role in $config.RelayProjectRole) {
    $label = "Relay role $role"
    if ("serviceAccount:$relaySa" -in @(Get-PropertyValue -InputObject $projectMembers -Name $role -Default @())) {
        Write-NestInstantResult -Resource $label -Status 'Unchanged'
        continue
    }
    if ($PSCmdlet.ShouldProcess($project, "Grant $role to $relaySa")) {
        $null = Invoke-GCloud -ArgumentList @('projects', 'add-iam-policy-binding', $project, "--member=serviceAccount:$relaySa", "--role=$role", '--condition=None')
    }
    Write-NestInstantResult -Resource $label -Status 'Updated'
}

# Pub/Sub signs push requests as the invoker through its own service agent.
if ($PSCmdlet.ShouldProcess($project, 'Ensure the Pub/Sub service agent exists')) {
    $null = Invoke-GcpRest -Method Post -Uri "https://serviceusage.googleapis.com/v1beta1/projects/$projectNumber/services/pubsub.googleapis.com:generateServiceIdentity" -ProjectId $project -Body @{}
}
$pubSubAgent = "serviceAccount:service-$projectNumber@gcp-sa-pubsub.iam.gserviceaccount.com"
Set-ResourceIamBinding -Label 'Pub/Sub agent token creator on invoker' -Group 'iam', 'service-accounts' -Name $invokerSa -Scope "--project=$project" -Member $pubSubAgent -Role 'roles/iam.serviceAccountTokenCreator'

# --- Cloud Run relay ---------------------------------------------------------------------------

$sourceHash = Get-RelaySourceHash -Path $config.Paths.Relay
$desiredEnv = [ordered]@{ FIREBASE_PROJECT_ID = $project; FIRESTORE_DATABASE_ID = $databaseId }
$serviceArgs = @(
    "--project=$project", "--region=$($config.Region)",
    "--service-account=$relaySa", '--ingress=all', '--no-allow-unauthenticated',
    '--min-instances=0', '--max-instances=3', '--memory=256Mi',
    # Stays within the free tier: no idle instances and no startup CPU boost, at the cost of a
    # cold start on most rings. CONTRIBUTING describes the paid options.
    '--no-cpu-boost',
    "--set-env-vars=$(($desiredEnv.GetEnumerator() | ForEach-Object { "$($_.Key)=$($_.Value)" }) -join ',')",
    "--update-labels=source-hash=$sourceHash"
)
$service = Invoke-GCloud -Json -AllowFailure -ArgumentList @('run', 'services', 'describe', $config.ServiceName, "--project=$project", "--region=$($config.Region)")

$runStatus = 'Unchanged'
$runDetail = ''
$serviceMetadata = Get-PropertyValue -InputObject $service -Name 'metadata'
$deployedHash = Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $serviceMetadata -Name 'labels') -Name 'source-hash'
if ($null -eq $service -or $deployedHash -ne $sourceHash) {
    $runStatus = if ($null -eq $service) { 'Created' } else { 'Updated' }
    $runDetail = 'Built and deployed relay source'
    if ($PSCmdlet.ShouldProcess($config.ServiceName, 'Build and deploy the relay')) {
        $null = Invoke-GCloud -ArgumentList (@('run', 'deploy', $config.ServiceName, "--source=$($config.Paths.Relay)") + $serviceArgs)
    }
}
else {
    $template = $service.spec.template
    $templateAnnotations = Get-PropertyValue -InputObject $template.metadata -Name 'annotations'
    $container = @($template.spec.containers)[0]
    $limits = Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $container -Name 'resources') -Name 'limits'
    $actualEnv = @{}
    foreach ($variable in @(Get-PropertyValue -InputObject $container -Name 'env' -Default @())) {
        $actualEnv[$variable.name] = Get-PropertyValue -InputObject $variable -Name 'value'
    }
    $drift = [System.Collections.Generic.List[string]]::new()
    if ($template.spec.serviceAccountName -ne $relaySa) { $drift.Add('service account') }
    if ((Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $serviceMetadata -Name 'annotations') -Name 'run.googleapis.com/ingress') -ne 'all') { $drift.Add('ingress') }
    if ((Get-PropertyValue -InputObject $templateAnnotations -Name 'autoscaling.knative.dev/maxScale') -ne '3') { $drift.Add('max instances') }
    if ((Get-PropertyValue -InputObject $templateAnnotations -Name 'autoscaling.knative.dev/minScale' -Default '0') -ne '0') { $drift.Add('min instances') }
    if ((Get-PropertyValue -InputObject $templateAnnotations -Name 'run.googleapis.com/startup-cpu-boost') -eq 'true') { $drift.Add('startup CPU boost') }
    if ((Get-PropertyValue -InputObject $limits -Name 'memory') -ne '256Mi') { $drift.Add('memory') }
    foreach ($key in $desiredEnv.Keys) {
        if ($actualEnv[$key] -ne $desiredEnv[$key]) { $drift.Add($key) }
    }
    if ($drift.Count -gt 0) {
        $runStatus = 'Updated'
        $runDetail = "Corrected $($drift -join ', ')"
        if ($PSCmdlet.ShouldProcess($config.ServiceName, $runDetail)) {
            $updateArgs = @($serviceArgs | Where-Object { $_ -ne '--no-allow-unauthenticated' })
            $null = Invoke-GCloud -ArgumentList (@('run', 'services', 'update', $config.ServiceName) + $updateArgs)
        }
    }
}
Write-NestInstantResult -Resource "Cloud Run $($config.ServiceName)" -Status $runStatus -Detail $runDetail

$service = Invoke-GCloud -Json -AllowFailure -ArgumentList @('run', 'services', 'describe', $config.ServiceName, "--project=$project", "--region=$($config.Region)")
$relayUrl = [string](Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $service -Name 'status') -Name 'url' -Default '')
$runScope = @("--project=$project", "--region=$($config.Region)")
if ($null -ne $service) {
    $runBindings = Get-ResourceIamBinding -Group 'run', 'services' -Name $config.ServiceName -Scope $runScope
    foreach ($publicMember in @('allUsers', 'allAuthenticatedUsers')) {
        $public = $runBindings | Where-Object { $_.role -eq 'roles/run.invoker' -and $publicMember -in @($_.members) }
        if (-not $public) {
            continue
        }
        if ($PSCmdlet.ShouldProcess($config.ServiceName, "Remove public access for $publicMember")) {
            $null = Invoke-GCloud -ArgumentList (@('run', 'services', 'remove-iam-policy-binding', $config.ServiceName, "--member=$publicMember", '--role=roles/run.invoker') + $runScope)
        }
        Write-NestInstantResult -Resource "Cloud Run public access ($publicMember)" -Status 'Removed'
    }
    Set-ResourceIamBinding -Label 'Invoker may call relay' -Group 'run', 'services' -Name $config.ServiceName -Scope $runScope -Member "serviceAccount:$invokerSa" -Role 'roles/run.invoker'
    # Lets Test-NestInstant.ps1 probe the private relay as the person running the scripts.
    Set-ResourceIamBinding -Label "$account may call relay" -Group 'run', 'services' -Name $config.ServiceName -Scope $runScope -Member $accountMember -Role 'roles/run.invoker'
}

# --- Pub/Sub topic and push subscription -------------------------------------------------------

$subscription = Invoke-GCloud -Json -AllowFailure -ArgumentList @('pubsub', 'subscriptions', 'describe', $config.SubscriptionName, "--project=$project")
$topic = if (-not [string]::IsNullOrWhiteSpace($PubSubTopic)) {
    if ($PubSubTopic -match '^projects/[^/]+/topics/[^/]+$') { $PubSubTopic } else { "projects/$project/topics/$PubSubTopic" }
}
elseif ($null -ne $subscription) {
    [string]$subscription.topic
}
else {
    "projects/sdm-prod/topics/enterprise-$($config.SdmProjectId)"
}

if ($topic -like "projects/$project/topics/*") {
    $topicName = $topic.Split('/')[-1]
    $existingTopic = Invoke-GCloud -Json -AllowFailure -ArgumentList @('pubsub', 'topics', 'describe', $topicName, "--project=$project")
    if ($null -eq $existingTopic) {
        if ($PSCmdlet.ShouldProcess($topic, 'Create topic')) {
            $null = Invoke-GCloud -ArgumentList @('pubsub', 'topics', 'create', $topicName, "--project=$project")
        }
        Write-NestInstantResult -Resource "Topic $topicName" -Status 'Created'
    }
    else {
        Write-NestInstantResult -Resource "Topic $topicName" -Status 'Unchanged'
    }
    # Device Access publishes to a project-owned topic only with this grant.
    Set-ResourceIamBinding -Label 'Device Access may publish to topic' -Group 'pubsub', 'topics' -Name $topicName -Scope "--project=$project" -Member $config.SdmPublisherMember -Role 'roles/pubsub.publisher'
}

$pushEndpoint = "$relayUrl/pubsub-push"
# Cloud Run accepts the service URL as the token audience. Pinning it avoids depending on
# whether Cloud Run also accepts Pub/Sub's default, the full endpoint URL.
$subscriptionSettings = @(
    "--push-endpoint=$pushEndpoint", "--push-auth-service-account=$invokerSa", "--push-auth-token-audience=$relayUrl",
    '--ack-deadline=30', '--message-retention-duration=10m', '--expiration-period=never'
)
$subscriptionStatus = 'Unchanged'
$subscriptionDetail = ''
if ([string]::IsNullOrWhiteSpace($relayUrl)) {
    $subscriptionStatus = 'Skipped'
    $subscriptionDetail = 'Relay URL unknown'
}
elseif ($null -ne $subscription -and $subscription.topic -ne $topic) {
    # A subscription's topic cannot be changed, so it must be recreated.
    $subscriptionStatus = 'Updated'
    $subscriptionDetail = "Recreated for $topic"
    if ($PSCmdlet.ShouldProcess($config.SubscriptionName, "Recreate on $topic")) {
        $null = Invoke-GCloud -ArgumentList @('pubsub', 'subscriptions', 'delete', $config.SubscriptionName, "--project=$project")
        $subscription = $null
    }
}
elseif ($null -ne $subscription) {
    $pushConfig = Get-PropertyValue -InputObject $subscription -Name 'pushConfig'
    $oidc = Get-PropertyValue -InputObject $pushConfig -Name 'oidcToken'
    $drift = [System.Collections.Generic.List[string]]::new()
    if ((Get-PropertyValue -InputObject $pushConfig -Name 'pushEndpoint') -ne $pushEndpoint) { $drift.Add('endpoint') }
    if ((Get-PropertyValue -InputObject $oidc -Name 'serviceAccountEmail') -ne $invokerSa) { $drift.Add('OIDC account') }
    if ((Get-PropertyValue -InputObject $oidc -Name 'audience') -ne $relayUrl) { $drift.Add('OIDC audience') }
    if ((Get-PropertyValue -InputObject $subscription -Name 'ackDeadlineSeconds') -ne 30) { $drift.Add('ack deadline') }
    if ((Get-PropertyValue -InputObject $subscription -Name 'messageRetentionDuration') -ne '600s') { $drift.Add('retention') }
    if ($null -ne (Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $subscription -Name 'expirationPolicy') -Name 'ttl')) { $drift.Add('expiration') }
    if ($drift.Count -gt 0) {
        $subscriptionStatus = 'Updated'
        $subscriptionDetail = "Corrected $($drift -join ', ')"
        if ($PSCmdlet.ShouldProcess($config.SubscriptionName, $subscriptionDetail)) {
            $null = Invoke-GCloud -ArgumentList (@('pubsub', 'subscriptions', 'update', $config.SubscriptionName, "--project=$project") + $subscriptionSettings)
        }
    }
}
if ($null -eq $subscription -and $subscriptionStatus -ne 'Skipped') {
    if ($subscriptionStatus -eq 'Unchanged') {
        $subscriptionStatus = 'Created'
    }
    if ($PSCmdlet.ShouldProcess($config.SubscriptionName, "Create on $topic")) {
        $created = Invoke-GCloud -AllowFailure -ArgumentList (@('pubsub', 'subscriptions', 'create', $config.SubscriptionName, "--project=$project", "--topic=$topic") + $subscriptionSettings)
        if ($created.ExitCode -ne 0) {
            $subscriptionStatus = 'ManualStep'
            $subscriptionDetail = 'Topic missing or not shared'
            $manualSteps.Add("Could not subscribe to $topic. Turn on Pub/Sub events for project $($config.SdmProjectId) in the Device Access Console and pass the topic it shows with -PubSubTopic. gcloud said: $($created.Error)")
        }
    }
}
Write-NestInstantResult -Resource "Subscription $($config.SubscriptionName)" -Status $subscriptionStatus -Detail $subscriptionDetail

$allSubscriptions = @(Invoke-GCloud -Json -ArgumentList @('pubsub', 'subscriptions', 'list', "--project=$project"))
$duplicates = @(Get-DuplicateRelaySubscription -Subscription $allSubscriptions -Topic $topic -ServiceName $config.ServiceName -KeepName $config.SubscriptionName)
foreach ($duplicate in $duplicates) {
    $duplicateName = $duplicate.name.Split('/')[-1]
    if ($PSCmdlet.ShouldProcess($duplicateName, 'Delete subscription that sends every ring to the relay a second time')) {
        $null = Invoke-GCloud -ArgumentList @('pubsub', 'subscriptions', 'delete', $duplicateName, "--project=$project")
    }
    Write-NestInstantResult -Resource "Subscription $duplicateName" -Status 'Removed' -Detail 'Duplicate of the managed subscription'
}

# --- Previous project cleanup ------------------------------------------------------------------

if (-not [string]::IsNullOrWhiteSpace($RemoveFromProjectId)) {
    if ($RemoveFromProjectId -eq $project) {
        throw '-RemoveFromProjectId must name a different project.'
    }
    $old = $RemoveFromProjectId
    $oldApps = Invoke-GcpRest -Method Get -Uri "$firebaseApi/projects/$old/androidApps?showDeleted=false" -ProjectId $old
    foreach ($app in @(Get-PropertyValue -InputObject $oldApps.Data -Name 'apps' -Default @()) | Where-Object { $_.packageName -eq $config.PackageName }) {
        # Immediate removal frees the package and certificate for the new project's OAuth client.
        if ($PSCmdlet.ShouldProcess("$old/$($app.appId)", 'Remove Firebase Android app')) {
            $removed = Invoke-GcpRest -Method Post -Uri "$firebaseApi/$($app.name):remove" -ProjectId $old -Body @{ immediate = $true }
            if ($removed.IsSuccess) {
                $null = Wait-GcpOperation -OperationUri "$firebaseApi/$($removed.Data.name)" -ProjectId $old
            }
        }
        Write-NestInstantResult -Resource "$old Firebase Android app" -Status 'Removed'
    }
    if ($null -ne (Invoke-GCloud -Json -AllowFailure -ArgumentList @('run', 'services', 'describe', $config.ServiceName, "--project=$old", "--region=$($config.Region)"))) {
        if ($PSCmdlet.ShouldProcess("$old/$($config.ServiceName)", 'Delete Cloud Run service')) {
            $null = Invoke-GCloud -ArgumentList @('run', 'services', 'delete', $config.ServiceName, "--project=$old", "--region=$($config.Region)")
        }
        Write-NestInstantResult -Resource "$old Cloud Run $($config.ServiceName)" -Status 'Removed'
    }
    if ($null -ne (Invoke-GCloud -Json -AllowFailure -ArgumentList @('pubsub', 'subscriptions', 'describe', $config.SubscriptionName, "--project=$old"))) {
        if ($PSCmdlet.ShouldProcess("$old/$($config.SubscriptionName)", 'Delete subscription')) {
            $null = Invoke-GCloud -ArgumentList @('pubsub', 'subscriptions', 'delete', $config.SubscriptionName, "--project=$old")
        }
        Write-NestInstantResult -Resource "$old subscription $($config.SubscriptionName)" -Status 'Removed'
    }
    $oldMembers = Get-ProjectIamMember -TargetProject $old
    foreach ($role in $oldMembers.Keys) {
        foreach ($member in $oldMembers[$role] | Where-Object { $_ -eq "serviceAccount:$relaySa" }) {
            if ($PSCmdlet.ShouldProcess($old, "Remove $role from $member")) {
                $null = Invoke-GCloud -ArgumentList @('projects', 'remove-iam-policy-binding', $old, "--member=$member", "--role=$role")
            }
            Write-NestInstantResult -Resource "$old IAM $role" -Status 'Removed'
        }
    }
    if (-not [string]::IsNullOrWhiteSpace($RemoveFirestoreDatabaseId)) {
        $oldDatabase = Invoke-GCloud -Json -AllowFailure -ArgumentList @('firestore', 'databases', 'describe', "--database=$RemoveFirestoreDatabaseId", "--project=$old")
        if ($null -ne $oldDatabase) {
            if ($PSCmdlet.ShouldProcess("$old/$RemoveFirestoreDatabaseId", 'Delete Firestore database')) {
                $null = Invoke-GCloud -ArgumentList @('firestore', 'databases', 'delete', "--database=$RemoveFirestoreDatabaseId", "--project=$old")
            }
            Write-NestInstantResult -Resource "$old Firestore $RemoveFirestoreDatabaseId" -Status 'Removed'
        }
    }
}

# --- Manual steps and validation ---------------------------------------------------------------

$clientId = if ($null -ne $androidClient) { $androidClient.ClientId } else { 'NEST_OAUTH_CLIENT_ID' }
$manualSteps.Add("Confirm once, since Google has no API for these: the OAuth audience is In production, because Google expires refresh tokens after 7 days in Testing (https://console.cloud.google.com/auth/audience?project=$project); 'Enable custom URI scheme' is on for $clientId (https://console.cloud.google.com/auth/clients?project=$project); and the Device Access project uses $clientId with Pub/Sub events on $topic (https://console.nest.google.com/device-access/project/$($config.SdmProjectId)/information).")
$manualSteps.Add('Run ./scripts/Set-NestInstantGitHubConfiguration.ps1 so CI builds with this configuration.')

$index = 1
foreach ($step in $manualSteps) {
    Write-Warning -Message "Manual step ${index}: $step"
    $index++
}

if (-not $SkipValidation -and -not $WhatIfPreference) {
    & (Join-Path -Path $PSScriptRoot -ChildPath 'Test-NestInstant.ps1') -ProjectId $project -SdmProjectId $config.SdmProjectId -Region $config.Region -FirestoreDatabaseId $databaseId -Check Local, Cloud
    exit $LASTEXITCODE
}
