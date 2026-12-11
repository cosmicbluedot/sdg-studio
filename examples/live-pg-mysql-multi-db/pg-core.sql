-- Data Source 1: PostgreSQL DB #1 (sdg_core)
CREATE SCHEMA IF NOT EXISTS core;

CREATE TABLE core.members (
    member_id     BIGSERIAL PRIMARY KEY,
    member_no     CHAR(9)      NOT NULL UNIQUE,
    first_name    VARCHAR(50)  NOT NULL,
    last_name     VARCHAR(50)  NOT NULL,
    email         VARCHAR(120) NOT NULL UNIQUE,
    city          VARCHAR(60)  NOT NULL,
    state_code    CHAR(2)      NOT NULL,
    zip_code      CHAR(5)      NOT NULL,
    status        VARCHAR(12)  NOT NULL CHECK (status IN ('ACTIVE', 'PENDING', 'SUSPENDED')),
    enrolled_date DATE         NOT NULL
);
