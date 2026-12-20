CREATE TABLE voice_mention_corrections (
    match_id UUID NOT NULL REFERENCES matches(id),
    correction_id UUID NOT NULL,
    mention_id UUID NOT NULL,
    account_id UUID NOT NULL,
    target_participant_id UUID NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    receipt_json TEXT NOT NULL,
    PRIMARY KEY (match_id, correction_id),
    UNIQUE (match_id, mention_id),
    FOREIGN KEY (match_id, mention_id) REFERENCES voice_command_mentions(match_id, mention_id) ON DELETE CASCADE
);
