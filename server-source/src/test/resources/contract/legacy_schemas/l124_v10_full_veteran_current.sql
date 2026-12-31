-- L124 Fixture v10: Modern Full Veteran Save DB.
-- Multi-account, multi-character veteran save with skills, inventory, equipment, active/completed quests,
-- mails with gold, guilds & members, auction listings & bids, PVP ratings, VIP, P8 bank, and P12 content tables.
-- Expected: 100% lossless upgrade and Pass 2 idempotency.

CREATE TABLE account (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    login            TEXT    NOT NULL UNIQUE,
    password_hash    TEXT    NOT NULL DEFAULT '',
    publisher        TEXT    NOT NULL DEFAULT 'tencent',
    banned           INTEGER NOT NULL DEFAULT 0,
    cash_point       INTEGER NOT NULL DEFAULT 0,
    bound_cash_point INTEGER NOT NULL DEFAULT 0,
    daily_time       TEXT,
    created_at       TEXT    NOT NULL DEFAULT '2025-10-01 00:00:00',
    last_login_at    TEXT
);

CREATE TABLE game_character (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    account_id           INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
    slot_index           INTEGER NOT NULL,
    name                 TEXT    NOT NULL,
    class_id             INTEGER NOT NULL DEFAULT 0,
    level                INTEGER NOT NULL DEFAULT 1,
    exp                  INTEGER NOT NULL DEFAULT 0,
    gold                 INTEGER NOT NULL DEFAULT 0,
    dia                  INTEGER NOT NULL DEFAULT 0,
    raw_blob             BLOB,
    part_head            INTEGER NOT NULL DEFAULT 0,
    part_upper           INTEGER NOT NULL DEFAULT 0,
    part_lower           INTEGER NOT NULL DEFAULT 0,
    part_hand            INTEGER NOT NULL DEFAULT 0,
    part_foot            INTEGER NOT NULL DEFAULT 0,
    part_face            INTEGER NOT NULL DEFAULT 0,
    part_eye             INTEGER NOT NULL DEFAULT 0,
    color_head           INTEGER NOT NULL DEFAULT 0,
    color_upper          INTEGER NOT NULL DEFAULT 0,
    color_lower          INTEGER NOT NULL DEFAULT 0,
    color_hand           INTEGER NOT NULL DEFAULT 0,
    color_foot           INTEGER NOT NULL DEFAULT 0,
    color_face           INTEGER NOT NULL DEFAULT 0,
    color_eye            INTEGER NOT NULL DEFAULT 0,
    gender               INTEGER NOT NULL DEFAULT 0,
    delete_at            TEXT,
    daily_time           TEXT,
    revive_stone         INTEGER NOT NULL DEFAULT 0,
    revive_stone_daily   INTEGER NOT NULL DEFAULT 0,
    revive_daily_date    TEXT,
    revive_stone_pccafe  INTEGER NOT NULL DEFAULT 0,
    created_at           TEXT    NOT NULL DEFAULT '2025-10-01 00:00:00',
    updated_at           TEXT    NOT NULL DEFAULT '2025-10-01 00:00:00',
    UNIQUE(account_id, slot_index)
);

CREATE TABLE character_skill (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    skill_id     TEXT    NOT NULL,
    level        INTEGER NOT NULL DEFAULT 1,
    source       TEXT    NOT NULL DEFAULT 'initial',
    created_at   TEXT,
    updated_at   TEXT,
    slot_order   INTEGER,
    PRIMARY KEY (character_id, skill_id)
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

CREATE TABLE character_equipment (
    character_id INTEGER NOT NULL,
    slot         TEXT    NOT NULL,
    equip_id     INTEGER NOT NULL,
    source       TEXT,
    note         TEXT,
    updated_at   TEXT    DEFAULT CURRENT_TIMESTAMP,
    instance_id  INTEGER,
    PRIMARY KEY(character_id, slot)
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

CREATE TABLE auction_listings (
    listing_id        INTEGER PRIMARY KEY AUTOINCREMENT,
    seller_id         INTEGER NOT NULL,
    item_uid          INTEGER NOT NULL,
    origin_uid        INTEGER NOT NULL,
    item_id           TEXT    NOT NULL,
    item_row_id       INTEGER NOT NULL,
    category          TEXT    NOT NULL,
    grade             TEXT    NOT NULL,
    durability        REAL    NOT NULL,
    item_level        INTEGER NOT NULL DEFAULT 0,
    stack_count       INTEGER NOT NULL CHECK(stack_count>0),
    enhance_level     INTEGER NOT NULL DEFAULT 0,
    option_choice     TEXT,
    tab               INTEGER NOT NULL,
    origin_slot       INTEGER NOT NULL,
    buyout_price      INTEGER NOT NULL CHECK(buyout_price>=0),
    start_bid         INTEGER NOT NULL DEFAULT 0 CHECK(start_bid>=0),
    current_bid       INTEGER NOT NULL DEFAULT 0 CHECK(current_bid>=0),
    current_bidder_id INTEGER NOT NULL DEFAULT 0,
    fee_bps           INTEGER NOT NULL DEFAULT 500,
    created_at        INTEGER NOT NULL,
    expires_at        INTEGER NOT NULL,
    status            TEXT    NOT NULL CHECK(status IN ('ACTIVE','SOLD','CANCELLED','EXPIRED')),
    CHECK(buyout_price>0 OR start_bid>0)
);

CREATE TABLE auction_bids (
    bid_id     INTEGER PRIMARY KEY AUTOINCREMENT,
    listing_id INTEGER NOT NULL REFERENCES auction_listings(listing_id),
    bidder_id  INTEGER NOT NULL,
    bid_amount INTEGER NOT NULL CHECK(bid_amount>0),
    created_at INTEGER NOT NULL,
    status     TEXT    NOT NULL CHECK(status IN ('ACTIVE','OUTBID','WON','REFUNDED','EXPIRED'))
);

CREATE TABLE pvp_player_rating (
    season_id             INTEGER NOT NULL DEFAULT 1,
    character_id          INTEGER NOT NULL,
    player_name           TEXT    NOT NULL DEFAULT '',
    rating                INTEGER NOT NULL DEFAULT 1500 CHECK (rating >= 0),
    peak_rating           INTEGER NOT NULL DEFAULT 1500 CHECK (peak_rating >= 0),
    deviation             REAL    NOT NULL DEFAULT 350.0,
    volatility            REAL    NOT NULL DEFAULT 0.06,
    wins                  INTEGER NOT NULL DEFAULT 0,
    losses                INTEGER NOT NULL DEFAULT 0,
    draws                 INTEGER NOT NULL DEFAULT 0,
    streak                INTEGER NOT NULL DEFAULT 0,
    max_streak            INTEGER NOT NULL DEFAULT 0,
    tier                  TEXT    NOT NULL DEFAULT 'SILVER',
    season_reward_claimed INTEGER NOT NULL DEFAULT 0,
    updated_at            INTEGER NOT NULL,
    PRIMARY KEY (season_id, character_id)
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

INSERT INTO account(id, login, password_hash, cash_point, bound_cash_point)
VALUES
    (1, 'v10_veteran_alpha', 'hash_v10_1', 0, 500),
    (2, 'v10_veteran_beta',  'hash_v10_2', 0, 300);

INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender, revive_stone)
VALUES
    (1001, 1, 0, 'ZenithBladeV10', 1, 70, 2500000, 8500000, 4200, 1, 20),
    (1002, 1, 1, 'ZenithMageV10',  4, 68, 1900000, 3200000, 1500, 2, 12),
    (1003, 2, 0, 'ZenithRogueV10', 2, 70, 2450000, 6100000, 2800, 1, 15);

INSERT INTO character_skill(character_id, skill_id, level, source, slot_order)
VALUES
    (1001, 'Skill_Slash_01', 15, 'trained', 1),
    (1001, 'Skill_Burst_02', 10, 'trained', 2),
    (1003, 'Skill_Blink_01', 12, 'trained', 1);

INSERT INTO ItemInfo(row_id, Id, Name, Name_cn, ItemLevel, Grade, EquipInfo_EquipPart, EquipInfo_Status_key, EquipInfo_Status_value, MarketCategory, src_file)
VALUES
    (10001, 'Wpn_Mythic_70', 'Mythic70', '天穹神话巨剑', 70, 'MYTHIC', 'WEAPON', 'AttackPower', '1850', 'WEAPON', 'Item/Weapon.xml'),
    (10002, 'Arm_Mythic_70', 'MythicArm70', '天穹神话胸甲', 70, 'MYTHIC', 'UPPER', 'AttackPower', '120', 'ARMOR', 'Item/Armor.xml'),
    (10003, 'Acc_Mythic_70', 'MythicAcc70', '天穹神话项链', 70, 'MYTHIC', 'NECK', 'AttackPower', '310', 'ACCESSORY', 'Item/Accessory.xml');

INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)
VALUES (1, 'Cash_V10_01', 'AvatarHEAD_V10', 10001);

INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, item_row_id, grade, stack_count, equipped, enhance_level, tab)
VALUES
    (1001, 0, 0, 901001, 'Wpn_Mythic_70', 10001, 'MYTHIC', 1, 1, 15, 0),
    (1001, 0, 1, 901002, 'Arm_Mythic_70', 10002, 'MYTHIC', 1, 1, 13, 0),
    (1002, 0, 0, 901003, 'Acc_Mythic_70', 10003, 'MYTHIC', 1, 1, 12, 0),
    (1003, 0, 0, 901004, 'Wpn_Mythic_70', 10001, 'MYTHIC', 1, 1, 14, 0);

INSERT INTO character_equipment(character_id, slot, equip_id, source)
VALUES
    (1001, 'WEAPON', 10001, 'veteran-v10'),
    (1001, 'UPPER',  10002, 'veteran-v10'),
    (1003, 'WEAPON', 10001, 'veteran-v10');

INSERT INTO character_quest(character_id, quest_id, state, state_num, progress)
VALUES (1001, 'Ep05Stage04_001', 'ACCEPTED', 1, '4/10');

INSERT INTO character_quest_history(character_id, quest_id, state)
VALUES
    (1001, 'Ep01Stage01_001', 'COMPLETED'),
    (1001, 'Ep02Stage01_001', 'COMPLETED'),
    (1002, 'Ep01Stage01_001', 'COMPLETED'),
    (1003, 'Ep01Stage01_001', 'COMPLETED');

INSERT INTO track2_mail(id, owner, milestone, title, message, sent_at, gold, item, quantity)
VALUES
    (1, 1001, 4001, '赛季结算奖励', '恭喜达成神话段位', 1760000000, 150000, 'Acc_Mythic_70', 1),
    (2, 1003, 4002, '拍卖成交回款', '您的拍品已售出', 1760001000, 320000, '', 0);

INSERT INTO game_guild(id, guild_id, promotion, master_character_id, level, capacity, notice_title, notice_content)
VALUES (20, 'ZenithVanguard', 'TopRaid', 1001, 10, 100, 'Notice', 'All clear');

INSERT INTO guild_member(character_id, guild_id, grade, contribution, coin, joined_at)
VALUES
    (1001, 20, 'MASTER', 25000, 8000, 1759000000),
    (1002, 20, 'OFFICER', 12000, 3500, 1759001000),
    (1003, 20, 'MEMBER', 9000, 2100, 1759002000);

INSERT INTO auction_listings(listing_id, seller_id, item_uid, origin_uid, item_id, item_row_id, category, grade, durability, item_level, stack_count, enhance_level, tab, origin_slot, buyout_price, start_bid, current_bid, current_bidder_id, fee_bps, created_at, expires_at, status)
VALUES (200, 1001, 901099, 901099, 'Acc_Mythic_70', 10003, 'ACCESSORY', 'MYTHIC', 100.0, 70, 1, 12, 0, 3, 2000000, 1000000, 1200000, 1003, 500, 1760000000, 1760086400, 'ACTIVE');

INSERT INTO auction_bids(bid_id, listing_id, bidder_id, bid_amount, created_at, status)
VALUES (20, 200, 1003, 1200000, 1760000500, 'ACTIVE');

INSERT INTO pvp_player_rating(season_id, character_id, player_name, rating, peak_rating, wins, losses, draws, streak, max_streak, tier, updated_at)
VALUES
    (1, 1001, 'ZenithBladeV10', 2150, 2200, 48, 12, 2, 6, 11, 'DIAMOND', 1760000000),
    (1, 1003, 'ZenithRogueV10', 1980, 2050, 35, 16, 1, 2, 8, 'PLATINUM', 1760000000);
