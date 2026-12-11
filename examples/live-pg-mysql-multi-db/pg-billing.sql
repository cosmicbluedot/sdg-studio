-- Data Source 2: PostgreSQL DB #2 (sdg_billing)
CREATE SCHEMA IF NOT EXISTS billing;

CREATE TABLE billing.invoices (
    invoice_id    BIGSERIAL PRIMARY KEY,
    invoice_no    VARCHAR(16)    NOT NULL UNIQUE,
    member_no     CHAR(9)        NOT NULL,
    invoice_date  DATE           NOT NULL,
    due_date      DATE           NOT NULL,
    amount        NUMERIC(10, 2) NOT NULL,
    status        VARCHAR(12)    NOT NULL CHECK (status IN ('OPEN', 'PAID', 'OVERDUE'))
);

CREATE TABLE billing.invoice_items (
    item_id       BIGSERIAL PRIMARY KEY,
    invoice_id    BIGINT         NOT NULL REFERENCES billing.invoices (invoice_id),
    description   VARCHAR(100)   NOT NULL,
    quantity      INTEGER        NOT NULL CHECK (quantity BETWEEN 1 AND 20),
    unit_price    NUMERIC(10, 2) NOT NULL CHECK (unit_price BETWEEN 5.00 AND 500.00),
    line_total    NUMERIC(12, 2) NOT NULL
);
