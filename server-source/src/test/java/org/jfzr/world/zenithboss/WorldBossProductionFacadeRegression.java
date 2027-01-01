/* 【模块职责】端到端验证世界领主生产调度门面与战斗伤害适配器的开窗、计伤、击杀、查询与领奖闭环。
 * 【上游入口与下游输出】独立命令行回归入口，使用隔离临时 SQLite 库与临时资源目录验证全链路。
 * 【线程模型与不变量】主场景采用确定性手动时钟 tick；后台调度线程用例显式关闭，所有临时目录退出清理。
 * 【安全修改指南（供人类与轻量 AI 阅读）】所有断言基于真实服务与编解码路径，不得放宽校验或触碰跨边界模块。
 */

package org.jfzr.world.zenithboss;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;

public final class WorldBossProductionFacadeRegression {
  private static final String XML_REL_PATH = "Common/Database/WorldBossInfo_CN.xml";
  private static final Instant IN_WINDOW = Instant.parse("2026-12-19T13:46:00Z");
  private static final Instant BEFORE_WINDOW = Instant.parse("2026-12-19T13:44:00Z");
  private static final Instant AFTER_WINDOW = Instant.parse("2026-12-19T13:51:00Z");

  private WorldBossProductionFacadeRegression() {}

  public static void main(String[] args) throws Exception {
    verifyEmptyDisabledAndCorruptCatalogFailClosed();
    verifyHotAddedXmlIdempotentSpawnAndLifecycle();
    verifyCombatBridgeScalingAndGuards();
    verifyEndToEndKillQueryRefreshAndRewardClaim();
    verifyOverdueExpirationWhenCatalogRemoved();
    System.out.println("PASS WorldBossProductionFacadeRegression: all 5 cases verified");
  }

  private static void verifyEmptyDisabledAndCorruptCatalogFailClosed() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-empty-");
    Path resRoot = tmpDir.resolve("res");
    Files.createDirectories(resRoot);
    try (Database db = openDb(tmpDir)) {
      var scheduler = WorldBossRuntimeScheduler.forManualTick(db, resRoot);
      check(scheduler.tick(IN_WINDOW).isEmpty(), "empty resource dir tick must return empty");
      check(!hasSchema(db), "empty resource dir tick must not create wb_instances");

      var noCatalogHit = WorldBossCombatBridge.onStageDamage(
          db, resRoot, "WB_Stage_01", 101L, "Hero", 10L, 1, 50_000L, false, IN_WINDOW);
      check(!noCatalogHit.applied() && "catalog_unavailable".equals(noCatalogHit.reason()),
          "missing catalog hit must fail closed");
      check(!hasSchema(db), "fail-closed combat bridge must not create schema");

      writeXml(resRoot, validXml(false));
      check(scheduler.tick(IN_WINDOW).isEmpty(), "disabled XML tick must return empty");
      check(!hasSchema(db), "disabled XML tick must not create wb_instances");

      writeXml(resRoot, "<broken-xml>");
      check(scheduler.tick(IN_WINDOW).isEmpty(), "corrupt XML tick must degrade safely");
      check(!hasSchema(db), "corrupt XML tick must not create wb_instances");
      System.out.println("Case 1 (empty/disabled/corrupt XML fail-closed zero-schema): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyHotAddedXmlIdempotentSpawnAndLifecycle() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-spawn-");
    Path resRoot = tmpDir.resolve("res");
    Files.createDirectories(resRoot);
    try (Database db = openDb(tmpDir)) {
      var scheduler = WorldBossRuntimeScheduler.forManualTick(db, resRoot);
      check(scheduler.tick(IN_WINDOW).isEmpty(), "initial missing XML must return empty");
      check(!hasSchema(db), "initial missing XML must not create schema");

      writeXml(resRoot, validXml(true));
      Optional<WorldBossCatalog> loaded = WorldBossCatalog.load(resRoot);
      check(loaded.isPresent(), "hot-added XML must load");
      check(WorldBossRuntimeScheduler.resolveIntervalSeconds(Optional.empty()) == 30L,
          "default interval fallback must be 30s");
      check(WorldBossRuntimeScheduler.resolveIntervalSeconds(loaded) == 2L,
          "catalog updateInterval=2 must be honored");

      var first = scheduler.tick(IN_WINDOW);
      var second = scheduler.tick(IN_WINDOW.plusSeconds(15));
      check(first.isPresent() && second.isPresent(), "hot-added XML must open active window");
      check(first.get().instanceId() == second.get().instanceId(),
          "repeated tick in same window must be idempotent");
      check(instanceCount(db) == 1, "wb_instances must contain exactly 1 row");
      check("WB_Stage_01".equals(first.get().stageId()) && "WB_Npc_01".equals(first.get().npcId()),
          "spawned instance must bind catalog stageId and npcId");

      try (WorldBossRuntimeScheduler live = WorldBossRuntimeScheduler.start(db, resRoot)) {
        check(!live.isClosed(), "started scheduler must be active");
        live.run();
        check(live.isClosed(), "Runnable shutdown handle must close scheduler");
      }
      System.out.println("Case 2 (hot-added XML idempotent spawn & graceful lifecycle): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCombatBridgeScalingAndGuards() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-combat-");
    Path resRoot = tmpDir.resolve("res");
    Files.createDirectories(resRoot);
    writeXml(resRoot, validXml(true));
    WorldBossCatalog catalog = WorldBossCatalog.load(resRoot).orElseThrow();
    try (Database db = openDb(tmpDir)) {
      var scheduler = WorldBossRuntimeScheduler.forManualTick(db, resRoot);
      var inst = scheduler.tick(IN_WINDOW).orElseThrow();

      var blankStage = WorldBossCombatBridge.onStageDamage(
          db, catalog, "  ", 101L, "HeroPhys", 10L, 1, 40_000L, false, IN_WINDOW);
      check(!blankStage.applied() && "invalid_stage".equals(blankStage.reason()),
          "blank stageId must be rejected");

      var wrongStage = WorldBossCombatBridge.onStageDamage(
          db, catalog, "Normal_Dungeon_01", 101L, "HeroPhys", 10L, 1, 40_000L, false, IN_WINDOW);
      check(!wrongStage.applied() && "stage_mismatch".equals(wrongStage.reason())
          && wrongStage.remainingHp() == 1000L, "non-target stage must be bypassed");

      var wrongNpc = WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", "Other_Npc", 101L, "HeroPhys", 10L, 1, 40_000L, false, IN_WINDOW);
      check(!wrongNpc.applied() && "npc_mismatch".equals(wrongNpc.reason()),
          "non-target npcId must be bypassed");

      var beforeWin = WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", 101L, "HeroPhys", 10L, 1, 40_000L, false, BEFORE_WINDOW);
      var afterWin = WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", 101L, "HeroPhys", 10L, 1, 40_000L, false, AFTER_WINDOW);
      check(!beforeWin.applied() && "outside_window".equals(beforeWin.reason()),
          "before-window hit must be rejected");
      check(!afterWin.applied() && "outside_window".equals(afterWin.reason()),
          "after-window hit must be rejected");
      check(currentHp(db, inst.instanceId()) == 1000L, "rejected hits must not change HP");

      // Physical: 40_000 * 1.5 / 200 = 300
      var physHit = WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", 101L, "HeroPhys", 10L, 1, 40_000L, false, IN_WINDOW.plusSeconds(5));
      check(physHit.applied() && physHit.appliedDamage() == 300L && physHit.remainingHp() == 700L,
          "physical scaled damage mismatch: " + physHit);

      // Elemental: 40_000 * 2.0 / 200 = 400
      var elemHit = WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", 102L, "HeroElem", 20L, 2, 40_000L, true, IN_WINDOW.plusSeconds(10));
      check(elemHit.applied() && elemHit.appliedDamage() == 400L && elemHit.remainingHp() == 300L,
          "elemental scaled damage mismatch: " + elemHit);

      check(damageLogAmount(db, inst.instanceId(), 101L) == 300L, "wb_damage_log for 101 must be 300");
      check(damageLogAmount(db, inst.instanceId(), 102L) == 400L, "wb_damage_log for 102 must be 400");
      System.out.println("Case 3 (physical/elemental scaling & stage/window guards): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyEndToEndKillQueryRefreshAndRewardClaim() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-e2e-");
    Path resRoot = tmpDir.resolve("res");
    Files.createDirectories(resRoot);
    writeXml(resRoot, validXml(true));
    WorldBossCatalog catalog = WorldBossCatalog.load(resRoot).orElseThrow();
    try (Database db = openDb(tmpDir)) {
      seedInventorySchema(db, 32);
      var scheduler = WorldBossRuntimeScheduler.forManualTick(db, resRoot);
      var inst = scheduler.tick(IN_WINDOW).orElseThrow();

      // Char 101 deals 300 physical; Char 102 deals 400 elemental; Char 101 finishes remaining 300
      WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", 101L, "HeroPhys", 10L, 1, 40_000L, false, IN_WINDOW.plusSeconds(5));
      WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", 102L, "HeroElem", 20L, 2, 40_000L, true, IN_WINDOW.plusSeconds(10));
      var killHit = WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", 101L, "HeroPhys", 10L, 1, 40_000L, true, IN_WINDOW.plusSeconds(15));
      check(killHit.applied() && killHit.killedNow() && killHit.appliedDamage() == 300L
          && killHit.remainingHp() == 0L && "KILLED".equals(killHit.status()),
          "killing blow must transition instance to KILLED: " + killHit);

      var postKill = WorldBossCombatBridge.onStageDamage(
          db, catalog, "WB_Stage_01", 102L, "HeroElem", 20L, 2, 10_000L, true, IN_WINDOW.plusSeconds(20));
      check(!postKill.applied() && "not_active".equals(postKill.reason()),
          "post-kill hit must be rejected");

      Instant afterKill = IN_WINDOW.plusSeconds(25);
      // 0xC356 -> 0xD479 infoPacket
      Packet info = WorldBossQueries.infoPacket(db, 101L, afterKill);
      check(info.opcode() == 0xD479, "infoPacket opcode must be 0xD479");
      ByteBuffer infoBuf = ByteBuffer.wrap(info.body()).order(ByteOrder.LITTLE_ENDIAN);
      check(infoBuf.getInt(0) == 0 && infoBuf.getInt(4) == 1, "infoPacket bossIndex=0, bossLevel=1");
      check(infoBuf.getLong(16) == 0L && infoBuf.getLong(24) == 600L,
          "infoPacket currentHp=0, dealt=600 for finisher");

      // 0x4BB9 -> 0x9ED3 rewardPacket (before claim)
      Packet rewardBefore = WorldBossQueries.rewardPacket(db, 101L, afterKill);
      check(rewardBefore.opcode() == 0x9ED3, "rewardPacket opcode must be 0x9ED3");
      ByteBuffer rewBuf = ByteBuffer.wrap(rewardBefore.body()).order(ByteOrder.LITTLE_ENDIAN);
      check(rewBuf.getInt(4) == 0 && rewBuf.get(16) == 1 && rewBuf.get(17) == 0,
          "rewardPacket before claim must show hp=0, receivable=1, claimed=0");

      // 0x1ABF refreshWorldBoss
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<String, Object> refreshOverrides = new LinkedHashMap<>();
      WorldBossQueries.refreshWorldBoss(dao, 101, null, refreshOverrides, afterKill);
      check("KILLED".equals(refreshOverrides.get("WindowStatus"))
          && Long.valueOf(0L).equals(refreshOverrides.get("Hp")),
          "0x1ABF refresh must reflect KILLED and Hp=0: " + refreshOverrides);

      // 0xB010 OP_WB_RESULT
      Map<String, Object> resultOverrides = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(
          dao, 101, null, new Packet(WorldBossQueries.OP_WB_RESULT, new byte[0]),
          resultOverrides, catalog, afterKill);
      check(Boolean.TRUE.equals(resultOverrides.get("IsOvercome"))
          && "HeroPhys".equals(resultOverrides.get("PlayerName"))
          && Long.valueOf(1L).equals(resultOverrides.get("Rank_10")),
          "0xB010 result must show overcome=true, finisher=HeroPhys, rank=1: " + resultOverrides);

      // 0x7C2B OP_WB_DMG_REWARD for char 101 + repeat claim rejection
      Map<String, Object> claimOverrides = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(
          dao, 101, null, new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]),
          claimOverrides, catalog, afterKill);
      check(Integer.valueOf(WorldBossQueries.RESULT_OK).equals(claimOverrides.get("Result")),
          "0x7C2B claim for char 101 must succeed: " + claimOverrides);
      check(inventoryRows(db, 101L) > 0, "char 101 inventory must receive claimed rewards");

      Map<String, Object> repeatClaim = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(
          dao, 101, null, new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]),
          repeatClaim, catalog, afterKill);
      check(Integer.valueOf(WorldBossQueries.ERR_ALREADY_CLAIMED).equals(repeatClaim.get("Result")),
          "repeat 0x7C2B claim must fail with ERR_ALREADY_CLAIMED: " + repeatClaim);

      // Direct WorldBossService.claimReward for char 102
      var claim102 = WorldBossService.claimReward(db, inst.instanceId(), 102L, catalog, afterKill);
      check(claim102.claimed() && "claimed".equals(claim102.reason()) && !claim102.items().isEmpty(),
          "char 102 claimReward must succeed: " + claim102);

      // 0x4BB9 rewardPacket after claim
      Packet rewardAfter = WorldBossQueries.rewardPacket(db, 101L, afterKill);
      ByteBuffer rewAfterBuf = ByteBuffer.wrap(rewardAfter.body()).order(ByteOrder.LITTLE_ENDIAN);
      check(rewAfterBuf.get(16) == 0 && rewAfterBuf.get(17) == 1,
          "rewardPacket after claim must show receivable=0, claimed=1");
      System.out.println("Case 4 (kill settlement + 0xC356/0x4BB9/0x1ABF/0xB010/0x7C2B loop): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyOverdueExpirationWhenCatalogRemoved() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-expire-");
    Path resRoot = tmpDir.resolve("res");
    Files.createDirectories(resRoot);
    writeXml(resRoot, validXml(true));
    try (Database db = openDb(tmpDir)) {
      var scheduler = WorldBossRuntimeScheduler.forManualTick(db, resRoot);
      var inst = scheduler.tick(IN_WINDOW).orElseThrow();
      check("ACTIVE".equals(inst.status()), "newly spawned instance must be ACTIVE");

      Files.delete(resRoot.resolve(XML_REL_PATH));
      check(scheduler.tick(AFTER_WINDOW).isEmpty(), "expired tick with removed XML returns empty");
      try (Connection conn = db.open()) {
        var updated = WorldBossService.findById(conn, inst.instanceId()).orElseThrow();
        check("EXPIRED".equals(updated.status()),
            "overdue instance must transition to EXPIRED even if XML removed, got " + updated.status());
      }
      System.out.println("Case 5 (overdue expiration when catalog removed): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void writeXml(Path resRoot, String content) throws Exception {
    Path target = resRoot.resolve(XML_REL_PATH);
    Files.createDirectories(target.getParent());
    Files.writeString(target, content, StandardCharsets.UTF_8);
  }

  private static String validXml(boolean enabled) {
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
            <Name value='wb'/><Cautions value='wb'/><StageId value='WB_Stage_01'/><NpcId value='WB_Npc_01'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='2.0'/><PhysicalBonusRate value='1.5'/>
          <UpdateInterval value='2'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='DmgR'/></item></DamageRewards>
            <GuildRankRewards>
              <item><key value='1'/><value value='GuildR1'/></item>
              <item><key value='2'/><value value='GuildR2'/></item>
            </GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='RankR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='PctR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='DmgR'/><value><key value='Item_Dmg'/><value value='1'/></value></item>
            <item><key value='GuildR1'/><value><key value='Item_Guild1'/><value value='2'/></value></item>
            <item><key value='GuildR2'/><value><key value='Item_Guild2'/><value value='1'/></value></item>
            <item><key value='RankR'/><value><key value='Item_Rank'/><value value='1'/></value></item>
            <item><key value='PctR'/><value><key value='Item_Pct'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(enabled ? "true" : "false");
  }

  private static Database openDb(Path tmpDir) {
    return new Database(
        tmpDir.resolve("wb-facade.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static boolean hasSchema(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.hasSchema(conn);
    }
  }

  private static int instanceCount(Database db) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM wb_instances");
        var rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long currentHp(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.findById(conn, instanceId).orElseThrow().currentHp();
    }
  }

  private static long damageLogAmount(Database db, long instanceId, long charId) throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.playerDamage(conn, instanceId, charId);
    }
  }

  private static int inventoryRows(Database db, long charId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM character_inventory WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void seedInventorySchema(Database db, int slotSize) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT INTO game_character VALUES(101, 1, 'HeroPhys', 60),(102, 2, 'HeroElem', 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES"
          + "(501,'Item_Finish','CONSUME_TAB',99,0,'HIGH',0),"
          + "(502,'Item_Dmg','CONSUME_TAB',99,0,'HIGH',0),"
          + "(503,'Item_Guild1','CONSUME_TAB',99,0,'HIGH',0),"
          + "(504,'Item_Guild2','CONSUME_TAB',99,0,'HIGH',0),"
          + "(505,'Item_Rank','CONSUME_TAB',99,0,'HIGH',0),"
          + "(506,'Item_Pct','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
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
