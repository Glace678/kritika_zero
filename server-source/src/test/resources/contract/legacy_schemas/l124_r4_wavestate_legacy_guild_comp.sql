-- L124 Fixture R4 WaveState: Legacy p12_guild_competition before season_key was introduced.
-- Uses legacy two-column PRIMARY KEY (character_id, mode) without season_key.
-- Expected: WaveStateSchema.ensureGuildCompetitionColumns() adds season_key='CURRENT' via ALTER TABLE
-- without rebuilding the legacy PK, preserving historical row (101, 'RAID', 999, 5) while blocking
-- a second season row ('S2') for the same (character_id, mode) with SQLITE_CONSTRAINT_PRIMARYKEY.

CREATE TABLE p12_guild_competition (
    character_id  INTEGER NOT NULL,
    mode          TEXT    NOT NULL,
    score         INTEGER NOT NULL DEFAULT 0 CHECK(score >= 0),
    stage_cleared INTEGER NOT NULL DEFAULT 0 CHECK(stage_cleared >= 0),
    updated_at    INTEGER NOT NULL,
    PRIMARY KEY (character_id, mode)
);

INSERT INTO p12_guild_competition (character_id, mode, score, stage_cleared, updated_at)
VALUES (101, 'RAID', 999, 5, 1700000000000);
