/* 【模块职责】验证世界领主目录路径统一解析、失败不缓存以及路由层与事务层双重 Fail-Closed 契约。
 * 【上游入口与下游输出】调用 WorldBossQueries.handleRankSystemPacket(0x7C2B) 与 WorldBossService.claimReward，读写隔离临时库与目录。
 * 【线程模型与不变量】恢复系统属性并清理临时目录；目录缺失、损坏或未启用时严禁写入 wb_reward_claims 或吞噬领奖资格。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 WorldBossRankRoutes 或 WorldBossRewards 目录校验后必须重跑本回归。
 */

package org.jfzr.world.zenithboss;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;

public final class WorldBossCatalogFailClosedRegression {
  private static final String CATALOG_REL_PATH = "Common/Database/WorldBossInfo_CN.xml";

  private WorldBossCatalogFailClosedRegression() {}

  public static void main(String[] args) throws Exception {
    verifyResourceRootAndConfigFallback();
    verifyUnavailableCatalogFailClosedAndRecovery();
    verifyDirectServiceClaimFailClosed();
    System.out.println("PASS WorldBossCatalogFailClosedRegression: all cases passed");
  }

  private static void verifyResourceRootAndConfigFallback() throws Exception {
    String prevLegacy = System.getProperty("jfzr.resourceRoot");
    String prevModern = System.getProperty("jfzr.resource.root");
    String prevConfig = System.getProperty("jfzr.config");
    Path tmpDir = Files.createTempDirectory("wb-catalog-resolve-");
    try (Database db = openDb(tmpDir)) {
      Path resA = tmpDir.resolve("res-prop");
      writeCatalogXml(resA, true, "Item_WB_Potion", 2);
      Path resB = tmpDir.resolve("res-cfg");
      writeCatalogXml(resB, true, "Item_WB_Potion", 3);
      Path cfgFile = tmpDir.resolve("test-config.properties");
      String cfgContent = Files.readString(
          Path.of("server-source/src/main/resources/config.properties"), StandardCharsets.UTF_8);
      cfgContent = cfgContent.replace("resource.root=../Resource", "resource.root=" + resB);
      Files.writeString(cfgFile, cfgContent, StandardCharsets.UTF_8);

      Instant now = Instant.now();
      long instanceId = spawnAndKillTwoPlayers(db, 101L, 102L, now);
      seedInventorySchema(db, new long[] {101L, 102L});
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1a) 清除 jfzr.resourceRoot，仅设置 jfzr.resource.root
      System.clearProperty("jfzr.resourceRoot");
      System.setProperty("jfzr.resource.root", resA.toString());
      Map<String, Object> ov1 = invokeDamageReward(dao, 101);
      check(Integer.valueOf(0).equals(ov1.get("Result")),
          "jfzr.resource.root 应成功加载目录并返回 Result=0, got " + ov1);
      int stack101 = inventoryTotalStack(db, 101L, "Item_WB_Potion");
      check(stack101 > 0, "角色 101 背包应收到世界领主奖励物品");
      String receipt1 = queryRewardItems(db, instanceId, 101L);
      check(receipt1 != null && receipt1.contains("Item_WB_Potion:"),
          "wb_reward_claims.reward_items 不应为空, got " + receipt1);
      Map<String, Object> dup1 = invokeDamageReward(dao, 101);
      check(Integer.valueOf(WorldBossQueries.ERR_ALREADY_CLAIMED).equals(dup1.get("Result")),
          "角色 101 二次请求 0x7C2B 应返回 ERR_ALREADY_CLAIMED, got " + dup1);
      check(inventoryTotalStack(db, 101L, "Item_WB_Potion") == stack101,
          "角色 101 重复领取不得重复发放道具");

      // 1b) 同时清除 jfzr.resourceRoot 与 jfzr.resource.root，回退 config.properties
      System.clearProperty("jfzr.resource.root");
      System.setProperty("jfzr.config", cfgFile.toString());
      Map<String, Object> ov2 = invokeDamageReward(dao, 102);
      check(Integer.valueOf(0).equals(ov2.get("Result")),
          "config.properties resource.root 回退应返回 Result=0, got " + ov2);
      int stack102 = inventoryTotalStack(db, 102L, "Item_WB_Potion");
      check(stack102 > 0, "角色 102 背包应收到世界领主奖励物品");
      String receipt2 = queryRewardItems(db, instanceId, 102L);
      check(receipt2 != null && receipt2.contains("Item_WB_Potion:"),
          "回退 config.properties 后 reward_items 不应为空, got " + receipt2);
      Map<String, Object> dup2 = invokeDamageReward(dao, 102);
      check(Integer.valueOf(WorldBossQueries.ERR_ALREADY_CLAIMED).equals(dup2.get("Result")),
          "角色 102 二次请求 0x7C2B 应返回 ERR_ALREADY_CLAIMED, got " + dup2);
      check(inventoryTotalStack(db, 102L, "Item_WB_Potion") == stack102,
          "角色 102 重复领取不得重复发放道具");
      System.out.println("Case 1 (jfzr.resource.root & config.properties fallback): PASS");
    } finally {
      restoreProperty("jfzr.resourceRoot", prevLegacy);
      restoreProperty("jfzr.resource.root", prevModern);
      restoreProperty("jfzr.config", prevConfig);
      deleteTree(tmpDir);
    }
  }

  private static void verifyUnavailableCatalogFailClosedAndRecovery() throws Exception {
    String prevLegacy = System.getProperty("jfzr.resourceRoot");
    String prevModern = System.getProperty("jfzr.resource.root");
    Path tmpDir = Files.createTempDirectory("wb-catalog-recovery-");
    try (Database db = openDb(tmpDir)) {
      Path resDir = tmpDir.resolve("res-dynamic");
      Files.createDirectories(resDir);
      Instant now = Instant.now();
      long instanceId = spawnAndKillTwoPlayers(db, 201L, 202L, now);
      seedInventorySchema(db, new long[] {201L, 202L});
      P12WaveStateDao dao = new P12WaveStateDao(db);

      System.clearProperty("jfzr.resourceRoot");
      System.setProperty("jfzr.resource.root", resDir.toString());

      // 2a) 空目录（缺失 XML）-> Result=8，零写入
      Map<String, Object> missingOv = invokeDamageReward(dao, 201);
      check(Integer.valueOf(WorldBossQueries.ERR_CATALOG_UNAVAILABLE).equals(missingOv.get("Result")),
          "空目录应返回 Result=8, got " + missingOv);
      check(claimCount(db, instanceId) == 0, "空目录时 wb_reward_claims 应为 0 行");

      // 2b) 损坏 XML -> Result=8，零写入
      Path xmlPath = resDir.resolve(CATALOG_REL_PATH);
      Files.createDirectories(xmlPath.getParent());
      Files.writeString(xmlPath, "<allm><WorldBossInfo><broken", StandardCharsets.UTF_8);
      Map<String, Object> corruptOv = invokeDamageReward(dao, 201);
      check(Integer.valueOf(WorldBossQueries.ERR_CATALOG_UNAVAILABLE).equals(corruptOv.get("Result")),
          "损坏 XML 应返回 Result=8, got " + corruptOv);
      check(claimCount(db, instanceId) == 0, "损坏 XML 时 wb_reward_claims 应为 0 行");

      // 2c) Enable=false -> Result=8，零写入
      writeCatalogXml(resDir, false, "Item_WB_Potion", 2);
      Map<String, Object> disabledOv = invokeDamageReward(dao, 201);
      check(Integer.valueOf(WorldBossQueries.ERR_CATALOG_UNAVAILABLE).equals(disabledOv.get("Result")),
          "Enable=false 应返回 Result=8, got " + disabledOv);
      check(claimCount(db, instanceId) == 0, "Enable=false 时 wb_reward_claims 应为 0 行");
      check(inventoryTotalStack(db, 201L, "Item_WB_Potion") == 0, "目录不可用期间背包不应发生变更");

      // 2d) 有效启用目录但缺失当前实例 bossLevel(1) 档位 -> Result=8，零写入
      Path missingTierDir = tmpDir.resolve("res-missing-tier");
      writeCatalogXmlForLevel(missingTierDir, true, 99, "Item_WB_Potion", 2);
      System.setProperty("jfzr.resource.root", missingTierDir.toString());
      Map<String, Object> missingTierOv = invokeDamageReward(dao, 201);
      check(Integer.valueOf(WorldBossQueries.ERR_CATALOG_UNAVAILABLE).equals(missingTierOv.get("Result")),
          "缺失 bossLevel 档位应返回 Result=8, got " + missingTierOv);
      check(claimCount(db, instanceId) == 0, "缺失档位时 wb_reward_claims 应为 0 行");
      check(inventoryTotalStack(db, 201L, "Item_WB_Potion") == 0, "缺失档位期间背包不应发生变更");

      // 3) 切回原路径并恢复有效 XML 后，同一角色重试 0x7C2B 应成功发奖且仅可领一次
      System.setProperty("jfzr.resource.root", resDir.toString());
      writeCatalogXml(resDir, true, "Item_WB_Potion", 2);
      Map<String, Object> recoveredOv = invokeDamageReward(dao, 201);
      check(Integer.valueOf(0).equals(recoveredOv.get("Result")),
          "目录恢复后同一角色重试 0x7C2B 应返回 Result=0, got " + recoveredOv);
      check(claimCount(db, instanceId) == 1, "恢复后 wb_reward_claims 应写入 1 行");
      int recoveredStack = inventoryTotalStack(db, 201L, "Item_WB_Potion");
      check(recoveredStack > 0, "恢复后角色 201 应成功收到物品");
      String receipt = queryRewardItems(db, instanceId, 201L);
      check(receipt != null && receipt.contains("Item_WB_Potion:"),
          "恢复后 reward_items 不应为空, got " + receipt);
      Map<String, Object> recoveredDup = invokeDamageReward(dao, 201);
      check(Integer.valueOf(WorldBossQueries.ERR_ALREADY_CLAIMED).equals(recoveredDup.get("Result")),
          "恢复补领后再次请求 0x7C2B 应返回 ERR_ALREADY_CLAIMED, got " + recoveredDup);
      check(inventoryTotalStack(db, 201L, "Item_WB_Potion") == recoveredStack,
          "恢复补领后重复请求不得再次发放道具");
      System.out.println("Case 2 & 3 (missing/corrupt/disabled fail-closed & recovery): PASS");
    } finally {
      restoreProperty("jfzr.resourceRoot", prevLegacy);
      restoreProperty("jfzr.resource.root", prevModern);
      deleteTree(tmpDir);
    }
  }

  private static void verifyDirectServiceClaimFailClosed() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-service-failclosed-");
    try (Database db = openDb(tmpDir)) {
      Instant now = Instant.parse("2026-12-22T12:00:00Z");
      long instanceId = spawnAndKillTwoPlayers(db, 301L, 302L, now);

      WorldBossService.RewardClaimResult nullRes =
          WorldBossService.claimReward(db, instanceId, 301L, null, now.plusSeconds(30));
      check(!nullRes.claimed() && !nullRes.alreadyClaimed()
              && "catalog_unavailable".equals(nullRes.reason()),
          "null catalog 必须返回 catalog_unavailable, got " + nullRes);
      check(claimCount(db, instanceId) == 0, "null catalog 不得写入 wb_reward_claims");

      WorldBossCatalog disabled = WorldBossXml.read(
          catalogXml(false, "Item_WB_Potion", 2).getBytes(StandardCharsets.UTF_8));
      WorldBossService.RewardClaimResult disabledRes =
          WorldBossService.claimReward(db, instanceId, 301L, disabled, now.plusSeconds(35));
      check(!disabledRes.claimed() && !disabledRes.alreadyClaimed()
              && "catalog_unavailable".equals(disabledRes.reason()),
          "disabled catalog 必须返回 catalog_unavailable, got " + disabledRes);
      check(claimCount(db, instanceId) == 0, "disabled catalog 不得写入 wb_reward_claims");
      System.out.println("Case 4 (direct WorldBossService.claimReward fail-closed): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static Map<String, Object> invokeDamageReward(P12WaveStateDao dao, int characterId) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet req = new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]);
    WorldBossQueries.handleRankSystemPacket(dao, characterId, null, req, overrides);
    return overrides;
  }

  private static Database openDb(Path tmpDir) {
    return new Database(
        tmpDir.resolve("wb.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static long spawnAndKillTwoPlayers(Database db, long charA, long charB, Instant now)
      throws SQLException {
    WorldBossService.ensureSchema(db);
    var inst = WorldBossService.spawnInstance(
        db, 0, 1, "S", "N", 1000L, now.minusSeconds(60), now.plusSeconds(300), now);
    WorldBossService.recordDamage(db, inst.instanceId(), charA, "HeroA", 0L, 1, 400L, now);
    var kill = WorldBossService.recordDamage(db, inst.instanceId(), charB, "HeroB", 0L, 1, 600L, now);
    check(kill.applied() && kill.killedNow(), "世界领主夹具应被击杀");
    return inst.instanceId();
  }

  private static void seedInventorySchema(Database db, long[] charIds) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      for (long cid : charIds) {
        st.execute("INSERT INTO game_character VALUES(" + cid + ", 1, 'Hero" + cid + "', 60)");
      }
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES(5101, 'Item_WB_Potion', 'CONSUME_TAB', 99, 0, 'HIGH', 0)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
    }
  }

  private static int claimCount(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM wb_reward_claims WHERE instance_id=?")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryRewardItems(Database db, long instanceId, long characterId)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT reward_items FROM wb_reward_claims WHERE instance_id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static int inventoryTotalStack(Database db, long characterId, String itemId)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT coalesce(sum(stack_count), 0) FROM character_inventory"
                + " WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void writeCatalogXml(Path resourceRoot, boolean enabled, String itemId, int qty)
      throws Exception {
    writeCatalogXmlForLevel(resourceRoot, enabled, 1, itemId, qty);
  }

  private static void writeCatalogXmlForLevel(
      Path resourceRoot, boolean enabled, int level, String itemId, int qty)
      throws Exception {
    Path xmlPath = resourceRoot.resolve(CATALOG_REL_PATH);
    Files.createDirectories(xmlPath.getParent());
    Files.writeString(
        xmlPath, catalogXml(enabled, level, itemId, qty), StandardCharsets.UTF_8);
  }

  private static String catalogXml(boolean enabled, String itemId, int qty) {
    return catalogXml(enabled, 1, itemId, qty);
  }

  private static String catalogXml(boolean enabled, int level, String itemId, int qty) {
    return """
        <allm><WorldBossInfo>
          <Enable value='%s'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='%d'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(%d,%d)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='NoneR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='NoneR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='NoneR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='%s'/><value value='%d'/></value></item>
            <item><key value='NoneR'/><value><key value='%s'/><value value='%d'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(enabled, level, level, level, itemId, qty, itemId, qty);
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
