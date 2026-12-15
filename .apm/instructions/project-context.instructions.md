---
name: project-context
description: >-
  Orients an agent in NestInstant: what the app is for, how the pieces fit,
  how to build and test, and the constraints every change must respect.
applyTo: "**"
---

# NestInstant Project Context

NestInstant is a personal Android app for Google Nest cameras and doorbells. It exists for two things, and every change is judged against them:

1. Opening the app shows live video from every camera as fast as the Nest API allows.
2. A doorbell ring produces a notification on a locked phone in a pocket, with the app closed.

A change that makes either of these slower or less reliable is a regression, however much it cleans up.

## How the Pieces Fit

- `app/` is the Android client: Kotlin, Jetpack Compose, Material 3. It signs in through Nest Partner Connections (OAuth with PKCE), calls the Smart Device Management (SDM) API directly, and streams with WebRTC or Media3 RTSP.
- `backend/relay/` is a Node.js Cloud Run service. SDM publishes device events to Pub/Sub, Pub/Sub pushes them to the relay, and the relay sends a data-only FCM message to every phone registered for that device in Firestore.
- `firestore.rules` restricts each signed-in Firebase user to their own `pushRegistrations` documents. The relay uses the Admin SDK and bypasses the rules.
- `scripts/` holds PowerShell that provisions and validates the Google Cloud, Firebase, and GitHub configuration. It is the only supported way to change cloud configuration, so the setup can be rebuilt in a new project.

## Build and Test

- Android unit and Robolectric tests: `./gradlew :app:testDebugUnitTest`
- Relay tests: `node --test backend/relay/test/relay.test.js`
- Firestore rules tests: `firebase emulators:exec --only firestore --project demo-test "node --test firestore.test.js"`

Build configuration comes from `.env` (copy `.env.example`) through the Secrets Gradle Plugin, plus `app/google-services.json`, which `scripts/` downloads. Neither is committed.

## Constraints

- Phones install GitHub releases through Obtainium. Merging to `main` does not publish one; running the release workflow on `main` by hand builds, signs, and publishes everything merged so far. Work on a branch and merge through a pull request.
- Do not change the application ID `com.aistudio.nestinstant.xrtkqz`. The OAuth clients, the Firebase app, the Device Access project, and in-place updates on installed phones all depend on it. The `com.example` namespace is historical and harmless.
- Keep the signing configuration and its "Do not remove or modify" comments in `app/build.gradle.kts`. Google AI Studio needs them to build the project.
- Never commit secrets: `.env`, keystores, keystore passwords, or OAuth tokens. Never log access tokens, refresh tokens, authorization codes, or FCM tokens.
- Read the actual SDM, Firebase, or Android documentation before relying on a limit, quota, or behavior. Guessed timeouts and guessed API behavior caused most of this project's past bugs.
