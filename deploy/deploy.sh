#!/bin/bash
#
# Deploys FlightIntel's backend on a server with Docker, from scratch or over
# a running one: Postgres, nms-client, the D-ATIS client, SWAG and
# FlightIntel-api, plus the TFR loader.
#
#   deploy.sh --secrets FILE [--dir DIR] [--force-config] [--render-only]
#
#   --secrets FILE   the secrets, as in secrets.env.example
#   --dir DIR        where the stack lives (default ~/sw/containers)
#   --force-config   rewrite the settings even where they exist
#   --render-only    write the settings and stop: nothing is pulled or started
#
# Settings that exist are kept, so running it again only pulls newer images,
# recreates what changed and checks the result. The images come from Docker
# Hub (build.sh builds and pushes them). Before SWAG can get its certificate,
# the domain's DNS must be on Cloudflare and api.<domain> must point here.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
DIR=$HOME/sw/containers
SECRETS=
FORCE=false
RENDER_ONLY=false
TFR_SCRIPT_URL=https://raw.githubusercontent.com/nhasan/FlightIntel/master/tool/tfr/load_tfr.pl

usage() { sed -n '3,19p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }

while [ $# -gt 0 ]; do
    case "$1" in
        --secrets) SECRETS=$2; shift ;;
        --dir) DIR=$2; shift ;;
        --force-config) FORCE=true ;;
        --render-only) RENDER_ONLY=true ;;
        -h|--help) usage ;;
        *) echo "Unknown argument: $1" >&2; usage 2 ;;
    esac
    shift
done
[ -n "$SECRETS" ] || { echo "--secrets is needed" >&2; usage 2; }
[ -r "$SECRETS" ] || { echo "Can't read $SECRETS" >&2; exit 1; }

step() { printf '\n== %s\n' "$*"; }
fail() { echo "error: $*" >&2; exit 1; }

# --- Checks ------------------------------------------------------------------

step "Checking what's needed"
for tool in docker curl perl; do
    command -v "$tool" >/dev/null || fail "$tool is needed"
done
if ! $RENDER_ONLY; then
    docker compose version >/dev/null 2>&1 || fail "the Docker Compose plugin is needed"
    docker info >/dev/null 2>&1 || fail "can't reach Docker; is this user in the docker group?"
    command -v crontab >/dev/null || fail "cron is needed, for the TFR loader"
    # The TFR loader's modules, with the Ubuntu packages that have them
    missing=()
    for pair in XML::LibXML:libxml-libxml-perl XML::Parser:libxml-parser-perl \
            LWP::UserAgent:libwww-perl LWP::Protocol::https:liblwp-protocol-https-perl \
            HTML::Entities:libhtml-parser-perl Text::Autoformat:libtext-autoformat-perl; do
        perl -M"${pair%%:*}" -e 1 2>/dev/null || missing+=("${pair##*:}")
    done
    [ ${#missing[@]} -eq 0 ] || fail "Perl modules for the TFR loader are missing: sudo apt-get install ${missing[*]}"
fi

# The secrets, read as NAME=value lines rather than run as shell code; a value
# may be wrapped in quotes. Each is required, and none may hold what would
# break a settings file.
while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in ''|'#'*) continue ;; esac
    [[ "$line" == *=* ]] || fail "not NAME=value in $SECRETS: $line"
    name=${line%%=*}
    value=${line#*=}
    [[ "$name" =~ ^[A-Z_][A-Z0-9_]*$ ]] || fail "not a name in $SECRETS: $name"
    if [[ "$value" =~ ^\"(.*)\"$ || "$value" =~ ^\'(.*)\'$ ]]; then
        value=${BASH_REMATCH[1]}
    fi
    export "$name=$value"
done < "$SECRETS"
REQUIRED=(FLIGHTINTEL_DOMAIN TZ POSTGRES_PASSWORD API_DB_PASSWORD NMS_CLIENT_ID NMS_CLIENT_SECRET
    NMS_BASE_URL TDES_JMS_USERNAME TDES_JMS_PASSWORD TDES_JMS_CONNECTION_FACTORY TDES_JMS_DESTINATION
    CLOUDFLARE_API_TOKEN)
for name in "${REQUIRED[@]}"; do
    value=${!name:-}
    [ -n "$value" ] || fail "$name is empty in $SECRETS"
    case "$value" in *'"'*|*'\'*|*$'\n'*) fail "$name holds a double quote, backslash or newline" ;; esac
done
echo "secrets: all ${#REQUIRED[@]} set"

# --- Settings ----------------------------------------------------------------

# Writes TEMPLATE to TARGET with each {{NAME}} replaced by that secret, unless
# TARGET exists and --force-config isn't given. Fails on a name not set.
render() {
    local template=$HERE/templates/$1 target=$DIR/$2 mode=${3:-644}
    if [ -e "$target" ] && ! $FORCE; then
        echo "kept     $2"
        return
    fi
    mkdir -p "$(dirname "$target")"
    perl -pe 's/\{\{(\w+)\}\}/exists $ENV{$1} ? $ENV{$1} : die "{{$1}} isn'"'"'t set\n"/ge' \
        "$template" > "$target.new"
    chmod "$mode" "$target.new"
    mv "$target.new" "$target"
    echo "wrote    $2"
}

# Copies FILE as it is, the same way
install_file() {
    local source=$1 target=$DIR/$2 mode=${3:-644}
    if [ -e "$target" ] && ! $FORCE; then
        echo "kept     $2"
        return
    fi
    mkdir -p "$(dirname "$target")"
    install -m "$mode" "$source" "$target"
    echo "wrote    $2"
}

step "Writing the settings in $DIR"
mkdir -p "$DIR"/{postgres/initdb.d,nms-client/logs,flightintel-api,tdes-client/logs,swag/dns-conf,swag/nginx/proxy-confs,swag/www/data}
install_file "$HERE/docker-compose.yml" docker-compose.yml
if [ ! -e "$DIR/.env" ] || $FORCE; then
    {
        echo "# Read by docker compose: what docker-compose.yml leaves to the server"
        echo "FLIGHTINTEL_DOMAIN=$FLIGHTINTEL_DOMAIN"
        echo "TZ=$TZ"
        echo "PUID=$(id -u)"
        echo "PGID=$(id -g)"
    } > "$DIR/.env"
    echo "wrote    .env"
else
    echo "kept     .env"
fi
render postgres/postgres.env postgres/postgres.env 600
install_file "$HERE/templates/postgres/initdb.d/init-user-db.sh" postgres/initdb.d/init-user-db.sh 755
render nms.env nms-client/nms.env 600
render flightintel-api/default.json flightintel-api/default.json 600
render tdes-client/tdesClient.conf tdes-client/tdesClient.conf 600
install_file "$HERE/templates/tdes-client/log4j.properties" tdes-client/log4j.properties
render swag/cloudflare.ini swag/dns-conf/cloudflare.ini 600
install_file "$HERE/templates/swag/api.flightintel.subdomain.conf" swag/nginx/proxy-confs/api.flightintel.subdomain.conf

if $RENDER_ONLY; then
    step "Done: settings written, nothing started (--render-only)"
    exit 0
fi

# Who reads what inside the containers: nms-client and the D-ATIS client run as
# nobody, the API as node (1000), SWAG as PUID. Only files and log folders
# change hands, so this user can still rewrite the settings. Done in a root
# container, as this user can't give files away.
step "Setting owners for the containers"
docker run --rm -v "$DIR:/stack" alpine:3 sh -c "
    chown -R 65534:65534 /stack/nms-client/logs /stack/tdes-client/logs
    chown 65534:65534 /stack/tdes-client/tdesClient.conf /stack/tdes-client/log4j.properties
    chown 1000:1000 /stack/flightintel-api/default.json
    chown $(id -u):$(id -g) /stack/swag/dns-conf/cloudflare.ini"

# --- The stack ---------------------------------------------------------------

cd "$DIR"

step "Creating the Docker network"
if docker network inspect flightintel-net >/dev/null 2>&1; then
    echo "flightintel-net exists"
else
    docker network create flightintel-net >/dev/null && echo "created flightintel-net"
fi

step "Pulling the images"
docker compose pull -q

step "Starting Postgres"
docker compose up -d postgres
for _ in $(seq 60); do
    docker exec postgres pg_isready -U postgres -q 2>/dev/null && break
    sleep 2
done
docker exec postgres pg_isready -U postgres -q || fail "Postgres didn't become ready; see: docker logs postgres"
echo "Postgres is ready"

step "Starting the rest"
docker compose up -d
docker compose ps --format '{{.Name}}\t{{.Status}}'

# --- TFRs --------------------------------------------------------------------

step "Installing the TFR loader"
TFR_DIR=$(dirname "$DIR")/tfr
mkdir -p "$TFR_DIR" "$(dirname "$DIR")/logs"
curl -fsSL "$TFR_SCRIPT_URL" -o "$TFR_DIR/load_tfr.pl.new"
chmod 755 "$TFR_DIR/load_tfr.pl.new"
mv "$TFR_DIR/load_tfr.pl.new" "$TFR_DIR/load_tfr.pl"
TFR_JOB="*/5 * * * * $TFR_DIR/load_tfr.pl $DIR/swag/www/data > $(dirname "$DIR")/logs/load_tfr.log 2>&1"
if crontab -l 2>/dev/null | grep -q 'load_tfr\.pl'; then
    echo "a cron job for load_tfr.pl exists; kept"
else
    { crontab -l 2>/dev/null; echo "$TFR_JOB"; } | crontab -
    echo "cron job added: every 5 minutes"
fi
"$TFR_DIR/load_tfr.pl" "$DIR/swag/www/data" | tail -1

# --- Checks ------------------------------------------------------------------

step "Waiting for nms-client's first sync"
for _ in $(seq 90); do
    line=$(docker logs --since 10m nms 2>&1 | grep -E 'Syncer - |ERROR' | tail -1 || true)
    [ -n "$line" ] && break
    sleep 5
done
echo "${line:-no sync logged yet; see: docker logs nms}"

step "Checking the API through SWAG"
url="https://api.$FLIGHTINTEL_DOMAIN/notams/TTN"
for _ in $(seq 60); do
    status=$(curl -s -o /dev/null -w '%{http_code}' "$url" || true)
    [ "$status" = 200 ] && break
    sleep 5
done
echo "$url answered ${status:-nothing}"
[ "$status" = 200 ] || echo "SWAG may still be getting its certificate; see: docker logs swag"

step "Done"
