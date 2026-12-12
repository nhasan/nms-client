#!/bin/bash
# Run by the postgres image once, when the database is first created: the
# read-only user FlightIntel-api connects as. nms-client and the D-ATIS client
# create their own tables. The password comes from postgres.env, passed as a
# psql variable so it's quoted safely.
set -e

psql -v ON_ERROR_STOP=1 -v api_password="$API_DB_PASSWORD" \
    --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<-'EOSQL'
    CREATE USER api PASSWORD :'api_password';
    GRANT pg_read_all_data TO api;
EOSQL
