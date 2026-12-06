CREATE TABLE IF NOT EXISTS legacy_equipment_alias (legacy_id INTEGER PRIMARY KEY,item_id TEXT NOT NULL,source TEXT NOT NULL);
INSERT OR IGNORE INTO legacy_equipment_alias VALUES (336922,'Default_Equip_GUN','retained-equipment-migration');
INSERT OR IGNORE INTO legacy_equipment_alias VALUES (337028,'Default_Equip_KNIFE','retained-equipment-migration');
INSERT OR IGNORE INTO legacy_equipment_alias VALUES (337124,'Default_Equip_SPEAR','retained-equipment-migration');
INSERT OR IGNORE INTO legacy_equipment_alias VALUES (337029,'Default_Equip_DUELBLADE','retained-equipment-migration');
INSERT OR IGNORE INTO weapon_display_config(equip_id,panel_attack_power,source) VALUES (71916,44000,'user-confirmed weapon panel');
