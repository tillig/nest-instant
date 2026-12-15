BeforeAll {
    Import-Module -Name (Join-Path -Path $PSScriptRoot -ChildPath '..' -AdditionalChildPath 'NestInstant.psm1') -Force
}

Describe 'ConvertTo-CertificateHash' {
    It 'Normalizes keytool output to the form Firebase stores' {
        ConvertTo-CertificateHash -Fingerprint 'CB:7D:2A:8C' | Should -Be 'cb7d2a8c'
    }
}

Describe 'Get-PropertyValue' {
    It 'Returns the default for a missing property under strict mode' {
        Get-PropertyValue -InputObject ([pscustomobject]@{ a = 1 }) -Name 'b' -Default 'x' | Should -Be 'x'
    }

    It 'Reads dictionaries as well as objects' {
        Get-PropertyValue -InputObject @{ a = 1 } -Name 'a' | Should -Be 1
    }
}

Describe 'Set-DotEnvValue' {
    It 'Replaces existing keys, keeps other lines, and reports no change on a second run' {
        $path = Join-Path -Path $TestDrive -ChildPath '.env'
        Set-Content -LiteralPath $path -Value @('# comment', 'NEST_SDM_PROJECT_ID=old', 'OTHER=1')

        Set-DotEnvValue -Path $path -Value @{ NEST_SDM_PROJECT_ID = 'new'; NEST_OAUTH_CLIENT_ID = 'client' } | Should -BeTrue
        Get-Content -LiteralPath $path | Should -Be @('# comment', 'NEST_SDM_PROJECT_ID=new', 'OTHER=1', 'NEST_OAUTH_CLIENT_ID=client')
        Set-DotEnvValue -Path $path -Value @{ NEST_SDM_PROJECT_ID = 'new' } | Should -BeFalse
    }
}

Describe 'Set-FileContentIfChanged' {
    It 'Ignores line-ending differences' {
        $path = Join-Path -Path $TestDrive -ChildPath 'file.txt'
        Set-FileContentIfChanged -Path $path -Content "a`r`nb" | Should -BeTrue
        Set-FileContentIfChanged -Path $path -Content "a`nb" | Should -BeFalse
    }
}

Describe 'Get-RelaySourceHash' {
    BeforeEach {
        $relay = Join-Path -Path $TestDrive -ChildPath 'relay'
        New-Item -ItemType Directory -Path (Join-Path -Path $relay -ChildPath 'src') -Force | Out-Null
        New-Item -ItemType Directory -Path (Join-Path -Path $relay -ChildPath 'test') -Force | Out-Null
        Set-Content -LiteralPath (Join-Path -Path $relay -ChildPath 'src' -AdditionalChildPath 'index.js') -Value 'one'
    }

    It 'Fits a Cloud Run label and ignores tests' {
        $before = Get-RelaySourceHash -Path $relay
        $before | Should -Match '^[0-9a-f]{40}$'
        Set-Content -LiteralPath (Join-Path -Path $relay -ChildPath 'test' -AdditionalChildPath 'a.test.js') -Value 'x'
        Get-RelaySourceHash -Path $relay | Should -Be $before
    }

    It 'Changes when source changes' {
        $before = Get-RelaySourceHash -Path $relay
        Set-Content -LiteralPath (Join-Path -Path $relay -ChildPath 'src' -AdditionalChildPath 'index.js') -Value 'two'
        Get-RelaySourceHash -Path $relay | Should -Not -Be $before
    }
}

Describe 'Get-AndroidOAuthClient' {
    It 'Returns only Android clients for the package' {
        $json = @'
{
  "client": [
    {
      "client_info": { "android_client_info": { "package_name": "com.example.app" } },
      "oauth_client": [
        { "client_id": "1-android", "client_type": 1, "android_info": { "certificate_hash": "AABB" } },
        { "client_id": "1-web", "client_type": 3 }
      ]
    },
    {
      "client_info": { "android_client_info": { "package_name": "com.other" } },
      "oauth_client": [ { "client_id": "2-android", "client_type": 1 } ]
    }
  ]
}
'@ | ConvertFrom-Json
        $clients = @(Get-AndroidOAuthClient -GoogleServices $json -PackageName 'com.example.app')
        $clients.Count | Should -Be 1
        $clients[0].ClientId | Should -Be '1-android'
        $clients[0].CertificateHash | Should -Be 'aabb'
    }
}

Describe 'Resolve-NestInstantConfiguration' {
    It 'Reads the package name from the Gradle build' {
        (Resolve-NestInstantConfiguration -ProjectId 'p' -SdmProjectId 's').PackageName | Should -Be 'com.aistudio.nestinstant.xrtkqz'
    }
}

Describe 'Test-ObjectSubset' {
    It 'Ignores fields GitHub adds that the desired state does not set' {
        $actual = '{ "enforcement": "active", "id": 7, "conditions": { "ref_name": { "include": ["~DEFAULT_BRANCH"], "exclude": [] } } }' | ConvertFrom-Json
        $expected = [ordered]@{ enforcement = 'active'; conditions = [ordered]@{ ref_name = [ordered]@{ include = @('~DEFAULT_BRANCH'); exclude = @() } } }

        Test-ObjectSubset -Expected $expected -Actual $actual | Should -BeTrue
    }

    It 'Detects a changed value, a missing field, and an extra array item' {
        $actual = '{ "enforcement": "disabled", "allowed_merge_methods": ["squash", "merge"] }' | ConvertFrom-Json

        Test-ObjectSubset -Expected ([ordered]@{ enforcement = 'active' }) -Actual $actual | Should -BeFalse
        Test-ObjectSubset -Expected ([ordered]@{ name = 'x' }) -Actual $actual | Should -BeFalse
        Test-ObjectSubset -Expected ([ordered]@{ allowed_merge_methods = @('squash') }) -Actual $actual | Should -BeFalse
    }

    It 'Matches a one-item array, which ConvertFrom-Json returns as an array' {
        $actual = '{ "allowed_merge_methods": ["squash"], "bypass_actors": [] }' | ConvertFrom-Json

        Test-ObjectSubset -Expected ([ordered]@{ allowed_merge_methods = @('squash'); bypass_actors = @() }) -Actual $actual | Should -BeTrue
    }
}

Describe 'Get-NestInstantGitHubVariable' {
    It 'Reads public build values, skipping placeholders and normalizing line endings' {
        $envPath = Join-Path -Path $TestDrive -ChildPath '.env'
        $jsonPath = Join-Path -Path $TestDrive -ChildPath 'google-services.json'
        Set-Content -LiteralPath $envPath -Value @('NEST_SDM_PROJECT_ID=sdm-1', 'NEST_OAUTH_CLIENT_ID=YOUR_GOOGLE_OAUTH_CLIENT_ID')
        [System.IO.File]::WriteAllText($jsonPath, "{`r`n  `"a`": 1`r`n}`r`n")

        $values = Get-NestInstantGitHubVariable -DotEnvPath $envPath -GoogleServicesPath $jsonPath

        $values['NEST_SDM_PROJECT_ID'] | Should -Be 'sdm-1'
        $values.Contains('NEST_OAUTH_CLIENT_ID') | Should -BeFalse
        $values['GOOGLE_SERVICES_JSON'] | Should -Be "{`n  `"a`": 1`n}"
    }
}

Describe 'Get-DuplicateRelaySubscription' {
    It 'Finds other subscriptions pushing the topic to either relay URL, and nothing else' {
        $topic = 'projects/p/topics/nest-events'
        $relay = 'https://nestinstant-push-relay-abc123-uc.a.run.app/pubsub-push'
        $subscriptions = @(
            @{ Name = 'nestinstant-doorbell'; Topic = $topic; Endpoint = $relay }
            @{ Name = 'nest-events-sub'; Topic = $topic; Endpoint = 'https://nestinstant-push-relay-815264745616.us-central1.run.app/pubsub-push' }
            @{ Name = 'other-topic'; Topic = 'projects/p/topics/other'; Endpoint = $relay }
            @{ Name = 'other-service'; Topic = $topic; Endpoint = 'https://someone-else-abc123-uc.a.run.app/pubsub-push' }
            @{ Name = 'pull'; Topic = $topic; Endpoint = '' }
        ) | ForEach-Object {
            [pscustomobject]@{
                name       = "projects/p/subscriptions/$($_.Name)"
                topic      = $_.Topic
                pushConfig = [pscustomobject]@{ pushEndpoint = $_.Endpoint }
            }
        }

        $found = @(Get-DuplicateRelaySubscription -Subscription $subscriptions -Topic $topic -ServiceName 'nestinstant-push-relay' -KeepName 'nestinstant-doorbell')

        $found.name | Should -Be @('projects/p/subscriptions/nest-events-sub')
    }
}
