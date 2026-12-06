-- ISSUE-039: preserve full usable/package rule trees; never truncate Params to the first pair.
CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS character_item_use_event(event_id TEXT PRIMARY KEY,character_id INTEGER NOT NULL,item_id TEXT NOT NULL,inventory_id INTEGER NOT NULL,effect TEXT NOT NULL,result_detail TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP);
CREATE TABLE IF NOT EXISTS character_item_cooldown(character_id INTEGER NOT NULL,category TEXT NOT NULL,expires_ms INTEGER NOT NULL,PRIMARY KEY(character_id,category));
CREATE TABLE IF NOT EXISTS consumable_repair_request(repair_id TEXT PRIMARY KEY,account_login TEXT NOT NULL,character_name TEXT NOT NULL,inventory_id INTEGER NOT NULL,item_id TEXT NOT NULL,log_file TEXT NOT NULL,evidence_line TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS consumable_repair_confirmation(repair_id TEXT PRIMARY KEY,completion_line TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS consumable_repair_event(repair_id TEXT PRIMARY KEY,character_id INTEGER NOT NULL,title_id TEXT NOT NULL,evidence_sha256 TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP);
INSERT OR IGNORE INTO consumable_repair_request VALUES('issue039-title-consumed-row94','2592666767','浮生如梦',94,'CN_GrowthTitle_Quest_Rg08_01_Bind','discard-expanded-slots-20261108.stdout.log','15:08:18.295 INFO  [multiThreadIoEventLoopGroup-7-2] o.j.f.FeatureHandler - [use] ★使用物品 slot=41 item=CN_GrowthTitle_Quest_Rg08_01_Bind 扣减 1 → 剩余 0');
INSERT OR IGNORE INTO consumable_repair_confirmation VALUES('issue039-title-consumed-row94','15:08:18.295 INFO  [multiThreadIoEventLoopGroup-7-2] o.j.f.FeatureHandler - [use]   物品已用尽（删除行 94）；移除帧结构待取证');
