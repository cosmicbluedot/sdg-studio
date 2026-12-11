-- Instant local PostgreSQL demo schema (mounted into compose.yaml postgres container)

CREATE SCHEMA IF NOT EXISTS shop;

CREATE TABLE shop.categories (
    category_code VARCHAR(10) PRIMARY KEY,
    category_name VARCHAR(60) NOT NULL
);

CREATE TABLE shop.customers (
    customer_id   BIGSERIAL PRIMARY KEY,
    member_no     CHAR(9)      NOT NULL UNIQUE,
    first_name    VARCHAR(50)  NOT NULL,
    last_name     VARCHAR(50)  NOT NULL,
    email         VARCHAR(120) NOT NULL UNIQUE,
    city          VARCHAR(60)  NOT NULL,
    state_code    CHAR(2)      NOT NULL,
    zip_code      CHAR(5)      NOT NULL,
    status        VARCHAR(15)  NOT NULL CHECK (status IN ('ACTIVE', 'PENDING', 'SUSPENDED')),
    created_date  DATE         NOT NULL
);

CREATE TABLE shop.orders (
    order_id      BIGSERIAL PRIMARY KEY,
    customer_id   BIGINT         NOT NULL REFERENCES shop.customers (customer_id),
    category_code VARCHAR(10)    NOT NULL REFERENCES shop.categories (category_code),
    order_number  VARCHAR(16)    NOT NULL UNIQUE,
    quantity      INTEGER        NOT NULL CHECK (quantity BETWEEN 1 AND 50),
    unit_price    NUMERIC(10, 2) NOT NULL CHECK (unit_price BETWEEN 1.00 AND 2500.00),
    total_amount  NUMERIC(12, 2) NOT NULL,
    order_date    DATE           NOT NULL,
    shipped_date  DATE
);

CREATE TABLE shop.activity_notes (
    note_id       BIGSERIAL PRIMARY KEY,
    entity_type   VARCHAR(20) NOT NULL CHECK (entity_type IN ('CUSTOMER', 'ORDER')),
    entity_id     BIGINT      NOT NULL,
    note_text     TEXT        NOT NULL
);
