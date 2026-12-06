-- ISSUE-029: quest reward events gate all auxiliary writes in the same transaction as items/XP.
CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,UNIQUE(character_id,title_id));
CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,status_key TEXT NOT NULL,value INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,status_key));
CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER NOT NULL,equip_part TEXT NOT NULL,source_quest TEXT NOT NULL,PRIMARY KEY(character_id,equip_part));
CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY,wire_value INTEGER NOT NULL,source TEXT NOT NULL);
INSERT OR IGNORE INTO quest_equip_part_enum VALUES('DICE',19,'JFZR.exe 0236E7C0 native EquipPart initializer');
INSERT OR IGNORE INTO quest_equip_part_enum VALUES('BELT',20,'JFZR.exe 0236E7C0 native EquipPart initializer');
INSERT OR IGNORE INTO quest_equip_part_enum VALUES('BELTACC',21,'JFZR.exe 0236E7C0 native EquipPart initializer');
