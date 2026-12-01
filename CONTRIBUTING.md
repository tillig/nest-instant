# Contributing & Infrastructure Setup Runbook

This guide documents all Google Cloud, Google Device Access, IAM, Pub/Sub, Android signing, and GitHub Actions configuration required to build, run, and recreate **NestInstant** from scratch.

If the Google Cloud project ever needs to be deleted and recreated, following these sections in order restores the full end-to-end setup.

---

## 1. Fixed App Identifiers & Build Architecture

Do **not** change these identifiers unless you also update Google Cloud OAuth, AndroidManifest intent filters, and Google Device Access:

| Setting | Value | Where Defined |
| :--- | :--- | :--- |
| Android `applicationId` / Package Name | `com.aistudio.nestinstant.xrtkqz` | `app/build.gradle.kts` |
| Kotlin / Resource `namespace` | `com.example` | `app/build.gradle.kts` |
| OAuth Redirect URI | `com.aistudio.nestinstant.xrtkqz:/oauth2redirect` | `AndroidManifest.xml`, `NestOAuthManager.kt` |
| OAuth Scopes | `https://www.googleapis.com/auth/sdm.service` and `https://www.googleapis.com/auth/pubsub` | `NestOAuthManager.kt` |
| Min / Target / Compile SDK | `24` / `36` / `36` | `app/build.gradle.kts` |
| Release Key Alias | `upload` | `app/build.gradle.kts` |
| CI Workflow | `.github/workflows/release.yml` | GitHub Actions |

Build-time configuration values are injected via the **Secrets Gradle Plugin** (`com.google.android.libraries.mapsplatform.secrets-gradle-plugin`), which reads `.env` (gitignored) and falls back to `.env.example`, generating `BuildConfig.*` constants.

---

## 2. Create the Google Cloud (GCP) Project

1. Open [Google Cloud Console](https://console.cloud.google.com/).
2. Create a new project (e.g., `nestinstant`).
3. Note the **Project ID** (e.g., `my-nestinstant-gcp`)—you will use this in the Pub/Sub subscription path later.
4. *(Recommended for Pub/Sub)* Link a **Billing Account** to the GCP project. Creating Cloud Pub/Sub resources typically requires billing to be enabled, though Pub/Sub includes **10 GiB/month free** per billing account and Nest doorbell chime messages (~1 KB each) stay at **$0/month** for personal home use. Set a low budget alert (e.g., $1) for peace of mind.

---

## 3. Enable Required Google Cloud APIs

In your GCP project, navigate to **APIs & Services → Library** and enable:

1. **Smart Device Management API** (`smartdevicemanagement.googleapis.com`)
   - Required to list Nest devices, start/extend WebRTC and RTSP live streams, and generate event snapshot images.
2. **Cloud Pub/Sub API** (`pubsub.googleapis.com`)
   - Required for the app to pull and acknowledge real-time doorbell chime events from your Pub/Sub subscription.

*(No Firebase project or `google-services.json` is required for authentication or Pub/Sub—authentication uses Google OAuth 2.0 PKCE + Credential Manager directly, and CI handles missing `google-services.json` gracefully.)*

---

## 4. Google Auth Platform (OAuth Consent Screen, Test Users & Client ID)

### 4.1 Configure OAuth Consent Screen & Audience

1. In GCP Console, open **Google Auth Platform** (or **APIs & Services → OAuth consent screen**).
2. Set **App name** to `NestInstant`, fill in your support/developer email, and save.
3. Under **Audience**:
   - Set **User type** to **External**.
   - Keep publishing status in **Testing** (no Google app verification review needed for personal/household use).
4. **Add Test Users (CRITICAL)**:
   - Under **Audience → Test users**, click **+ Add users**.
   - Add the Google account email(s) that own or have access to the Google Home / Nest cameras.
   - *If an account is missing from Test users while in Testing mode, Google will block sign-in with `Error 403: access_denied`.*
5. Under **Data Access → Scopes**, ensure these scopes are permitted/listed if configuring scopes explicitly:
   - `https://www.googleapis.com/auth/sdm.service`
   - `https://www.googleapis.com/auth/pubsub`

### 4.2 Create the OAuth 2.0 Client ID

NestInstant uses Authorization Code flow with **PKCE** (`code_challenge_method=S256`) and **no `client_secret`** (`client_secret = null` on `/oauth2/v4/token`), plus Jetpack Credential Manager for account selection.

1. Go to **Google Auth Platform → Clients → + Create client**.
2. Choose **Android** as the Application type:
   - **Package name**: `com.aistudio.nestinstant.xrtkqz`
   - **SHA-1 certificate fingerprint**: Enter the SHA-1 fingerprint of your **release upload keystore** (see [Section 7](#7-android-release-keystore)). *(If testing local debug builds with `debug.keystore`, also create a second Android client or update SHA-1 for your debug certificate.)*
   - **Custom URI scheme**: Enable custom URI scheme redirects so `com.aistudio.nestinstant.xrtkqz:/oauth2redirect` is accepted by Google OAuth.
3. Copy the generated **Client ID** (`*.apps.googleusercontent.com`)—this becomes `NEST_OAUTH_CLIENT_ID`.

> **Important:** Whenever you create or replace this OAuth Client ID, you **must** also update the OAuth Client ID registered in the Google Device Access Console (Section 5).

---

## 5. Google Device Access Console Setup

1. Open [Google Device Access Console](https://console.nest.google.com/device-access).
   - Google charges a one-time **$5 USD** Device Access registration fee per Google account (separate from GCP).
2. Create a new project (or open your existing one):
   - Paste the **OAuth Client ID** (`NEST_OAUTH_CLIENT_ID`) from Step 4.2.
   - Enable **Events** (Pub/Sub).
3. Record these two values from the Device Access project summary:
   - **Project ID** (a UUID such as `xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx`) → becomes **`NEST_SDM_PROJECT_ID`**.
   - **Pub/Sub Topic**: Google automatically provisions a topic owned by Google in the format:
     ```text
     projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>
     ```

---

## 6. Cloud Pub/Sub Subscription & IAM Permissions

Google publishes Nest doorbell events to **its own** `sdm-prod` topic (`projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>`). You create a **pull subscription** inside **your** GCP project attached to that topic.

### 6.1 Create the Pull Subscription

1. In your GCP project, go to **Pub/Sub → Subscriptions → Create subscription**.
2. **Subscription ID**: Choose a short name, e.g. `nestinstant-doorbell`.
   - Your full subscription resource path becomes:
     ```text
     projects/<your-gcp-project-id>/subscriptions/nestinstant-doorbell
     ```
     This full path is the value for **`NEST_PUBSUB_SUBSCRIPTION`**.
3. **Select a Cloud Pub/Sub topic**:
   - Choose **Enter topic manually** (cross-project topic) and paste:
     ```text
     projects/sdm-prod/topics/enterprise-<NEST_SDM_PROJECT_ID>
     ```
4. **Delivery type**: Select **Pull** (the app calls `pubsub.googleapis.com/v1/{subscription}:pull` and `:acknowledge` directly using the user's OAuth token).
5. **Recommended retention & expiration settings** (prevents message buildup while keeping the subscription alive):
   - **Message retention duration**: **`10 minutes`** (the Pub/Sub minimum, instead of the 7-day default). Unacknowledged messages expire and are automatically deleted after 10 minutes. *(NestInstant also discards chime events older than 2 minutes and acknowledges all pulled messages while open.)*
   - **Retain acknowledged messages**: **Unchecked / Off** (deletes messages as soon as the app acknowledges them).
   - **Enable dead lettering**: **Unchecked / Off** (drops expired messages cleanly instead of forwarding them to a dead-letter topic).
   - **Expiration period** (for the subscription itself): **`Never expire`** (otherwise Pub/Sub deletes an unused subscription after 31 days without a pull).
   - **Acknowledgement deadline**: `20`–`60` seconds.

### 6.2 IAM Configuration for Pub/Sub

Because NestInstant pulls directly from the Android device using the signed-in user's OAuth access token (not a bundled service-account private key), the signed-in Google account(s) must have permission to consume messages from your subscription:

1. Open your subscription in **Pub/Sub → Subscriptions → `nestinstant-doorbell` → Permissions** tab (or **IAM & Admin → IAM** in your GCP project).
2. Click **Add Principal**.
3. Enter the Google account email(s) of your app user(s) (the same accounts added to OAuth Test Users).
4. Assign the role **Pub/Sub Subscriber** (`roles/pubsub.subscriber`).
   - This grants `pubsub.subscriptions.consume` (pull and acknowledge) with least privilege.
   - *Note: If an account lacks `roles/pubsub.subscriber`, Pub/Sub alert polling returns HTTP `403`.*

### 6.3 Activate the Nest Event Stream (First-Run Gotcha)

Google does not begin publishing events to `projects/sdm-prod/topics/enterprise-...` until **both**:
1. Events are enabled in the Device Access Console and your subscription is attached to the topic.
2. A user signs into the app (granting both `sdm.service` and `pubsub` scopes) and triggers a device list call (`GET /v1/enterprises/{projectId}/devices`), which NestInstant performs automatically on sign-in and refresh.

If you add `NEST_PUBSUB_SUBSCRIPTION` or recreate the GCP project after already signing into the app once, **sign out and reconnect Nest** inside the app so Google issues a fresh token containing the `pubsub` scope.

---

## 7. Android Release Keystore

GitHub Actions signs release APKs with your upload keystore (`my-upload-key.jks`). Keep the same keystore across releases so Obtainium and Android can install updates in place without uninstalling.

### Generate a New Upload Keystore (Only If Recreating)

```bash
keytool -genkeypair -v \
  -keystore my-upload-key.jks \
  -alias upload \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000
```

- Keep the alias exactly **`upload`** (matches `app/build.gradle.kts`).
- Extract its **SHA-1** fingerprint for the GCP Android OAuth Client (Step 4.2):

```bash
keytool -list -v -keystore my-upload-key.jks -alias upload
```

- Encode the keystore to single-line Base64 for GitHub Actions:

```bash
base64 -w 0 my-upload-key.jks
```

*(On macOS, omit `-w 0`: `base64 -i my-upload-key.jks | tr -d '\n'`.)*

> **Note on Keystore Rotation:** If you ever replace `my-upload-key.jks`, update both `RELEASE_KEYSTORE_BASE64` in GitHub Secrets and the SHA-1 fingerprint on the Android OAuth Client in GCP Console, and uninstall the previously installed APK on devices before installing the new signature.

---

## 8. GitHub Repository Secrets & Where Each Value Comes From

Under your GitHub repository → **Settings → Secrets and variables → Actions → Repository secrets**, configure the following secrets used by `.github/workflows/release.yml`:

| Secret Name | Required? | Value / Format | Source |
| :--- | :--- | :--- | :--- |
| `NEST_SDM_PROJECT_ID` | **Required** | UUID (`xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx`) | Google Device Access Console → Project ID |
| `NEST_OAUTH_CLIENT_ID` | **Required** | `1234567890-xxxx.apps.googleusercontent.com` | GCP Console → Google Auth Platform → Clients |
| `NEST_PUBSUB_SUBSCRIPTION` | *Optional* | `projects/<gcp-project-id>/subscriptions/<sub-name>` | GCP Console → Pub/Sub → Subscriptions |
| `RELEASE_KEYSTORE_BASE64` | **Required** | Single-line Base64 string of `my-upload-key.jks` | `base64 -w 0 my-upload-key.jks` (Section 7) |
| `KEYSTORE_PASSWORD` | **Required** | Keystore password | Chosen when generating `my-upload-key.jks` |
| `KEY_PASSWORD` | **Required** | Key password for alias `upload` | Chosen when generating `my-upload-key.jks` |

### How CI Uses These Secrets

`.github/workflows/release.yml` runs on every push to `main`/`master` (or manual `workflow_dispatch`):

1. Validates that the 5 required secrets are non-empty.
2. Writes `.env` with `NEST_SDM_PROJECT_ID`, `NEST_OAUTH_CLIENT_ID`, and (when present) `NEST_PUBSUB_SUBSCRIPTION` so Secrets Gradle Plugin bakes them into `BuildConfig`.
3. Decodes `RELEASE_KEYSTORE_BASE64` into `${{ runner.temp }}/my-upload-key.jks`.
4. Sets release versioning (`versionCode = 2 + github.run_number`, `versionName = 2.0.<run_number>`).
5. Runs unit/Robolectric tests (`gradle :app:testDebugUnitTest --no-daemon`).
6. Builds the signed release APK (`gradle :app:assembleRelease --no-daemon`).
7. Deletes `.env` (`if: always()`) and publishes `NestInstant-v2.0.<run_number>.apk` to **GitHub Releases**.

---

## 9. Local Development & Testing

### Local `.env`

1. Copy `.env.example` to `.env` in the repository root (`.env` is gitignored—never commit it):
   ```env
   NEST_SDM_PROJECT_ID=your-device-access-uuid
   NEST_OAUTH_CLIENT_ID=your-client-id.apps.googleusercontent.com
   NEST_PUBSUB_SUBSCRIPTION=projects/your-gcp-project/subscriptions/your-sub
   ```
2. Do **not** create or commit `local.properties` with secrets; all app secrets are managed via `.env` / BuildConfig.

### Useful Gradle Commands

Use system `gradle` (the repo does not rely on `./gradlew` in container builds):

- **Run all JVM & Robolectric unit tests**:
  ```bash
  gradle :app:testDebugUnitTest --no-daemon
  ```
- **Build debug APK**:
  ```bash
  gradle :app:assembleDebug --no-daemon
  ```
- **Build release APK locally** (with `KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_PASSWORD` env vars set):
  ```bash
  gradle :app:assembleRelease --no-daemon
  ```
