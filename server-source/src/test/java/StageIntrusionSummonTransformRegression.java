// 【模块职责】验证 0x2997 配置驱动乱入、0x3B4C 召唤复活数组与 0xD509 NpcInfo/存活怪校验闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 库中通过 P12WaveRouter 分派，核对回包字段、数组载荷与运行期持久化。
// 【线程模型与不变量】每组测试使用独立临时库与会话，结束前关闭批引擎并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageVisitRequests 或 StageLobbyStateStore 后运行本测试与 P12AllWavesRegression。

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
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

public final class StageIntrusionSummonTransformRegression {
  private static final int S2C_RENEW_NPC_SUMMON = 23426;
  private static int assertions;

  private StageIntrusionSummonTransformRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StageIntrusionSummonTransformRegression failed: " + label);
    }
  }

  private static Session makeOfflineSession(int charId, int serial, String account) {
    Session session = new Session("c09-test-" + charId, null, null);
    session.characterId(charId);
    session.playerSerial(serial);
    session.account(account);
    return session;
  }

  private static Packet dispatchSingle(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    return sink.get(0);
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    Packet reply = dispatchSingle(db, session, opcode, body);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static List<Integer> decodeReviveActorIds(Packet reply) {
    List<byte[]> rawItems =
        P12BinaryWireCodec.decodeFixedArrayS2c(S2C_RENEW_NPC_SUMMON, reply.body(), 4, false);
    List<Integer> serials = new ArrayList<>(rawItems.size());
    for (byte[] item : rawItems) {
      serials.add((int) new PacketReader(item).u32());
    }
    return serials;
  }

  private static void spawnAliveMonster(Session session, int slot, int serial, String npcId) {
    session.questNpc(serial, npcId);
    StageCombatState combat = session.stageRoom().combat();
    byte[] createBody =
        StageCombatState.buildCreatePopInfoNpc(slot, serial, session.playerSerial(), 1200L, 1200L);
    combat.noteFrame(session, slot + 1, 0xF704, createBody);
    combat.monsterHp(serial, 1200.0);
  }

  private static void verifyTownAndNonDungeonRejections(Database db, P12WaveStateDao dao) {
    Session townHero = makeOfflineSession(8101, 51001, "TownHero");
    townHero.currentStage("Ep01Village01");

    Map<String, Object> intrusionInTown =
        dispatchAndDecode(db, townHero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
    check(
        ((Number) intrusionInTown.get("Result")).intValue() != 0
            && dao.loadProgressionLevel(8101, "stage_event_2997", 0) == 0,
        "0x2997 rejected in village without fake counter");

    Packet summonInTown =
        dispatchSingle(db, townHero, P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0]);
    check(
        decodeReviveActorIds(summonInTown).isEmpty()
            && dao.loadProgressionLevel(8101, "stage_event_3b4c", 0) == 0,
        "0x3B4C returns empty ReviveActorIds in village without fake counter");

    byte[] transformBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Boss_Goblin01")).u8(1).toByteArray();
    Map<String, Object> transformInTown =
        dispatchAndDecode(db, townHero, P12CombatStageService.OP_TRANSFORM_MONSTER, transformBody);
    check(
        Boolean.FALSE.equals(transformInTown.get("IsValiationPass")),
        "0xD509 rejected in village");

    townHero.currentStage("Lobby01");
    Map<String, Object> intrusionInLobby =
        dispatchAndDecode(db, townHero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
    check(
        ((Number) intrusionInLobby.get("Result")).intValue() != 0,
        "0x2997 rejected in lobby");
  }

  private static void verifyConfigDrivenIntrusion(Database db, P12WaveStateDao dao)
      throws Exception {
    Session hero = makeOfflineSession(8102, 51002, "IntrusionHero");
    hero.currentStage("Ep01Stage01");
    hero.dungeonRunId("run-intrusion-001");

    // 缺失原版乱入配置表 -> fail-closed
    Map<String, Object> missingCfg =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
    check(
        ((Number) missingCfg.get("Result")).intValue() != 0
            && dao.loadProgressionLevel(8102, "stage_event_2997", 0) == 0
            && StageLobbyStateStore.loadRunIntrusionRecord(dao, 8102, hero) == null,
        "0x2997 fails closed when intrusion config is absent");

    // 注入原版 IntrusionInfo 与 IntrusionStageDropInfo（概率 0 -> 不触发）
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IntrusionInfo ("
              + "Id TEXT, StageId TEXT, NpcId TEXT, Probability REAL, DropId TEXT)");
      st.execute(
          "CREATE TABLE IntrusionStageDropInfo (StageId TEXT, DropId TEXT)");
      st.execute(
          "INSERT INTO IntrusionInfo VALUES "
              + "('INT_ZERO', 'Ep01Stage01', 'Boss_Intruder_01', 0.0, '')");
      st.execute(
          "INSERT INTO IntrusionStageDropInfo VALUES ('Ep01Stage01', 'Drop_Intrusion_Ep01')");
    }
    Map<String, Object> zeroProb =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
    check(
        ((Number) zeroProb.get("Result")).intValue() != 0
            && StageLobbyStateStore.loadRunIntrusionRecord(dao, 8102, hero) == null,
        "0x2997 rejects probability=0 config");

    // 更新为合法配置概率 1.0 -> 首次触发成功，同局重复触发被拒绝
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE IntrusionInfo SET Probability = 1.0 WHERE Id = 'INT_ZERO'");
    }
    Map<String, Object> firstTrigger =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
    StageLobbyStateStore.IntrusionRunRecord rec =
        StageLobbyStateStore.loadRunIntrusionRecord(dao, 8102, hero);
    check(
        ((Number) firstTrigger.get("Result")).intValue() == 0
            && rec != null
            && "Boss_Intruder_01".equals(rec.npcId())
            && "Drop_Intrusion_Ep01".equals(rec.dropId())
            && dao.loadProgressionLevel(8102, "stage_event_2997", 0) == 0,
        "0x2997 succeeds with IntrusionInfo + IntrusionStageDropInfo and records run state");

    Map<String, Object> dupTrigger =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
    check(
        ((Number) dupTrigger.get("Result")).intValue() != 0,
        "0x2997 rejects duplicate trigger in same dungeon run");

    // 换新副本 runId 后允许再次触发
    hero.dungeonRunId("run-intrusion-002");
    Map<String, Object> nextRunTrigger =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
    check(
        ((Number) nextRunTrigger.get("Result")).intValue() == 0
            && StageLobbyStateStore.loadRunIntrusionRecord(dao, 8102, hero) != null,
        "0x2997 allows trigger in a new dungeon run");
  }

  private static void verifyEventConfigXmlIntrusion(Path xmlDbPath) throws Exception {
    try (Database db = new Database(xmlDbPath.toString())) {
      try {
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute(
              "CREATE TABLE login_configuration_definition ("
                  + "message_index INTEGER, ordinal INTEGER, definition_xml TEXT)");
          String xml =
              "<EventConfiguration><EventIntrusionInfos>"
                  + "<EventIntrusionId value=\"EVT_INTRUDE_01\"/>"
                  + "<EventIntrusionGroupProbability value=\"1.0\"/>"
                  + "<EventIntrusionGroupList><item><NpcId value=\"Event_Intruder_Npc\"/>"
                  + "<RateValue value=\"1.0\"/></item></EventIntrusionGroupList>"
                  + "</EventIntrusionInfos></EventConfiguration>";
          st.execute(
              "INSERT INTO login_configuration_definition VALUES (1, 0, '" + xml + "')");
        }
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session hero = makeOfflineSession(8105, 51005, "XmlIntrudeHero");
        hero.currentStage("Ep02Stage03");
        hero.dungeonRunId("run-xml-001");

        Map<String, Object> mismatch =
            dispatchAndDecode(
                db,
                hero,
                P12CombatStageService.OP_INTRUSION_NPC_POP,
                RoleListBuilder.wstr("UNKNOWN_EVT"));
        check(
            ((Number) mismatch.get("Result")).intValue() != 0,
            "0x2997 rejects unmatched EventIntrusionId");

        Map<String, Object> matched =
            dispatchAndDecode(
                db,
                hero,
                P12CombatStageService.OP_INTRUSION_NPC_POP,
                RoleListBuilder.wstr("EVT_INTRUDE_01"));
        StageLobbyStateStore.IntrusionRunRecord rec =
            StageLobbyStateStore.loadRunIntrusionRecord(dao, 8105, hero);
        check(
            ((Number) matched.get("Result")).intValue() == 0
                && rec != null
                && "Event_Intruder_Npc".equals(rec.npcId())
                && "EVT_INTRUDE_01".equals(rec.dropId()),
            "0x2997 loads EventIntrusionInfos XML configuration");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(xmlDbPath);
    }
  }

  private static void verifyRenewNpcSummon(Database db, P12WaveStateDao dao) {
    Session hero = makeOfflineSession(8103, 51003, "SummonHero");
    hero.currentStage("Ep01Stage02");
    hero.dungeonRunId("run-summon-001");

    // 活跃副本但无存活目标 -> 返回空数组且不写假计数
    Packet emptyReply =
        dispatchSingle(db, hero, P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0]);
    check(
        decodeReviveActorIds(emptyReply).isEmpty()
            && dao.loadProgressionLevel(8103, "stage_event_3b4c", 0) == 0,
        "0x3B4C returns empty ReviveActorIds when no alive combat actors exist");

    // 生成两只存活怪/召唤物 -> 返回非空 ReviveActorIds
    spawnAliveMonster(hero, 0, 900101, "Summon_Golem01");
    spawnAliveMonster(hero, 1, 900102, "Mob_Goblin01");
    Packet activeReply =
        dispatchSingle(db, hero, P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0]);
    List<Integer> reviveIds = decodeReviveActorIds(activeReply);
    check(
        reviveIds.size() == 2
            && reviveIds.contains(900101)
            && reviveIds.contains(900102)
            && !reviveIds.contains(51003)
            && dao.loadProgressionLevel(8103, "stage_event_3b4c", 0) == 0,
        "0x3B4C returns non-empty ReviveActorIds from StageCombatState without fake counter");

    // 击杀其中一只后，仅返回剩余存活目标
    StageCombatState combat = hero.stageRoom().combat();
    combat.markDestroyed(new int[] {900101});
    combat.monsterHp(900101, 0.0);
    Packet afterKillReply =
        dispatchSingle(db, hero, P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0]);
    List<Integer> remainingIds = decodeReviveActorIds(afterKillReply);
    check(
        remainingIds.size() == 1 && remainingIds.contains(900102),
        "0x3B4C excludes destroyed actors from ReviveActorIds");
  }

  private static void verifyTransformMonsterWithNpcCatalog(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE NpcInfo (Id TEXT, Rank TEXT, Level INTEGER)");
      st.execute("CREATE TABLE NamedNpc (Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      st.execute("INSERT INTO NpcInfo VALUES ('Boss_Goblin01', 'BOSS', 45)");
      st.execute("INSERT INTO NamedNpc VALUES ('Named_Shadow01', 'Boss_Goblin01', 'NAMED')");
    }

    Session hero = makeOfflineSession(8104, 51004, "TransformHero");
    hero.currentStage("Ep01Stage03");
    hero.dungeonRunId("run-transform-001");

    // 存在 NpcInfo 表但房间无存活怪物 -> 拒绝合法目标
    byte[] validBossBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Boss_Goblin01")).u8(1).toByteArray();
    Map<String, Object> noMonsterReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, validBossBody);
    check(
        Boolean.FALSE.equals(noMonsterReply.get("IsValiationPass")),
        "0xD509 rejects valid NpcInfo target when room has no alive monster");

    // 生成存活怪后：不存在的 Fake_Boss_999 仍被拒绝
    spawnAliveMonster(hero, 0, 900201, "Mob_GoblinBase");
    byte[] fakeBossBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Fake_Boss_999")).u8(1).toByteArray();
    Map<String, Object> fakeReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, fakeBossBody);
    check(
        Boolean.FALSE.equals(fakeReply.get("IsValiationPass"))
            && StageLobbyStateStore.loadActiveTransform(dao, 8104, hero) == null,
        "0xD509 rejects non-existent Fake_Boss_999 against NpcInfo");

    // 合法 NpcInfo 目标 + 房间存活怪 -> 放行并同步更新运行期变身状态与属性引用
    Map<String, Object> okBoss =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, validBossBody);
    StageLobbyStateStore.TransformState state =
        StageLobbyStateStore.loadActiveTransform(dao, 8104, hero);
    check(
        Boolean.TRUE.equals(okBoss.get("IsValiationPass"))
            && Boolean.TRUE.equals(okBoss.get("IsMovePosition"))
            && "Boss_Goblin01".equals(okBoss.get("NpcId"))
            && state != null
            && state.targetSerial() == 900201
            && "Boss_Goblin01".equals(state.npcId())
            && "NpcInfo".equals(state.sourceTable())
            && "BOSS".equals(state.npcRank())
            && state.npcLevel() == 45
            && "Boss_Goblin01".equals(hero.questNpcId(900201)),
        "0xD509 accepts valid NpcInfo target and updates run transform state + questNpc");

    // NamedNpc 目标也应被识别并写入 BaseNpcId 引用
    byte[] namedBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Named_Shadow01")).u8(0).toByteArray();
    Map<String, Object> okNamed =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, namedBody);
    StageLobbyStateStore.TransformState namedState =
        StageLobbyStateStore.loadActiveTransform(dao, 8104, hero);
    check(
        Boolean.TRUE.equals(okNamed.get("IsValiationPass"))
            && namedState != null
            && "NamedNpc".equals(namedState.sourceTable())
            && "Boss_Goblin01".equals(namedState.baseNpcId())
            && "NAMED".equals(namedState.npcRank()),
        "0xD509 accepts NamedNpc target with BaseNpcId metadata");

    // 房间怪物全部死亡后再次变身应被拒绝
    StageCombatState combat = hero.stageRoom().combat();
    combat.markDestroyed(new int[] {900201});
    combat.monsterHp(900201, 0.0);
    Map<String, Object> deadRoomReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, validBossBody);
    check(
        Boolean.FALSE.equals(deadRoomReply.get("IsValiationPass")),
        "0xD509 rejects transform after room monster is destroyed");
  }

  private static void verifyLiveSessionFailClosedWithoutNpcTable(Path liveDbPath) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(liveDbPath.toString())) {
      try {
        Session liveHero = new Session("c09-live-8106", channel, null);
        liveHero.characterId(8106);
        liveHero.playerSerial(51006);
        liveHero.account("LiveHero");
        liveHero.currentStage("Ep01Stage04");
        liveHero.dungeonRunId("run-live-001");

        byte[] body =
            new PacketWriter().bytes(RoleListBuilder.wstr("Boss_Goblin01")).u8(1).toByteArray();
        Map<String, Object> reply =
            dispatchAndDecode(db, liveHero, P12CombatStageService.OP_TRANSFORM_MONSTER, body);
        check(
            Boolean.FALSE.equals(reply.get("IsValiationPass")),
            "0xD509 fails closed on live channel when static NPC catalog is missing");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
      deleteDbFiles(liveDbPath);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-c09-stage-reg-");
    Path mainDbPath = tempDir.resolve("main.db");
    try (Database db = new Database(mainDbPath.toString())) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        verifyTownAndNonDungeonRejections(db, dao);
        verifyConfigDrivenIntrusion(db, dao);
        verifyRenewNpcSummon(db, dao);
        verifyTransformMonsterWithNpcCatalog(db, dao);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(mainDbPath);
    }
    verifyEventConfigXmlIntrusion(tempDir.resolve("xml.db"));
    verifyLiveSessionFailClosedWithoutNpcTable(tempDir.resolve("live.db"));
    Files.deleteIfExists(tempDir);
    System.out.println("{\"stageIntrusionSummonTransformAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }
}
