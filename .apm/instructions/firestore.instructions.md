---
name: firestore
description: >-
  Rules for changing the Firestore security rules and the push registration
  schema shared by the app and the relay.
applyTo: "firestore.rules,firestore.test.js,**/PushRegistration*.kt"
---

# Firestore

`pushRegistrations` is a contract between three parties: the app writes it, `firestore.rules` restricts it, and the relay queries it. A field change touches all three, plus `firestore.test.js`.

- Default deny. Each allowed operation states who may perform it and which fields it may touch.
- Every rule change gets an emulator test in `firestore.test.js` for both the allowed and the denied case.
- The app selects the database through `firestore_database_id` and the relay through `FIRESTORE_DATABASE_ID`. Both must name the same database, and `scripts/` sets both.
