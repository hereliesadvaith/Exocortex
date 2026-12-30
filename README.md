# Watch

Activity and workouts from a **CMF Watch Pro 2**, on the phone: today's calories, steps and distance against your goals, heart rate through the day, every workout with its training effect, heart-rate zones and route on a map. It opens at **http://localhost/watch/** on the phone (or the phone's address from the laptop), and has a tile on the exocortex home page at http://localhost/.

The page only shows data. Syncing and settings are the **Exocortex Android app**'s job (the [`android`](https://github.com/hereliesadvaith/exocortex/tree/android) branch), on the same phone: it keeps a Bluetooth link to the watch, syncs by itself, and has the watch's settings (goals, health monitoring, notifications, weather, find my phone) under its Watch tile. Each sync goes into the database through one SQL function, `watch.ingest`. The older laptop client in [`laptop/`](laptop/) still works the same way, from the laptop over Wi-Fi, but only one of the two can talk to the watch at a time.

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
git clone -b watch https://github.com/hereliesadvaith/exocortex.git ~/apps/watch
~/apps/watch/install.sh
```

`install.sh` is safe to run again (also after a `git pull`): it applies `schema.sql`, serves `public/` at `/watch/` through `$PREFIX/etc/nginx/apps.d/watch.conf`, registers the tile in `home.apps` with `api_schema = 'watch'`, runs `~/exocortex/home/sync-api.sh`, and checks that the page and the API answer. `./install.sh remove` takes it off nginx and the home page; the data stays in schema `watch`.

Then install the Exocortex Android app (see the `android` branch's README) to sync the watch.

### Laptop (the older client)

Only needed instead of the Android app. The laptop has to be in the phone's allowlist (see [Other devices](https://github.com/hereliesadvaith/exocortex#other-devices) in the `main` README) to push its syncs.

Linux with a BlueZ that has the `org.bluez.Bearer.LE1` interface (tested with 5.88; check with `busctl introspect org.bluez /org/bluez/hci0/dev_<address>`) and [uv](https://docs.astral.sh/uv/). The same checkout works on the laptop:

```sh
git clone -b watch https://github.com/hereliesadvaith/exocortex.git ~/.workspace/exocortex-watch
cd ~/.workspace/exocortex-watch/laptop
uv run cmfwatch.py pair      # once, with the watch connected over Bluetooth
./install.sh                 # the systemd user service, started now and at login
```

**Pairing unbinds the watch from any other app** (Nothing X, Gadgetbridge): it negotiates a new key, and only one app can hold it. To go back, pair the watch in that app again; this client then stops working until it pairs again too. The key is saved in `~/.config/cmfwatch/authkey` (mode 600).

The service listens on `http://127.0.0.1:8787` only, and answers browser pages from `http://localhost` (the start page):

| | |
|---|---|
| `GET /status` | Whether a sync is running, whether the watch is connected, the last sync's result, batches waiting for the phone |
| `POST /sync` | Sync now; answers when it's done with what it brought in |
| `POST /find` | Make the watch vibrate |

Logs: `journalctl --user -u cmfwatch -f`. `./install.sh remove` stops and removes the service. By hand: `uv run cmfwatch.py info | sync | push | find | reparse`.

Settings, as environment variables (`install.sh` writes `CMF_PHONE` and `CMF_ENV` into the unit if they're set when it runs):

| | |
|---|---|
| `CMF_PHONE` | Overrides the phone's addresses. Normally they come from `EXO_PHONES` in the start page's `~/.srv/http/.env` (see the `desktop` README): one per Wi-Fi network, comma-separated, tried in turn, read again before every push, so editing it needs no restart. Default without either: `http://192.168.20.3,http://192.168.1.3` |
| `CMF_ENV` | Read `EXO_PHONES` from another file instead of `~/.srv/http/.env` |
| `CMF_ADDR` | The watch's Bluetooth address |
| `CMF_PORT` | The service's port (default 8787) |
| `CMF_DEBUG=1` | Log every packet |

## How the laptop client syncs

The Android app works the same way (it's a port of this client), but syncs by itself: when the watch connects, hourly, and on Sync now; see its README.

- **When:** only when you ask: the start page's button, or `uv run cmfwatch.py sync`. Nothing syncs on its own (no sync on connect, no hourly sync), so the laptop talks to the watch only when you want it to. If a sync is already running, the button waits for that one.
- **The link:** the watch is a dual-mode device. BlueZ's usual connect brings up only the classic link (the watch's speaker and microphone), so the client connects the LE bearer itself (`org.bluez.Bearer.LE1.Connect`) and leaves it up afterwards: disconnecting through BlueZ would drop the audio link too.
- **The protocol** follows [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge)'s `cmfwatchpro` driver: commands on the `fff1`/`fff2` characteristics, AES-128-CBC with a CRC32 per chunk, a pairing that starts with `AT GETSECRET` on the watch's shell characteristic, and a session key per connection from a nonce.
- **Saved before it's decoded:** the watch hands each reading over once, so every Bluetooth notification of a sync is written to `~/.local/share/cmfwatch/outbox.db` (tables `sessions` and `packets`, with the session's key; the file is private to you) the moment it arrives, including packets nobody has decoded and ones that don't decrypt. Decoding works from what was received: a packet it can't read is skipped and counted ("skipped packets" in the sync log), never fatal, and if a sync fails partway, what arrived before the failure is still kept. After a decoding fix, `uv run cmfwatch.py reparse <session id | last | all>` decodes recorded sessions again and sends the result to the phone. Pairing sessions aren't recorded (they carry the key exchange).
- **Nothing gets lost on the way to the phone:** each decoded sync is kept as a batch, marked unsent until `watch.ingest` accepts it; the next sync (or `cmfwatch.py push`) sends what's waiting, oldest first. Saving the same data twice changes nothing, so resending (and reparsing) is safe. Failed syncs are recorded too, so the app's sync log shows them.
- **Goals:** before each sync the client reads the goals from the phone (`watch.goals`) and, if they changed since it last sent them (`~/.config/cmfwatch/goals-sent.json`), sets them on the watch too (step, distance and calorie goals are the ones the watch stores).
- **Workouts** come as summaries (54 bytes each on the Watch Pro 2, decoded as in Gadgetbridge's `CmfWorkoutSummaryParser`) and GPS points (time, latitude, longitude); a workout's route is the points between its start and end. Newer watches' v3 summaries are logged, not decoded.
- The watch repeats some readings within one sync; the client and `ingest` keep one per timestamp.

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
| `watch.sync_runs` | Every sync: when, what started it (`connect`, `hourly`, `button`, `manual`), whether it worked, counts, error |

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
| `goals()` (GET), `set_goals(step_goal, calorie_goal, distance_goal_m)` | Just the goals (the laptop client uses these) |
| `ingest(batch)` | Called after each sync; the batch format is in `schema.sql` |

```sh
curl -s -H 'Accept-Profile: watch' 'http://localhost/api/rpc/workouts?month=2026-12-01'
curl -s -X POST -H 'Content-Profile: watch' -H 'Content-Type: application/json' \
  -d '{"patch": {"step_goal": 10000}}' http://localhost/api/rpc/set_settings
```
