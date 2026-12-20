CREATE TABLE offline_command_receipts (
    preparation_id UUID NOT NULL REFERENCES offline_preparations(preparation_id),
    command_id UUID NOT NULL,
    ordinal BIGINT NOT NULL CHECK (ordinal > 0),
    predecessor UUID,
    delivery_session_id UUID NOT NULL,
    captured_at VARCHAR(40) NOT NULL,
    request_sha256 VARCHAR(64) NOT NULL,
    receipt_json TEXT NOT NULL,
    after_basis_json TEXT NOT NULL,
    PRIMARY KEY (preparation_id, command_id),
    UNIQUE (preparation_id, ordinal)
);

CREATE TABLE offline_resume_receipts (
    preparation_id UUID NOT NULL REFERENCES offline_preparations(preparation_id),
    request_id UUID NOT NULL,
    delivery_session_id UUID NOT NULL,
    request_sha256 VARCHAR(64) NOT NULL,
    receipt_json TEXT NOT NULL,
    PRIMARY KEY (preparation_id, request_id)
);
