-- Phase 12 isolated content-data schema (loaded from read-only Resource/Common/Database/*.xml).
-- Safe idempotent migration: never alters stock player save tables or stock SDB tables.

CREATE TABLE IF NOT EXISTS p12_content_drop_table (
    drop_id TEXT NOT NULL,
    source_xml TEXT NOT NULL,
    probability REAL NOT NULL DEFAULT 0.0,
    drop_count INTEGER NOT NULL DEFAULT 1,
    PRIMARY KEY (drop_id, source_xml)
);

CREATE TABLE IF NOT EXISTS p12_content_item_price (
    item_id TEXT PRIMARY KEY,
    source_xml TEXT NOT NULL,
    grade TEXT NOT NULL DEFAULT '',
    item_level INTEGER NOT NULL DEFAULT 1,
    sell_price INTEGER NOT NULL DEFAULT 0 CHECK(sell_price >= 0),
    buy_price INTEGER NOT NULL DEFAULT 0 CHECK(buy_price >= 0),
    can_sell INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS p12_content_class_growth (
    class_id TEXT PRIMARY KEY,
    class_type INTEGER NOT NULL DEFAULT 0,
    class_name TEXT NOT NULL DEFAULT '',
    base_status_id TEXT NOT NULL DEFAULT '',
    source_xml TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS p12_content_exp_curve (
    level INTEGER PRIMARY KEY,
    exp_required INTEGER NOT NULL CHECK(exp_required >= 0),
    source_xml TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS p12_content_shop_item (
    shop_entry_id TEXT PRIMARY KEY,
    shop_id TEXT NOT NULL DEFAULT '',
    output_item_id TEXT NOT NULL DEFAULT '',
    category TEXT NOT NULL DEFAULT '',
    price INTEGER NOT NULL DEFAULT 0 CHECK(price >= 0),
    stack_count INTEGER NOT NULL DEFAULT 1 CHECK(stack_count >= 1),
    source_xml TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS p12_content_quest_reward (
    quest_id TEXT PRIMARY KEY,
    quest_level INTEGER NOT NULL DEFAULT 1,
    reward_gold INTEGER NOT NULL DEFAULT 0 CHECK(reward_gold >= 0),
    reward_title TEXT NOT NULL DEFAULT '',
    source_xml TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_p12_content_shop_output_item
    ON p12_content_shop_item(output_item_id);

CREATE INDEX IF NOT EXISTS idx_p12_content_class_type
    ON p12_content_class_growth(class_type);
