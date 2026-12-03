const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_123";
const BOB_UID = "bob_uid_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user: cannot read, list, create, update, or delete pushRegistrations", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const ref = unauthDb.collection("pushRegistrations").doc("alice_device_1");

  await assertFails(ref.get());
  await assertFails(unauthDb.collection("pushRegistrations").where("userId", "==", ALICE_UID).get());
  await assertFails(
    ref.set({
      userId: ALICE_UID,
      fcmToken: "fcm_token_abc",
      cameraIds: ["doorbell_1"],
      alertsEnabled: true,
      platform: "android",
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Authenticated owner: get before create, valid Kotlin-aligned create, filtered query, partial update, and delete succeed; unfiltered query fails", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = aliceDb.collection("pushRegistrations");
  const ref = col.doc(`${ALICE_UID}_pixel_9`);
  const created = new Date(Date.now() - 5000);

  // First-time device check (docRef.get() before docRef.set()) must succeed for owner
  const initialSnap = await assertSucceeds(ref.get());
  if (initialSnap.exists) {
    throw new Error("Expected initial snapshot not to exist yet");
  }

  // Non-owner must NOT be allowed to probe non-existent uid-prefixed docs either
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection("pushRegistrations").doc(`${ALICE_UID}_pixel_9`).get());

  await assertSucceeds(
    ref.set({
      userId: ALICE_UID,
      fcmToken: "fcm_token_valid_123456",
      cameraIds: ["doorbell_front", "cam_yard"],
      alertsEnabled: true,
      platform: "android",
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertSucceeds(ref.get());
  await assertSucceeds(col.where("userId", "==", ALICE_UID).get());
  await assertFails(col.get());

  await assertSucceeds(
    ref.update({
      fcmToken: "fcm_token_rotated_789",
      cameraIds: ["doorbell_front"],
      alertsEnabled: false,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertSucceeds(ref.delete());
});

test("Cross-user isolation: Bob cannot read, query, create for Alice, update, or delete Alice's registration", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("pushRegistrations").doc("alice_device").set({
      userId: ALICE_UID,
      fcmToken: "alice_secret_fcm_token",
      cameraIds: ["alice_doorbell"],
      alertsEnabled: true,
      platform: "android",
      createdAt: new Date(Date.now() - 10000),
      updatedAt: new Date(Date.now() - 10000),
    });
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const aliceRef = bobDb.collection("pushRegistrations").doc("alice_device");

  await assertFails(aliceRef.get());
  await assertFails(bobDb.collection("pushRegistrations").where("userId", "==", ALICE_UID).get());
  await assertFails(
    bobDb.collection("pushRegistrations").doc("forged_doc").set({
      userId: ALICE_UID,
      fcmToken: "bob_token",
      cameraIds: ["alice_doorbell"],
      alertsEnabled: true,
      platform: "android",
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(
    aliceRef.update({
      alertsEnabled: false,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(aliceRef.delete());
});

test("Hardened guards: rejects ghost fields, id field, future timestamps, oversized arrays, and immutable mutations", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = aliceDb.collection("pushRegistrations");
  const created = new Date(Date.now() - 5000);

  await assertFails(
    col.doc("doc_ghost").set({
      userId: ALICE_UID,
      fcmToken: "tok",
      cameraIds: ["cam_1"],
      alertsEnabled: true,
      platform: "android",
      isAdmin: true,
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertFails(
    col.doc("doc_with_id").set({
      id: "doc_with_id",
      userId: ALICE_UID,
      fcmToken: "tok",
      cameraIds: ["cam_1"],
      alertsEnabled: true,
      platform: "android",
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertFails(
    col.doc("bad.id!").set({
      userId: ALICE_UID,
      fcmToken: "tok",
      cameraIds: ["cam_1"],
      alertsEnabled: true,
      platform: "android",
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertFails(
    col.doc("doc_future").set({
      userId: ALICE_UID,
      fcmToken: "tok",
      cameraIds: ["cam_1"],
      alertsEnabled: true,
      platform: "android",
      createdAt: new Date(Date.now() + 60000),
      updatedAt: created,
    })
  );

  await assertSucceeds(
    col.doc("doc_update_guard").set({
      userId: ALICE_UID,
      fcmToken: "tok",
      cameraIds: ["cam_1"],
      alertsEnabled: true,
      platform: "android",
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertFails(
    col.doc("doc_update_guard").update({
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    col.doc("doc_update_guard").update({
      platform: "ios",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    col.doc("doc_update_guard").update({
      cameraIds: Array.from({ length: 51 }, (_, i) => `cam_${i}`),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});
