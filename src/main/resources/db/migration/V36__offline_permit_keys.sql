-- Public verifier metadata only; private signing material remains operator-held.
CREATE TABLE offline_permit_keys (
    installation_id UUID NOT NULL REFERENCES auth_installation(installation_id),
    key_id UUID NOT NULL,
    public_spki VARCHAR(1024) NOT NULL,
    fingerprint VARCHAR(64) NOT NULL CHECK (CHAR_LENGTH(fingerprint) = 64),
    not_before TIMESTAMP WITH TIME ZONE NOT NULL,
    not_after TIMESTAMP WITH TIME ZONE NOT NULL CHECK (not_after > not_before),
    revoked_at TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (installation_id, key_id),
    UNIQUE (installation_id, fingerprint)
);

CREATE TABLE offline_permit_keyring (
    installation_id UUID PRIMARY KEY REFERENCES auth_installation(installation_id),
    generation BIGINT NOT NULL CHECK (generation BETWEEN 0 AND 9007199254740991),
    active_key_id UUID,
    FOREIGN KEY (installation_id, active_key_id) REFERENCES offline_permit_keys(installation_id, key_id)
);
INSERT INTO offline_permit_keyring (installation_id, generation)
    SELECT installation_id, 0 FROM auth_installation;
