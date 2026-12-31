-- L124 R4 Minimal Static SDB Skeleton Fixture
-- Contains only the minimal read-only static catalog tables required by real
-- GameplayMigration.apply() and Database.applySchema() catalog indexes,
-- without modifying any of the existing 10 legacy schema fixtures.

CREATE TABLE IF NOT EXISTS locale_text (
    key TEXT PRIMARY KEY,
    zh  TEXT
);

CREATE TABLE IF NOT EXISTS Quest (
    row_id                           INTEGER PRIMARY KEY,
    Id                               TEXT NOT NULL,
    Category                         TEXT,
    StageIds                         TEXT,
    AcceptCondition_PrecedingQuests  TEXT,
    AcceptNpc                        TEXT,
    CompleteNpc                      TEXT,
    src_file                         TEXT
);

CREATE TABLE IF NOT EXISTS StageInfo (
    row_id    INTEGER PRIMARY KEY,
    Id        TEXT NOT NULL,
    StageType TEXT,
    src_file  TEXT
);

CREATE TABLE IF NOT EXISTS Npc (
    row_id   INTEGER PRIMARY KEY,
    Id       TEXT NOT NULL,
    Rank     TEXT,
    src_file TEXT
);

CREATE TABLE IF NOT EXISTS ClassInfo (
    row_id    INTEGER PRIMARY KEY,
    Id        TEXT NOT NULL,
    ClassType INTEGER,
    src_file  TEXT
);

CREATE TABLE IF NOT EXISTS Skill (
    row_id         INTEGER PRIMARY KEY,
    Id             TEXT NOT NULL,
    OwnerClassType INTEGER,
    src_file       TEXT
);

CREATE TABLE IF NOT EXISTS Sector (
    row_id         INTEGER PRIMARY KEY,
    _parent_table  TEXT,
    _parent_row_id INTEGER,
    Id             TEXT
);

INSERT OR IGNORE INTO locale_text(key, zh) VALUES
    ('UiAs.Enum.QuestCategory.QuestCategory.MAIN',  '主线'),
    ('UiAs.Enum.QuestCategory.QuestCategory.SUB',   '支线'),
    ('UiAs.Enum.QuestCategory.QuestCategory.GUIDE', '引导');

INSERT OR IGNORE INTO Quest(row_id, Id, Category, StageIds, AcceptCondition_PrecedingQuests, AcceptNpc, CompleteNpc, src_file) VALUES
    (1, 'Ep01Stage01_001', 'MAIN', 'Ep01Stage01', '', 'Npc_Guide_01', 'Npc_Guide_01', 'Quest/Quest_CN.xml'),
    (2, 'Ep02Stage01_001', 'SUB',  'Ep02Stage01', 'Ep01Stage01_001', 'Npc_Guide_01', 'Npc_Guide_01', 'Quest/Quest_CN.xml'),
    (3, 'Ep05Stage04_001', 'MAIN', 'Ep05Stage04', 'Ep02Stage01_001', 'Npc_Guide_01', 'Npc_Guide_01', 'Quest/Quest_CN.xml');

INSERT OR IGNORE INTO StageInfo(row_id, Id, StageType, src_file) VALUES
    (1, 'Ep01Stage01', 'DUNGEON', 'Stage/StageInfo_CN.xml'),
    (2, 'Ep02Stage01', 'DUNGEON', 'Stage/StageInfo_CN.xml');

INSERT OR IGNORE INTO Npc(row_id, Id, Rank, src_file) VALUES
    (1, 'Npc_Guide_01', 'NPC', 'Npc/Npc_CN.xml');

INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, src_file) VALUES
    (1, 'Warrior', 1, 'Class/ClassInfo.xml'),
    (2, 'Rogue',   2, 'Class/ClassInfo.xml'),
    (3, 'Mage',    4, 'Class/ClassInfo.xml');

INSERT OR IGNORE INTO Skill(row_id, Id, OwnerClassType, src_file) VALUES
    (1, 'Skill_Slash_01', 1, 'Skill/Skill_CN.xml'),
    (2, 'Skill_Blink_01', 2, 'Skill/Skill_CN.xml');

INSERT OR IGNORE INTO Sector(row_id, _parent_table, _parent_row_id, Id) VALUES
    (1, 'StageInfo', 1, 'Sector01');
