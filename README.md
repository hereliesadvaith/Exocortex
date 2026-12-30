# Desktop

The laptop side of Exocortex: a browser start page in the same style as the phone (monochrome, dot-matrix type, one red accent) with a clock, a search bar, your shortcuts, and the phone's apps in a slide-out panel. It's a single static page served by nginx on the laptop at **http://localhost/** and set as the browser's startup and new-tab page.

![The start page in dark mode, with TV Time open in the side panel](docs/desktop-dark.png)

![The start page in light mode](docs/desktop-light.png)

Unlike the other branches, this isn't a phone app: nothing here runs on the phone or touches its database. The page only reads from the phone over home Wi-Fi, through the home page's API (`/api/apps`) and the app pages themselves.

```
laptop browser ──► nginx on the laptop (http://localhost/) ──► this branch: index.html, fonts/, icons/
      │
      └── home Wi-Fi ──► phone nginx :80 (lan-allow.conf) ─┬─ /api/apps   the apps list, for the icon rail
                                                            └─ /<app>/     each app, shown in the side panel
```

## What's on it

| Part | |
|---|---|
| **Clock** | Hours and minutes in Doto (the phone's display font), a blinking red colon, and the date and seconds below. Click it to switch between 24-hour and 12-hour time. |
| **Search** | Searches Google in a new tab. Anything that looks like an address (`github.com`, `localhost:8069`, `https://...`) opens directly instead. |
| **Shortcuts** | Your own tiles, opened in a new tab. Each tile shows a dot-matrix icon picked from the site's name or address, or one you choose; with no match, the first letter. Drag to reorder. The **+** tile and editing only show in **Edit** mode (or right-click a tile). |
| **Phone apps** | A column of the phone apps' icons on the right edge. Click one, or press its key, and the app slides in from the right in a phone-sized panel; the rest of the page moves left to make room. Each app loads the first time you open it and stays loaded, so switching is instant. ↻ reloads it. |
| **Watch sync** | A sync button under the phone apps, shown when the [`watch`](https://github.com/hereliesadvaith/exocortex/tree/watch) branch's sync service runs on the laptop (`http://127.0.0.1:8787`). Click it to sync the watch now; it spins while any sync runs (the service also syncs by itself when the watch connects, and hourly). Hover it for the last sync, or the result of the one you just started; a red dot means the last sync failed or something is still waiting to reach the phone. An open Watch panel reloads after a sync. |
| **Theme** | Auto (follows the system), dark or light, from the button at the bottom. The colours are the phone's (`/ui.css` on `main`). |

Shortcuts, the theme and the clock format are saved in the browser's `localStorage` for `http://localhost` (keys `sp.links`, `sp.theme`, `sp.h12`); clearing that site's data resets them.

### Keyboard

| Key | |
|---|---|
| `/` | Focus the search bar (`Esc` leaves it) |
| `1`–`9` | Open shortcut 1 to 9 |
| A phone app's key | Open or close that app's panel. The key is the first letter of the app's name not already taken (Watch `W`, Todos `T`, Jobs `J`, TV Time `V`); hover an icon to see it. |
| `Esc` | Close the panel (when the focus isn't inside the app) |

Keys don't fire while you're typing in a field, or while the focus is inside an app in the panel; click outside the panel, or use ✕, to close it then.

## Set up

### 1. Serve the page on the laptop

The page has to be served from exactly **`http://localhost`** (port 80): it's the only origin the phone's API lets a browser page call. Opened as a file, or on another port, the start page still works but the phone apps don't appear.

```sh
git clone -b desktop https://github.com/hereliesadvaith/exocortex.git ~/.srv/http
```

Point nginx at it. In `/etc/nginx/nginx.conf`, inside `location / { ... }` of the `localhost` server:

```nginx
root   /home/<you>/.srv/http;
```

nginx's worker runs as its own user (`http` on Arch and CachyOS, `www-data` on Debian and Ubuntu), which can't enter a home folder that's private (`drwx------`). Let that one user pass through your home folder without being able to list or read anything else in it, then reload:

```sh
setfacl -m u:http:x ~                      # www-data on Debian/Ubuntu
sudo nginx -t && sudo systemctl reload nginx
```

A `403 Forbidden` means a folder on the way blocks nginx: `namei -l ~/.srv/http/index.html` shows which.

To update later: `git -C ~/.srv/http pull`. Nothing needs restarting.

### 2. Make it the browser's start page

Chrome: Settings → On startup → **Open a specific page** → `http://localhost/`. Settings → Appearance → **Show home button** → `http://localhost/` for the home button too. (Chrome's new-tab page can only be replaced by an extension.)

### 3. Let the laptop reach the phone

On the phone, add the laptop's address to the home page's allowlist and reload nginx (see "How it works" in the [`main` README](https://github.com/hereliesadvaith/exocortex#how-it-works)):

```sh
echo 'allow 192.168.20.4;  # laptop' >> $PREFIX/etc/nginx/lan-allow.conf
nginx -s reload
```

Then put the phone's address in `~/.srv/http/.env` (next to `index.html`; it's in `.gitignore`, so `git pull` leaves it alone). The phone gets a different address on each Wi-Fi network, so it's a comma-separated list; the page asks all of them at once and uses the first that answers:

```sh
echo 'EXO_PHONES=http://192.168.20.3,http://192.168.1.3' > ~/.srv/http/.env
```

Without the file, the page uses the list at the top of the phone-apps part of `index.html`. The page reads `.env` on every load, so a change shows on the next new tab; the [`watch`](https://github.com/hereliesadvaith/exocortex/tree/watch) sync service reads the same line. nginx here listens only on `127.0.0.1`, so serving the file exposes it to nothing but this laptop.

Reserve the addresses in the router (DHCP reservation) so they don't change. Check from the laptop: `curl http://<phone>/api/apps` lists the apps, and the icon rail appears on the start page.

## Settings in `index.html`

| | |
|---|---|
| `SEARCH_URL` | The search engine; the query is appended to it |
| `PHONE` | The phone's address on the Wi-Fi |
| `ICON_ALIASES` | Sites whose icon name differs from their domain (`mail.google.com` → `gmail`, `chatgpt.com` → `openai`, ...) |

## Files

| Path | |
|---|---|
| `index.html` | The whole page: markup, styles and script |
| `fonts/` | Doto and Space Mono (the phone's fonts), with their licences |
| `icons/` | Dot-matrix SVG icons from [Doticons](https://github.com/eduardconstantin/doticons) (MIT, `icons/LICENSE`), plus `claude.svg` drawn for this page in the same style. `index.json` lists them for the icon picker. |
| `docs/` | The screenshots above |

Add an icon by dropping a single-colour SVG into `icons/` and adding its name to `icons/index.json`; it's drawn as a mask in the text colour, so it follows the theme.

## Limits

- **Home Wi-Fi only.** On the phone's hotspot or any other network the phone refuses the laptop (or can't be reached), so the icon rail doesn't appear; the rest of the page works as usual. It waits at most 2.5 seconds for the phone and doesn't hold anything else up.
- **No login.** The laptop gets the same access to the phone's API as the phone's own home page, including the MCP switch. Only add your own devices to `lan-allow.conf`.
- **Themes inside the panel** follow the system. If you force the start page to dark or light and it differs from the system, the app in the panel shows the other theme.
- **"HOME"** inside an app opens the phone's home page in the panel; ↻ brings the app back.
