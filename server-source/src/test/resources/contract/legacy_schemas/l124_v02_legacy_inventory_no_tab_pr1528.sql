-- L124 契约夹具 v02：早期历史背包表结构（无 tab / enhance_level / option_choice / expire_time 列）
-- 100% 还原 EquipmentMigration.java:L366-L379 与 FeatureStorageLayout.java:L105-L108 的前置状态。
-- 预置账号、角色与满载背包行（含已穿戴装备与 24 个背包槽位），用于复现 idx_inventory_bag_slots
-- 在 Pass 1 漏建、Pass 2 补建的一二次启动索引漂移（INDEX_DRIFT_PASS1_VS_PASS2）。

CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT (datetime('now')),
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
    created_at    TEXT    NOT NULL DEFAULT (datetime('now')),
    updated_at    TEXT    NOT NULL DEFAULT (datetime('now')),
    UNIQUE(account_id, slot_index)
);

-- 早期 character_inventory：明确不含 enhance_level、option_choice、expire_time、tab 四列
CREATE TABLE character_inventory (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id    INTEGER NOT NULL,
    slot_key        INTEGER NOT NULL,
    slot_index      INTEGER NOT NULL,
    item_serial     INTEGER NOT NULL,
    item_serial_hi  INTEGER DEFAULT 0,
    item_id         TEXT    NOT NULL,
    item_row_id     INTEGER DEFAULT 0,
    grade           TEXT    DEFAULT 'LOW',
    durability      REAL    DEFAULT 100,
    stack_count     INTEGER DEFAULT 1,
    equipped        INTEGER DEFAULT 0,
    created_at      TEXT    DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO account (id, login, password_hash, cash_point)
VALUES (1, 'l124_legacy_v02', 'hash_v02', 0);

INSERT INTO game_character (id, account_id, slot_index, name, class_id, level, gold)
VALUES (1, 1, 0, 'L124LegacyHero', 1, 60, 50000);

-- 满载背包行：2 件已穿戴装备 + 24 个背包槽位（slot_index 0..23）共 26 条历史行
INSERT INTO character_inventory (character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped) VALUES
(1, 1001, 0,  100001, 0, 'Legacy_Weapon_Sword_01', 101, 'RARE',   100.0, 1,  1),
(1, 1002, 1,  100002, 0, 'Legacy_Armor_Upper_01',  102, 'RARE',   100.0, 1,  1),
(1, 2000, 0,  100100, 0, 'Legacy_Bag_Item_00',     200, 'NORMAL', 100.0, 1,  0),
(1, 2001, 1,  100101, 0, 'Legacy_Bag_Item_01',     201, 'NORMAL', 100.0, 1,  0),
(1, 2002, 2,  100102, 0, 'Legacy_Bag_Item_02',     202, 'MAGIC',  95.0,  1,  0),
(1, 2003, 3,  100103, 0, 'Legacy_Bag_Item_03',     203, 'MAGIC',  90.0,  1,  0),
(1, 2004, 4,  100104, 0, 'Legacy_Bag_Item_04',     204, 'RARE',   88.5,  1,  0),
(1, 2005, 5,  100105, 0, 'Legacy_Bag_Item_05',     205, 'RARE',   100.0, 1,  0),
(1, 2006, 6,  100106, 0, 'Legacy_Bag_Potion_06',   206, 'LOW',    100.0, 20, 0),
(1, 2007, 7,  100107, 0, 'Legacy_Bag_Potion_07',   207, 'LOW',    100.0, 15, 0),
(1, 2008, 8,  100108, 0, 'Legacy_Bag_Mat_08',      208, 'NORMAL', 100.0, 50, 0),
(1, 2009, 9,  100109, 0, 'Legacy_Bag_Mat_09',      209, 'NORMAL', 100.0, 99, 0),
(1, 2010, 10, 100110, 0, 'Legacy_Bag_Item_10',     210, 'RARE',   100.0, 1,  0),
(1, 2011, 11, 100111, 0, 'Legacy_Bag_Item_11',     211, 'RARE',   100.0, 1,  0),
(1, 2012, 12, 100112, 0, 'Legacy_Bag_Item_12',     212, 'LEGEND', 100.0, 1,  0),
(1, 2013, 13, 100113, 0, 'Legacy_Bag_Item_13',     213, 'LEGEND', 100.0, 1,  0),
(1, 2014, 14, 100114, 0, 'Legacy_Bag_Item_14',     214, 'MAGIC',  80.0,  1,  0),
(1, 2015, 15, 100115, 0, 'Legacy_Bag_Item_15',     215, 'MAGIC',  82.0,  1,  0),
(1, 2016, 16, 100116, 0, 'Legacy_Bag_Mat_16',      216, 'NORMAL', 100.0, 12, 0),
(1, 2017, 17, 100117, 0, 'Legacy_Bag_Mat_17',      217, 'NORMAL', 100.0, 34, 0),
(1, 2018, 18, 100118, 0, 'Legacy_Bag_Item_18',     218, 'RARE',   75.0,  1,  0),
(1, 2019, 19, 100119, 0, 'Legacy_Bag_Item_19',     219, 'RARE',   76.0,  1,  0),
(1, 2020, 20, 100120, 0, 'Legacy_Bag_Item_20',     220, 'NORMAL', 100.0, 1,  0),
(1, 2021, 21, 100121, 0, 'Legacy_Bag_Item_21',     221, 'NORMAL', 100.0, 1,  0),
(1, 2022, 22, 100122, 0, 'Legacy_Bag_Item_22',     222, 'MAGIC',  100.0, 1,  0),
(1, 2023, 23, 100123, 0, 'Legacy_Bag_Item_23',     223, 'RARE',   100.0, 1,  0);
