-- A cancelled interval leaves the active table. The clock is independent of the client start time.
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
