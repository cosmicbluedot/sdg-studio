package dev.sdg.cli.cmd;

import dev.sdg.core.packs.DomainPackId;

/**
 * Starter SQL DDL definitions paired with each built-in {@link DomainPackId} so
 * {@code sdg init --pack <PACK_ID>} scaffolds a ready-to-validate, ready-to-generate project.
 */
final class InitPackSchemaCatalog {

    private InitPackSchemaCatalog() {}

    static String starterDdl(DomainPackId packId) {
        return switch (packId) {
            case BANKING_LEDGER -> """
                    CREATE TABLE accounts (
                        id INT PRIMARY KEY,
                        country VARCHAR(4) NOT NULL,
                        currency VARCHAR(4) NOT NULL,
                        iban VARCHAR(34),
                        phone VARCHAR(32),
                        postal_code VARCHAR(16),
                        timezone VARCHAR(48),
                        opened_at DATE NOT NULL,
                        closed_at DATE,
                        balance DECIMAL(14, 2) NOT NULL
                    );

                    CREATE TABLE ledger_entries (
                        id INT PRIMARY KEY,
                        account_id INT NOT NULL REFERENCES accounts(id),
                        entry_amount DECIMAL(12, 2) NOT NULL,
                        balance_before DECIMAL(14, 2) NOT NULL,
                        balance_after DECIMAL(14, 2) NOT NULL,
                        posted_at DATE NOT NULL
                    );

                    CREATE TABLE journal_batches (
                        id INT PRIMARY KEY,
                        batch_ref VARCHAR(32) NOT NULL,
                        created_at DATE NOT NULL
                    );

                    CREATE TABLE journal_lines (
                        id INT PRIMARY KEY,
                        batch_id INT NOT NULL REFERENCES journal_batches(id),
                        base_amount DECIMAL(12, 2) NOT NULL,
                        entry_side VARCHAR(2) NOT NULL,
                        foreign_amount DECIMAL(12, 2) NOT NULL,
                        fx_rate DECIMAL(12, 6) NOT NULL,
                        currency VARCHAR(4) NOT NULL
                    );

                    CREATE TABLE account_transfers (
                        id INT PRIMARY KEY,
                        from_account_id INT NOT NULL REFERENCES accounts(id),
                        to_account_id INT NOT NULL REFERENCES accounts(id),
                        amount DECIMAL(12, 2) NOT NULL,
                        transferred_at DATE NOT NULL
                    );
                    """;
            case HEALTHCARE_CLAIMS -> """
                    CREATE TABLE members (
                        id INT PRIMARY KEY,
                        first_name VARCHAR(60) NOT NULL,
                        last_name VARCHAR(60) NOT NULL,
                        email VARCHAR(120) NOT NULL,
                        country VARCHAR(4) NOT NULL,
                        postal_code VARCHAR(16),
                        phone VARCHAR(32),
                        enrolled_at DATE NOT NULL,
                        deleted_at DATE
                    );

                    CREATE TABLE coverages (
                        id INT PRIMARY KEY,
                        member_id INT NOT NULL REFERENCES members(id),
                        effective_date DATE NOT NULL,
                        termination_date DATE NOT NULL
                    );

                    CREATE TABLE claims (
                        id INT PRIMARY KEY,
                        member_id INT NOT NULL REFERENCES members(id),
                        billed_amount DECIMAL(12, 2) NOT NULL,
                        patient_responsibility DECIMAL(12, 2) NOT NULL,
                        service_date DATE NOT NULL,
                        deleted_at DATE,
                        claim_seq INT NOT NULL,
                        updated_at DATE NOT NULL
                    );
                    """;
            case INSURANCE_POLICY -> """
                    CREATE TABLE policyholders (
                        id INT PRIMARY KEY,
                        first_name VARCHAR(60) NOT NULL,
                        last_name VARCHAR(60) NOT NULL,
                        email VARCHAR(120) NOT NULL,
                        country VARCHAR(4) NOT NULL,
                        currency VARCHAR(4) NOT NULL,
                        phone VARCHAR(32),
                        postal_code VARCHAR(16),
                        cancelled_at DATE
                    );

                    CREATE TABLE policies (
                        id INT PRIMARY KEY,
                        policyholder_id INT NOT NULL REFERENCES policyholders(id),
                        effective_date DATE NOT NULL,
                        expiration_date DATE NOT NULL,
                        status VARCHAR(24) NOT NULL,
                        version_no INT NOT NULL,
                        updated_at DATE NOT NULL
                    );

                    CREATE TABLE insurance_claims (
                        id INT PRIMARY KEY,
                        policy_id INT NOT NULL REFERENCES policies(id),
                        claim_gross DECIMAL(12, 2) NOT NULL,
                        claim_paid DECIMAL(12, 2) NOT NULL,
                        deductible DECIMAL(12, 2) NOT NULL
                    );
                    """;
            case RETAIL_INVENTORY -> """
                    CREATE TABLE customers (
                        id INT PRIMARY KEY,
                        first_name VARCHAR(60) NOT NULL,
                        last_name VARCHAR(60) NOT NULL,
                        email VARCHAR(120) NOT NULL,
                        country VARCHAR(4) NOT NULL,
                        currency VARCHAR(4) NOT NULL,
                        phone VARCHAR(32),
                        postal_code VARCHAR(16),
                        timezone VARCHAR(48)
                    );

                    CREATE TABLE card_instruments (
                        id INT PRIMARY KEY,
                        customer_id INT NOT NULL REFERENCES customers(id),
                        last4 CHAR(4) NOT NULL
                    );

                    CREATE TABLE bank_accounts (
                        id INT PRIMARY KEY,
                        customer_id INT NOT NULL REFERENCES customers(id),
                        routing_no VARCHAR(16) NOT NULL
                    );

                    CREATE TABLE orders (
                        id INT PRIMARY KEY,
                        customer_id INT NOT NULL REFERENCES customers(id),
                        status VARCHAR(20) NOT NULL,
                        total_amount DECIMAL(12, 2) NOT NULL,
                        receipt_payload VARCHAR(2000) NOT NULL
                    );

                    CREATE TABLE order_lines (
                        id INT PRIMARY KEY,
                        order_id INT NOT NULL REFERENCES orders(id),
                        line_amount DECIMAL(12, 2) NOT NULL
                    );

                    CREATE TABLE payments (
                        id INT PRIMARY KEY,
                        order_id INT NOT NULL REFERENCES orders(id),
                        customer_id INT NOT NULL REFERENCES customers(id),
                        payment_type VARCHAR(16) NOT NULL,
                        instrument_id INT NOT NULL
                    );
                    """;
            case TELCO_CDR -> """
                    CREATE TABLE subscribers (
                        id INT PRIMARY KEY,
                        country VARCHAR(4) NOT NULL,
                        currency VARCHAR(4) NOT NULL,
                        msisdn VARCHAR(32),
                        postal_code VARCHAR(16),
                        timezone VARCHAR(48),
                        activated_at DATE NOT NULL,
                        terminated_at DATE
                    );

                    CREATE TABLE cdr_records (
                        id INT PRIMARY KEY,
                        subscriber_id INT NOT NULL REFERENCES subscribers(id),
                        event_date DATE NOT NULL,
                        data_mb DECIMAL(12, 2) NOT NULL,
                        overage_charge DECIMAL(12, 2) NOT NULL,
                        latency_ms DOUBLE PRECISION NOT NULL
                    );
                    """;
        };
    }
}
