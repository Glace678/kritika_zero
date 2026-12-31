// 【模块职责】验证 0xD509 怪物变身严格同源非升阶白名单、当前副本怪物池、在线信封/归属校验与单事务原子落库。
// 【上游入口与下游输出】在独立临时 SQLite 库中通过 P12WaveRouter 分派 0xD509，核对应答字段、内存态与数据库状态。
// 【线程模型与不变量】每组用例使用隔离会话与数据库，测试结束前关闭批引擎并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageLobbyStateStore 变身逻辑后运行本测试与 StageIntrusionSummonTransformRegression。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

public final class TransformMonsterAntiSpoofRegression {
  private static int assertions;

  private TransformMonsterAntiSpoofRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("TransformMonsterAntiSpoofRegression failed: " + label);
    }
  }

  private static Session makeOfflineSession(int charId, int serial, String account) {
    Session session = new Session("tf-anti-" + charId, null, null);
    session.characterId(charId);
    session.playerSerial(serial);
    session.account(account);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void spawnAliveMonster(Session session, int slot, int serial, String npcId) {
    session.questNpc(serial, npcId);
    StageCombatState combat = session.stageRoom().combat();
    byte[] createBody =
        StageCombatState.buildCreatePopInfoNpc(slot, serial, session.playerSerial(), 1200L, 1200L);
    combat.noteFrame(session, slot + 1, 0xF704, createBody);
    combat.monsterHp(serial, 1200.0);
  }

  private static byte[] transformBody(String npcId, int moveFlag) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(npcId)).u8(moveFlag).toByteArray();
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int total = 6 + body.length;
    int stream = 21984;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crcStep(int crc, int input) {
    int val = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      val = ((val << 1) ^ ((val & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ val;
  }

  private static void seedStaticCatalog(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE NpcInfo (Id TEXT, BaseNpcId TEXT, Rank TEXT, Level INTEGER, MaxHp REAL)");
      st.execute("INSERT INTO NpcInfo VALUES ('Mob_GoblinBase', '', 'NORMAL', 5, 500.0)");
      st.execute("INSERT INTO NpcInfo VALUES ('Boss_Goblin01', '', 'BOSS', 45, 5000.0)");
      st.execute(
          "INSERT INTO NpcInfo VALUES ('Boss_GoblinAscended', 'Mob_GoblinBase', 'BOSS', 5, 9000.0)");
      st.execute(
          "INSERT INTO NpcInfo VALUES ('Named_Shadow01', 'Boss_Goblin01', 'NAMED', 40, 4200.0)");
      st.execute(
          "INSERT INTO NpcInfo VALUES ('Named_Overlevel', 'Boss_Goblin01', 'NAMED', 50, 6500.0)");
      st.execute(
          "INSERT INTO NpcInfo VALUES ('Named_UnknownRank', 'Boss_Goblin01', 'MYTHIC', 40, 4200.0)");
      st.execute(
          "INSERT INTO NpcInfo VALUES ('Named_WaveShadow', 'Boss_Goblin01', 'NAMED', 42, 4300.0)");
      st.execute(
          "INSERT INTO NpcInfo VALUES ('Named_OutsideStage', 'Boss_Goblin01', 'NAMED', 35, 3800.0)");
    }
  }

  private static void verifyLineageRankAndLevelRules(Database db, P12WaveStateDao dao) {
    Session hero = makeOfflineSession(9101, 61001, "LineageHero");
    hero.currentStage("Ep01Stage01");
    hero.dungeonRunId("run-lineage-001");
    spawnAliveMonster(hero, 0, 910101, "Mob_GoblinBase");

    // 1. 低级小怪篡改为无血缘 Boss -> 拒绝
    Map<String, Object> spoofBoss =
        dispatchAndDecode(
            db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, transformBody("Boss_Goblin01", 1));
    check(
        Boolean.FALSE.equals(spoofBoss.get("IsValiationPass"))
            && Boolean.FALSE.equals(spoofBoss.get("IsMovePosition"))
            && "".equals(spoofBoss.get("NpcId"))
            && "Mob_GoblinBase".equals(hero.questNpcId(910101))
            && StageLobbyStateStore.loadActiveTransform(dao, 9101, hero) == null
            && "".equals(dao.loadProgressionValue(9101, "active_transform_monster", "")),
        "rejects low-tier mob spoof to unrelated Boss_Goblin01");

    // 2. 同源但升阶 (NORMAL -> BOSS) -> 拒绝
    Map<String, Object> rankEscalation =
        dispatchAndDecode(
            db,
            hero,
            P12CombatStageService.OP_TRANSFORM_MONSTER,
            transformBody("Boss_GoblinAscended", 1));
    check(
        Boolean.FALSE.equals(rankEscalation.get("IsValiationPass"))
            && "Mob_GoblinBase".equals(hero.questNpcId(910101))
            && StageLobbyStateStore.loadActiveTransform(dao, 9101, hero) == null,
        "rejects same-lineage rank escalation NORMAL -> BOSS");

    // 3. 存活 Boss_Goblin01：同源越级 (45 -> 50) 与未知阶位跨值变更均被拒绝
    spawnAliveMonster(hero, 1, 910102, "Boss_Goblin01");
    Map<String, Object> levelEscalation =
        dispatchAndDecode(
            db,
            hero,
            P12CombatStageService.OP_TRANSFORM_MONSTER,
            transformBody("Named_Overlevel", 0));
    check(
        Boolean.FALSE.equals(levelEscalation.get("IsValiationPass"))
            && StageLobbyStateStore.loadActiveTransform(dao, 9101, hero) == null,
        "rejects same-lineage level escalation 45 -> 50");

    Map<String, Object> unknownRank =
        dispatchAndDecode(
            db,
            hero,
            P12CombatStageService.OP_TRANSFORM_MONSTER,
            transformBody("Named_UnknownRank", 0));
    check(
        Boolean.FALSE.equals(unknownRank.get("IsValiationPass"))
            && StageLobbyStateStore.loadActiveTransform(dao, 9101, hero) == null,
        "rejects unknown non-empty rank cross-value transform");

    // 4. 合法同源非升阶 (Boss_Goblin01 BOSS 45 -> Named_Shadow01 NAMED 40) -> 放行并原子落库
    Map<String, Object> legalTransform =
        dispatchAndDecode(
            db,
            hero,
            P12CombatStageService.OP_TRANSFORM_MONSTER,
            transformBody("Named_Shadow01", 1));
    StageLobbyStateStore.TransformState state =
        StageLobbyStateStore.loadActiveTransform(dao, 9101, hero);
    check(
        Boolean.TRUE.equals(legalTransform.get("IsValiationPass"))
            && Boolean.TRUE.equals(legalTransform.get("IsMovePosition"))
            && "Named_Shadow01".equals(legalTransform.get("NpcId"))
            && state != null
            && state.targetSerial() == 910102
            && "Named_Shadow01".equals(state.npcId())
            && "Named_Shadow01".equals(dao.loadProgressionValue(9101, "active_transform_monster", ""))
            && dao.loadProgressionLevel(9101, "active_transform_monster", 0) == 1
            && "Boss_Goblin01".equals(hero.questNpcId(910102)),
        "accepts legal same-lineage non-escalating transform and persists atomically");

    // 5. 规则 A 同名存活怪精确匹配 -> 放行且不覆写已存在的变身形态
    Map<String, Object> sameNpc =
        dispatchAndDecode(
            db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, transformBody("Boss_Goblin01", 0));
    check(
        Boolean.TRUE.equals(sameNpc.get("IsValiationPass"))
            && Boolean.FALSE.equals(sameNpc.get("IsMovePosition"))
            && "Boss_Goblin01".equals(sameNpc.get("NpcId"))
            && "Named_Shadow01".equals(hero.stageRoom().combat().transformedForm(910102))
            && "Boss_Goblin01".equals(dao.loadProgressionValue(9101, "active_transform_monster", "")),
        "Rule A exact same-NPC match succeeds without mutating combat transformedForm");
  }

  private static void verifyStageMonsterPoolConstraint(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStaticCatalog(db);
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE StageInfo (row_id INTEGER, Id TEXT)");
          st.execute(
              "CREATE TABLE Sector (row_id INTEGER, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
          st.execute(
              "CREATE TABLE PopInfo ("
                  + "_ordinal INTEGER, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, "
                  + "TeamId TEXT, _parent_row_id TEXT, _parent_table TEXT, _parent_type TEXT)");
          st.execute(
              "CREATE TABLE AdditionalNpcPopInfosType ("
                  + "row_id INTEGER, _ordinal INTEGER, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT)");
          st.execute(
              "CREATE TABLE AdditionalNpcPopInfo ("
                  + "row_id INTEGER, _ordinal INTEGER, Repeat_Count INTEGER, Repeat_Interval TEXT, "
                  + "Condition_DestroyedNpcId TEXT, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT)");
          st.execute(
              "CREATE TABLE PopGroupInfo ("
                  + "row_id INTEGER, _ordinal INTEGER, RateValue TEXT, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT)");
          st.execute("INSERT INTO StageInfo VALUES (1, 'Stage_Pool_A')");
          st.execute("INSERT INTO StageInfo VALUES (2, 'Stage_Pool_B')");
          st.execute("INSERT INTO Sector VALUES (10, 'StageInfo', '1', 'Sec_A1')");
          st.execute("INSERT INTO Sector VALUES (20, 'StageInfo', '2', 'Sec_B1')");
          // Stage_Pool_A / Sec_A1 仅配置 Mob_GoblinBase 与 Named_WaveShadow(波次增援)
          st.execute(
              "INSERT INTO PopInfo VALUES (0, 'Mob_GoblinBase', '(0,0,0)', '(0,0,1)', '', '', '10', 'Sector', 'Apple::Sdb::Sector')");
          st.execute(
              "INSERT INTO AdditionalNpcPopInfo VALUES (100, 0, 1, '0', '', 'Sector', '10', 'Apple::Sdb::Sector')");
          st.execute(
              "INSERT INTO PopGroupInfo VALUES (200, 0, '1.0', 'AdditionalNpcPopInfo', '100', 'Apple::Sdb::SectorInfo::AdditionalNpcPopInfo')");
          st.execute(
              "INSERT INTO PopInfo VALUES (0, 'Named_WaveShadow', '(1,0,0)', '(0,0,1)', '', '', '200', 'PopGroupInfo', 'Apple::Sdb::SectorInfo::AdditionalNpcPopInfo::PopGroupInfo')");
          // Stage_Pool_B / Sec_B1 配置 Boss_Goblin01
          st.execute(
              "INSERT INTO PopInfo VALUES (0, 'Boss_Goblin01', '(0,0,0)', '(0,0,1)', '', '', '20', 'Sector', 'Apple::Sdb::Sector')");
        }

        Session hero = makeOfflineSession(9102, 61002, "PoolHero");
        hero.currentStage("Stage_Pool_A");
        hero.combatSector("Sec_A1");
        hero.dungeonRunId("run-pool-001");
        spawnAliveMonster(hero, 0, 910201, "Boss_Goblin01");

        // Named_OutsideStage 不在 Stage_Pool_A/Sec_A1 怪物池中（其 baseNpcId=Boss_Goblin01 也不在 Sec_A1）-> 拒绝
        Map<String, Object> outsidePool =
            dispatchAndDecode(
                db,
                hero,
                P12CombatStageService.OP_TRANSFORM_MONSTER,
                transformBody("Named_OutsideStage", 0));
        check(
            Boolean.FALSE.equals(outsidePool.get("IsValiationPass")),
            "rejects target outside current stage/sector monster pool");

        // Named_WaveShadow 在 Sec_A1 的 waveGroups 中 -> 放行
        Map<String, Object> inWavePool =
            dispatchAndDecode(
                db,
                hero,
                P12CombatStageService.OP_TRANSFORM_MONSTER,
                transformBody("Named_WaveShadow", 1));
        check(
            Boolean.TRUE.equals(inWavePool.get("IsValiationPass"))
                && "Named_WaveShadow".equals(inWavePool.get("NpcId")),
            "accepts target present in current sector waveGroups pool");

        // 通过 session.baseNpcIds() 注册 Boss_Goblin01 后，以 Boss_Goblin01 为 BaseNpcId 的 Named_Shadow01 放行
        hero.baseNpcIds(List.of("Boss_Goblin01"));
        Map<String, Object> inBaseIds =
            dispatchAndDecode(
                db,
                hero,
                P12CombatStageService.OP_TRANSFORM_MONSTER,
                transformBody("Named_Shadow01", 0));
        check(
            Boolean.TRUE.equals(inBaseIds.get("IsValiationPass"))
                && "Named_Shadow01".equals(inBaseIds.get("NpcId")),
            "accepts target whose baseNpcId is present in session.baseNpcIds()");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyOnlineEnvelopeAndOwnership(Database db, P12WaveStateDao dao) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session liveHero = new Session("tf-live-9103", channel, null);
      liveHero.characterId(9103);
      liveHero.playerSerial(61003);
      liveHero.account("OnlineTransformHero");
      liveHero.currentStage("Ep01Stage02");
      liveHero.dungeonRunId("run-online-001");
      spawnAliveMonster(liveHero, 0, 910301, "Boss_Goblin01");

      byte[] rawValid = transformBody("Named_Shadow01", 1);

      // 1. 裸载荷（无 NativeRequestEnvelope）-> fail-closed 拒绝
      Map<String, Object> bareReply =
          dispatchAndDecode(db, liveHero, P12CombatStageService.OP_TRANSFORM_MONSTER, rawValid);
      check(
          Boolean.FALSE.equals(bareReply.get("IsValiationPass"))
              && StageLobbyStateStore.loadActiveTransform(dao, 9103, liveHero) == null,
          "online channel rejects bare payload without NativeRequestEnvelope");

      // 2. 损坏 CRC 信封 -> fail-closed 拒绝
      byte[] badCrc = wrapNativeEnvelope(P12CombatStageService.OP_TRANSFORM_MONSTER, rawValid);
      badCrc[badCrc.length - 1] ^= 0x55;
      Map<String, Object> badCrcReply =
          dispatchAndDecode(db, liveHero, P12CombatStageService.OP_TRANSFORM_MONSTER, badCrc);
      check(
          Boolean.FALSE.equals(badCrcReply.get("IsValiationPass")),
          "online channel rejects corrupted NativeRequestEnvelope CRC");

      // 3. 多余尾随字节 -> 拒绝
      byte[] trailingGarbage =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("Named_Shadow01"))
              .u8(1)
              .u8(0)
              .toByteArray();
      Map<String, Object> trailingReply =
          dispatchAndDecode(
              db,
              liveHero,
              P12CombatStageService.OP_TRANSFORM_MONSTER,
              wrapNativeEnvelope(P12CombatStageService.OP_TRANSFORM_MONSTER, trailingGarbage));
      check(
          Boolean.FALSE.equals(trailingReply.get("IsValiationPass")),
          "online channel rejects trailing garbage bytes");

      // 4. 非法布尔字节 (2) -> 拒绝
      byte[] badFlag = transformBody("Named_Shadow01", 2);
      Map<String, Object> badFlagReply =
          dispatchAndDecode(
              db,
              liveHero,
              P12CombatStageService.OP_TRANSFORM_MONSTER,
              wrapNativeEnvelope(P12CombatStageService.OP_TRANSFORM_MONSTER, badFlag));
      check(
          Boolean.FALSE.equals(badFlagReply.get("IsValiationPass")),
          "online channel rejects non-boolean move flag byte=2");

      // 5. 合法 NativeRequestEnvelope -> 放行
      byte[] goodEnvelope =
          wrapNativeEnvelope(P12CombatStageService.OP_TRANSFORM_MONSTER, rawValid);
      Map<String, Object> okReply =
          dispatchAndDecode(db, liveHero, P12CombatStageService.OP_TRANSFORM_MONSTER, goodEnvelope);
      check(
          Boolean.TRUE.equals(okReply.get("IsValiationPass"))
              && "Named_Shadow01".equals(okReply.get("NpcId"))
              && "Named_Shadow01".equals(dao.loadProgressionValue(9103, "active_transform_monster", "")),
          "online channel accepts valid NativeRequestEnvelope same-lineage transform");

      // 6. 已吊销会话 -> 拒绝
      liveHero.revoke();
      Map<String, Object> revokedReply =
          dispatchAndDecode(
              db,
              liveHero,
              P12CombatStageService.OP_TRANSFORM_MONSTER,
              wrapNativeEnvelope(
                  P12CombatStageService.OP_TRANSFORM_MONSTER, transformBody("Boss_Goblin01", 0)));
      check(
          Boolean.FALSE.equals(revokedReply.get("IsValiationPass")),
          "online channel rejects revoked session");

      // 7. 未选角会话 (characterId=0) -> 拒绝或拦截且不写库
      Session unbound = new Session("tf-live-unbound", channel, null);
      unbound.account("UnboundHero");
      unbound.currentStage("Ep01Stage02");
      List<Packet> unboundSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          db,
          unbound,
          new Packet(
              P12CombatStageService.OP_TRANSFORM_MONSTER,
              wrapNativeEnvelope(P12CombatStageService.OP_TRANSFORM_MONSTER, rawValid)),
          unboundSink::add);
      boolean unboundBlocked = unboundSink.isEmpty();
      if (!unboundBlocked) {
        Map<String, Object> unboundReply =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12CombatStageService.OP_TRANSFORM_MONSTER),
                unboundSink.get(0).body());
        unboundBlocked = Boolean.FALSE.equals(unboundReply.get("IsValiationPass"));
      }
      check(
          unboundBlocked,
          "online channel blocks session without selected characterId");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOfflineNoCatalogCompatibility(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session hero = makeOfflineSession(9105, 61005, "OfflineCodecHero");
        hero.currentStage("Ep01Stage01");

        Map<String, Object> empty =
            dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, new byte[0]);
        check(
            Boolean.FALSE.equals(empty.get("IsValiationPass")) && "".equals(empty.get("NpcId")),
            "offline no-catalog rejects empty payload");

        Map<String, Object> withMove =
            dispatchAndDecode(
                db,
                hero,
                P12CombatStageService.OP_TRANSFORM_MONSTER,
                transformBody("Boss_Goblin01", 1));
        check(
            Boolean.TRUE.equals(withMove.get("IsValiationPass"))
                && Boolean.TRUE.equals(withMove.get("IsMovePosition"))
                && "Boss_Goblin01".equals(withMove.get("NpcId"))
                && "Boss_Goblin01".equals(dao.loadProgressionValue(9105, "active_transform_monster", ""))
                && dao.loadProgressionLevel(9105, "active_transform_monster", 0) == 1,
            "offline no-catalog accepts valid payload with move flag");

        Map<String, Object> withoutMove =
            dispatchAndDecode(
                db,
                hero,
                P12CombatStageService.OP_TRANSFORM_MONSTER,
                RoleListBuilder.wstr("Mob_Wolf02"));
        check(
            Boolean.TRUE.equals(withoutMove.get("IsValiationPass"))
                && Boolean.FALSE.equals(withoutMove.get("IsMovePosition"))
                && "Mob_Wolf02".equals(withoutMove.get("NpcId"))
                && "Mob_Wolf02".equals(dao.loadProgressionValue(9105, "active_transform_monster", "")),
            "offline no-catalog accepts valid payload without move flag");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifySingleTransactionAtomicity(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStaticCatalog(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        // 先触发建表，再在 p12_progression_state 上挂接模拟故障触发器
        dao.loadProgressionValue(9104, "init_check", "");
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute(
              "CREATE TRIGGER fail_transform_progression "
                  + "BEFORE INSERT ON p12_progression_state "
                  + "WHEN NEW.state_key = 'active_transform_monster' AND NEW.state_value = 'Named_Shadow01' "
                  + "BEGIN SELECT RAISE(ABORT, 'simulated_progression_failure'); END");
        }

        Session hero = makeOfflineSession(9104, 61004, "AtomicHero");
        hero.currentStage("Ep01Stage03");
        hero.dungeonRunId("run-atomic-001");
        spawnAliveMonster(hero, 0, 910401, "Boss_Goblin01");

        boolean threw = false;
        try {
          dispatchAndDecode(
              db,
              hero,
              P12CombatStageService.OP_TRANSFORM_MONSTER,
              transformBody("Named_Shadow01", 1));
        } catch (RuntimeException expected) {
          threw = true;
        }
        check(threw, "atomic transaction surfaces progression write failure");
        check(
            StageLobbyStateStore.loadActiveTransform(dao, 9104, hero) == null
                && "".equals(dao.loadProgressionValue(9104, "active_transform_monster", ""))
                && hero.stageRoom().combat().transformedForm(910401) == null,
            "failed progression write rolls back g12_stage_transform_state and leaves combat form clean");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-transform-antispoof-");
    Path mainDbPath = tempDir.resolve("main.db");
    try (Database db = new Database(mainDbPath.toString())) {
      try {
        seedStaticCatalog(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        verifyLineageRankAndLevelRules(db, dao);
        verifyOnlineEnvelopeAndOwnership(db, dao);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(mainDbPath);
    }
    verifyStageMonsterPoolConstraint(tempDir.resolve("pool.db"));
    verifySingleTransactionAtomicity(tempDir.resolve("atomic.db"));
    verifyOfflineNoCatalogCompatibility(tempDir.resolve("offline.db"));
    Files.deleteIfExists(tempDir);
    System.out.println("{\"transformMonsterAntiSpoofAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }
}
