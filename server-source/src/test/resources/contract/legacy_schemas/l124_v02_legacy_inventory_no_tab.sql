-- L124 v02 legacy schema fixture:
--   1. Legacy character_inventory without `tab` or `enhance_level` columns.
--   2. Early minimal ItemInfo table without `EquipInfo_MaxDurability` column.
--   3. Legacy character_equipment (pre-`instance_id`) with an equipped weapon row
--      so EquipmentMigration.apply() enters missingInstanceOwners() -> EquipmentDao.snapshot()
--      -> EquipmentInstances.prepareInstances().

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
    created_at    TEXT    NOT NULL DEFAULT (datetime('now')),
    updated_at    TEXT    NOT NULL DEFAULT (datetime('now')),
    UNIQUE(account_id, slot_index)
);

-- Early v02 inventory table: no `tab` column, no `enhance_level` column.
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
    created_at     TEXT    DEFAULT CURRENT_TIMESTAMP
);

-- Early minimal ItemInfo table: intentionally omits EquipInfo_MaxDurability
-- while retaining row_id, Id, Name, Grade, and EquipInfo_EquipPart so
-- EquipmentMigration.synchronizeItemDefinitions() populates item_detail.
CREATE TABLE ItemInfo (
    row_id              INTEGER PRIMARY KEY,
    Id                  TEXT NOT NULL,
    Name                TEXT,
    Grade               TEXT,
    EquipInfo_EquipPart TEXT
);

-- Early v02 character_equipment table: pre-`instance_id`.
CREATE TABLE character_equipment (
    character_id INTEGER NOT NULL,
    slot         TEXT    NOT NULL,
    equip_id     INTEGER NOT NULL,
    source       TEXT,
    note         TEXT,
    updated_at   TEXT DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(character_id, slot)
);

INSERT INTO account(id, login, cash_point)
VALUES (1, 'l124_v02_legacy_acc', 1200);

INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender)
VALUES (101, 1, 0, 'L124V02Hero', 1, 35, 98765, 54321, 88, 1);

INSERT INTO ItemInfo(row_id, Id, Name, Grade, EquipInfo_EquipPart)
VALUES (9001, 'LEGACY_SWORD_V02', 'Legacy V02 Sword', 'RARE', 'MAIN_WEAPON');

INSERT INTO character_equipment(character_id, slot, equip_id, source, note)
VALUES (101, 'MAIN_WEAPON', 9001, 'legacy_v02', 'equipped before instance_id');

INSERT INTO character_inventory(
    character_id, slot_key, slot_index, item_serial, item_serial_hi,
    item_id, item_row_id, grade, durability, stack_count, equipped
) VALUES
    (101, 0, 0, 2001, 0, 'LEGACY_POTION_HP', 0, 'NORMAL', 100.0, 15, 0),
    (101, 0, 1, 2002, 0, 'LEGACY_RING_01',   0, 'RARE',   100.0, 1,  0);
