-- L124 契约夹具 v10：已含 tab 列的现代背包表结构（对照组）
-- 预置完整列（含 enhance_level / option_choice / expire_time / tab），但不预建 idx_inventory_bag_slots，
-- 用于验证现代库在 Pass 1 启动即直接创建 idx_inventory_bag_slots，且 Pass 2 保持幂等无漂移。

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
    enhance_level   INTEGER NOT NULL DEFAULT 0,
    created_at      TEXT    DEFAULT CURRENT_TIMESTAMP,
    option_choice   TEXT,
    expire_time     TEXT,
    tab             INTEGER NOT NULL DEFAULT 0
);

INSERT INTO account (id, login, password_hash, cash_point)
VALUES (1, 'l124_modern_v10', 'hash_v10', 0);

INSERT INTO game_character (id, account_id, slot_index, name, class_id, level, gold)
VALUES (1, 1, 0, 'L124ModernHero', 2, 70, 120000);

INSERT INTO character_inventory (character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, enhance_level, option_choice, expire_time, tab) VALUES
(1, 3001, 0, 200001, 0, 'Modern_Weapon_01',   301, 'LEGEND', 100.0, 1,  1, 12, 'ATK+5', NULL, 0),
(1, 3002, 0, 200002, 0, 'Modern_Equip_Bag_0', 302, 'RARE',   100.0, 1,  0, 7,  NULL,    NULL, 0),
(1, 3003, 1, 200003, 0, 'Modern_Consume_1',   303, 'NORMAL', 100.0, 30, 0, 0,  NULL,    NULL, 1),
(1, 3004, 2, 200004, 0, 'Modern_Mat_2',       304, 'NORMAL', 100.0, 80, 0, 0,  NULL,    NULL, 2);
