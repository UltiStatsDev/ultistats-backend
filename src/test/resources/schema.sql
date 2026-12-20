DROP TABLE IF EXISTS offline_resume_receipts;
DROP TABLE IF EXISTS offline_command_receipts;
DROP TABLE IF EXISTS offline_preparations;
DROP TABLE IF EXISTS voice_mention_corrections;
DROP TABLE IF EXISTS voice_command_mentions;
DROP TABLE IF EXISTS voice_command_events;
DROP TABLE IF EXISTS voice_commands;
DROP TABLE IF EXISTS obs_player_grid_history;
DROP TABLE IF EXISTS match_point_completion_approval_receipts;
DROP TABLE IF EXISTS match_point_completion_approvals;
DROP TABLE IF EXISTS match_point_completion_drafts;
DROP TABLE IF EXISTS obs_infographics_presentations;
DROP TABLE IF EXISTS obs_infographics_presentation_bindings;
DROP TABLE IF EXISTS obs_infographics_settings_history;
DROP TABLE IF EXISTS obs_infographics_settings;
DROP TABLE IF EXISTS obs_shared_palette;
DROP TABLE IF EXISTS obs_source_key_material;
DROP TABLE IF EXISTS obs_source_keys;
DROP TABLE IF EXISTS match_announcement_cancellations;
DROP TABLE IF EXISTS match_announcements;
DROP TABLE IF EXISTS undo_command_receipts;
DROP TABLE IF EXISTS obs_scoreboard_profiles;
DROP TABLE IF EXISTS event_batch_receipts;
DROP TABLE IF EXISTS events CASCADE;
DROP TABLE IF EXISTS match_point_lineup_entries;
DROP TABLE IF EXISTS match_point_lineups;
DROP TABLE IF EXISTS match_participants;
DROP TABLE IF EXISTS match_teams;
DROP TABLE IF EXISTS team_players;
DROP TABLE IF EXISTS matches;
DROP TABLE IF EXISTS players;
DROP TABLE IF EXISTS teams;

CREATE TABLE teams (
    id UUID PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    city VARCHAR(127),
    photo_url VARCHAR(1024),
    deleted_at TIMESTAMP WITH TIME ZONE
);

CREATE TABLE players (
    id UUID PRIMARY KEY,
    first_name VARCHAR(255) NOT NULL,
    last_name VARCHAR(255) NOT NULL,
    photo_url VARCHAR(1024),
    deleted_at TIMESTAMP WITH TIME ZONE
);

CREATE TABLE team_players (
    team_id UUID NOT NULL REFERENCES teams(id),
    player_id UUID NOT NULL REFERENCES players(id),
    number INTEGER,
    deleted_at TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (team_id, player_id),
    UNIQUE (team_id, number),
    CHECK (number IS NULL OR number >= 0)
);

CREATE INDEX idx_team_players_player_id ON team_players(player_id);

CREATE TABLE matches (
    id UUID PRIMARY KEY,
    planned_start_timestamp TIMESTAMP WITH TIME ZONE,
    players_per_team INTEGER NOT NULL CHECK (players_per_team >= 2),
    started_at TIMESTAMP WITH TIME ZONE,
    ended_at TIMESTAMP WITH TIME ZONE,
    first_pulling_team_id UUID,
    deleted_at TIMESTAMP WITH TIME ZONE
);

CREATE TABLE match_teams (
    match_id UUID NOT NULL REFERENCES matches(id),
    team_id UUID NOT NULL REFERENCES teams(id),
    team_name VARCHAR(255) NOT NULL,
    position INTEGER NOT NULL,
    score INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (match_id, team_id),
    UNIQUE (match_id, position),
    CHECK (position IN (1, 2)),
    CHECK (score >= 0)
);

CREATE INDEX idx_match_teams_team_id_match_id ON match_teams(team_id, match_id);

CREATE TABLE match_participants (
    match_id UUID NOT NULL,
    participant_id UUID NOT NULL,
    team_id UUID NOT NULL,
    kind VARCHAR(16) NOT NULL,
    unknown_slot INTEGER,
    first_name VARCHAR(255),
    last_name VARCHAR(255),
    number INTEGER,
    PRIMARY KEY (match_id, participant_id),
    FOREIGN KEY (match_id, team_id) REFERENCES match_teams(match_id, team_id),
    UNIQUE (match_id, team_id, unknown_slot),
    UNIQUE (match_id, team_id, number),
    CHECK (number IS NULL OR number >= 0),
    CHECK (
        (kind = 'PLAYER' AND unknown_slot IS NULL)
        OR
        (kind = 'UNKNOWN' AND unknown_slot IN (1, 2) AND number IS NULL)
    ),
    CHECK (
        (kind = 'PLAYER' AND first_name IS NOT NULL AND last_name IS NOT NULL)
        OR
        (kind = 'UNKNOWN' AND first_name IS NULL AND last_name IS NULL)
    )
);

CREATE TABLE events (
    id UUID PRIMARY KEY,
    match_id UUID NOT NULL REFERENCES matches(id),
    sequence_number INTEGER NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    from_participant_id UUID,
    to_participant_id UUID,
    team_id UUID,
    deleted_at TIMESTAMP WITH TIME ZONE,
    creation_fingerprint VARCHAR(64),
    original_occurred_at VARCHAR(40),
    UNIQUE (match_id, sequence_number),
    FOREIGN KEY (match_id, from_participant_id) REFERENCES match_participants(match_id, participant_id),
    FOREIGN KEY (match_id, to_participant_id) REFERENCES match_participants(match_id, participant_id),
    FOREIGN KEY (match_id, team_id) REFERENCES match_teams(match_id, team_id),
    CHECK (sequence_number > 0)
);

CREATE INDEX idx_matches_started_at ON matches(started_at);

ALTER TABLE matches ADD COLUMN original_started_at_second BIGINT;
ALTER TABLE matches ADD COLUMN original_started_at_nano INTEGER;
ALTER TABLE matches ADD COLUMN original_ended_at_second BIGINT;
ALTER TABLE matches ADD COLUMN original_ended_at_nano INTEGER;

ALTER TABLE matches ADD COLUMN event_log_revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE matches ADD COLUMN last_event_log_invalidation_revision BIGINT NOT NULL DEFAULT 0;

CREATE TABLE event_batch_receipts (
    id UUID PRIMARY KEY,
    match_id UUID NOT NULL REFERENCES matches(id),
    base_sequence_number INTEGER NOT NULL CHECK (base_sequence_number >= 0),
    base_log_revision BIGINT NOT NULL CHECK (base_log_revision >= 0),
    fingerprint VARCHAR(64) NOT NULL,
    UNIQUE (match_id, base_sequence_number, base_log_revision)
);

CREATE TABLE IF NOT EXISTS obs_config (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    payload TEXT NOT NULL
);
INSERT INTO obs_config (id, payload) SELECT 1, '{}' WHERE NOT EXISTS (SELECT 1 FROM obs_config WHERE id = 1);

CREATE TABLE undo_command_receipts (
    id UUID PRIMARY KEY,
    match_id UUID NOT NULL REFERENCES matches(id),
    command_id UUID NOT NULL,
    expected_last_event_id UUID NOT NULL,
    expected_log_revision BIGINT NOT NULL CHECK (expected_log_revision >= 0),
    result_json TEXT NOT NULL,
    UNIQUE (match_id, command_id)
);

CREATE TABLE IF NOT EXISTS obs_scoreboard_profiles (
    match_id UUID PRIMARY KEY REFERENCES matches(id),
    payload TEXT NOT NULL
);

CREATE TABLE match_announcements (
    match_id UUID NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    id UUID NOT NULL,
    team_id UUID,
    started_second BIGINT NOT NULL,
    started_nano INTEGER NOT NULL CHECK (started_nano BETWEEN 0 AND 999999999),
    ended_second BIGINT,
    ended_nano INTEGER CHECK (ended_nano BETWEEN 0 AND 999999999),
    original_team_id UUID,
    attribution_revision BIGINT NOT NULL DEFAULT 0 CHECK (attribution_revision >= 0),
    PRIMARY KEY (match_id, id),
    CHECK ((ended_second IS NULL) = (ended_nano IS NULL)),
    CHECK (ended_second > started_second OR (ended_second = started_second AND ended_nano >= started_nano))
);

CREATE TABLE match_announcement_cancellations (
    match_id UUID NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    id UUID NOT NULL,
    team_id UUID,
    started_second BIGINT NOT NULL,
    started_nano INTEGER NOT NULL CHECK (started_nano BETWEEN 0 AND 999999999),
    original_team_id UUID,
    attribution_revision BIGINT NOT NULL CHECK (attribution_revision >= 0),
    cancelled_second BIGINT NOT NULL,
    cancelled_nano INTEGER NOT NULL CHECK (cancelled_nano BETWEEN 0 AND 999999999),
    actor_account_id UUID,
    PRIMARY KEY (match_id, id)
);

CREATE TABLE match_point_lineups (
    match_id UUID NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    point_id UUID NOT NULL,
    -- Keep the opening boundary even if it leaves the active journal.
    opening_event_id UUID,
    confirmed_at TIMESTAMP WITH TIME ZONE,
    revision BIGINT NOT NULL CHECK (revision >= 1),
    PRIMARY KEY (match_id, point_id)
);

CREATE TABLE match_point_lineup_entries (
    match_id UUID NOT NULL,
    point_id UUID NOT NULL,
    team_id UUID NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    participant_id UUID,
    slot_id UUID,
    slot_number INTEGER CHECK (slot_number > 0),
    resolved_participant_id UUID,
    PRIMARY KEY (match_id, point_id, team_id, position),
    FOREIGN KEY (match_id, point_id) REFERENCES match_point_lineups(match_id, point_id) ON DELETE CASCADE,
    FOREIGN KEY (match_id, team_id) REFERENCES match_teams(match_id, team_id),
    FOREIGN KEY (match_id, participant_id) REFERENCES match_participants(match_id, participant_id),
    FOREIGN KEY (match_id, resolved_participant_id) REFERENCES match_participants(match_id, participant_id),
    UNIQUE (match_id, point_id, participant_id),
    UNIQUE (match_id, slot_id),
    UNIQUE (match_id, point_id, team_id, slot_number),
    CHECK (
        (participant_id IS NOT NULL AND slot_id IS NULL AND slot_number IS NULL AND resolved_participant_id IS NULL)
        OR (participant_id IS NULL AND slot_id IS NOT NULL AND slot_number IS NOT NULL)
    )
);

ALTER TABLE events ADD COLUMN from_slot_id UUID;
ALTER TABLE events ADD COLUMN to_slot_id UUID;
ALTER TABLE events ADD CONSTRAINT fk_events_from_slot FOREIGN KEY (match_id, from_slot_id)
    REFERENCES match_point_lineup_entries(match_id, slot_id);
ALTER TABLE events ADD CONSTRAINT fk_events_to_slot FOREIGN KEY (match_id, to_slot_id)
    REFERENCES match_point_lineup_entries(match_id, slot_id);
ALTER TABLE events ADD CONSTRAINT chk_events_actor_source CHECK (
    (from_participant_id IS NULL OR from_slot_id IS NULL)
    AND (to_participant_id IS NULL OR to_slot_id IS NULL)
);


ALTER TABLE events ADD CONSTRAINT uq_events_match_id_id_to_slot UNIQUE (match_id, id, to_slot_id);
ALTER TABLE match_point_lineup_entries ADD COLUMN introduced_by_event_id UUID;
ALTER TABLE match_point_lineup_entries ADD CONSTRAINT uq_lineup_entries_introduction UNIQUE (match_id, introduced_by_event_id);
ALTER TABLE match_point_lineup_entries ADD CONSTRAINT fk_lineup_entries_introduction FOREIGN KEY (match_id, introduced_by_event_id, slot_id)
    REFERENCES events(match_id, id, to_slot_id);
ALTER TABLE match_point_lineup_entries ADD CONSTRAINT chk_lineup_entries_introduction_slot CHECK (introduced_by_event_id IS NULL OR slot_id IS NOT NULL);
CREATE TABLE obs_source_keys (
    key_id UUID PRIMARY KEY,
    match_id UUID REFERENCES matches(id),
    scope VARCHAR(32) NOT NULL CHECK (scope IN ('EXACT_SCOREBOARD', 'EXACT_EVENT_LOG', 'AUTO_SCOREBOARD', 'AUTO_EVENT_LOG', 'EXACT_INFOGRAPHICS', 'AUTO_INFOGRAPHICS')),
    CHECK ((scope IN ('EXACT_SCOREBOARD', 'EXACT_EVENT_LOG', 'EXACT_INFOGRAPHICS') AND match_id IS NOT NULL) OR
           (scope IN ('AUTO_SCOREBOARD', 'AUTO_EVENT_LOG', 'AUTO_INFOGRAPHICS') AND match_id IS NULL)),
    secret_digest VARCHAR(64) NOT NULL UNIQUE CHECK (CHAR_LENGTH(secret_digest) = 64),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    revoked_at TIMESTAMP WITH TIME ZONE
);
ALTER TABLE obs_source_keys
    ADD COLUMN operation_id UUID UNIQUE;
ALTER TABLE obs_source_keys ADD COLUMN derivation_version SMALLINT;
ALTER TABLE obs_source_keys ADD CONSTRAINT obs_source_keys_derivation_pair CHECK (
        (operation_id IS NULL) = (derivation_version IS NULL)
    );

CREATE TABLE obs_source_key_material (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    fingerprint VARCHAR(64) CHECK (CHAR_LENGTH(fingerprint) = 64)
);
INSERT INTO obs_source_key_material (singleton) VALUES (1);
CREATE TABLE obs_shared_palette (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    active BOOLEAN NOT NULL,
    background VARCHAR(7) NOT NULL CHECK (REGEXP_LIKE(background, '^#[0-9A-F]{6}$')),
    main_text VARCHAR(7) NOT NULL CHECK (REGEXP_LIKE(main_text, '^#[0-9A-F]{6}$')),
    caption VARCHAR(7) NOT NULL CHECK (REGEXP_LIKE(caption, '^#[0-9A-F]{6}$')),
    first_team_accent VARCHAR(7) NOT NULL CHECK (REGEXP_LIKE(first_team_accent, '^#[0-9A-F]{6}$')),
    second_team_accent VARCHAR(7) NOT NULL CHECK (REGEXP_LIKE(second_team_accent, '^#[0-9A-F]{6}$'))
);
INSERT INTO obs_shared_palette VALUES (1, FALSE, '#1B3028', '#FCF8EA', '#D1DBCB', '#A3CA84', '#E3A97A');

CREATE TABLE obs_infographics_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    revision BIGINT NOT NULL CHECK (revision >= 0),
    roster_page_seconds INTEGER NOT NULL CHECK (roster_page_seconds BETWEEN 2 AND 15),
    point_page_seconds INTEGER NOT NULL CHECK (point_page_seconds BETWEEN 2 AND 15),
    leader_page_seconds INTEGER NOT NULL CHECK (leader_page_seconds BETWEEN 2 AND 15),
    stats_seconds INTEGER NOT NULL DEFAULT 10 CHECK (stats_seconds > 0)
);
INSERT INTO obs_infographics_settings VALUES (1, 0, 5, 5, 5, 10);
CREATE TABLE obs_infographics_settings_history (
    revision BIGINT PRIMARY KEY,
    effective_at TIMESTAMP WITH TIME ZONE NOT NULL,
    roster_page_seconds INTEGER NOT NULL CHECK (roster_page_seconds BETWEEN 2 AND 15),
    point_page_seconds INTEGER NOT NULL CHECK (point_page_seconds BETWEEN 2 AND 15),
    leader_page_seconds INTEGER NOT NULL CHECK (leader_page_seconds BETWEEN 2 AND 15),
    stats_seconds INTEGER NOT NULL DEFAULT 10 CHECK (stats_seconds > 0)
);

CREATE TABLE obs_player_grid_history (
    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    match_id UUID NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    effective_at TIMESTAMP WITH TIME ZONE NOT NULL,
    roster_grid VARCHAR(3) NOT NULL CHECK (roster_grid IN ('1x5','2x5','1x7','2x7')),
    point_grid VARCHAR(3) NOT NULL CHECK (point_grid IN ('1x5','2x5','1x7','2x7'))
);
CREATE INDEX obs_player_grid_history_match_id_idx ON obs_player_grid_history(match_id, id DESC);

CREATE TABLE obs_infographics_presentations (
    generation UUID PRIMARY KEY,
    operation_id UUID NOT NULL UNIQUE,
    binding VARCHAR(36) NOT NULL,
    ordinal BIGINT NOT NULL CHECK (ordinal > 0),
    prior_generation UUID,
    match_id UUID NOT NULL,
    input_revision VARCHAR(129) NOT NULL,
    settings_revision BIGINT NOT NULL CHECK (settings_revision >= 0),
    started_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE CHECK (expires_at > started_at),
    kind VARCHAR(16) NOT NULL DEFAULT 'LEADERS',
    origin VARCHAR(6) NOT NULL DEFAULT 'MANUAL' CHECK (origin IN ('MANUAL', 'AUTO')),
    page_seconds INTEGER CHECK (page_seconds > 0 AND (kind = 'STATS' OR page_seconds BETWEEN 2 AND 15)),
    teams_json TEXT NOT NULL,
    hidden BOOLEAN NOT NULL DEFAULT FALSE,
    phase_token VARCHAR(64),
    CHECK (
        (phase_token IS NULL AND expires_at IS NOT NULL AND page_seconds IS NOT NULL) OR
        (phase_token IS NOT NULL AND expires_at IS NULL AND page_seconds IS NULL AND
            kind IN ('ROSTER', 'POINT') AND origin = 'MANUAL' AND hidden)
    ),
    UNIQUE (binding, ordinal)
);

CREATE TABLE obs_infographics_presentation_bindings (binding VARCHAR(36) PRIMARY KEY);
CREATE TABLE match_point_completion_drafts (
    match_id UUID NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    point_id UUID NOT NULL,
    closing_event_id UUID NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    base_log_revision BIGINT NOT NULL CHECK (base_log_revision >= 0),
    base_lineup_revision BIGINT CHECK (base_lineup_revision >= 0),
    insertions TEXT NOT NULL,
    PRIMARY KEY (match_id, point_id)
);
CREATE TABLE match_point_completion_approvals (
    match_id UUID NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    point_id UUID NOT NULL,
    closing_event_id UUID NOT NULL,
    insertions TEXT NOT NULL,
    PRIMARY KEY (match_id, point_id)
);
CREATE TABLE match_point_completion_approval_receipts (
    match_id UUID NOT NULL,
    point_id UUID NOT NULL,
    operation_id UUID NOT NULL,
    expected_log_revision BIGINT NOT NULL CHECK (expected_log_revision >= 0),
    expected_lineup_revision BIGINT CHECK (expected_lineup_revision >= 0),
    draft_revision BIGINT NOT NULL CHECK (draft_revision > 0),
    log_revision BIGINT NOT NULL CHECK (log_revision = expected_log_revision + 1),
    last_sequence_number INTEGER NOT NULL CHECK (last_sequence_number > 0),
    PRIMARY KEY (match_id, operation_id),
    UNIQUE (match_id, point_id),
    FOREIGN KEY (match_id, point_id) REFERENCES match_point_completion_approvals(match_id, point_id) ON DELETE CASCADE
);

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
ALTER TABLE voice_commands ADD COLUMN confirmation_capture_id UUID;
ALTER TABLE voice_commands ADD COLUMN confirmation_json TEXT;
ALTER TABLE voice_commands ADD COLUMN action_links_json TEXT;
ALTER TABLE voice_commands ADD CONSTRAINT voice_confirmation_unique UNIQUE (match_id, confirmation_capture_id);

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

CREATE TABLE offline_preparations (
    preparation_id UUID PRIMARY KEY,
    installation_id UUID NOT NULL,
    match_id UUID NOT NULL REFERENCES matches(id),
    owner_account_id UUID NOT NULL,
    request_id UUID NOT NULL,
    request_sha256 VARCHAR(64) NOT NULL,
    accepted_order BIGINT NOT NULL CHECK (accepted_order > 0),
    browser_profile_id UUID NOT NULL,
    original_session_id UUID NOT NULL,
    delivery_session_id UUID NOT NULL,
    issued_at VARCHAR(40) NOT NULL,
    expires_at VARCHAR(40) NOT NULL,
    receipt_json TEXT NOT NULL,
    initial_basis_json TEXT NOT NULL,
    head_ordinal BIGINT NOT NULL DEFAULT 0 CHECK (head_ordinal >= 0),
    head_command_id UUID,
    head_basis_json TEXT NOT NULL,
    UNIQUE (installation_id, owner_account_id, request_id),
    UNIQUE (installation_id, owner_account_id, match_id, accepted_order),
    CHECK ((head_ordinal = 0 AND head_command_id IS NULL) OR (head_ordinal > 0 AND head_command_id IS NOT NULL))
);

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
