ALTER TABLE voice_commands ADD COLUMN confirmation_capture_id UUID;
ALTER TABLE voice_commands ADD COLUMN confirmation_json TEXT;
ALTER TABLE voice_commands ADD COLUMN action_links_json TEXT;
ALTER TABLE voice_commands ADD CONSTRAINT voice_confirmation_unique UNIQUE (match_id, confirmation_capture_id);
