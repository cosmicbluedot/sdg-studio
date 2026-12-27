CREATE TABLE customers (
    customer_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    customer_code CHAR(10) NOT NULL UNIQUE,
    tier VARCHAR(20) NOT NULL,
    email VARCHAR(120) NOT NULL UNIQUE
);

CREATE TABLE orders (
    order_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    customer_id BIGINT NOT NULL REFERENCES customers (customer_id),
    order_date DATE NOT NULL,
    total_amount DECIMAL(12, 2) NOT NULL
);

CREATE TABLE order_items (
    item_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES orders (order_id),
    quantity INT NOT NULL,
    unit_price DECIMAL(10, 2) NOT NULL
);
