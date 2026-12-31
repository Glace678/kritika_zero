-- L124 Fixture v04: Pre-cash_reset_v1 Cash Shop, VIP, and Legacy Cash Points (total = 12000).
-- Known compatibility boundary: FeatureSchema.resetCashPoint() archives account.cash_point (12000)
-- into cash_point_reset, clears account.cash_point to 0, writes feature_state('cash_reset_v1','done'),
-- and remains 100% idempotent on Pass 2.

CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT '2025-04-01 00:00:00',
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
    created_at    TEXT    NOT NULL DEFAULT '2025-04-01 00:00:00',
    updated_at    TEXT    NOT NULL DEFAULT '2025-04-01 00:00:00',
    UNIQUE(account_id, slot_index)
);

CREATE TABLE character_vip (
    character_id       INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,
    vip_point          INTEGER NOT NULL DEFAULT 0,
    update_time        TEXT,
    expire_time        TEXT,
    source             TEXT,
    vip_step           INTEGER NOT NULL DEFAULT 1,
    vip_step_level     INTEGER NOT NULL DEFAULT 1,
    vip_max_gain_point INTEGER NOT NULL DEFAULT 0,
    vip_start_time     TEXT
);

CREATE TABLE account_vip (
    account_id        INTEGER PRIMARY KEY,
    vip_point         INTEGER NOT NULL DEFAULT 0,
    vip_step          INTEGER NOT NULL DEFAULT 1,
    last_daily_grant  TEXT,
    membership_expire TEXT,
    updated_at        TEXT DEFAULT CURRENT_TIMESTAMP
);

-- Legacy character_cash_storage without tab/slot_index/stack_count
CREATE TABLE character_cash_storage (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL,
    item_row_id  INTEGER NOT NULL,
    item_id      TEXT,
    product_id   TEXT,
    status       TEXT    NOT NULL DEFAULT 'STORED',
    purchased_at TEXT    DEFAULT CURRENT_TIMESTAMP,
    claimed_at   TEXT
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

-- Intentionally NO feature_state('cash_reset_v1') marker; total cash_point = 7500 + 4500 = 12000
INSERT INTO account(id, login, password_hash, cash_point)
VALUES
    (1, 'v04_vip_acc1', 'hash_v04_1', 7500),
    (2, 'v04_vip_acc2', 'hash_v04_2', 4500);

INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender)
VALUES
    (401, 1, 0, 'VipWhaleOne', 1, 55, 420000, 500000, 2000, 1),
    (402, 2, 0, 'VipWhaleTwo', 4, 48, 310000, 250000, 1000, 2);

INSERT INTO character_vip(character_id, vip_point, vip_step, vip_step_level)
VALUES (401, 1800, 8, 8), (402, 900, 6, 6);

INSERT INTO account_vip(account_id, vip_point, vip_step, membership_expire)
VALUES (1, 1800, 8, '2026-12-31 23:59:59'), (2, 900, 6, '2026-10-01 00:00:00');

INSERT INTO ItemInfo(row_id, Id, Name, Name_cn, ItemLevel, Grade, EquipInfo_EquipPart, MarketCategory, src_file)
VALUES
    (4001, 'Cash_Avatar_Top_01', 'AvTop01', '贵族礼服上装', 1, 'LEGENDARY', 'UPPER', 'AVATAR', 'Item/Avatar.xml'),
    (4002, 'Cash_Contract_Membership_2Day', 'Mem2D', '贵族会员2天', 1, 'RARE', NULL, 'CONSUME', 'Item/CashConsume.xml');

INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)
VALUES (1, 'Cash_Top_01', 'AvatarUPPER_01', 4001);

INSERT INTO character_cash_storage(character_id, item_row_id, item_id, product_id, status)
VALUES (401, 4001, 'Cash_Avatar_Top_01', 'Cash_Top_01', 'STORED');

INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, item_row_id, grade, stack_count, equipped, enhance_level, tab)
VALUES (401, 0, 0, 900401, 'Cash_Avatar_Top_01', 4001, 'LEGENDARY', 1, 0, 0, 0);
