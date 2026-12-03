---
name: kotlin-android
description: >-
  Kotlin and Android conventions for the NestInstant app, focused on the
  lifecycle and coroutine mistakes that break streaming and notifications.
applyTo: "**/*.kt,**/*.kts"
---

# Kotlin and Android

Follow the official Kotlin style (`kotlin.code.style=official`) and `.editorconfig`. Add dependencies only through `gradle/libs.versions.toml`.

## Coroutines and Lifecycle

- Work started from a system callback must finish before the callback returns, or be handed to something the system keeps alive. `FirebaseMessagingService` and `BroadcastReceiver` are torn down when their callback returns, so fire-and-forget coroutines launched there are canceled before they run.
- `runCatching` around a suspend call catches `CancellationException`. Rethrow it, or catch specific exceptions instead.
- Inject dispatchers, clocks, and timeouts so tests run without real delays.
- Do not start network or disk work on the launch path in `Application.onCreate` or the first composition when it can wait or run concurrently.

## Streaming

- Startup time is the product. Show cached cameras immediately and start every stream concurrently, within the SDM rate limits.
- Derive timeouts and retry delays from measured SDM and WebRTC behavior, and document the source. A timeout that is too short costs more than one that is too long: each retry is another SDM command against the rate limit.
- Stream state must not depend on whether a video surface is on screen. A camera scrolled out of view is still live.
- Release WebRTC sessions and ExoPlayers when the app stops, and tell SDM to stop the stream so it does not count against the camera.

## Notifications

- A high-priority FCM message must end in a visible notification. Android lowers the priority of apps whose high-priority messages do not, and then delays their messages until the phone wakes.
- A notification channel's sound, importance, and vibration cannot be changed after the channel is created. Create a channel with a new ID to change them.
- Log why every incoming push was dropped, without tokens, so a missed alert can be diagnosed from `adb logcat`.

## Compose and State

- `NestInstantViewModel` owns all app state. Screens are functions of `NestInstantUiState` plus callbacks, and hold only transient UI state such as a selected tab.
- Give interactive and asserted elements a `testTag`.

## Tests

Tests live in `app/src/test` and run on the JVM with Robolectric. Every behavior change gets a test that fails without it.
