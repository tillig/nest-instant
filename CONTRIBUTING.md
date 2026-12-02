# Contributing & Infrastructure Setup Runbook

This guide documents all Google Cloud, Firebase, Google Device Access, Cloud Run push relay, Pub/Sub, IAM, Android signing, and GitHub Actions configuration required to build, run, and recreate **NestInstant** from scratch.

If the Google Cloud or Firebase project ever needs to be deleted and recreated, following these sections in order restores the full end-to-end setup.

---

## Architecture Overview (Zero-Cost Production Push)

NestInstant delivers background doorbell ring notifications even when the Android app is closed:

```text
Nest Doorbell Chime
  └─▶ Google SDM Topic (projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>)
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
   - In **Firebase Console** (`gen-lang-client-0924208083`), enable **Google** under **Authentication → Sign-in method**, and add your **release keystore SHA-1** (and SHA-256) to the Android app `com.aistudio.nestinstant.xrtkqz` (download an updated `app/google-services.json` if needed—see Section 4.3).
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
| Firebase Project ID | `gen-lang-client-0924208083` (Project `#213901028365`) | `app/google-services.json` |
| Firestore Database ID | `ai-studio-android-nestinst-96bf11a6-f40e-4236-a2f7-fd8f07bc199c` | `app/src/main/res/values/firebase_applet_config.xml` |
| Min / Target / Compile SDK | `24` / `36` / `36` | `app/build.gradle.kts` |
| Release Key Alias | `upload` | `app/build.gradle.kts` |
| CI Workflow | `.github/workflows/release.yml` | GitHub Actions |

Build-time configuration values are injected via the **Secrets Gradle Plugin** (`com.google.android.libraries.mapsplatform.secrets-gradle-plugin`), which reads `.env` (gitignored) and falls back to `.env.example`, generating `BuildConfig.*` constants.

---

## 2. Google Cloud & Firebase Projects (Zero-Cost Hobby Setup)

Two logical resources are involved:

1. **Firebase Project (`gen-lang-client-0924208083`)** — Already provisioned with Firebase Authentication, Cloud Firestore (named database `ai-studio-android-nestinst-96bf11a6-f40e-4236-a2f7-fd8f07bc199c`), and Firebase Cloud Messaging (FCM).
   - **Cost**: Spark/free quotas cover FCM (unlimited free pushes), Firebase Auth (Google Sign-In is free), and Firestore (`50K reads / 20K writes / 20K deletes` per day free; hobby doorbell sync uses only a few writes per day).
2. **Google Cloud Project for Device Access, Pub/Sub & Cloud Run** — Can be your existing Nest GCP project (recommended so you don't recreate Device Access) or the same project if unified:
   - **Pub/Sub**: 10 GiB/month free per billing account (~$0/month for ~1 KB doorbell chimes).
   - **Cloud Run**: 2 million requests/month + 180,000 vCPU-seconds/month free tier; with `--min-instances 0`, idle cost is **$0/month**.
   - **Artifact Registry**: 0.5 GB free container storage (delete old container images periodically if deploying repeatedly).

Set a $1 billing budget alert in GCP Billing for peace of mind.

---

## 3. Enable Required Google Cloud APIs

In your GCP project (and Firebase project if separate), enable via **APIs & Services → Library** (or `gcloud services enable`):

1. **Smart Device Management API** (`smartdevicemanagement.googleapis.com`) — Lists Nest devices, negotiates WebRTC/RTSP streams, and generates doorbell snapshots.
2. **Cloud Pub/Sub API** (`pubsub.googleapis.com`) — Receives Nest `sdm-prod` events and pushes them to Cloud Run.
3. **Cloud Run Admin API** (`run.googleapis.com`), **Cloud Build API** (`cloudbuild.googleapis.com`), and **Artifact Registry API** (`artifactregistry.googleapis.com`) — Builds and hosts `/backend/relay`.
4. **Cloud Firestore API** (`firestore.googleapis.com`) & **Firebase Cloud Messaging API** (`fcm.googleapis.com`) — Enabled in Firebase project `gen-lang-client-0924208083` so the relay can read `pushRegistrations` and send FCM messages.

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

1. Open [Firebase Console](https://console.firebase.google.com/) → project **`gen-lang-client-0924208083`**.
2. Go to **Authentication → Sign-in method → Google**, click **Enable**, choose a support email, and save.
3. Go to **Project settings → General → Your apps → `com.aistudio.nestinstant.xrtkqz`**:
   - Click **Add fingerprint** and add the **SHA-1** (and **SHA-256**) from your **release upload keystore** (`my-upload-key.jks`).
   - *(The debug SHA-1 `CB:7D:2A:8C:C9:42:0B:09:97:50:9A:8D:D0:F9:EA:5A:29:52:39:F2` is already registered for debug builds.)*
   - **CRITICAL**: Without the release keystore SHA-1 registered in Firebase, Google Sign-In / Credential Manager will fail on release APKs signed by GitHub Actions.
4. Re-download `google-services.json` into `app/google-services.json` (and commit it, or Base64-encode it into the optional `GOOGLE_SERVICES_JSON_BASE64` GitHub secret).

---

## 5. Google Device Access Console Setup

1. Open [Google Device Access Console](https://console.nest.google.com/device-access) (one-time $5 USD fee per Google account).
2. Create a new project (or open your existing one):
   - Paste **`NEST_OAUTH_CLIENT_ID`** from Section 4.2.
   - Ensure **Events** (Pub/Sub) is **Enabled**.
3. Record:
   - **Project ID** (UUID) → **`NEST_SDM_PROJECT_ID`**.
   - **Pub/Sub Topic**:
     ```text
     projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>
     ```

---

## 6. Cloud Run Push Relay & Pub/Sub Push Subscription

### 6.1 Deploy `/backend/relay` to Cloud Run (Zero Idle Cost)

From the repository root, deploy the lightweight Node.js 22 relay (`backend/relay/`) with unauthenticated public access **disabled** (only Pub/Sub OIDC tokens are accepted):

```bash
export RELAY_GCP_PROJECT="<your-gcp-project-id>"
export RELAY_REGION="us-central1"
export FIREBASE_PROJECT_ID="gen-lang-client-0924208083"
export FIRESTORE_DATABASE_ID="ai-studio-android-nestinst-96bf11a6-f40e-4236-a2f7-fd8f07bc199c"

gcloud run deploy nestinstant-push-relay \
  --project "$RELAY_GCP_PROJECT" \
  --region "$RELAY_REGION" \
  --source backend/relay \
  --no-allow-unauthenticated \
  --min-instances 0 \
  --max-instances 3 \
  --memory 256Mi \
  --set-env-vars "FIRESTORE_DATABASE_ID=${FIRESTORE_DATABASE_ID},FIREBASE_PROJECT_ID=${FIREBASE_PROJECT_ID}"
```

Note the Cloud Run **Service URL** printed at the end (e.g. `https://nestinstant-push-relay-xxxx-uc.a.run.app`) and the **runtime Service Account** used by Cloud Run (default: `<project-number>-compute@developer.gserviceaccount.com`, or create a dedicated service account `nestinstant-relay@...`).

#### Grant the Relay Permissions on Firebase Project `gen-lang-client-0924208083`

Because the relay reads Firestore (`pushRegistrations`) and sends FCM messages on `gen-lang-client-0924208083`, grant that Cloud Run runtime service account least-privilege access on **`gen-lang-client-0924208083`**:

```bash
export RELAY_SA="<your-cloud-run-service-account-email>"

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
   - **Cloud Pub/Sub topic** *(Enter manually)*:
     ```text
     projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>
     ```
   - **Delivery type**: **Push**
   - **Endpoint URL**:
     ```text
     https://<your-cloud-run-url>/pubsub-push
     ```
   - **Enable authentication**: **Checked** → select `nestinstant-pubsub-invoker@<your-gcp-project-id>.iam.gserviceaccount.com`.
   - **Message retention duration**: **`10 minutes`** (automatically expires unacknowledged messages so nothing queues up).
   - **Retain acknowledged messages**: **Unchecked / Off**
   - **Enable dead lettering**: **Unchecked / Off**
   - **Expiration period**: **`Never expire`**
   - **Acknowledgement deadline**: `30` seconds.

### 6.3 Activate the Nest Event Stream (First-Run Gotcha)

Google does not begin publishing events to `projects/sdm-prod/topics/enterprise-...` until **both**:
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

If you recreate the Firebase project from scratch, deploy `firestore.rules` with Firebase CLI:

```bash
firebase deploy --only firestore:rules --project gen-lang-client-0924208083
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

Configure under GitHub repository → **Settings → Secrets and variables → Actions → Repository secrets**:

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
