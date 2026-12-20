CREATE TABLE voice_commands (
    match_id UUID NOT NULL REFERENCES matches(id),
    capture_id UUID NOT NULL,
    account_id UUID NOT NULL,
    transcript TEXT NOT NULL,
    utterance_started_at VARCHAR(40) NOT NULL,
    action_kind VARCHAR(32) NOT NULL,
    accepted_order BIGINT NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    receipt_json TEXT NOT NULL,
    PRIMARY KEY (match_id, capture_id),
    UNIQUE (match_id, accepted_order)
);

CREATE TABLE voice_command_events (
    match_id UUID NOT NULL,
    capture_id UUID NOT NULL,
    event_id UUID NOT NULL,
    point_id UUID NOT NULL,
    ordinal INTEGER NOT NULL,
    derived_roles TEXT NOT NULL,
    PRIMARY KEY (match_id, capture_id, event_id),
    UNIQUE (match_id, capture_id, ordinal),
    UNIQUE (event_id),
    FOREIGN KEY (match_id, capture_id) REFERENCES voice_commands(match_id, capture_id) ON DELETE CASCADE
);

CREATE TABLE voice_command_mentions (
    match_id UUID NOT NULL,
    capture_id UUID NOT NULL,
    mention_id UUID NOT NULL,
    event_id UUID NOT NULL,
    point_id UUID NOT NULL,
    ordinal INTEGER NOT NULL,
    raw_text TEXT NOT NULL,
    resolution VARCHAR(32) NOT NULL,
    role VARCHAR(16) NOT NULL,
    actor_id UUID NOT NULL,
    team_id UUID NOT NULL,
    candidates_json TEXT NOT NULL,
    introduced_slot_id UUID,
    PRIMARY KEY (match_id, capture_id, mention_id),
    UNIQUE (match_id, mention_id),
    UNIQUE (match_id, capture_id, ordinal),
    FOREIGN KEY (match_id, capture_id, event_id) REFERENCES voice_command_events(match_id, capture_id, event_id) ON DELETE CASCADE
);
