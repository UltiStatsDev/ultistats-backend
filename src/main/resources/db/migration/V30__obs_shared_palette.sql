CREATE TABLE obs_shared_palette (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    active BOOLEAN NOT NULL,
    background VARCHAR(7) NOT NULL CHECK (background ~ '^#[0-9A-F]{6}$'),
    main_text VARCHAR(7) NOT NULL CHECK (main_text ~ '^#[0-9A-F]{6}$'),
    caption VARCHAR(7) NOT NULL CHECK (caption ~ '^#[0-9A-F]{6}$'),
    first_team_accent VARCHAR(7) NOT NULL CHECK (first_team_accent ~ '^#[0-9A-F]{6}$'),
    second_team_accent VARCHAR(7) NOT NULL CHECK (second_team_accent ~ '^#[0-9A-F]{6}$')
);
INSERT INTO obs_shared_palette VALUES (1, FALSE, '#1B3028', '#FCF8EA', '#D1DBCB', '#A3CA84', '#E3A97A');
