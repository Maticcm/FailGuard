CREATE TABLE IF NOT EXISTS failguard_proxy_boot_v1 (
    stream_id BINARY(16) NOT NULL,
    boot_generation BIGINT NOT NULL,
    predecessor_session BINARY(16) NOT NULL,
    proxy_session BINARY(16) NOT NULL,
    signature BINARY(64) NOT NULL,
    PRIMARY KEY (stream_id, boot_generation),
    CONSTRAINT failguard_proxy_boot_session UNIQUE (stream_id, proxy_session),
    CONSTRAINT failguard_proxy_boot_stream FOREIGN KEY (stream_id) REFERENCES failguard_ownership_v1 (stream_id),
    CONSTRAINT failguard_proxy_boot_generation CHECK (boot_generation > 0),
    CONSTRAINT failguard_proxy_boot_predecessor CHECK (
        (boot_generation = 1 AND predecessor_session = proxy_session)
        OR (boot_generation > 1 AND predecessor_session <> proxy_session)
    )
) ENGINE = InnoDB;
