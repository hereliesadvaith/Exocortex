-- Watch: schema "watch". Safe to run again; install.sh applies it.
--
-- Activity, heart rate and workouts from a CMF Watch Pro 2, synced by the Exocortex
-- Android app on this phone (the android branch) and saved here through watch.ingest.
--
-- watch.activity     the watch's running totals for the day: steps, distance (m) and
--                    calories (kcal) at each sample. They reset at midnight, so a
--                    day's total is its largest value.
-- watch.heart_rate   heart rate readings (automatic and manual, or during a workout)
-- watch.resting_hr   the watch's resting heart rate estimates
-- watch.workouts     one row per workout, as the watch summarises it
-- watch.gps          GPS points recorded during workouts (a workout's route is the
--                    points between its start and end)
-- watch.device       the watch's battery and firmware at the last sync (one row)
-- watch.settings     the watch's settings (one row), edited in the Android app and
--                    applied to the watch at the next sync: daily goals, health
--                    monitoring, and what the phone does for the watch
-- watch.sync_runs    every sync: when, why, what it brought, errors
--
-- Days are the database time zone's days (Asia/Kolkata on the phone).
--
-- The page calls the functions at the end through PostgREST (/api/rpc/<fn> with the
-- "watch" profile). They're SECURITY DEFINER: the API role (home_web) can call them
-- and nothing else in this schema.

create schema if not exists watch;

create table if not exists watch.activity (
    ts timestamptz primary key,
    steps integer not null,
    distance integer not null,
    calories integer not null
);

create table if not exists watch.heart_rate (
    ts timestamptz primary key,
    bpm smallint not null check (bpm between 20 and 250),
    source text not null default 'auto' check (source in ('auto', 'workout'))
);

create table if not exists watch.resting_hr (
    ts timestamptz primary key,
    bpm smallint not null check (bpm between 20 and 250)
);

create table if not exists watch.workouts (
    id integer generated always as identity primary key,
    started_at timestamptz not null unique,
    ended_at timestamptz,
    sport smallint not null,          -- the watch's sport code; the page names them
    duration_s integer,               -- active time (pauses excluded)
    hr_avg smallint,
    calories integer,                 -- kcal
    steps integer,
    distance_m integer,
    pace_s_km integer,                -- average pace, seconds per km
    has_gps boolean not null default false,
    training_load integer,
    aerobic numeric(3, 1),            -- training effect, 0.0-5.0
    anaerobic numeric(3, 1),
    recovery_min integer,             -- recovery time
    zones_min integer[],              -- minutes in warm-up, fat burn, aerobic, anaerobic, maximum
    score integer,                    -- activity score
    raw text not null                 -- the summary as the watch sent it, hex
);

create table if not exists watch.gps (
    ts timestamptz primary key,
    lat double precision not null check (lat between -90 and 90),
    lon double precision not null check (lon between -180 and 180)
);

create table if not exists watch.device (
    id smallint primary key default 1 check (id = 1),
    address text,
    battery smallint,
    charging boolean,
    firmware text,
    updated_at timestamptz
);

create table if not exists watch.settings (
    id smallint primary key default 1 check (id = 1),
    step_goal integer not null default 8000 check (step_goal between 100 and 65000),
    calorie_goal integer not null default 400 check (calorie_goal between 10 and 9999),
    distance_goal_m integer not null default 5000 check (distance_goal_m between 100 and 65000)
);
insert into watch.settings (id) values (1) on conflict do nothing;

-- Settings the app sends to the watch. null: not set here, the watch keeps its own.
alter table watch.settings
  add column if not exists hr_monitoring boolean,             -- continuous heart rate
  add column if not exists hr_alert_low integer check (hr_alert_low = 0 or hr_alert_low between 30 and 100),
  add column if not exists hr_alert_high integer check (hr_alert_high = 0 or hr_alert_high between 100 and 220),
  add column if not exists hr_alert_active_high integer       -- during a workout
    check (hr_alert_active_high = 0 or hr_alert_active_high between 100 and 220),
  add column if not exists spo2_alert_low integer check (spo2_alert_low = 0 or spo2_alert_low between 70 and 99),
  add column if not exists spo2_monitoring boolean,           -- all-day SpO2
  add column if not exists stress_monitoring boolean,
-- What the phone does for the watch (alert thresholds: 0 = off)
  add column if not exists notify_enabled boolean not null default false,  -- forward phone notifications
  add column if not exists notify_apps text[] not null default '{}',       -- ... from these apps (package names)
  add column if not exists find_phone boolean not null default true,       -- the watch can ring the phone
  add column if not exists weather_enabled boolean not null default false, -- weather to the watch (Open-Meteo)
  add column if not exists weather_place text,
  add column if not exists weather_lat double precision check (weather_lat between -90 and 90),
  add column if not exists weather_lon double precision check (weather_lon between -180 and 180),
  add column if not exists gps_assist boolean not null default false;      -- the phone's location, for faster GPS fixes

create table if not exists watch.sync_runs (
    id integer generated always as identity primary key,
    started_at timestamptz not null,
    finished_at timestamptz,
    trigger text not null default 'button',   -- connect, hourly, button (the app), manual
    ok boolean not null,
    counts jsonb not null default '{}',
    error text
);

-- ---- reading ---------------------------------------------------------------------

-- The Today and Watch tabs: today's totals and heart rate, goals, device, latest syncs.
create or replace function watch.state() returns jsonb
language sql stable security definer set search_path = watch, pg_temp as $$
  with b as (select (current_date::timestamp at time zone current_setting('TimeZone')) as t0)
  select jsonb_build_object(
    'today', current_date,
    'device', (select to_jsonb(d) - 'id' from watch.device d),
    'settings', (select to_jsonb(s) - 'id' from watch.settings s),
    'totals', (select jsonb_build_object('steps', coalesce(max(a.steps), 0), 'distance', coalesce(max(a.distance), 0),
                                         'calories', coalesce(max(a.calories), 0), 'updated_at', max(a.ts))
               from watch.activity a, b where a.ts >= b.t0),
    'heart_rate', coalesce((select jsonb_agg(jsonb_build_array(extract(epoch from h.ts)::bigint, h.bpm) order by h.ts)
                            from watch.heart_rate h, b where h.ts >= b.t0), '[]'),
    'latest_hr', (select jsonb_build_object('ts', ts, 'bpm', bpm) from watch.heart_rate order by ts desc limit 1),
    'resting_hr', (select r.bpm from watch.resting_hr r, b where r.ts >= b.t0 order by r.ts desc limit 1),
    'runs', coalesce((select jsonb_agg(to_jsonb(r) order by r.started_at desc) from (
        select * from watch.sync_runs order by started_at desc limit 10) r), '[]')
  )
$$;

-- The History tab: the workouts started in `month` (any day in it), newest first, and
-- every month that has workouts, for the month picker.
create or replace function watch.workouts(month date default current_date) returns jsonb
language sql stable security definer set search_path = watch, pg_temp as $$
  with m as (select date_trunc('month', month)::date as m0)
  select jsonb_build_object(
    'month', (select m0 from m),
    'months', coalesce((select jsonb_agg(x order by x desc) from (
        select distinct date_trunc('month', started_at at time zone current_setting('TimeZone'))::date as x
        from watch.workouts) q), '[]'),
    'items', coalesce((select jsonb_agg(jsonb_build_object(
        'id', w.id, 'started_at', w.started_at, 'sport', w.sport, 'duration_s', w.duration_s,
        'distance_m', w.distance_m, 'calories', w.calories, 'hr_avg', w.hr_avg, 'has_gps', w.has_gps)
        order by w.started_at desc)
      from watch.workouts w, m
      where w.started_at at time zone current_setting('TimeZone') >= m.m0
        and w.started_at at time zone current_setting('TimeZone') < m.m0 + interval '1 month'), '[]')
  )
$$;

-- One workout: its summary, route ([[ts, lat, lon], ...]) and heart rate ([[ts, bpm], ...]).
create or replace function watch.workout(id int) returns jsonb
language sql stable security definer set search_path = watch, pg_temp as $$
  select to_jsonb(w) - 'raw' || jsonb_build_object(
    'route', coalesce((select jsonb_agg(jsonb_build_array(extract(epoch from g.ts)::bigint, g.lat, g.lon) order by g.ts)
                       from watch.gps g where g.ts >= w.started_at and g.ts <= coalesce(w.ended_at, w.started_at)), '[]'),
    'heart_rate', coalesce((select jsonb_agg(jsonb_build_array(extract(epoch from h.ts)::bigint, h.bpm) order by h.ts)
                            from watch.heart_rate h where h.ts >= w.started_at and h.ts <= coalesce(w.ended_at, w.started_at)), '[]'))
  from watch.workouts w where w.id = workout.id
$$;

-- The laptop client's goal functions, replaced by settings()/set_settings().
drop function if exists watch.goals();
drop function if exists watch.set_goals(int, int, int);

-- ---- writing ---------------------------------------------------------------------

create or replace function watch.settings() returns jsonb
language sql stable security definer set search_path = watch, pg_temp as $$
  select to_jsonb(s) - 'id' from watch.settings s
$$;

-- Changes the settings named in patch ({"hr_monitoring": true, ...}); null clears a
-- watch setting back to "not set". Returns all settings.
create or replace function watch.set_settings(patch jsonb) returns jsonb
language plpgsql security definer set search_path = watch, pg_temp as $$
declare
  bad text;
begin
  select string_agg(k, ', ') into bad from jsonb_object_keys(patch) k
  where k = 'id' or k not in (select column_name from information_schema.columns
                              where table_schema = 'watch' and table_name = 'settings');
  if bad is not null then
    raise exception 'Unknown setting: %', bad using errcode = '22023';
  end if;
  update watch.settings s set
    step_goal = r.step_goal, calorie_goal = r.calorie_goal, distance_goal_m = r.distance_goal_m,
    hr_monitoring = r.hr_monitoring, hr_alert_low = r.hr_alert_low, hr_alert_high = r.hr_alert_high,
    hr_alert_active_high = r.hr_alert_active_high, spo2_alert_low = r.spo2_alert_low,
    spo2_monitoring = r.spo2_monitoring, stress_monitoring = r.stress_monitoring,
    notify_enabled = r.notify_enabled, notify_apps = r.notify_apps, find_phone = r.find_phone,
    weather_enabled = r.weather_enabled, weather_place = r.weather_place, weather_lat = r.weather_lat,
    weather_lon = r.weather_lon, gps_assist = r.gps_assist
  from jsonb_populate_record((select t from watch.settings t where t.id = 1), patch) r
  where s.id = 1;
  return watch.settings();
exception
  when check_violation then raise exception 'Setting out of range' using errcode = '22023';
  when not_null_violation then raise exception 'That setting can''t be empty' using errcode = '22023';
end $$;

-- ---- notifications for the watch ----------------------------------------------------
-- A queue: watch.notify() adds one; the Android app checks every 30 s while the watch is
-- connected, sends what's due (title cut to 20 bytes, body to 128 on the watch), then
-- marks it delivered. Ones more than a day overdue are never sent (the watch was away);
-- they stay here undelivered.

create table if not exists watch.notifications (
  id           int generated always as identity primary key,
  title        text not null check (length(title) between 1 and 200),
  body         text not null default '' check (length(body) <= 2000),
  send_at      timestamptz not null default now(),
  created_at   timestamptz not null default now(),
  delivered_at timestamptz
);
create index if not exists notifications_due on watch.notifications (send_at) where delivered_at is null;

create or replace function watch.notify(title text, body text default '', send_at timestamptz default null) returns int
language plpgsql security definer set search_path = watch, pg_temp as $$
declare new_id int;
begin
  insert into watch.notifications (title, body, send_at)
  values (btrim(notify.title), coalesce(notify.body, ''), coalesce(notify.send_at, now()))
  returning id into new_id;
  return new_id;
exception when check_violation then
  raise exception 'A notification needs a title (up to 200 characters) and a body of up to 2000' using errcode = '22023';
end $$;

-- What's due and not delivered, oldest first, at most 20 at a time.
create or replace function watch.due_notifications() returns jsonb
language sql stable security definer set search_path = watch, pg_temp as $$
  select coalesce(jsonb_agg(jsonb_build_object('id', n.id, 'title', n.title, 'body', n.body,
                                               'send_at', extract(epoch from n.send_at)::bigint)
                            order by n.send_at, n.id), '[]')
  from (select * from watch.notifications
        where delivered_at is null and send_at <= now() and send_at > now() - interval '1 day'
        order by send_at, id limit 20) n
$$;

-- Called by the app once the watch has them. Returns how many were marked.
create or replace function watch.delivered(ids int[]) returns int
language plpgsql security definer set search_path = watch, pg_temp as $$
declare n int;
begin
  update watch.notifications set delivered_at = now() where id = any(ids) and delivered_at is null;
  get diagnostics n = row_count;
  return n;
end $$;

-- Called by the app after each sync. Saving the same batch twice changes nothing,
-- so the app can resend anything it isn't sure arrived. Timestamps are Unix seconds.
--   {"run": {"started_at", "finished_at", "trigger", "ok", "error"},
--    "device": {"address", "battery", "charging", "firmware"},
--    "activity": [[ts, steps, distance, calories], ...],
--    "heart_rate": [[ts, bpm, "auto"|"workout"], ...], "resting_hr": [[ts, bpm], ...],
--    "workouts": [{"start", "end", "sport", "duration_s", "hr_avg", "calories", "steps",
--                  "distance_m", "pace_s_km", "has_gps", "training_load", "aerobic",
--                  "anaerobic", "recovery_min", "zones_min": [5 ints], "score", "raw"}],
--    "gps": [[ts, lat, lon], ...]}
create or replace function watch.ingest(batch jsonb) returns jsonb
language plpgsql security definer set search_path = watch, pg_temp as $$
declare
  n jsonb := '{}';
  c int;
begin
  insert into watch.activity (ts, steps, distance, calories)
  select distinct on (1) to_timestamp((r->>0)::bigint), (r->>1)::int, (r->>2)::int, (r->>3)::int
  from jsonb_array_elements(coalesce(batch->'activity', '[]')) r
  on conflict (ts) do update set steps = excluded.steps, distance = excluded.distance, calories = excluded.calories;
  get diagnostics c = row_count; n := n || jsonb_build_object('activity', c);

  insert into watch.heart_rate (ts, bpm, source)
  select distinct on (1) to_timestamp((r->>0)::bigint), (r->>1)::int, coalesce(r->>2, 'auto')
  from jsonb_array_elements(coalesce(batch->'heart_rate', '[]')) r
  where (r->>1)::int between 20 and 250
  on conflict (ts) do update set bpm = excluded.bpm, source = excluded.source;
  get diagnostics c = row_count; n := n || jsonb_build_object('heart_rate', c);

  insert into watch.resting_hr (ts, bpm)
  select distinct on (1) to_timestamp((r->>0)::bigint), (r->>1)::int
  from jsonb_array_elements(coalesce(batch->'resting_hr', '[]')) r
  where (r->>1)::int between 20 and 250
  on conflict (ts) do update set bpm = excluded.bpm;
  get diagnostics c = row_count; n := n || jsonb_build_object('resting_hr', c);

  insert into watch.workouts (started_at, ended_at, sport, duration_s, hr_avg, calories, steps, distance_m,
                              pace_s_km, has_gps, training_load, aerobic, anaerobic, recovery_min, zones_min, score, raw)
  select distinct on (1) to_timestamp((w->>'start')::bigint), to_timestamp((w->>'end')::bigint),
         (w->>'sport')::int, (w->>'duration_s')::int, nullif((w->>'hr_avg')::int, 0), (w->>'calories')::int,
         (w->>'steps')::int, (w->>'distance_m')::int, nullif((w->>'pace_s_km')::int, 0),
         coalesce((w->>'has_gps')::boolean, false), (w->>'training_load')::int,
         (w->>'aerobic')::numeric, (w->>'anaerobic')::numeric, (w->>'recovery_min')::int,
         (select array_agg(z::int) from jsonb_array_elements_text(w->'zones_min') z), (w->>'score')::int, w->>'raw'
  from jsonb_array_elements(coalesce(batch->'workouts', '[]')) w
  on conflict (started_at) do update set
    ended_at = excluded.ended_at, sport = excluded.sport, duration_s = excluded.duration_s, hr_avg = excluded.hr_avg,
    calories = excluded.calories, steps = excluded.steps, distance_m = excluded.distance_m, pace_s_km = excluded.pace_s_km,
    has_gps = excluded.has_gps, training_load = excluded.training_load, aerobic = excluded.aerobic,
    anaerobic = excluded.anaerobic, recovery_min = excluded.recovery_min, zones_min = excluded.zones_min,
    score = excluded.score, raw = excluded.raw;
  get diagnostics c = row_count; n := n || jsonb_build_object('workouts', c);

  insert into watch.gps (ts, lat, lon)
  select distinct on (1) to_timestamp((r->>0)::bigint), (r->>1)::float8, (r->>2)::float8
  from jsonb_array_elements(coalesce(batch->'gps', '[]')) r
  where (r->>1)::float8 between -90 and 90 and (r->>2)::float8 between -180 and 180
    and not ((r->>1)::float8 = 0 and (r->>2)::float8 = 0)   -- no fix yet
  on conflict (ts) do update set lat = excluded.lat, lon = excluded.lon;
  get diagnostics c = row_count; n := n || jsonb_build_object('gps', c);

  if batch ? 'device' then
    insert into watch.device (id, address, battery, charging, firmware, updated_at)
    values (1, batch->'device'->>'address', (batch->'device'->>'battery')::int,
            (batch->'device'->>'charging')::boolean, batch->'device'->>'firmware', now())
    on conflict (id) do update set
      address = coalesce(excluded.address, device.address),
      battery = coalesce(excluded.battery, device.battery),
      charging = coalesce(excluded.charging, device.charging),
      firmware = coalesce(excluded.firmware, device.firmware),
      updated_at = now();
  end if;

  if batch ? 'run' then
    insert into watch.sync_runs (started_at, finished_at, trigger, ok, counts, error)
    values (to_timestamp((batch->'run'->>'started_at')::bigint),
            to_timestamp((batch->'run'->>'finished_at')::bigint),
            coalesce(batch->'run'->>'trigger', 'manual'),
            coalesce((batch->'run'->>'ok')::boolean, true),
            coalesce(batch->'run'->'counts', n), batch->'run'->>'error');
  end if;

  return n;
end $$;

grant usage on schema watch to home_web;
revoke all on all functions in schema watch from public;
grant execute on function watch.state(), watch.workouts(date), watch.workout(int),
  watch.settings(), watch.set_settings(jsonb), watch.ingest(jsonb),
  watch.notify(text, text, timestamptz), watch.due_notifications(), watch.delivered(int[]) to home_web;
