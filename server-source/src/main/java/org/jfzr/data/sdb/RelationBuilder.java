/*
 * 【模块职责】在已导入静态表上重建父级、引用和业务视图。
 * 【上游入口与下游输出】Bootstrap 与 ServerEntry 运行 build，返回各类补齐数量。
 * 【线程模型与不变量】分类构建分批事务；单视图替换原子，某个视图失败不代表前序全部回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺目标表、冲突 Id 和无法建立视图反例，不能把日志当完整性证明。
 */
package org.jfzr.data.sdb;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RelationBuilder {
  private static final Logger log = LoggerFactory.getLogger(RelationBuilder.class);
  private static final String TYPE_MAP = "sdb_type_map";
  private static final List<String> CORE_TARGETS =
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
  private static final List<RelationBuilder.Pointer> POINTERS =
      List.of(
          new RelationBuilder.Pointer(
              "FixedNpcInfo",
              "ShopId",
              "Shop_row_id",
              "Shop_table",
              List.of("NOSHOP"),
              List.<String[]>of(
                  new String[] {"ShopInfo", "Id", "z.IsCanonical = 1"},
                  new String[] {"LimitedNpcShopItemInfo", "Id"})),
          new RelationBuilder.Pointer(
              "LimitedNpcShopItemInfo",
              "Id",
              "Shop_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ShopInfo", "Id", "z.IsCanonical = 1"})),
          new RelationBuilder.Pointer(
              "ShopInfo",
              "SellItems_Id",
              "SellItems_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ShopInfo", "Id", "z.IsCanonical = 1"})),
          new RelationBuilder.Pointer(
              "CashOptionTable",
              "Id",
              "Item_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ItemInfo", "Id"})),
          new RelationBuilder.Pointer(
              "CashOptionTable",
              "CashOptionId",
              "CashOption_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"CashOption", "Id"})),
          new RelationBuilder.Pointer(
              "ExchangeItem",
              "ItemId",
              "Item_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ItemInfo", "Id"})),
          new RelationBuilder.Pointer(
              "ItemExchangeInfo",
              "Id",
              "Item_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ItemInfo", "Id"})),
          new RelationBuilder.Pointer(
              "SellItem",
              "OutputItemId",
              "OutputItem_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"ItemInfo", "Id"})),
          new RelationBuilder.Pointer(
              "Quest",
              "AcceptNpc",
              "AcceptNpc_row_id",
              "AcceptNpc_table",
              List.of(),
              List.<String[]>of(
                  new String[] {"FixedNpcInfo", "Id"},
                  new String[] {"Npc", "Id"},
                  new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "Quest",
              "CompleteNpc",
              "CompleteNpc_row_id",
              "CompleteNpc_table",
              List.of(),
              List.<String[]>of(
                  new String[] {"FixedNpcInfo", "Id"},
                  new String[] {"Npc", "Id"},
                  new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "FixedNpc",
              "Id",
              "Info_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"FixedNpcInfo", "Id"})),
          new RelationBuilder.Pointer(
              "FixedNpcByQuest",
              "QuestId",
              "Quest_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"Quest", "Id"})),
          new RelationBuilder.Pointer(
              "NamedNpc",
              "BaseNpcId",
              "BaseNpc_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"})),
          new RelationBuilder.Pointer(
              "Npc",
              "BaseNpcId",
              "BaseNpc_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"})),
          new RelationBuilder.Pointer(
              "CreateNpc",
              "NpcId",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "NpcDropInfo",
              "Id",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "KillNpcInfo",
              "NpcId",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "NpcInfo",
              "NpcId",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "PopInfo",
              "NpcId",
              "Npc_row_id",
              "Npc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "AdditionalNpcPopInfo",
              "Condition_DestroyedNpcId",
              "DestroyedNpc_row_id",
              "DestroyedNpc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "AdditionalNpcPopInfo",
              "EndCondition_DestroyedNpcId",
              "EndDestroyedNpc_row_id",
              "EndDestroyedNpc_table",
              List.of(),
              List.<String[]>of(new String[] {"Npc", "Id"}, new String[] {"NamedNpc", "Id"})),
          new RelationBuilder.Pointer(
              "AdditionalNpcPopInfo",
              "Condition_AdditionalNpcPopQuestId",
              "ConditionQuest_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"Quest", "Id"})),
          new RelationBuilder.Pointer(
              "EventOptionInfo",
              "ActivateEffect_SummonFixedNpc_NpcId",
              "SummonFixedNpc_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"FixedNpcInfo", "Id"})),
          new RelationBuilder.Pointer(
              "FixedNpcInfo",
              "VillageId",
              "Village_row_id",
              null,
              List.of("All", "ALL"),
              List.<String[]>of(new String[] {"StageInfo", "Id"})),
          new RelationBuilder.Pointer(
              "InteractiveNpc",
              "Id",
              "Info_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"InteractiveNpcInfo", "Id"})),
          new RelationBuilder.Pointer(
              "KillNpcInfo",
              "DialogId",
              "Dialog_row_id",
              null,
              List.of(),
              List.<String[]>of(new String[] {"CinematicDialogInfo", "Id"})));
  private static final String[][] VIEWS =
      new String[][] {
        {
          "v_shop",
          "CREATE VIEW v_shop AS\n  SELECT sp.row_id AS shop_row_id, sp.Id AS shop_id, sp.ShopType, sp.Region, sp.TargetVillage, sp.ArenaId,\n         sp.SellItems_Id, sp.SellItems_row_id,\n         (SELECT COUNT(*) FROM SellItem si WHERE si._parent_table = 'ShopInfo' AND CAST(si._parent_row_id AS INTEGER) = sp.row_id AND si.RowKind = 'GOODS') AS goods_count\n    FROM ShopInfo sp WHERE sp.IsCanonical = 1"
        },
        {
          "v_shop_goods",
          "CREATE VIEW v_shop_goods AS\n  SELECT sp.Id AS shop_id, sp.ShopType, sp.Region, si.row_id AS sell_item_row_id, si.Id AS sell_item_id,\n         si.OutputItemId, it.Name_cn AS item_name_cn, it.Grade, it.ItemLevel,\n         si.Price_Gold, si.OutputItemStackCount, si.RequiredLevelRange, si.RequiredTierAttackPowerRange,\n         si.Probability, si.AppearStagesInfo_Stages, si.ItemCategory, si.VisibleClassType,\n         lim.LimitCount, lim.ResetDay, lim.IsAccount\n    FROM SellItem si\n    JOIN ShopInfo sp ON sp.row_id = si.Shop_row_id AND sp.IsCanonical = 1\n    LEFT JOIN ItemInfo it ON it.row_id = si.OutputItem_row_id\n    LEFT JOIN SellItem lim ON lim.SellItemRef_row_id = si.row_id\n   WHERE si.RowKind = 'GOODS'"
        },
        {
          "v_shop_limit",
          "CREATE VIEW v_shop_limit AS\n  SELECT lim.row_id AS limit_row_id, l.Id AS limited_shop_id, lim.Shop_row_id, sp.Id AS shop_id,\n         lim.SellItemId, lim.SellItemRef_row_id, ref.OutputItemId, it.Name_cn AS item_name_cn, ref.Price_Gold,\n         lim.LimitCount, lim.ResetDay, lim.IsAccount\n    FROM SellItem lim\n    LEFT JOIN LimitedNpcShopItemInfo l ON l.row_id = CAST(lim._parent_row_id AS INTEGER)\n    LEFT JOIN ShopInfo sp ON sp.row_id = lim.Shop_row_id\n    LEFT JOIN SellItem ref ON ref.row_id = lim.SellItemRef_row_id\n    LEFT JOIN ItemInfo it ON it.row_id = ref.OutputItem_row_id\n   WHERE lim.RowKind = 'LIMIT'"
        },
        {
          "v_npc_shop",
          "CREATE VIEW v_npc_shop AS\n  SELECT f.row_id AS npc_row_id, f.Id AS npc_id, f.Name_cn AS npc_name, f.VillageId, f.ShopType,\n         f.ShopId AS shop_id_raw, f.Shop_table, f.Shop_row_id,\n         COALESCE(s.Id, l.Id) AS shop_id, COALESCE(s.ShopType, 'LIMITED') AS shop_type, s.Region,\n         CASE WHEN f.Shop_table = 'ShopInfo' THEN (SELECT COUNT(*) FROM SellItem si WHERE si._parent_table = 'ShopInfo' AND CAST(si._parent_row_id AS INTEGER) = f.Shop_row_id AND si.RowKind = 'GOODS') ELSE 0 END AS goods_count,\n         CASE WHEN f.Shop_table = 'LimitedNpcShopItemInfo' THEN (SELECT COUNT(*) FROM SellItem li WHERE li._parent_type = 'Apple::Sdb::LimitedNpcShopItemInfo' AND CAST(li._parent_row_id AS INTEGER) = f.Shop_row_id AND li.RowKind = 'LIMIT') ELSE 0 END AS limit_count\n    FROM FixedNpcInfo f\n    LEFT JOIN ShopInfo s ON f.Shop_table = 'ShopInfo' AND s.row_id = f.Shop_row_id\n    LEFT JOIN LimitedNpcShopItemInfo l ON f.Shop_table = 'LimitedNpcShopItemInfo' AND l.row_id = f.Shop_row_id\n   WHERE f.Shop_row_id IS NOT NULL"
        },
        {
          "v_shop_item",
          "CREATE VIEW v_shop_item AS\n  SELECT si.row_id AS sell_item_row_id, sp.Id AS shop_id, sp.ShopType, sp.Region,\n         si.Id AS sell_item_id, si.OutputItemId, it.Name_cn AS item_name_cn,\n         si.Price_Gold, si.OutputItemStackCount, si.RequiredLevelRange, si.Probability\n    FROM SellItem si\n    JOIN ShopInfo sp ON sp.row_id = si.Shop_row_id AND sp.IsCanonical = 1\n    LEFT JOIN ItemInfo it ON it.row_id = si.OutputItem_row_id\n   WHERE si.RowKind = 'GOODS'"
        },
        {
          "v_npc_shop_item",
          "CREATE VIEW v_npc_shop_item AS\n  SELECT f.Id AS npc_id, f.Name_cn AS npc_name, f.VillageId, f.ShopType, f.Shop_table,\n         si.Id AS sell_item_id, si.OutputItemId, it.Name_cn AS item_name_cn, si.Price_Gold, si.RequiredLevelRange\n    FROM FixedNpcInfo f\n    JOIN SellItem si ON si.Shop_row_id = f.Shop_row_id AND si.RowKind = 'GOODS'\n    LEFT JOIN ItemInfo it ON it.row_id = si.OutputItem_row_id\n   WHERE f.Shop_row_id IS NOT NULL AND f.Shop_table = 'ShopInfo'"
        },
        {
          "v_npc_shop_limit",
          "CREATE VIEW v_npc_shop_limit AS\n  SELECT f.Id AS npc_id, f.Name_cn AS npc_name, l.Id AS limited_shop_id,\n         lim.SellItemId, lim.SellItemRef_row_id, ref.OutputItemId, it.Name_cn AS item_name_cn, ref.Price_Gold,\n         lim.LimitCount, lim.ResetDay, lim.IsAccount\n    FROM FixedNpcInfo f\n    JOIN LimitedNpcShopItemInfo l ON l.Id = CASE WHEN f.Shop_table = 'ShopInfo' THEN (SELECT s.Id FROM ShopInfo s WHERE s.row_id = f.Shop_row_id) ELSE (SELECT l2.Id FROM LimitedNpcShopItemInfo l2 WHERE l2.row_id = f.Shop_row_id) END\n    JOIN SellItem lim ON lim._parent_type = 'Apple::Sdb::LimitedNpcShopItemInfo' AND CAST(lim._parent_row_id AS INTEGER) = l.row_id AND lim.RowKind = 'LIMIT'\n    LEFT JOIN SellItem ref ON ref.row_id = lim.SellItemRef_row_id\n    LEFT JOIN ItemInfo it ON it.row_id = ref.OutputItem_row_id\n   WHERE f.Shop_row_id IS NOT NULL"
        },
        {
          "v_cash_option_item",
          "CREATE VIEW v_cash_option_item AS\n  SELECT c.Id AS item_id, i.Name_cn AS item_name_cn, i.Grade, i.ItemLevel,\n         c.CashOptionId, c.CashOption_row_id, o.Id AS cash_option_id\n    FROM CashOptionTable c\n    LEFT JOIN ItemInfo i ON i.row_id = c.Item_row_id\n    LEFT JOIN CashOption o ON o.row_id = c.CashOption_row_id"
        },
        {
          "v_item_exchange",
          "CREATE VIEW v_item_exchange AS\n  SELECT x.Id AS exchange_id, e.ItemId, i.Name_cn AS item_name_cn, e.Count, e.TakeOldItemProperty\n    FROM ItemExchangeInfo x\n    JOIN ExchangeItem e ON e._parent_table = 'ItemExchangeInfo' AND CAST(e._parent_row_id AS INTEGER) = x.row_id\n    LEFT JOIN ItemInfo i ON i.row_id = e.Item_row_id"
        },
        {
          "v_npc",
          "CREATE VIEW v_npc AS\n  SELECT 'Npc' AS npc_table, row_id, Id AS npc_id, Name, Name_cn, NickName_cn, Rank, Level, BaseNpcId, BaseNpc_row_id FROM Npc\n  UNION ALL\n  SELECT 'NamedNpc', row_id, Id, Name, Name_cn, NickName_cn, Rank, NULL, BaseNpcId, BaseNpc_row_id FROM NamedNpc"
        },
        {
          "v_npc_quest",
          "CREATE VIEW v_npc_quest AS\n  SELECT 'ACCEPT' AS role, q.AcceptNpc_table AS npc_table, q.AcceptNpc_row_id AS npc_row_id, q.AcceptNpc AS npc_id,\n         COALESCE((SELECT Name_cn FROM FixedNpcInfo WHERE q.AcceptNpc_table = 'FixedNpcInfo' AND row_id = q.AcceptNpc_row_id),\n                  (SELECT Name_cn FROM Npc WHERE q.AcceptNpc_table = 'Npc' AND row_id = q.AcceptNpc_row_id),\n                  (SELECT Name_cn FROM NamedNpc WHERE q.AcceptNpc_table = 'NamedNpc' AND row_id = q.AcceptNpc_row_id)) AS npc_name,\n         q.row_id AS quest_row_id, q.Id AS quest_id, q.MainTitle_cn, q.Level, q.Category, q.StageIds\n    FROM Quest q WHERE q.AcceptNpc_row_id IS NOT NULL\n  UNION ALL\n  SELECT 'COMPLETE', q.CompleteNpc_table, q.CompleteNpc_row_id, q.CompleteNpc,\n         COALESCE((SELECT Name_cn FROM FixedNpcInfo WHERE q.CompleteNpc_table = 'FixedNpcInfo' AND row_id = q.CompleteNpc_row_id),\n                  (SELECT Name_cn FROM Npc WHERE q.CompleteNpc_table = 'Npc' AND row_id = q.CompleteNpc_row_id),\n                  (SELECT Name_cn FROM NamedNpc WHERE q.CompleteNpc_table = 'NamedNpc' AND row_id = q.CompleteNpc_row_id)),\n         q.row_id, q.Id, q.MainTitle_cn, q.Level, q.Category, q.StageIds\n    FROM Quest q WHERE q.CompleteNpc_row_id IS NOT NULL"
        },
        {
          "v_npc_village",
          "CREATE VIEW v_npc_village AS\n  SELECT f.Id AS npc_id, f.Name_cn AS npc_name, f.VillageId, f.Village_row_id, s.Name_cn AS village_name\n    FROM FixedNpcInfo f LEFT JOIN StageInfo s ON s.row_id = f.Village_row_id\n   WHERE f.Village_row_id IS NOT NULL"
        },
        {
          "v_interactive_npc",
          "CREATE VIEW v_interactive_npc AS\n  SELECT x.row_id, x.Id AS npc_id, i.Name_cn AS npc_name, x._parent_table AS parent_table, x._parent_row_id AS parent_row_id\n    FROM InteractiveNpc x LEFT JOIN InteractiveNpcInfo i ON i.row_id = x.Info_row_id"
        },
        {
          "v_npc_drop",
          "CREATE VIEW v_npc_drop AS\n  SELECT d.row_id AS drop_row_id, d.Id AS npc_id, d.Npc_table, d.Npc_row_id,\n         d.ItemDropInfo_DropByType, d.ItemDropInfo_ItemDropCount, d.CategoryDropInfoIds, d.IsIndividualDrop,\n         COALESCE(n.Name_cn, m.Name_cn) AS npc_name\n    FROM NpcDropInfo d\n    LEFT JOIN Npc n ON d.Npc_table = 'Npc' AND n.row_id = d.Npc_row_id\n    LEFT JOIN NamedNpc m ON d.Npc_table = 'NamedNpc' AND m.row_id = d.Npc_row_id"
        },
        {
          "v_stage_npc",
          "CREATE VIEW v_stage_npc AS\n  SELECT st.Id AS stage_id, st.Name_cn AS stage_name, sec.Id AS sector_id,\n         fn.Id AS npc_id, fi.Name_cn AS npc_name, fn._ordinal AS sector_ordinal, fi.ShopId, fi.VillageId\n    FROM StageInfo st\n    JOIN Sector sec ON sec._parent_type = 'Apple::Sdb::StageInfo' AND sec._parent_row_id = st.row_id\n    JOIN FixedNpc fn ON fn._parent_type = 'Apple::Sdb::Sector' AND fn._parent_row_id = sec.row_id\n    LEFT JOIN FixedNpcInfo fi ON fi.row_id = fn.Info_row_id"
        }
      };
  private final Database db;

  public RelationBuilder(Database inputDb) {
    this.db = inputDb;
  }

  public RelationBuilder.Report build() {
    long currentTimeMillis = System.currentTimeMillis();
    int[] numbers = new int[] {0, 0};
    int[] currentNumbers = new int[] {0};
    long[] ids = new long[] {0L};
    int number = 0;
    int currentNumber = 0;

    try {
      this.buildParentTable(numbers);
    } catch (Exception failure) {
      log.warn("\u91cd\u5efa\u7236\u952e\u5931\u8d25: {}", failure.toString());
    }

    try {
      this.buildDerived();
    } catch (Exception currentFailure) {
      log.warn("\u91cd\u5efa\u6d3e\u751f\u5217\u5931\u8d25: {}", currentFailure.toString());
    }

    try (Connection connection = this.db.open()) {
      number = this.indexIds(connection);
      currentNumbers[0] = POINTERS.size();

      for (RelationBuilder.Pointer pointer : POINTERS) {
        try {
          ids[0] += this.fillPointer(connection, pointer);
        } catch (Exception localFailure) {
          log.debug(
              "\u6307\u9488 {} \u5931\u8d25: {}",
              pointer.table() + "." + pointer.column(),
              localFailure.toString());
        }
      }
    } catch (Exception failure2) {
      log.warn("\u91cd\u5efa\u5916\u952e/\u7d22\u5f15\u5931\u8d25: {}", failure2.toString());
    }

    try {
      ids[0] += this.buildContextualSellItem();
    } catch (Exception failure3) {
      log.warn(
          "\u91cd\u5efa\u5546\u54c1\u4e0a\u4e0b\u6587\u6307\u9488\u5931\u8d25: {}",
          failure3.toString());
    }

    try (Connection currentConnection = this.db.open()) {
      for (String[] parts : VIEWS) {
        try {
          replaceView(currentConnection, parts[0], parts[1]);
          currentNumber++;
        } catch (Exception failure4) {
          log.warn("\u89c6\u56fe {} \u521b\u5efa\u5931\u8d25: {}", parts[0], failure4.toString());
        }
      }
    } catch (Exception failure5) {
      log.warn("\u91cd\u5efa\u89c6\u56fe\u5931\u8d25: {}", failure5.toString());
    }

    RelationBuilder.Report report =
        new RelationBuilder.Report(
            numbers[0], numbers[1], currentNumbers[0], ids[0], number, currentNumber);
    log.info(
        "\u5173\u7cfb\u91cd\u5efa\u5b8c\u6210\uff1a{}\uff08{} ms\uff09",
        report,
        System.currentTimeMillis() - currentTimeMillis);
    return report;
  }

  private static void replaceView(Connection connection, String name, String definition)
      throws SQLException {
    try (var tx = new org.jfzr.feature.WriteTxn(connection);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("DROP VIEW IF EXISTS " + quote(name));
      statement.executeUpdate(definition);
      tx.commit();
    }
  }

  private void buildParentTable(int[] numbers) throws Exception {
    try (Connection connection = this.db.open()) {
      connection.setAutoCommit(false);

      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(
            "CREATE TABLE IF NOT EXISTS sdb_type_map (parent_type TEXT PRIMARY KEY, table_name TEXT)");
      }

      List entries = tablesWithColumns(connection, "_parent_type", "_parent_row_id");
      LinkedHashSet members = new LinkedHashSet();

      for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
        try (Statement currentStatement = connection.createStatement();
            ResultSet rows =
                currentStatement.executeQuery(
                    "SELECT DISTINCT _parent_type FROM "
                        + quote(text)
                        + " WHERE _parent_type IS NOT NULL AND _parent_type <> ''"); ) {
          while (rows.next()) {
            members.add(rows.getString(1));
          }
        }
      }

      try (PreparedStatement insertSdbTypeMap =
          connection.prepareStatement(
              "INSERT INTO sdb_type_map(parent_type, table_name) VALUES (?,?) ON CONFLICT(parent_type) DO UPDATE SET table_name=excluded.table_name")) {
        for (String currentText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
          insertSdbTypeMap.setString(1, currentText);
          insertSdbTypeMap.setString(2, SdbImporter.tableNameOf(currentText, "?"));
          insertSdbTypeMap.addBatch();
        }

        insertSdbTypeMap.executeBatch();
      }

      for (String localText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
        List currentEntries = columnsOf(connection, localText);
        if (!currentEntries.contains("_parent_table")) {
          try (Statement localStatement = connection.createStatement()) {
            localStatement.executeUpdate(
                "ALTER TABLE " + quote(localText) + " ADD COLUMN _parent_table TEXT");
          }

          numbers[0]++;
        }

        long currentScalar =
            scalar(
                connection,
                "SELECT COUNT(*) FROM "
                    + quote(localText)
                    + " WHERE _parent_row_id IS NOT NULL AND _parent_row_id NOT IN ('0','')");
        if (currentScalar != 0L) {
          try (Statement statement2 = connection.createStatement()) {
            // Existing parent mappings may be curated; fill only newly imported, unresolved
            // children.
            statement2.executeUpdate(
                "UPDATE "
                    + quote(localText)
                    + " SET _parent_table=(SELECT m.table_name FROM sdb_type_map m WHERE m.parent_type="
                    + quote(localText)
                    + "._parent_type) WHERE _parent_table IS NULL AND _parent_row_id IS NOT NULL"
                    + " AND _parent_row_id NOT IN ('0','') AND EXISTS(SELECT 1 FROM sdb_type_map m WHERE m.parent_type="
                    + quote(localText)
                    + "._parent_type)");
            statement2.executeUpdate(
                "CREATE INDEX IF NOT EXISTS "
                    + quote("idx_" + localText + "_parent")
                    + " ON "
                    + quote(localText)
                    + " (_parent_table, _parent_row_id)");
            numbers[1]++;
          }
        }
      }

      connection.commit();
    }
  }

  private void buildDerived() throws Exception {
    try (Connection connection = this.db.open()) {
      connection.setAutoCommit(false);
      if (tableExists(connection, "ShopInfo")) {
        addColumn(connection, "ShopInfo", "Region", "TEXT");
        addColumn(connection, "ShopInfo", "IsCanonical", "INTEGER");

        try (Statement statement = connection.createStatement()) {
          statement.executeUpdate(
              "UPDATE ShopInfo SET Region = CASE WHEN src_file LIKE '%_CN%' THEN 'CN' ELSE 'BASE' END");
          statement.executeUpdate("UPDATE ShopInfo SET IsCanonical = 0");
        }

        new LinkedHashMap();
        ArrayList entries = new ArrayList();

        try (Statement currentStatement = connection.createStatement();
            ResultSet rows =
                currentStatement.executeQuery(
                    "SELECT row_id, Id FROM ShopInfo ORDER BY Id, (src_file LIKE '%_CN%') DESC, row_id"); ) {
          HashSet members = new HashSet();

          while (rows.next()) {
            long identifier = rows.getLong(1);
            String text = rows.getString(2);
            entries.add(new long[] {identifier, members.add(text) ? 1L : 0L});
          }
        }

        try (PreparedStatement updateShopInfo =
            connection.prepareStatement("UPDATE ShopInfo SET IsCanonical = ? WHERE row_id = ?")) {
          for (long[] ids : (java.lang.Iterable<long[]>) (java.lang.Iterable<?>) (entries)) {
            updateShopInfo.setLong(1, ids[1]);
            updateShopInfo.setLong(2, ids[0]);
            updateShopInfo.addBatch();
          }

          updateShopInfo.executeBatch();
        }

        long currentScalar =
            scalar(connection, "SELECT COUNT(*) FROM ShopInfo WHERE IsCanonical = 1");
        log.info(
            "  \u5546\u5e97\u89c4\u8303\u884c: {}/{}\uff08Region \u5df2\u6807\uff09",
            currentScalar,
            entries.size());
      }

      if (tableExists(connection, "SellItem")) {
        addColumn(connection, "SellItem", "RowKind", "TEXT");

        try (Statement localStatement = connection.createStatement()) {
          localStatement.executeUpdate(
              "UPDATE SellItem SET RowKind = CASE WHEN _parent_table = 'LimitedNpcShopItemInfo' THEN 'LIMIT' ELSE 'GOODS' END");
        }
      }

      connection.commit();
    }
  }

  private long buildContextualSellItem() throws Exception {
    long identifier = 0L;

    try (Connection connection = this.db.open()) {
      if (!tableExists(connection, "SellItem")) {
        return 0L;
      }

      connection.setAutoCommit(false);
      addColumn(connection, "SellItem", "Shop_row_id", "INTEGER");
      addColumn(connection, "SellItem", "SellItemRef_row_id", "INTEGER");
      addColumn(connection, "SellItem", "SellItemRef_shop_id", "TEXT");

      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(
            "UPDATE SellItem SET Shop_row_id = CASE WHEN _parent_table = 'ShopInfo' THEN CAST(_parent_row_id AS INTEGER) ELSE (SELECT l.Shop_row_id FROM LimitedNpcShopItemInfo l WHERE l.row_id = CAST(SellItem._parent_row_id AS INTEGER)) END");
        statement.executeUpdate(
            "UPDATE SellItem SET SellItemRef_shop_id = (SELECT l.Id FROM LimitedNpcShopItemInfo l WHERE l.row_id = CAST(SellItem._parent_row_id AS INTEGER))");
        statement.executeUpdate(
            "UPDATE SellItem SET SellItemRef_row_id = (SELECT si.row_id FROM SellItem si JOIN ShopInfo sp ON CAST(si._parent_row_id AS INTEGER) = sp.row_id WHERE si._parent_type = 'Apple::Sdb::ShopInfo'   AND sp.Id = SellItem.SellItemRef_shop_id   AND si.Id = SellItem.SellItemId ORDER BY (sp.IsCanonical = 1) DESC, si.row_id LIMIT 1) WHERE SellItemId IS NOT NULL AND SellItemId <> ''");
        statement.executeUpdate(
            "CREATE INDEX IF NOT EXISTS idx_SellItem_Shop_row_id ON SellItem (Shop_row_id)");
        statement.executeUpdate(
            "CREATE INDEX IF NOT EXISTS idx_SellItem_SellItemRef_row_id ON SellItem (SellItemRef_row_id)");
      }

      connection.commit();
      long currentScalar =
          scalar(connection, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'GOODS'");
      long localScalar =
          scalar(connection, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT'");
      long scalar2 =
          scalar(
              connection,
              "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT' AND SellItemRef_row_id IS NOT NULL");
      log.info(
          "  SellItem: \u5546\u54c1={} \u9650\u8d2d={}\uff08\u540c\u5e97\u89e3\u6790 {}\uff09",
          new Object[] {currentScalar, localScalar, scalar2});
      identifier = scalar2;
    }

    return identifier;
  }

  private static void addColumn(
      Connection connection,
      String addColumnKey,
      String inputAddColumnKey,
      String localAddColumnKey)
      throws Exception {
    if (!columnsOf(connection, addColumnKey).contains(inputAddColumnKey)) {
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(
            "ALTER TABLE "
                + quote(addColumnKey)
                + " ADD COLUMN "
                + quote(inputAddColumnKey)
                + " "
                + localAddColumnKey);
      }
    }
  }

  private long fillPointer(Connection connection, RelationBuilder.Pointer pointer)
      throws Exception {
    if (!tableExists(connection, pointer.table())) {
      return 0L;
    }

    List entries = columnsOf(connection, pointer.table());
    if (!entries.contains(pointer.column())) {
      return 0L;
    } else {
      addColumn(connection, pointer.table(), pointer.as(), "INTEGER");
      if (pointer.tableAs() != null) {
        addColumn(connection, pointer.table(), pointer.tableAs(), "TEXT");
      }

      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate(
            "UPDATE "
                + quote(pointer.table())
                + " SET "
                + quote(pointer.as())
                + " = NULL"
                + (pointer.tableAs() != null ? ", " + quote(pointer.tableAs()) + " = NULL" : ""));
      }

      long identifier = 0L;

      for (String[] parts : pointer.lookups()) {
        String text = parts[0];
        String currentText = parts[1];
        String localText = parts.length > 2 && parts[2] != null ? " AND (" + parts[2] + ")" : "";
        if (tableExists(connection, text) && columnsOf(connection, text).contains(currentText)) {
          String text3 = buildRemainingPointerSql(pointer, text, currentText, localText);

          try (Statement currentStatement = connection.createStatement()) {
            currentStatement.executeUpdate(text3);
            currentStatement.executeUpdate(
                "CREATE INDEX IF NOT EXISTS "
                    + quote("idx_" + pointer.table() + "_" + pointer.as())
                    + " ON "
                    + quote(pointer.table())
                    + " ("
                    + quote(pointer.as())
                    + ")");
            currentStatement.executeUpdate(
                "CREATE INDEX IF NOT EXISTS "
                    + quote("idx_" + pointer.table() + "_" + pointer.column())
                    + " ON "
                    + quote(pointer.table())
                    + " ("
                    + quote(pointer.column())
                    + ")");
          }
        }
      }

      return scalar(
          connection,
          "SELECT COUNT(*) FROM "
              + quote(pointer.table())
              + " WHERE "
              + quote(pointer.as())
              + " IS NOT NULL");
    }
  }

  private String buildRemainingPointerSql(
      RelationBuilder.Pointer pointer, String text, String currentText, String localText)
      throws Exception {
    StringBuilder textBuilder = new StringBuilder();

    for (String text2 : pointer.ignore()) {
      textBuilder
          .append(" AND ")
          .append(quote(pointer.column()))
          .append(" <> '")
          .append(text2)
          .append("'");
    }

    String text3 =
        "UPDATE "
            + quote(pointer.table())
            + " SET "
            + quote(pointer.as())
            + " = (SELECT z.row_id FROM "
            + quote(text)
            + " z WHERE z."
            + quote(currentText)
            + " = "
            + quote(pointer.table())
            + "."
            + quote(pointer.column())
            + localText
            + " ORDER BY z.row_id LIMIT 1)"
            + (pointer.tableAs() != null
                ? ", " + quote(pointer.tableAs()) + " = '" + text + "'"
                : "")
            + " WHERE "
            + quote(pointer.column())
            + " IS NOT NULL AND "
            + quote(pointer.column())
            + " <> ''"
            + textBuilder
            + " AND "
            + quote(pointer.as())
            + " IS NULL AND EXISTS (SELECT 1 FROM "
            + quote(text)
            + " z WHERE z."
            + quote(currentText)
            + " = "
            + quote(pointer.table())
            + "."
            + quote(pointer.column())
            + localText
            + ")";
    return text3;
  }

  private int indexIds(Connection connection) throws Exception {
    int number = 0;
    LinkedHashSet members = new LinkedHashSet<>(CORE_TARGETS);

    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"); ) {
      while (rows.next()) {
        members.add(rows.getString(1));
      }
    }

    for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
      if (tableExists(connection, text) && columnsOf(connection, text).contains("Id")) {
        long currentScalar =
            scalar(
                connection,
                "SELECT COUNT(*) FROM " + quote(text) + " WHERE Id IS NOT NULL AND Id <> ''");
        if (currentScalar != 0L) {
          try (Statement currentStatement = connection.createStatement()) {
            currentStatement.executeUpdate(
                "CREATE INDEX IF NOT EXISTS "
                    + quote("idx_" + text + "_Id")
                    + " ON "
                    + quote(text)
                    + " (Id)");
            number++;
          }
        }
      }
    }

    return number;
  }

  private static List<String> tablesWithColumns(Connection connection, String... parts)
      throws Exception {
    ArrayList entries = new ArrayList();

    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name"); ) {
      while (rows.next()) {
        String text = rows.getString(1);
        List currentEntries = columnsOf(connection, text);
        boolean enabled = true;

        for (String currentText : parts) {
          if (!currentEntries.contains(currentText)) {
            enabled = false;
          }
        }

        if (enabled) {
          entries.add(text);
        }
      }
    }

    return entries;
  }

  private static List<String> columnsOf(Connection connection, String columnsOfKey)
      throws Exception {
    ArrayList entries = new ArrayList();

    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("PRAGMA table_info(" + quote(columnsOfKey) + ")"); ) {
      while (rows.next()) {
        entries.add(rows.getString("name"));
      }
    }

    return entries;
  }

  private static boolean tableExists(Connection connection, String tableExistsKey)
      throws Exception {
    boolean enabled;
    try (PreparedStatement findSqliteMaster =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ? LIMIT 1")) {
      findSqliteMaster.setString(1, tableExistsKey);

      try (ResultSet rows = findSqliteMaster.executeQuery()) {
        enabled = rows.next();
      }
    }

    return enabled;
  }

  private static long scalar(Connection connection, String scalarKey) throws Exception {
    long identifier;
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(scalarKey); ) {
      identifier = rows.next() ? rows.getLong(1) : 0L;
    }

    return identifier;
  }

  private static String quote(String quoteKey) {
    return "\"" + quoteKey.replace("\"", "\"\"") + "\"";
  }

  private static record Pointer(
      String table,
      String column,
      String as,
      String tableAs,
      List<String> ignore,
      List<String[]> lookups) {}

  public static record Report(
      int parentTables,
      int parentIndexes,
      int pointerColumns,
      long pointerRows,
      int idIndexes,
      int views) {
    @Override
    public String toString() {
      return this.parentTables
          + " \u7236\u952e\u8868 / "
          + this.parentIndexes
          + " \u7236\u952e\u7d22\u5f15 / "
          + this.pointerColumns
          + " \u6307\u9488\u5217 / "
          + this.pointerRows
          + " \u5f15\u7528\u884c / "
          + this.idIndexes
          + " Id \u7d22\u5f15 / "
          + this.views
          + " \u89c6\u56fe";
    }
  }
}
