# Exocortex

A personal server on an Android phone, running natively in Termux (no PRoot):

- an **MCP server** that gives an AI assistant a shell on the phone, published through an ngrok static domain and limited to allowlisted GitHub accounts;
- **PostgreSQL** with PL/Python, for data;
- a **home page** at `http://localhost/` with your apps, an on/off switch for the MCP server, and the phone's status;
- **apps** (watch, todos, jobs, TV Time) that keep their data in Postgres and their pages on the phone;
- a **desktop start page** for the laptop that shows the same apps in a side panel over home Wi-Fi;
- an **Android app** that syncs the watch over Bluetooth and holds its settings.

<p>
  <img src="docs/screenshots/phone-home.png" alt="The phone's home page: apps, the MCP switch and status" width="260">
  <img src="docs/screenshots/phone-tvtime.png" alt="The TV Time app on the phone" width="260">
</p>

![The desktop start page with TV Time open in the side panel](docs/screenshots/desktop.png)

## Branches

This branch (`main`) is the core. Everything else lives on its own branch, with its own history and README:

| Branch | What | Runs on | Opens at |
|---|---|---|---|
| `main` | MCP server, Postgres setup, PostgREST, nginx, the home page, shared `/ui.css` and `/ui.js`, backups, boot script | phone | `http://localhost/` |
| [`watch`](https://github.com/hereliesadvaith/Exocortex/tree/watch) | CMF Watch Pro 2: daily goal rings, heart rate, workouts with training effect, zones and route maps; synced by the Android app | phone | `/watch/` |
| [`todos`](https://github.com/hereliesadvaith/Exocortex/tree/todos) | Tasks with due dates, priorities, repeats and lists | phone | `/todos/` |
| [`jobs`](https://github.com/hereliesadvaith/Exocortex/tree/jobs) | Job hunt: applications, interview rounds, notice-period countdown | phone | `/jobs/` |
| [`tvtime`](https://github.com/hereliesadvaith/Exocortex/tree/tvtime) | Movies and series watched, with IMDb search and posters | phone | `/tvtime/` |
| [`desktop`](https://github.com/hereliesadvaith/Exocortex/tree/desktop) | Browser start page for the laptop: clock, search, shortcuts, and the phone's apps in a slide-out panel | laptop | `http://localhost/` on the laptop |
| [`android`](https://github.com/hereliesadvaith/Exocortex/tree/android) | The Exocortex Android app: syncs the watch over Bluetooth, holds its settings, and sends it notifications and weather | phone | its own app icon |

The web apps (`watch`, `todos`, `jobs`, `tvtime`) run no process of their own: each is a schema in Postgres, called through PostgREST, plus static pages served by nginx (see [Adding a custom app](#adding-a-custom-app)).

Once the core is set up (sections 1–4 below), installing a web app is two commands on the phone, and `install.sh` is safe to run again after a `git pull`:

```sh
git clone -b <app> https://github.com/hereliesadvaith/Exocortex.git ~/apps/<app>
~/apps/<app>/install.sh
```

```
Claude / any MCP client
   │ HTTPS + GitHub OAuth
   ▼
ngrok static domain ──► ngrok agent ──► server.py (MCP, 127.0.0.1:8000) ──► bash

phone browser ───┐
                 ├──► nginx :80 (the phone itself + lan-allow.conf)
laptop browser ──┘      ├─ /        home/public: the home page
  (home Wi-Fi)          ├─ /api/    PostgREST 127.0.0.1:3000 ──► Postgres 18: schema "home"
                        │                                         and one per app, PL/Python
                        └─ /<app>/  app pages ($PREFIX/etc/nginx/apps.d/)
```

The home page's MCP switch (`home.mcp_set`, through `/api/`) starts and stops `server.py` and the ngrok agent together.

| Path | What |
|---|---|
| `server.py`, `start.sh`, `ngrok.yml` | MCP server and its ngrok tunnel |
| `home/` | Home page: static files (and `/ui.css`, `/ui.js` for apps), `schema.sql`, `install.sh`, `services.sh`, `sync-api.sh`, `backup.sh`, nginx template |
| `postgres/plpython/` | Builds PL/Python for Termux's Postgres |
| `termux-boot/exocortex` | Starts everything after a reboot |
| `docs/screenshots/` | The pictures in this README |

## Requirements

- [Termux](https://f-droid.org/packages/com.termux/) **and** [Termux:Boot](https://f-droid.org/packages/com.termux.boot/), both from F-Droid. Add-ons only work with a Termux from the same source, and the Google Play build has no Termux:Boot.
- A free [ngrok](https://ngrok.com) account (auth token and a free static domain)
- A GitHub account (for the OAuth app)

## 1. Termux packages

```sh
pkg update && pkg upgrade
pkg install -y git python rust binutils python-cryptography postgresql nginx perl clang make curl cronie
```

FastMCP depends on a few packages written in Rust (`pydantic-core`, `rpds-py`, `watchfiles`) that have no ready-made Android builds, so pip compiles them on the phone; `rust` and `binutils` are for that, and `python-cryptography` is Termux's prebuilt `cryptography`. `perl`, `clang` and `make` build PL/Python. `cronie` is cron, for the nightly backup.

Then in Android settings: Apps → Termux and Termux:Boot → Battery → **Unrestricted**. Open Termux:Boot once so Android lets it run at boot (you can hide its icon afterwards, but don't disable it).

## 2. MCP server

### ngrok

1. Copy your auth token from the [ngrok dashboard](https://dashboard.ngrok.com/get-started/your-authtoken).
2. Under **Domains**, claim your free static domain (something like `your-name.ngrok-free.dev`).
3. Install the agent (the `ngrok` Python package has no Android build, so `start.sh` runs the agent binary):

```sh
curl -LO https://bin.equinox.io/c/bNyj1mQVY4c/ngrok-v3-stable-linux-arm64.tgz
tar xzf ngrok-v3-stable-linux-arm64.tgz -C $PREFIX/bin && rm ngrok-v3-stable-linux-arm64.tgz
```

`start.sh` passes `ngrok.yml` to the agent. ngrok is a Linux build: it looks names up through `/etc/resolv.conf`, which Android doesn't have, so it falls back to a DNS server on the phone itself (`[::1]:53`), which only answers while the phone's hotspot is on. `ngrok.yml` points it at public DNS (Google, Cloudflare, Quad9; IPv4 only, because ngrok can't use IPv6 addresses there) and turns off the update check and the revocation-list download, which do their own lookups. If the tunnel isn't up within 30 seconds, `start.sh` leaves ngrok running: it keeps retrying.

### GitHub OAuth app

GitHub → Settings → Developer settings → [OAuth Apps](https://github.com/settings/developers) → **New OAuth App**:

| Field | Value |
|---|---|
| Homepage URL | `https://<your-ngrok-domain>` |
| Authorization callback URL | `https://<your-ngrok-domain>/auth/callback` |

Copy the **Client ID** and generate a **Client secret**.

### Install

```sh
git clone https://github.com/hereliesadvaith/Exocortex.git ~/exocortex
cd ~/exocortex
python -m venv --system-site-packages .venv                # sees Termux's python-cryptography
export ANDROID_API_LEVEL=$(getprop ro.build.version.sdk)   # needed to compile the Rust packages
.venv/bin/pip install --retries 10 --timeout 60 -r requirements.txt   # the first time takes 20-40 minutes
cp .env.example .env && chmod 600 .env && nano .env
```

| Variable | Required | Default | Purpose |
|---|---|---|---|
| `GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET` | yes | none | OAuth app credentials |
| `GITHUB_ALLOWED_USERS` | yes | none | Comma-separated GitHub usernames allowed to connect |
| `NGROK_AUTHTOKEN` | yes | none | ngrok auth token |
| `NGROK_DOMAIN` | yes | none | Your static ngrok domain |
| `NGROK_BIN` | | `ngrok` | Path to the ngrok binary, if it isn't on `PATH` |
| `MCP_BASE_URL` | | `https://$NGROK_DOMAIN` | Public URL, if you use a different tunnel or proxy |
| `MCP_HOST` / `MCP_PORT` | | `127.0.0.1` / `8000` | Where the server listens |
| `SHELL_CWD` | | `~` | Where `shell` commands start when no `cwd` is given |
| `BACKUP_REMOTE` | | none | rclone `remote:path` the nightly Postgres dumps are copied to (see [Backups](#backups)) |
| `BACKUP_DIR` / `BACKUP_KEEP` | | `~/backups/postgres` / `7` | Where the dumps are kept on the phone, and how many |

### Tools

| Tool | What it does |
|---|---|
| `shell(command, timeout_s=60, cwd=None)` | Runs a bash command as the Termux user, starting in `~` unless `cwd` is given. Returns the exit code and the last 50k characters of output. Every command is written to `server.log`. |
| `update_and_restart(force_restart=False)` | Runs `./start.sh update` in the background: `git pull --ff-only`, reinstall requirements if they changed, restart the server, and run `home/install.sh` if the home page changed. Results go to `update.log`. |

### Run

```sh
./start.sh -d       # server and ngrok in the background
./start.sh status   # is each one up, and the public URL
./start.sh stop     # stop both
./start.sh restart  # stop, then start both
./start.sh update   # git pull, then restart the server; rolls back if the new code doesn't start
tail -f server.log ngrok.log
```

Logs are kept across restarts and rotated to `.1`–`.3` at 1 MB. Check it's reachable (an unauthenticated request gets `401`):

```sh
curl -s -o /dev/null -w "%{http_code}\n" -X POST https://<your-ngrok-domain>/mcp
```

`./start.sh update` protects you from a bad pull: it refuses to run over uncommitted changes in tracked files; if the pull fails or the new `server.py` doesn't compile or install, it resets to the previous commit and leaves the running server alone; if the new server doesn't answer within 30 seconds, it resets and starts the previous commit again. ngrok keeps running through an update.

### Connect an AI assistant

**Claude (claude.ai / desktop / mobile):** Settings → Connectors → **Add custom connector**, URL `https://<your-ngrok-domain>/mcp`. Sign in with GitHub when asked.

**Claude Code:** `claude mcp add --transport http exocortex https://<your-ngrok-domain>/mcp`, then `/mcp` inside Claude Code to authenticate.

## 3. PostgreSQL

Termux's `postgresql` runs natively; no shared-memory shim is needed.

```sh
PGDATA=$PREFIX/var/lib/postgresql
mkdir -p $PGDATA $PREFIX/var/log
# Superuser "postgres". Local socket: no password (only Termux can reach it).
# TCP on 127.0.0.1: password, since any app on the phone can reach localhost.
python -c "import secrets; print(secrets.token_urlsafe(24))" > ~/.pg-pw
initdb -D $PGDATA -U postgres -E UTF8 --locale-provider=builtin --builtin-locale=C.UTF-8 \
  --auth-local=trust --auth-host=scram-sha-256 --pwfile=$HOME/.pg-pw
printf '127.0.0.1:5432:*:postgres:%s\nlocalhost:5432:*:postgres:%s\n' "$(cat ~/.pg-pw)" "$(cat ~/.pg-pw)" > ~/.pgpass
chmod 600 ~/.pgpass && rm ~/.pg-pw
pg_ctl -D $PGDATA -l $PREFIX/var/log/postgresql.log -w start
psql -U postgres -c 'select version()'
```

| | |
|---|---|
| Data | `$PREFIX/var/lib/postgresql` |
| Log | `$PREFIX/var/log/postgresql.log` |
| Listens | `localhost:5432` and the socket in `$PREFIX/tmp` |
| Superuser password | only in `~/.pgpass` (so `psql -h 127.0.0.1` works without typing it) |
| Extensions | Termux's contrib set (`pg_trgm`, `pgcrypto`, `uuid-ossp`, `citext`, `hstore`, `unaccent`, ...) plus PL/Python below. Not available: `moddatetime` (use a small plpgsql trigger) |

### PL/Python

Termux's package is built without it. `postgres/plpython/build.sh` builds `plpython3u` and `jsonb_plpython3u` against the installed Postgres (about a minute), installs them, holds the `postgresql` package so `pkg upgrade` can't break them, and runs a test that rolls back. `home/install.sh` runs it automatically if PL/Python is missing. Details and upgrade steps: [`postgres/plpython/README.md`](postgres/plpython/README.md).

### Backups

`home/backup.sh` writes a full dump (`pg_dumpall`: every database, and the roles) to `~/backups/postgres/postgres-all-<date>-<time>.sql.gz` and keeps the newest 7. cron runs it every night at 05:00, phone time; `home/install.sh` adds the crontab line. Each run adds a line to `home/backup.log` (`ok:` or `FAILED:`), and failures show on the home page. A dump is checked before it counts, and old ones are only removed after a good new one.

To also keep the dumps off the phone, set up an [rclone](https://rclone.org) remote (`pkg install rclone`, then `rclone config`) and name it in `.env`:

```sh
BACKUP_REMOTE=gdrive:Backup/postgres
```

After each dump the script copies what's missing to the remote and deletes remote dumps older than 7 days. It deletes by age instead of mirroring the phone, so a wiped phone can't empty the remote. A failed upload is logged (`UPLOAD FAILED`) and retried the next night.

The dumps contain role password hashes and all your data as plain SQL, and they're uploaded as they are; put an rclone `crypt` remote in front if the storage provider shouldn't be able to read them. For Google Drive, create your own client ID ([rclone's instructions](https://rclone.org/drive/#making-your-own-client-id)): rclone's shared one is slow and is being retired.

Restore:

```sh
zcat ~/backups/postgres/postgres-all-<date>-<time>.sql.gz | psql -U postgres -X -f - postgres
```

## 4. Home page

```sh
cd ~/exocortex && home/install.sh
```

`install.sh` (safe to run again; `start.sh update` runs it when `home/` changes):

1. builds PL/Python if it's missing;
2. installs PostgREST 16.5 (static ARM64 build, checksum pinned) to `$PREFIX/bin/postgrest`;
3. writes nginx's config: `$PREFIX/etc/nginx/nginx.conf` includes `exocortex.conf`, generated from `home/nginx.conf.in` (Termux's original is kept as `nginx.conf.orig`);
4. starts Postgres, applies `home/schema.sql`, restarts PostgREST, starts or reloads nginx;
5. schedules the nightly backup (`crontab -l`) and starts cron;
6. installs the boot script.

Then open **http://localhost/** on the phone. Apps are at `http://localhost/<app>/`. To open them from a laptop on the same Wi-Fi as well, see [Other devices](#other-devices).

| Section | Shows |
|---|---|
| **Apps** | A tile per registered app, with a dot if its health check fails |
| **MCP** | The switch (starts or stops the server **and** ngrok together), server and tunnel state, public URL (tap to copy), uptime, last call, the last five shell commands |
| **System** | Phone model, memory and storage, each service's state and memory, and error lines from the last 24 hours of every log |

It refreshes every 5 seconds while it's open (every second while switching). Light and dark follow the system; the button at the top right cycles auto → light → dark. The switch doesn't survive a reboot: the boot script always starts the MCP server.

### How it works

- **nginx** (port 80) serves `home/public/` and proxies `/api/` to PostgREST. Android lets apps listen on port 80 (not on most low ports, such as 53). nginx listens on every interface but lets in only the phone itself and the devices listed in `$PREFIX/etc/nginx/lan-allow.conf` (one `allow <ip>;` per line, then `nginx -s reload`; kept out of the repo, and empty by default, which means loopback only). Everyone else gets 403. `/api/` also rejects requests whose `Origin` isn't `localhost` or the phone's own IP address, so a website open in a browser can't call it.
- **PostgREST** (`127.0.0.1:3000`) logs in over the local socket as `home_api` and serves schema `home` (plus each app's schema, see below) as `home_web`, which in `home` can only read `home.apps` and call two functions.
- **`home.status()`** and **`home.mcp_set(enabled)`** are PL/Python `SECURITY DEFINER` functions, so they run as the Termux user: they read `/proc`, PID files and logs, and `mcp_set` runs `start.sh -d` or `stop` detached. Only one switch runs at a time.

| Endpoint | |
|---|---|
| `GET /api/rpc/status` | Everything the page shows |
| `POST /api/rpc/mcp_set` `{"enabled": true}` | Start or stop the MCP server and tunnel |
| `GET /api/apps` | Registered apps |

`home/services.sh start|stop|restart|status` manages Postgres, PostgREST and nginx (`restart-postgrest` and `start-postgres` for one). PostgREST logs to `home/postgrest.log`, switch runs to `home/mcp-switch.log`.

Android doesn't let apps read load, uptime, CPU, battery or temperature, so the page doesn't show them.

### Other devices

Out of the box only the phone itself can open the home page and the apps. To let your laptop in (for the [`desktop`](https://github.com/hereliesadvaith/Exocortex/tree/desktop) start page, or just a browser), add its address to the allowlist on the phone:

```sh
echo 'allow 192.168.20.4;  # laptop' >> $PREFIX/etc/nginx/lan-allow.conf
nginx -s reload
```

Then `http://<phone>/` and its apps open on the laptop, and `curl http://<phone>/api/apps` answers. Anything not on the list gets `403`. It only works on the network those addresses belong to: on the phone's hotspot or another Wi-Fi the laptop gets a different address and is refused. Reserve both addresses in the router so they don't change.

When `lan-allow.conf` first goes from loopback-only to listening on the network, `nginx -s reload` can fail with `bind() to 0.0.0.0:80 failed (98: Address already in use)` (in `$PREFIX/var/log/nginx/error.log`) and keep the old config: restart it once with `nginx -s stop; home/services.sh start`.

### Adding a custom app

Apps live on their own branches (`watch`, `todos`, `jobs`, ...), checked out at `~/apps/<app>`, and run no process of their own:

| Part | Where |
|---|---|
| Data and logic | Schema `<app>` in Postgres: tables, views, and functions the page calls |
| API | PostgREST at `/api/`, the page picking its schema with `Accept-Profile` / `Content-Profile: <app>` |
| Page | Static files in the app's `public/`, served by nginx at `http://localhost/<app>/` |
| Look | `/ui.css` and `/ui.js` from this repo: tokens, fonts, components, theme, and `exo.rpc(schema, fn, args)` |

An app's `install.sh`:

1. applies its `schema.sql` and grants `home_web` what the page needs in that schema;
2. writes `$PREFIX/etc/nginx/apps.d/<app>.conf` (`location /<app>/ { alias ~/apps/<app>/public/; }`) and reloads nginx;
3. registers itself in `home.apps` with `api_schema = '<app>'`, and runs `bash ~/exocortex/home/sync-api.sh` so PostgREST serves the new schema (no restart).

```sql
insert into home.apps (id, name, description, path, health_url, icon, api_schema)
values ('todos', 'Todos', 'Tasks & lists', '/todos/', 'http://127.0.0.1/todos/', '<svg ...>...</svg>', 'todos')
on conflict (id) do update set name = excluded.name, description = excluded.description, path = excluded.path,
  health_url = excluded.health_url, icon = excluded.icon, api_schema = excluded.api_schema;
```

`health_url` counts as up for any answer below 500; `icon` is an SVG drawn in the page's text colour (as a mask, so it can't run script); `log_file` (optional) feeds the error list. To remove an app: delete its row, run `home/sync-api.sh`, delete its `apps.d` file and reload nginx, and drop its schema if you don't want the data.

## 5. Start on boot

`home/install.sh` installs `termux-boot/exocortex` as `~/.termux/boot/exocortex`. After a reboot it takes a wake lock, runs `home/services.sh start` (Postgres, PostgREST, nginx), starts cron, waits 10 seconds for the network, then `./start.sh -d`. Output goes to `~/exocortex/boot.log`. It also clears a stale Postgres PID file left by an unclean shutdown.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `pip install` fails building `pydantic-core` / `rpds-py` / `watchfiles` | Check `rust` and `binutils` are installed and `ANDROID_API_LEVEL` is exported in the same shell, then retry. |
| `pip install` tries to build `cryptography` | The venv can't see Termux's package: recreate it with `--system-site-packages`. |
| `pip` fails with `Connection reset by peer` | The network dropped; rerun with `--retries 10 --timeout 60`. Wi-Fi helps for the long compile. |
| `ngrok.log`: `lookup ... on [::1]:53 ... connection refused` | ngrok was started without `ngrok.yml` (an old `start.sh`?). See [ngrok](#ngrok). |
| `ngrok.log`: `read udp ... :53: i/o timeout` | The network briefly dropped DNS; ngrok keeps retrying. If it lasts, check the phone's connection. |
| `ngrok.log`: `ERR_NGROK_108` / domain already in use | Another ngrok agent is connected with your account (an old process or another device). `pkill -f 'ngrok http'`, check the ngrok dashboard's Agents page, then `./start.sh restart`. |
| `home/backup.log`: `UPLOAD FAILED` | The dump itself is fine and still on the phone. Run `rclone lsd <remote>:` to see why rclone can't reach the remote; the next run uploads what's missing. |
| `ngrok.log`: `unable to check interfaces ... netlinkrib: permission denied` | Harmless: Android hides network interfaces from apps. |
| Home page: "Can't reach the home API" | `home/services.sh status`; start what's down with `home/services.sh start`. |
| Laptop: `curl http://<phone>/` gets `403` | The laptop's address isn't in `$PREFIX/etc/nginx/lan-allow.conf` (or changed): `ip -4 addr` on the laptop, fix the line, `nginx -s reload`. |
| Laptop: the phone doesn't answer at all | nginx is still on its loopback-only config, or you're on another network. See [Other devices](#other-devices). |
| Postgres won't start after an unclean shutdown: `lock file "postmaster.pid" already exists` | `home/services.sh start` removes a stale PID file; or delete `$PREFIX/var/lib/postgresql/postmaster.pid` if no Postgres is running. |
| `KeyError: 'GITHUB_CLIENT_ID'` (or another variable) on start | That variable is missing from `.env`. |
| Every client gets `401` after signing in | Your GitHub username isn't in `GITHUB_ALLOWED_USERS`, or the OAuth app's callback URL doesn't match your domain. |
| `server already running` from `start.sh` | Use `./start.sh restart`. |

## Security notes

- Anyone you allowlist can run any command on the phone with Termux's rights, including reading `.env` and `~/.pgpass`, so keep the allowlist to yourself.
- The home page and its API have no login: they are reachable from the phone and from the devices in `lan-allow.conf`, and only the page itself can call the API from a browser. Allow only your own devices, by fixed address (reserve them in the router), and only on a network you trust: another device given an allowed address on the same network gets the same access, including the MCP switch. Any app installed on the phone can also call `localhost/api/` directly.
- Never commit `.env`. It holds your OAuth secret and ngrok token.
