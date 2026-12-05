"use strict";

const CHIME_EVENT_KEY = "sdm.devices.events.DoorbellChime.Chime";
const DEFAULT_MAX_EVENT_AGE_MS = 120_000;

/**
 * Decodes standard or URL-safe Base64 UTF-8 payloads sent by Google Cloud Pub/Sub.
 */
function decodeBase64Utf8(encoded) {
  if (typeof encoded !== "string" || encoded.trim().length === 0) {
    return null;
  }
  try {
    const normalized = encoded.replace(/-/g, "+").replace(/_/g, "/");
    return Buffer.from(normalized, "base64").toString("utf8");
  } catch {
    return null;
  }
}

/**
 * Extracts a Nest SDM DoorbellChime.Chime event from a Pub/Sub Push request body.
 * Returns null if the message is not a DoorbellChime.Chime event (e.g., Motion/Person or ping).
 */
function parseDoorbellChimePushBody(pushBody, nowMs = Date.now()) {
  if (!pushBody || typeof pushBody !== "object") return null;
  const message = pushBody.message;
  if (!message || typeof message !== "object") return null;

  const decodedText = decodeBase64Utf8(message.data);
  if (!decodedText) return null;

  let root;
  try {
    root = JSON.parse(decodedText);
  } catch {
    return null;
  }

  const resourceUpdate = root && root.resourceUpdate;
  if (!resourceUpdate || typeof resourceUpdate.name !== "string") {
    return null;
  }

  const resourceName = resourceUpdate.name.trim();
  const lastSlash = resourceName.lastIndexOf("/");
  const deviceId = lastSlash >= 0 ? resourceName.slice(lastSlash + 1).trim() : resourceName;
  if (!deviceId) return null;

  const events = resourceUpdate.events;
  if (!events || typeof events !== "object") return null;

  const chimeObj = events[CHIME_EVENT_KEY];
  if (!chimeObj || typeof chimeObj !== "object") return null;

  const eventId =
    (typeof chimeObj.eventId === "string" && chimeObj.eventId.trim()) ||
    (typeof root.eventId === "string" && root.eventId.trim()) ||
    "";

  const rawTimestamp =
    (typeof root.timestamp === "string" && root.timestamp.trim()) ||
    (typeof message.publishTime === "string" && message.publishTime.trim()) ||
    null;

  let timestampMs = nowMs;
  if (rawTimestamp) {
    const parsedMs = Date.parse(rawTimestamp);
    if (!Number.isNaN(parsedMs)) {
      timestampMs = parsedMs;
    }
  }

  // Device Access resends a chime in every update to its event thread (STARTED, UPDATED,
  // ENDED), each as a new Pub/Sub message with a new eventId. The thread and session IDs stay
  // the same, so they identify the ring.
  const threadId = typeof root.eventThreadId === "string" ? root.eventThreadId.trim() : "";
  const sessionId = typeof chimeObj.eventSessionId === "string" ? chimeObj.eventSessionId.trim() : "";

  return {
    deviceId,
    resourceName,
    eventId,
    threadId,
    sessionId,
    timestampMs,
    messageId: typeof message.messageId === "string" ? message.messageId : "",
  };
}

function isFreshChimeEvent(timestampMs, nowMs = Date.now(), maxAgeMs = DEFAULT_MAX_EVENT_AGE_MS) {
  return nowMs - timestampMs <= maxAgeMs;
}

module.exports = {
  CHIME_EVENT_KEY,
  DEFAULT_MAX_EVENT_AGE_MS,
  decodeBase64Utf8,
  parseDoorbellChimePushBody,
  isFreshChimeEvent,
};
