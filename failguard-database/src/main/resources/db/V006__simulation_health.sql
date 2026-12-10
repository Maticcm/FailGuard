CREATE TABLE IF NOT EXISTS failguard_simulation_health_v1 (
    stream_id BINARY(16) NOT NULL,
    ownership_epoch BIGINT NOT NULL,
    owner_session BINARY(16) NOT NULL,
    heartbeat_sequence BIGINT NOT NULL,
    completed_tick BIGINT NOT NULL,
    process_seen_at DATETIME(6) NOT NULL,
    simulation_seen_at DATETIME(6) NOT NULL,
    PRIMARY KEY (stream_id, ownership_epoch, owner_session),
    CONSTRAINT failguard_health_owner FOREIGN KEY (stream_id) REFERENCES failguard_ownership_v1 (stream_id),
    CONSTRAINT failguard_health_bounds CHECK (ownership_epoch > 0 AND heartbeat_sequence > 0 AND completed_tick > 0)
) ENGINE = InnoDB;
