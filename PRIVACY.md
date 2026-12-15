# Privacy Policy

NestInstant is a personal app that shows live video from your Google Nest cameras and alerts you when your doorbell rings. It has no ads or analytics, and nothing it handles is sold or shared with anyone else.

## What the App Handles

- Google sign-in: your account email and the OAuth tokens that let the app reach your Nest devices. They are encrypted on your phone and sent only to Google.
- Video and snapshots: video streams straight from Google to your phone. Snapshots are cached on your phone and go nowhere else.
- Doorbell alerts: so a ring can reach your phone, a database record in the app's Google Cloud project holds your Firebase user ID, your phone's push token, and the IDs of the Nest devices you get alerts for. The relay that sends alerts logs each ring's device ID, timing, and delivery result so failed alerts can be diagnosed.
- Diagnostic log: stays on your phone unless you share it from Settings.

NestInstant's use of information received from Google APIs adheres to the [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy), including the Limited Use requirements.

## Removing Your Data

Signing out deletes your tokens, cached cameras, and snapshots from the phone, and removes the phone's alert registration. To revoke the app's access entirely, remove it from your [Google account's third-party connections](https://myaccount.google.com/connections).

## Contact

Ask questions by opening an issue in the [NestInstant repository](https://github.com/tillig/nest-instant/issues).
