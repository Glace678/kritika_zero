package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Map.Entry;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class StageSettlementMigration {
  private StageSettlementMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource"))
      .toAbsolutePath()
      .normalize()
      .resolve("Common/Database");

    try {
      try (
        Connection var3 = var0.open();
        Statement var4 = var3.createStatement();
      ) {
        var3.setAutoCommit(false);

        try {
          var4.execute(
            "CREATE TABLE IF NOT EXISTS stage_settlement_rule(rule_id TEXT NOT NULL,difficulty TEXT NOT NULL,clear_rank TEXT NOT NULL,definition_xml TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(rule_id,difficulty,clear_rank))"
          );
          var4.execute("CREATE TABLE IF NOT EXISTS stage_settlement_import(source TEXT PRIMARY KEY)");
          var4.execute(
            "CREATE TABLE IF NOT EXISTS stage_settlement_receipt(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,card_index INTEGER NOT NULL,body BLOB NOT NULL,PRIMARY KEY(character_id,run_id))"
          );
          var4.execute("CREATE TABLE IF NOT EXISTS stage_settlement_policy(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
          var4.execute(
            "INSERT OR IGNORE INTO stage_settlement_policy VALUES('default_clear_rank','SS','2026-11-09 user-confirmed temporary configurable SS policy; no authoritative score formula yet')"
          );
          var4.execute("INSERT OR IGNORE INTO stage_settlement_policy VALUES('normal_reward_count','1','user-confirmed one normal reward per card choice')");
          var4.execute(
            "INSERT OR IGNORE INTO stage_settlement_policy VALUES('membership_reward_count','2','user-confirmed normal plus one active-membership reward per card choice')"
          );
          var4.execute(
            "INSERT OR IGNORE INTO stage_settlement_policy VALUES('missing_vip_rule','BASE_RULE','user-confirmed two rewards; missing additional reference uses an independent base-rule draw')"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS stage_settlement_run(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,clear_rank TEXT NOT NULL,rule_id TEXT NOT NULL,stage_level INTEGER NOT NULL,vip_active INTEGER NOT NULL,reward_count INTEGER NOT NULL,card_count INTEGER NOT NULL,chosen_index INTEGER,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,claimed_at TEXT,PRIMARY KEY(character_id,run_id))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS stage_settlement_reward(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT NULL,reward_type INTEGER NOT NULL,kind TEXT NOT NULL,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,grade TEXT NOT NULL,item_level INTEGER NOT NULL,inventory_id INTEGER,PRIMARY KEY(character_id,run_id,card_index,reward_index))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS stage_settlement_reward_status(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,PRIMARY KEY(character_id,run_id,card_index,reward_index,status_key))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS stage_settlement_template_status(item_id TEXT NOT NULL,status_key TEXT NOT NULL,weight REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(item_id,status_key))"
          );

          boolean var5;
          try (ResultSet var6 = var4.executeQuery("SELECT 1 FROM stage_settlement_import WHERE source='clear-drop-canonical-v1'")) {
            var5 = var6.next();
          }

          if (!var5) {
            HashSet var33 = new HashSet();

            try (ResultSet var7 = var4.executeQuery(
                "SELECT DISTINCT StageClearRewardRule_Id FROM StageInfo WHERE StageClearRewardRule_Id IS NOT NULL AND StageClearRewardRule_Id<>''"
              )) {
              while (var7.next()) {
                var33.add(var7.getString(1));
              }
            }

            try (ResultSet var34 = var4.executeQuery(
                "SELECT DISTINCT StageClearRewardRule_VipAdditionalRewardId FROM StageInfo WHERE StageClearRewardRule_VipAdditionalRewardId IS NOT NULL AND StageClearRewardRule_VipAdditionalRewardId<>''"
              )) {
              while (var34.next()) {
                var33.add(var34.getString(1));
              }
            }

            Node var35 = QuestRulesDao.document(var2.resolve("DropRuleInfos.xml")).getElementsByTagName("ItemDropRuleInfos").item(0);

            try (PreparedStatement var8 = var3.prepareStatement("INSERT OR IGNORE INTO stage_settlement_rule VALUES(?,?,?,?,?)")) {
              for (Node var10 = var35.getFirstChild(); var10 != null; var10 = var10.getNextSibling()) {
                if (var10 instanceof Element) {
                  Element var9 = (Element)var10;
                  String var11 = var9.getAttribute("value").replace("/Database/", "");
                  if (!var11.isBlank()) {
                    Path var12 = var2.resolve(var11).normalize();
                    if (!var12.startsWith(var2)) {
                      throw new IllegalArgumentException("Clear drop source escapes database root");
                    }

                    NodeList var13 = QuestRulesDao.document(var12).getElementsByTagName("item");

                    for (int var14 = 0; var14 < var13.getLength(); var14++) {
                      Element var15 = (Element)var13.item(var14);
                      if (var15.getAttribute("type").equals("Apple::Sdb::ItemDropRule")) {
                        QuestRulesDao.Value var16 = QuestRulesDao.read(var15);
                        if (var33.contains(var16.value("DropRuleName"))) {
                          var8.setString(1, var16.value("DropRuleName"));
                          var8.setString(2, var16.value("Difficulty"));
                          var8.setString(3, var16.value("Rank"));
                          var8.setString(4, QuestRulesDao.xml(var15));
                          var8.setString(5, var11);
                          var8.addBatch();
                        }
                      }
                    }
                  }
                }
              }

              var8.executeBatch();
            }

            NodeList var36 = QuestRulesDao.document(var2.resolve("Item/Equipment_Random.xml")).getElementsByTagName("item");

            try (PreparedStatement var37 = var3.prepareStatement("INSERT OR IGNORE INTO stage_settlement_template_status VALUES(?,?,?,?)")) {
              for (int var38 = 0; var38 < var36.getLength(); var38++) {
                Element var39 = (Element)var36.item(var38);
                if (var39.getAttribute("type").equals("Apple::ItemInfo")) {
                  QuestRulesDao.Value var40 = QuestRulesDao.read(var39);
                  String var41 = var40.value("Id");

                  for (Entry var43 : var40.child("EquipInfo").child("Status").pairs().entrySet()) {
                    var37.setString(1, var41);
                    var37.setString(2, (String)var43.getKey());
                    var37.setDouble(3, number((String)var43.getValue()));
                    var37.setString(4, "Item/Equipment_Random.xml");
                    var37.addBatch();
                  }
                }
              }

              var37.executeBatch();
            }

            var4.execute("INSERT INTO stage_settlement_import VALUES('clear-drop-canonical-v1')");
          }

          var3.commit();
        } catch (Exception var29) {
          var3.rollback();
          throw var29;
        }
      }
    } catch (Exception var32) {
      throw new IllegalStateException("Migrate stage settlement failed", var32);
    }
  }

  private static double number(String var0) {
    double var1 = Double.parseDouble(var0.trim().replaceAll("[fFdD]$", ""));
    if (!Double.isFinite(var1)) {
      throw new IllegalArgumentException("Nonfinite clear-drop value");
    } else {
      return var1;
    }
  }
}
