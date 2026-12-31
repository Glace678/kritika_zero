-- L124 Fixture v07: Gameplay & Returnee / Buyback Escrow Era DB.
-- Includes character_progress (without tutorial_end_at), solo_run_performance, solo_clear_income,
-- character_stage_license, track2_merchant_sale, and character_quest_history.
-- Expected: 100% lossless upgrade and Pass 2 idempotency.

CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT '2025-07-01 00:00:00',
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
    created_at    TEXT    NOT NULL DEFAULT '2025-07-01 00:00:00',
    updated_at    TEXT    NOT NULL DEFAULT '2025-07-01 00:00:00',
    UNIQUE(account_id, slot_index)
);

CREATE TABLE character_progress (
    character_id    INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,
    enter_count     INTEGER NOT NULL DEFAULT 0,
    first_enter_at  TEXT,
    tutorial_done   INTEGER NOT NULL DEFAULT 0,
    tutorial_stage  TEXT,
    current_village TEXT    NOT NULL DEFAULT 'Ep01Village01',
    pending_guides  TEXT    NOT NULL DEFAULT '',
    last_enter_at   TEXT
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

CREATE TABLE solo_run_performance (
    character_id INTEGER NOT NULL,
    run_id       TEXT    NOT NULL,
    kills        INTEGER NOT NULL,
    hits         INTEGER NOT NULL,
    deaths       INTEGER NOT NULL,
    score        INTEGER NOT NULL,
    tier         TEXT    NOT NULL,
    PRIMARY KEY(character_id, run_id)
);

CREATE TABLE solo_clear_income (
    character_id INTEGER NOT NULL,
    run_id       TEXT    NOT NULL,
    stage_id     TEXT    NOT NULL,
    tier         TEXT    NOT NULL,
    first_clear  INTEGER NOT NULL,
    gold         INTEGER NOT NULL,
    cash         INTEGER NOT NULL,
    bound        INTEGER NOT NULL,
    PRIMARY KEY(character_id, run_id)
);

CREATE TABLE track2_merchant_sale (
    id                INTEGER PRIMARY KEY AUTOINCREMENT,
    owner             INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    vendor            TEXT    NOT NULL,
    sold_for          INTEGER NOT NULL CHECK(sold_for>=0),
    original_instance INTEGER NOT NULL,
    was_full          INTEGER NOT NULL CHECK(was_full IN(0,1)),
    original_tab      INTEGER NOT NULL,
    original_slot     INTEGER NOT NULL,
    item_id           TEXT    NOT NULL,
    item_row_id       INTEGER NOT NULL,
    serial_lo         INTEGER NOT NULL,
    serial_hi         INTEGER NOT NULL,
    grade             TEXT,
    durability        REAL,
    enhance_level     INTEGER NOT NULL,
    amount            INTEGER NOT NULL CHECK(amount>0),
    option_choice     TEXT,
    expire_time       TEXT,
    created_at        TEXT,
    misses            INTEGER NOT NULL DEFAULT 0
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

INSERT INTO account(id, login, password_hash, cash_point, last_login_at)
VALUES (1, 'v07_returnee_acc', 'hash_v07', 0, '2025-07-15 12:00:00');

INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender)
VALUES (701, 1, 0, 'ReturneeHeroV07', 2, 58, 610000, 440000, 320, 1);

INSERT INTO character_progress(character_id, enter_count, tutorial_done, current_village)
VALUES (701, 42, 1, 'Ep02Village01');

INSERT INTO solo_run_performance(character_id, run_id, kills, hits, deaths, score, tier)
VALUES (701, 'run_v07_01', 120, 4, 0, 98500, 'SSS');

INSERT INTO solo_clear_income(character_id, run_id, stage_id, tier, first_clear, gold, cash, bound)
VALUES (701, 'run_v07_01', 'Ep02Stage03', 'SSS', 1, 18000, 0, 50);

INSERT INTO track2_merchant_sale(owner, vendor, sold_for, original_instance, was_full, original_tab, original_slot, item_id, item_row_id, serial_lo, serial_hi, grade, durability, enhance_level, amount)
VALUES (701, 'Vendor_Blacksmith', 12500, 7701, 1, 0, 5, 'Wpn_Return_55', 7001, 900799, 0, 'RARE', 95.0, 5, 1);

INSERT INTO character_quest_history(character_id, quest_id, state)
VALUES (701, 'Ep01Stage01_001', 'COMPLETED'), (701, 'Ep02Stage01_001', 'COMPLETED');

INSERT INTO ItemInfo(row_id, Id, Name, Name_cn, ItemLevel, Grade, EquipInfo_EquipPart, MarketCategory, src_file)
VALUES (7001, 'Wpn_Return_55', 'ReturnWpn55', '回归者的战刃', 55, 'RARE', 'WEAPON', 'WEAPON', 'Item/Weapon.xml');

INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)
VALUES (1, 'Cash_V07_01', 'AvatarHEAD_V07', 7001);

INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, item_row_id, grade, stack_count, equipped, enhance_level, tab)
VALUES (701, 0, 0, 900701, 'Wpn_Return_55', 7001, 'RARE', 1, 1, 8, 0);
