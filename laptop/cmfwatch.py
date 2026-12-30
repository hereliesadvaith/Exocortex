# /// script
# requires-python = ">=3.11"
# dependencies = ["bleak>=0.22", "cryptography>=42", "aiohttp>=3.9"]
# ///
"""Sync a CMF Watch Pro 2 to the Exocortex phone, from a Linux laptop.

The protocol follows Gadgetbridge's cmfwatchpro driver: AES-128-CBC packets on the
watch's vendor GATT service, a one-time pairing that derives an auth key, and a
per-connection session key from a nonce.

  uv run cmfwatch.py pair      one-time: negotiate the auth key with the watch. Unbinds
                               whatever app the watch was paired with (Nothing X, ...).
  uv run cmfwatch.py info      battery and firmware
  uv run cmfwatch.py sync      fetch new data from the watch and push it to the phone
  uv run cmfwatch.py push      push anything that didn't reach the phone yet
  uv run cmfwatch.py find      make the watch vibrate
  uv run cmfwatch.py reparse [id|last|all]
                               decode recorded sync sessions again and push them
  uv run cmfwatch.py serve     the service: syncs when the watch connects, every hour
                               while it stays connected, and on POST /sync from the
                               desktop start page (http://127.0.0.1:8787)

The watch hands each reading over once, so nothing is decoded before it's saved: every
BLE notification of a sync is written to ~/.local/share/cmfwatch/outbox.db (tables
sessions and packets, with the session key) the moment it arrives. Decoding reads from
there, and `reparse` can do it again after a fix. Each decoded sync is also kept as a
batch, marked unsent until the phone's watch.ingest accepts it.

The phone's addresses (one per Wi-Fi network, tried in turn) come from EXO_PHONES in
the start page's .env file (CMF_ENV, default ~/.srv/http/.env), read again before
every push, so editing it needs no restart. CMF_PHONE overrides it.

Settings (environment): CMF_ADDR (watch address), CMF_PHONE, CMF_ENV, CMF_PORT
(default 8787), CMF_DEBUG=1 (packet log).
"""
import asyncio
import hashlib
import json
import os
import secrets
import sqlite3
import struct
import subprocess
import sys
import time
import zlib
from pathlib import Path

from bleak import BleakClient, BleakScanner
from bleak.backends.device import BLEDevice
from cryptography.hazmat.primitives import padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

ADDR = os.environ.get("CMF_ADDR", "3C:B0:ED:3F:F0:55")
# The phone's address differs per Wi-Fi network: a list, tried in turn (the last one that worked first)
ENV_FILE = Path(os.environ.get("CMF_ENV", Path.home() / ".srv/http/.env"))
DEFAULT_PHONES = "http://192.168.20.3,http://192.168.1.3"


def env_file_value(key):
    """KEY=value from ENV_FILE (blank lines and # comments skipped, quotes stripped), or None."""
    try:
        for line in ENV_FILE.read_text().splitlines():
            k, sep, v = line.strip().partition("=")
            if sep and k.strip().removeprefix("export ").strip() == key:
                return v.split(" #")[0].strip().strip("\"'")
    except OSError:
        pass
    return None


def load_phones():
    raw = os.environ.get("CMF_PHONE") or env_file_value("EXO_PHONES") or DEFAULT_PHONES
    return [u.strip().rstrip("/") for u in raw.split(",") if u.strip()]


PHONES = load_phones()
PHONE = PHONES[0]
PORT = int(os.environ.get("CMF_PORT", "8787"))
DEBUG = bool(os.environ.get("CMF_DEBUG"))
CONF = Path.home() / ".config/cmfwatch"
KEYFILE = CONF / "authkey"
GOALS_SENT = CONF / "goals-sent.json"   # the goals last sent to the watch
OUTBOX = Path.home() / ".local/share/cmfwatch/outbox.db"
PHONE_NAME = b"Exocortex laptop"
DEV_PATH = "/org/bluez/hci0/dev_" + ADDR.replace(":", "_")

CONNECT_DELAY = 10          # s after the watch connects before syncing
MIN_GAP_AFTER_CONNECT = 600  # s: a reconnect within this long of a good sync doesn't sync again
HOURLY = 3600

CMD_READ, CMD_WRITE = "0000fff1-0000-1000-8000-00805f9b34fb", "0000fff2-0000-1000-8000-00805f9b34fb"
DATA_READ = "02f00000-0000-0000-0000-00000000ffe2"
SHELL_READ, SHELL_WRITE = "77d4ff02-2fe2-2334-0d35-9ccd078f529c", "77d4ff01-2fe2-2334-0d35-9ccd078f529c"
IV = bytes([0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x60, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x5A])
A5 = b"\xa5"

CMDS = {
    "ACTIVITY_DATA": (0x0056, 0x0001), "ACTIVITY_FETCH_1": (0xFFFF, 0x8005), "ACTIVITY_FETCH_2": (0xFFFF, 0x9057),
    "ACTIVITY_FETCH_ACK_1": (0xFFFF, 0x0005), "ACTIVITY_FETCH_ACK_2": (0xFFFF, 0xA057),
    "AUTH_NONCE_REPLY": (0xFFFF, 0x004C), "AUTH_NONCE_REQUEST": (0xFFFF, 0x804B),
    "AUTH_PAIR_REPLY": (0xFFFF, 0x0048), "AUTH_PAIR_REQUEST": (0xFFFF, 0x8047),
    "AUTH_PHONE_NAME": (0xFFFF, 0x8049), "AUTH_WATCH_MAC": (0xFFFF, 0x0049), "AUTH_FAILED": (0xFFFF, 0xA061),
    "AUTHENTICATED_CONFIRM_REPLY": (0xFFFF, 0x0004), "AUTHENTICATED_CONFIRM_REQUEST": (0xFFFF, 0x804D),
    "BATTERY": (0x005C, 0x0001), "FIND_WATCH": (0x005D, 0x0001),
    "FIRMWARE_VERSION_GET": (0xFFFF, 0x8006), "FIRMWARE_VERSION_RET": (0xFFFF, 0x0006),
    "HEART_RATE_RESTING": (0x00DA, 0x0001), "HEART_RATE_MANUAL_AUTO": (0x0053, 0x0001), "HEART_RATE_WORKOUT": (0x00E0, 0x0001),
    "SLEEP_DATA": (0x0058, 0x0001), "SPO2": (0x0055, 0x0001), "STRESS": (0x009D, 0x0001), "TIME": (0xFFFF, 0x8004),
    "GOALS_SET": (0x005E, 0x0001),
    "WORKOUT_SUMMARY": (0x0057, 0x0001), "WORKOUT_SUMMARY_V3": (0x0160, 0x0001), "WORKOUT_GPS": (0xFFFF, 0xA05A),
}
BY_CODE = {v: k for k, v in CMDS.items()}
PLAINTEXT = {"AUTH_PAIR_REQUEST", "AUTH_PAIR_REPLY"}


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def aes(key, data, enc):
    c = Cipher(algorithms.AES(key), modes.CBC(IV))
    if enc:
        p = padding.PKCS7(128).padder()
        e = c.encryptor()
        return e.update(p.update(data) + p.finalize()) + e.finalize()
    d = c.decryptor()
    u = padding.PKCS7(128).unpadder()
    return u.update(d.update(data) + d.finalize()) + u.finalize()


# ---- BlueZ link -----------------------------------------------------------------------

def _prop(iface, name):
    r = subprocess.run(["busctl", "get-property", "org.bluez", DEV_PATH, iface, name], capture_output=True, text=True)
    return r.stdout.strip() == "b true"


def le_ready():
    return _prop("org.bluez.Bearer.LE1", "Connected") and _prop("org.bluez.Device1", "ServicesResolved")


def watch_connected():
    return _prop("org.bluez.Device1", "Connected")


async def ensure_le():
    """The watch is dual-mode: Device1.Connect brings up classic (its audio) only, so
    connect the LE bearer explicitly and wait for its GATT services."""
    for _ in range(4):
        if le_ready():
            return
        subprocess.run(["busctl", "call", "org.bluez", DEV_PATH, "org.bluez.Bearer.LE1", "Connect"],
                       capture_output=True, timeout=30)
        for _ in range(20):
            await asyncio.sleep(0.5)
            if le_ready():
                await asyncio.sleep(1)  # the watch refuses GATT requests for a moment after connecting
                return
    raise RuntimeError("watch not reachable over Bluetooth LE")


# ---- protocol ---------------------------------------------------------------------------

class Parser:
    """Turns the watch's BLE notifications into messages: reassembles packets, decrypts
    them with the session key and joins multi-chunk messages. Used live and to decode
    recorded sessions again (cmfwatch.py reparse), so both always agree."""

    def __init__(self, key=None, fallback=None):
        self.key = key              # the session key (the pairing key while logging in)
        self.fallback = fallback    # the pairing key: the watch uses it before and during login
        self.bufs = {}
        self.chunks = {}
        self.last_raw = {}
        self.problems = []      # packets that couldn't be decoded

    def problem(self, msg):
        log("skipped a packet:", msg)
        self.problems.append(msg)

    def feed(self, uuid, raw, t):
        """One notification (received at Unix time t) -> list of (name, payload, code).
        name is None for commands nobody has decoded; "SHELL" carries shell text."""
        # BlueZ delivers each notification from this watch twice: drop exact repeats
        last = self.last_raw.get(uuid)
        if last and last[0] == raw and t - last[1] < 0.3:
            return []
        self.last_raw[uuid] = (raw, t)
        if uuid == SHELL_READ:
            return [("SHELL", raw.decode(errors="replace").strip(), "shell")]
        buf = self.bufs.get(uuid, b"") + raw
        if buf[0] != 0xF5:
            self.bufs[uuid] = b""
            return []
        plen = struct.unpack(">H", buf[1:3])[0]
        if plen > len(buf) - 11:
            self.bufs[uuid] = buf
            return []
        self.bufs[uuid] = b""
        _, _, cmd1, count, idx, cmd2 = struct.unpack(">BHHHHH", buf[:11])
        name = BY_CODE.get((cmd1, cmd2))
        code = f"{cmd1:04x}/{cmd2:04x}"
        payload = b""
        if plen:
            if name not in PLAINTEXT:
                # Try the session key, then the pairing key (ffff/a062, sent as soon as the
                # watch connects, uses that). A packet neither opens is skipped, never fatal;
                # its raw bytes stay in the recording.
                payload = None
                for k in dict.fromkeys(k for k in (self.key, self.fallback) if k):
                    try:
                        dec = aes(k, buf[11:11 + plen], False)
                    except Exception:
                        continue
                    if zlib.crc32(dec[:-4]) == struct.unpack("<I", dec[-4:])[0]:
                        payload = dec[:-4]
                        break
                if payload is None:
                    self.problem(f"{name or code}: couldn't decrypt {plen} bytes: {buf[:64].hex()}")
                    return []
            else:
                payload = buf[11:]
        if count > 1:
            acc = self.chunks.setdefault(code, bytearray())
            if idx == 1:
                acc.clear()
            acc += payload
            if idx != count:
                return []
            payload = bytes(self.chunks.pop(code))
        return [(name, payload, code)]


class Recorder:
    """Saves every notification of a sync session in the outbox, as it arrives and before
    anything is decoded, with the session key: a decoding mistake can then be fixed and
    the session decoded again, and nothing the watch sends is ever lost."""

    def __init__(self, trigger):
        self.db = outbox()
        self.id = self.db.execute("insert into sessions (started_at, trigger) values (?, ?)",
                                  (time.time(), trigger)).lastrowid
        self.db.commit()

    def packet(self, uuid, raw, t):
        self.db.execute("insert into packets (session, received_at, uuid, raw) values (?, ?, ?, ?)",
                        (self.id, t, uuid, raw))
        self.db.commit()

    def set_key(self, key):
        self.db.execute("update sessions set key = ? where id = ?", (key, self.id))
        self.db.commit()


class Watch:
    def __init__(self, client, recorder=None, pairing_key=None):
        self.c = client
        self.rec = recorder
        self.parser = Parser(fallback=pairing_key)
        self.q = asyncio.Queue()
        self.shell = asyncio.Queue()
        self.messages = []      # every decoded (name, payload) this session

    @property
    def key(self):
        return self.parser.key

    @key.setter
    def key(self, value):
        self.parser.key = value
        if self.rec and value:
            self.rec.set_key(value)

    @property
    def problems(self):
        return self.parser.problems

    async def send(self, name, payload=b""):
        cmd1, cmd2 = CMDS[name]
        mtu = max(self.c.mtu_size, 23)
        if name in PLAINTEXT:
            size = (mtu - 3) - 11 - 4 - 2
            parts = [payload[i:i + size] for i in range(0, len(payload), size)] or [b""]
            chunks = [p + struct.pack("<I", zlib.crc32(p)) for p in parts]
        else:
            size = (((mtu - 3) - 11) // 16) * 16 - 5
            parts = [payload[i:i + size] for i in range(0, len(payload), size)]
            chunks = [aes(self.key, p + struct.pack("<I", zlib.crc32(p)), True) for p in parts] or [b""]
        for i, ch in enumerate(chunks, 1):
            pkt = struct.pack(">BHHHHH", 0xF5, len(ch), cmd1, len(chunks), i, cmd2) + ch
            if DEBUG:
                log("->", name, pkt.hex())
            await self.c.write_gatt_char(CMD_WRITE, pkt, response=True)

    def on_notify(self, char, data: bytearray):
        uuid, raw, t = char.uuid, bytes(data), time.time()
        if self.rec:
            self.rec.packet(uuid, raw, t)     # saved first, decoded after
        if DEBUG:
            log("<-", uuid[4:8], raw.hex())
        for name, payload, code in self.parser.feed(uuid, raw, t):
            if name == "SHELL":
                self.shell.put_nowait(payload)
            elif name is None:
                if DEBUG:
                    log(f"undecoded command {code}: {payload.hex()}")
            else:
                self.messages.append((name, payload))
                self.q.put_nowait((name, payload))

    async def expect(self, *names, timeout=15):
        deadline = time.monotonic() + timeout
        while True:
            item = await asyncio.wait_for(self.q.get(), max(0.1, deadline - time.monotonic()))
            if item[0] == "AUTH_FAILED":
                raise RuntimeError(f"watch: {item[0].lower().replace('_', ' ')} ({item[1]})")
            if not names or item[0] in names:
                return item

    async def pair(self):
        await self.c.write_gatt_char(SHELL_WRITE, b"AT GETSECRET", response=True)
        resp = await asyncio.wait_for(self.shell.get(), 10)
        if not (resp.startswith("GETSECRET:") and resp.endswith(",OK")):
            raise RuntimeError(f"GETSECRET failed: {resp!r}")
        app_secret = bytes.fromhex(resp[10:42])
        r1 = secrets.token_bytes(16)
        await self.send("AUTH_PAIR_REQUEST", r1 + hashlib.sha256(r1 + app_secret).digest())
        _, p = await self.expect("AUTH_PAIR_REPLY")
        r2, sig2 = p[:16], p[16:48]
        if hashlib.sha256(r2 + app_secret).digest() != sig2:
            raise RuntimeError("watch signature mismatch")
        key = hashlib.sha256(r1 + r2 + app_secret).digest()[:16]
        CONF.mkdir(parents=True, exist_ok=True)
        KEYFILE.write_text(key.hex())
        KEYFILE.chmod(0o600)
        log(f"paired; auth key saved to {KEYFILE}")
        return key

    async def login(self, key):
        self.key = key
        await self.send("AUTH_PHONE_NAME", A5 + PHONE_NAME)
        await self.expect("AUTH_WATCH_MAC")
        await self.send("AUTH_NONCE_REQUEST", A5)
        _, nonce = await self.expect("AUTH_NONCE_REPLY")
        self.key = hashlib.sha256(nonce + key).digest()[:16]
        await self.send("AUTHENTICATED_CONFIRM_REQUEST", A5)
        await self.expect("AUTHENTICATED_CONFIRM_REPLY")

    async def set_time(self):
        now = time.time()
        off = -time.altzone if time.localtime(now).tm_isdst > 0 else -time.timezone
        await self.send("TIME", struct.pack(">ii", int(now), off * 1000))

    async def send_goals(self, goals):
        """Daily goals to the watch, if they changed since they were last sent."""
        g = {k: int(goals[k]) for k in ("step_goal", "distance_goal_m", "calorie_goal")}
        try:
            if json.loads(GOALS_SENT.read_text()) == g:
                return False
        except (OSError, ValueError):
            pass
        await self.send("GOALS_SET", struct.pack(">xxHxxHH", g["step_goal"], g["distance_goal_m"], g["calorie_goal"]))
        GOALS_SENT.write_text(json.dumps(g))
        log(f"goals sent to the watch: {g['step_goal']} steps, {g['distance_goal_m']} m, {g['calorie_goal']} kcal")
        return True

    async def fetch(self, goals=None):
        """Everything the watch hasn't handed over yet, as a watch.ingest batch."""
        await self.set_time()
        if goals:
            await self.send_goals(goals)
        await self.send("FIRMWARE_VERSION_GET")
        await self.send("ACTIVITY_FETCH_1", A5)
        while True:
            try:
                n, p = await self.expect(timeout=30)
            except asyncio.TimeoutError:
                log("no more data from the watch (timed out)")
                break
            if n == "ACTIVITY_FETCH_ACK_1":
                if p[:1] == b"\x01":
                    await self.send("ACTIVITY_FETCH_2", A5)
                elif p[:1] == b"\x02":
                    break
        return build_batch(self.messages)


def build_batch(messages):
    """Decoded messages -> a watch.ingest batch. The watch also sends sleep, SpO2 and
    stress; those aren't kept (they stay in the recording)."""
    b = {"device": {"address": ADDR}, "activity": [], "heart_rate": [], "resting_hr": [],
         "workouts": [], "gps": []}
    for n, p in messages:
        if n == "BATTERY":
            b["device"].update(battery=p[0], charging=len(p) > 1 and p[1] == 1)
        elif n == "FIRMWARE_VERSION_RET":
            b["device"]["firmware"] = ".".join(str(x) for x in p)
        elif n == "ACTIVITY_DATA":
            for i in range(0, len(p) - len(p) % 32, 32):
                b["activity"].append(list(struct.unpack_from("<IIII", p, i)))
        elif n in ("HEART_RATE_MANUAL_AUTO", "HEART_RATE_WORKOUT"):
            src = "workout" if n == "HEART_RATE_WORKOUT" else "auto"
            for i in range(0, len(p) - len(p) % 8, 8):
                b["heart_rate"].append([*struct.unpack_from("<Ii", p, i), src])
        elif n == "HEART_RATE_RESTING":
            for i in range(0, len(p) - len(p) % 5, 5):
                b["resting_hr"].append(list(struct.unpack_from("<IB", p, i)))
        elif n == "WORKOUT_SUMMARY":
            # 54 bytes a workout on the Watch Pro 2 (32 on the first Watch Pro)
            size = 54 if len(p) % 54 == 0 else 32 if len(p) % 32 == 0 else 0
            if not size:
                log(f"workout summary of {len(p)} bytes not understood: {p.hex()}")
            for i in range(0, len(p) if size else 0, size or 1):
                b["workouts"].append(parse_workout(p[i:i + size]))
        elif n == "WORKOUT_SUMMARY_V3":
            log(f"workout summary v3 (newer watches) not decoded: {p.hex()}")
        elif n == "WORKOUT_GPS":
            for i in range(0, len(p) - len(p) % 12, 12):
                ts, lon, lat = struct.unpack_from("<Iii", p, i)
                b["gps"].append([ts, lat / 1e7, lon / 1e7])
    return dedupe(b)


def dedupe(b):
    """The watch repeats some readings; keep one per timestamp."""
    for k in ("activity", "heart_rate", "resting_hr", "gps"):
        if k in b:
            b[k] = list({r[0]: r for r in b[k]}.values())
    if "workouts" in b:
        b["workouts"] = list({w["start"]: w for w in b["workouts"]}.values())
    return b


def parse_workout(p):
    """One workout summary (layout from Gadgetbridge's CmfWorkoutSummaryParser, v1)."""
    start, duration, sport, hr, kcal, steps, dist, pace = struct.unpack_from("<IHBBHIIH", p, 0)
    end, gps = struct.unpack_from("<IB", p, 26)
    w = {"start": start, "end": end, "sport": sport, "duration_s": duration, "hr_avg": hr, "calories": kcal,
         "steps": steps, "distance_m": dist, "pace_s_km": pace, "has_gps": gps == 1, "raw": p.hex()}
    if len(p) >= 54:
        load, aerobic, anaerobic, recovery, *zones, score = struct.unpack_from("<4H5HI", p, 32)
        w.update(training_load=load, aerobic=round(aerobic / 100, 1), anaerobic=round(anaerobic / 100, 1),
                 recovery_min=recovery, zones_min=zones, score=round(score / 1000))
    return w


async def with_watch(fn, pairing=False, recorder=None):
    """Connect over LE, log in (or pair), run fn(watch), and leave the link up:
    disconnecting through BlueZ would also drop the watch's audio link."""
    await ensure_le()
    dev = BLEDevice(ADDR, "CMF Watch", {"path": DEV_PATH, "props": {}})
    client = BleakClient(dev, timeout=30)
    await client.connect()
    try:
        await client._backend._acquire_mtu()
    except Exception:
        pass
    key = None
    if not pairing:
        if not KEYFILE.exists():
            raise RuntimeError("not paired yet: run `cmfwatch.py pair`")
        key = bytes.fromhex(KEYFILE.read_text().strip())
    w = Watch(client, None if pairing else recorder, key)   # pairing carries the key exchange: never recorded
    for ch in (CMD_READ, DATA_READ, SHELL_READ):
        await client.start_notify(ch, w.on_notify)
    try:
        if pairing:
            key = await w.pair()
        await w.login(key)
        return await fn(w)
    finally:
        for ch in (CMD_READ, DATA_READ, SHELL_READ):
            try:
                await client.stop_notify(ch)
            except Exception:
                pass


# ---- outbox and phone ----------------------------------------------------------------------

def outbox():
    OUTBOX.parent.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(OUTBOX)
    os.chmod(OUTBOX, 0o600)   # recordings hold session keys
    db.executescript("""
      pragma journal_mode = wal;
      create table if not exists batches (
        id integer primary key, created integer not null, trigger text not null,
        payload text not null, pushed_at integer);
      -- every notification of every sync session, saved before decoding
      create table if not exists sessions (
        id integer primary key, started_at real not null, trigger text not null,
        key blob, batch integer references batches);
      create table if not exists packets (
        id integer primary key, session integer not null references sessions,
        received_at real not null, uuid text not null, raw blob not null);
      create index if not exists packets_session on packets (session, id);""")
    return db


def counts_of(batch):
    return {k: len(v) for k, v in batch.items() if isinstance(v, list) and v and k != "problems"}


async def find_phone(s):
    """The first phone address that answers, starting with the last one that worked."""
    global PHONE, PHONES
    PHONES = load_phones()
    for url in ([PHONE] if PHONE in PHONES else []) + [u for u in PHONES if u != PHONE]:
        try:
            async with s.get(f"{url}/api/apps", timeout=aiohttp_timeout(3)) as r:
                if r.status < 300:
                    PHONE = url
                    return url
        except Exception:
            pass
    return None


def aiohttp_timeout(total):
    import aiohttp
    return aiohttp.ClientTimeout(total=total)


async def push_pending():
    """Send every unsent batch to the phone, oldest first. Returns (sent, still pending)."""
    import aiohttp
    db = outbox()
    rows = db.execute("select id, payload from batches where pushed_at is null order by id").fetchall()
    sent = 0
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=20)) as s:
        if rows and not await find_phone(s):
            log(f"phone not reachable at {', '.join(PHONES)}; {len(rows)} batch(es) waiting")
            rows = []
        for bid, payload in rows:
            try:
                async with s.post(f"{PHONE}/api/rpc/ingest", data=json.dumps({"batch": json.loads(payload)}),
                                  headers={"Content-Profile": "watch", "Content-Type": "application/json"}) as r:
                    if r.status >= 300:
                        raise RuntimeError(f"phone answered {r.status}: {(await r.text())[:200]}")
            except Exception as e:
                log(f"push failed, {len(rows) - sent} batch(es) waiting: {e}")
                break
            db.execute("update batches set pushed_at = ? where id = ?", (int(time.time()), bid))
            db.commit()
            sent += 1
    pending = db.execute("select count(*) from batches where pushed_at is null").fetchone()[0]
    return sent, pending


async def phone_goals():
    """The goals set in the app, or None if the phone can't be reached."""
    import aiohttp
    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=8)) as s:
            if not await find_phone(s):
                return None
            async with s.get(f"{PHONE}/api/rpc/goals", headers={"Accept-Profile": "watch"}) as r:
                return await r.json() if r.status < 300 else None
    except Exception as e:
        log(f"couldn't read the goals from the phone: {e}")
        return None


async def sync(trigger="manual"):
    """Fetch from the watch, save to the outbox, push to the phone. Never raises."""
    started = int(time.time())
    error = None
    goals = await phone_goals()
    session = {}
    rec = Recorder(trigger)
    try:
        batch = await asyncio.wait_for(
            with_watch(lambda w: session.setdefault("w", w).fetch(goals), recorder=rec), 180)
    except Exception as e:
        error = str(e) or type(e).__name__
        # Keep whatever arrived before the failure: the watch counts it as delivered
        # (and every notification is in the recording anyway)
        w = session.get("w")
        batch = build_batch(w.messages) if w and w.messages else {}
        log(f"sync ({trigger}) failed: {error}" + (f"; kept {sum(counts_of(batch).values())} samples received before it" if counts_of(batch) else ""))
    w = session.get("w")
    if w and w.problems:
        batch["problems"] = w.problems
    counts = counts_of(batch)
    if batch.get("problems"):
        counts["skipped packets"] = len(batch["problems"])   # shows in the app's sync log
    batch["run"] = {"started_at": started, "finished_at": int(time.time()), "trigger": trigger,
                    "ok": error is None, "error": error, "counts": counts}
    db = outbox()
    bid = db.execute("insert into batches (created, trigger, payload) values (?, ?, ?)",
                     (started, trigger, json.dumps(batch))).lastrowid
    db.execute("update sessions set batch = ? where id = ?", (bid, rec.id))
    db.commit()
    sent, pending = await push_pending()
    device = batch.get("device", {})
    result = {"ok": error is None, "error": error, "trigger": trigger, "at": started, "counts": counts,
              "samples": sum(v for k, v in counts.items() if k != "skipped packets"), "battery": device.get("battery"),
              "pushed": pending == 0, "pending": pending}
    if error is None:
        log(f"sync ({trigger}): {result['samples']} new samples {counts}, battery {device.get('battery')}%, "
            f"{'on the phone' if pending == 0 else f'{pending} batch(es) waiting for the phone'}")
    return result


async def reparse(which):
    """Decode recorded sessions again and send the result to the phone (watch.ingest
    ignores what it already has). which: a session id, "last", or "all"."""
    db = outbox()
    if which == "all":
        ids = [r[0] for r in db.execute("select id from sessions order by id")]
    elif which == "last":
        ids = [r[0] for r in db.execute("select id from sessions order by id desc limit 1")]
    else:
        ids = [int(which)]
    for sid in ids:
        key, trigger, started = db.execute("select key, trigger, started_at from sessions where id = ?", (sid,)).fetchone()
        parser = Parser(key, bytes.fromhex(KEYFILE.read_text().strip()) if KEYFILE.exists() else None)
        messages = []
        n = 0
        for uuid, raw, t in db.execute("select uuid, raw, received_at from packets where session = ? order by id", (sid,)):
            n += 1
            messages += [(name, p) for name, p, _ in parser.feed(uuid, bytes(raw), t) if name not in (None, "SHELL")]
        batch = build_batch(messages)
        if parser.problems:
            batch["problems"] = parser.problems
        counts = counts_of(batch)
        print(f"session {sid} ({trigger}, {time.strftime('%Y-%m-%d %H:%M', time.localtime(started))}): "
              f"{n} notifications, {len(messages)} messages -> {counts or 'nothing'}"
              + (f", {len(parser.problems)} undecodable" if parser.problems else ""))
        if counts:
            db.execute("insert into batches (created, trigger, payload) values (?, ?, ?)",
                       (int(time.time()), "reparse", json.dumps(batch)))
            db.commit()
    sent, pending = await push_pending()
    print(f"sent {sent} batch(es) to the phone, {pending} waiting")


# ---- service ---------------------------------------------------------------------------

class Service:
    def __init__(self):
        self.lock = asyncio.Lock()
        self.last = None            # result of the last sync
        self.last_ok_at = 0
        self.last_try_at = 0
        self.running = None         # task of the sync in progress

    async def run_sync(self, trigger):
        if self.running and not self.running.done():
            return await asyncio.shield(self.running)
        self.running = asyncio.create_task(self._sync(trigger))
        return await asyncio.shield(self.running)

    async def _sync(self, trigger):
        async with self.lock:
            self.last_try_at = time.time()
            res = await sync(trigger)
            self.last = res
            if res["ok"]:
                self.last_ok_at = res["at"]
            return res

    def status(self):
        pending = outbox().execute("select count(*) from batches where pushed_at is null").fetchone()[0]
        return {"syncing": bool(self.running and not self.running.done()), "connected": watch_connected(),
                "paired": KEYFILE.exists(), "last": self.last, "last_ok_at": self.last_ok_at or None,
                "pending": pending, "phone": PHONE, "phones": PHONES}

    async def on_connect(self):
        await asyncio.sleep(CONNECT_DELAY)
        # Our own LE connect, and a link that flaps, both look like the watch connecting
        if time.time() - self.last_ok_at < MIN_GAP_AFTER_CONNECT or time.time() - self.last_try_at < 180:
            return
        if watch_connected():
            await self.run_sync("connect")

    async def watch_bluez(self):
        """Sync when the watch (re)connects: comes back in range, laptop wakes, ..."""
        from dbus_fast import BusType, Message
        from dbus_fast.aio import MessageBus
        bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
        rule = (f"type='signal',interface='org.freedesktop.DBus.Properties',"
                f"member='PropertiesChanged',path='{DEV_PATH}'")
        await bus.call(Message(destination="org.freedesktop.DBus", path="/org/freedesktop/DBus",
                               interface="org.freedesktop.DBus", member="AddMatch", signature="s", body=[rule]))

        def handler(msg):
            if msg.member != "PropertiesChanged" or msg.path != DEV_PATH:
                return
            iface, changed = msg.body[0], msg.body[1]
            if iface == "org.bluez.Device1" and "Connected" in changed and changed["Connected"].value:
                log("watch connected")
                asyncio.get_running_loop().create_task(self.on_connect())
        bus.add_message_handler(handler)
        await bus.wait_for_disconnect()

    async def hourly(self):
        await asyncio.sleep(60)
        while True:
            if watch_connected() and time.time() - self.last_ok_at >= HOURLY - 120:
                await self.run_sync("hourly")
            await asyncio.sleep(300)

    async def serve(self):
        from aiohttp import web
        allowed = {"http://localhost", "http://127.0.0.1"}

        @web.middleware
        async def cors(request, handler):
            resp = web.Response(status=204) if request.method == "OPTIONS" else await handler(request)
            origin = request.headers.get("Origin")
            if origin in allowed:
                resp.headers.update({"Access-Control-Allow-Origin": origin,
                                     "Access-Control-Allow-Methods": "GET, POST",
                                     "Access-Control-Allow-Headers": "Content-Type",
                                     "Access-Control-Allow-Private-Network": "true", "Vary": "Origin"})
            return resp

        async def status(_):
            return web.json_response(self.status())

        async def do_sync(_):
            res = await self.run_sync("button")
            return web.json_response(res, status=200 if res["ok"] else 502)

        async def do_find(_):
            try:
                async with self.lock:
                    await asyncio.wait_for(with_watch(lambda w: w.send("FIND_WATCH")), 60)
                return web.json_response({"ok": True})
            except Exception as e:
                return web.json_response({"ok": False, "error": str(e)}, status=502)

        app = web.Application(middlewares=[cors])
        app.add_routes([web.get("/status", status), web.post("/sync", do_sync), web.post("/find", do_find),
                        web.route("OPTIONS", "/{tail:.*}", status)])
        runner = web.AppRunner(app, access_log=None)
        await runner.setup()
        await web.TCPSite(runner, "127.0.0.1", PORT).start()
        log(f"listening on http://127.0.0.1:{PORT}; watch {ADDR}; phone {' or '.join(PHONES)}")
        pending = await push_pending()
        if pending[0]:
            log(f"pushed {pending[0]} waiting batch(es)")
        if watch_connected():
            asyncio.get_running_loop().create_task(self.on_connect())
        await asyncio.gather(self.watch_bluez(), self.hourly())


async def main(action):
    if action == "serve":
        await Service().serve()
    elif action == "pair":
        await with_watch(lambda w: asyncio.sleep(0), pairing=True)
    elif action == "info":
        async def info(w):
            await w.send("FIRMWARE_VERSION_GET")
            out = {}
            try:
                while len(out) < 2:
                    n, p = await w.expect("FIRMWARE_VERSION_RET", "BATTERY", timeout=8)
                    out["firmware" if n == "FIRMWARE_VERSION_RET" else "battery"] = (
                        ".".join(str(x) for x in p) if n == "FIRMWARE_VERSION_RET" else p[0])
            except asyncio.TimeoutError:
                pass
            return out
        print(json.dumps(await with_watch(info), indent=2))
    elif action == "sync":
        print(json.dumps(await sync("manual"), indent=2))
    elif action == "push":
        sent, pending = await push_pending()
        print(f"sent {sent}, still waiting {pending}")
    elif action == "find":
        await with_watch(lambda w: w.send("FIND_WATCH"))
    elif action == "reparse":
        await reparse(sys.argv[2] if len(sys.argv) > 2 else "last")


if __name__ == "__main__":
    act = sys.argv[1] if len(sys.argv) > 1 else ""
    if act not in ("pair", "info", "sync", "push", "find", "serve", "reparse"):
        sys.exit(__doc__)
    asyncio.run(main(act))
