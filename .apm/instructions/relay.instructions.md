---
name: relay
description: >-
  Conventions for the Node.js Cloud Run relay that turns Nest Pub/Sub
  events into FCM doorbell pushes.
applyTo: "backend/**/*.js"
---

# Push Relay

The relay runs on Node.js 22 as CommonJS, depends only on `firebase-admin`, and is tested with the built-in `node:test` runner. Keep it that way. Every dependency adds cold-start time, and a cold start delays a doorbell alert.

- Pub/Sub treats any 2xx response as an acknowledgment and redelivers on anything else. Return non-2xx only for transient failures where a retry can still deliver a fresh alert. Acknowledge malformed, stale, and non-chime events.
- Write one structured JSON log line per chime that records the device, the number of matching registrations, and the FCM success and failure counts. Cloud Logging reads the `severity` and `message` fields. Never log FCM tokens.
- Keep request handling in `createRelayHandler` with its dependencies injected, so tests run without Google credentials.
- Validate every field read from a Pub/Sub message. The payload comes from Google, but the push endpoint is reachable from the internet behind OIDC.
