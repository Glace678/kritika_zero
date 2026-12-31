-- L124 Fixture v05: Mail & Guild Era DB (track2_mail, game_guild, guild_member, guild_application).
-- Expected: 100% lossless upgrade and Pass 2 idempotency.

CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT '2025-05-01 00:00:00',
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
    created_at    TEXT    NOT NULL DEFAULT '2025-05-01 00:00:00',
    updated_at    TEXT    NOT NULL DEFAULT '2025-05-01 00:00:00',
    UNIQUE(account_id, slot_index)
);

CREATE TABLE character_inventory (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id   INTEGER NOT NULL,
    slot_key       INTEGER NOT NULL,
    slot_index     INTEGER NOT NULL,
    item_serial    INTEGER NOT NULL,
    item_serial_hi INTEGER DEFAULT 0,
    item_id        TEXT    NOT NULL,
    item_row_id    INTEGER DEFAULT 0,
    grade          TEXT    DEFAULT 'LOW',
    durability     REAL    DEFAULT 100,
    stack_count    INTEGER DEFAULT 1,
    equipped       INTEGER DEFAULT 0,
    enhance_level  INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    DEFAULT CURRENT_TIMESTAMP,
    option_choice  TEXT,
    expire_time    TEXT,
    tab            INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE track2_mail (
    id        INTEGER PRIMARY KEY AUTOINCREMENT,
    owner     INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    milestone INTEGER NOT NULL,
    title     TEXT    NOT NULL,
    message   TEXT    NOT NULL,
    sent_at   INTEGER NOT NULL,
    gold      INTEGER NOT NULL CHECK(gold>=0),
    item      TEXT    NOT NULL,
    quantity  INTEGER NOT NULL CHECK(quantity>=0),
    is_read   INTEGER NOT NULL DEFAULT 0,
    claimed   INTEGER NOT NULL DEFAULT 0,
    deleted   INTEGER NOT NULL DEFAULT 0,
    UNIQUE(owner, milestone)
);

CREATE TABLE game_guild (
    id                  INTEGER PRIMARY KEY AUTOINCREMENT,
    guild_id            TEXT    NOT NULL UNIQUE,
    promotion           TEXT    NOT NULL DEFAULT '',
    master_character_id INTEGER,
    level               INTEGER NOT NULL DEFAULT 1,
    capacity            INTEGER NOT NULL,
    novice              INTEGER NOT NULL DEFAULT 0,
    hidden              INTEGER NOT NULL DEFAULT 0,
    notice_title        TEXT    NOT NULL DEFAULT '',
    notice_content      TEXT    NOT NULL DEFAULT '',
    notice_writer       TEXT    NOT NULL DEFAULT '',
    notice_time         INTEGER NOT NULL DEFAULT 0,
    created_at          TEXT    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE guild_member (
    character_id INTEGER PRIMARY KEY,
    guild_id     INTEGER NOT NULL,
    grade        TEXT    NOT NULL,
    memo         TEXT    NOT NULL DEFAULT '',
    title        TEXT    NOT NULL DEFAULT '',
    contribution INTEGER NOT NULL DEFAULT 0,
    coin         INTEGER NOT NULL DEFAULT 0,
    joined_at    INTEGER NOT NULL
);

CREATE TABLE guild_application (
    guild_id     INTEGER NOT NULL,
    character_id INTEGER NOT NULL,
    memo         TEXT    NOT NULL DEFAULT '',
    created_at   INTEGER NOT NULL,
    PRIMARY KEY(guild_id, character_id)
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

CREATE TABLE ItemInfo (
    row_id                  INTEGER PRIMARY KEY,
    Id                      TEXT NOT NULL,
    Name                    TEXT,
    Name_cn                 TEXT,
    IconPath                TEXT,
    EquipInfo_MeshPaths     TEXT,
    ItemLevel               INTEGER,
    Grade                   TEXT,
    EquipInfo_EquipCategory TEXT,
    EquipInfo_EquipPart     TEXT,
    EquipInfo_BaseStatusId  TEXT,
    DropModelCategory       TEXT,
    EquipInfo_Status_key    TEXT,
    EquipInfo_Status_value  TEXT,
    MarketCategory          TEXT,
    src_file                TEXT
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

CREATE TABLE feature_state (k TEXT PRIMARY KEY, v TEXT);
INSERT INTO feature_state(k, v) VALUES ('cash_reset_v1', 'done');

INSERT INTO account(id, login, password_hash, cash_point)
VALUES (1, 'v05_guild_leader', 'hash_v05_1', 0), (2, 'v05_guild_member', 'hash_v05_2', 0);

INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender)
VALUES
    (501, 1, 0, 'GuildMasterV05', 1, 60, 800000, 1200000, 500, 1),
    (502, 2, 0, 'GuildKnightV05', 2, 52, 540000, 350000, 200, 2);

INSERT INTO game_guild(id, guild_id, promotion, master_character_id, level, capacity, notice_title, notice_content)
VALUES (10, 'KnightsOfKirenos', 'OldGuard', 501, 5, 50, 'Welcome', 'Raid at 20:00');

INSERT INTO guild_member(character_id, guild_id, grade, contribution, coin, joined_at)
VALUES
    (501, 10, 'MASTER', 5000, 1200, 1746000000),
    (502, 10, 'MEMBER', 1500, 300, 1746003600);

INSERT INTO track2_mail(id, owner, milestone, title, message, sent_at, gold, item, quantity, is_read, claimed, deleted)
VALUES
    (1, 501, 1001, '公会周奖励', '感谢贡献', 1746010000, 25000, 'Wpn_Guild_60', 1, 0, 0, 0),
    (2, 502, 1002, '活动补偿', '请查收金币', 1746010500, 10000, '', 0, 1, 0, 0);

INSERT INTO character_quest_history(character_id, quest_id, state)
VALUES (501, 'Ep01Stage01_001', 'COMPLETED'), (501, 'Ep01Stage02_002', 'COMPLETED');

INSERT INTO ItemInfo(row_id, Id, Name, Name_cn, ItemLevel, Grade, EquipInfo_EquipPart, MarketCategory, src_file)
VALUES (5001, 'Wpn_Guild_60', 'GuildWpn60', '骑士团圣剑', 60, 'LEGENDARY', 'WEAPON', 'WEAPON', 'Item/Weapon.xml');

INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)
VALUES (1, 'Cash_V05_01', 'AvatarHEAD_V05', 5001);

INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, item_row_id, grade, stack_count, equipped, enhance_level, tab)
VALUES
    (501, 0, 0, 900501, 'Wpn_Guild_60', 5001, 'LEGENDARY', 1, 1, 12, 0),
    (502, 0, 0, 900502, 'Wpn_Guild_60', 5001, 'RARE', 1, 0, 7, 0);
