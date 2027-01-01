/* 【模块职责】列出表与指针目标、优先次序和业务视图的定义。
 * 【上游入口与下游输出】限定在自有 SQLite 工程库的导入后重建，不修改 XML 基线。
 * 【线程模型与不变量】同一连接内提交对应关系；顺序保留来源优先级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用现有导入重放、关系回滚与可查询视图回归验证修改。
 */
package org.jfzr.data.sdb;

import java.util.List;

final class SdbRelationLayout {
  private SdbRelationLayout() {}

  static final List<String> CORE_TARGETS =
      List.of(
          "ItemInfo",
          "Npc",
          "NamedNpc",
          "ShopInfo",
          "LimitedNpcShopItemInfo",
          "SellItem",
          "Quest",
          "FixedNpcInfo",
          "FixedNpc",
          "StageInfo",
          "Sector",
          "Skill",
          "Buff",
          "ActionInfo",
          "EventOptionInfo",
          "CategoryDropInfo",
          "StatusDeltaInfo",
          "MasteryStatusInfo",
          "EquipmentSetInfo",
          "PetInfo",
          "CashOption",
          "CashOptionTable",
          "CinematicDialogInfo",
          "WarpGate",
          "StageIdExtendInfo",
          "TutorialInfo",
          "RaceInfo",
          "ItemOptionInfo",
          "ChangeHpInfo",
          "OverrideActionInfo",
          "FootprintEffectInfo",
          "ItemGrowthRatesInfo",
          "ImageBookInfo",
          "StarEngraveInfo",
          "TalismanInfo",
          "RandomEnhanceInfo",
          "BaseStatusOptionDetail",
          "EnhanceItemPotentialInfo",
          "State");
  static final List<Pointer> POINTERS =
      List.of(
          new Pointer(
              "FixedNpcInfo",
              "ShopId",
              "Shop_row_id",
              "Shop_table",
              List.of("NOSHOP"),
              List.<String[]>of(
                  new String[] {"ShopInfo", "Id", "z.IsCanonical = 1"},
                  new String[] {"LimitedNpcShopItemInfo", "Id"})),
          new Pointer(
              "LimitedNpcShopItemInfo",
              "Id",
              "Shop_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ShopInfo", "Id", "z.IsCanonical = 1"})),
          new Pointer(
              "ShopInfo",
              "SellItems_Id",
              "SellItems_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ShopInfo", "Id", "z.IsCanonical = 1"})),
          new Pointer(
              "CashOptionTable",
              "Id",
              "Item_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ItemInfo", "Id"})),
          new Pointer(
              "CashOptionTable",
              "CashOptionId",
              "CashOption_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"CashOption", "Id"})),
          new Pointer(
              "ExchangeItem",
              "ItemId",
              "Item_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ItemInfo", "Id"})),
          new Pointer(
              "ItemExchangeInfo",
              "Id",
              "Item_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ItemInfo", "Id"})),
          new Pointer(
              "SellItem",
              "OutputItemId",
              "OutputItem_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ItemInfo", "Id"})),
          new Pointer(
              "Quest",
              "AcceptNpc",
              "AcceptNpc_row_id",
              "AcceptNpc_table",
              List.of(),
              List.<String[]>of(
                  new String[] {"FixedNpcInfo", "Id"},
                  new String[] {"Npc", "Id"},
                  new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "Quest",
              "CompleteNpc",
              "CompleteNpc_row_id",
              "CompleteNpc_table",
              List.of(),
              List.<String[]>of(
                  new String[] {"FixedNpcInfo", "Id"},
                  new String[] {"Npc", "Id"},
                  new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "FixedNpc",
              "Id",
              "Info_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"FixedNpcInfo", "Id"})),
          new Pointer(
              "FixedNpcByQuest",
              "QuestId",
              "Quest_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"Quest", "Id"})),
          new Pointer(
              "NamedNpc",
              "BaseNpcId",
              "BaseNpc_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"})),
          new Pointer(
              "Npc",
              "BaseNpcId",
              "BaseNpc_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"})),
          new Pointer(
              "CreateNpc",
              "NpcId",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "NpcDropInfo",
              "Id",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "KillNpcInfo",
              "NpcId",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "NpcInfo",
              "NpcId",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "PopInfo",
              "NpcId",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "AdditionalNpcPopInfo",
              "Condition_DestroyedNpcId",
              "DestroyedNpc_row_id",
              "DestroyedNpc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "AdditionalNpcPopInfo",
              "EndCondition_DestroyedNpcId",
              "EndDestroyedNpc_row_id",
              "EndDestroyedNpc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new Pointer(
              "AdditionalNpcPopInfo",
              "Condition_AdditionalNpcPopQuestId",
              "ConditionQuest_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"Quest", "Id"})),
          new Pointer(
              "EventOptionInfo",
              "ActivateEffect_SummonFixedNpc_NpcId",
              "SummonFixedNpc_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"FixedNpcInfo", "Id"})),
          new Pointer(
              "FixedNpcInfo",
              "VillageId",
              "Village_row_id",
              null,
              List.of("All", "ALL"),
              List.<String[]>of(new String[] {"StageInfo", "Id"})),
          new Pointer(
              "InteractiveNpc",
              "Id",
              "Info_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"InteractiveNpcInfo", "Id"})),
          new Pointer(
              "KillNpcInfo",
              "DialogId",
              "Dialog_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"CinematicDialogInfo", "Id"})));
  static final List<ViewSpec> VIEWS =
      List.of(
          new ViewSpec(
              "v_shop",
              List.of("ShopInfo", "SellItem"),
              "CREATE VIEW v_shop AS\n  SELECT sp.row_id AS shop_row_id, sp.Id AS shop_id, sp.ShopType, sp.Region, sp.TargetVillage, sp.ArenaId,\n         sp.SellItems_Id, sp.SellItems_row_id,\n         (SELECT COUNT(*) FROM SellItem si WHERE si._parent_table = 'ShopInfo' AND CAST(si._parent_row_id AS INTEGER) = sp.row_id AND si.RowKind = 'GOODS') AS goods_count\n    FROM ShopInfo sp WHERE sp.IsCanonical = 1"),
          new ViewSpec(
              "v_shop_goods",
              List.of("SellItem", "ShopInfo", "ItemInfo"),
              "CREATE VIEW v_shop_goods AS\n  SELECT sp.Id AS shop_id, sp.ShopType, sp.Region, si.row_id AS sell_item_row_id, si.Id AS sell_item_id,\n         si.OutputItemId, it.Name_cn AS item_name_cn, it.Grade, it.ItemLevel,\n         si.Price_Gold, si.OutputItemStackCount, si.RequiredLevelRange, si.RequiredTierAttackPowerRange,\n         si.Probability, si.AppearStagesInfo_Stages, si.ItemCategory, si.VisibleClassType,\n         lim.LimitCount, lim.ResetDay, lim.IsAccount\n    FROM SellItem si\n    JOIN ShopInfo sp ON sp.row_id = si.Shop_row_id AND sp.IsCanonical = 1\n    LEFT JOIN ItemInfo it ON it.row_id = si.OutputItem_row_id\n    LEFT JOIN SellItem lim ON lim.SellItemRef_row_id = si.row_id\n   WHERE si.RowKind = 'GOODS'"),
          new ViewSpec(
              "v_shop_limit",
              List.of("SellItem", "LimitedNpcShopItemInfo", "ShopInfo", "ItemInfo"),
              "CREATE VIEW v_shop_limit AS\n  SELECT lim.row_id AS limit_row_id, l.Id AS limited_shop_id, lim.Shop_row_id, sp.Id AS shop_id,\n         lim.SellItemId, lim.SellItemRef_row_id, ref.OutputItemId, it.Name_cn AS item_name_cn, ref.Price_Gold,\n         lim.LimitCount, lim.ResetDay, lim.IsAccount\n    FROM SellItem lim\n    LEFT JOIN LimitedNpcShopItemInfo l ON l.row_id = CAST(lim._parent_row_id AS INTEGER)\n    LEFT JOIN ShopInfo sp ON sp.row_id = lim.Shop_row_id\n    LEFT JOIN SellItem ref ON ref.row_id = lim.SellItemRef_row_id\n    LEFT JOIN ItemInfo it ON it.row_id = ref.OutputItem_row_id\n   WHERE lim.RowKind = 'LIMIT'"),
          new ViewSpec(
              "v_npc_shop",
              List.of("FixedNpcInfo", "ShopInfo", "LimitedNpcShopItemInfo", "SellItem"),
              "CREATE VIEW v_npc_shop AS\n  SELECT f.row_id AS npc_row_id, f.Id AS npc_id, f.Name_cn AS npc_name, f.VillageId, f.ShopType,\n         f.ShopId AS shop_id_raw, f.Shop_table, f.Shop_row_id,\n         COALESCE(s.Id, l.Id) AS shop_id, COALESCE(s.ShopType, 'LIMITED') AS shop_type, s.Region,\n         CASE WHEN f.Shop_table = 'ShopInfo' THEN (SELECT COUNT(*) FROM SellItem si WHERE si._parent_table = 'ShopInfo' AND CAST(si._parent_row_id AS INTEGER) = f.Shop_row_id AND si.RowKind = 'GOODS') ELSE 0 END AS goods_count,\n         CASE WHEN f.Shop_table = 'LimitedNpcShopItemInfo' THEN (SELECT COUNT(*) FROM SellItem li WHERE li._parent_type = 'Apple::Sdb::LimitedNpcShopItemInfo' AND CAST(li._parent_row_id AS INTEGER) = f.Shop_row_id AND li.RowKind = 'LIMIT') ELSE 0 END AS limit_count\n    FROM FixedNpcInfo f\n    LEFT JOIN ShopInfo s ON f.Shop_table = 'ShopInfo' AND s.row_id = f.Shop_row_id\n    LEFT JOIN LimitedNpcShopItemInfo l ON f.Shop_table = 'LimitedNpcShopItemInfo' AND l.row_id = f.Shop_row_id\n   WHERE f.Shop_row_id IS NOT NULL"),
          new ViewSpec(
              "v_shop_item",
              List.of("SellItem", "ShopInfo", "ItemInfo"),
              "CREATE VIEW v_shop_item AS\n  SELECT si.row_id AS sell_item_row_id, sp.Id AS shop_id, sp.ShopType, sp.Region,\n         si.Id AS sell_item_id, si.OutputItemId, it.Name_cn AS item_name_cn,\n         si.Price_Gold, si.OutputItemStackCount, si.RequiredLevelRange, si.Probability\n    FROM SellItem si\n    JOIN ShopInfo sp ON sp.row_id = si.Shop_row_id AND sp.IsCanonical = 1\n    LEFT JOIN ItemInfo it ON it.row_id = si.OutputItem_row_id\n   WHERE si.RowKind = 'GOODS'"),
          new ViewSpec(
              "v_npc_shop_item",
              List.of("FixedNpcInfo", "SellItem", "ItemInfo"),
              "CREATE VIEW v_npc_shop_item AS\n  SELECT f.Id AS npc_id, f.Name_cn AS npc_name, f.VillageId, f.ShopType, f.Shop_table,\n         si.Id AS sell_item_id, si.OutputItemId, it.Name_cn AS item_name_cn, si.Price_Gold, si.RequiredLevelRange\n    FROM FixedNpcInfo f\n    JOIN SellItem si ON si.Shop_row_id = f.Shop_row_id AND si.RowKind = 'GOODS'\n    LEFT JOIN ItemInfo it ON it.row_id = si.OutputItem_row_id\n   WHERE f.Shop_row_id IS NOT NULL AND f.Shop_table = 'ShopInfo'"),
          new ViewSpec(
              "v_npc_shop_limit",
              List.of("FixedNpcInfo", "LimitedNpcShopItemInfo", "ShopInfo", "SellItem", "ItemInfo"),
              "CREATE VIEW v_npc_shop_limit AS\n  SELECT f.Id AS npc_id, f.Name_cn AS npc_name, l.Id AS limited_shop_id,\n         lim.SellItemId, lim.SellItemRef_row_id, ref.OutputItemId, it.Name_cn AS item_name_cn, ref.Price_Gold,\n         lim.LimitCount, lim.ResetDay, lim.IsAccount\n    FROM FixedNpcInfo f\n    JOIN LimitedNpcShopItemInfo l ON l.Id = CASE WHEN f.Shop_table = 'ShopInfo' THEN (SELECT s.Id FROM ShopInfo s WHERE s.row_id = f.Shop_row_id) ELSE (SELECT l2.Id FROM LimitedNpcShopItemInfo l2 WHERE l2.row_id = f.Shop_row_id) END\n    JOIN SellItem lim ON lim._parent_type = 'Apple::Sdb::LimitedNpcShopItemInfo' AND CAST(lim._parent_row_id AS INTEGER) = l.row_id AND lim.RowKind = 'LIMIT'\n    LEFT JOIN SellItem ref ON ref.row_id = lim.SellItemRef_row_id\n    LEFT JOIN ItemInfo it ON it.row_id = ref.OutputItem_row_id\n   WHERE f.Shop_row_id IS NOT NULL"),
          new ViewSpec(
              "v_cash_option_item",
              List.of("CashOptionTable", "ItemInfo", "CashOption"),
              "CREATE VIEW v_cash_option_item AS\n  SELECT c.Id AS item_id, i.Name_cn AS item_name_cn, i.Grade, i.ItemLevel,\n         c.CashOptionId, c.CashOption_row_id, o.Id AS cash_option_id\n    FROM CashOptionTable c\n    LEFT JOIN ItemInfo i ON i.row_id = c.Item_row_id\n    LEFT JOIN CashOption o ON o.row_id = c.CashOption_row_id"),
          new ViewSpec(
              "v_cash_option_status",
              List.of("CashOption", "CashOptionElement", "IncreaseStatus"),
              "CREATE VIEW v_cash_option_status AS\n  SELECT o.row_id AS cash_option_row_id, o.Id AS cash_option_id,\n         e.row_id AS element_row_id, e.\"Index\" AS element_index,\n         e.Name AS element_name, e.EventOptionIds AS event_option_ids,\n         s.Id AS status_key, s.IncreaseType AS increase_type, s.Value AS status_value\n    FROM CashOption o\n    JOIN CashOptionElement e ON e._parent_table = 'CashOption' AND CAST(e._parent_row_id AS INTEGER) = o.row_id\n    LEFT JOIN IncreaseStatus s ON s._parent_table = 'CashOptionElement' AND CAST(s._parent_row_id AS INTEGER) = e.row_id"),
          new ViewSpec(
              "v_item_exchange",
              List.of("ItemExchangeInfo", "ExchangeItem", "ItemInfo"),
              "CREATE VIEW v_item_exchange AS\n  SELECT x.Id AS exchange_id, e.ItemId, i.Name_cn AS item_name_cn, e.Count, e.TakeOldItemProperty\n    FROM ItemExchangeInfo x\n    JOIN ExchangeItem e ON e._parent_table = 'ItemExchangeInfo' AND CAST(e._parent_row_id AS INTEGER) = x.row_id\n    LEFT JOIN ItemInfo i ON i.row_id = e.Item_row_id"),
          new ViewSpec(
              "v_npc",
              List.of("Npc", "NamedNpc"),
              "CREATE VIEW v_npc AS\n  SELECT 'Npc' AS npc_table, row_id, Id AS npc_id, Name, Name_cn, NickName_cn, Rank, Level, BaseNpcId, BaseNpc_row_id FROM Npc\n  UNION ALL\n  SELECT 'NamedNpc', row_id, Id, Name, Name_cn, NickName_cn, Rank, NULL, BaseNpcId, BaseNpc_row_id FROM NamedNpc"),
          new ViewSpec(
              "v_npc_quest",
              List.of("Quest", "FixedNpcInfo", "Npc", "NamedNpc"),
              "CREATE VIEW v_npc_quest AS\n  SELECT 'ACCEPT' AS role, q.AcceptNpc_table AS npc_table, q.AcceptNpc_row_id AS npc_row_id, q.AcceptNpc AS npc_id,\n         COALESCE((SELECT Name_cn FROM FixedNpcInfo WHERE q.AcceptNpc_table = 'FixedNpcInfo' AND row_id = q.AcceptNpc_row_id),\n                  (SELECT Name_cn FROM Npc WHERE q.AcceptNpc_table = 'Npc' AND row_id = q.AcceptNpc_row_id),\n                  (SELECT Name_cn FROM NamedNpc WHERE q.AcceptNpc_table = 'NamedNpc' AND row_id = q.AcceptNpc_row_id)) AS npc_name,\n         q.row_id AS quest_row_id, q.Id AS quest_id, q.MainTitle_cn, q.Level, q.Category, q.StageIds\n    FROM Quest q WHERE q.AcceptNpc_row_id IS NOT NULL\n  UNION ALL\n  SELECT 'COMPLETE', q.CompleteNpc_table, q.CompleteNpc_row_id, q.CompleteNpc,\n         COALESCE((SELECT Name_cn FROM FixedNpcInfo WHERE q.CompleteNpc_table = 'FixedNpcInfo' AND row_id = q.CompleteNpc_row_id),\n                  (SELECT Name_cn FROM Npc WHERE q.CompleteNpc_table = 'Npc' AND row_id = q.CompleteNpc_row_id),\n                  (SELECT Name_cn FROM NamedNpc WHERE q.CompleteNpc_table = 'NamedNpc' AND row_id = q.CompleteNpc_row_id)),\n         q.row_id, q.Id, q.MainTitle_cn, q.Level, q.Category, q.StageIds\n    FROM Quest q WHERE q.CompleteNpc_row_id IS NOT NULL"),
          new ViewSpec(
              "v_npc_village",
              List.of("FixedNpcInfo", "StageInfo"),
              "CREATE VIEW v_npc_village AS\n  SELECT f.Id AS npc_id, f.Name_cn AS npc_name, f.VillageId, f.Village_row_id, s.Name_cn AS village_name\n    FROM FixedNpcInfo f LEFT JOIN StageInfo s ON s.row_id = f.Village_row_id\n   WHERE f.Village_row_id IS NOT NULL"),
          new ViewSpec(
              "v_interactive_npc",
              List.of("InteractiveNpc", "InteractiveNpcInfo"),
              "CREATE VIEW v_interactive_npc AS\n  SELECT x.row_id, x.Id AS npc_id, i.Name_cn AS npc_name, x._parent_table AS parent_table, x._parent_row_id AS parent_row_id\n    FROM InteractiveNpc x LEFT JOIN InteractiveNpcInfo i ON i.row_id = x.Info_row_id"),
          new ViewSpec(
              "v_npc_drop",
              List.of("NpcDropInfo", "Npc", "NamedNpc"),
              "CREATE VIEW v_npc_drop AS\n  SELECT d.row_id AS drop_row_id, d.Id AS npc_id, d.Npc_table, d.Npc_row_id,\n         d.ItemDropInfo_DropByType, d.ItemDropInfo_ItemDropCount, d.CategoryDropInfoIds, d.IsIndividualDrop,\n         COALESCE(n.Name_cn, m.Name_cn) AS npc_name\n    FROM NpcDropInfo d\n    LEFT JOIN Npc n ON d.Npc_table = 'Npc' AND n.row_id = d.Npc_row_id\n    LEFT JOIN NamedNpc m ON d.Npc_table = 'NamedNpc' AND m.row_id = d.Npc_row_id"),
          new ViewSpec(
              "v_stage_npc",
              List.of("StageInfo", "Sector", "FixedNpc", "FixedNpcInfo"),
              "CREATE VIEW v_stage_npc AS\n  SELECT st.Id AS stage_id, st.Name_cn AS stage_name, sec.Id AS sector_id,\n         fn.Id AS npc_id, fi.Name_cn AS npc_name, fn._ordinal AS sector_ordinal, fi.ShopId, fi.VillageId\n    FROM StageInfo st\n    JOIN Sector sec ON sec._parent_type = 'Apple::Sdb::StageInfo' AND sec._parent_row_id = st.row_id\n    JOIN FixedNpc fn ON fn._parent_type = 'Apple::Sdb::Sector' AND fn._parent_row_id = sec.row_id\n    LEFT JOIN FixedNpcInfo fi ON fi.row_id = fn.Info_row_id"));

  record ViewSpec(String name, List<String> requiredTables, String sql) {}

  record Pointer(
      String table,
      String column,
      String as,
      String tableAs,
      List<String> ignore,
      List<String[]> lookups) {}

}
