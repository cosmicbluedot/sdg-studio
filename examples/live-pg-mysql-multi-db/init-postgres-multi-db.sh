#!/bin/sh
set -e

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<-EOSQL
    CREATE DATABASE sdg_meta;
    CREATE DATABASE sdg_core;
    CREATE DATABASE sdg_billing;
EOSQL

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "sdg_core" -f /docker-entrypoint-initdb.d/sql/pg-core.sql
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "sdg_billing" -f /docker-entrypoint-initdb.d/sql/pg-billing.sql
