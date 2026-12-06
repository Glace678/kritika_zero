-- Capture bindings are configuration, not reconstructed game rules.
CREATE TABLE IF NOT EXISTS gameplay_setting (key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL);
INSERT OR IGNORE INTO gameplay_setting VALUES ('capture_stage','Ep01Stage01','game_batch.tsv');
INSERT OR IGNORE INTO gameplay_setting VALUES ('default_village','Ep01Village01','retained-route');
INSERT OR IGNORE INTO gameplay_setting VALUES ('warp_spawn_margin','4.0','verified-protocol-position');
CREATE TABLE IF NOT EXISTS protocol_frame_sequence (name TEXT NOT NULL,ordinal INTEGER NOT NULL,frame_index INTEGER NOT NULL,PRIMARY KEY(name,ordinal));
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',0,152);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',1,153);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',2,154);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',3,155);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',4,147);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',5,148);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',6,156);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',7,160);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',8,165);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',9,166);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',10,167);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',11,161);
INSERT OR IGNORE INTO protocol_frame_sequence VALUES ('village.data',12,162);
CREATE TABLE IF NOT EXISTS protocol_frame_binding (key TEXT PRIMARY KEY,frame_index INTEGER NOT NULL,source TEXT NOT NULL);
INSERT OR IGNORE INTO protocol_frame_binding VALUES ('actor.identity',633,'game_batch.tsv');
INSERT OR IGNORE INTO protocol_frame_binding VALUES ('skill.slots',104,'game_batch.tsv');
CREATE TABLE IF NOT EXISTS stage_frame_segment (stage_id TEXT NOT NULL,kind TEXT NOT NULL,frame_lo INTEGER NOT NULL,frame_hi INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT,op_override INTEGER,PRIMARY KEY(stage_id,kind));
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage01','data',152,164,'game_batch.tsv');
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage01','actor',165,187,'game_batch.tsv');
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage01','entry_post',188,216,'game_batch.tsv');
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage01','entry_delayed',234,277,'game_batch.tsv');
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage01','settlement',310,327,'game_batch.tsv');
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage02','data',341,349,'game_batch.tsv');
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage02','actor',350,376,'game_batch.tsv');
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage02','entry_post',377,384,'game_batch.tsv');
INSERT OR IGNORE INTO stage_frame_segment(stage_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage02','settlement',587,599,'game_batch.tsv');
CREATE TABLE IF NOT EXISTS sector_frame_segment (stage_id TEXT NOT NULL,sector_id TEXT NOT NULL,kind TEXT NOT NULL,frame_lo INTEGER NOT NULL,frame_hi INTEGER NOT NULL,source TEXT NOT NULL,PRIMARY KEY(stage_id,sector_id,kind));
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector02','pre',213,216,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector02','change',217,217,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector02','clock',218,218,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector02','spawn',219,228,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector02','tail',229,233,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector02','post',234,277,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector03','pre',276,277,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector03','change',278,278,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector03','clock',279,279,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector03','spawn',280,288,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector03','tail',289,290,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage01','Sector03','post',295,302,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector02','pre',448,449,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector02','change',450,450,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector02','clock',451,451,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector02','spawn',452,468,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector02','tail',469,473,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector03','pre',536,537,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector03','change',538,538,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector03','clock',539,539,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector03','spawn',540,556,'game_batch.tsv');
INSERT OR IGNORE INTO sector_frame_segment VALUES ('Ep01Stage02','Sector03','tail',557,561,'game_batch.tsv');
CREATE TABLE IF NOT EXISTS quest_frame_segment (quest_id TEXT NOT NULL,kind TEXT NOT NULL,frame_lo INTEGER NOT NULL,frame_hi INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT,PRIMARY KEY(quest_id,kind));
INSERT OR IGNORE INTO quest_frame_segment(quest_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage02_002','accept',385,385,'game_batch.tsv');
INSERT OR IGNORE INTO quest_frame_segment(quest_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage02_002','progress',481,481,'game_batch.tsv');
INSERT OR IGNORE INTO quest_frame_segment(quest_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage02_002','ready',483,483,'game_batch.tsv');
INSERT OR IGNORE INTO quest_frame_segment(quest_id,kind,frame_lo,frame_hi,source) VALUES ('Ep01Stage02_002','marks',386,386,'game_batch.tsv');

-- 2026-11-02 ISSUE-016 AY: this local guide queues MaxLevelWarning until the first inventory open.
CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY,suppress_notice INTEGER NOT NULL DEFAULT 0 CHECK(suppress_notice IN (0,1)),source TEXT NOT NULL);
INSERT OR IGNORE INTO ui_tutorial_notice_policy(tutorial_id,suppress_notice,source) VALUES('Tutorial_WorldBossPopup',1,'ISSUE-016 AY: captured UI log, first inventory open');

-- 2026-11-06 ISSUE-005: actual client guide reports are not tutorial-completion events.
CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL,tutorial_id TEXT NOT NULL,reported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,tutorial_id));
CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY,enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1)),source TEXT NOT NULL);
INSERT OR IGNORE INTO tutorial_progress_marker(tutorial_id,enabled,source) VALUES('ShowCharacterStoryPage',1,'ISSUE-005: actual CharacterPage SelectPlayerResult checks this completed marker');

-- 2026-11-06 ISSUE-014: configured unlock sources and per-character licenses survive every login.
CREATE TABLE IF NOT EXISTS gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,rule_value TEXT,source TEXT NOT NULL,PRIMARY KEY(stage_id,difficulty));
CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT NOT NULL,event TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(quest_id,event,stage_id,difficulty));
CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(class_code,stage_id,difficulty));
CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY,wire_value INTEGER NOT NULL UNIQUE,source TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,oid INTEGER NOT NULL,license_type INTEGER NOT NULL DEFAULT 0,source TEXT NOT NULL,granted_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,stage_id,difficulty),UNIQUE(oid));
CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,origin_village TEXT,entered_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP);
INSERT OR IGNORE INTO gameplay_setting VALUES('stage_license.level_unlock','true','2026-11-06 user-approved minimum-level unlock policy');
