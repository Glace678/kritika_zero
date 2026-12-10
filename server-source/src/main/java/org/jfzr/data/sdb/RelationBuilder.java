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
  private static final List<String> CORE_TARGETS = List.of(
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
    "State"
  );
  private static final List<RelationBuilder.Pointer> POINTERS = List.of(
    new RelationBuilder.Pointer(
      "FixedNpcInfo",
      "ShopId",
      "Shop_row_id",
      "Shop_table",
      List.of("NOSHOP"),
      List.<String[]>of(new String[]{"ShopInfo", "Id", "z.IsCanonical = 1"}, new String[]{"LimitedNpcShopItemInfo", "Id"})
    ),
    new RelationBuilder.Pointer("LimitedNpcShopItemInfo", "Id", "Shop_row_id", null, List.of(), List.<String[]>of(new String[]{"ShopInfo", "Id", "z.IsCanonical = 1"})),
    new RelationBuilder.Pointer("ShopInfo", "SellItems_Id", "SellItems_row_id", null, List.of(), List.<String[]>of(new String[]{"ShopInfo", "Id", "z.IsCanonical = 1"})),
    new RelationBuilder.Pointer("CashOptionTable", "Id", "Item_row_id", null, List.of(), List.<String[]>of(new String[]{"ItemInfo", "Id"})),
    new RelationBuilder.Pointer("CashOptionTable", "CashOptionId", "CashOption_row_id", null, List.of(), List.<String[]>of(new String[]{"CashOption", "Id"})),
    new RelationBuilder.Pointer("ExchangeItem", "ItemId", "Item_row_id", null, List.of(), List.<String[]>of(new String[]{"ItemInfo", "Id"})),
    new RelationBuilder.Pointer("ItemExchangeInfo", "Id", "Item_row_id", null, List.of(), List.<String[]>of(new String[]{"ItemInfo", "Id"})),
    new RelationBuilder.Pointer("SellItem", "OutputItemId", "OutputItem_row_id", null, List.of(), List.<String[]>of(new String[]{"ItemInfo", "Id"})),
    new RelationBuilder.Pointer(
      "Quest",
      "AcceptNpc",
      "AcceptNpc_row_id",
      "AcceptNpc_table",
      List.of(),
      List.<String[]>of(new String[]{"FixedNpcInfo", "Id"}, new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})
    ),
    new RelationBuilder.Pointer(
      "Quest",
      "CompleteNpc",
      "CompleteNpc_row_id",
      "CompleteNpc_table",
      List.of(),
      List.<String[]>of(new String[]{"FixedNpcInfo", "Id"}, new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})
    ),
    new RelationBuilder.Pointer("FixedNpc", "Id", "Info_row_id", null, List.of(), List.<String[]>of(new String[]{"FixedNpcInfo", "Id"})),
    new RelationBuilder.Pointer("FixedNpcByQuest", "QuestId", "Quest_row_id", null, List.of(), List.<String[]>of(new String[]{"Quest", "Id"})),
    new RelationBuilder.Pointer("NamedNpc", "BaseNpcId", "BaseNpc_row_id", null, List.of(), List.<String[]>of(new String[]{"Npc", "Id"})),
    new RelationBuilder.Pointer("Npc", "BaseNpcId", "BaseNpc_row_id", null, List.of(), List.<String[]>of(new String[]{"Npc", "Id"})),
    new RelationBuilder.Pointer("CreateNpc", "NpcId", "Npc_row_id", "Npc_table", List.of(), List.<String[]>of(new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})),
    new RelationBuilder.Pointer("NpcDropInfo", "Id", "Npc_row_id", "Npc_table", List.of(), List.<String[]>of(new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})),
    new RelationBuilder.Pointer(
      "KillNpcInfo", "NpcId", "Npc_row_id", "Npc_table", List.of(), List.<String[]>of(new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})
    ),
    new RelationBuilder.Pointer("NpcInfo", "NpcId", "Npc_row_id", "Npc_table", List.of(), List.<String[]>of(new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})),
    new RelationBuilder.Pointer("PopInfo", "NpcId", "Npc_row_id", "Npc_table", List.of(), List.<String[]>of(new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})),
    new RelationBuilder.Pointer(
      "AdditionalNpcPopInfo",
      "Condition_DestroyedNpcId",
      "DestroyedNpc_row_id",
      "DestroyedNpc_table",
      List.of(),
      List.<String[]>of(new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})
    ),
    new RelationBuilder.Pointer(
      "AdditionalNpcPopInfo",
      "EndCondition_DestroyedNpcId",
      "EndDestroyedNpc_row_id",
      "EndDestroyedNpc_table",
      List.of(),
      List.<String[]>of(new String[]{"Npc", "Id"}, new String[]{"NamedNpc", "Id"})
    ),
    new RelationBuilder.Pointer(
      "AdditionalNpcPopInfo", "Condition_AdditionalNpcPopQuestId", "ConditionQuest_row_id", null, List.of(), List.<String[]>of(new String[]{"Quest", "Id"})
    ),
    new RelationBuilder.Pointer(
      "EventOptionInfo", "ActivateEffect_SummonFixedNpc_NpcId", "SummonFixedNpc_row_id", null, List.of(), List.<String[]>of(new String[]{"FixedNpcInfo", "Id"})
    ),
    new RelationBuilder.Pointer("FixedNpcInfo", "VillageId", "Village_row_id", null, List.of("All", "ALL"), List.<String[]>of(new String[]{"StageInfo", "Id"})),
    new RelationBuilder.Pointer("InteractiveNpc", "Id", "Info_row_id", null, List.of(), List.<String[]>of(new String[]{"InteractiveNpcInfo", "Id"})),
    new RelationBuilder.Pointer("KillNpcInfo", "DialogId", "Dialog_row_id", null, List.of(), List.<String[]>of(new String[]{"CinematicDialogInfo", "Id"}))
  );
  private static final String[][] VIEWS = new String[][]{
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

  public RelationBuilder(Database var1) {
    this.db = var1;
  }

  public RelationBuilder.Report build() {
    long var1 = System.currentTimeMillis();
    int[] var3 = new int[]{0, 0};
    int[] var4 = new int[]{0};
    long[] var5 = new long[]{0L};
    int var6 = 0;
    int var7 = 0;

    try {
      this.buildParentTable(var3);
    } catch (Exception var22) {
      log.warn("\u91cd\u5efa\u7236\u952e\u5931\u8d25: {}", var22.toString());
    }

    try {
      this.buildDerived();
    } catch (Exception var21) {
      log.warn("\u91cd\u5efa\u6d3e\u751f\u5217\u5931\u8d25: {}", var21.toString());
    }

    try (Connection var8 = this.db.open()) {
      var6 = this.indexIds(var8);
      var4[0] = POINTERS.size();

      for (RelationBuilder.Pointer var10 : POINTERS) {
        try {
          var5[0] += this.fillPointer(var8, var10);
        } catch (Exception var20) {
          log.debug("\u6307\u9488 {} \u5931\u8d25: {}", var10.table() + "." + var10.column(), var20.toString());
        }
      }
    } catch (Exception var28) {
      log.warn("\u91cd\u5efa\u5916\u952e/\u7d22\u5f15\u5931\u8d25: {}", var28.toString());
    }

    try {
      var5[0] += this.buildContextualSellItem();
    } catch (Exception var18) {
      log.warn("\u91cd\u5efa\u5546\u54c1\u4e0a\u4e0b\u6587\u6307\u9488\u5931\u8d25: {}", var18.toString());
    }

    try (Connection var29 = this.db.open()) {
      for (String[] var12 : VIEWS) {
        try {
          replaceView(var29, var12[0], var12[1]);
          var7++;
        } catch (Exception var24) {
          log.warn("\u89c6\u56fe {} \u521b\u5efa\u5931\u8d25: {}", var12[0], var24.toString());
        }
      }
    } catch (Exception var26) {
      log.warn("\u91cd\u5efa\u89c6\u56fe\u5931\u8d25: {}", var26.toString());
    }

    RelationBuilder.Report var30 = new RelationBuilder.Report(var3[0], var3[1], var4[0], var5[0], var6, var7);
    log.info("\u5173\u7cfb\u91cd\u5efa\u5b8c\u6210\uff1a{}\uff08{} ms\uff09", var30, System.currentTimeMillis() - var1);
    return var30;
  }

  private static void replaceView(Connection c, String name, String definition) throws SQLException {
    try (var tx = new org.jfzr.feature.WriteTxn(c); Statement s = c.createStatement()) {
      s.executeUpdate("DROP VIEW IF EXISTS " + quote(name));
      s.executeUpdate(definition);
      tx.commit();
    }
  }

  private void buildParentTable(int[] var1) throws Exception {
    try (Connection var2 = this.db.open()) {
      var2.setAutoCommit(false);

      try (Statement var3 = var2.createStatement()) {
        var3.executeUpdate("CREATE TABLE IF NOT EXISTS sdb_type_map (parent_type TEXT PRIMARY KEY, table_name TEXT)");
      }

      List var29 = tablesWithColumns(var2, "_parent_type", "_parent_row_id");
      LinkedHashSet var4 = new LinkedHashSet();

      for (String var6 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var29)) {
        try (
          Statement var7 = var2.createStatement();
          ResultSet var8 = var7.executeQuery("SELECT DISTINCT _parent_type FROM " + quote(var6) + " WHERE _parent_type IS NOT NULL AND _parent_type <> ''");
        ) {
          while (var8.next()) {
            var4.add(var8.getString(1));
          }
        }
      }

      try (PreparedStatement var30 = var2.prepareStatement(
          "INSERT INTO sdb_type_map(parent_type, table_name) VALUES (?,?) ON CONFLICT(parent_type) DO UPDATE SET table_name=excluded.table_name"
        )) {
        for (String var34 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var4)) {
          var30.setString(1, var34);
          var30.setString(2, SdbImporter.tableNameOf(var34, "?"));
          var30.addBatch();
        }

        var30.executeBatch();
      }

      for (String var33 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var29)) {
        List var35 = columnsOf(var2, var33);
        if (!var35.contains("_parent_table")) {
          try (Statement var36 = var2.createStatement()) {
            var36.executeUpdate("ALTER TABLE " + quote(var33) + " ADD COLUMN _parent_table TEXT");
          }

          var1[0]++;
        }

        long var37 = scalar(var2, "SELECT COUNT(*) FROM " + quote(var33) + " WHERE _parent_row_id IS NOT NULL AND _parent_row_id NOT IN ('0','')");
        if (var37 != 0L) {
          try (Statement var12 = var2.createStatement()) {
            // Existing parent mappings may be curated; fill only newly imported, unresolved children.
            var12.executeUpdate("UPDATE " + quote(var33)
                + " SET _parent_table=(SELECT m.table_name FROM sdb_type_map m WHERE m.parent_type="
                + quote(var33) + "._parent_type) WHERE _parent_table IS NULL AND _parent_row_id IS NOT NULL"
                + " AND _parent_row_id NOT IN ('0','') AND EXISTS(SELECT 1 FROM sdb_type_map m WHERE m.parent_type="
                + quote(var33) + "._parent_type)");
            var12.executeUpdate("CREATE INDEX IF NOT EXISTS " + quote("idx_" + var33 + "_parent") + " ON " + quote(var33) + " (_parent_table, _parent_row_id)");
            var1[1]++;
          }
        }
      }

      var2.commit();
    }
  }

  private void buildDerived() throws Exception {
    try (Connection var1 = this.db.open()) {
      var1.setAutoCommit(false);
      if (tableExists(var1, "ShopInfo")) {
        addColumn(var1, "ShopInfo", "Region", "TEXT");
        addColumn(var1, "ShopInfo", "IsCanonical", "INTEGER");

        try (Statement var2 = var1.createStatement()) {
          var2.executeUpdate("UPDATE ShopInfo SET Region = CASE WHEN src_file LIKE '%_CN%' THEN 'CN' ELSE 'BASE' END");
          var2.executeUpdate("UPDATE ShopInfo SET IsCanonical = 0");
        }

        new LinkedHashMap();
        ArrayList var3 = new ArrayList();

        try (
          Statement var4 = var1.createStatement();
          ResultSet var5 = var4.executeQuery("SELECT row_id, Id FROM ShopInfo ORDER BY Id, (src_file LIKE '%_CN%') DESC, row_id");
        ) {
          HashSet var6 = new HashSet();

          while (var5.next()) {
            long var7 = var5.getLong(1);
            String var9 = var5.getString(2);
            var3.add(new long[]{var7, var6.add(var9) ? 1L : 0L});
          }
        }

        try (PreparedStatement var23 = var1.prepareStatement("UPDATE ShopInfo SET IsCanonical = ? WHERE row_id = ?")) {
          for (long[] var26 : (java.lang.Iterable<long[]>)(java.lang.Iterable<?>)(var3)) {
            var23.setLong(1, var26[1]);
            var23.setLong(2, var26[0]);
            var23.addBatch();
          }

          var23.executeBatch();
        }

        long var24 = scalar(var1, "SELECT COUNT(*) FROM ShopInfo WHERE IsCanonical = 1");
        log.info("  \u5546\u5e97\u89c4\u8303\u884c: {}/{}\uff08Region \u5df2\u6807\uff09", var24, var3.size());
      }

      if (tableExists(var1, "SellItem")) {
        addColumn(var1, "SellItem", "RowKind", "TEXT");

        try (Statement var22 = var1.createStatement()) {
          var22.executeUpdate("UPDATE SellItem SET RowKind = CASE WHEN _parent_table = 'LimitedNpcShopItemInfo' THEN 'LIMIT' ELSE 'GOODS' END");
        }
      }

      var1.commit();
    }
  }

  private long buildContextualSellItem() throws Exception {
    long var1 = 0L;

    try (Connection var3 = this.db.open()) {
      if (!tableExists(var3, "SellItem")) {
        return 0L;
      }

      var3.setAutoCommit(false);
      addColumn(var3, "SellItem", "Shop_row_id", "INTEGER");
      addColumn(var3, "SellItem", "SellItemRef_row_id", "INTEGER");
      addColumn(var3, "SellItem", "SellItemRef_shop_id", "TEXT");

      try (Statement var4 = var3.createStatement()) {
        var4.executeUpdate(
          "UPDATE SellItem SET Shop_row_id = CASE WHEN _parent_table = 'ShopInfo' THEN CAST(_parent_row_id AS INTEGER) ELSE (SELECT l.Shop_row_id FROM LimitedNpcShopItemInfo l WHERE l.row_id = CAST(SellItem._parent_row_id AS INTEGER)) END"
        );
        var4.executeUpdate(
          "UPDATE SellItem SET SellItemRef_shop_id = (SELECT l.Id FROM LimitedNpcShopItemInfo l WHERE l.row_id = CAST(SellItem._parent_row_id AS INTEGER))"
        );
        var4.executeUpdate(
          "UPDATE SellItem SET SellItemRef_row_id = (SELECT si.row_id FROM SellItem si JOIN ShopInfo sp ON CAST(si._parent_row_id AS INTEGER) = sp.row_id WHERE si._parent_type = 'Apple::Sdb::ShopInfo'   AND sp.Id = SellItem.SellItemRef_shop_id   AND si.Id = SellItem.SellItemId ORDER BY (sp.IsCanonical = 1) DESC, si.row_id LIMIT 1) WHERE SellItemId IS NOT NULL AND SellItemId <> ''"
        );
        var4.executeUpdate("CREATE INDEX IF NOT EXISTS idx_SellItem_Shop_row_id ON SellItem (Shop_row_id)");
        var4.executeUpdate("CREATE INDEX IF NOT EXISTS idx_SellItem_SellItemRef_row_id ON SellItem (SellItemRef_row_id)");
      }

      var3.commit();
      long var15 = scalar(var3, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'GOODS'");
      long var6 = scalar(var3, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT'");
      long var8 = scalar(var3, "SELECT COUNT(*) FROM SellItem WHERE RowKind = 'LIMIT' AND SellItemRef_row_id IS NOT NULL");
      log.info("  SellItem: \u5546\u54c1={} \u9650\u8d2d={}\uff08\u540c\u5e97\u89e3\u6790 {}\uff09", new Object[]{var15, var6, var8});
      var1 = var8;
    }

    return var1;
  }

  private static void addColumn(Connection var0, String var1, String var2, String var3) throws Exception {
    if (!columnsOf(var0, var1).contains(var2)) {
      try (Statement var4 = var0.createStatement()) {
        var4.executeUpdate("ALTER TABLE " + quote(var1) + " ADD COLUMN " + quote(var2) + " " + var3);
      }
    }
  }

  private long fillPointer(Connection var1, RelationBuilder.Pointer var2) throws Exception {
    if (!tableExists(var1, var2.table())) {
      return 0L;
    } else {
      List var3 = columnsOf(var1, var2.table());
      if (!var3.contains(var2.column())) {
        return 0L;
      } else {
        addColumn(var1, var2.table(), var2.as(), "INTEGER");
        if (var2.tableAs() != null) {
          addColumn(var1, var2.table(), var2.tableAs(), "TEXT");
        }

        try (Statement var4 = var1.createStatement()) {
          var4.executeUpdate(
            "UPDATE " + quote(var2.table()) + " SET " + quote(var2.as()) + " = NULL" + (var2.tableAs() != null ? ", " + quote(var2.tableAs()) + " = NULL" : "")
          );
        }

        long var20 = 0L;

        for (String[] var7 : var2.lookups()) {
          String var8 = var7[0];
          String var9 = var7[1];
          String var10 = var7.length > 2 && var7[2] != null ? " AND (" + var7[2] + ")" : "";
          if (tableExists(var1, var8) && columnsOf(var1, var8).contains(var9)) {
            StringBuilder var11 = new StringBuilder();

            for (String var13 : var2.ignore()) {
              var11.append(" AND ").append(quote(var2.column())).append(" <> '").append(var13).append("'");
            }

            String var21 = "UPDATE "
              + quote(var2.table())
              + " SET "
              + quote(var2.as())
              + " = (SELECT z.row_id FROM "
              + quote(var8)
              + " z WHERE z."
              + quote(var9)
              + " = "
              + quote(var2.table())
              + "."
              + quote(var2.column())
              + var10
              + " ORDER BY z.row_id LIMIT 1)"
              + (var2.tableAs() != null ? ", " + quote(var2.tableAs()) + " = '" + var8 + "'" : "")
              + " WHERE "
              + quote(var2.column())
              + " IS NOT NULL AND "
              + quote(var2.column())
              + " <> ''"
              + var11
              + " AND "
              + quote(var2.as())
              + " IS NULL AND EXISTS (SELECT 1 FROM "
              + quote(var8)
              + " z WHERE z."
              + quote(var9)
              + " = "
              + quote(var2.table())
              + "."
              + quote(var2.column())
              + var10
              + ")";

            try (Statement var22 = var1.createStatement()) {
              var22.executeUpdate(var21);
              var22.executeUpdate(
                "CREATE INDEX IF NOT EXISTS " + quote("idx_" + var2.table() + "_" + var2.as()) + " ON " + quote(var2.table()) + " (" + quote(var2.as()) + ")"
              );
              var22.executeUpdate(
                "CREATE INDEX IF NOT EXISTS "
                  + quote("idx_" + var2.table() + "_" + var2.column())
                  + " ON "
                  + quote(var2.table())
                  + " ("
                  + quote(var2.column())
                  + ")"
              );
            }
          }
        }

        return scalar(var1, "SELECT COUNT(*) FROM " + quote(var2.table()) + " WHERE " + quote(var2.as()) + " IS NOT NULL");
      }
    }
  }

  private int indexIds(Connection var1) throws Exception {
    int var2 = 0;
    LinkedHashSet var3 = new LinkedHashSet<>(CORE_TARGETS);

    try (
      Statement var4 = var1.createStatement();
      ResultSet var5 = var4.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'");
    ) {
      while (var5.next()) {
        var3.add(var5.getString(1));
      }
    }

    for (String var18 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var3)) {
      if (tableExists(var1, var18) && columnsOf(var1, var18).contains("Id")) {
        long var6 = scalar(var1, "SELECT COUNT(*) FROM " + quote(var18) + " WHERE Id IS NOT NULL AND Id <> ''");
        if (var6 != 0L) {
          try (Statement var8 = var1.createStatement()) {
            var8.executeUpdate("CREATE INDEX IF NOT EXISTS " + quote("idx_" + var18 + "_Id") + " ON " + quote(var18) + " (Id)");
            var2++;
          }
        }
      }
    }

    return var2;
  }

  private static List<String> tablesWithColumns(Connection var0, String... var1) throws Exception {
    ArrayList var2 = new ArrayList();

    try (
      Statement var3 = var0.createStatement();
      ResultSet var4 = var3.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name");
    ) {
      while (var4.next()) {
        String var5 = var4.getString(1);
        List var6 = columnsOf(var0, var5);
        boolean var7 = true;

        for (String var11 : var1) {
          if (!var6.contains(var11)) {
            var7 = false;
          }
        }

        if (var7) {
          var2.add(var5);
        }
      }
    }

    return var2;
  }

  private static List<String> columnsOf(Connection var0, String var1) throws Exception {
    ArrayList var2 = new ArrayList();

    try (
      Statement var3 = var0.createStatement();
      ResultSet var4 = var3.executeQuery("PRAGMA table_info(" + quote(var1) + ")");
    ) {
      while (var4.next()) {
        var2.add(var4.getString("name"));
      }
    }

    return var2;
  }

  private static boolean tableExists(Connection var0, String var1) throws Exception {
    boolean var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ? LIMIT 1")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        var4 = var3.next();
      }
    }

    return var4;
  }

  private static long scalar(Connection var0, String var1) throws Exception {
    long var4;
    try (
      Statement var2 = var0.createStatement();
      ResultSet var3 = var2.executeQuery(var1);
    ) {
      var4 = var3.next() ? var3.getLong(1) : 0L;
    }

    return var4;
  }

  private static String quote(String var0) {
    return "\"" + var0.replace("\"", "\"\"") + "\"";
  }

  private static record Pointer(String table, String column, String as, String tableAs, List<String> ignore, List<String[]> lookups) {
  }

  public static record Report(int parentTables, int parentIndexes, int pointerColumns, long pointerRows, int idIndexes, int views) {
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
