-- L124 Fixture v08: Core & Feature DB missing all P8 (bank), P9 (auction/pvp), and P12 (content) extension tables.
-- Expected: 100% lossless upgrade; P8/P9/P12 extension tables created cleanly with zero asset loss.

CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT '2025-08-01 00:00:00',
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
    created_at    TEXT    NOT NULL DEFAULT '2025-08-01 00:00:00',
    updated_at    TEXT    NOT NULL DEFAULT '2025-08-01 00:00:00',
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

INSERT INTO account(id, login, password_hash, cash_point) VALUES (1, 'v08_pre_ext_acc', 'hash_v08', 0);
INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender)
VALUES (801, 1, 0, 'PreExtHeroV08', 4, 62, 730000, 910000, 600, 2);

INSERT INTO ItemInfo(row_id, Id, Name, Name_cn, ItemLevel, Grade, EquipInfo_EquipPart, MarketCategory, src_file)
VALUES (8001, 'Wpn_Staff_62', 'Staff62', '星辰法杖', 62, 'EPIC', 'WEAPON', 'WEAPON', 'Item/Weapon.xml');

INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)
VALUES (1, 'Cash_V08_01', 'AvatarHEAD_V08', 8001);

INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, item_row_id, grade, stack_count, equipped, enhance_level, tab)
VALUES (801, 0, 0, 900801, 'Wpn_Staff_62', 8001, 'EPIC', 1, 1, 11, 0);

INSERT INTO character_quest(character_id, quest_id, state, state_num, progress)
VALUES (801, 'Ep03Stage02_001', 'ACCEPTED', 1, '2/5');

INSERT INTO character_quest_history(character_id, quest_id, state)
VALUES (801, 'Ep01Stage01_001', 'COMPLETED'), (801, 'Ep02Stage01_001', 'COMPLETED');

INSERT INTO track2_mail(id, owner, milestone, title, message, sent_at, gold, item, quantity)
VALUES (1, 801, 2001, '版本升级赠礼', '欢迎进入新版本', 1754000000, 50000, '', 0);
