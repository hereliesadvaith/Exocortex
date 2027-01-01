# Watch

Activity and workouts from a **CMF Watch Pro 2**, on the phone: today's calories, steps and distance against your goals, heart rate through the day, every workout with its training effect, heart-rate zones and route on a map. It opens at **http://localhost/watch/** on the phone (or the phone's address from the laptop), and has a tile on the exocortex home page at http://localhost/.

The page only shows data. Syncing and settings are the **Exocortex Android app**'s job (the [`android`](https://github.com/hereliesadvaith/Exocortex/tree/android) branch), on the same phone: it keeps a Bluetooth link to the watch, syncs by itself, and has the watch's settings (goals, health monitoring, notifications, weather, find my phone) under its Watch tile. Each sync goes into the database through one SQL function, `watch.ingest`.

```
watch ──BLE──► Exocortex app (phone): outbox ──127.0.0.1──► nginx :80 ──► PostgREST ──► watch.ingest
                  settings ◄── watch.settings ◄── the app's Watch tile                      │
                                        phone or laptop browser ──► /watch/ (static page) ┘ watch.state / .workouts / .workout
```

On the phone there's no server process of its own: the page is static, and its data and logic live in the `watch` schema, called through the PostgREST that the home page already runs. The look comes from the home page's `/ui.css`.

## What's in the app

| Tab | |
|---|---|
| **Today** | *Today's activities*: one stadium-shaped track per goal (calories, steps, distance), each filling clockwise from the top, with the numbers against the goals below. Then the latest heart rate and today's heart rate chart, with min, average, max and resting. |
| **History** | Workouts by month (arrows, or pick a month that has any), with the month's totals. Tap one for its details: duration, distance, pace, calories, average heart rate, steps; the route on an OpenStreetMap map (when the watch recorded GPS); aerobic and anaerobic training effect, training load, recovery time and activity score; minutes in each heart-rate zone; and heart rate through the workout. The open workout is in the URL (`#workout/<id>`), so the back button closes it. |

Every chart shows the exact value on hover or touch. The map's tiles come from `tile.openstreetmap.org`, so opening a workout with a route lets OpenStreetMap see which area it's in; everything else stays on the phone.

The watch's battery and the last sync are in the page's header. Goals, the sync log and every watch setting are in the Android app.

The watch also measures sleep, SpO2 and stress. The sync receives them with everything else (the watch hands its data over as one stream), and doesn't keep them.

## Install

### Phone

Needs the exocortex core (the `main` branch) set up first: Postgres with PL/Python, nginx, PostgREST and the home page (`~/exocortex/home/install.sh`).

```sh
git clone -b watch https://github.com/hereliesadvaith/Exocortex.git ~/apps/watch
~/apps/watch/install.sh
```

`install.sh` is safe to run again (also after a `git pull`): it applies `schema.sql`, serves `public/` at `/watch/` through `$PREFIX/etc/nginx/apps.d/watch.conf`, registers the tile in `home.apps` with `api_schema = 'watch'`, runs `~/exocortex/home/sync-api.sh`, and checks that the page and the API answer. `./install.sh remove` takes it off nginx and the home page; the data stays in schema `watch`.

Then install the Exocortex Android app (see the `android` branch's README) to sync the watch.

## How syncing works

The Exocortex Android app syncs the watch when it connects, hourly while it stays connected, and on **Sync now**; its README has the details. In short:

- **The protocol** follows [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge)'s `cmfwatchpro` driver: commands on the `fff1`/`fff2` characteristics, AES-128-CBC with a CRC32 per chunk, a pairing that starts with `AT GETSECRET` on the watch's shell characteristic, and a session key per connection from a nonce.
- **Saved before it's decoded:** the watch hands each reading over once, so the app stores every Bluetooth notification before decoding it. A packet it can't read is skipped and counted ("skipped packets" in the sync log), never fatal, and recordings can be decoded again after a fix.
- **Nothing gets lost on the way:** each decoded sync waits in the app's outbox until `watch.ingest` accepts it. Saving the same data twice changes nothing, so resending is safe. Failed syncs are recorded too.
- **Settings:** before each sync the app reads `watch.settings()` and sends the watch whatever changed since it last sent it.
- **Workouts** come as summaries (54 bytes each on the Watch Pro 2, decoded as in Gadgetbridge's `CmfWorkoutSummaryParser`) and GPS points (time, latitude, longitude); a workout's route is the points between its start and end.
- The watch repeats some readings within one sync; the app and `ingest` keep one per timestamp.

## Data

| | |
|---|---|
| `watch.activity` | The watch's running totals for the day at each sample: `steps`, `distance` (m), `calories` (kcal). They reset at midnight, so a day's total is its largest value, and steps in an hour are the difference between hours. |
| `watch.heart_rate` | `bpm` at each reading; `source` is `auto` (automatic and manual measurements) or `workout` |
| `watch.resting_hr` | The watch's resting heart rate estimates |
| `watch.workouts` | One row per workout: `started_at`, `ended_at`, `sport` (the watch's code; the page has the names), `duration_s`, `hr_avg`, `calories`, `steps`, `distance_m`, `pace_s_km`, `has_gps`, `training_load`, `aerobic` and `anaerobic` (training effect, 0–5), `recovery_min`, `zones_min` (minutes in warm-up, fat burn, aerobic, anaerobic, maximum), `score`, and `raw` (the summary as sent, hex) |
| `watch.gps` | GPS points from workouts: `ts`, `lat`, `lon` |
| `watch.device` | The watch's address, battery, charging and firmware at the last sync (one row) |
| `watch.settings` | One row: the goals (`step_goal`, `calorie_goal` in kcal, `distance_goal_m`); what the app sets on the watch (`hr_monitoring`, `spo2_monitoring`, `stress_monitoring`, and alert thresholds `hr_alert_low`, `hr_alert_high`, `hr_alert_active_high`, `spo2_alert_low`, 0 = off; null means not set here, the watch keeps its own); and what the phone does for the watch (`notify_enabled`, `notify_apps`, `find_phone`, `weather_enabled`, `weather_place`, `weather_lat`, `weather_lon`, `gps_assist`) |
| `watch.notifications` | Notifications queued for the watch: `title`, `body`, `send_at`, `created_at`, `delivered_at` (null until the watch has it) |
| `watch.sync_runs` | Every sync: when, what started it (`connect`, `hourly`, `button`; older runs also `manual`), whether it worked, counts, error |

Days are the database time zone's days (Asia/Kolkata on the phone).

## API

The page calls these through PostgREST at `/api/rpc/<function>` with the header `Accept-Profile: watch` (GET) or `Content-Profile: watch` (POST, JSON body). They're `SECURITY DEFINER`; the API role can call them and nothing else in the schema.

| Function | |
|---|---|
| `state()` (GET) | Today's totals and heart rate, the latest reading, today's resting HR, goals, device, the last 10 syncs |
| `workouts(month = today)` (GET) | The workouts started in that month (any day in it), newest first, and the months that have workouts |
| `workout(id)` (GET) | One workout with its `route` (`[[ts, lat, lon], ...]`) and `heart_rate` (`[[ts, bpm], ...]`) |
| `settings()` (GET) | All settings; the app reads them before each sync |
| `set_settings(patch)` | Changes the settings named in `patch` (`{"hr_alert_high": 150}`), returns all of them; unknown names and out-of-range values are refused |
| `notify(title, body = '', send_at = now)` | Queues a notification for the watch; returns its id. The app sends it when it's due and the watch is connected (it checks every 30 s): the watch shows the first 20 bytes of the title and 128 of the body. One more than a day overdue is never sent |
| `due_notifications()` (GET), `delivered(ids)` | The app's side of the queue |
| `ingest(batch)` | Called after each sync; the batch format is in `schema.sql` |

```sh
curl -s -H 'Accept-Profile: watch' 'http://localhost/api/rpc/workouts?month=2026-12-01'
curl -s -X POST -H 'Content-Profile: watch' -H 'Content-Type: application/json' \
  -d '{"patch": {"step_goal": 10000}}' http://localhost/api/rpc/set_settings
curl -s -X POST -H 'Content-Profile: watch' -H 'Content-Type: application/json' \
  -d '{"title": "Call the bank", "send_at": "2026-12-31T10:00:00+05:30"}' http://localhost/api/rpc/notify
psql -c "select watch.notify('Call the bank', 'before 5', '2026-12-31 10:00')"
```
