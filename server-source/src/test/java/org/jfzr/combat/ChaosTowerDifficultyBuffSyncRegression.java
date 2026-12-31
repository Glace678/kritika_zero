package org.jfzr.combat;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Random;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Targeted regression for Chaos Tower difficulty unlock & consumption,
 * atomic random buff claiming, and SyncChaosTower (0x73D2) snapshot emission.
 */
public final class ChaosTowerDifficultyBuffSyncRegression {
  private static final String TEMPLATE_STAGE = "Ep01Stage01";
  private static final String TEMPLATE_SECTOR = "Sector01";

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("chaos-tower-regression-");
    Path resDir = work.resolve("resources");
    Path dbPath = work.resolve("test.sqlite");
    seedResources(resDir);

    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resourceRoot");
    String prevResDot = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    System.setProperty("jfzr.resource.root", resDir.toString());

    GameContext ctx = null;
    try {
      ServerConfig config = ServerConfig.load();
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      seedDatabase(db);
      ctx = constructContext(config, db);
      ctx.accounts().findOrCreate("tower_user", "");
      var role = ctx.characters().create("tower_user", 0, "TowerTester", 1, 60, null, null);
      int charId = (int) role.id();
      P12WaveStateDao dao = new P12WaveStateDao(ctx.database());

      testPlanFilesDifficultyCatalog(work, resDir);
      testDifficultySelectionAndUnlockProgression(ctx, dao, resDir, charId);
      testCreateConsumesPersistedDifficulty(ctx.database(), dao, resDir, charId);
      testFullEntryPacketGate(ctx, dao, resDir);
      testOverTierSettlementDoesNotLaunderUnlock(ctx, dao, resDir);
      testSessionBindDifficultyClampingAndStartPacket(ctx, dao, resDir);
      testAtomicTowerBuffClaim(resDir);
      testSyncChaosTowerWirePayloads(ctx, resDir, charId);
      testFinalFloorClearEmitsSingleSyncClear(ctx, resDir, charId);

      System.out.println("CHAOS_TOWER_DIFFICULTY_BUFF_SYNC_REGRESSION OK");
    } finally {
      if (ctx != null) {
        ctx.close();
      }
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resourceRoot", prevRes);
      restoreProperty("jfzr.resource.root", prevResDot);
      deleteRecursively(work);
    }
  }

  private static void testPlanFilesDifficultyCatalog(Path work, Path resDir) {
    NavigableSet<Integer> loaded = ChaosTowerPlanFiles.validDifficulties(resDir);
    check(loaded.equals(Set.of(1, 2, 3)), "expected configured tiers [1,2,3], got " + loaded);

    Path missingDir = work.resolve("no-xml-here");
    NavigableSet<Integer> missing = ChaosTowerPlanFiles.validDifficulties(missingDir);
    check(missing.isEmpty(), "missing XML must return empty difficulty set");
  }

  private static void testDifficultySelectionAndUnlockProgression(
      GameContext ctx, P12WaveStateDao dao, Path resDir, int charId) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("tower-select", channel, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(1001);

      // Out-of-range and locked difficulties must be rejected for fresh character (default cap = 1)
      sendSelectDifficulty(ctx.database(), session, 0);
      sendSelectDifficulty(ctx.database(), session, -1);
      sendSelectDifficulty(ctx.database(), session, 4);
      sendSelectDifficulty(ctx.database(), session, 2);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 0,
          "out-of-range or locked difficulty must not persist");

      // Tier 1 is unlocked by default
      sendSelectDifficulty(ctx.database(), session, 1);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 1,
          "tier 1 must be selectable by default");

      // Clear final floor of tier 1 -> unlocks tier 2 atomically
      ChaosTower tier1 = ChaosTower.create(ctx.database(), resDir, charId, 1, new Random(11));
      advanceToLastFloor(tier1);
      settleFinalFloor(ctx, session, tier1, "run-tier1-a", 1);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 2,
          "clearing tier 1 must unlock tier 2");

      // Replaying same run_id is idempotent (must not advance further)
      settleFinalFloor(ctx, session, tier1, "run-tier1-a", 1);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 2,
          "duplicate settlement run_id must remain at tier 2");

      // Clearing tier 1 again with a new run_id must not jump to tier 3
      settleFinalFloor(ctx, session, tier1, "run-tier1-b", 1);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 2,
          "re-clearing tier 1 must stay at tier 2");

      // Now tier 2 is selectable, while tier 3 is still locked
      sendSelectDifficulty(ctx.database(), session, 3);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 1,
          "tier 3 must remain rejected while max unlocked is 2");
      sendSelectDifficulty(ctx.database(), session, 2);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 2,
          "tier 2 must be selectable after unlocking");

      // Clear final floor of tier 2 -> unlocks tier 3
      ChaosTower tier2 = ChaosTower.create(ctx.database(), resDir, charId, 2, new Random(22));
      advanceToLastFloor(tier2);
      settleFinalFloor(ctx, session, tier2, "run-tier2-a", 2);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 3,
          "clearing tier 2 must unlock tier 3");

      // Clear final floor of tier 3 (max configured) -> stays capped at 3
      ChaosTower tier3 = ChaosTower.create(ctx.database(), resDir, charId, 3, new Random(33));
      advanceToLastFloor(tier3);
      settleFinalFloor(ctx, session, tier3, "run-tier3-a", 3);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 3,
          "clearing max configured tier must stay capped at 3");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCreateConsumesPersistedDifficulty(
      Database db, P12WaveStateDao dao, Path resDir, int charId) {
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "3", 3);
    dao.upsertProgressionState(charId, "chaos_tower_difficulty", "2", 2);

    // Default/empty difficulty (0 or 1) consumes persisted tier 2
    ChaosTower fromZero = ChaosTower.create(db, resDir, charId, 0, new Random(101));
    check(fromZero.difficulty() == 2, "difficulty=0 must consume persisted tier 2");
    check(
        Math.abs(fromZero.rule().attack() - 2.0) < 1e-6,
        "tier 2 floor attack multiplier must be applied");

    ChaosTower fromDefault = ChaosTower.create(db, resDir, charId, 1, new Random(102));
    check(fromDefault.difficulty() == 2, "difficulty=1 must consume persisted tier 2");

    // Explicit non-default valid difficulty is still respected
    ChaosTower explicit = ChaosTower.create(db, resDir, charId, 3, new Random(103));
    check(explicit.difficulty() == 3, "explicit tier 3 must be honored");
    check(
        Math.abs(explicit.rule().attack() - 3.0) < 1e-6,
        "tier 3 floor attack multiplier must be applied");

    // Legacy 4-arg create remains compatible
    ChaosTower legacy = ChaosTower.create(db, resDir, 2, new Random(104));
    check(legacy.difficulty() == 2, "legacy 4-arg create must preserve explicit tier 2");

    // Locked tier must throw IllegalArgumentException when max unlocked is 1
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "1", 1);
    dao.upsertProgressionState(charId, "chaos_tower_difficulty", "3", 3);
    boolean rejectedLocked = false;
    try {
      ChaosTower.create(db, resDir, charId, 3, new Random(105));
    } catch (IllegalArgumentException expected) {
      rejectedLocked = true;
    }
    check(rejectedLocked, "上限为 1 时直接创建 3 层混沌之塔必须抛出 IllegalArgumentException");

    // Stale persisted tier 3 must clamp safely to max unlocked = 1 for both requested = 1 and 0
    ChaosTower fallbackTier1 = ChaosTower.create(db, resDir, charId, 1, new Random(106));
    check(
        fallbackTier1.difficulty() == 1,
        "历史残留超限选层 3 不得在上限为 1 时借默认请求越级，应回落至 1 层");

    ChaosTower fallbackZeroStale = ChaosTower.create(db, resDir, charId, 0, new Random(107));
    check(
        fallbackZeroStale.difficulty() == 1,
        "历史残留超限选层 3 且请求难度 0 时必须安全裁剪至上限 1 层，不令玩家卡死");

    // 3-arg loadMaxUnlockedDifficulty fallback checks
    check(
        ChaosTowerPlanFiles.loadMaxUnlockedDifficulty(null, charId, 1) == 1,
        "db 为空时 loadMaxUnlockedDifficulty 必须回退至 minDifficulty=1");
    check(
        ChaosTowerPlanFiles.loadMaxUnlockedDifficulty(db, 0, 1) == 1,
        "characterId<=0 时 loadMaxUnlockedDifficulty 必须回退至 minDifficulty=1");
    check(
        ChaosTowerPlanFiles.loadMaxUnlockedDifficulty(db, 999_999, 1) == 1,
        "缺失记录时 loadMaxUnlockedDifficulty 必须回退至 minDifficulty=1");

    // Restore unlocked cap for subsequent wire payload tests
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "3", 3);
    dao.upsertProgressionState(charId, "chaos_tower_difficulty", "2", 2);
  }

  private static void testFullEntryPacketGate(
      GameContext ctx, P12WaveStateDao dao, Path resDir) throws Exception {
    ctx.accounts().findOrCreate("tower_gate_user", "");
    var role = ctx.characters().create("tower_gate_user", 0, "TowerGateTester", 1, 60, null, null);
    int gateCharId = (int) role.id();
    seedGateCharacterLicenses(ctx.database(), gateCharId);
    dao.upsertProgressionState(gateCharId, "chaos_tower_max_difficulty", "1", 1);

    GameHandler handler = new GameHandler(ctx);
    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("tower-entry-gate", channel, Stage.GAME);
      session.account("tower_gate_user");
      session.characterId(gateCharId);
      session.playerSerial(3003);
      session.currentStage("TestVillage");
      session.villageEntry(true);
      session.dungeonDifficulty(1);
      ctx.sessions().claimAccountOwnership(session);

      // 用例 B：上限为 1 时通过 0xD20F 请求 3 层，必须在扣费前拒绝并返回 1293 错误码 9
      handler.onPacket(session, new Packet(53775, encodeStartStageBody(ChaosTower.ID, 3)));
      List<WireFrame> lockedFrames = drainAllFrames(channel);
      byte[] expectedReject = StageLicenseCodec.failure("TowerGateTester", 9);
      boolean sawCode9 =
          lockedFrames.stream()
              .anyMatch(f -> f.opcode() == StageLicenseCodec.FAILED && Arrays.equals(f.body(), expectedReject));
      check(sawCode9, "未解锁 3 层通过 0xD20F 进本必须下发 1293 错误码 9 拒绝包");
      check(!session.stageRoom().combat().hasTower(), "被拒绝进本后不得创建混沌之塔实例");
      check(
          !DungeonEntry.allowCrossStage(ctx, session, ChaosTower.ID, 3, "VERY_HARD", false),
          "未解锁 3 层时 allowCrossStage 也必须拒绝跨图进入混沌之塔");
      check(
          queryInt(ctx.database(), "SELECT COUNT(*) FROM character_fatigue WHERE character_id=" + gateCharId) == 0,
          "未解锁高层被拒时疲劳必须零变更");
      check(
          queryInt(ctx.database(), "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=" + gateCharId) == 0,
          "未解锁高层被拒时每日进本次数必须零变更");
      check(
          dao.loadProgressionLevel(gateCharId, "chaos_tower_max_difficulty", 0) == 1,
          "未解锁高层被拒时 chaos_tower_max_difficulty 必须保持 1");

      // 用例 A：解锁 2 层并选定 2 层后，发送默认难度 1 的 0xD20F，验证全链路难度同步与终层翻牌解锁
      dao.upsertProgressionState(gateCharId, "chaos_tower_max_difficulty", "2", 2);
      session.villageEntry(false);
      sendSelectDifficulty(ctx.database(), session, 2);
      session.villageEntry(true);
      check(
          dao.loadProgressionLevel(gateCharId, "chaos_tower_difficulty", 0) == 2,
          "0x2438 选定已解锁 2 层必须持久化成功");

      handler.onPacket(session, new Packet(53775, encodeStartStageBody(ChaosTower.ID, 1)));
      List<WireFrame> enterFrames = drainAllFrames(channel);
      boolean sawFailure = enterFrames.stream().anyMatch(f -> f.opcode() == StageLicenseCodec.FAILED);
      check(!sawFailure, "已解锁并选定 2 层后发送默认 0xD20F 不得收到 1293 拒绝包");
      check(session.stageRoom().combat().hasTower(), "成功进入混沌之塔后必须绑定塔实例");
      ChaosTower activeTower = session.stageRoom().combat().tower();
      check(activeTower != null && activeTower.difficulty() == 2, "默认 0xD20F 必须生效已选的 2 层难度");
      check(session.dungeonDifficulty() == 2, "会话 dungeonDifficulty 必须同步为有效塔难度 2");
      check(
          Math.abs(activeTower.rule().attack() - 2.0) < 1e-6,
          "2 层混沌之塔怪物倍率必须与 2 层配置一致");

      // 验证 StartStage(36249) 与 SyncChaosTower(0x73D2) 下发的难度均为 2
      WireFrame startFrame =
          enterFrames.stream().filter(f -> f.opcode() == 36249).findFirst().orElse(null);
      check(startFrame != null, "进入混沌之塔必须下发 StartStage(36249)");
      NativeWireCodec.Decoded startDecoded =
          StageLifecycleNativeCodec.decode(36249, startFrame.body());
      check(asLong(startDecoded.values(), "Difficulty") == 2L, "StartStage(36249) 难度必须为 2");

      WireFrame syncFrame =
          enterFrames.stream()
              .filter(f -> f.opcode() == ChaosTower.OP_SYNC_CHAOS_TOWER)
              .findFirst()
              .orElse(null);
      check(syncFrame != null, "进入混沌之塔必须下发 SyncChaosTower(0x73D2)");
      Map<String, Object> syncInfo =
          asMap(
              NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, syncFrame.body())
                  .values(),
              "Info");
      check(asLong(syncInfo, "Difficulty") == 2L, "SyncChaosTower(0x73D2) 难度必须为 2");

      // 通关第 20 层 -> stage_settlement_run.difficulty 为 HARD -> StageSettlementSync.claim 翻牌成功 -> 解锁 3 层
      advanceToLastFloor(activeTower);
      var combat = session.stageRoom().combat();
      var settlementField = combat.getClass().getDeclaredField("settlement");
      settlementField.setAccessible(true);
      Object settlement = settlementField.get(combat);
      var publish = settlement.getClass().getDeclaredMethod("publish");
      publish.setAccessible(true);
      publish.invoke(settlement);
      activeTower.prepareSettlement(ctx, session);

      StageSettlementDao settlementDao = new StageSettlementDao(ctx.database());
      StageSettlementDao.Run run = settlementDao.find(gateCharId, session.dungeonRunId());
      check(run != null && "HARD".equals(run.difficulty()), "2 层终层结算 stage_settlement_run.difficulty 必须为 HARD");

      activeTower.reserveServiceSlot(session);
      new StageSettlementSync(ctx).claim(session, new PacketWriter().u32(0).toByteArray());
      StageSettlementDao.Run claimedRun = settlementDao.find(gateCharId, session.dungeonRunId());
      check(
          claimedRun != null && Integer.valueOf(0).equals(claimedRun.chosenIndex()),
          "会话难度与结算难度一致时 StageSettlementSync.claim 必须成功翻牌领奖");
      check(
          dao.loadProgressionLevel(gateCharId, "chaos_tower_max_difficulty", 0) == 3,
          "2 层通关结算后 chaos_tower_max_difficulty 必须推进为 3");

      // 工厂层纵深校验：上限恢复为 1 时直接调五参数 ChaosTower.create 请求 3 层抛出 IllegalArgumentException
      dao.upsertProgressionState(gateCharId, "chaos_tower_max_difficulty", "1", 1);
      boolean factoryRejected = false;
      try {
        ChaosTower.create(ctx.database(), resDir, gateCharId, 3, new Random(205));
      } catch (IllegalArgumentException expected) {
        factoryRejected = true;
      }
      check(factoryRejected, "工厂层 ChaosTower.create 在上限为 1 时请求 3 层必须抛出 IllegalArgumentException");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testOverTierSettlementDoesNotLaunderUnlock(
      GameContext ctx, P12WaveStateDao dao, Path resDir) throws Exception {
    ctx.accounts().findOrCreate("tower_launder_user", "");
    var role = ctx.characters().create("tower_launder_user", 0, "TowerLaunderGuard", 1, 60, null, null);
    int charId = (int) role.id();
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "1", 1);

    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("tower-launder", channel, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(3009);
      session.currentStage(ChaosTower.ID);
      session.dungeonDifficulty(1);
      session.dungeonRunId("over-tier-run-1");
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 5_000L);

      var combat = session.stageRoom().combat();
      var settlementField = combat.getClass().getDeclaredField("settlement");
      settlementField.setAccessible(true);
      Object settlement = settlementField.get(combat);
      var publish = settlement.getClass().getDeclaredMethod("publish");
      publish.setAccessible(true);
      publish.invoke(settlement);

      // 用例 D：角色上限为 1，强制以 clearedTier=3 调用 TowerSettlement.prepare，严禁洗白推进解锁上限
      List<TowerSettlement.Reward> rewards = ChaosTower.plan(resDir).rewards().get("R1");
      TowerSettlement.prepare(ctx, session, "R1", rewards, 60, 3);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 1,
          "越级结算 clearedTier=3 时 chaos_tower_max_difficulty 必须保持 1，绝不得洗白升至 3 或 4");
      StageSettlementDao.Run run = new StageSettlementDao(ctx.database()).find(charId, "over-tier-run-1");
      check(
          run != null && "VERY_HARD".equals(run.difficulty()),
          "TowerSettlement.prepare 必须使用 clearedTier 映射结算难度名 VERY_HARD");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testSessionBindDifficultyClampingAndStartPacket(
      GameContext ctx, P12WaveStateDao dao, Path resDir) throws Exception {
    var role = ctx.characters().create("tower_user", 1, "TowerBindTester", 1, 60, null, null);
    int bindCharId = (int) role.id();
    dao.upsertProgressionState(bindCharId, "chaos_tower_max_difficulty", "3", 3);
    dao.upsertProgressionState(bindCharId, "chaos_tower_difficulty", "3", 3);

    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("tower-bind", channel, Stage.GAME);
      session.characterId(bindCharId);
      session.playerSerial(3001);
      session.currentStage(ChaosTower.ID);
      session.dungeonDifficulty(1);

      // 1) 4-arg create (characterId=0) resolves persisted tier 3 during configureEntryTower
      ChaosTower fromPrebuilder = ChaosTower.create(ctx.database(), resDir, 1, new Random(201));
      check(fromPrebuilder.difficulty() == 1, "4-arg create initially holds requested tier 1");
      session.stageRoom().combat().configureEntryTower(session, fromPrebuilder);
      check(
          fromPrebuilder.difficulty() == 3,
          "configureEntryTower must bind persisted chaos_tower_difficulty=3");
      check(
          Math.abs(fromPrebuilder.rule().attack() - 3.0) < 1e-6,
          "bound tower must switch to tier 3 floor rules");
      check(
          session.dungeonDifficulty() == 3,
          "configureEntryTower must write resolved difficulty back to session");

      // 2) StartStage (36249) uses tower difficulty even if session.dungeonDifficulty() is stale
      session.dungeonDifficulty(1);
      Packet startPkt = fromPrebuilder.start(session, null);
      NativeWireCodec.Decoded startDecoded =
          StageLifecycleNativeCodec.decode(36249, startPkt.body());
      check(
          asLong(startDecoded.values(), "Difficulty") == 3L,
          "ChaosTower.start must emit resolved tower difficulty=3 instead of stale session tier");

      // 3) Requested difficulty exceeding chaos_tower_max_difficulty is clamped to unlocked cap
      dao.upsertProgressionState(bindCharId, "chaos_tower_max_difficulty", "2", 2);
      dao.upsertProgressionState(bindCharId, "chaos_tower_difficulty", "2", 2);
      ChaosTower overRequested = ChaosTower.create(ctx.database(), resDir, 3, new Random(202));
      session.stageRoom().combat().configureEntryTower(session, overRequested);
      check(
          overRequested.difficulty() == 2,
          "requested tier 3 must clamp to chaos_tower_max_difficulty=2 on bind");
      check(
          Math.abs(overRequested.rule().attack() - 2.0) < 1e-6,
          "clamped tower must apply tier 2 floor rules");
      check(session.dungeonDifficulty() == 2, "session difficulty must reflect clamped tier 2");

      // 4) Persisted difficulty exceeding chaos_tower_max_difficulty is also clamped to unlocked cap
      dao.upsertProgressionState(bindCharId, "chaos_tower_difficulty", "3", 3);
      ChaosTower overPersisted = ChaosTower.create(ctx.database(), resDir, 1, new Random(203));
      session.stageRoom().combat().configureEntryTower(session, overPersisted);
      check(
          overPersisted.difficulty() == 2,
          "persisted tier 3 must clamp to chaos_tower_max_difficulty=2");
      ChaosTower directOverPersisted =
          ChaosTower.create(ctx.database(), resDir, bindCharId, 1, new Random(204));
      check(
          directOverPersisted.difficulty() == 2,
          "5-arg create must also clamp persisted tier 3 to max unlocked tier 2");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testFinalFloorClearEmitsSingleSyncClear(
      GameContext ctx, Path resDir, int charId) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("tower-final-clear", channel, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(4001);
      session.currentStage(ChaosTower.ID);
      session.dungeonDifficulty(2);
      session.dungeonRunId("final-clear-run-1");
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 8_000L);

      ChaosTower tower = ChaosTower.create(ctx.database(), resDir, charId, 2, new Random(301));
      var combat = session.stageRoom().combat();
      combat.configureEntryTower(session, tower);
      advanceToLastFloor(tower);

      combat.enterSectorAfterGate(session, tower.source().sector());
      for (Packet spawn : tower.spawn(session, false)) {
        combat.noteFrame(session, 0, spawn.opcode(), spawn.body());
      }
      combat.markDestroyed(combat.aliveSerials());

      // Full final-floor flow: checkTowerClear (via sendSectorClearProbe) -> prepareSettlement
      check(combat.sendSectorClearProbe(session, "final-floor-clear"), "floor 20 must clear");
      tower.prepareSettlement(ctx, session);

      List<WireFrame> clearFrames = drainSyncFrames(channel);
      check(
          clearFrames.size() == 1,
          "final floor clear + prepareSettlement must emit strictly 1 SYNC_CLEAR, got "
              + clearFrames.size());
      NativeWireCodec.Decoded decoded =
          NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, clearFrames.get(0).body());
      check(asLong(decoded.values(), "ChangeType") == ChaosTower.SYNC_CLEAR, "ChangeType=CLEAR");
      Map<String, Object> info = asMap(decoded.values(), "Info");
      check(asLong(info, "Floor") == 20L, "final clear sync must report Floor=20");
      check(asLong(info, "BossHp") == 0L, "final clear sync must report BossHp=0");

      // Replaying syncSnapshot(SYNC_CLEAR) or prepareSettlement on same floor must not emit again
      tower.syncSnapshot(session, ChaosTower.SYNC_CLEAR);
      tower.prepareSettlement(ctx, session);
      check(
          drainSyncFrames(channel).isEmpty(),
          "duplicate SYNC_CLEAR on same floor must be suppressed");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testAtomicTowerBuffClaim(Path resDir) {
    ChaosTower.Plan plan = ChaosTower.plan(resDir);
    TowerBuffs buffs = plan.buffs();

    // Floor 1 pool has ONLY filtered/missing buffs -> must fail WITHOUT burning floor 1
    Set<Integer> claimed = new HashSet<>();
    CombatModifiers mods = new CombatModifiers();
    boolean floor1Claim = buffs.claim(1, claimed, mods, 1_000L, new Random(7));
    check(!floor1Claim, "floor 1 with only unavailable buffs must return false");
    check(!claimed.contains(1), "failed buff claim must NOT burn floor 1 in claimed set");

    // Floor 2 pool mixes filtered buffs + 1 valid buff -> must ALWAYS claim valid buff
    for (int seed = 0; seed < 20; seed++) {
      Set<Integer> trialClaimed = new HashSet<>();
      CombatModifiers trialMods = new CombatModifiers();
      boolean ok = buffs.claim(2, trialClaimed, trialMods, 1_000L, new Random(seed));
      check(ok, "mixed pool must claim eligible buff on seed=" + seed);
      check(trialClaimed.contains(2), "successful claim must mark floor 2 as claimed");
      check(
          trialMods.apply(Map.of("AttackPower", 100.0), 1_000L).get("AttackPower") > 100.0,
          "valid AttackPower buff must be applied to CombatModifiers");
      check(!buffs.claim(2, trialClaimed, trialMods, 1_000L, new Random(seed)),
          "duplicate claim on same floor must be rejected");
    }
  }

  private static void testSyncChaosTowerWirePayloads(GameContext ctx, Path resDir, int charId) {
    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("tower-sync", channel, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(2002);
      session.currentStage(ChaosTower.ID);
      session.dungeonDifficulty(2);
      session.dungeonRunId("sync-run-1");
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 5_000L);

      ChaosTower tower = ChaosTower.create(ctx.database(), resDir, charId, 2, new Random(55));
      var combat = session.stageRoom().combat();
      combat.configureEntryTower(session, tower);

      // 1) Floor entry via geometry() emits SyncChaosTower (0x73D2) with ChangeType=SYNC_ENTER
      tower.geometry(session);
      List<WireFrame> enterFrames = drainSyncFrames(channel);
      check(enterFrames.size() == 1, "geometry() must emit 1 SyncChaosTower frame");
      NativeWireCodec.Decoded enterDecoded =
          NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, enterFrames.get(0).body());
      check(asLong(enterDecoded.values(), "ChangeType") == ChaosTower.SYNC_ENTER, "ChangeType=ENTER");
      Map<String, Object> enterInfo = asMap(enterDecoded.values(), "Info");
      check(asLong(enterInfo, "Difficulty") == 2L, "SyncChaosTower Difficulty=2");
      check(asLong(enterInfo, "Floor") == 1L, "SyncChaosTower Floor=1");
      check(asLong(enterInfo, "Buffs") == 0L, "SyncChaosTower initial Buffs=0");

      // Advance to floor 2 where a valid buff exists in SelectBuffListOnFloor
      tower.spawn(session, false);
      check(tower.advance("Gate1"), "must advance to floor 2");
      tower.geometry(session);
      List<WireFrame> floor2Frames = drainSyncFrames(channel);
      check(floor2Frames.size() == 1, "floor 2 geometry() must emit SyncChaosTower");
      Map<String, Object> f2Info =
          asMap(
              NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, floor2Frames.get(0).body())
                  .values(),
              "Info");
      check(asLong(f2Info, "Floor") == 2L, "SyncChaosTower Floor=2 after advance");

      // 2) Floor clear emits SyncChaosTower with ChangeType=SYNC_CLEAR
      combat.enterSectorAfterGate(session, tower.source().sector());
      for (Packet spawn : tower.spawn(session, false)) {
        combat.noteFrame(session, 0, spawn.opcode(), spawn.body());
      }
      combat.markDestroyed(combat.aliveSerials());
      check(combat.sendSectorClearProbe(session, "test-clear"), "floor 2 must clear");
      List<WireFrame> clearFrames = drainSyncFrames(channel);
      check(clearFrames.size() == 1, "floor clear must emit SyncChaosTower");
      NativeWireCodec.Decoded clearDecoded =
          NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, clearFrames.get(0).body());
      check(asLong(clearDecoded.values(), "ChangeType") == ChaosTower.SYNC_CLEAR, "ChangeType=CLEAR");
      Map<String, Object> clearInfo = asMap(clearDecoded.values(), "Info");
      check(asLong(clearInfo, "BossHp") == 0L, "BossHp=0 on clear");
      check(asLong(clearInfo, "LastFloorClearTime") > 0L, "LastFloorClearTime set on clear");

      // 3) Buff claim emits SyncChaosTower with ChangeType=SYNC_BUFF and Buffs=1
      combat.claimTowerBuff(new byte[0]);
      List<WireFrame> buffFrames = drainSyncFrames(channel);
      check(buffFrames.size() == 1, "successful claimTowerBuff must emit SyncChaosTower");
      NativeWireCodec.Decoded buffDecoded =
          NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, buffFrames.get(0).body());
      check(asLong(buffDecoded.values(), "ChangeType") == ChaosTower.SYNC_BUFF, "ChangeType=BUFF");
      Map<String, Object> buffInfo = asMap(buffDecoded.values(), "Info");
      check(asLong(buffInfo, "Buffs") == 1L, "Buffs count must increment to 1");
      check(asLong(buffInfo, "Floor") == 2L, "Buff sync Floor=2");

      // Duplicate buff claim on same floor fails and must NOT emit SyncChaosTower
      combat.claimTowerBuff(new byte[0]);
      check(
          drainSyncFrames(channel).isEmpty(),
          "failed duplicate claimTowerBuff must not emit SyncChaosTower");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void sendSelectDifficulty(Database db, Session session, int difficulty) {
    byte[] body = new PacketWriter().u32(difficulty).toByteArray();
    boolean handled =
        P12WaveRouter.dispatch(
            db, session, new Packet(P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, body), p -> {});
    check(handled, "OP_SELECT_CHAOS_DIFFICULTY must be dispatched");
  }

  private static void advanceToLastFloor(ChaosTower tower) throws Exception {
    var indexField = ChaosTower.class.getDeclaredField("index");
    indexField.setAccessible(true);
    indexField.setInt(tower, 19);
  }

  private static void settleFinalFloor(
      GameContext ctx, Session session, ChaosTower tower, String runId, int difficulty)
      throws Exception {
    session.currentStage(ChaosTower.ID);
    session.dungeonDifficulty(difficulty);
    session.dungeonRunId(runId);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 10_000L);
    var combat = session.stageRoom().combat();
    var settlementField = combat.getClass().getDeclaredField("settlement");
    settlementField.setAccessible(true);
    Object settlement = settlementField.get(combat);
    var publish = settlement.getClass().getDeclaredMethod("publish");
    publish.setAccessible(true);
    publish.invoke(settlement);
    tower.prepareSettlement(ctx, session);
    drainSyncFrames((EmbeddedChannel) session.channel());
  }

  private record WireFrame(int opcode, byte[] body) {}

  private static List<WireFrame> drainSyncFrames(EmbeddedChannel channel) {
    List<WireFrame> out = new ArrayList<>();
    for (WireFrame frame : drainAllFrames(channel)) {
      if (frame.opcode() == ChaosTower.OP_SYNC_CHAOS_TOWER) {
        out.add(frame);
      }
    }
    return out;
  }

  private static List<WireFrame> drainAllFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<WireFrame> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          if (raw.length >= 6) {
            int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
            byte[] body = new byte[raw.length - 6];
            System.arraycopy(raw, 6, body, 0, body.length);
            out.add(new WireFrame(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static byte[] encodeStartStageBody(String stageId, int difficulty) {
    return new PacketWriter()
        .u32(ItemHash.of(stageId))
        .u32(difficulty)
        .u8(1)
        .bytes(RoleListBuilder.wstr(""))
        .u8(0)
        .u8(0)
        .u8(1)
        .u8(0)
        .u32(0)
        .u32(0)
        .toByteArray();
  }

  private static void seedGateCharacterLicenses(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO character_progression(character_id, skill_points) VALUES ("
              + characterId + ", 10)");
      st.execute(
          "INSERT OR REPLACE INTO character_stage_license"
              + "(character_id, stage_id, difficulty, oid, license_type, source) VALUES "
              + "(" + characterId + ", 'TestVillage', 'NORMAL', " + (10_000 + characterId) + ", 'OPEN', 'test'),"
              + "(" + characterId + ", '" + ChaosTower.ID + "', 'VERY_HARD', " + (20_000 + characterId) + ", 'OPEN', 'test')");
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void seedResources(Path resDir) throws Exception {
    Path formulaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Path stageDir = Files.createDirectories(resDir.resolve("Common/Database/Stage"));
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));

    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"60\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Files.writeString(dbDir.resolve("Npc.xml"), "<Root/>");
    Path repoMinimal = Path.of("../resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoMinimal)) {
      repoMinimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    }
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/NpcStatus.lua"),
        formulaDir.resolve("NpcStatus.lua"));
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/RequiredValueTable.lua"),
        formulaDir.resolve("RequiredValueTable.lua"));
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/ScoreFomula.lua"),
        formulaDir.resolve("ScoreFomula.lua"));
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
    Files.writeString(
        buffDir.resolve("StageBuff.xml"),
        "<Root><StageBuff>"
            + "<item><Id value=\"BUFF_VALID_ATK\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"250\"/></item>"
            + "</Params></item></Levels></item>"
            + "<item><Id value=\"BUFF_SCRIPT_ONLY\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"999\"/></item>"
            + "</Params></item></Levels></item>"
            + "</StageBuff></Root>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root><StatusDeltaInfo/></Root>");

    StringBuilder floorInfos = new StringBuilder();
    for (int tier = 1; tier <= 3; tier++) {
      floorInfos.append("<item><key value=\"").append(tier).append("\"/><value>");
      for (int f = 1; f <= 20; f++) {
        floorInfos
            .append("<item><key value=\"")
            .append(f)
            .append("\"/><value><NpcStatusBonus>")
            .append("<item><key value=\"AttackPower\"/><value value=\"")
            .append(tier)
            .append("\"/></item>")
            .append("<item><key value=\"MaxHp\"/><value value=\"")
            .append(tier)
            .append("\"/></item>")
            .append("</NpcStatusBonus><RewardId value=\"R1\"/></value></item>");
      }
      floorInfos.append("</value></item>");
    }

    String xml =
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\"" + ChaosTower.ID + "\"/>"
            + "<Enable value=\"true\"/><NpcLevel value=\"60\"/>"
            + "<CandidateStageInfos><item><key value=\"" + TEMPLATE_STAGE
            + "\"/><value value=\"" + TEMPLATE_SECTOR + "\"/></item></CandidateStageInfos>"
            + "<FloorInfos>" + floorInfos + "</FloorInfos>"
            + "<RewardTable><item><key value=\"R1\"/><value>"
            + "<item><key value=\"TowerRewardItem\"/><value value=\"2\"/></item>"
            + "</value></item></RewardTable>"
            + "<SelectBuffListOnFloor>"
            + "<item><key value=\"1\"/><value>"
            + "<item value=\"BUFF_SCRIPT_ONLY\"/>"
            + "<item value=\"BUFF_MISSING\"/>"
            + "</value></item>"
            + "<item><key value=\"2\"/><value>"
            + "<item value=\"BUFF_SCRIPT_ONLY\"/>"
            + "<item value=\"BUFF_MISSING\"/>"
            + "<item value=\"BUFF_VALID_ATK\"/>"
            + "</value></item>"
            + "</SelectBuffListOnFloor>"
            + "<BuffTable>"
            + "<item><BuffId value=\"BUFF_SCRIPT_ONLY\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"OnHit\"/><StartTime value=\"0\"/><Duration value=\"-1\"/></item>"
            + "<item><BuffId value=\"BUFF_VALID_ATK\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"-1\"/></item>"
            + "</BuffTable>"
            + "</ChaosTowerInfo></Root>";
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), xml);
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT, "
              + "StageType TEXT, Enable TEXT, EnterLevels TEXT, EnterLevelRange TEXT, "
              + "MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, Level TEXT, "
              + "IsStageLevelByPlayer TEXT, MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, "
              + "ClearExp INTEGER DEFAULT 0, ClearGold INTEGER DEFAULT 0, RecommandLevel TEXT DEFAULT '60', "
              + "QuickServiceNpcPosition TEXT DEFAULT '', src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo (row_id INTEGER PRIMARY KEY, "
              + "Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO StageDifficultySettingInfo(row_id, Id, "
              + "StageClearBonus_ExpBonusRate, StageClearBonus_GoldBonusRate) VALUES "
              + "(1,'NORMAL','0','0'),(2,'HARD','0.2','0.2'),(3,'VERY_HARD','0.5','0.5')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo (row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id) VALUES (1, 1, 'Warrior')");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('progression.max_level', '70')");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, return_x REAL, return_y REAL, return_z REAL, return_dir_x REAL, return_dir_z REAL, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Sector (row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
              + "_parent_row_id TEXT, Id TEXT, SectorCenterPosition TEXT, SectorRebirthPosition TEXT, "
              + "OverrideQuickServiceNpcPosition TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS PopInfo (row_id INTEGER PRIMARY KEY, _ordinal INTEGER, "
              + "_parent_table TEXT, _parent_type TEXT, _parent_row_id TEXT, NpcId TEXT, "
              + "Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS WarpGate (row_id INTEGER PRIMARY KEY, _ordinal INTEGER, "
              + "_parent_table TEXT, _parent_type TEXT, _parent_row_id TEXT, Id TEXT, "
              + "Position TEXT, Direction TEXT, Radius TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Npc (row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, "
              + "Rank TEXT, Level TEXT, DeltaLevel TEXT, RaceId TEXT, src_file TEXT, "
              + "Unhitable TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT, _parent_type TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS NamedNpc (row_id INTEGER PRIMARY KEY, Id TEXT, "
              + "BaseNpcId TEXT, Rank TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS RaceInfo (row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS npc_vital_default (npc_id TEXT PRIMARY KEY, "
              + "absolute_hp REAL, hp_rate REAL, little_hp INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS npc_vital_race (race_id TEXT PRIMARY KEY, hp_rate REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, "
              + "ItemLevel TEXT, InventoryTab TEXT, MaxStackCount INTEGER, "
              + "MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_EquipPart TEXT DEFAULT '', src_file TEXT DEFAULT '', "
              + "EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '', "
              + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, name_cn TEXT NOT NULL, evidence TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO inventory_tab_map(tab_value, scope, code, name_cn, evidence) VALUES (2, 'ROLE', 'CONSUME', '消耗', 'test')");
      st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, source TEXT NOT NULL, amount INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, event_key, source))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO character_exp_curve(level, required_exp) VALUES (60, 100000), (70, 1000000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail (equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip (account_id INTEGER PRIMARY KEY, "
              + "vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");

      st.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id,Id,Type,StageType,Enable,EnterLevels,"
              + "EnterLevelRange,MinimumLevelToGetLicense,OpenAllDifficultiesByLevelUp,Level,"
              + "IsStageLevelByPlayer,MaxDailyPlayCount,RandomSector_Enable,src_file) VALUES "
              + "(1,'" + TEMPLATE_STAGE + "','STAGE','STAGE','true','(1,70)','(1,70)','1','true','60','false','0','false','s1.xml'),"
              + "(2,'" + ChaosTower.ID + "','STAGE','STAGE','true','(1,70)','(1,70)','1','true','60','false','5','false','tower.xml'),"
              + "(3,'TestVillage','VILLAGE','VILLAGE','true','(1,70)','(1,70)','1','true','1','false','0','false','v.xml')");
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) VALUES "
              + "('TestVillage','NORMAL'),"
              + "('" + ChaosTower.ID + "','NORMAL'),"
              + "('" + ChaosTower.ID + "','HARD'),"
              + "('" + ChaosTower.ID + "','VERY_HARD')");
      st.execute(
          "INSERT OR REPLACE INTO Sector(row_id,_parent_table,_parent_row_id,Id,"
              + "SectorCenterPosition,SectorRebirthPosition) VALUES "
              + "(10,'StageInfo','1','" + TEMPLATE_SECTOR + "','(0,0,0)','(0,0,0)')");
      st.execute(
          "INSERT OR REPLACE INTO PopInfo(row_id,_ordinal,_parent_table,_parent_type,"
              + "_parent_row_id,NpcId,Position,Direction,LocationId,TeamId) "
              + "VALUES (100,0,'Sector','Apple::Sdb::Sector','10','TestMob_01',"
              + "'(10,0,10)','(0,0,1)','','MONSTER')");
      st.execute(
          "INSERT OR REPLACE INTO WarpGate(row_id,_ordinal,_parent_table,_parent_type,"
              + "_parent_row_id,Id,Position,Direction,Radius) "
              + "VALUES (200,0,'Sector','Apple::Sdb::Sector','10','Gate1','(20,0,20)','(0,0,1)','5')");
      st.execute(
          "INSERT OR REPLACE INTO Npc(row_id,Id,ClassType,Rank,Level,DeltaLevel,RaceId,"
              + "src_file,Unhitable,Ignorable,AiScript,HpGaugeLine,_parent_type) "
              + "VALUES (1,'TestMob_01','WARRIOR','NORMAL','60','0','HUMAN','Npc.xml','0','false','AI_Test','1','')");
      st.execute(
          "INSERT OR REPLACE INTO npc_vital_default(npc_id,absolute_hp,hp_rate,little_hp) "
              + "VALUES ('TestMob_01',1000.0,1.0,0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_run(character_id INTEGER NOT NULL,run_id "
              + "TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,clear_rank TEXT "
              + "NOT NULL,rule_id TEXT NOT NULL,stage_level INTEGER NOT NULL,vip_active INTEGER "
              + "NOT NULL,reward_count INTEGER NOT NULL,card_count INTEGER NOT NULL,chosen_index "
              + "INTEGER,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,claimed_at "
              + "TEXT,PRIMARY KEY(character_id,run_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_reward(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT NULL,"
              + "reward_type INTEGER NOT NULL,kind TEXT NOT NULL,item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,item_level INTEGER NOT NULL,inventory_id INTEGER,"
              + "PRIMARY KEY(character_id,run_id,card_index,reward_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_reward_status(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT NULL,"
              + "status_key TEXT NOT NULL,value REAL NOT NULL,"
              + "PRIMARY KEY(character_id,run_id,card_index,reward_index,status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_receipt(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,card_index INTEGER NOT NULL,body BLOB NOT NULL,"
              + "PRIMARY KEY(character_id,run_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_policy(key TEXT PRIMARY KEY,"
              + "value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO stage_settlement_policy VALUES('default_clear_rank','SS','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS solo_run_performance(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,kills INTEGER NOT NULL,hits INTEGER NOT NULL,"
              + "deaths INTEGER NOT NULL,score INTEGER NOT NULL,tier TEXT NOT NULL,"
              + "PRIMARY KEY(character_id,run_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum (wire_value INTEGER PRIMARY KEY, name TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_enum(wire_value,name) VALUES "
              + "(1,'NORMAL'),(2,'HARD'),(3,'VERY_HARD')");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,Grade,ItemLevel,InventoryTab,"
              + "MaxStackCount,MaxPossessionLimit,EquipInfo_MaxDurability) VALUES "
              + "(1,'TowerRewardItem','RARE','60','CONSUME',99,0,0.0),"
              + "(2,'Event_Bind_EnhanceStone','RARE','60','CONSUME',999,0,0.0)");
    }
  }

  private static long asLong(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Number, "expected numeric field " + key + ", got " + value);
    return ((Number) value).longValue();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Map<?, ?>, "expected map field " + key + ", got " + value);
    return (Map<String, Object>) value;
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteRecursively(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup in test teardown.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup in test teardown.
    }
  }
}
