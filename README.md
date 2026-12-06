# nms-client

[![Tests](https://github.com/nhasan/nms-client/actions/workflows/test.yml/badge.svg)](https://github.com/nhasan/nms-client/actions/workflows/test.yml)

Keeps FlightIntel's `notams` table up to date from the FAA's NOTAM Management
Service (NMS) API, in place of fns-client, which fed it from the retiring
Federal NOTAM System over SWIM. It writes the same columns with the same
meanings, so FlightIntel-api and the app need no changes.

## How it works

- **Full load:** `GET /nmsapi/v1/notams/il` gives every current NOTAM as
  gzipped AIXM 5.1. They're read as a stream into a staging table, then
  swapped in, in one transaction, so readers never see a partial table. A load
  with fewer than half the NOTAMs held is refused, as a sign of a broken
  download.
- **Changes:** every 5 minutes, `GET /nmsapi/v1/notams?lastUpdatedDate=…` gives
  the NOTAMs changed since the last poll, as GeoJSON. Each is added or
  updated, unless the table holds a newer copy.
- **Full load again** when there's none yet, when the last poll is over 23
  hours ago (NMS keeps about a day of changes), and every 24 hours to catch
  anything change polls miss.
- **Cleanup:** after each run, NOTAMs that have ended, and cancelling NOTAMs,
  are removed, as fns-client did.
- **Auth:** an OAuth 2 client-credentials token from `POST /v1/auth/token`,
  renewed before it expires, and once more if NMS rejects it. Requests are
  spaced a little over a second apart, the production rate limit; server and
  network errors are retried.

Its own state, when it last polled and last loaded everything, is in the
`nms_sync_state` table.

## Settings

| Variable | Default | |
|---|---|---|
| `NMS_CLIENT_ID`, `NMS_CLIENT_SECRET` | | From the FAA, for the environment in `NMS_BASE_URL` |
| `NMS_BASE_URL` | `https://api-nms.aim.faa.gov` | Staging: `https://api-staging.cgifederal-aim.com` |
| `NMS_POLL_MINUTES` | 5 | |
| `NMS_FULL_LOAD_HOURS` | 24 | |
| `DB_URL` | `jdbc:postgresql://postgres:5432/postgres` | |
| `DB_USER` | `postgres` | |
| `DB_PASSWORD` | | |

`nms-client --once` syncs once and exits, failing if the sync does: handy for
trying new credentials.

## Build and deploy

```
./gradlew test installDist
docker build -t pr0t0n/nms-client-flightintel .
```

In the server's `docker-compose.yml`, with the settings in an env file kept
out of git:

```yaml
  nms:
    image: pr0t0n/nms-client-flightintel
    container_name: nms
    restart: always
    env_file: ./nms-client/nms.env
    depends_on:
      - postgres
    networks:
      - flightintel-net
```

Stop fns-client's `notams` container first: the two would both write the table.

## Columns

| Column | Full load (AIXM) | Changes (GeoJSON) |
|---|---|---|
| `fnsid` | the number in `AIXMBasicMessage gml:id` `NMS_ID_<n>` | the number in `notam.id` |
| `notamid` | series, number, year and issue time, formatted per classification as fns-client did: DOM `07/144`, FDC `6/3003`, INTL and MIL `A0332/26`, series SW `SW0012` | the same, from `notam.number`, which may already carry the month (`08/430`) |
| `classification`, `notamaccountability`, `icaolocation` | `fnse:classification`, `fnse:accountId`, `fnse:icaoLocation` | `classification`, `accountId`, `icaoLocation` |
| `xovernotamid`, `xovernotamaccountability` | `fnse:xovernotamID`, `fnse:xoveraccountID` | see below |
| `locationdesignator`, `notamtext` | `event:location`, `event:text` | `location`, `text` |
| `issuedtimestamp`, `updatedtimestamp` | `event:issued`, `fnse:lastUpdated` | `issued`, `lastUpdated` |
| `validfromtimestamp`, `validtotimestamp` | the event's valid time, else `effectiveStart`/`End`; PERM gives no end | `effectiveStart`, `effectiveEnd` |
| `validtoestimated` | `Y` when a given end has `indeterminatePosition="unknown"` or ends in EST | `Y` when the end ends in EST |
| `status` | `CANCELLED` for a cancelling NOTAM (type C), else `ACTIVE` | the same, or a `status` field when there is one |
| `correlationid`, `aixmnotammessage`, `storedtimestamp` | -1, as fns-client stored for full loads; null, as nothing reads it; when it was stored | the same |

Times are stored as UTC in columns without a time zone, as before.

## To check with real NMS data

The FAA gives its API documentation only with credentials. The endpoints and
response shapes here come from an open-source NMS client in production use
([RISCfuture/notams](https://github.com/RISCfuture/notams)) and its sample
responses. Once credentials arrive, check:

- The endpoint paths and the full load's redirect, against the FAA's documentation.
- **Cross-over NOTAMs in GeoJSON:** neither sample has one. It accepts
  `xovernotamID`/`xoverNotamID`/`xoverNotamId` and
  `xoveraccountID`/`xoverAccountID`/`xoverAccountId`. FlightIntel-api uses
  these to show cross-over NOTAMs, and the daily full load fills them either way.
- **Cancellations in GeoJSON:** how NMS marks a NOTAM that a later one cancels
  isn't known. The daily full load drops it within a day.
- **Estimated ends in GeoJSON:** it takes an end ending in EST, or an
  `estimatedEnd` field.

## Tests

`./gradlew test` runs the parsers against NMS sample responses, and the whole
sync against a fake NMS server and an embedded Postgres, checking the rows with
FlightIntel-api's own query. `src/test/resources/nms/nms-aixm-initial-load.xml`
and `nms-geojson-response.json` are sample NMS responses from
[RISCfuture/notams](https://github.com/RISCfuture/notams) (MIT licence);
`synthetic-aixm.xml` is made up, for cases the samples lack.

## License

GNU General Public License v3.0; see [LICENSE](LICENSE). The NMS sample
responses in `src/test/resources/nms` from RISCfuture/notams are under its MIT
licence.
