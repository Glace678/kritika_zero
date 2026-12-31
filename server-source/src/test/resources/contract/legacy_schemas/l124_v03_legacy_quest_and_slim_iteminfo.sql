-- L124 Fixture v03: Early Quest DB (without quest_type) + Slim ItemInfo (missing Grade/Name_cn/src_file).
-- Known compatibility boundary: EquipmentMigration tolerates slim ItemInfo, but FeatureSchema
-- CatalogProductSeeds fails with no such column on slim ItemInfo.

CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT '2025-03-01 00:00:00',
    last_login_at  TEXT
);

CREATE TABLE game_character (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    account_id    INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
    slot_index    INTEGER NOT NULL,
    name          TEXT    NOT NULL,
    class_id      INTEGER NOT NULL DEFAULT 0,
    level         INTEGER NOT NULL DEFAULT 1,
    exp           INTEGER NOT NULL DEFAULT 0,
    gold          INTEGER NOT NULL DEFAULT 0,
    dia           INTEGER NOT NULL DEFAULT 0,
    raw_blob      BLOB,
    part_head     INTEGER NOT NULL DEFAULT 0,
    part_upper    INTEGER NOT NULL DEFAULT 0,
    part_lower    INTEGER NOT NULL DEFAULT 0,
    part_hand     INTEGER NOT NULL DEFAULT 0,
    part_foot     INTEGER NOT NULL DEFAULT 0,
    part_face     INTEGER NOT NULL DEFAULT 0,
    part_eye      INTEGER NOT NULL DEFAULT 0,
    color_head    INTEGER NOT NULL DEFAULT 0,
    color_upper   INTEGER NOT NULL DEFAULT 0,
    color_lower   INTEGER NOT NULL DEFAULT 0,
    color_hand    INTEGER NOT NULL DEFAULT 0,
    color_foot    INTEGER NOT NULL DEFAULT 0,
    color_face    INTEGER NOT NULL DEFAULT 0,
    color_eye     INTEGER NOT NULL DEFAULT 0,
    gender        INTEGER NOT NULL DEFAULT 0,
    delete_at     TEXT,
    created_at    TEXT    NOT NULL DEFAULT '2025-03-01 00:00:00',
    updated_at    TEXT    NOT NULL DEFAULT '2025-03-01 00:00:00',
    UNIQUE(account_id, slot_index)
);

CREATE TABLE character_quest (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    quest_id     TEXT    NOT NULL,
    state        TEXT    NOT NULL,
    state_num    INTEGER,
    progress     TEXT    NOT NULL DEFAULT '',
    accepted_at  TEXT,
    completed_at TEXT,
    source       TEXT,
    updated_at   TEXT    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    on_notice    INTEGER NOT NULL DEFAULT 0,
    notice_order INTEGER,
    PRIMARY KEY (character_id, quest_id)
);

CREATE TABLE character_quest_history (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    quest_id     TEXT    NOT NULL,
    state        TEXT    NOT NULL DEFAULT 'COMPLETED',
    reward       TEXT,
    accepted_at  TEXT,
    completed_at TEXT,
    submitted_at TEXT,
    source       TEXT,
    archived_at  TEXT    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (character_id, quest_id)
);

-- Slim early ItemInfo missing Grade, Name_cn, src_file, EquipInfo_EquipPart
CREATE TABLE ItemInfo (
    row_id INTEGER PRIMARY KEY,
    Id     TEXT NOT NULL,
    Name   TEXT
);

CREATE TABLE CashOptionTable (
    row_id       INTEGER PRIMARY KEY,
    Id           TEXT NOT NULL,
    CashOptionId TEXT,
    Item_row_id  INTEGER NOT NULL
);

CREATE TABLE ItemPackageInfo (
    row_id INTEGER PRIMARY KEY,
    Id     TEXT NOT NULL
);

CREATE TABLE Quest (
    row_id                          INTEGER PRIMARY KEY,
    Id                              TEXT NOT NULL,
    Category                        TEXT,
    StageIds                        TEXT,
    AcceptCondition_PrecedingQuests TEXT,
    AcceptNpc                       TEXT,
    CompleteNpc                     TEXT,
    src_file                        TEXT
);

INSERT INTO account(id, login, password_hash, cash_point) VALUES (1, 'v03_quest_acc', 'hash_v03', 0);
INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender)
VALUES (301, 1, 0, 'QuestPioneer', 3, 18, 12500, 34000, 80, 1);

INSERT INTO Quest(row_id, Id, Category, StageIds, AcceptNpc, CompleteNpc, src_file)
VALUES
    (1, 'Ep01Stage01_001', 'MAIN', 'Ep01Stage01', 'Npc_A', 'Npc_B', 'Quest/Quest_CN.xml'),
    (2, 'Ep01Stage02_002', 'MAIN', 'Ep01Stage02', 'Npc_B', 'Npc_C', 'Quest/Quest_CN.xml');

INSERT INTO character_quest(character_id, quest_id, state, state_num, progress)
VALUES (301, 'Ep01Stage02_002', 'ACCEPTED', 1, '1/3');

INSERT INTO character_quest_history(character_id, quest_id, state, reward)
VALUES (301, 'Ep01Stage01_001', 'COMPLETED', 'gold:500');

INSERT INTO ItemInfo(row_id, Id, Name) VALUES (3001, 'Slim_Avatar_01', 'SlimAvatar01');
INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id) VALUES (1, 'Cash_Slim_01', 'AvatarHEAD_Slim', 3001);
