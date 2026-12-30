#!/usr/bin/env bash
# Install (or update) Watch at http://localhost/watch/. Safe to run again.
#   ./install.sh          apply schema.sql, serve public/ through nginx, list it on the home page
#   ./install.sh remove   take it off nginx and the home page (the data stays in schema "watch")
# Needs the exocortex home page set up first (~/exocortex, home/install.sh).
set -euo pipefail
APP=watch
NAME="Watch"
DESCRIPTION="Steps, heart & sleep"
SORT=10   # order of the tiles on the home page
ICON="<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='none' stroke='black' stroke-width='2.4' stroke-linecap='round' stroke-linejoin='round'><rect x='6' y='6' width='12' height='12' rx='3.5'/><path d='M9 6l.6-3.2h4.8L15 6M9 18l.6 3.2h4.8L15 18M12 9.5V12l1.6 1.2'/></svg>"

DIR=$(cd "$(dirname "$0")" && pwd)
EXO=${EXOCORTEX:-$HOME/exocortex}
: "${PREFIX:?run this in Termux}"
NGINX_CONF=$PREFIX/etc/nginx/apps.d/$APP.conf
[[ -x $EXO/home/sync-api.sh || -f $EXO/home/sync-api.sh ]] || {
  echo "needs the exocortex home page first: ~/exocortex, then home/install.sh" >&2; exit 1; }

psql_q() { PGOPTIONS="-c client_min_messages=warning" psql -U postgres -X -q -v ON_ERROR_STOP=1 "$@"; }

if [[ ${1:-} == remove ]]; then
  psql_q -c "delete from home.apps where id = '$APP'"
  bash "$EXO/home/sync-api.sh"
  rm -f "$NGINX_CONF" && nginx -s reload
  echo "$NAME removed from nginx and the home page; its data is still in schema \"$APP\"."
  exit 0
fi

echo "== schema"
psql_q -f "$DIR/schema.sql"

echo "== nginx: http://localhost/$APP/"
mkdir -p "$(dirname "$NGINX_CONF")"
cat > "$NGINX_CONF" <<EOF
# Written by $DIR/install.sh
location = /$APP { return 301 /$APP/; }
location /$APP/ {
    alias $DIR/public/;
    index index.html;
    add_header Cache-Control "no-cache";
}
EOF
nginx -t -q
nginx -s reload

echo "== home page"
psql_q -v id="$APP" -v sort="$SORT" -v name="$NAME" -v description="$DESCRIPTION" -v icon="$ICON" <<'SQL'
insert into home.apps (id, name, description, path, health_url, icon, api_schema, sort)
values (:'id', :'name', :'description', '/' || :'id' || '/', 'http://127.0.0.1/' || :'id' || '/', :'icon', :'id', :sort)
on conflict (id) do update set name = excluded.name, description = excluded.description, path = excluded.path,
  health_url = excluded.health_url, icon = excluded.icon, api_schema = excluded.api_schema, sort = excluded.sort;
SQL
bash "$EXO/home/sync-api.sh"

# Check it end to end: the page through nginx, and the API with this app's profile.
sleep 1
page=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost/$APP/")
api=$(curl -s -o /dev/null -w '%{http_code}' -H "Accept-Profile: $APP" "http://localhost/api/rpc/state")
echo "page $page, api $api"
[[ $page == 200 && $api == 200 ]] || { echo "something isn't answering; see home/services.sh status" >&2; exit 1; }
echo "$NAME: http://localhost/$APP/"
