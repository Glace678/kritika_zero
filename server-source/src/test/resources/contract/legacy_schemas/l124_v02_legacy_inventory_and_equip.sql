-- L124 Fixture v02: Legacy Inventory & Equipment DB missing character_inventory.tab,
-- character_inventory.enhance_level, and character_equipment.instance_id.
-- Known compatibility boundary: EquipmentMigration runs before FeatureSchema adds tab,
-- so idx_inventory_bag_slots is skipped in Pass 1 and created in Pass 2 (index drift).

CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT '2025-02-01 00:00:00',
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
    created_at    TEXT    NOT NULL DEFAULT '2025-02-01 00:00:00',
    updated_at    TEXT    NOT NULL DEFAULT '2025-02-01 00:00:00',
    UNIQUE(account_id, slot_index)
);

-- Missing tab and enhance_level columns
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

-- Missing instance_id column
CREATE TABLE character_equipment (
    character_id INTEGER NOT NULL,
    slot         TEXT    NOT NULL,
    equip_id     INTEGER NOT NULL,
    source       TEXT,
    note         TEXT,
    updated_at   TEXT    DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(character_id, slot)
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
    EquipInfo_MaxDurability REAL DEFAULT 100,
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
INSERT INTO account(id, login, password_hash, cash_point) VALUES (1, 'v02_inv_acc', 'hash_v02', 0);
INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender)
VALUES (201, 1, 0, 'LegacyBagHero', 2, 28, 32000, 88000, 120, 2);

INSERT INTO ItemInfo(row_id, Id, Name, Name_cn, ItemLevel, Grade, EquipInfo_EquipPart, EquipInfo_Status_key, EquipInfo_Status_value, MarketCategory, src_file)
VALUES
    (2001, 'Wpn_Blade_25', 'Blade25', '影刃太刀', 25, 'RARE', 'WEAPON', 'AttackPower', '420', 'WEAPON', 'Item/Weapon.xml'),
    (2002, 'Arm_Upper_25', 'Upper25', '精钢上衣', 25, 'RARE', 'UPPER', 'AttackPower', '0', 'ARMOR', 'Item/Armor.xml'),
    (2003, 'Avatar_Head_01', 'AvHead01', '经典头饰', 1, 'LEGENDARY', 'HEAD', NULL, NULL, 'AVATAR', 'Item/Avatar.xml');

INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)
VALUES (1, 'Cash_Av_Head_01', 'AvatarHEAD_01', 2003);

INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_id, item_row_id, grade, stack_count, equipped)
VALUES
    (1, 201, 0, 0, 900201, 'Wpn_Blade_25', 2001, 'RARE', 1, 1),
    (2, 201, 0, 1, 900202, 'Arm_Upper_25', 2002, 'RARE', 1, 0);

INSERT INTO character_equipment(character_id, slot, equip_id, source)
VALUES (201, 'WEAPON', 2001, 'legacy-v02');
