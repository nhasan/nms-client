# nms-client

[![Tests](https://github.com/nhasan/nms-client/actions/workflows/test.yml/badge.svg)](https://github.com/nhasan/nms-client/actions/workflows/test.yml)

Keeps FlightIntel's `notams` table up to date from the FAA's NOTAM Management
Service (NMS) API, in place of fns-client, which fed it from the retiring
Federal NOTAM System over SWIM. It writes the same columns with the same
meanings, so FlightIntel-api and the app need no changes.

## How it works

- **Full load:** `GET /nmsapi/v1/notams/il` gives every current NOTAM as
  gzipped AIXM 5.1, handed over from NMS's `/nmsapi/v1/content/{token}`
  endpoint, by a redirect or a JSON reply naming it. That endpoint needs the
  bearer token too; the token goes only to NMS's own host, never to another.
  The NOTAMs are read as a stream into a staging table, then
  swapped in, in one transaction, so readers never see a partial table. A load
  with fewer than half the NOTAMs held is refused, as a sign of a broken
  download.
- **Changes:** every 5 minutes, `GET /nmsapi/v1/notams?lastUpdatedDate=…` gives
  the NOTAMs changed since the last poll, as GeoJSON. Each is added or
  updated, unless the table holds a newer copy.
- **Full load again** every 24 hours, to catch anything change polls miss, and
  when the last poll is over 23 hours ago (NMS keeps 24 hours of changes).
  NMS allows a full load at most once a day, so one is never tried within 24
  hours of the last that worked, nor of the last tried: a failed one may count
  against the limit too, so it waits a day as well. Only while no NOTAMs have
  ever been loaded is a failed one tried again sooner, after an hour. Each try
  is noted in the database before NMS is asked, so a restart remembers it. If
  polls stopped for over 23 hours within a day of the last full load, the
  last 23 hours of changes are taken, and the next full load fills in the rest.
- **Details kept:** the full load gives no ICAO text, and a Q-line mostly for
  ICAO NOTAMs only. So a NOTAM keeps any detail a change poll stored for it
  that the full load lacks, while its text is the same, and a domestic NOTAM
  without a Q-line takes its ICAO twin's, after each full load and change
  poll.
- **Cleanup:** after each run, NOTAMs that have ended, and cancelling NOTAMs,
  are removed, as fns-client did.
- **Auth:** an OAuth 2 client-credentials token from `POST /v1/auth/token`,
  renewed before it expires, and once more if NMS rejects it. Requests are
  spaced a little over a second apart, the staging rate limit; server and
  network errors are retried.
- **Classifications:** the NMS API spells them out (`DOMESTIC`,
  `INTERNATIONAL`, `MILITARY`, `LOCAL_MILITARY`); they're stored as the table
  always had them: `DOM`, `INTL`, `MIL`, `LMIL`, `FDC`.

Its own state, when it last polled, last loaded everything and last tried
to, is in the `nms_sync_state` table.

## Settings

| Variable | Default | |
|---|---|---|
| `NMS_CLIENT_ID`, `NMS_CLIENT_SECRET` | | From the FAA, for the environment in `NMS_BASE_URL` |
| `NMS_BASE_URL` | `https://api-nms.aim.faa.gov` | Staging: `https://api-staging.cgifederal-aim.com` |
| `NMS_POLL_MINUTES` | 5 | At least 3: NMS production allows a change poll every 3 minutes |
| `NMS_FULL_LOAD_HOURS` | 24 | At least 24: NMS allows a full load once a day |
| `DB_URL` | `jdbc:postgresql://postgres:5432/postgres` | |
| `DB_USER` | `postgres` | |
| `DB_PASSWORD` | | |
| `NMS_SKIP_LOCATIONS` | | Locations, FAA or ICAO and comma-separated, whose NOTAMs are left out. For staging: `JFK,PHX,ZAB,PND,HCT` |
| `NMS_LOG_LEVEL` | `INFO` | `TRACE`, `DEBUG`, `INFO`, `WARN` or `ERROR` |
| `NMS_LOG_DIR` | | A folder for log files, as well as the console |
| `NMS_LOG_KEEP_DAYS` | 14 | Days of rotated log files to keep; older ones are deleted |

NMS staging uses some airports for testing: on 2026-12-12 JFK held about
1,600 NOTAMs, nearly all made up ("RWY 04R AUTOMATED TEST TEXT", runway
closures for every kind of exception, rocket launches), and PHX, ZAB, PND and
HCT held more. Fed from staging, skip them, so pilots don't see them; NOTAMs
already stored there are removed at the next run. Production needs no skips.

## Logging

Each sync logs one line at `INFO`: what it did, what it removed, the NOTAMs
held after it and how long it took.

```
… INFO Syncer - Changes since 2026-12-12T03:50:24Z: 75 changed, 75 stored; removed 18 ended; 67,420 held; took 1.4 s
… INFO Syncer - Full load (none yet): 79,988 stored, 70 unreadable; removed 9,296 ended and 3,279 at skipped locations; 67,391 held; took 24.3 s
```

`DEBUG` adds each NOTAM a change poll brings, leaves out or removes, by number
and location, and each request to NMS with its status and time; a full load
removes thousands, so expect a long log the day it runs. Token renewals,
retries and failures are logged at every level.

Logs go to the console, which Docker keeps. With `NMS_LOG_DIR`, they also go
to `nms-client.log` there, rolled over daily (UTC) and at 10 MB. The old files
are compressed, and those older than `NMS_LOG_KEEP_DAYS` are deleted as the log
rolls over and when nms-client starts; they take 200 MB at most.

`nms-client --once` syncs once and exits, failing if the sync does: handy for
trying new credentials.

## Build and deploy

```
./gradlew test installDist
docker build -t pr0t0n/nms-client-flightintel .
```

The image is on Docker Hub as `pr0t0n/nms-client-flightintel`, tagged with
the version and `latest`.

[`deploy/`](deploy/README.md) builds and deploys the whole backend, from
scratch or over a running server: `build.sh` builds and publishes the images,
and `deploy.sh` deploys the stack in [`deploy/docker-compose.yml`](deploy/docker-compose.yml),
where nms-client is the `nms` service beside Postgres, FlightIntel-api and the
rest. Its settings are in
`nms-client/nms.env` there, kept out of git. With `NMS_LOG_DIR=/app/logs`, the
`nms-client/logs` folder it mounts must be writable by `nobody`, whom the
image runs as.

## Columns

| Column | Full load (AIXM) | Changes (GeoJSON) |
|---|---|---|
| `fnsid` | the number in `AIXMBasicMessage gml:id` `NMS_ID_<n>` | the number in `notam.id` |
| `notamid` | series, number, year and issue time, formatted per classification as fns-client did: DOM `07/144`, FDC `6/3003`, INTL and MIL `A0332/26`, series SW `SW0012` | `notam.number`, which NMS sends formatted already: `12/055`, `6/1434`, `A8455/26`, `M4030/26` |
| `classification`, `notamaccountability`, `icaolocation` | `fnse:classification`, `fnse:accountId`, `fnse:icaoLocation` | `classification`, `accountId`, `icaoLocation` |
| `xovernotamid`, `xovernotamaccountability` | `fnse:xovernotamID`, `fnse:xoveraccountID` | not sent; the full load's are kept |
| `locationdesignator`, `notamtext` | `event:location`, `event:text` | `location`, `text` |

In `notamtext`, the character references NMS leaves in the text are decoded, so `O&apos;HARE` is stored as `O'HARE`. Some come escaped twice (`405&amp;#8209;681`), so they're decoded until nothing changes. Zero-width spaces are dropped, and references to 128–159, Windows-1252 codes, become the characters Windows-1252 means there.
| `issuedtimestamp`, `updatedtimestamp` | `event:issued`, `fnse:lastUpdated` | `issued`, `lastUpdated` |
| `validfromtimestamp`, `validtotimestamp` | the event's valid time, else `effectiveStart`/`End`; PERM gives no end | `effectiveStart`, and `effectiveEnd` or, when it's sooner, `cancelationDate`, so a canceled NOTAM is removed |
| `validtoestimated` | `Y` when a given end has `indeterminatePosition="unknown"` or ends in EST | `Y` when `estimated` is `True` |
| `status` | `CANCELLED` for a cancelling NOTAM (type C), else `ACTIVE` | the same, or a `status` field when there is one |
| `correlationid`, `aixmnotammessage`, `storedtimestamp` | -1, as fns-client stored for full loads; null, as nothing reads it; when it was stored | the same |
| `schedule` | `event:schedule`, as given, such as `Daily:1100-0001~DLY 1100-0001` | `schedule` |
| `affectedfir`, `selectioncode`, `traffic`, `purpose`, `scope`, `minimumfl`, `maximumfl`, `coordinates`, `radius` | the Q-line: `event:affectedFIR`, `selectionCode`, `traffic`, `purpose`, `scope`, `minimumFL`, `maximumFL`, `coordinates`, `radius` | `affectedFir`, `selectionCode`, `traffic`, `purpose`, `scope`, `minimumFl`, `maximumFl`, `coordinates`, `radius` |
| `icaotext` | the ICAO translation's `event:formattedText` | the ICAO `notamTranslation`'s `formattedText` |

The columns from `schedule` on are nms-client's own, all text, added to an
existing table at start-up. NMS often leaves parts of the Q-line out of its
fields while its ICAO text gives the line whole (`Q) KZAU/QMRLC/IV/NBO/A/000/999/4158N08754W005`),
so a part missing from the fields is taken from there. The ICAO text is
decoded as `notamtext` is, with plain newlines. The full load's log line says
how many NOTAMs came with each: on 2026-12-13, 49,534 of 72,383 had a Q-line
(nearly all ICAO, military and international NOTAMs, few domestic ones), and
none had ICAO text.

Times are stored as UTC in columns without a time zone, as before.

## Checked against NMS

The endpoints, token, limits and the full load's handover follow the FAA's
NMS-API OpenAPI description (1.0.18) and FAQ, sent with the staging
credentials; its full-load sample is the one in the tests.

Change polls were checked against NMS staging (an hour of changes, 1,369
NOTAMs, on 2026-12-07), and `staging-changes-sample.json` in the tests is
taken from them:

- **Classifications** come short (`DOM`, `INTL`, `MIL`, `FDC`), though the API
  defines the long names; either is stored short.
- **Numbers** come formatted already, and are stored as they are.
- **Canceled NOTAMs** come back with `cancelationDate`, the original and the
  canceling NOTAM alike; the NOTAM ends then, so it's removed. Expiring NOTAMs
  aren't in change polls; they're removed once their end time passes.
- **Estimated ends** are `"estimated": "True"`.
- **Cross-over NOTAMs** aren't in change polls at all. The full load gives
  them, and change polls keep them rather than blank them. A domestic NOTAM
  issued since the last full load, and its ICAO twin, would then both show in
  the app (on 2026-12-12, ORD's 12/325 and A5421/26 for one runway closure),
  so after each change poll nms-client pairs them itself: a DOM and an INTL
  NOTAM, neither linked yet, at the same location, with the same text and the
  same start and end, each naming the other as the full load would. Only
  one-to-one matches are paired; FDC NOTAMs, worded differently from their
  twins, wait for the next full load. On 2026-12-12, 175 such pairs had built
  up since the full load, all from change polls.

A full load from staging, the same day, ran end to end into a throwaway
Postgres: the file came from NMS's content endpoint with the token, and
80,906 NOTAMs were stored in 16 seconds; removing those already ended or
canceled left 72,112, with a NOTAM number on every one and 16,620 cross-over
NOTAMs. 69, mostly foreign military NOTAMs, have their text only in an HTML
translation and are skipped, as fns-client skipped them. SNOWTAM series come
as `OTHER:SWOP`; the `OTHER:` is dropped, giving numbers such as `SWOP0023`.

## Tests

`./gradlew test` runs the parsers against NMS sample responses, and the whole
sync against a fake NMS server and an embedded Postgres, checking the rows with
FlightIntel-api's own query. `src/test/resources/nms/nms-aixm-initial-load.xml`
and `nms-geojson-response.json` are sample NMS responses from
[RISCfuture/notams](https://github.com/RISCfuture/notams) (MIT licence);
`synthetic-aixm.xml` is made up, for cases the samples lack.

To run a full load and a change poll against the real NMS API named in a
`.env` file (as `NMS_BASE_URL`, `NMS_CLIENT_ID` and `NMS_CLIENT_SECRET`) into a
throwaway Postgres:

```
./gradlew test --tests '*LiveStagingTest' -Pnms.live=true
```

It's skipped otherwise, so CI never calls NMS. NMS allows one full load a day,
so run it sparingly.

## License

GNU General Public License v3.0; see [LICENSE](LICENSE). The NMS sample
responses in `src/test/resources/nms` from RISCfuture/notams are under its MIT
licence.
