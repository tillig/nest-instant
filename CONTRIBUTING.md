# Contributing & Infrastructure Setup Runbook

This guide documents all Google Cloud, Firebase, Google Device Access, Cloud Run push relay, Pub/Sub, IAM, Android signing, and GitHub Actions configuration required to build, run, and recreate **NestInstant** from scratch.

If the Google Cloud or Firebase project ever needs to be deleted and recreated, or if you are consolidating everything into a single dedicated GCP/Firebase project (such as `tillig-nest-instant`), you can run the automated idempotent script **`scripts/setup-gcp.ps1`** or follow the manual sections below.

---

## Automated Idempotent Setup Script (`scripts/setup-gcp.ps1`)

Instead of clicking through every Console screen manually, run **`scripts/setup-gcp.ps1`** from a PowerShell terminal where `gcloud` is installed and logged in (`gcloud auth login`):

```powershell
.\scripts\setup-gcp.ps1 `
  -TargetProjectId "tillig-nest-instant" `
  -SdmProjectId "<your-device-access-uuid>" `
  -ReleaseSha1 "<your-release-keystore-sha1>"
```

*(If `.env` already has `NEST_SDM_PROJECT_ID` or `my-upload-key.jks` is in the repo root, the script auto-detects them.)*

The script is **resilient and idempotent**—it inspects existing resources before creating anything new, and performs all of the following:
1. Removes NestInstant's Firebase Android app (`immediate=true`), old named Firestore database, and cross-project IAM bindings from `gen-lang-client-0924208083` (without deleting the default project itself).
2. Enables all required GCP/Firebase APIs in `tillig-nest-instant`.
3. Ensures Firebase + Firestore Native (`(default)`) exist in `tillig-nest-instant` and deploys `firestore.rules`.
4. Registers `com.aistudio.nestinstant.xrtkqz` + your release/debug SHA-1 fingerprints and regenerates `app/google-services.json` and `app/src/main/res/values/firebase_applet_config.xml`.
5. Creates/reuses `nestinstant-relay-sa` and `nestinstant-pubsub-invoker` service accounts, deploys `/backend/relay` to Cloud Run (`--min-instances=0 --no-allow-unauthenticated`), and creates or updates the `nestinstant-doorbell` Pub/Sub Push subscription with OIDC auth, `10m` retention, and `Never expire`.

> **Note:** Google Auth Platform consent screen (`Testing` + `Test users`), **Custom URI scheme** toggle, and enabling the **Google** provider under Firebase **Authentication → Sign-in method** are flagged cleanly at the end of the script if not yet enabled (Google does not expose a `gcloud` command for OAuth consent screens).

Companion scripts in `scripts/`:
- **`scripts/setup-github-secrets.ps1`** — Uses the GitHub CLI (`gh`) to set or verify the CI release secrets (`NEST_SDM_PROJECT_ID`, `NEST_OAUTH_CLIENT_ID`, `RELEASE_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_PASSWORD`) and validates your keystore password locally via `keytool`.
- **`scripts/test-gcp-wiring.ps1`** — Verifies local Firebase config, IAM bindings, Pub/Sub Push OIDC config, private Cloud Run health + Firestore `(default)` query probes, live `pushRegistrations` count, and optionally (`-TriggerLivePush`) sends a synthetic chime through Pub/Sub to your phone.

---

## Architecture Overview (Zero-Cost Production Push)

NestInstant delivers background doorbell ring notifications even when the Android app is closed:

```text
Nest Doorbell Chime
  └─▶ Google SDM Topic (e.g., projects/tillig-nest-instant/topics/nest-events or projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>)
        └─▶ Pub/Sub Push Subscription (OIDC-authenticated)
              └─▶ Cloud Run Relay (/backend/relay, Node.js 22, min-instances=0)
                    ├─▶ Queries Firestore pushRegistrations where cameraIds array-contains deviceId & alertsEnabled == true
                    └─▶ Sends high-priority data-only FCM push to matching device tokens
                          └─▶ Android NestFirebaseMessagingService
                                ├─ Verifies local Nest session + cached camera ownership + freshness + dedup
                                ├─ Fetches event snapshot (if supported by doorbell)
                                └─ Posts "Doorbell Rings" notification
```

Android clients **never** poll Google Cloud Pub/Sub directly and **never** hold Pub/Sub credentials. Each phone registers only its own `(userId, fcmToken, cameraIds, alertsEnabled)` document in Cloud Firestore under strict zero-trust security rules (`firestore.rules`).

---

## Upgrade Checklist (If Migrating From the Older Pub/Sub Pull Setup)

If you already set up the earlier phone-side Pub/Sub polling version, apply these exact changes:

1. **Remove**:
   - Delete `NEST_PUBSUB_SUBSCRIPTION` from GitHub **Repository secrets** and your local `.env` file.
   - *(Optional cleanup)* Remove per-user **Pub/Sub Subscriber** (`roles/pubsub.subscriber`) IAM bindings from your personal Google account(s)—phones no longer call `pubsub.googleapis.com`.
   - *(Optional cleanup)* Remove `https://www.googleapis.com/auth/pubsub` from Google Auth Platform **Data Access → Scopes** if listed.
2. **Add**:
   - In **Firebase Console** (`tillig-nest-instant`), enable **Google** under **Authentication → Sign-in method**, and add your **release keystore SHA-1** (and SHA-256) to the Android app `com.aistudio.nestinstant.xrtkqz` (the setup script downloads an updated `app/google-services.json` automatically—see Section 4.3).
   - Deploy the Node.js relay in `/backend/relay` to **Google Cloud Run** (Section 6.1) with `FIRESTORE_DATABASE_ID` and `FIREBASE_PROJECT_ID`, and grant its runtime service account Firestore + FCM permissions.
3. **Change**:
   - Switch your Cloud Pub/Sub subscription from **Pull** to **Push** targeting `https://<your-cloud-run-url>/pubsub-push` with OIDC authentication enabled (Section 6.2).
   - Ensure `app/google-services.json` and `app/src/main/res/values/firebase_applet_config.xml` are present in the repository (or provide `GOOGLE_SERVICES_JSON_BASE64` in GitHub Secrets) so GitHub Actions builds succeed.

---

## 1. Fixed App Identifiers & Build Architecture

Do **not** change these identifiers unless you also update Google Cloud OAuth, Firebase Android app config, `AndroidManifest.xml`, and Google Device Access:

| Setting | Value | Where Defined |
| :--- | :--- | :--- |
| Android `applicationId` / Package Name | `com.aistudio.nestinstant.xrtkqz` | `app/build.gradle.kts`, `app/google-services.json` |
| Kotlin / Resource `namespace` | `com.example` | `app/build.gradle.kts` |
| OAuth Redirect URI | `com.aistudio.nestinstant.xrtkqz:/oauth2redirect` | `AndroidManifest.xml`, `NestOAuthManager.kt` |
| Nest OAuth Scope | `https://www.googleapis.com/auth/sdm.service` | `NestOAuthManager.kt` |
| Dedicated GCP & Firebase Project ID | `tillig-nest-instant` | `app/google-services.json` |
| Firestore Database ID | `(default)` | `app/src/main/res/values/firebase_applet_config.xml` |
| Min / Target / Compile SDK | `24` / `36` / `36` | `app/build.gradle.kts` |
| Release Key Alias | `upload` | `app/build.gradle.kts` |
| CI Workflow | `.github/workflows/release.yml` | GitHub Actions |

Build-time configuration values are injected via the **Secrets Gradle Plugin** (`com.google.android.libraries.mapsplatform.secrets-gradle-plugin`), which reads `.env` (gitignored) and falls back to `.env.example`, generating `BuildConfig.*` constants.

---

## 2. Single Unified Google Cloud & Firebase Project (Zero-Cost Hobby Setup)

All NestInstant cloud resources live in a single dedicated GCP/Firebase project (**`tillig-nest-instant`**):

- **Firebase Authentication & Cloud Firestore (`(default)`)**: Spark/free quotas cover Firebase Auth (Google Sign-In is free), FCM (unlimited free pushes), and Firestore (`50K reads / 20K writes / 20K deletes` and `1 GiB` per day free; hobby doorbell sync uses only a few writes per day).
- **Pub/Sub**: 10 GiB/month free per billing account (~$0/month for ~1 KB doorbell chimes).
- **Cloud Run**: 2 million requests/month + 180,000 vCPU-seconds/month free tier; with `--min-instances 0`, idle cost is **$0/month**.
- **Artifact Registry**: 0.5 GB free container storage (delete old container images periodically if deploying repeatedly).

Set a $1 billing budget alert in GCP Billing for peace of mind.

---

## 3. Enable Required Google Cloud APIs

Run `scripts/setup-gcp.ps1` (recommended) or enable in **`tillig-nest-instant`** via **APIs & Services → Library** / `gcloud services enable`:

1. **Smart Device Management API** (`smartdevicemanagement.googleapis.com`) — Lists Nest devices, negotiates WebRTC/RTSP streams, and generates doorbell snapshots.
2. **Cloud Pub/Sub API** (`pubsub.googleapis.com`) — Receives Nest SDM events (via a project topic such as `nest-events` or `sdm-prod`) and pushes them to Cloud Run.
3. **Cloud Run Admin API** (`run.googleapis.com`), **Cloud Build API** (`cloudbuild.googleapis.com`), and **Artifact Registry API** (`artifactregistry.googleapis.com`) — Builds and hosts `/backend/relay`.
4. **Cloud Firestore API** (`firestore.googleapis.com`), **Firebase Management API** (`firebase.googleapis.com`), **Firebase Rules API** (`firebaserules.googleapis.com`), **Identity Toolkit API** (`identitytoolkit.googleapis.com`), and **Firebase Cloud Messaging API** (`fcm.googleapis.com`) — Powers Auth, `pushRegistrations` storage, and FCM delivery.

---

## 4. Google Auth Platform & Firebase Auth Setup

### 4.1 OAuth Consent Screen & Test Users (Testing Mode)

1. In GCP Console, open **Google Auth Platform** (or **APIs & Services → OAuth consent screen**).
2. Set **App name** to `NestInstant`, fill in your support/developer email, and save.
3. Under **Audience**:
   - Set **User type** to **External**.
   - Keep publishing status in **Testing** (no Google app verification review needed for personal/household use).
4. **Add Test Users (CRITICAL)**:
   - Under **Audience → Test users**, click **+ Add users**.
   - Add every Google account email that uses the app.
   - *Any account missing from Test users fails with `Error 403: access_denied`.*
5. Under **Data Access → Scopes**, only **`https://www.googleapis.com/auth/sdm.service`** is required.

### 4.2 Create the Android OAuth 2.0 Client ID (for Nest SDM)

NestInstant uses Authorization Code flow with **PKCE** (`code_challenge_method=S256`) and no `client_secret`:

1. Go to **Google Auth Platform → Clients → + Create client**.
2. Choose **Android**:
   - **Package name**: `com.aistudio.nestinstant.xrtkqz`
   - **SHA-1 certificate fingerprint**: Enter the SHA-1 of your **release upload keystore** (Section 8). *(If running local debug builds, also create a debug Android client with `debug.keystore` SHA-1.)*
   - **Custom URI scheme**: Enabled (`com.aistudio.nestinstant.xrtkqz:/oauth2redirect`).
3. Copy the generated **Client ID** (`*.apps.googleusercontent.com`) → **`NEST_OAUTH_CLIENT_ID`**.

### 4.3 Firebase Authentication & Release SHA-1 (`google-services.json`)

NestInstant uses Jetpack **Credential Manager** (`GetSignInWithGoogleOption` using `R.string.default_web_client_id`) to sign into Firebase Auth so phones can securely manage their own `pushRegistrations` document in Firestore:

1. Open [Firebase Console](https://console.firebase.google.com/) → project **`tillig-nest-instant`**.
2. Go to **Authentication → Sign-in method → Google**, click **Enable**, choose a support email, and save.
3. Go to **Project settings → General → Your apps → `com.aistudio.nestinstant.xrtkqz`**:
   - Ensure the **SHA-1** from your **release upload keystore** (`my-upload-key.jks`) and `debug.keystore` (`CB:7D:2A:8C:C9:42:0B:09:97:50:9A:8D:D0:F9:EA:5A:29:52:39:F2`) are listed (done automatically by `scripts/setup-gcp.ps1`).
   - **CRITICAL**: Without the release keystore SHA-1 registered in Firebase, Google Sign-In / Credential Manager will fail on release APKs signed by GitHub Actions. If you previously created a separate manual Android OAuth Client in Google Auth Platform with the same `(com.aistudio.nestinstant.xrtkqz, release SHA-1)`, delete the duplicate manual client first so Firebase can manage that `(packageName, SHA-1)` OAuth client cleanly (and enable **Custom URI scheme** on the Firebase-managed client).
4. Re-download `google-services.json` into `app/google-services.json` (done automatically by `scripts/setup-gcp.ps1`), and commit it or Base64-encode it into `GOOGLE_SERVICES_JSON_BASE64`.

---

## 5. Google Device Access Console Setup

1. Open [Google Device Access Console](https://console.nest.google.com/device-access) (one-time $5 USD fee per Google account).
2. Create a new project (or open your existing one):
   - Paste **`NEST_OAUTH_CLIENT_ID`** from Section 4.2.
   - Ensure **Events** (Pub/Sub) is **Enabled**.
3. Record:
   - **Project ID** (UUID) → **`NEST_SDM_PROJECT_ID`**.
   - **Pub/Sub Topic**: Either a custom topic in your GCP project (e.g., `projects/tillig-nest-instant/topics/nest-events`) or the SDM-managed topic:
     ```text
     projects/tillig-nest-instant/topics/nest-events
     # or projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>
     ```

---

## 6. Cloud Run Push Relay & Pub/Sub Push Subscription

### 6.1 Deploy `/backend/relay` to Cloud Run (Zero Idle Cost)

`scripts/setup-gcp.ps1` automates all steps in Section 6. To run manually from the repository root with unauthenticated public access **disabled** (only Pub/Sub OIDC tokens are accepted):

```bash
export RELAY_GCP_PROJECT="tillig-nest-instant"
export RELAY_REGION="us-central1"
export FIREBASE_PROJECT_ID="tillig-nest-instant"
export FIRESTORE_DATABASE_ID="(default)"
export RELAY_SA="nestinstant-relay-sa@${RELAY_GCP_PROJECT}.iam.gserviceaccount.com"

gcloud iam service-accounts create nestinstant-relay-sa \
  --project "$RELAY_GCP_PROJECT" \
  --display-name "NestInstant Cloud Run Push Relay"

gcloud run deploy nestinstant-push-relay \
  --project "$RELAY_GCP_PROJECT" \
  --region "$RELAY_REGION" \
  --source backend/relay \
  --service-account "$RELAY_SA" \
  --no-allow-unauthenticated \
  --min-instances 0 \
  --max-instances 3 \
  --memory 256Mi \
  --set-env-vars "FIRESTORE_DATABASE_ID=${FIRESTORE_DATABASE_ID},FIREBASE_PROJECT_ID=${FIREBASE_PROJECT_ID}"
```

#### Grant the Relay Permissions in `tillig-nest-instant`

Because the relay reads Firestore (`pushRegistrations`) and sends FCM messages, grant its dedicated runtime service account least-privilege access:

```bash
gcloud projects add-iam-policy-binding "$FIREBASE_PROJECT_ID" \
  --member="serviceAccount:${RELAY_SA}" \
  --role="roles/datastore.user"

gcloud projects add-iam-policy-binding "$FIREBASE_PROJECT_ID" \
  --member="serviceAccount:${RELAY_SA}" \
  --role="roles/firebasecloudmessaging.admin"
```

*(If your organization uses `roles/firebase.sdkAdminServiceAgent` instead of `firebasecloudmessaging.admin`, either grants `cloudmessaging.messages.create`.)*

### 6.2 Create / Update the Pub/Sub Push Subscription

1. Create a dedicated invoker service account for Pub/Sub push authentication and grant it **`roles/run.invoker`** on the Cloud Run service:
   ```bash
   gcloud iam service-accounts create nestinstant-pubsub-invoker \
     --project "$RELAY_GCP_PROJECT" \
     --display-name "NestInstant Pub/Sub Push Invoker"

   gcloud run services add-iam-policy-binding nestinstant-push-relay \
     --project "$RELAY_GCP_PROJECT" \
     --region "$RELAY_REGION" \
     --member="serviceAccount:nestinstant-pubsub-invoker@${RELAY_GCP_PROJECT}.iam.gserviceaccount.com" \
     --role="roles/run.invoker"
   ```
   Also make sure the Google-managed Pub/Sub service agent (`service-<gcp-project-number>@gcp-sa-pubsub.iam.gserviceaccount.com`) has `roles/iam.serviceAccountTokenCreator` (GCP Console prompts/grants this automatically when setting OIDC push in UI).
2. In **GCP Console → Pub/Sub → Subscriptions**, create a new subscription (or edit your existing `nestinstant-doorbell` subscription):
   - **Cloud Pub/Sub topic**:
     ```text
     projects/tillig-nest-instant/topics/nest-events
     # or projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>
     ```
   - **Delivery type**: **Push**
   - **Endpoint URL**:
     ```text
     https://<your-cloud-run-url>/pubsub-push
     ```
   - **Enable authentication**: **Checked** → select `nestinstant-pubsub-invoker@tillig-nest-instant.iam.gserviceaccount.com`.
   - **Message retention duration**: **`10 minutes`** (automatically expires unacknowledged messages so nothing queues up).
   - **Retain acknowledged messages**: **Unchecked / Off**
   - **Enable dead lettering**: **Unchecked / Off**
   - **Expiration period**: **`Never expire`**
   - **Acknowledgement deadline**: `30` seconds.

### 6.3 Activate the Nest Event Stream (First-Run Gotcha)

Google does not begin publishing events to your configured SDM Pub/Sub topic until **both**:
1. Events are enabled in the Device Access Console and your Pub/Sub push subscription is attached to the topic.
2. A user signs into the app and calls `GET /v1/enterprises/{projectId}/devices` (which NestInstant does automatically on sign-in and pull-to-refresh).

---

## 7. Multi-User Privacy & Firestore Security Rules

Multi-user alert isolation is enforced at **two independent layers**:

1. **Cloud / Firestore Layer**:
   - `firestore.rules` locks down `/pushRegistrations/{registrationId}` so a signed-in user can only read, create, update, or delete their **own** registration documents (`userId == request.auth.uid`), with `cameraIds` bounded to `<= 50` entries and strict field allowlists.
   - Logging out deletes the device's `pushRegistrations` document before signing out of Firebase Auth.
   - The Cloud Run relay queries `pushRegistrations` where `cameraIds array-contains <deviceId>` and `alertsEnabled == true`, sending pushes **only** to tokens registered for that camera ID.
2. **On-Device Android Layer**:
   - FCM messages contain **data only** (`type`, `deviceId`, `eventId`, `timestampMs`, `dedupKey`)—no snapshot URLs or camera names in transit.
   - `NestFirebaseMessagingService` verifies that (a) a Nest session is signed in, (b) `doorbellAlertsEnabled` is enabled, (c) `deviceId` exists in that user's local Room camera cache, and (d) the event is fresh (`<= 2 minutes`) and not duplicated before fetching any snapshot with the device's own OAuth token and showing the notification.

If you recreate the Firebase project from scratch, `scripts/setup-gcp.ps1` deploys `firestore.rules` automatically, or you can deploy with Firebase CLI:

```bash
firebase deploy --only firestore:rules --project tillig-nest-instant
```

---

## 8. Android Release Keystore & GitHub Repository Secrets

Keep `my-upload-key.jks` (alias `upload`) consistent across releases so Obtainium and Android install updates cleanly in place.

```bash
# Generate a new upload keystore only if recreating from scratch
keytool -genkeypair -v \
  -keystore my-upload-key.jks \
  -alias upload \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000

# Inspect SHA-1 / SHA-256 fingerprints (add to BOTH GCP OAuth Client AND Firebase Android App)
keytool -list -v -keystore my-upload-key.jks -alias upload

# Base64-encode for GitHub Actions (macOS: base64 -i my-upload-key.jks | tr -d '\n')
base64 -w 0 my-upload-key.jks
```

### GitHub Repository Secrets (`.github/workflows/release.yml`)

Run **`scripts/setup-github-secrets.ps1`** (uses `gh` CLI) or configure manually under GitHub repository → **Settings → Secrets and variables → Actions → Repository secrets**:

| Secret Name | Required? | Value / Format | Source |
| :--- | :--- | :--- | :--- |
| `NEST_SDM_PROJECT_ID` | **Required** | UUID (`xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx`) | Google Device Access Console → Project ID |
| `NEST_OAUTH_CLIENT_ID` | **Required** | `1234567890-xxxx.apps.googleusercontent.com` | GCP Console → Google Auth Platform → Clients |
| `RELEASE_KEYSTORE_BASE64` | **Required** | Single-line Base64 string of `my-upload-key.jks` | `base64 -w 0 my-upload-key.jks` |
| `KEYSTORE_PASSWORD` | **Required** | Keystore password | Chosen when generating `my-upload-key.jks` |
| `KEY_PASSWORD` | **Required** | Key password for alias `upload` | Chosen when generating `my-upload-key.jks` |
| `GOOGLE_SERVICES_JSON_BASE64` | *Optional* | Single-line Base64 of `app/google-services.json` | Useful if you prefer not to commit updated `google-services.json` |

### How CI Uses These Secrets

`.github/workflows/release.yml` runs on every push to `main`/`master` (or `workflow_dispatch`):
1. Validates the 5 required secrets (plus decodes `GOOGLE_SERVICES_JSON_BASE64` if set, and verifies `app/google-services.json` + `app/src/main/res/values/firebase_applet_config.xml` exist).
2. Writes `.env` with `NEST_SDM_PROJECT_ID` and `NEST_OAUTH_CLIENT_ID` for Secrets Gradle Plugin.
3. Decodes `RELEASE_KEYSTORE_BASE64` into `${{ runner.temp }}/my-upload-key.jks`.
4. Sets release versioning (`versionCode = 2 + github.run_number`, `versionName = 2.0.<run_number>`).
5. Runs Cloud Run relay tests (`node --test backend/relay/test/relay.test.js`) and Android unit/Robolectric tests (`gradle :app:testDebugUnitTest --no-daemon`).
6. Builds the signed release APK (`gradle :app:assembleRelease --no-daemon`), cleans up `.env`, and publishes `NestInstant-v2.0.<run_number>.apk` to **GitHub Releases**.

---

## 9. Local Development & Testing

### Local `.env`

Copy `.env.example` to `.env` in the repository root (gitignored—never commit `.env` or `local.properties`):

```env
NEST_SDM_PROJECT_ID=your-device-access-uuid
NEST_OAUTH_CLIENT_ID=your-client-id.apps.googleusercontent.com
```

### Verification Commands

- **Android JVM & Robolectric tests**:
  ```bash
  gradle :app:testDebugUnitTest --no-daemon
  ```
- **Cloud Run push relay tests (Node 22 built-in test runner)**:
  ```bash
  node --test backend/relay/test/relay.test.js
  ```
- **Firestore Security Rules emulator tests**:
  ```bash
  firebase emulators:exec --only firestore --project demo-test "node --test firestore.test.js"
  ```
- **Debug / Release APK builds**:
  ```bash
  gradle :app:assembleDebug --no-daemon
  gradle :app:assembleRelease --no-daemon
  ```
