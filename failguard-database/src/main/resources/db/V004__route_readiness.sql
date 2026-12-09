CREATE TABLE IF NOT EXISTS failguard_route_readiness_v1 (
    stream_id BINARY(16) NOT NULL,
    ownership_epoch BIGINT NOT NULL,
    owner_session BINARY(16) NOT NULL,
    proxy_session BINARY(16) NOT NULL,
    operation_id BINARY(16) NOT NULL,
    tick BIGINT NOT NULL,
    digest BINARY(32) NOT NULL,
    signature BINARY(64) NOT NULL,
    PRIMARY KEY (stream_id, ownership_epoch, proxy_session),
    CONSTRAINT failguard_ready_commit FOREIGN KEY (stream_id, operation_id)
        REFERENCES failguard_commit_v1 (stream_id, operation_id),
    CONSTRAINT failguard_ready_scope CHECK (ownership_epoch > 0 AND tick > 0)
) ENGINE = InnoDB
