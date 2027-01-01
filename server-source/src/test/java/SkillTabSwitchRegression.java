/* 【模块职责】定向回归 0xE5F2 技能页切换归属/扩展页权限校验与只读快照契约。
 * 【上游入口与下游输出】创建临时合成 SQLite，覆盖 P12WaveRouter 路由分发、EmbeddedChannel 3B 信封与只读查询。
 * 【线程模型与不变量】所有读写均在临时 WAL 库内隔离执行，退出前关闭批写引擎并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后在隔离目录编译运行本类 main。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12ProgressionMiscService.SkillTabState;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SkillTabSnapshotStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.protocol.RoleScenePlayerNativeCodec;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SkillTabSwitchRegression {
  private static final int OP_CHANGE_SKILL_TAB = P12ProgressionMiscService.OP_CHANGE_SKILL_TAB;
  private static final long ACCOUNT_A = 1001L;
  private static final long ACCOUNT_B = 1002L;
  private static final int[] CHECKSUM_TABLE = buildChecksumTable();

  private final AtomicInteger checks = new AtomicInteger();

  public static void main(String[] args) throws Exception {
    new SkillTabSwitchRegression().run();
  }

  private void run() throws Exception {
    Path tempDir = Files.createTempDirectory("skill-tab-switch-reg-");
    Path mainDbPath = tempDir.resolve("main.db");
    Path emptyDbPath = tempDir.resolve("empty.db");
    Database db = new Database(mainDbPath.toString());
    try {
      seedDatabase(db);
      verifyEmptyDatabaseSnapshot(emptyDbPath);
      verifyOfflineEmptyProbe(db);
      verifyLockedAndInvalidTabRejections(db);
      verifyCrossAccountAndMismatchRejections(db);
      verifyStateUnlockedSwitchingAndClamping(db);
      verifyCashShopEntitlementUnlock(db);
      verifyOnlineNativeEnvelope(db);
      verifySoftDeletedCharacterRejected(db);
      verifyGrantExtendSkillTabAndProjection(db, mainDbPath);
      verifyDualTabSkillAndQuickSlotIsolation(db);
      verifyProductionUnlockEntryPoints(db);
      verifyDualTabSpLedgerResetS2cAndPromotion(tempDir);
      SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
      check(engine != null && engine.errors() == 0L, "shared batch engine must have 0 errors");
      System.out.println(
          "{\"skillTabSwitchAssertions\":" + checks.get() + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      deleteRecursive(tempDir);
    }
  }

  private void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id, login) VALUES "
              + "(" + ACCOUNT_A + ", 'Alpha'), (" + ACCOUNT_B + ", 'Beta')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, level, delete_at) VALUES "
              + "(201, " + ACCOUNT_A + ", 0, 'BladeA', 50, NULL),"
              + "(202, " + ACCOUNT_B + ", 0, 'MageB', 50, NULL),"
              + "(203, " + ACCOUNT_A + ", 1, 'RogueC', 45, NULL),"
              + "(204, " + ACCOUNT_A + ", 2, 'KnightD', 45, NULL),"
              + "(205, " + ACCOUNT_A + ", 3, 'GhostE', 40, '2026-12-31 00:00:00'),"
              + "(206, " + ACCOUNT_A + ", 4, 'DualF', 55, NULL)");
    }
  }

  private void verifyEmptyDatabaseSnapshot(Path emptyDbPath) throws Exception {
    Database emptyDb = new Database(emptyDbPath.toString());
    emptyDb.applySchema();
    String roUrl = "jdbc:sqlite:file:" + emptyDbPath.toAbsolutePath() + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUrl)) {
      SkillTabState missingTable = P12ProgressionMiscService.loadSkillTabState(roConn, 201);
      check(
          missingTable.selectedTabIndex() == 0 && !missingTable.extendSkillTab(),
          "missing p12_progression_state must return (0, false)");
      SkillTabState invalidId = P12ProgressionMiscService.loadSkillTabState(roConn, 0);
      check(
          invalidId.selectedTabIndex() == 0 && !invalidId.extendSkillTab(),
          "characterId <= 0 must return (0, false)");
      SkillTabState nullConn = P12ProgressionMiscService.loadSkillTabState(null, 201);
      check(
          nullConn.selectedTabIndex() == 0 && !nullConn.extendSkillTab(),
          "null connection must return (0, false)");
    }
  }

  private void verifyOfflineEmptyProbe(Database db) throws Exception {
    Session offline = offlineSession(201, ACCOUNT_A, "Alpha");
    List<Packet> emitted = dispatch(db, offline, new byte[0]);
    check(emitted.isEmpty(), "offline empty probe must emit no S2C reply");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.flush();
    check(
        dao.loadProgressionLevel(201, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, -1) == -1,
        "offline empty probe must not write skill_tab_index");
  }

  private void verifyLockedAndInvalidTabRejections(Database db) throws Exception {
    Session alice = offlineSession(201, ACCOUNT_A, "Alpha");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // 未解锁扩展页时切入页 1 必须拒绝且不落盘
    dispatch(db, alice, u16Payload(1));
    dao.flush();
    check(
        dao.loadProgressionLevel(201, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, -1) == -1,
        "locked character switching to tab 1 must not write row");
    SkillTabState lockedState = readState(db, 201);
    check(
        lockedState.selectedTabIndex() == 0 && !lockedState.extendSkillTab(),
        "locked character snapshot must be (0, false)");

    // 特殊技能集 8/9 与非法页签 2/65535 均拒绝
    for (int forbidden : new int[] {2, 8, 9, 65535}) {
      dispatch(db, alice, u16Payload(forbidden));
    }
    dao.flush();
    check(
        dao.loadProgressionLevel(201, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, -1) == -1,
        "forbidden tabs 2/8/9/65535 must not write row");

    // 归属角色未解锁扩展页时允许切回默认页 0
    dispatch(db, alice, u16Payload(0));
    dao.flush();
    check(
        dao.loadProgressionLevel(201, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, -1) == 0,
        "owned character switching to tab 0 must persist 0");
    SkillTabState tab0State = readState(db, 201);
    check(
        tab0State.selectedTabIndex() == 0 && !tab0State.extendSkillTab(),
        "tab 0 snapshot for locked character must be (0, false)");
  }

  private void verifyCrossAccountAndMismatchRejections(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.upsertProgressionState(201, P12ProgressionMiscService.STATE_EXTEND_SKILL_TAB, "UNLOCKED", 1);

    // 账号 B 伪造绑定角色 201（属于账号 A）
    Session crossAccount = offlineSession(201, ACCOUNT_B, "Beta");
    dispatch(db, crossAccount, u16Payload(1));
    dao.flush();
    check(
        dao.loadProgressionLevel(201, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, -1) == 0,
        "cross-account session must not modify character 201 skill_tab_index");

    // 直接调用服务层但传入不匹配的 characterId 与 session.characterId()
    Session bob = offlineSession(202, ACCOUNT_B, "Beta");
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(
        dao,
        201,
        bob,
        "ActorSystem",
        new Packet(OP_CHANGE_SKILL_TAB, u16Payload(1)),
        overrides);
    dao.flush();
    check(
        Integer.valueOf(1).equals(overrides.get("Result")),
        "mismatched characterId and session must be rejected");
    check(
        dao.loadProgressionLevel(201, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, -1) == 0,
        "mismatched characterId call must not modify DB");
  }

  private void verifyStateUnlockedSwitchingAndClamping(Database db) throws Exception {
    Session alice = offlineSession(201, ACCOUNT_A, "Alpha");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // 已解锁扩展页的角色可在 1 与 0 之间原子切换
    dispatch(db, alice, u16Payload(1));
    dao.flush();
    SkillTabState onTab1 = readState(db, 201);
    check(onTab1.selectedTabIndex() == 1 && onTab1.extendSkillTab(), "unlocked tab 1 -> (1, true)");

    // 即便已解锁扩展页，特殊技能集 8/9 仍必须拒绝且保持原值 1
    dispatch(db, alice, u16Payload(8));
    dispatch(db, alice, u16Payload(9));
    dao.flush();
    SkillTabState afterSpecial = readState(db, 201);
    check(
        afterSpecial.selectedTabIndex() == 1 && afterSpecial.extendSkillTab(),
        "unlocked character sending 8/9 must stay on tab 1");

    // 切回页 0
    dispatch(db, alice, u16Payload(0));
    dao.flush();
    SkillTabState onTab0 = readState(db, 201);
    check(onTab0.selectedTabIndex() == 0 && onTab0.extendSkillTab(), "switch back 0 -> (0, true)");

    // 历史脏值 9 钳制校验：已解锁返回 (0, true)，未解锁返回 (0, false)
    dao.upsertProgressionState(201, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, "TAB", 9);
    dao.flush();
    SkillTabState dirtyUnlocked = readState(db, 201);
    check(
        dirtyUnlocked.selectedTabIndex() == 0 && dirtyUnlocked.extendSkillTab(),
        "dirty tab 9 on unlocked char must clamp to (0, true)");

    dao.upsertProgressionState(202, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, "TAB", 9);
    dao.flush();
    SkillTabState dirtyLocked = readState(db, 202);
    check(
        dirtyLocked.selectedTabIndex() == 0 && !dirtyLocked.extendSkillTab(),
        "dirty tab 9 on locked char must clamp to (0, false)");
  }

  private void verifyCashShopEntitlementUnlock(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    long now = System.currentTimeMillis();

    // 角色 203：先写入已过期凭证 -> 必须拒绝
    insertEntitlement(db, 203, "extend_skill_tab", 1, now - 10_000L);
    Session rogue = offlineSession(203, ACCOUNT_A, "Alpha");
    dispatch(db, rogue, u16Payload(1));
    dao.flush();
    SkillTabState expired = readState(db, 203);
    check(
        expired.selectedTabIndex() == 0 && !expired.extendSkillTab(),
        "expired cashshop entitlement must not unlock tab 1");

    // 角色 203：升级为未过期前缀凭证 -> 允许切入页 1
    insertEntitlement(db, 203, "extend_skill_tab:30d", 1, now + 600_000L);
    dispatch(db, rogue, u16Payload(1));
    dao.flush();
    SkillTabState activeTimed = readState(db, 203);
    check(
        activeTimed.selectedTabIndex() == 1 && activeTimed.extendSkillTab(),
        "active timed cashshop entitlement must unlock tab 1 -> (1, true)");

    // 角色 204：quantity=0 不可解锁；永久凭证 expires_at=0 可解锁
    insertEntitlement(db, 204, "extend_skill_tab", 0, 0L);
    Session knight = offlineSession(204, ACCOUNT_A, "Alpha");
    dispatch(db, knight, u16Payload(1));
    dao.flush();
    SkillTabState zeroQty = readState(db, 204);
    check(
        zeroQty.selectedTabIndex() == 0 && !zeroQty.extendSkillTab(),
        "zero-quantity entitlement must not unlock tab 1");

    insertEntitlement(db, 204, "extend_skill_tab", 1, 0L);
    dispatch(db, knight, u16Payload(1));
    dao.flush();
    SkillTabState permanent = readState(db, 204);
    check(
        permanent.selectedTabIndex() == 1 && permanent.extendSkillTab(),
        "permanent cashshop entitlement must unlock tab 1 -> (1, true)");
  }

  private void verifyOnlineNativeEnvelope(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.upsertProgressionState(201, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, "TAB", 0);
    dao.flush();

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session onlineAlice = new Session("online-201", channel, null);
      onlineAlice.characterId(201);
      onlineAlice.accountId(ACCOUNT_A);
      onlineAlice.account("Alpha");

      // 缺少 3B 原生信封 -> 拒绝
      dispatch(db, onlineAlice, u16Payload(1));
      dao.flush();
      check(readState(db, 201).selectedTabIndex() == 0, "missing 3B envelope must be rejected");

      // 带尾随字节的 3B 原生信封 -> body.done() 拒绝
      byte[] trailing = new PacketWriter().u16(1).u8(0).toByteArray();
      dispatch(db, onlineAlice, wrapNativeEnvelope(OP_CHANGE_SKILL_TAB, trailing, 2));
      dao.flush();
      check(readState(db, 201).selectedTabIndex() == 0, "trailing byte payload must be rejected");

      // 合法 3B 原生信封 -> 通过并持久化为 1
      dispatch(db, onlineAlice, wrapNativeEnvelope(OP_CHANGE_SKILL_TAB, u16Payload(1), 3));
      dao.flush();
      SkillTabState onlineState = readState(db, 201);
      check(
          onlineState.selectedTabIndex() == 1 && onlineState.extendSkillTab(),
          "valid 3B native envelope must persist tab 1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void verifySoftDeletedCharacterRejected(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          P12ProgressionMiscService.grantExtendSkillTab(conn, 205, System.currentTimeMillis());
          return null;
        });
    Session deleted = offlineSession(205, ACCOUNT_A, "Alpha");
    dispatch(db, deleted, u16Payload(1));
    dispatch(db, deleted, u16Payload(0));
    dao.flush();
    check(
        dao.loadProgressionLevel(205, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, -1) == -1,
        "soft-deleted character must be rejected without writing skill_tab_index");
  }

  @SuppressWarnings("unchecked")
  private void verifyGrantExtendSkillTabAndProjection(Database db, Path mainDbPath)
      throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          P12ProgressionMiscService.grantExtendSkillTab(conn, 206, System.currentTimeMillis());
          return null;
        });
    SkillTabState afterGrant = readState(db, 206);
    check(
        afterGrant.selectedTabIndex() == 0 && afterGrant.extendSkillTab(),
        "grantExtendSkillTab must make loadSkillTabState return (0, true)");

    Session dual = offlineSession(206, ACCOUNT_A, "Alpha");
    dispatch(db, dual, u16Payload(1));
    dao.flush();
    SkillTabState afterSwitch = readState(db, 206);
    check(
        afterSwitch.selectedTabIndex() == 1 && afterSwitch.extendSkillTab(),
        "0xE5F2(1) after grantExtendSkillTab must return (1, true)");

    // 验证 RoleSaveProjection 动态快照与 RoleSceneProjection 7641 场景包透传
    seedMinimalProjectionTables(db);
    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (Database projDb = new Database(mainDbPath.toString());
        GameContext ctx = ctor.newInstance(config, projDb)) {
      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      var savesField = RoleBusinessFrames.class.getDeclaredField("saves");
      savesField.setAccessible(true);
      Object saves = savesField.get(frames);
      Method dynamicValues =
          saves.getClass().getDeclaredMethod(
              "dynamicValues",
              Connection.class,
              CharacterDao.Character.class,
              String.class,
              Map.class,
              Map.class,
              VipEffectsDao.Active.class);
      dynamicValues.setAccessible(true);

      CharacterDao.Character ch =
          new CharacterDao.Character(
              206L, ACCOUNT_A, 4, "DualF", 1, 55, 0L, 0L, 0L, new int[0], new int[0]);
      Map<String, Object> metadata =
          Map.of(
              "revive_stone", 0L,
              "revive_stone_daily", 0L,
              "revive_stone_pccafe", 0L,
              "daily_time", "",
              "updated_at", "");
      Map<String, Object> dynamic;
      try (Connection conn = projDb.open()) {
        dynamic =
            (Map<String, Object>)
                dynamicValues.invoke(
                    saves,
                    conn,
                    ch,
                    "WARRIOR",
                    Map.of("MaxHp", 1000.0, "MaxMp", 500.0),
                    metadata,
                    new VipEffectsDao.Active(0, "NONE", false, Map.of()));
      }
      check(
          Long.valueOf(1L).equals(dynamic.get("SelectedSkillTabIndex")),
          "RoleSaveProjection SelectedSkillTabIndex must be 1L");
      check(
          Long.valueOf(1L).equals(dynamic.get("IsExtendSkillTab")),
          "RoleSaveProjection IsExtendSkillTab must be 1L");

      RoleBusinessFrames.Snapshot snap =
          new RoleBusinessFrames.Snapshot(
              "Alpha",
              ch,
              new EquipmentSnapshot(206L, List.of(), ""),
              "WARRIOR",
              "WARRIOR",
              "Idle",
              10206L,
              Map.of(),
              dynamic,
              Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L),
              Map.of("MaxHp", 1000.0, "MaxMp", 500.0),
              RoleProtocolDefaults.skillSetKeys().stream()
                  .map(k -> Map.<String, Object>of("Key", (long) k, "Value", List.of()))
                  .toList(),
              List.of(),
              RoleProtocolDefaults.etc(),
              new VipEffectsDao.Active(0, "NONE", false, Map.of()));
      RoleBusinessFrames.Scene scene =
          new RoleBusinessFrames.Scene(
              10206, 1, 1, "player", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 42, true, true);
      Packet scenePacket = frames.scenePlayer(snap, scene);
      check(scenePacket.opcode() == 7641, "scenePlayer opcode must be 7641");
      NativeWireCodec.Decoded decodedScene = RoleScenePlayerNativeCodec.decode(scenePacket.body());
      check(
          Long.valueOf(1L).equals(decodedScene.values().get("SelectedSkillTabIndex")),
          "RoleSceneProjection 7641 SelectedSkillTabIndex must be 1L");
    }
  }

  private void verifyDualTabSkillAndQuickSlotIsolation(Database db) throws Exception {
    Session dual = offlineSession(206, ACCOUNT_A, "Alpha");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    // 先切回页签 0 并写入技能集 A + 快捷栏 A
    dispatch(db, dual, u16Payload(0));
    dao.flush();
    replaceCharacterSkills(
        db,
        206,
        List.of(
            new Object[] {"Skill_Base", 1, "initial", 1},
            new Object[] {"Skill_PvE_A", 5, "learned", 2},
            new Object[] {"Skill_PvE_Passive", 3, "learned", null}));

    // 切入页签 1（首次切入仅保留基础技能），随后配置为技能集 B + 快捷栏 B
    dispatch(db, dual, u16Payload(1));
    dao.flush();
    Map<String, String> firstTab1 = readCharacterSkillSummary(db, 206);
    check(
        firstTab1.size() == 1 && "1:1".equals(firstTab1.get("Skill_Base")),
        "first entry to empty tab 1 must keep only base skills, got " + firstTab1);

    replaceCharacterSkills(
        db,
        206,
        List.of(
            new Object[] {"Skill_Base", 1, "initial", 3},
            new Object[] {"Skill_PvP_B", 7, "learned", 1}));

    // 切回页签 0 -> 精确恢复技能集 A 与快捷栏 A
    dispatch(db, dual, u16Payload(0));
    dao.flush();
    Map<String, String> restoredA = readCharacterSkillSummary(db, 206);
    check(
        restoredA.size() == 3
            && "1:1".equals(restoredA.get("Skill_Base"))
            && "5:2".equals(restoredA.get("Skill_PvE_A"))
            && "3:null".equals(restoredA.get("Skill_PvE_Passive")),
        "switching back to tab 0 must restore config A, got " + restoredA);

    // 再次切到页签 1 -> 精确恢复技能集 B 与快捷栏 B
    dispatch(db, dual, u16Payload(1));
    dao.flush();
    Map<String, String> restoredB = readCharacterSkillSummary(db, 206);
    check(
        restoredB.size() == 2
            && "1:3".equals(restoredB.get("Skill_Base"))
            && "7:1".equals(restoredB.get("Skill_PvP_B")),
        "switching back to tab 1 must restore config B, got " + restoredB);

    // 转职清理快照验证
    dao.runAtomic(
        true,
        conn -> {
          SkillTabSnapshotStore.clearSnapshots(conn, 206L);
          return null;
        });
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p12_character_skill_tab_snapshot WHERE character_id = 206");
        ResultSet rs = ps.executeQuery()) {
      check(rs.next() && rs.getInt(1) == 0, "clearSnapshots must purge snapshots on promotion");
    }
  }

  private void verifyProductionUnlockEntryPoints(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, delete_at) "
              + "VALUES (207, " + ACCOUNT_A + ", 5, 'EntitleG', 1, 50, NULL),"
              + "(208, " + ACCOUNT_A + ", 6, 'ConsumeH', 1, 50, NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES(1, 'CONSUME_TAB', 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, UsableInfo_UseEffect TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES(9001, 'Item_ExtendSkillTab', 'CONSUME_TAB', 'EXTEND_SKILL_TAB')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO consumable_item_definition VALUES('Item_ExtendSkillTab',"
              + "'<item><UsableInfo><UseEffect value=\"EXTEND_SKILL_TAB\"/></UsableInfo></item>')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_item_use_event("
              + "event_id TEXT PRIMARY KEY, character_id INTEGER, item_id TEXT,"
              + " inventory_id INTEGER, effect TEXT, result_detail TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
              + " option_choice TEXT, expire_time TEXT)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, tab, slot_index, item_row_id, item_id, stack_count, equipped) "
              + "VALUES (9901, 208, 1, 0, 9001, 'Item_ExtendSkillTab', 2, 0)");
    }

    // 1) 未解锁前切页 1 必须拒绝
    Session char207 = offlineSession(207, ACCOUNT_A, "Alpha");
    dispatch(db, char207, u16Payload(1));
    dao.flush();
    check(!readState(db, 207).extendSkillTab(), "char 207 must start locked");

    // 2) 通过生产商城权益核销入口 grantEntitlement 解锁
    dao.grantEntitlement(207, "extend_skill_tab:permanent", 1, 0L);
    dao.flush();
    SkillTabState unlocked207 = readState(db, 207);
    check(
        unlocked207.extendSkillTab() && unlocked207.selectedTabIndex() == 0,
        "grantEntitlement(extend_skill_tab:*) must persist extend_skill_tab state");
    check(
        dao.loadProgressionLevel(207, P12ProgressionMiscService.STATE_EXTEND_SKILL_TAB, 0) == 1,
        "grantEntitlement must write p12_progression_state(extend_skill_tab)=1");

    // 3) 通过生产消耗品核销入口 ConsumableUseDao(EXTEND_SKILL_TAB) 解锁
    check(!readState(db, 208).extendSkillTab(), "char 208 must start locked");
    ConsumableUseDao.Outcome firstUse =
        new ConsumableUseDao(db).use(208L, 1, 0, true, false);
    check(firstUse.ok() && firstUse.remaining() == 1, "EXTEND_SKILL_TAB consumable must succeed and debit 1");
    check(
        readState(db, 208).extendSkillTab(),
        "EXTEND_SKILL_TAB consumable must unlock extend_skill_tab");
    ConsumableUseDao.Outcome secondUse =
        new ConsumableUseDao(db).use(208L, 1, 0, true, false);
    check(
        !secondUse.ok() && "SKILL_TAB_ALREADY_EXTENDED".equals(secondUse.code()),
        "duplicate EXTEND_SKILL_TAB consumable use must reject without consuming item");
  }

  @SuppressWarnings("unchecked")
  private void verifyDualTabSpLedgerResetS2cAndPromotion(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("dual-sp-ledger.db");
    Database db = new Database(dbPath.toString());
    try {
      seedDualSpLedgerDatabase(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      dao.grantEntitlement(301, "extend_skill_tab", 1, 0L);
      dao.flush();

      SkillLearningDao learningDao = new SkillLearningDao(db);
      int slashHash = SkillInstanceDao.hash("Skill_Slash");
      int burstHash = SkillInstanceDao.hash("Skill_Burst");

      // 页 0 拥有 100 SP；未切页前在页 1 学习必须拒绝
      boolean rejectedInactiveTab = false;
      try {
        learningDao.learn(301L, new SkillActionCodec.Request(1, List.of(new SkillActionCodec.Target(slashHash, 1, 0))));
      } catch (SkillLearningDao.Rejected rejected) {
        rejectedInactiveTab = rejected.result == 4;
      }
      check(rejectedInactiveTab, "learning on inactive tab 1 must be rejected");

      // 页 0 花费 30 SP 将 Skill_Slash 升至 3 级（剩 70 SP）
      SkillLearningDao.Change learnTab0 =
          learningDao.learn(301L, new SkillActionCodec.Request(0, List.of(new SkillActionCodec.Target(slashHash, 3, 0))));
      check(learnTab0.oldSp() == 100 && learnTab0.newSp() == 70, "tab 0 learn must spend 30 SP (100 -> 70)");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE character_skill SET slot_order=2 WHERE character_id=301 AND skill_id='Skill_Slash'");
      }

      // 切到页 1：初始 SP 应为 100 SP（70 + 30）
      Session off301 = offlineSession(301, ACCOUNT_A, "Alpha");
      dispatch(db, off301, u16Payload(1));
      dao.flush();
      check(readSp(db, 301) == 100, "first entry to tab 1 must initialize SP to 100");

      // 页 1 花费 20 SP 将同一技能 Skill_Slash 升至 2 级（剩 80 SP），并拒绝在页 0 学习
      SkillLearningDao.Change learnTab1 =
          learningDao.learn(301L, new SkillActionCodec.Request(1, List.of(new SkillActionCodec.Target(slashHash, 2, 0))));
      check(learnTab1.oldSp() == 100 && learnTab1.newSp() == 80, "tab 1 learn must spend 20 SP (100 -> 80)");
      boolean rejectedTab0WhileOnTab1 = false;
      try {
        learningDao.learn(301L, new SkillActionCodec.Request(0, List.of(new SkillActionCodec.Target(burstHash, 1, 0))));
      } catch (SkillLearningDao.Rejected rejected) {
        rejectedTab0WhileOnTab1 = rejected.result == 4;
      }
      check(rejectedTab0WhileOnTab1, "learning on inactive tab 0 while on tab 1 must be rejected");

      // RoleSaveProjection 输出 GameSps = [70, 80]
      long[] spsBeforeLevelUp = readProjectedGameSps(dbPath, 301);
      check(
          spsBeforeLevelUp[0] == 70L && spsBeforeLevelUp[1] == 80L,
          "GameSps must be [70, 80], got [" + spsBeforeLevelUp[0] + ", " + spsBeforeLevelUp[1] + "]");

      // 升级新增 10 SP -> 两页分别变为 80 与 90 SP
      CharacterProgressionDao.Change levelUp =
          new CharacterProgressionDao(db).grant(301L, "lvl-up-301", 100L, "test");
      check(levelUp.applied() && levelUp.after().skillPoints() == 90, "level-up must raise active tab 1 SP to 90");
      long[] spsAfterLevelUp = readProjectedGameSps(dbPath, 301);
      check(
          spsAfterLevelUp[0] == 80L && spsAfterLevelUp[1] == 90L,
          "GameSps after +10 SP level-up must be [80, 90], got ["
              + spsAfterLevelUp[0] + ", " + spsAfterLevelUp[1] + "]");

      // 跨页学习同一技能后，在页 1 洗点应返还 20 SP（90 -> 110）且不抛 Ambiguous/Outside paid history
      EmbeddedChannel resetChan = new EmbeddedChannel();
      try {
        Session resetSess = new Session("reset-301", resetChan, Stage.GAME);
        resetSess.characterId(301);
        resetSess.accountId(ACCOUNT_A);
        resetSess.account("Alpha");
        resetSess.villageEntry(true);
        resetSess.combatPlayerHp(100);
        try (Connection conn = db.open()) {
          Object res1 = invokeSkillReset(conn, resetSess, new ConsumableUseCodec.Request(1, 0));
          check(res1 != null, "tab 1 SkillResetSync must succeed");
        }
        check(readSp(db, 301) == 110, "tab 1 reset must refund 20 SP (90 -> 110)");
        check(
            !readCharacterSkillSummary(db, 301).containsKey("Skill_Slash"),
            "tab 1 reset must remove Skill_Slash");

        // 切回页 0：页 0 的 Skill_Slash(3级) 与 80 SP 完整保留，且页 0 也能独立洗点（80 -> 110）
        dispatch(db, off301, u16Payload(0));
        dao.flush();
        check(readSp(db, 301) == 80, "switching back to tab 0 must preserve 80 SP");
        check(
            "3:2".equals(readCharacterSkillSummary(db, 301).get("Skill_Slash")),
            "switching back to tab 0 must preserve Skill_Slash lv3 slot 2");
        try (Connection conn = db.open()) {
          Object res0 = invokeSkillReset(conn, resetSess, new ConsumableUseCodec.Request(1, 0));
          check(res0 != null, "tab 0 SkillResetSync must succeed");
        }
        check(readSp(db, 301) == 110, "tab 0 reset must refund 30 SP (80 -> 110)");
        check(
            !readCharacterSkillSummary(db, 301).containsKey("Skill_Slash"),
            "tab 0 reset must remove Skill_Slash");
      } finally {
        resetChan.finishAndReleaseAll();
      }

      // 为页 0 和页 1 重新学习不同技能并配置快捷栏，验证在线 EmbeddedChannel 0xE5F2 S2C 刷新推送（6821/6267/9317）
      learningDao.learn(301L, new SkillActionCodec.Request(0, List.of(new SkillActionCodec.Target(slashHash, 2, 0))));
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE character_skill SET slot_order=2 WHERE character_id=301 AND skill_id='Skill_Slash'");
      }
      dispatch(db, off301, u16Payload(1));
      dao.flush();
      learningDao.learn(301L, new SkillActionCodec.Request(1, List.of(new SkillActionCodec.Target(burstHash, 1, 0))));
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE character_skill SET slot_order=3 WHERE character_id=301 AND skill_id='Skill_Burst'");
      }
      dispatch(db, off301, u16Payload(0));
      dao.flush();

      ServerConfig config = ServerConfig.load();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      EmbeddedChannel liveChannel = new EmbeddedChannel();
      try (Database liveDb = new Database(dbPath.toString());
          GameContext ctx = ctor.newInstance(config, liveDb)) {
        Session liveSession = new Session("live-301", liveChannel, Stage.GAME);
        liveSession.accountId(ACCOUNT_A);
        liveSession.account("Alpha");
        liveSession.characterId(301);
        liveSession.playerSerial(10301);
        liveSession.villageEntry(true);
        ctx.sessions().add(liveSession);
        ctx.sessions().claimAccountOwnership(liveSession);
        byte[] wrapped = wrapNativeEnvelope(OP_CHANGE_SKILL_TAB, u16Payload(1), 1);
        boolean handled =
            P12WaveRouter.tryHandle(ctx, liveSession, new Packet(OP_CHANGE_SKILL_TAB, wrapped));
        check(handled, "tryHandle 0xE5F2 must be handled");
        List<Integer> opcodes = drainOutboundOpcodes(liveChannel);
        check(opcodes.contains(6821), "0xE5F2 S2C push must include 6821 skill level frames, got " + opcodes);
        check(opcodes.contains(6267), "0xE5F2 S2C push must include 6267 quick slot frames, got " + opcodes);
        check(opcodes.contains(9317), "0xE5F2 S2C push must include 9317 SP frame, got " + opcodes);
      } finally {
        liveChannel.finishAndReleaseAll();
      }

      // 转职重置验证：处于页 1 时执行 CharacterPromotionDao.grant，清空全部三张快照表并归零 skill_tab_index
      check(readState(db, 301).selectedTabIndex() == 1, "character 301 must be on tab 1 before promotion");
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        QuestRulesDao.Rule promoRule =
            new QuestRulesDao.Rule(
                "PromoQ1",
                "PROMOTION",
                10,
                QuestRulesDao.parse(
                    "<item><AcceptCondition><Classes><item value=\"WARRIOR\"/></Classes></AcceptCondition>"
                        + "<CompleteReward><ChangeClass value=\"BERSERKER\"/></CompleteReward></item>"));
        CharacterPromotionDao.Change promoChange = CharacterPromotionDao.grant(conn, 301L, promoRule);
        conn.commit();
        check(promoChange != null && "BERSERKER".equals(promoChange.newClass()), "promotion must succeed");
      }
      check(readState(db, 301).selectedTabIndex() == 0, "promotion must reset skill_tab_index to 0");
      check(
          countRows(db, SkillTabSnapshotStore.TABLE_NAME, 301) == 0,
          "promotion must clear p12_character_skill_tab_snapshot");
      check(
          countRows(db, SkillTabSnapshotStore.META_TABLE_NAME, 301) == 0,
          "promotion must clear p12_character_skill_tab_meta");
      check(
          countRows(db, SkillTabSnapshotStore.SPENDING_TABLE_NAME, 301) == 0,
          "promotion must clear p12_character_skill_tab_spending_snapshot");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private void seedDualSpLedgerDatabase(Database db) throws Exception {
    db.applySchema();
    seedMinimalProjectionTables(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id, login) VALUES (" + ACCOUNT_A + ", 'Alpha')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, delete_at) "
              + "VALUES (301, " + ACCOUNT_A + ", 0, 'DualHero', 1, 20, 0, NULL)");
      st.execute("INSERT OR REPLACE INTO character_progression(character_id, skill_points) VALUES(301, 100)");
      st.execute(
          "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseStatusId, ActionListId, IsCreateableClass, DefaultSkills) "
              + "VALUES(2, 'BERSERKER', '4', '', 'WARRIOR', 'false', 'Skill_BzkInit')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT,"
              + " SkillType TEXT, SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER,"
              + " SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_LimitedLevel INTEGER,"
              + " SkillDetailInfo_SpToLearn INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER,"
              + " IncompatibleSkills TEXT, BeAwakenToLearn TEXT, IsAwakeningSkill TEXT,"
              + " IsDeadlySkill TEXT, IsOvercome TEXT, SkillDetailInfo_AwakeningPointToLearn INTEGER,"
              + " SkillDetailInfo_TierAttackPowerToLearn INTEGER, IsCatalapisSkill TEXT,"
              + " UseEventOptionInPvp TEXT)");
      st.execute(
          "INSERT INTO Skill VALUES"
              + "(1, 'Skill_Base', 'WARRIOR', 'BERSERKER', 'ACTIVE', 1, 1, 1, 0, 0, 1, '', 'false', 'false', 'false', 'false', 0, 0, 'false', 'false'),"
              + "(2, 'Skill_Slash', 'WARRIOR', '', 'ACTIVE', 10, 1, 1, 0, 10, 0, '', 'false', 'false', 'false', 'false', 0, 0, 'false', 'false'),"
              + "(3, 'Skill_Burst', 'WARRIOR', '', 'ACTIVE', 10, 1, 1, 0, 10, 0, '', 'false', 'false', 'false', 'false', 0, 0, 'false', 'false'),"
              + "(4, 'Skill_BzkInit', 'BERSERKER', '', 'ACTIVE', 1, 1, 1, 0, 0, 1, '', 'false', 'false', 'false', 'false', 0, 0, 'false', 'false')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS OverrideSkillInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, SkillLevelRange TEXT, SpToLearn TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS PrecedingSkill(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, SkillId TEXT, Level INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT, _parent_row_id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_skill("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, skill_id TEXT NOT NULL,"
              + " bonus_point INTEGER NOT NULL DEFAULT 0, bonus_cooldown REAL NOT NULL DEFAULT 0,"
              + " catalapis_consume_count INTEGER NOT NULL DEFAULT 0, overclock_point INTEGER NOT NULL DEFAULT 0,"
              + " UNIQUE(character_id, skill_id))");
      st.execute(
          "INSERT INTO character_skill(character_id, skill_id, level, source, slot_order) "
              + "VALUES (301, 'Skill_Base', 1, 'initial', 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_skill_growth_event("
              + "character_id INTEGER, skill_id TEXT, old_level INTEGER, new_level INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
      st.execute("INSERT INTO character_exp_curve VALUES(20, 100), (21, 10000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_exp_event("
              + "character_id INTEGER, event_key TEXT, amount INTEGER, source TEXT,"
              + " old_level INTEGER, new_level INTEGER, old_exp INTEGER, new_exp INTEGER,"
              + " old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier INTEGER,"
              + " PRIMARY KEY(character_id, event_key))");
      st.execute("CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute("INSERT INTO SkillPointInfo VALUES(1, 'WARRIOR'), (2, 'BERSERKER')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INTEGER)");
      st.execute(
          "INSERT INTO SkillPointPerLevelInfo VALUES"
              + "(1, 'SkillPointInfo', '1', '(2, 70)', 10),"
              + "(2, 'SkillPointInfo', '2', '(2, 70)', 10)");
      st.execute("DROP TABLE IF EXISTS gameplay_setting");
      st.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
      st.execute(
          "INSERT INTO gameplay_setting VALUES('progression.max_level','70'),"
              + "('experience.multiplier','1'),"
              + "('inventory.default_expand_level','0'),('fatigue.daily_base','100'),"
              + "('fatigue.vip_bonus','0'),('fatigue.reset_hour','6')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES(1, 'CONSUME_TAB', 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, UsableInfo_UseEffect TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES(8001, 'ResetStone', 'CONSUME_TAB', 'RESET_SKILLS')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO consumable_item_definition VALUES('ResetStone',"
              + "'<item><UsableInfo><UseEffect value=\"RESET_SKILLS\"/></UsableInfo></item>')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
              + " option_choice TEXT, expire_time TEXT)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, tab, slot_index, item_row_id, item_id, stack_count, equipped) "
              + "VALUES (8801, 301, 1, 0, 8001, 'ResetStone', 3, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_class_change("
              + "character_id INTEGER, quest_id TEXT, old_class TEXT, new_class TEXT,"
              + " created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS class_promotion_transition("
              + "old_class TEXT, new_class TEXT, PRIMARY KEY(old_class, new_class))");
      st.execute("INSERT INTO class_promotion_transition VALUES('WARRIOR', 'BERSERKER')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS promotion_default_skill(class_id TEXT, skill_id TEXT, PRIMARY KEY(class_id, skill_id))");
      st.execute("INSERT INTO promotion_default_skill VALUES('BERSERKER', 'Skill_BzkInit')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT, skill_id TEXT, slot INTEGER, PRIMARY KEY(class_id, skill_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_promotion_skill_backup("
              + "character_id INTEGER, quest_id TEXT, skill_id TEXT, level INTEGER, source TEXT, slot_order INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_promotion_sp_backup("
              + "character_id INTEGER, quest_id TEXT, old_sp INTEGER, new_sp INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_item_quick_slot("
              + "character_id INTEGER, skill_tab INTEGER, slot INTEGER, item_id TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute("INSERT OR IGNORE INTO character_fatigue(character_id, base_spent, membership_spent) VALUES(301, 0, 0)");
    }
    SkillActionsMigration.apply(db);
  }

  @SuppressWarnings("unchecked")
  private long[] readProjectedGameSps(Path dbPath, int characterId) throws Exception {
    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (Database projDb = new Database(dbPath.toString());
        GameContext ctx = ctor.newInstance(config, projDb)) {
      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      var savesField = RoleBusinessFrames.class.getDeclaredField("saves");
      savesField.setAccessible(true);
      Object saves = savesField.get(frames);
      Method dynamicValues =
          saves.getClass().getDeclaredMethod(
              "dynamicValues",
              Connection.class,
              CharacterDao.Character.class,
              String.class,
              Map.class,
              Map.class,
              VipEffectsDao.Active.class);
      dynamicValues.setAccessible(true);
      CharacterDao.Character ch = ctx.characters().findById((long) characterId);
      Map<String, Object> metadata =
          Map.of(
              "revive_stone", 0L,
              "revive_stone_daily", 0L,
              "revive_stone_pccafe", 0L,
              "daily_time", "",
              "updated_at", "");
      Map<String, Object> dynamic;
      try (Connection conn = projDb.open()) {
        dynamic =
            (Map<String, Object>)
                dynamicValues.invoke(
                    saves,
                    conn,
                    ch,
                    "WARRIOR",
                    Map.of("MaxHp", 1000.0, "MaxMp", 500.0),
                    metadata,
                    new VipEffectsDao.Active(0, "NONE", false, Map.of()));
      }
      List<Map<String, Object>> gameSps = (List<Map<String, Object>>) dynamic.get("GameSps");
      return new long[] {
        ((Number) gameSps.get(0).get("Value")).longValue(),
        ((Number) gameSps.get(1).get("Value")).longValue()
      };
    }
  }

  private Object invokeSkillReset(
      Connection conn, Session session, ConsumableUseCodec.Request req) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.SkillResetSync");
    Method method =
        cls.getDeclaredMethod(
            "applyIfReset", Connection.class, Session.class, ConsumableUseCodec.Request.class);
    method.setAccessible(true);
    return method.invoke(null, conn, session, req);
  }

  private int readSp(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT skill_points FROM character_progression WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private int countRows(Database db, String table, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private List<Integer> drainOutboundOpcodes(EmbeddedChannel channel) {
    List<Integer> opcodes = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            ByteBuffer bb = ByteBuffer.wrap(raw, pos, FrameCodec.HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN);
            int total = Short.toUnsignedInt(bb.getShort());
            bb.getShort(); // stream hash
            int opcode = Short.toUnsignedInt(bb.getShort());
            opcodes.add(opcode);
            if (total <= 0 || pos + total > raw.length) {
              break;
            }
            pos += total;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private void seedMinimalProjectionTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      String[] ddls = {
        "CREATE TABLE IF NOT EXISTS role_protocol_default ("
            + "scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL,"
            + " value TEXT NOT NULL, PRIMARY KEY (scope, field_path))",
        "CREATE TABLE IF NOT EXISTS character_protocol_value ("
            + "character_id INTEGER NOT NULL, scope TEXT NOT NULL, field_path TEXT NOT NULL,"
            + " value_type TEXT NOT NULL, value TEXT NOT NULL,"
            + " PRIMARY KEY (character_id, scope, field_path))",
        "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
        "CREATE TABLE IF NOT EXISTS character_progression ("
            + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT)",
        "INSERT OR IGNORE INTO character_progression VALUES(206, 10, '')",
        "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default ("
            + "status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL, value TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS role_protocol_status_type ("
            + "status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL)",
        "INSERT OR IGNORE INTO role_protocol_status_type VALUES('MaxHp','Float'),('MaxMp','Float')",
        "CREATE TABLE IF NOT EXISTS class_actor_status_default ("
            + "class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)",
        "CREATE TABLE IF NOT EXISTS vip_scene_step_enum ("
            + "tier TEXT PRIMARY KEY, wire_value INTEGER)",
        "INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE', 0)",
        "CREATE TABLE IF NOT EXISTS character_title_slot ("
            + "character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id, slot))",
        "CREATE TABLE IF NOT EXISTS ClassInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT,"
            + " ActionListId TEXT, IsCreateableClass TEXT, DefaultSkills TEXT)",
        "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseStatusId, ActionListId, IsCreateableClass, DefaultSkills) "
            + "VALUES(1, 'WARRIOR', '1', '', 'WARRIOR', 'true', 'Skill_Base')",
        "CREATE TABLE IF NOT EXISTS gameplay_setting ("
            + "setting_key TEXT PRIMARY KEY, setting_value TEXT NOT NULL, note TEXT)",
        "INSERT OR IGNORE INTO gameplay_setting VALUES"
            + "('inventory.default_expand_level','0','test'),"
            + "('fatigue.daily_base','100','test'),"
            + "('fatigue.vip_bonus','0','test'),"
            + "('fatigue.reset_hour','6','test')",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
        "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(0, 48, 0, 'GeneralInfo_CN.xml')",
        "CREATE TABLE IF NOT EXISTS fatigue_rule ("
            + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 100)",
        "INSERT OR IGNORE INTO fatigue_rule VALUES(1, 100)",
        "CREATE TABLE IF NOT EXISTS character_fatigue ("
            + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL DEFAULT '',"
            + " base_spent INTEGER NOT NULL DEFAULT 0,"
            + " membership_spent INTEGER NOT NULL DEFAULT 0, updated_at TEXT)",
        "INSERT OR IGNORE INTO character_fatigue(character_id, base_spent, membership_spent) "
            + "VALUES(206, 0, 0)",
        "CREATE TABLE IF NOT EXISTS guild_rule ("
            + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT)",
        "INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level', '15', 'test'),"
            + "('novice_join_level', '1', 'test')",
        "CREATE TABLE IF NOT EXISTS game_guild ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER, name TEXT,"
            + " master_character_id INTEGER, level INTEGER DEFAULT 1, hidden INTEGER DEFAULT 0,"
            + " novice INTEGER DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_member ("
            + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_novice_guild ("
            + "character_id INTEGER PRIMARY KEY,"
            + " state TEXT NOT NULL CHECK(state IN ('JOINED','LEAVED')),"
            + " updated_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting ("
            + "key TEXT PRIMARY KEY, value TEXT NOT NULL)"
      };
      for (String ddl : ddls) {
        st.execute(ddl);
      }
    }
  }

  private void replaceCharacterSkills(Database db, int characterId, List<Object[]> rows)
      throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement del =
              conn.prepareStatement("DELETE FROM character_skill WHERE character_id = ?")) {
            del.setInt(1, characterId);
            del.executeUpdate();
          }
          String ins =
              "INSERT INTO character_skill(character_id, skill_id, level, source, slot_order) "
                  + "VALUES (?, ?, ?, ?, ?)";
          try (PreparedStatement ps = conn.prepareStatement(ins)) {
            for (Object[] row : rows) {
              ps.setInt(1, characterId);
              ps.setString(2, (String) row[0]);
              ps.setInt(3, (Integer) row[1]);
              ps.setString(4, (String) row[2]);
              if (row[3] == null) {
                ps.setNull(5, java.sql.Types.INTEGER);
              } else {
                ps.setInt(5, (Integer) row[3]);
              }
              ps.executeUpdate();
            }
          }
          return null;
        });
  }

  private Map<String, String> readCharacterSkillSummary(Database db, int characterId)
      throws Exception {
    Map<String, String> result = new LinkedHashMap<>();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT skill_id, level, slot_order FROM character_skill WHERE character_id = ? "
                    + "ORDER BY skill_id")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          Object slot = rs.getObject(3);
          result.put(rs.getString(1), rs.getInt(2) + ":" + (slot == null ? "null" : rs.getInt(3)));
        }
      }
    }
    return result;
  }

  private SkillTabState readState(Database db, int characterId) throws Exception {
    try (Connection conn = db.open()) {
      return P12ProgressionMiscService.loadSkillTabState(conn, characterId);
    }
  }

  private void insertEntitlement(
      Database db, int characterId, String productKey, int quantity, long expiresAt)
      throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT INTO p12_cashshop_entitlement "
                  + "(character_id, product_key, quantity, expires_at, updated_at) "
                  + "VALUES (?, ?, ?, ?, ?) "
                  + "ON CONFLICT(character_id, product_key) DO UPDATE SET "
                  + "quantity = excluded.quantity, expires_at = excluded.expires_at, "
                  + "updated_at = excluded.updated_at";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, characterId);
            ps.setString(2, productKey);
            ps.setInt(3, quantity);
            ps.setLong(4, expiresAt);
            ps.setLong(5, System.currentTimeMillis());
            ps.executeUpdate();
          }
          return null;
        });
  }

  private List<Packet> dispatch(Database db, Session session, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(db, session, new Packet(OP_CHANGE_SKILL_TAB, body), emitted::add);
    check(handled, "0xE5F2 route must be handled");
    check(emitted.isEmpty(), "0xE5F2 is stateful_ack and must emit no S2C reply");
    return emitted;
  }

  private static Session offlineSession(int characterId, long accountId, String login) {
    Session session = new Session("offline-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    return session;
  }

  private static byte[] u16Payload(int value) {
    return new PacketWriter().u16(value).toByteArray();
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = (byte) (sequence & 0xFF);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CHECKSUM_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildChecksumTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("SkillTabSwitchRegression failed: " + message);
    }
    checks.incrementAndGet();
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
