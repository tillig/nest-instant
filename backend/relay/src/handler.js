"use strict";

const {
  DEFAULT_MAX_EVENT_AGE_MS,
  parseDoorbellChimePushBody,
  isFreshChimeEvent,
} = require("./parser");

const MAX_BODY_BYTES = 1024 * 1024;
const UNREGISTERED_CODES = new Set([
  "messaging/registration-token-not-registered",
  "messaging/invalid-registration-token",
]);

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let totalBytes = 0;
    req.on("data", (chunk) => {
      totalBytes += chunk.length;
      if (totalBytes > MAX_BODY_BYTES) {
        const err = new Error("Payload too large");
        err.statusCode = 413;
        req.destroy();
        reject(err);
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      const raw = Buffer.concat(chunks).toString("utf8").trim();
      if (!raw) {
        resolve({});
        return;
      }
      try {
        resolve(JSON.parse(raw));
      } catch {
        const err = new Error("Invalid JSON body");
        err.statusCode = 400;
        reject(err);
      }
    });
    req.on("error", reject);
  });
}

function sendJson(res, statusCode, payload) {
  res.writeHead(statusCode, { "Content-Type": "application/json" });
  res.end(JSON.stringify(payload));
}

// Cloud Logging parses one JSON object per stdout line and reads `severity` and `message`.
function structuredLog(severity, message, fields = {}) {
  console.log(JSON.stringify({ severity, message, ...fields }));
}

// One key per ring, so the phone shows one notification however many thread updates arrive.
function dedupKeyFor(chime) {
  const ring = chime.threadId || chime.sessionId || chime.messageId || chime.eventId || String(chime.timestampMs);
  return `${chime.deviceId}:${ring}`;
}

function createRelayHandler({
  db,
  messaging,
  maxEventAgeMs = DEFAULT_MAX_EVENT_AGE_MS,
  nowFn = () => Date.now(),
  log = structuredLog,
}) {
  return async function handleRequest(req, res) {
    try {
      const urlPath = (req.url || "/").split("?")[0];

      if (req.method === "GET" && (urlPath === "/" || urlPath === "/health" || urlPath === "/healthz")) {
        sendJson(res, 200, { status: "ok" });
        return;
      }

      if (req.method !== "POST" || (urlPath !== "/pubsub-push" && urlPath !== "/")) {
        sendJson(res, 404, { error: "Not found" });
        return;
      }

      let body;
      try {
        body = await readJsonBody(req);
      } catch (err) {
        // Pub/Sub redelivers anything not acknowledged, and a malformed body never gets better.
        log("WARNING", "Acknowledging unreadable push body", { error: err.message });
        res.writeHead(204).end();
        return;
      }
      const nowMs = nowFn();
      const chime = parseDoorbellChimePushBody(body, nowMs);

      if (!chime) {
        // Acknowledge non-chime SDM events (motion, person, keepalive) so Pub/Sub does not retry them.
        res.writeHead(204).end();
        return;
      }

      if (!isFreshChimeEvent(chime.timestampMs, nowMs, maxEventAgeMs)) {
        log("WARNING", "Dropping stale chime", {
          deviceId: chime.deviceId,
          ageMs: nowMs - chime.timestampMs,
        });
        res.writeHead(204).end();
        return;
      }

      const snapshot = await db
        .collection("pushRegistrations")
        .where("cameraIds", "array-contains", chime.deviceId)
        .get();

      const tokenToRefs = new Map();
      snapshot.docs.forEach((doc) => {
        const data = doc.data() || {};
        if (data.alertsEnabled !== true) return;
        const token = typeof data.fcmToken === "string" ? data.fcmToken.trim() : "";
        if (!token) return;
        if (!tokenToRefs.has(token)) {
          tokenToRefs.set(token, []);
        }
        tokenToRefs.get(token).push(doc.ref);
      });

      const tokens = Array.from(tokenToRefs.keys());
      if (tokens.length === 0) {
        log("WARNING", "Chime has no registered phones", {
          deviceId: chime.deviceId,
          registrations: snapshot.docs.length,
        });
        res.writeHead(204).end();
        return;
      }

      const fcmMessage = {
        tokens,
        data: {
          type: "doorbell_chime",
          deviceId: chime.deviceId,
          eventId: chime.eventId,
          timestampMs: String(chime.timestampMs),
          dedupKey: dedupKeyFor(chime),
        },
        android: {
          priority: "high",
          // Matches the app's freshness window; a later alert is dropped on the phone anyway.
          ttl: maxEventAgeMs,
        },
      };

      const batchResult = await messaging.sendEachForMulticast(fcmMessage);

      const cleanupPromises = [];
      batchResult.responses.forEach((resp, idx) => {
        if (!resp.success && resp.error && UNREGISTERED_CODES.has(resp.error.code)) {
          const deadToken = tokens[idx];
          const refs = tokenToRefs.get(deadToken) || [];
          refs.forEach((ref) => {
            cleanupPromises.push(
              ref.delete().catch((err) =>
                log("WARNING", "Failed deleting stale registration", { error: err.message })
              )
            );
          });
        }
      });
      if (cleanupPromises.length > 0) {
        await Promise.all(cleanupPromises);
      }

      const failures = batchResult.responses.filter((r) => !r.success);
      log(failures.length > 0 ? "WARNING" : "INFO", "Chime relayed", {
        deviceId: chime.deviceId,
        // How long the event took to reach the relay, and how long the relay took to send it.
        // Together with the phone's own timing, these locate delay in an alert.
        receivedAgeMs: nowMs - chime.timestampMs,
        handledMs: nowFn() - nowMs,
        tokens: tokens.length,
        successCount: tokens.length - failures.length,
        failureCount: failures.length,
        errors: failures.map((r) => r.error?.code),
        removedRegistrations: cleanupPromises.length,
      });

      res.writeHead(204).end();
    } catch (err) {
      const status = err?.statusCode || 500;
      log("ERROR", "Relay error", { error: err?.stack || String(err) });
      sendJson(res, status, { error: err?.message || "Internal error" });
    }
  };
}

module.exports = {
  createRelayHandler,
};
