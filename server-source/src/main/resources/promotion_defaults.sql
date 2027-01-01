CREATE TABLE IF NOT EXISTS character_class_change(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,old_class TEXT NOT NULL,new_class TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,quest_id));
CREATE TABLE IF NOT EXISTS promotion_local_npc(quest_id TEXT NOT NULL,stage_id TEXT NOT NULL,npc_id TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(quest_id,stage_id,npc_id));
CREATE TABLE IF NOT EXISTS promotion_trial_mentor(stage_id TEXT NOT NULL,npc_id TEXT NOT NULL,trainer_id TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(stage_id,npc_id,trainer_id));
CREATE TABLE IF NOT EXISTS character_promotion_skill_backup(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,skill_id TEXT NOT NULL,level INTEGER NOT NULL,source TEXT NOT NULL,slot_order INTEGER,PRIMARY KEY(character_id,quest_id,skill_id));
CREATE TABLE IF NOT EXISTS character_promotion_sp_backup(character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,before_sp INTEGER NOT NULL,after_sp INTEGER NOT NULL,PRIMARY KEY(character_id,quest_id));
CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT NOT NULL,slot INTEGER NOT NULL,skill_id TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(class_id,slot));
INSERT OR IGNORE INTO gameplay_setting VALUES('promotion.skill_tab_index','0','2026-11-08 ISSUE-031: live PlayerInfo.SelectedSkillTabIndex@294=0; capture SetSkill template incorrectly targets tab8');
INSERT OR IGNORE INTO gameplay_setting VALUES('quest.promotion_required_message','请先完成角色转职，再继续一键完成主线任务。请从技能页面的转职入口进入对应试炼，并与试炼导师对话完成转职任务。','2026-11-08 user request');
CREATE INDEX IF NOT EXISTS idx_p23_npc_promotion_action ON Npc(ActionListId,Id);
