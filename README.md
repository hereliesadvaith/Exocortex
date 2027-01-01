# Exocortex for Android

The phone's companion app for Exocortex. It shows no data (that's the web apps, in any
browser): it **syncs** devices into Exocortex and holds the **settings** of
the Exocortex apps, one tile each. Everything goes into Exocortex on the same phone
(PostgREST at `http://127.0.0.1`, one schema per app).

## Tiles

### Watch (CMF Watch Pro 2, the [`watch`](https://github.com/hereliesadvaith/Exocortex/tree/watch) branch)

- **Sync:** keeps a Bluetooth LE link to the watch and syncs when it connects (unless it
  synced in the last 10 minutes), every hour while it stays connected, and on **Sync now**.
  A foreground service (a quiet notification) keeps the link up. The data goes to
  `watch.ingest`; the web app shows it.
- **Saved before it's decoded:** every Bluetooth notification from the watch is written to
  the app's database as it arrives, with the session key, before anything is decoded. A
  packet that can't be decoded is skipped and counted, never fatal; **Decode recordings
  again** decodes every saved sync again after a fix and resends it (Exocortex ignores
  what it already has). Each decoded sync waits in an outbox until Exocortex accepts it.
- **Settings** (saved in `watch.settings`, applied to the watch at the next sync, or at once
  if it's connected; each group is sent only when it changed):
  - daily goals (the web app's rings, and the watch's own)
  - continuous heart rate, all-day SpO2, stress monitoring (unset: the watch keeps its own)
  - alerts: high and low heart rate, high heart rate in a workout, low SpO2
  - notifications: forwards the chosen apps' notifications to the watch (needs notification access)
  - find my phone: the watch can ring the phone at alarm volume, for up to a minute
  - weather: a 7-day and 24-hour forecast for a chosen place, from Open-Meteo, hourly
    (only the place's coordinates, rounded, are sent)
  - GPS help: sends the phone's last known location so workouts find a GPS fix sooner
- **Queued notifications:** anything can send the watch a notification through Exocortex,
  `watch.notify(title, body, send_at)`; the app checks the queue every 30 s while the
  watch is connected, sends what's due, and marks it delivered.
- **Find watch**, the **sync log**, **pairing**, and the phone's own setup (Bluetooth,
  background, notification access).

Adding an app: a tile on the home screen (`ui/Home.kt`), a screen, and its code in its
own package, next to `watch/`.

## Design

The Exocortex design, as in the web apps: Doto (dot-matrix) and Space Mono, both SIL
Open Font License ([`fonts/`](fonts/)), off-white or black (following the system), one red
accent, rounded cards, pill buttons.

## Build and install

Needs JDK 21 and the Android SDK in `~/Android/Sdk` (platform 37.2, build tools 37), and
`local.properties` with `sdk.dir=/home/<you>/Android/Sdk`.

```sh
./gradlew test assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

The APK is signed with the local debug key: a personal app, installed with adb.

## First run

1. **Exocortex:** the `watch` branch's schema must be installed on the phone (it adds the
   settings and `watch.set_settings`).
2. **Allow Bluetooth** and notifications when asked, and fix **Background** on the Watch
   screen so Android doesn't cut the connection.
3. **Pairing:** **Watch → Pair with the watch**, with the watch nearby and not connected to
   anything else (it talks to one device at a time over LE). Pairing unbinds the watch from
   any other app (Nothing X, Gadgetbridge). A pairing key saved elsewhere can be handed over
   instead; the app asks before using it:
   ```sh
   adb shell am start -n exocortex.app/.MainActivity --es authkey <hex key>
   ```

## Tests

`./gradlew test` runs the protocol tests: packets, the settings, notification and weather
payloads (byte for byte, as Gadgetbridge lays them out), and the decoder against real
recorded sessions and their saved decoded output. That one needs a fixture made from your
own recordings (private, never committed): `CMF_FIXTURE=/path/to/fixture.json ./gradlew test`.
