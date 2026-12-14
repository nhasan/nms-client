# Deploying FlightIntel's backend

Everything here builds and deploys the backend that serves the app's NOTAMs,
D-ATIS and TFRs, from scratch or over a running server. The
[wiki](https://github.com/nhasan/FlightIntel/wiki/NOTAMs-Operations)
describes how it runs.

| | |
|---|---|
| `build.sh` | Builds the Docker images from their repositories; `--push` publishes them |
| `deploy.sh` | Deploys the stack on a server, with a secrets file |
| `docker-compose.yml` | The stack: `postgres`, `nms`, `atis`, `swag`, `flightintel-api` |
| `secrets.env.example` | The secrets `deploy.sh` needs |
| `templates/` | The settings files, with `{{NAME}}` where a secret goes |

## What gets deployed

| Service | Image | Built from |
|---|---|---|
| `postgres` | `postgres:latest` | |
| `nms` | `pr0t0n/nms-client-flightintel` | [nhasan/nms-client](https://github.com/nhasan/nms-client) |
| `tfr` | `pr0t0n/tfr-client-flightintel` | [nhasan/tfr-client](https://github.com/nhasan/tfr-client) |
| `atis` | `pr0t0n/tdes-client-flightintel` | [nhasan/tdes-client](https://github.com/nhasan/tdes-client) |
| `flightintel-api` | `pr0t0n/flightintel-api` | [nhasan/FlightIntel-api](https://github.com/nhasan/FlightIntel-api) |
| `swag` | `lscr.io/linuxserver/swag` | |

tfr-client loads the FAA's TFRs every 5 minutes. It writes `tfr_list.xml`
into SWAG's web folder, served at `https://api.<domain>/data/` for the app,
and fills the `tfrs` table, which the API serves at `/tfrs`. It runs as the
server's user, PUID, who owns that folder. It replaced
[`load_tfr.pl`](https://github.com/nhasan/FlightIntel/blob/master/tool/tfr/load_tfr.pl),
which cron ran; `deploy.sh` takes that cron job away.

The database starts empty but for the read-only `api` user, which
`templates/postgres/initdb.d/init-user-db.sh` creates. nms-client creates and
fills `notams`; tfr-client `tfrs` and `tfr_sync_state`; the D-ATIS client
creates and fills `datis`.

## A new server

You need:

- Linux with Docker and its Compose plugin, curl and perl, and a user in the
  `docker` group.
- Ports 80 and 443 open to the internet.
- The domain's DNS on Cloudflare, with `api.<domain>` pointing at the server,
  and a Cloudflare API token that can edit its DNS, for SWAG's wildcard
  certificate.
- Credentials for the FAA's NMS API (NOTAMs) and SWIM subscription (D-ATIS).

Then, on the server:

```sh
git clone https://github.com/nhasan/nms-client.git
cd nms-client/deploy
cp secrets.env.example secrets.env
chmod 600 secrets.env
$EDITOR secrets.env
./deploy.sh --secrets secrets.env
```

It checks what's needed, writes the settings into `~/sw/containers` (or
`--dir`), creates the `flightintel-net` network, pulls the images, starts
Postgres and waits for it, starts the rest, retires the old TFR loader's cron
job if there is one, then waits for nms-client's first sync, tfr-client's
first load and for the API to answer through SWAG.
The first sync is a full load, about 70,000 NOTAMs in under a minute. SWAG may
take a few minutes more to get its certificate.

Keep `secrets.env` somewhere safe, off the server once deployed: the settings
`deploy.sh` wrote hold what the services need.

## Updating a running server

```sh
./deploy.sh --secrets secrets.env
```

Settings that exist are kept, so this pulls newer images, recreates the
containers whose image changed, and checks the result. `--force-config`
rewrites the settings from the templates and secrets too, such as after a
password changes. `--render-only` writes the settings and stops, to look at
them first.

## Building and publishing images

On any machine with git and Docker, logged in to Docker Hub for `--push`:

```sh
./build.sh                         # all three, tagged, not pushed
./build.sh --push nms-client       # one, pushed as its version and latest
./build.sh --skip-tests nms-client # without running nms-client's tests
```

Repositories are cloned into `~/sw/build` (or `--workdir`) and brought to
their default branch. nms-client is built with Gradle in an
`eclipse-temurin:21-jdk` container, which needs about 1.5 GB of memory; the
D-ATIS client's Dockerfile builds it with Maven. Tags:

| Image | Tagged |
|---|---|
| `nms-client-flightintel` | the version in `build.gradle.kts`, and `latest` |
| `flightintel-api` | the version in `package.json`, and `latest` |
| `tdes-client-flightintel` | the version in `pom.xml`, and `latest` |

`IMAGE_PREFIX` changes the Docker Hub account (default `pr0t0n`). After
pushing, run `deploy.sh` on the server to use the new images.
