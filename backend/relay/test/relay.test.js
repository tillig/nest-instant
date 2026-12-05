"use strict";

const { test } = require("node:test");
const assert = require("node:assert/strict");
const { EventEmitter } = require("node:events");
const { createRelayHandler } = require("../src/handler");

function createMockReq(method, url, bodyObj) {
  const emitter = new EventEmitter();
  emitter.method = method;
  emitter.url = url;
  process.nextTick(() => {
    if (bodyObj !== undefined) {
      const payload = typeof bodyObj === "string" ? bodyObj : JSON.stringify(bodyObj);
      emitter.emit("data", Buffer.from(payload, "utf8"));
    }
    emitter.emit("end");
  });
  return emitter;
}

function createMockRes() {
  return {
    statusCode: null,
    headers: {},
    body: "",
    writeHead(status, headers = {}) {
      this.statusCode = status;
      this.headers = headers;
      return this;
    },
    end(chunk = "") {
      this.body += chunk;
    },
  };
}

function makePushBody(sdmEventObj, messageId = "msg-1", publishTime = "2026-12-02T20:00:00.000Z") {
  const encoded = Buffer.from(JSON.stringify(sdmEventObj), "utf8").toString("base64");
  return {
    message: {
      data: encoded,
      messageId,
      publishTime,
    },
  };
}

test("GET /health returns 200 ok", async () => {
  const handler = createRelayHandler({ db: {}, messaging: {} });
  const req = createMockReq("GET", "/health");
  const res = createMockRes();
  await handler(req, res);
  assert.equal(res.statusCode, 200);
  assert.deepEqual(JSON.parse(res.body), { status: "ok" });
});

test("POST /pubsub-push acknowledges non-chime motion events without querying Firestore", async () => {
  let queried = false;
  const handler = createRelayHandler({
    db: {
      collection() {
        queried = true;
        throw new Error("Should not query");
      },
    },
    messaging: {},
  });

  const body = makePushBody({
    timestamp: "2026-12-02T20:00:00.000Z",
    resourceUpdate: {
      name: "enterprises/p1/devices/door-1",
      events: {
        "sdm.devices.events.CameraMotion.Motion": { eventId: "evt-m1" },
      },
    },
  });

  const res = createMockRes();
  await handler(createMockReq("POST", "/pubsub-push", body), res);
  assert.equal(res.statusCode, 204);
  assert.equal(queried, false);
});

test("POST /pubsub-push drops stale chime events older than 120 seconds", async () => {
  let queried = false;
  const nowMs = Date.parse("2026-12-02T20:05:00.000Z");
  const handler = createRelayHandler({
    log: () => {},
    nowFn: () => nowMs,
    db: {
      collection() {
        queried = true;
        throw new Error("Should not query");
      },
    },
    messaging: {},
  });

  const body = makePushBody({
    timestamp: "2026-12-02T20:00:00.000Z", // 5 minutes old
    resourceUpdate: {
      name: "enterprises/p1/devices/door-1",
      events: {
        "sdm.devices.events.DoorbellChime.Chime": { eventId: "evt-old" },
      },
    },
  });

  const res = createMockRes();
  await handler(createMockReq("POST", "/pubsub-push", body), res);
  assert.equal(res.statusCode, 204);
  assert.equal(queried, false);
});

test("POST /pubsub-push fans out high-priority data FCM only to enabled owners and cleans dead tokens", async () => {
  const deletedDocIds = [];
  let sentPayload = null;
  let capturedWhere = null;

  const mockDocs = [
    {
      data: () => ({ fcmToken: "token-alice-1", alertsEnabled: true }),
      ref: { id: "doc1", async delete() { deletedDocIds.push("doc1"); } },
    },
    {
      data: () => ({ fcmToken: "token-paused", alertsEnabled: false }),
      ref: { id: "doc2", async delete() { deletedDocIds.push("doc2"); } },
    },
    {
      data: () => ({ fcmToken: "token-dead-1", alertsEnabled: true }),
      ref: { id: "doc3", async delete() { deletedDocIds.push("doc3"); } },
    },
  ];

  const db = {
    collection(name) {
      assert.equal(name, "pushRegistrations");
      return {
        where(field, op, value) {
          capturedWhere = [field, op, value];
          return {
            async get() {
              return { docs: mockDocs };
            },
          };
        },
      };
    },
  };

  const messaging = {
    async sendEachForMulticast(msg) {
      sentPayload = msg;
      return {
        responses: [
          { success: true },
          { success: false, error: { code: "messaging/registration-token-not-registered" } },
        ],
      };
    },
  };

  const nowMs = Date.parse("2026-12-02T20:00:05.000Z");
  const logs = [];
  const handler = createRelayHandler({
    nowFn: () => nowMs,
    db,
    messaging,
    log: (severity, message, fields) => logs.push({ severity, message, ...fields }),
  });

  const body = makePushBody({
    timestamp: "2026-12-02T20:00:00.000Z",
    resourceUpdate: {
      name: "enterprises/p1/devices/door-front-99",
      events: {
        "sdm.devices.events.DoorbellChime.Chime": { eventId: "evt-live-99" },
      },
    },
  }, "pubsub-msg-99");

  const res = createMockRes();
  await handler(createMockReq("POST", "/pubsub-push", body), res);

  assert.equal(res.statusCode, 204);
  assert.deepEqual(capturedWhere, ["cameraIds", "array-contains", "door-front-99"]);
  assert.deepEqual(sentPayload.tokens, ["token-alice-1", "token-dead-1"]);
  assert.equal(sentPayload.android.priority, "high");
  assert.deepEqual(sentPayload.data, {
    type: "doorbell_chime",
    deviceId: "door-front-99",
    eventId: "evt-live-99",
    timestampMs: String(Date.parse("2026-12-02T20:00:00.000Z")),
    dedupKey: "door-front-99:pubsub-msg-99",
  });
  assert.deepEqual(deletedDocIds, ["doc3"]);
  assert.equal(sentPayload.android.ttl, 120_000);
  const relayed = logs.find((l) => l.message === "Chime relayed");
  assert.equal(relayed.deviceId, "door-front-99");
  assert.equal(relayed.receivedAgeMs, 5_000);
  assert.equal(relayed.handledMs, 0);
  assert.equal(relayed.successCount, 1);
  assert.deepEqual(relayed.errors, ["messaging/registration-token-not-registered"]);
  assert.ok(!JSON.stringify(logs).includes("token-alice-1"), "FCM tokens must never be logged");
});

test("POST /pubsub-push acknowledges a malformed body so Pub/Sub does not redeliver it", async () => {
  const handler = createRelayHandler({ db: {}, messaging: {}, log: () => {} });
  const res = createMockRes();
  await handler(createMockReq("POST", "/pubsub-push", "{not json"), res);
  assert.equal(res.statusCode, 204);
});

test("POST /pubsub-push logs a warning when no phone is registered for the doorbell", async () => {
  const logs = [];
  const nowMs = Date.parse("2026-12-02T20:00:05.000Z");
  const handler = createRelayHandler({
    nowFn: () => nowMs,
    db: {
      collection() {
        return { where() { return { async get() { return { docs: [] }; } }; } };
      },
    },
    messaging: {
      async sendEachForMulticast() {
        throw new Error("Should not send");
      },
    },
    log: (severity, message, fields) => logs.push({ severity, message, ...fields }),
  });

  const body = makePushBody({
    timestamp: "2026-12-02T20:00:00.000Z",
    resourceUpdate: {
      name: "enterprises/p1/devices/door-unregistered",
      events: { "sdm.devices.events.DoorbellChime.Chime": { eventId: "evt-1" } },
    },
  });
  const res = createMockRes();
  await handler(createMockReq("POST", "/pubsub-push", body), res);

  assert.equal(res.statusCode, 204);
  assert.deepEqual(logs, [{
    severity: "WARNING",
    message: "Chime has no registered phones",
    deviceId: "door-unregistered",
    registrations: 0,
  }]);
});

test("POST /pubsub-push gives every message in one event thread the same dedup key", async () => {
  const sent = [];
  const nowMs = Date.parse("2026-12-02T20:00:05.000Z");
  const handler = createRelayHandler({
    nowFn: () => nowMs,
    log: () => {},
    db: {
      collection() {
        return {
          where() {
            return {
              async get() {
                return { docs: [{ data: () => ({ fcmToken: "tok", alertsEnabled: true }), ref: {} }] };
              },
            };
          },
        };
      },
    },
    messaging: {
      async sendEachForMulticast(msg) {
        sent.push(msg.data.dedupKey);
        return { responses: [{ success: true }] };
      },
    },
  });

  for (const [state, eventId, messageId] of [["STARTED", "e1", "m1"], ["UPDATED", "e2", "m2"], ["ENDED", "e3", "m3"]]) {
    const body = makePushBody({
      eventId,
      timestamp: "2026-12-02T20:00:00.000Z",
      eventThreadId: "thread-7",
      eventThreadState: state,
      resourceUpdate: {
        name: "enterprises/p1/devices/door-1",
        events: { "sdm.devices.events.DoorbellChime.Chime": { eventId, eventSessionId: "session-7" } },
      },
    }, messageId);
    await handler(createMockReq("POST", "/pubsub-push", body), createMockRes());
  }

  assert.deepEqual(sent, ["door-1:thread-7", "door-1:thread-7", "door-1:thread-7"]);
});
