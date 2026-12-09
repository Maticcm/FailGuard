CREATE TABLE IF NOT EXISTS failguard_ownership_v1 (
    stream_id BINARY(16) NOT NULL PRIMARY KEY,
    ownership_epoch BIGINT NOT NULL DEFAULT 0,
    owner_session BINARY(16),
    lease_until DATETIME(6),
    CONSTRAINT failguard_epoch_matches_owner CHECK (
        (ownership_epoch = 0 AND owner_session IS NULL AND lease_until IS NULL)
        OR (ownership_epoch > 0 AND owner_session IS NOT NULL AND lease_until IS NOT NULL)
    )
) ENGINE = InnoDB
