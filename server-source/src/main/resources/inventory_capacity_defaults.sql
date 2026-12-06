-- ISSUE-030: earned/paid levels share the client InventoryExpandLevel scalar; six ROLE tabs are synchronized.
CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP);
CREATE TABLE IF NOT EXISTS inventory_expansion_purchase(character_id INTEGER NOT NULL,expand_level INTEGER NOT NULL,oid_product INTEGER NOT NULL,cash_price INTEGER NOT NULL,purchased_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,expand_level));
CREATE TABLE IF NOT EXISTS inventory_expansion_product(expand_level INTEGER PRIMARY KEY,oid_product INTEGER NOT NULL UNIQUE,price_point INTEGER NOT NULL CHECK(price_point>=0),product_type INTEGER NOT NULL,source TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS inventory_expansion_request(character_id INTEGER NOT NULL,request_key TEXT NOT NULL,expand_level INTEGER NOT NULL,PRIMARY KEY(character_id,request_key));
