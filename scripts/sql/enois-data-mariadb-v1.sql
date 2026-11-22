CREATE TABLE enois_data_state (
    app_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    schema_version SMALLINT UNSIGNED NOT NULL CHECK (schema_version = 1),
    revision BIGINT NOT NULL CHECK (revision >= 0),
    state_bytes LONGBLOB NOT NULL CHECK (OCTET_LENGTH(state_bytes) <= 50331648)
) ENGINE = InnoDB;
