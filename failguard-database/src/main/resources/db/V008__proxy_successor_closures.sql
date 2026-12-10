CREATE TABLE IF NOT EXISTS failguard_proxy_successor_closure_v1 (
    stream_id BINARY(16) NOT NULL,
    ownership_epoch BIGINT NOT NULL,
    owner_session BINARY(16) NOT NULL,
    predecessor_session BINARY(16) NOT NULL,
    successor_session BINARY(16) NOT NULL,
    boot_generation BIGINT NOT NULL,
    operation_id BINARY(16) NOT NULL,
    committed_tick BIGINT NOT NULL,
    commit_digest BINARY(32) NOT NULL,
    signature BINARY(64) NOT NULL,
    PRIMARY KEY (stream_id, ownership_epoch),
    CONSTRAINT failguard_proxy_close_stream FOREIGN KEY (stream_id) REFERENCES failguard_ownership_v1 (stream_id),
    CONSTRAINT failguard_proxy_close_generation CHECK (boot_generation > 1),
    CONSTRAINT failguard_proxy_close_epoch CHECK (ownership_epoch > 0),
    CONSTRAINT failguard_proxy_close_tick CHECK (committed_tick > 0),
    CONSTRAINT failguard_proxy_close_sessions CHECK (predecessor_session <> successor_session)
) ENGINE = InnoDB;
