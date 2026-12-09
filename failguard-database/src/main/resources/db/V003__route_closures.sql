CREATE TABLE IF NOT EXISTS failguard_route_closure_v1 (
    stream_id BINARY(16) NOT NULL,
    ownership_epoch BIGINT NOT NULL,
    owner_session BINARY(16) NOT NULL,
    proxy_session BINARY(16) NOT NULL,
    signature BINARY(64) NOT NULL,
    PRIMARY KEY (stream_id, ownership_epoch)
) ENGINE=InnoDB;
