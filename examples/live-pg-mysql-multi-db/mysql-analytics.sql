-- Data Source 3: MySQL 8.4 (sdg_analytics)
CREATE TABLE IF NOT EXISTS sdg_analytics.member_events (
    event_id      BIGINT AUTO_INCREMENT PRIMARY KEY,
    member_no     CHAR(9)     NOT NULL,
    invoice_no    VARCHAR(16) NULL,
    event_type    VARCHAR(24) NOT NULL,
    channel       VARCHAR(16) NOT NULL,
    event_ts      TIMESTAMP   NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sdg_analytics.event_tags (
    tag_id        BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_id      BIGINT      NOT NULL,
    tag_key       VARCHAR(30) NOT NULL,
    tag_value     VARCHAR(50) NOT NULL,
    CONSTRAINT fk_tag_event FOREIGN KEY (event_id) REFERENCES sdg_analytics.member_events (event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
