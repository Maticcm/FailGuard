CREATE TABLE IF NOT EXISTS failguard_commit_v1 (
    stream_id BINARY(16) NOT NULL,
    operation_id BINARY(16) NOT NULL,
    ownership_epoch BIGINT NOT NULL,
    tick BIGINT NOT NULL,
    parent_tick BIGINT NOT NULL,
    digest BINARY(32) NOT NULL,
    PRIMARY KEY (stream_id, operation_id),
    UNIQUE KEY failguard_commit_tick (stream_id, tick),
    CONSTRAINT failguard_commit_stream FOREIGN KEY (stream_id)
        REFERENCES failguard_ownership_v1 (stream_id),
    CONSTRAINT failguard_commit_lineage CHECK (parent_tick >= 0 AND tick > parent_tick AND ownership_epoch > 0)
) ENGINE = InnoDB
