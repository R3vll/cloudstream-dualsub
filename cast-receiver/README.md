# CloudStream custom Cast receiver

Today the app casts with Google's **default media receiver**
(`CastOptionsProvider` uses `DEFAULT_MEDIA_RECEIVER_APPLICATION_ID`), so
the TV runs Google's stock player — the CloudStream player UI never appears
on the TV and sources/subtitles can only be changed from the phone.

This folder is the scaffolding for a custom receiver. It does **not** work
yet on its own: a receiver app ID can only be created in Google's Cast
Developer Console, which no code change can do.

## Steps to finish it

1. **Register the receiver app** at the
   [Google Cast SDK Developer Console](https://cast.google.com/publish/):
   create a new application, choose "Custom Receiver", and point it at the
   hosted URL of `receiver.html` in this folder. Google issues an
   application ID (a short hex string, e.g. `12AB34CD`).
2. **Host `receiver.html` + `receiver.js` on HTTPS** — e.g. GitHub Pages on
   this repo. The receiver page is fetched by the TV, so plain HTTP or a
   localhost URL will not work.
3. **Put the app ID in the app:**
   `app/src/main/java/com/lagradost/cloudstream3/utils/CastOptionsProvider.kt`,
   `CUSTOM_RECEIVER_APPLICATION_ID = "<the ID from step 1>"`.
   While that constant is empty the app keeps using the default receiver,
   so this step is safe to land before registration is done.
4. **Rebuild and cast.** The TV should now load this receiver page
   (check with `chrome://inspect` while casting). Playback behaviour is
   intentionally unchanged at this stage.

## What this is not yet

- The receiver is a stock CAF player with logging; it has no on-TV UI for
  switching source or subtitles. That is the follow-up once this receiver
  is registered and loading: add a custom namespace message bus between
  the phone (`CastHelper` / `ControllerActivity`) and `receiver.js`, and a
  receiver-side UI for the Sources / Subtitles / Tracks pickers.
- Do not invent or guess an app ID — casting with an unregistered ID fails
  to connect entirely.
