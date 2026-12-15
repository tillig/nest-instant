Set-StrictMode -Version Latest

$script:RepositoryRoot = Split-Path -Path $PSScriptRoot -Parent

# Firestore's location cannot change after the database is created.
$script:DefaultRegion = 'us-central1'
$script:DefaultFirestoreLocation = 'nam5'

# Google publishes Device Access events from this group when a project uses its own topic.
$script:SdmPublisherMember = 'group:sdm-publisher@googlegroups.com'

$script:RequiredApi = @(
    'artifactregistry.googleapis.com',
    'cloudbuild.googleapis.com',
    'fcm.googleapis.com',
    'firebase.googleapis.com',
    'firebaserules.googleapis.com',
    'firestore.googleapis.com',
    'iam.googleapis.com',
    'iamcredentials.googleapis.com',
    'identitytoolkit.googleapis.com',
    'pubsub.googleapis.com',
    'run.googleapis.com',
    'serviceusage.googleapis.com',
    'smartdevicemanagement.googleapis.com'
)

$script:RelayProjectRole = @(
    'roles/datastore.user',
    'roles/firebasecloudmessaging.admin'
)

# Only the signing key is secret. Everything else ships inside the public APK, so it is stored
# as readable Actions variables that Test-NestInstant.ps1 can compare with the local build.
$script:RequiredGitHubSecret = @(
    'KEY_PASSWORD',
    'KEYSTORE_PASSWORD',
    'RELEASE_KEYSTORE_BASE64'
)

$script:RequiredGitHubVariable = @(
    'GOOGLE_SERVICES_JSON',
    'NEST_OAUTH_CLIENT_ID',
    'NEST_SDM_PROJECT_ID'
)

# Earlier versions stored the public values as secrets.
$script:LegacyGitHubSecret = @(
    'GOOGLE_SERVICES_JSON_BASE64',
    'NEST_OAUTH_CLIENT_ID',
    'NEST_SDM_PROJECT_ID'
)

# Squash only, titled by the pull request, because the pull request rules make its title the
# commit subject and the release notes.
$script:GitHubRepositorySetting = [ordered]@{
    allow_squash_merge          = $true
    allow_merge_commit          = $false
    allow_rebase_merge          = $false
    squash_merge_commit_title   = 'PR_TITLE'
    squash_merge_commit_message = 'BLANK'
    delete_branch_on_merge      = $true
}

# Releases build from main, so nothing reaches it without a pull request and a passing Test job.
# There is no bypass: GitHub does not document the actor ID of the admin role. To merge over a
# failing check, disable the ruleset and rerun Set-NestInstantGitHubConfiguration.ps1 afterward.
$script:GitHubMainRuleset = [ordered]@{
    name          = 'Protect main'
    target        = 'branch'
    enforcement   = 'active'
    conditions    = [ordered]@{ ref_name = [ordered]@{ include = @('~DEFAULT_BRANCH'); exclude = @() } }
    bypass_actors = @()
    rules         = @(
        [ordered]@{ type = 'deletion' },
        [ordered]@{ type = 'non_fast_forward' },
        [ordered]@{
            type       = 'pull_request'
            parameters = [ordered]@{
                # GitHub does not let anyone approve their own pull request.
                required_approving_review_count   = 0
                dismiss_stale_reviews_on_push     = $false
                require_code_owner_review         = $false
                require_last_push_approval        = $false
                required_review_thread_resolution = $false
                allowed_merge_methods             = @('squash')
            }
        },
        [ordered]@{
            type       = 'required_status_checks'
            parameters = [ordered]@{
                strict_required_status_checks_policy = $false
                # 15368 is the GitHub Actions app, so no other app can report a passing Test.
                required_status_checks               = @([ordered]@{ context = 'Test'; integration_id = 15368 })
            }
        }
    )
}

function Get-PropertyValue {
    <#
    .SYNOPSIS
        Reads a property that may be missing, which strict mode otherwise treats as an error.
    .PARAMETER InputObject
        The object to read from. May be null.
    .PARAMETER Name
        The property name.
    .PARAMETER Default
        The value returned when the object or property is missing.
    .EXAMPLE
        Get-PropertyValue -InputObject $service -Name 'status'
    #>
    [CmdletBinding()]
    param(
        [AllowNull()]
        [object]$InputObject,

        [Parameter(Mandatory)]
        [string]$Name,

        [object]$Default = $null
    )

    if ($null -eq $InputObject) {
        return $Default
    }
    if ($InputObject -is [System.Collections.IDictionary]) {
        if ($InputObject.Contains($Name)) {
            return $InputObject[$Name]
        }
        return $Default
    }
    $property = $InputObject.PSObject.Properties[$Name]
    if ($null -eq $property) {
        return $Default
    }
    return $property.Value
}

function Invoke-NativeCommand {
    <#
    .SYNOPSIS
        Runs a native command and returns its exit code, standard output, and standard error separately.
    .DESCRIPTION
        PowerShell does not stop on native command failures, and mixing stderr into stdout breaks JSON parsing. This keeps them apart and throws on failure unless asked not to.
    .PARAMETER FilePath
        The command to run.
    .PARAMETER ArgumentList
        The arguments to pass.
    .PARAMETER InputString
        Text to send to the command's standard input, such as a secret value.
    .PARAMETER AllowFailure
        Return the result instead of throwing when the command exits nonzero.
    .EXAMPLE
        Invoke-NativeCommand -FilePath 'gcloud' -ArgumentList @('projects', 'list')
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [string]$FilePath,

        [string[]]$ArgumentList = @(),

        [string]$InputString,

        [switch]$AllowFailure
    )

    # Read-only queries must still run under -WhatIf, so keep the inherited preference away from
    # the cmdlets used for plumbing here.
    $errorPath = [System.IO.Path]::GetTempFileName()
    try {
        if ($PSBoundParameters.ContainsKey('InputString')) {
            $output = $InputString | & $FilePath @ArgumentList 2>$errorPath
        }
        else {
            $output = & $FilePath @ArgumentList 2>$errorPath
        }
        $exitCode = $LASTEXITCODE
        $errorText = [System.IO.File]::ReadAllText($errorPath)
    }
    finally {
        [System.IO.File]::Delete($errorPath)
    }

    $result = [pscustomobject]@{
        ExitCode = $exitCode
        Output   = (($output | Out-String).Trim())
        Error    = $errorText.Trim()
    }
    if ($exitCode -ne 0 -and -not $AllowFailure) {
        throw "$FilePath $($ArgumentList[0..1] -join ' ') failed with exit code ${exitCode}: $($result.Error)"
    }
    return $result
}

function Invoke-GCloud {
    <#
    .SYNOPSIS
        Runs gcloud non-interactively, optionally parsing JSON output.
    .PARAMETER ArgumentList
        The gcloud arguments.
    .PARAMETER Json
        Request JSON output and return the parsed object.
    .PARAMETER AllowFailure
        Return null (with -Json) or the raw result instead of throwing on failure.
    .EXAMPLE
        Invoke-GCloud -ArgumentList @('projects', 'describe', 'my-project') -Json
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [string[]]$ArgumentList,

        [switch]$Json,

        [switch]$AllowFailure
    )

    $arguments = @($ArgumentList) + @('--quiet')
    if ($Json) {
        $arguments += '--format=json'
    }
    $previous = $env:CLOUDSDK_CORE_DISABLE_PROMPTS
    $env:CLOUDSDK_CORE_DISABLE_PROMPTS = '1'
    try {
        $result = Invoke-NativeCommand -FilePath 'gcloud' -ArgumentList $arguments -AllowFailure:$AllowFailure
    }
    finally {
        $env:CLOUDSDK_CORE_DISABLE_PROMPTS = $previous
    }
    if (-not $Json) {
        return $result
    }
    if ($result.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($result.Output)) {
        return $null
    }
    return ($result.Output | ConvertFrom-Json -Depth 50)
}

function Get-GcpAccessToken {
    <#
    .SYNOPSIS
        Returns an OAuth access token for the active gcloud account.
    .EXAMPLE
        $token = Get-GcpAccessToken
    #>
    [CmdletBinding()]
    [OutputType([string])]
    param()

    return (Invoke-GCloud -ArgumentList @('auth', 'print-access-token')).Output
}

function Invoke-GcpRest {
    <#
    .SYNOPSIS
        Calls a Google Cloud REST API as the active gcloud account and returns the status code and body.
    .DESCRIPTION
        Several Firebase and Identity Toolkit settings have no gcloud command. Error responses are returned rather than thrown so callers can treat 404 as "missing".
    .PARAMETER Method
        The HTTP method.
    .PARAMETER Uri
        The full request URI.
    .PARAMETER ProjectId
        The project billed for the request, sent as x-goog-user-project.
    .PARAMETER Body
        An object to send as JSON.
    .EXAMPLE
        Invoke-GcpRest -Method Get -Uri 'https://firebase.googleapis.com/v1beta1/projects/my-project' -ProjectId 'my-project'
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [Microsoft.PowerShell.Commands.WebRequestMethod]$Method,

        [Parameter(Mandatory)]
        [string]$Uri,

        [Parameter(Mandatory)]
        [string]$ProjectId,

        [object]$Body
    )

    $parameters = @{
        Method             = $Method
        Uri                = $Uri
        Headers            = @{
            Authorization         = "Bearer $(Get-GcpAccessToken)"
            'x-goog-user-project' = $ProjectId
        }
        SkipHttpErrorCheck = $true
        StatusCodeVariable = 'statusCode'
    }
    if ($PSBoundParameters.ContainsKey('Body')) {
        $parameters.ContentType = 'application/json; charset=utf-8'
        $parameters.Body = ($Body | ConvertTo-Json -Depth 20 -Compress)
    }
    $response = Invoke-RestMethod @parameters
    return [pscustomobject]@{
        StatusCode = [int]$statusCode
        Data       = $response
        IsSuccess  = ([int]$statusCode -ge 200 -and [int]$statusCode -lt 300)
    }
}

function Wait-GcpOperation {
    <#
    .SYNOPSIS
        Polls a long-running Google API operation until it finishes, throwing if it fails.
    .PARAMETER OperationUri
        The operation's full URI.
    .PARAMETER ProjectId
        The project billed for the request.
    .PARAMETER TimeoutSeconds
        How long to wait.
    .EXAMPLE
        Wait-GcpOperation -OperationUri "https://firebase.googleapis.com/v1beta1/$($response.name)" -ProjectId 'my-project'
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [string]$OperationUri,

        [Parameter(Mandatory)]
        [string]$ProjectId,

        [int]$TimeoutSeconds = 300
    )

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $operation = (Invoke-GcpRest -Method Get -Uri $OperationUri -ProjectId $ProjectId).Data
        if ((Get-PropertyValue -InputObject $operation -Name 'done' -Default $false) -eq $true) {
            $operationError = Get-PropertyValue -InputObject $operation -Name 'error'
            if ($null -ne $operationError) {
                throw "Operation $OperationUri failed: $($operationError | ConvertTo-Json -Compress -Depth 10)"
            }
            return $operation
        }
        Start-Sleep -Seconds 3
    }
    throw "Timed out waiting for $OperationUri."
}

function ConvertTo-CertificateHash {
    <#
    .SYNOPSIS
        Normalizes a certificate fingerprint to lowercase hex without separators, the form Firebase stores.
    .PARAMETER Fingerprint
        A fingerprint such as "AB:CD:..." or "abcd...".
    .EXAMPLE
        ConvertTo-CertificateHash -Fingerprint 'CB:7D:2A'
    #>
    [CmdletBinding()]
    [OutputType([string])]
    param(
        [Parameter(Mandatory, ValueFromPipeline)]
        [AllowEmptyString()]
        [string]$Fingerprint
    )

    process {
        return ($Fingerprint -replace '[^0-9A-Fa-f]', '').ToLowerInvariant()
    }
}

function Get-KeystoreFingerprint {
    <#
    .SYNOPSIS
        Reads the SHA-1 and SHA-256 fingerprints of a keystore entry with keytool.
    .DESCRIPTION
        The password is passed through an environment variable so it never appears in the process list.
    .PARAMETER Path
        The keystore file.
    .PARAMETER Alias
        The key alias.
    .PARAMETER Password
        The keystore password.
    .EXAMPLE
        Get-KeystoreFingerprint -Path ./my-upload-key.jks -Alias upload -Password $password
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [string]$Path,

        [Parameter(Mandatory)]
        [string]$Alias,

        [Parameter(Mandatory)]
        [securestring]$Password
    )

    $variableName = 'NESTINSTANT_KEYTOOL_STOREPASS'
    [System.Environment]::SetEnvironmentVariable($variableName, (ConvertFrom-SecureString -SecureString $Password -AsPlainText))
    try {
        $result = Invoke-NativeCommand -FilePath 'keytool' -AllowFailure -ArgumentList @(
            '-list', '-v', '-keystore', $Path, '-alias', $Alias, "-storepass:env", $variableName
        )
    }
    finally {
        [System.Environment]::SetEnvironmentVariable($variableName, $null)
    }
    if ($result.ExitCode -ne 0) {
        throw "keytool could not read alias '$Alias' from ${Path}: $($result.Output) $($result.Error)"
    }
    $sha1 = [regex]::Match($result.Output, 'SHA1:\s*([0-9A-Fa-f:]+)').Groups[1].Value
    $sha256 = [regex]::Match($result.Output, 'SHA256:\s*([0-9A-Fa-f:]+)').Groups[1].Value
    return [pscustomobject]@{
        Sha1   = ConvertTo-CertificateHash -Fingerprint $sha1
        Sha256 = ConvertTo-CertificateHash -Fingerprint $sha256
    }
}

function Read-DotEnv {
    <#
    .SYNOPSIS
        Reads KEY=value lines from a .env file into an ordered dictionary.
    .PARAMETER Path
        The .env file. A missing file returns an empty dictionary.
    .EXAMPLE
        (Read-DotEnv -Path ./.env)['NEST_SDM_PROJECT_ID']
    #>
    [CmdletBinding()]
    [OutputType([System.Collections.Specialized.OrderedDictionary])]
    param(
        [Parameter(Mandatory)]
        [string]$Path
    )

    $values = [ordered]@{}
    if (-not (Test-Path -LiteralPath $Path)) {
        return $values
    }
    foreach ($line in (Get-Content -LiteralPath $Path)) {
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$') {
            $values[$Matches[1]] = $Matches[2]
        }
    }
    return $values
}

function Set-DotEnvValue {
    <#
    .SYNOPSIS
        Sets keys in a .env file, keeping other lines and comments, and reports whether anything changed.
    .PARAMETER Path
        The .env file. Created if missing.
    .PARAMETER Value
        The keys and values to set.
    .EXAMPLE
        Set-DotEnvValue -Path ./.env -Value @{ NEST_SDM_PROJECT_ID = 'abc' }
    #>
    [CmdletBinding(SupportsShouldProcess)]
    [OutputType([bool])]
    param(
        [Parameter(Mandatory)]
        [string]$Path,

        [Parameter(Mandatory)]
        [System.Collections.IDictionary]$Value
    )

    $lines = [System.Collections.Generic.List[string]]::new()
    if (Test-Path -LiteralPath $Path) {
        $lines.AddRange([string[]](Get-Content -LiteralPath $Path))
    }
    $original = $lines -join "`n"
    foreach ($key in $Value.Keys) {
        $newLine = "$key=$($Value[$key])"
        $index = -1
        for ($i = 0; $i -lt $lines.Count; $i++) {
            if ($lines[$i] -match "^\s*$([regex]::Escape($key))\s*=") {
                $index = $i
                break
            }
        }
        if ($index -ge 0) {
            $lines[$index] = $newLine
        }
        else {
            $lines.Add($newLine)
        }
    }
    if (($lines -join "`n") -eq $original) {
        return $false
    }
    if ($PSCmdlet.ShouldProcess($Path, 'Update .env')) {
        Set-Content -LiteralPath $Path -Value $lines -Encoding utf8NoBOM -WhatIf:$false
    }
    return $true
}

function Set-FileContentIfChanged {
    <#
    .SYNOPSIS
        Writes text to a file only when it differs, ignoring line-ending differences, and reports whether it changed.
    .PARAMETER Path
        The file to write.
    .PARAMETER Content
        The full file content.
    .EXAMPLE
        Set-FileContentIfChanged -Path ./app/google-services.json -Content $json
    #>
    [CmdletBinding(SupportsShouldProcess)]
    [OutputType([bool])]
    param(
        [Parameter(Mandatory)]
        [string]$Path,

        [Parameter(Mandatory)]
        [string]$Content
    )

    $normalized = $Content.Replace("`r`n", "`n")
    if (Test-Path -LiteralPath $Path) {
        $existing = (Get-Content -LiteralPath $Path -Raw).Replace("`r`n", "`n")
        if ($existing -eq $normalized) {
            return $false
        }
    }
    if ($PSCmdlet.ShouldProcess($Path, 'Write file')) {
        [System.IO.File]::WriteAllText($Path, $normalized, [System.Text.UTF8Encoding]::new($false))
    }
    return $true
}

function Get-RelaySourceHash {
    <#
    .SYNOPSIS
        Hashes the relay's build inputs so a deploy can be skipped when the running revision already matches.
    .DESCRIPTION
        Returns 40 hex characters, which fits a Cloud Run label value.
    .PARAMETER Path
        The relay directory.
    .EXAMPLE
        Get-RelaySourceHash -Path ./backend/relay
    #>
    [CmdletBinding()]
    [OutputType([string])]
    param(
        [Parameter(Mandatory)]
        [string]$Path
    )

    $root = (Resolve-Path -LiteralPath $Path).Path
    $files = @(Get-ChildItem -LiteralPath $root -Recurse -File |
            Where-Object { $_.FullName -notmatch '[\\/](node_modules|test)[\\/]' } |
            Sort-Object -Property FullName)
    $builder = [System.Text.StringBuilder]::new()
    foreach ($file in $files) {
        $relative = [System.IO.Path]::GetRelativePath($root, $file.FullName).Replace('\', '/')
        $content = (Get-Content -LiteralPath $file.FullName -Raw).Replace("`r`n", "`n")
        [void]$builder.Append($relative).Append("`n").Append($content).Append("`n")
    }
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($builder.ToString())
    $hash = [System.Security.Cryptography.SHA256]::HashData($bytes)
    return ([System.Convert]::ToHexString($hash).ToLowerInvariant()).Substring(0, 40)
}

function Get-AndroidApplicationId {
    <#
    .SYNOPSIS
        Reads the applicationId from app/build.gradle.kts so scripts never disagree with the build.
    .PARAMETER RepositoryRoot
        The repository root.
    .EXAMPLE
        Get-AndroidApplicationId -RepositoryRoot .
    #>
    [CmdletBinding()]
    [OutputType([string])]
    param(
        [Parameter(Mandatory)]
        [string]$RepositoryRoot
    )

    $buildFile = Join-Path -Path $RepositoryRoot -ChildPath 'app' -AdditionalChildPath 'build.gradle.kts'
    $match = Select-String -LiteralPath $buildFile -Pattern 'applicationId\s*=\s*"([^"]+)"' | Select-Object -First 1
    if ($null -eq $match) {
        throw "Could not find applicationId in $buildFile."
    }
    return $match.Matches[0].Groups[1].Value
}

function Get-AndroidOAuthClient {
    <#
    .SYNOPSIS
        Lists the Android OAuth clients (client_type 1) in a google-services.json object.
    .PARAMETER GoogleServices
        The parsed google-services.json.
    .PARAMETER PackageName
        Only return clients for this package.
    .EXAMPLE
        Get-AndroidOAuthClient -GoogleServices $json -PackageName 'com.example'
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [object]$GoogleServices,

        [Parameter(Mandatory)]
        [string]$PackageName
    )

    foreach ($client in @(Get-PropertyValue -InputObject $GoogleServices -Name 'client' -Default @())) {
        $clientInfo = Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $client -Name 'client_info') -Name 'android_client_info'
        if ((Get-PropertyValue -InputObject $clientInfo -Name 'package_name') -ne $PackageName) {
            continue
        }
        foreach ($oauth in @(Get-PropertyValue -InputObject $client -Name 'oauth_client' -Default @())) {
            if ((Get-PropertyValue -InputObject $oauth -Name 'client_type') -eq 1) {
                $androidInfo = Get-PropertyValue -InputObject $oauth -Name 'android_info'
                [pscustomobject]@{
                    ClientId        = [string](Get-PropertyValue -InputObject $oauth -Name 'client_id')
                    CertificateHash = ConvertTo-CertificateHash -Fingerprint ([string](Get-PropertyValue -InputObject $androidInfo -Name 'certificate_hash' -Default ''))
                }
            }
        }
    }
}

function ConvertTo-NormalizedText {
    <#
    .SYNOPSIS
        Normalizes line endings and trims surrounding whitespace so stored values compare equal to local files.
    .PARAMETER Text
        The text to normalize. Null becomes an empty string.
    .EXAMPLE
        ConvertTo-NormalizedText -Text (Get-Content -LiteralPath ./app/google-services.json -Raw)
    #>
    [CmdletBinding()]
    [OutputType([string])]
    param(
        [AllowNull()]
        [AllowEmptyString()]
        [string]$Text
    )

    return ([string]$Text).Replace("`r`n", "`n").Trim()
}

function Get-NestInstantGitHubVariable {
    <#
    .SYNOPSIS
        Returns the GitHub Actions variable values the release workflow needs, read from the local build configuration.
    .DESCRIPTION
        Values come from .env and app/google-services.json, which Deploy-NestInstant.ps1 writes. A missing file or key is left out, so callers can tell what the local build cannot supply.
    .PARAMETER DotEnvPath
        The .env file.
    .PARAMETER GoogleServicesPath
        The google-services.json file.
    .EXAMPLE
        Get-NestInstantGitHubVariable -DotEnvPath ./.env -GoogleServicesPath ./app/google-services.json
    #>
    [CmdletBinding()]
    [OutputType([System.Collections.Specialized.OrderedDictionary])]
    param(
        [Parameter(Mandatory)]
        [string]$DotEnvPath,

        [Parameter(Mandatory)]
        [string]$GoogleServicesPath
    )

    $values = [ordered]@{}
    $dotEnv = Read-DotEnv -Path $DotEnvPath
    $placeholders = @{
        NEST_SDM_PROJECT_ID  = 'YOUR_DEVICE_ACCESS_PROJECT_ID'
        NEST_OAUTH_CLIENT_ID = 'YOUR_GOOGLE_OAUTH_CLIENT_ID'
    }
    foreach ($key in $placeholders.Keys | Sort-Object) {
        $value = ConvertTo-NormalizedText -Text (Get-PropertyValue -InputObject $dotEnv -Name $key -Default '')
        if ($value -and $value -ne $placeholders[$key]) {
            $values[$key] = $value
        }
    }
    if (Test-Path -LiteralPath $GoogleServicesPath) {
        $values['GOOGLE_SERVICES_JSON'] = ConvertTo-NormalizedText -Text (Get-Content -LiteralPath $GoogleServicesPath -Raw)
    }
    return $values
}

function Get-GitHubRepository {
    <#
    .SYNOPSIS
        Returns owner/name for the repository's GitHub origin remote.
    .PARAMETER RepositoryRoot
        The repository root.
    .EXAMPLE
        Get-GitHubRepository -RepositoryRoot .
    #>
    [CmdletBinding()]
    [OutputType([string])]
    param(
        [Parameter(Mandatory)]
        [string]$RepositoryRoot
    )

    $remote = (Invoke-NativeCommand -FilePath 'git' -ArgumentList @('-C', $RepositoryRoot, 'remote', 'get-url', 'origin')).Output
    $repository = [regex]::Match($remote, 'github\.com[:/](.+?)(\.git)?$').Groups[1].Value
    if (-not $repository) {
        throw "Cannot find a GitHub repository in origin '$remote'. Pass -Repository."
    }
    return $repository
}

function Test-ObjectSubset {
    <#
    .SYNOPSIS
        Tests whether every value in Expected appears, equal, in Actual.
    .DESCRIPTION
        GitHub returns settings and rulesets with more fields than a request sets, so only the fields in Expected are compared. Arrays must match in length and order.
    .PARAMETER Expected
        The desired state, as dictionaries, arrays, and scalars.
    .PARAMETER Actual
        The state GitHub returned, usually from ConvertFrom-Json.
    .EXAMPLE
        Test-ObjectSubset -Expected @{ enforcement = 'active' } -Actual $ruleset
    #>
    [CmdletBinding()]
    [OutputType([bool])]
    param(
        [AllowNull()]
        [object]$Expected,

        [AllowNull()]
        [object]$Actual
    )

    if ($Expected -is [System.Collections.IDictionary]) {
        if ($null -eq $Actual) {
            return $false
        }
        foreach ($key in $Expected.Keys) {
            # Read directly rather than through Get-PropertyValue, which unrolls one-item arrays.
            if ($Actual -is [System.Collections.IDictionary]) {
                if (-not $Actual.Contains($key)) { return $false }
                $value = $Actual[$key]
            }
            else {
                $property = $Actual.PSObject.Properties[$key]
                if ($null -eq $property) { return $false }
                $value = $property.Value
            }
            if (-not (Test-ObjectSubset -Expected $Expected[$key] -Actual $value)) {
                return $false
            }
        }
        return $true
    }
    if ($Expected -is [array]) {
        $actualItems = @($Actual | Where-Object { $null -ne $_ })
        if ($actualItems.Count -ne $Expected.Count) {
            return $false
        }
        for ($index = 0; $index -lt $Expected.Count; $index++) {
            if (-not (Test-ObjectSubset -Expected $Expected[$index] -Actual $actualItems[$index])) {
                return $false
            }
        }
        return $true
    }
    return $Expected -eq $Actual
}

function Get-NestInstantGitHubDrift {
    <#
    .SYNOPSIS
        Compares the repository's merge settings and main branch ruleset with the desired ones.
    .DESCRIPTION
        Returns the names of merge settings that differ, the existing ruleset with the desired name, if any, and whether it matches. Rules are matched by type, so their order on GitHub does not matter.
    .PARAMETER Repository
        The GitHub repository as owner/name.
    .PARAMETER Setting
        The desired repository settings.
    .PARAMETER Ruleset
        The desired ruleset.
    .EXAMPLE
        Get-NestInstantGitHubDrift -Repository 'owner/nest-instant' -Setting $config.GitHubRepositorySetting -Ruleset $config.GitHubMainRuleset
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [string]$Repository,

        [Parameter(Mandatory)]
        [System.Collections.IDictionary]$Setting,

        [Parameter(Mandatory)]
        [System.Collections.IDictionary]$Ruleset
    )

    $current = (Invoke-NativeCommand -FilePath 'gh' -ArgumentList @('api', "repos/$Repository")).Output | ConvertFrom-Json
    $differentSetting = @($Setting.Keys | Where-Object { -not (Test-ObjectSubset -Expected $Setting[$_] -Actual (Get-PropertyValue -InputObject $current -Name $_)) })

    $summaries = @((Invoke-NativeCommand -FilePath 'gh' -ArgumentList @('api', "repos/$Repository/rulesets")).Output | ConvertFrom-Json)
    $summary = $summaries | Where-Object { $_.name -eq $Ruleset.name } | Select-Object -First 1
    $existing = $null
    $rulesetMatches = $false
    if ($null -ne $summary) {
        $existing = (Invoke-NativeCommand -FilePath 'gh' -ArgumentList @('api', "repos/$Repository/rulesets/$($summary.id)")).Output | ConvertFrom-Json
        $topLevel = [ordered]@{}
        foreach ($key in $Ruleset.Keys | Where-Object { $_ -ne 'rules' }) {
            $topLevel[$key] = $Ruleset[$key]
        }
        $existingRules = @(Get-PropertyValue -InputObject $existing -Name 'rules' -Default @())
        $rulesetMatches = (Test-ObjectSubset -Expected $topLevel -Actual $existing) -and
            $existingRules.Count -eq $Ruleset.rules.Count -and
            @($Ruleset.rules | Where-Object {
                    $type = $_.type
                    -not (Test-ObjectSubset -Expected $_ -Actual ($existingRules | Where-Object { $_.type -eq $type } | Select-Object -First 1))
                }).Count -eq 0
    }

    return [pscustomobject]@{
        DifferentSetting = $differentSetting
        Ruleset          = $existing
        RulesetMatches   = $rulesetMatches
    }
}

function Resolve-NestInstantConfiguration {
    <#
    .SYNOPSIS
        Resolves the names and paths every NestInstant script shares, so their defaults cannot drift apart.
    .DESCRIPTION
        Values not passed explicitly come from the repository: the Google Cloud project from app/google-services.json, the Device Access project from .env, and the package name from app/build.gradle.kts.
    .PARAMETER ProjectId
        The Google Cloud and Firebase project.
    .PARAMETER SdmProjectId
        The Device Access project ID.
    .PARAMETER Region
        The Cloud Run region.
    .PARAMETER FirestoreDatabaseId
        The Firestore database shared by the app and the relay.
    .PARAMETER Prefix
        The prefix for every resource name.
    .EXAMPLE
        Resolve-NestInstantConfiguration -ProjectId 'my-project'
    #>
    [CmdletBinding()]
    param(
        [string]$ProjectId,

        [string]$SdmProjectId,

        [string]$Region = $script:DefaultRegion,

        [string]$FirestoreDatabaseId = '(default)',

        [string]$Prefix = 'nestinstant'
    )

    $paths = [pscustomobject]@{
        Root           = $script:RepositoryRoot
        DotEnv         = Join-Path -Path $script:RepositoryRoot -ChildPath '.env'
        GoogleServices = Join-Path -Path $script:RepositoryRoot -ChildPath 'app' -AdditionalChildPath 'google-services.json'
        FirebaseConfig = Join-Path -Path $script:RepositoryRoot -ChildPath 'app' -AdditionalChildPath 'src', 'main', 'res', 'values', 'firebase_applet_config.xml'
        FirestoreRules = Join-Path -Path $script:RepositoryRoot -ChildPath 'firestore.rules'
        Relay          = Join-Path -Path $script:RepositoryRoot -ChildPath 'backend' -AdditionalChildPath 'relay'
        Keystore       = Join-Path -Path $script:RepositoryRoot -ChildPath 'my-upload-key.jks'
        DebugKeystore  = Join-Path -Path $script:RepositoryRoot -ChildPath 'debug.keystore'
    }

    if ([string]::IsNullOrWhiteSpace($ProjectId) -and (Test-Path -LiteralPath $paths.GoogleServices)) {
        $googleServices = Get-Content -LiteralPath $paths.GoogleServices -Raw | ConvertFrom-Json
        $ProjectId = [string](Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $googleServices -Name 'project_info') -Name 'project_id')
    }
    $dotEnv = Read-DotEnv -Path $paths.DotEnv
    if ([string]::IsNullOrWhiteSpace($SdmProjectId)) {
        $SdmProjectId = [string](Get-PropertyValue -InputObject $dotEnv -Name 'NEST_SDM_PROJECT_ID' -Default '')
        if ($SdmProjectId -eq 'YOUR_DEVICE_ACCESS_PROJECT_ID') {
            $SdmProjectId = ''
        }
    }

    return [pscustomobject]@{
        ProjectId            = $ProjectId
        SdmProjectId         = $SdmProjectId
        Region               = $Region
        FirestoreLocation    = $script:DefaultFirestoreLocation
        FirestoreDatabaseId  = $FirestoreDatabaseId
        PackageName          = Get-AndroidApplicationId -RepositoryRoot $script:RepositoryRoot
        ServiceName          = "$Prefix-push-relay"
        RelayServiceAccount  = "$Prefix-relay-sa"
        InvokerServiceAccount = "$Prefix-pubsub-invoker"
        SubscriptionName     = "$Prefix-doorbell"
        RequiredApi          = $script:RequiredApi
        RelayProjectRole     = $script:RelayProjectRole
        RequiredGitHubSecret = $script:RequiredGitHubSecret
        RequiredGitHubVariable = $script:RequiredGitHubVariable
        LegacyGitHubSecret   = $script:LegacyGitHubSecret
        GitHubRepositorySetting = $script:GitHubRepositorySetting
        GitHubMainRuleset    = $script:GitHubMainRuleset
        SdmPublisherMember   = $script:SdmPublisherMember
        Paths                = $paths
    }
}

function Get-DuplicateRelaySubscription {
    <#
    .SYNOPSIS
        Finds subscriptions, other than the managed one, that push the same topic to the relay.
    .DESCRIPTION
        Pub/Sub delivers a copy of every message to each subscription, so a second one sends every ring to the relay twice. Cloud Run serves a service at more than one URL, so a match is any run.app host named for the service, at the relay's push path.
    .PARAMETER Subscription
        Subscriptions as returned by gcloud pubsub subscriptions list.
    .PARAMETER Topic
        The full topic name.
    .PARAMETER ServiceName
        The relay's Cloud Run service name.
    .PARAMETER KeepName
        The short name of the subscription the scripts manage.
    .EXAMPLE
        Get-DuplicateRelaySubscription -Subscription $list -Topic $topic -ServiceName 'nestinstant-push-relay' -KeepName 'nestinstant-doorbell'
    #>
    [CmdletBinding()]
    param(
        [AllowEmptyCollection()]
        [object[]]$Subscription = @(),

        [Parameter(Mandatory)]
        [string]$Topic,

        [Parameter(Mandatory)]
        [string]$ServiceName,

        [Parameter(Mandatory)]
        [string]$KeepName
    )

    $relayEndpoint = "^https://$([regex]::Escape($ServiceName))-[^/]+\.run\.app/pubsub-push$"
    foreach ($candidate in $Subscription) {
        $name = [string](Get-PropertyValue -InputObject $candidate -Name 'name' -Default '')
        if ($name.Split('/')[-1] -eq $KeepName) {
            continue
        }
        if ((Get-PropertyValue -InputObject $candidate -Name 'topic') -ne $Topic) {
            continue
        }
        $endpoint = [string](Get-PropertyValue -InputObject (Get-PropertyValue -InputObject $candidate -Name 'pushConfig') -Name 'pushEndpoint' -Default '')
        if ($endpoint -match $relayEndpoint) {
            $candidate
        }
    }
}

function Write-NestInstantResult {
    <#
    .SYNOPSIS
        Writes the object every script reports for a resource or check.
    .PARAMETER Resource
        What was checked or changed.
    .PARAMETER Status
        The outcome, such as Created, Updated, Unchanged, Pass, Warn, or Fail.
    .PARAMETER Detail
        A short explanation.
    .EXAMPLE
        Write-NestInstantResult -Resource 'Firestore rules' -Status Unchanged
    #>
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)]
        [string]$Resource,

        [Parameter(Mandatory)]
        [string]$Status,

        [string]$Detail = ''
    )

    [pscustomobject]@{
        PSTypeName = 'NestInstant.Result'
        Resource   = $Resource
        Status     = $Status
        Detail     = $Detail
    }
}

Export-ModuleMember -Function @(
    'ConvertTo-CertificateHash',
    'ConvertTo-NormalizedText',
    'Get-AndroidApplicationId',
    'Get-AndroidOAuthClient',
    'Get-DuplicateRelaySubscription',
    'Get-GcpAccessToken',
    'Get-GitHubRepository',
    'Get-KeystoreFingerprint',
    'Get-NestInstantGitHubDrift',
    'Get-NestInstantGitHubVariable',
    'Get-PropertyValue',
    'Get-RelaySourceHash',
    'Invoke-GCloud',
    'Invoke-GcpRest',
    'Invoke-NativeCommand',
    'Write-NestInstantResult',
    'Read-DotEnv',
    'Resolve-NestInstantConfiguration',
    'Set-DotEnvValue',
    'Set-FileContentIfChanged',
    'Test-ObjectSubset',
    'Wait-GcpOperation'
)
