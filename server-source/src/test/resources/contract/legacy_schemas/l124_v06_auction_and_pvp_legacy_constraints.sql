-- L124 Fixture v06: Auction & PVP Legacy Constraints DB.
-- auction_bids uses legacy CHECK without 'EXPIRED'; pvp_player_rating uses legacy single PK without peak_rating.
-- Expected: 100% lossless upgrade via Phase9Auction.installSchema + PvpMatchService.ensureSchema.

CREATE TABLE account (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    login          TEXT    NOT NULL UNIQUE,
    password_hash  TEXT    NOT NULL DEFAULT '',
    publisher      TEXT    NOT NULL DEFAULT 'tencent',
    banned         INTEGER NOT NULL DEFAULT 0,
    cash_point     INTEGER NOT NULL DEFAULT 0,
    created_at     TEXT    NOT NULL DEFAULT '2025-06-01 00:00:00',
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
    created_at    TEXT    NOT NULL DEFAULT '2025-06-01 00:00:00',
    updated_at    TEXT    NOT NULL DEFAULT '2025-06-01 00:00:00',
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

-- Legacy auction_bids CHECK constraint missing 'EXPIRED'
CREATE TABLE auction_bids (
    bid_id     INTEGER PRIMARY KEY AUTOINCREMENT,
    listing_id INTEGER NOT NULL REFERENCES auction_listings(listing_id),
    bidder_id  INTEGER NOT NULL,
    bid_amount INTEGER NOT NULL CHECK(bid_amount>0),
    created_at INTEGER NOT NULL,
    status     TEXT    NOT NULL CHECK(status IN ('ACTIVE','OUTBID','WON','REFUNDED'))
);

-- Legacy pvp_player_rating with single PK (character_id) and missing peak_rating
CREATE TABLE pvp_player_rating (
    season_id             INTEGER NOT NULL DEFAULT 1,
    character_id          INTEGER PRIMARY KEY,
    player_name           TEXT    NOT NULL DEFAULT '',
    rating                INTEGER NOT NULL DEFAULT 1500,
    deviation             REAL    NOT NULL DEFAULT 350.0,
    volatility            REAL    NOT NULL DEFAULT 0.06,
    wins                  INTEGER NOT NULL DEFAULT 0,
    losses                INTEGER NOT NULL DEFAULT 0,
    draws                 INTEGER NOT NULL DEFAULT 0,
    streak                INTEGER NOT NULL DEFAULT 0,
    max_streak            INTEGER NOT NULL DEFAULT 0,
    tier                  TEXT    NOT NULL DEFAULT 'SILVER',
    season_reward_claimed INTEGER NOT NULL DEFAULT 0,
    updated_at            INTEGER NOT NULL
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
VALUES (1, 'v06_seller', 'hash_v06_1', 0), (2, 'v06_bidder', 'hash_v06_2', 0);

INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold, dia, gender)
VALUES
    (601, 1, 0, 'AuctionSellerV06', 1, 65, 920000, 750000, 300, 1),
    (602, 2, 0, 'ArenaDuelistV06', 3, 65, 950000, 680000, 450, 2);

INSERT INTO ItemInfo(row_id, Id, Name, Name_cn, ItemLevel, Grade, EquipInfo_EquipPart, MarketCategory, src_file)
VALUES (6001, 'Acc_Ring_65', 'Ring65', '深渊魔戒', 65, 'LEGENDARY', 'FINGER', 'ACCESSORY', 'Item/Accessory.xml');

INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)
VALUES (1, 'Cash_V06_01', 'AvatarHEAD_V06', 6001);

INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, item_row_id, grade, stack_count, equipped, enhance_level, tab)
VALUES (601, 0, 0, 900601, 'Acc_Ring_65', 6001, 'LEGENDARY', 1, 1, 10, 0);

INSERT INTO auction_listings(listing_id, seller_id, item_uid, origin_uid, item_id, item_row_id, category, grade, durability, item_level, stack_count, enhance_level, tab, origin_slot, buyout_price, start_bid, current_bid, current_bidder_id, fee_bps, created_at, expires_at, status)
VALUES (100, 601, 900699, 900699, 'Acc_Ring_65', 6001, 'ACCESSORY', 'LEGENDARY', 100.0, 65, 1, 9, 0, 2, 500000, 200000, 250000, 602, 500, 1749000000, 1749086400, 'ACTIVE');

INSERT INTO auction_bids(bid_id, listing_id, bidder_id, bid_amount, created_at, status)
VALUES (10, 100, 602, 250000, 1749001000, 'ACTIVE');

INSERT INTO pvp_player_rating(season_id, character_id, player_name, rating, wins, losses, draws, streak, max_streak, tier, updated_at)
VALUES (1, 602, 'ArenaDuelistV06', 1840, 24, 9, 1, 4, 7, 'GOLD', 1749002000);
