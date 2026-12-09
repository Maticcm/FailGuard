CREATE TABLE IF NOT EXISTS failguard_release_permit_v1 (
    stream_id BINARY(16) NOT NULL,
    operation_id BINARY(16) NOT NULL,
    proxy_session BINARY(16) NOT NULL,
    signature BINARY(64) NOT NULL,
    PRIMARY KEY (stream_id, operation_id, proxy_session),
    CONSTRAINT failguard_release_commit FOREIGN KEY (stream_id, operation_id)
        REFERENCES failguard_commit_v1 (stream_id, operation_id)
) ENGINE = InnoDB
