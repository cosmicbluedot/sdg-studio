-- Enterprise Business Invariants & Lifecycles Sample Schema (PostgreSQL)
-- Domain: B2B SaaS Subscriptions, Cost-Center Billing & Payment Fulfillment
-- Demonstrates: conditional child cardinality, ordered lifecycle event chains,
-- multi-parent diamond FKs, exact 100% sibling splits, exclusive-arc XOR FKs,
-- filtered logical unique keys, self-ref org hierarchy, filtered LAST rollups,
-- and regulatory check-digit identifiers.

CREATE TABLE service_plans (
    plan_id        BIGINT PRIMARY KEY,
    plan_code      VARCHAR(16) NOT NULL UNIQUE,
    plan_category  VARCHAR(16) NOT NULL,
    eff_date       DATE NOT NULL,
    exp_date       DATE NOT NULL
);

CREATE TABLE organizations (
    org_id         BIGINT PRIMARY KEY,
    parent_org_id  BIGINT REFERENCES organizations(org_id),
    org_code       VARCHAR(16) NOT NULL,
    org_name       VARCHAR(120) NOT NULL,
    plan_tier      VARCHAR(16) NOT NULL,
    account_status VARCHAR(16) NOT NULL,
    currency       VARCHAR(3) NOT NULL,
    created_date   DATE NOT NULL,
    closed_date    DATE
);

CREATE TABLE workspace_seats (
    seat_id          BIGINT PRIMARY KEY,
    org_id           BIGINT NOT NULL REFERENCES organizations(org_id),
    seat_role        VARCHAR(16) NOT NULL,
    member_name      VARCHAR(120) NOT NULL,
    provisioned_date DATE NOT NULL
);

CREATE TABLE subscription_events (
    event_id       BIGINT PRIMARY KEY,
    org_id         BIGINT NOT NULL REFERENCES organizations(org_id),
    event_seq      INT NOT NULL,
    event_type     VARCHAR(16) NOT NULL,
    event_date     DATE NOT NULL,
    notes          VARCHAR(120)
);

CREATE TABLE cost_allocations (
    alloc_id       BIGINT PRIMARY KEY,
    org_id         BIGINT NOT NULL REFERENCES organizations(org_id),
    cost_center    VARCHAR(64) NOT NULL,
    allocation_pct DECIMAL(5,2) NOT NULL
);

CREATE TABLE entitlements (
    ent_id         BIGINT PRIMARY KEY,
    org_id         BIGINT NOT NULL REFERENCES organizations(org_id),
    plan_id        BIGINT NOT NULL REFERENCES service_plans(plan_id),
    feature_module VARCHAR(16) NOT NULL,
    status         VARCHAR(16) NOT NULL,
    currency       VARCHAR(3) NOT NULL,
    activated_on   DATE NOT NULL
);

CREATE TABLE bank_accounts (
    acct_id        BIGINT PRIMARY KEY,
    routing_num    VARCHAR(9) NOT NULL,
    iban           VARCHAR(34) NOT NULL
);

CREATE TABLE payment_cards (
    card_id        BIGINT PRIMARY KEY,
    card_num       VARCHAR(16) NOT NULL
);

CREATE TABLE settlements (
    settlement_id   BIGINT PRIMARY KEY,
    org_id          BIGINT NOT NULL REFERENCES organizations(org_id),
    bank_account_id BIGINT REFERENCES bank_accounts(acct_id),
    card_id         BIGINT REFERENCES payment_cards(card_id),
    amount          DECIMAL(10,2) NOT NULL
);
