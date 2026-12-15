# Contributing

NestInstant is an Android app plus a small Cloud Run relay that turns Nest doorbell events into push notifications. Everything outside the APK is provisioned by the scripts in `scripts/`, so the whole setup can be rebuilt in a new Google Cloud project or GitHub repository.

## How a Doorbell Alert Travels

```mermaid
sequenceDiagram
    participant Phone as NestInstant app
    participant Firestore as Firestore pushRegistrations
    participant Doorbell
    participant SDM as Device Access
    participant PubSub as Pub/Sub subscription
    participant Relay as Cloud Run relay
    participant FCM as Firebase Cloud Messaging

    Note over Phone,Firestore: Once, after sign-in
    Phone->>Firestore: Register FCM token and owned camera IDs
    Note over Doorbell,Phone: Every ring
    Doorbell->>SDM: Chime
    SDM->>PubSub: Publish DoorbellChime event
    PubSub->>Relay: POST /pubsub-push with OIDC token
    Relay->>Firestore: Find phones registered for the device
    Relay->>FCM: High-priority data message
    FCM->>Phone: Wake NestFirebaseMessagingService
    Phone->>Phone: Check ownership and freshness, then notify
```

The Nest sign-in requests `openid email` along with the Nest scope, and the app uses the resulting Google ID token to sign into Firebase for the registration, so the user signs in once.

## Consoles

The deployment's manual steps link straight to the right page for your project. For everything else:

- [Google Cloud console](https://console.cloud.google.com/), including [OAuth clients](https://console.cloud.google.com/auth/clients), the [OAuth audience](https://console.cloud.google.com/auth/audience), [Cloud Run](https://console.cloud.google.com/run), [Pub/Sub subscriptions](https://console.cloud.google.com/cloudpubsub/subscription/list), and the [relay logs](https://console.cloud.google.com/logs/query)
- [Firebase console](https://console.firebase.google.com/), for Authentication sign-in providers, the Android app and its signing certificates, Firestore, and Cloud Messaging
- [Device Access Console](https://console.nest.google.com/device-access), for the Smart Device Management project, its OAuth client ID, and its Pub/Sub topic
- [Nest partner connections](https://nestservices.google.com/partnerconnections), to see or revoke which cameras the app can access

## Setting Up a Project

Prerequisites: PowerShell 7, `gcloud` signed in with `gcloud auth login`, `gh` signed in, and a JDK for `keytool`.

1. Create a Google Cloud project and a Device Access project. Turn on Pub/Sub events in the Device Access project.
1. Put the release keystore at `my-upload-key.jks` in the repository root, or pass `-KeystorePath`. Create one with `keytool -genkeypair -keystore my-upload-key.jks -alias upload -keyalg RSA -keysize 2048 -validity 10000` only if you have never published a build, because installed phones only accept updates signed by the same key.
1. Run the deployment, which also validates everything it built:

   ```powershell
   ./scripts/Deploy-NestInstant.ps1 -ProjectId my-project -SdmProjectId <device-access-id> -KeystorePassword (Read-Host -AsSecureString)
   ```

1. Do the manual steps it lists. Google has no API for the OAuth audience, the custom URI scheme setting on the Android client, or the client ID in the Device Access project. Run the deployment again afterward. It always repeats the reminder to confirm those settings, but every other step should be gone.
1. Publish the configuration to GitHub Actions. The release keystore and its passwords become secrets. Everything else is already public inside the APK, so it becomes readable variables that `Test-NestInstant.ps1` can compare with your local build. It also protects `main`, which then accepts only squash-merged pull requests whose `Test` job passed:

   ```powershell
   ./scripts/Set-NestInstantGitHubConfiguration.ps1 -KeystorePassword (Read-Host -AsSecureString)
   ```

Rerun either script at any time. Each reports every resource as created, updated, or unchanged, and corrects anything that drifted. `-WhatIf` shows what would change. To move off an old project, add `-RemoveFromProjectId` to the deployment.

## Diagnosing Missed Alerts

`./scripts/Test-NestInstant.ps1` validates without changing anything. `-Check Push` shows whether any phone is registered, whether the relay can reach Firestore, and what the relay logged for recent rings. `-SendTestChime` sends a real notification to registered phones.

The relay is configured to stay within Google Cloud's free tier, so it scales to zero and most rings start it cold, which delays the alert by the time the relay takes to start. If budget allows, two settings in `scripts/Deploy-NestInstant.ps1` shorten that: `--cpu-boost` speeds up each cold start and is billed only while starting, and `--min-instances=1` keeps one instance warm and removes cold starts entirely, at the cost of an always-on instance. The relay log's `receivedAgeMs` and `handledMs` show how much of an alert's delay the relay accounts for.

On the phone, Settings > Share diagnostic log sends a timestamped log of camera startup steps, doorbell pushes, and why any push was ignored, without tokens. The same lines appear in `adb logcat` under `NestInstant/*` tags. Settings shows a message under Doorbell notifications if the phone could not register for alerts.

## Building and Testing

Copy `.env.example` to `.env`, or let the deployment write it, then:

```bash
./gradlew :app:testDebugUnitTest
node --test backend/relay/test/relay.test.js
```

The Firestore rules tests need the [Firebase CLI](https://firebase.google.com/docs/cli) and the rules testing library:

```bash
npm install --no-save @firebase/rules-unit-testing
firebase emulators:exec --only firestore --project demo-test "node --test firestore.test.js"
```

Pull requests run the Android, relay, and script tests. Merging to `main` builds, signs, and publishes a GitHub release that phones install through Obtainium.

## AI Instructions

Agent instructions for Claude and Gemini are generated by [APM](https://github.com/microsoft/apm) from `.apm/instructions/`. Edit those, then regenerate with `apm install && apm compile --clean`. Never edit `AGENTS.md`, `CLAUDE.md`, `GEMINI.md`, or `.claude/rules/` by hand.
