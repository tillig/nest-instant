"use strict";

const http = require("node:http");
const { initializeApp, applicationDefault } = require("firebase-admin/app");
const { getFirestore } = require("firebase-admin/firestore");
const { getMessaging } = require("firebase-admin/messaging");
const { createRelayHandler } = require("./handler");

const PORT = parseInt(process.env.PORT || "8080", 10);
const DATABASE_ID = process.env.FIRESTORE_DATABASE_ID;
const FIREBASE_PROJECT_ID = process.env.FIREBASE_PROJECT_ID || process.env.GOOGLE_CLOUD_PROJECT;

if (!DATABASE_ID) {
  console.error("FIRESTORE_DATABASE_ID environment variable is required.");
  process.exit(1);
}

const app = initializeApp({
  credential: applicationDefault(),
  ...(FIREBASE_PROJECT_ID ? { projectId: FIREBASE_PROJECT_ID } : {}),
});

const db = getFirestore(app, DATABASE_ID);
const messaging = getMessaging(app);
const handler = createRelayHandler({ db, messaging });

const server = http.createServer(handler);
server.listen(PORT, () => {
  console.log(`NestInstant push relay listening on port ${PORT} (db=${DATABASE_ID})`);
});
