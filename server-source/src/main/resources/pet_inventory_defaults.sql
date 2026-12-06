CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,name_cn TEXT NOT NULL,evidence TEXT);
INSERT OR IGNORE INTO inventory_tab_map VALUES(6,'PET','PET_TAB','宠物背包','2026-11-08 ISSUE-034: actual InventoryTabCategory.as PET_TAB/PET2_TAB=6; official F624#82-85 tab6 count32');
