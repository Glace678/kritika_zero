-- ISSUE-029: retain complete canonical trees; the old flat importer loses all but the first map pair.
CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT NOT NULL,level INTEGER NOT NULL,definition_xml TEXT NOT NULL,source TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS quest_reward_by_level(level INTEGER PRIMARY KEY,exp INTEGER NOT NULL,gold INTEGER NOT NULL,source TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS character_quest_reward_event(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,event TEXT NOT NULL,cycle TEXT NOT NULL,selected_item TEXT NOT NULL DEFAULT '',created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,quest_id,event,cycle));
CREATE TABLE IF NOT EXISTS character_quest_counter(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,kind TEXT NOT NULL,target TEXT NOT NULL,required_count INTEGER NOT NULL,remaining_count INTEGER NOT NULL,PRIMARY KEY(character_id,quest_id,kind,target));
INSERT OR IGNORE INTO gameplay_setting VALUES('quest.batch_main_level_gap','1','2026-11-07 user: level 75 may complete level 1-74 main quests');
