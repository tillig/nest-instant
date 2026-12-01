# NestInstant

**NestInstant** is a lightweight, fast-launching Android viewer for Google Nest cameras and doorbells. It opens directly into live camera streams with minimal startup delay—no smart-home clutter, slow menu trees, or unnecessary waiting.

---

## Features

- **Instant Multi-Camera Dashboard**: Automatically connects all online Nest cameras and doorbells as soon as the app opens, placing your pinned camera or doorbell in the top hero view and additional cameras in a grid below.
- **Low-Latency WebRTC & RTSP Streaming**: Uses peer-to-peer WebRTC for modern Nest cameras/doorbells and low-buffer Media3 RTSP playback for legacy Nest cameras (selectable in Settings).
- **Automatic Recovery & Rate-Limit Protection**:
  - A built-in **5-second startup watchdog** retries stalled streams automatically instead of spinning indefinitely.
  - Respects Google HTTP 429 `Retry-After` headers and backs off automatically so feeds recover without manual intervention.
  - Supports **pull-to-refresh** on the camera grid at any time.
- **Full-Screen View with Pan & Zoom**:
  - Tap any camera feed to open full-screen mode.
  - Defaults to **Fit** (shows the entire widescreen frame without cropping).
  - Toggle to **Fill** to zoom into the viewport, then drag with your finger to pan horizontally or vertically across cropped areas.
  - Tap the video to hide or show on-screen controls.
- **Audio, Volume & Two-Way Talk**:
  - Hardware volume buttons automatically adjust **media volume** (`STREAM_MUSIC`) while viewing cameras.
  - Toggle speaker mute per camera, or tap the microphone button on supported WebRTC cameras/doorbells for two-way talk.
- **Picture-in-Picture (PiP) & Home Screen Shortcut**:
  - Float a live feed over other apps using Picture-in-Picture.
  - Long-press the NestInstant app icon on your Android launcher and drag **Doorbell Live** to your home screen for one-tap instant access to your pinned doorbell.
- **Live Doorbell Ring Notifications**:
  - When paired with Google Cloud Pub/Sub, NestInstant posts high-priority doorbell alerts with the doorbell's name, an attached snapshot image (on supported doorbell models), and one-tap deep linking straight into that doorbell's live stream.
- **Camera Status Indicators**: Displays battery percentage and charging status on battery-powered models, plus clear offline overlays when a camera is unreachable.

---

## Installing NestInstant (Consumer Guide)

### Requirements

- **Android 7.0 (API 24)** or newer
- A **Google account** linked to your Google Home / Nest devices (with access authorized for the app's Device Access project)
- A signed release APK from this repository's **GitHub Releases** (built with the project's Google Device Access and OAuth configuration)

### Option 1: Automatic Updates with Obtainium (Recommended)

[Obtainium](https://obtainium.imranr.dev/) keeps the app updated automatically whenever a new APK is published to GitHub Releases.

1. Install **Obtainium** on your Android phone.
2. Open Obtainium and tap **Add App**.
3. Paste the URL of this GitHub repository into **App Source URL**.
4. Leave the source set to **GitHub** (latest release APK) and tap **Add**.
5. Tap **Install** and allow Android to install apps from Obtainium when prompted.

### Option 2: Manual Install from GitHub Releases

1. Open this repository's **Releases** page on your Android device.
2. Under the latest release, download the `NestInstant-v*.apk` file.
3. Open the downloaded `.apk` file and grant **Install unknown apps** permission to your browser/files app if prompted.

---

## Using the App

### First-Time Sign-In

1. Launch **NestInstant** and tap **Connect Google Nest**.
2. Choose your Google account when prompted.
3. In the Google Nest Partner Connections screen, toggle **on** access for the cameras and doorbells you want to view and approve permissions.
4. When returned to NestInstant, your cameras appear on the dashboard and begin streaming automatically.

### Everyday Controls

- **Open Full Screen**: Tap directly on any camera's live video feed.
- **Fit / Fill & Pan**: In full-screen mode, tap the expand/fit icon in the bottom control bar to switch between **Fit** and **Fill**. When zoomed in (**Fill**), drag your finger across the screen to pan around the image.
- **Pin Priority Camera**: On any secondary camera tile in the grid, tap the **pin** icon in the bottom button row to promote it to the top hero slot.
- **Audio & Two-Way Talk**: Use the speaker button on a tile or in full screen to unmute audio, and use your phone's volume rocker to adjust media volume. Tap the microphone button on supported WebRTC cameras to speak through the camera.
- **Picture-in-Picture**: Tap the PiP icon on a camera tile or in full-screen mode to pop the stream into a floating window.

### Settings & Notifications

Tap the **gear icon** in the top-right corner of the dashboard to open **Streaming & Account**:

- **Prefer WebRTC over RTSP**: Keep enabled for the fastest startup on modern Nest cameras; disable to force RTSP on compatible legacy models.
- **Mute audio on start**: Starts streams muted so checking a camera doesn't unexpectedly play loud audio or cause mic feedback.
- **RTSP playback buffer**: Choose between `100 ms` (lowest latency), `150 ms` (balanced), or `400 ms` (extra stability on weaker Wi-Fi) for legacy RTSP cameras.
- **Doorbell Notifications**:
  - Tap **Enable Doorbell Notifications** (Android 13+) or **Configure Phone Notification Settings** to open Android's notification channel controls (`Doorbell Rings`) and customize sound, vibration, or lock-screen behavior.
  - Tap **Send Test Doorbell Alert** to verify your phone shows heads-up notifications properly.
  - Toggle **Live Pub/Sub listener (while open)** to receive real doorbell ring notifications while the app is open, and use **Test Pub/Sub Connection** to verify connectivity. *(If the build did not preconfigure a Pub/Sub subscription via `NEST_PUBSUB_SUBSCRIPTION`, you can also enter and save a subscription path directly here.)*
- **Show streaming diagnostics**: Displays protocol tags (`WebRTC` / `RTSP`) and handshake/first-frame latency metrics on camera cards.

---

## Known Limitations (Google Nest API)

Because NestInstant uses Google's official Smart Device Management (SDM) API without scraping or private endpoints, a few Google platform limits apply:

- **No Familiar Face Names**: Google's Nest SDM API does not expose Familiar Face recognition labels to third-party apps, so doorbell notifications identify the doorbell name rather than recognized visitor names.
- **Doorbell Alert Thumbnails Depend on Camera Model**: Legacy RTSP doorbells (such as Nest Hello) support snapshot image generation (`CameraEventImage.GenerateImage`) for notification thumbnails. Newer battery and WebRTC-only doorbells do not provide event snapshot images through Google's SDM API.
- **Background Wake When App Is Closed**: Built-in Pub/Sub polling runs cleanly with zero backend servers while NestInstant is open. Waking a closed phone from deep sleep to show a doorbell alert requires an external push relay (such as a Google Cloud Function forwarding Pub/Sub messages to Firebase Cloud Messaging).

---

## Building, Hosting & Infrastructure

If you want to fork this project, run your own Google Cloud / Device Access backend, or configure GitHub Actions CI builds, see **[CONTRIBUTING.md](CONTRIBUTING.md)**.
