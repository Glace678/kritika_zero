/* 【模块职责】端到端验证世界领主生产调度门面与战斗伤害适配器的开窗、换算、击杀与协议领奖闭环。
 * 【上游入口与下游输出】独立命令行回归入口，使用隔离 SQLite 库与临时资源目录调用 WorldBossRuntimeScheduler、WorldBossCombatBridge 与 WorldBossQueries。
 * 【线程模型与不变量】覆盖空目录零建表、热补齐 XML 幂等开窗、非目标关卡/窗口外拦截、物理/属性伤害系数换算、击杀收口与后台守护线程优雅关闭。
 * 【安全修改指南（供人类与轻量 AI 阅读）】全部用例使用临时目录并自动清理；不得提交私有 XML 或放宽任何断言。
 */

package org.jfzr.world.zenithboss;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;

public final class WorldBossProductionFacadeRegression {
  private static final String STAGE_ID = "WB_Stage_01";
  private static final String NPC_ID = "WB_Npc_01";
  // 2026-12-19 Saturday 21:45:00+08:00 == 2026-12-19T13:45:00Z
  private static final Instant WINDOW_START = Instant.parse("2026-12-19T13:45:00Z");
  private static final Instant IN_WINDOW = WINDOW_START.plusSeconds(30);
  private static final Instant AFTER_WINDOW = WINDOW_START.plusSeconds(305);

  private WorldBossProductionFacadeRegression() {}

  public static void main(String[] args) throws Exception {
    verifyEmptyAndDisabledFailClosed();
    verifyHotReloadIdempotentSpawnAndCombatKillLoop();
    verifyOverdueExpirationAndLiveDaemonLifecycle();
    verifyExceptionIsolationAndBridgeOverloads();
    System.out.println("PASS WorldBossProductionFacadeRegression: all 4 suites verified");
  }

  private static void verifyEmptyAndDisabledFailClosed() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-empty-");
    Path resRoot = tmpDir.resolve("res");
    Files.createDirectories(resRoot);
    try (Database db = openDb(tmpDir)) {
      WorldBossRuntimeScheduler scheduler = WorldBossRuntimeScheduler.createManual(db, resRoot);
      check(scheduler.tick(IN_WINDOW).isEmpty(), "missing XML must not spawn");
      check(scheduler.intervalSeconds() == WorldBossRuntimeScheduler.DEFAULT_INTERVAL_SECONDS,
          "missing XML must fall back to 30s interval");
      check(!hasSchema(db), "missing XML tick must not create wb_instances table");

      var noCatalogHit = WorldBossCombatBridge.onStageDamage(
          db, (WorldBossCatalog) null, STAGE_ID, 101L, "HeroA", 10L, 1, 50_000L, false, IN_WINDOW);
      check(!noCatalogHit.applied() && "catalog_unavailable".equals(noCatalogHit.reason()),
          "null catalog damage must fail closed");
      check(!hasSchema(db), "null catalog damage must not create schema");

      writeCatalogXml(resRoot, false);
      check(scheduler.tick(IN_WINDOW).isEmpty(), "disabled XML must not spawn");
      check(!hasSchema(db), "disabled XML tick must not create schema");

      WorldBossCatalog disabled = WorldBossCatalog.load(resRoot).orElseThrow();
      var disabledHit = WorldBossCombatBridge.onStageDamage(
          db, disabled, STAGE_ID, 101L, "HeroA", 10L, 1, 50_000L, false, IN_WINDOW);
      check(!disabledHit.applied() && "catalog_unavailable".equals(disabledHit.reason()),
          "disabled catalog damage must fail closed");
      check(WorldBossRuntimeScheduler.clampIntervalSeconds(null) == 30L, "null catalog clamp == 30");
      check(WorldBossRuntimeScheduler.clampIntervalSeconds(disabled) == 30L, "disabled clamp == 30");
      System.out.println("Case 1 (empty & disabled fail-closed, zero schema): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyHotReloadIdempotentSpawnAndCombatKillLoop() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-e2e-");
    Path resRoot = tmpDir.resolve("res");
    Files.createDirectories(resRoot);
    try (Database db = openDb(tmpDir)) {
      seedInventorySchema(db, 20);
      WorldBossRuntimeScheduler scheduler = WorldBossRuntimeScheduler.createManual(db, resRoot);
      check(scheduler.tick(IN_WINDOW).isEmpty() && !hasSchema(db), "before hot-add: no schema");

      writeCatalogXml(resRoot, true);
      WorldBossCatalog catalog = WorldBossCatalog.load(resRoot).orElseThrow();
      check(WorldBossRuntimeScheduler.clampIntervalSeconds(catalog) == 5L, "UpdateInterval == 5s");

      // Outside window before start: still no schema created
      check(scheduler.tick(WINDOW_START.minusSeconds(10)).isEmpty(), "before window: empty");
      check(!hasSchema(db), "before window tick must not create schema");

      // Consecutive ticks inside window: idempotent single instance
      WorldBossService.BossInstance first = scheduler.tick(IN_WINDOW).orElseThrow();
      WorldBossService.BossInstance second = scheduler.tick(IN_WINDOW.plusSeconds(15)).orElseThrow();
      check(first.instanceId() == second.instanceId(), "consecutive ticks must be idempotent");
      check(instanceCount(db) == 1, "wb_instances must contain exactly 1 row");
      check(first.maxHp() == 1000L && first.currentHp() == 1000L, "initial HP == 1000");

      verifyCombatRejectionsAndKill(db, catalog, first.instanceId());
      verifyProtocolQueriesAndRewardClaim(db, catalog, first.instanceId());
      System.out.println("Case 2 (hot-reload idempotent spawn, scaling combat, kill & reward): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCombatRejectionsAndKill(
      Database db, WorldBossCatalog catalog, long instanceId) throws SQLException {
    // Non-target stage, blank stage, wrong NPC, and outside-window reports rejected without HP change
    var wrongStage = WorldBossCombatBridge.onStageDamage(
        db, catalog, "Normal_Dungeon_99", 101L, "HeroA", 10L, 1, 40_000L, false, IN_WINDOW);
    check(!wrongStage.applied() && "stage_mismatch".equals(wrongStage.reason()), "wrong stage rejected");

    var blankStage = WorldBossCombatBridge.onStageDamage(
        db, catalog, "  ", 101L, "HeroA", 10L, 1, 40_000L, false, IN_WINDOW);
    check(!blankStage.applied() && "stage_mismatch".equals(blankStage.reason()), "blank stage rejected");

    var wrongNpc = WorldBossCombatBridge.onStageDamage(
        db, catalog, STAGE_ID, "Wrong_Npc", 101L, "HeroA", 10L, 1, 40_000L, false, IN_WINDOW);
    check(!wrongNpc.applied() && "npc_mismatch".equals(wrongNpc.reason()), "wrong npc rejected");

    var outsideWindow = WorldBossCombatBridge.onStageDamage(
        db, catalog, STAGE_ID, 101L, "HeroA", 10L, 1, 40_000L, false, AFTER_WINDOW);
    check(!outsideWindow.applied() && "outside_window".equals(outsideWindow.reason()),
        "outside window rejected");
    check(currentHp(db, instanceId) == 1000L, "rejected hits must not change Boss HP");

    // Physical hit: floor(40000 * 1.5 / 200) = 300 -> HP 700
    var phys = WorldBossCombatBridge.onStageDamage(
        db, catalog, STAGE_ID, NPC_ID, 101L, "HeroA", 10L, 1, 40_000L, false, IN_WINDOW.plusSeconds(20));
    check(phys.applied() && phys.appliedDamage() == 300L && phys.remainingHp() == 700L && !phys.killedNow(),
        "physical scaled damage == 300, remaining == 700");

    // Elemental hit: floor(50000 * 2.0 / 200) = 500 -> HP 200
    var elem = WorldBossCombatBridge.onStageDamage(
        db, catalog, STAGE_ID, 102L, "HeroB", 20L, 2, 50_000L, true, IN_WINDOW.plusSeconds(25));
    check(elem.applied() && elem.appliedDamage() == 500L && elem.remainingHp() == 200L && !elem.killedNow(),
        "elemental scaled damage == 500, remaining == 200");

    // Killing blow (overkill): floor(100000 * 1.5 / 200) = 750, clamped to 200 -> KILLED
    var kill = WorldBossCombatBridge.onStageDamage(
        db, catalog, STAGE_ID, 101L, "HeroA", 10L, 1, 100_000L, false, IN_WINDOW.plusSeconds(30));
    check(kill.applied() && kill.appliedDamage() == 200L && kill.remainingHp() == 0L
        && kill.killedNow() && "KILLED".equals(kill.status()),
        "killing blow clamps HP to 0 and transitions to KILLED");

    // Post-kill hit rejected
    var postKill = WorldBossCombatBridge.onStageDamage(
        db, catalog, STAGE_ID, 102L, "HeroB", 20L, 2, 50_000L, true, IN_WINDOW.plusSeconds(35));
    check(!postKill.applied() && "not_active".equals(postKill.reason()) && postKill.remainingHp() == 0L,
        "post-kill damage rejected with HP 0");

    // HeroA dealt 300 + 200 = 500 (finisher), HeroB dealt 500 (earlier update, ties broken by updated_at)
    var board = WorldBossService.leaderboard(db, instanceId, 10);
    check(board.size() == 2 && board.get(0).totalDamage() == 500L && board.get(1).totalDamage() == 500L,
        "wb_damage_log recorded both contributors");
  }

  private static void verifyProtocolQueriesAndRewardClaim(
      Database db, WorldBossCatalog catalog, long instanceId) throws SQLException {
    Instant queryTime = IN_WINDOW.plusSeconds(40);
    Packet info = WorldBossQueries.infoPacket(db, 101L, queryTime);
    check(info.opcode() == 0xD479 && info.body().length > 32, "infoPacket (0xC356->0xD479) non-empty");

    Packet rewardBefore = WorldBossQueries.rewardPacket(db, 101L, queryTime);
    check(rewardBefore.opcode() == 0x9ED3 && rewardBefore.body().length == 18, "rewardPacket (0x4BB9->0x9ED3)");
    check(rewardBefore.body()[16] == 1 && rewardBefore.body()[17] == 0, "reward receivable=1 claimed=0");

    P12WaveStateDao dao = new P12WaveStateDao(db);
    Map<String, Object> refreshOverrides = new LinkedHashMap<>();
    WorldBossQueries.refreshWorldBoss(dao, 101, null, refreshOverrides, queryTime);
    check(Integer.valueOf(WorldBossQueries.RESULT_OK).equals(refreshOverrides.get("Result"))
        && "KILLED".equals(refreshOverrides.get("WindowStatus"))
        && Long.valueOf(0L).equals(refreshOverrides.get("Hp")),
        "refreshWorldBoss (0x1ABF) reflects KILLED state");

    Map<String, Object> resultOverrides = new LinkedHashMap<>();
    WorldBossQueries.handleRankSystemPacket(
        dao, 101, null, new Packet(WorldBossQueries.OP_WB_RESULT, new byte[0]),
        resultOverrides, catalog, queryTime);
    check(Boolean.TRUE.equals(resultOverrides.get("IsOvercome"))
        && Long.valueOf(500L).equals(resultOverrides.get("Contribute_12")),
        "OP_WB_RESULT (0xB010) reflects kill and contribution");

    // Claim via WorldBossService.claimReward (HeroA) + idempotent repeat
    var claim1 = WorldBossService.claimReward(db, instanceId, 101L, catalog, queryTime);
    check(claim1.claimed() && !claim1.alreadyClaimed() && !claim1.items().isEmpty(),
        "HeroA claimReward succeeded");
    var claim1Repeat = WorldBossService.claimReward(db, instanceId, 101L, catalog, queryTime);
    check(!claim1Repeat.claimed() && claim1Repeat.alreadyClaimed(),
        "HeroA repeat claimReward is idempotent");

    Packet rewardAfter = WorldBossQueries.rewardPacket(db, 101L, queryTime);
    check(rewardAfter.body()[16] == 0 && rewardAfter.body()[17] == 1, "after claim: receivable=0 claimed=1");

    // Claim via OP_WB_DMG_REWARD (0x7C2B) for HeroB
    Map<String, Object> claimOverrides = new LinkedHashMap<>();
    WorldBossQueries.handleRankSystemPacket(
        dao, 102, null, new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]),
        claimOverrides, catalog, queryTime);
    check(Integer.valueOf(WorldBossQueries.RESULT_OK).equals(claimOverrides.get("Result")),
        "HeroB claim via 0x7C2B succeeded");
    Map<String, Object> claimRepeatOverrides = new LinkedHashMap<>();
    WorldBossQueries.handleRankSystemPacket(
        dao, 102, null, new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]),
        claimRepeatOverrides, catalog, queryTime);
    check(Integer.valueOf(WorldBossQueries.ERR_ALREADY_CLAIMED).equals(claimRepeatOverrides.get("Result")),
        "HeroB repeat 0x7C2B returns ERR_ALREADY_CLAIMED");
  }

  private static void verifyOverdueExpirationAndLiveDaemonLifecycle() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-daemon-");
    Path resRoot = tmpDir.resolve("res");
    Files.createDirectories(resRoot);
    writeCatalogXml(resRoot, true);
    try (Database db = openDb(tmpDir)) {
      // Live daemon thread spawns active window immediately using injected fixed clock
      try (WorldBossRuntimeScheduler live = WorldBossRuntimeScheduler.start(
          db, WorldBossRuntimeScheduler.catalogSupplierFor(resRoot), () -> IN_WINDOW)) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (instanceCount(db) == 0 && System.nanoTime() < deadline) {
          Thread.sleep(20L);
        }
        check(instanceCount(db) == 1, "live daemon scheduler spawned active instance");
        live.stopHandle().run();
        live.close();
        check(live.isClosed(), "scheduler close() is idempotent");
      }

      // Disable XML and tick after window end -> existing ACTIVE instance expires cleanly
      writeCatalogXml(resRoot, false);
      WorldBossRuntimeScheduler manual = WorldBossRuntimeScheduler.createManual(db, resRoot);
      check(manual.tick(AFTER_WINDOW).isEmpty(), "disabled XML after window returns empty");
      try (Connection conn = db.open()) {
        var latest = WorldBossService.latestInstance(conn, AFTER_WINDOW).orElseThrow();
        check("EXPIRED".equals(latest.status()), "overdue ACTIVE instance expired to EXPIRED");
      }
      System.out.println("Case 3 (overdue expiration & live daemon lifecycle): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyExceptionIsolationAndBridgeOverloads() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-facade-iso-");
    Path resRoot = tmpDir.resolve("res");
    Path xmlPath = resRoot.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    Files.writeString(xmlPath, "<!DOCTYPE allm><allm><broken", StandardCharsets.UTF_8);
    try (Database db = openDb(tmpDir)) {
      WorldBossRuntimeScheduler corruptSched = WorldBossRuntimeScheduler.createManual(db, resRoot);
      check(corruptSched.tick(IN_WINDOW).isEmpty(), "corrupt/XXE XML must not throw in scheduler");
      check(!hasSchema(db), "corrupt XML tick must not create schema");

      var corruptHit = WorldBossCombatBridge.onStageDamage(
          db, resRoot, STAGE_ID, 101L, "HeroA", 10L, 1, 50_000L, false, IN_WINDOW);
      check(!corruptHit.applied() && "catalog_unavailable".equals(corruptHit.reason()),
          "corrupt/XXE XML must fail closed in combat bridge");

      WorldBossRuntimeScheduler throwingSched = WorldBossRuntimeScheduler.createManual(
          db, () -> { throw new IllegalStateException("simulated supplier error"); });
      check(throwingSched.tick(IN_WINDOW).isEmpty(), "throwing supplier isolated in scheduler");

      WorldBossCombatBridge throwingBridge = new WorldBossCombatBridge(
          db, () -> { throw new IllegalStateException("simulated bridge supplier error"); });
      var isolated = throwingBridge.onStageDamage(
          STAGE_ID, 101L, "HeroA", 10L, 1, 50_000L, false, IN_WINDOW);
      check(!isolated.applied() && "catalog_unavailable".equals(isolated.reason()),
          "throwing supplier isolated in combat bridge");

      // Valid XML via instance facade & Path overload
      writeCatalogXml(resRoot, true);
      corruptSched.tick(IN_WINDOW).orElseThrow();
      WorldBossCombatBridge pathBridge = new WorldBossCombatBridge(db, resRoot);
      var instanceHit = pathBridge.onStageDamage(
          STAGE_ID, NPC_ID, 101L, "HeroA", 10L, 1, 40_000L, false, IN_WINDOW.plusSeconds(5));
      check(instanceHit.applied() && instanceHit.appliedDamage() == 300L && instanceHit.remainingHp() == 700L,
          "instance bridge facade applied physical scaled damage");
      System.out.println("Case 4 (exception isolation & bridge overloads): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void writeCatalogXml(Path resRoot, boolean enabled) throws IOException {
    Path xmlPath = resRoot.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    String xml = """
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
            <Name value='facade-boss'/><Cautions value='facade'/><StageId value='%s'/>
            <NpcId value='%s'/><BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='2.0'/><PhysicalBonusRate value='1.5'/>
          <UpdateInterval value='5'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='Finish'/>
            <DamageRewards><item><key value='0'/><value value='Finish'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='Finish'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='Finish'/></item>
            </PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='Finish'/></item>
            </PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems><item><key value='Finish'/><value><key value='Item_Finish'/><value value='1'/></value>
          </item></RewardItems>
        </WorldBossInfo></allm>
        """.formatted(enabled ? "true" : "false", STAGE_ID, NPC_ID);
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
  }

  private static boolean hasSchema(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.hasSchema(conn);
    }
  }

  private static int instanceCount(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      if (!WorldBossService.hasSchema(conn)) {
        return 0;
      }
      try (var st = conn.createStatement(); var rs = st.executeQuery("SELECT count(*) FROM wb_instances")) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long currentHp(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.findById(conn, instanceId).orElseThrow().currentHp();
    }
  }

  private static Database openDb(Path tmpDir) {
    return new Database(
        tmpDir.resolve("wb-facade.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void seedInventorySchema(Database db, int slotSize) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT INTO game_character VALUES(101, 1, 'HeroA', 60),(102, 2, 'HeroB', 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES(501,'Item_Finish','CONSUME_TAB',99,0,'HIGH',0)");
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
      throw new AssertionError("WorldBossProductionFacadeRegression failed: " + msg);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort cleanup of temp test directory.
        }
      });
    } catch (IOException ignored) {
      // Best-effort cleanup of temp test directory.
    }
  }
}
