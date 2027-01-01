// 【模块职责】验证 0x2997 配置驱动乱入、0x3B4C 召唤复活数组与 0xD509 NpcInfo/存活怪校验闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 库中通过 P12WaveRouter 分派，核对回包字段、数组载荷与运行期持久化。
// 【线程模型与不变量】每组测试使用独立临时库与会话，结束前关闭批引擎并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageVisitRequests 或 StageLobbyStateStore 后运行本测试与 P12AllWavesRegression。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.game.MonsterLootSync;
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
    spawnAliveMonsterWithHp(session, slot, serial, npcId, 1200L, 1200.0);
  }

  private static void spawnAliveMonsterWithHp(
      Session session, int slot, int serial, String npcId, long maxHp, double curHp) {
    session.questNpc(serial, npcId);
    StageCombatState combat = session.stageRoom().combat();
    byte[] createBody =
        StageCombatState.buildCreatePopInfoNpc(slot, serial, session.playerSerial(), maxHp, maxHp);
    combat.noteFrame(session, slot + 1, 0xF704, createBody);
    combat.monsterHp(serial, curHp);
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

    // 换新副本 runId 后允许再次触发，并验证乱入防重掷（单趟未命中落库占位，后续 49 次均被拒）
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE IntrusionInfo SET Probability = 0.01 WHERE Id = 'INT_ZERO'");
    }
    hero.dungeonRunId("run-intrusion-miss-001");
    AtomicInteger rollCalls = new AtomicInteger(0);
    StageLobbyStateStore.setIntrusionRollSupplierForTest(() -> {
      rollCalls.incrementAndGet();
      return 0.50;
    });
    try {
      for (int attempt = 0; attempt < 50; attempt++) {
        Map<String, Object> missReply =
            dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
        check(
            ((Number) missReply.get("Result")).intValue() == 1,
            "0x2997 miss attempt #" + (attempt + 1) + " returns Result=1");
      }
      StageLobbyStateStore.IntrusionRunRecord missRec =
          StageLobbyStateStore.loadRunIntrusionRecord(dao, 8102, hero);
      check(
          rollCalls.get() == 1
              && missRec != null
              && missRec.npcId().isEmpty()
              && StageLobbyStateStore.INTRUSION_MISSED_DROP_ID.equals(missRec.dropId())
              && !missRec.triggered(),
          "0x2997 rolls at most once per run and persists miss placeholder row");

      // 另建新 runKey 令首次命中：注册乱入 NPC，消费掉落闭环，且二次触发仍返回 Result=1
      hero.dungeonRunId("run-intrusion-hit-002");
      StageLobbyStateStore.setIntrusionRollSupplierForTest(() -> 0.001);
      Map<String, Object> hitReply =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
      StageCombatState combat = hero.stageRoom().combat();
      check(
          ((Number) hitReply.get("Result")).intValue() == 0
              && combat.intrusionNpcs().containsValue("Boss_Intruder_01"),
          "0x2997 hit registers intrusion NPC in StageCombatState");
      int intrusionSerial =
          combat.intrusionNpcs().entrySet().stream()
              .filter(entry -> "Boss_Intruder_01".equals(entry.getValue()))
              .map(Map.Entry::getKey)
              .findFirst()
              .orElse(0);
      check(
          intrusionSerial > 0
              && "Boss_Intruder_01".equals(hero.questNpcId(intrusionSerial))
              && combat.monsterHp(intrusionSerial) > 0.0,
          "0x2997 hit spawns alive intrusion NPC with positive HP");

      Map<String, Object> hitDupReply =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_INTRUSION_NPC_POP, new byte[0]);
      check(
          ((Number) hitDupReply.get("Result")).intValue() == 1,
          "0x2997 rejects second request in same run after hit");

      String consumedDrop =
          MonsterLootSync.resolveAndConsumeIntrusionDrop(db, hero, "Boss_Intruder_01");
      String secondConsume =
          MonsterLootSync.resolveAndConsumeIntrusionDrop(db, hero, "Boss_Intruder_01");
      check(
          "Drop_Intrusion_Ep01".equals(consumedDrop) && secondConsume.isEmpty(),
          "MonsterLootSync consumes intrusion drop_id once via loadRunIntrusionRecord");
    } finally {
      StageLobbyStateStore.setIntrusionRollSupplierForTest(null);
    }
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

    // 活跃副本但无已死亡召唤物 -> 返回空数组且不写假计数
    Packet emptyReply =
        dispatchSingle(db, hero, P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0]);
    check(
        decodeReviveActorIds(emptyReply).isEmpty()
            && dao.loadProgressionLevel(8103, "stage_event_3b4c", 0) == 0,
        "0x3B4C returns empty ReviveActorIds when no dead summoned actors exist");

    // 房间内同时存在存活普通敌怪(2001)、存活召唤物(3001)与已死亡召唤物(3002)
    StageCombatState combat = hero.stageRoom().combat();
    spawnAliveMonster(hero, 0, 2001, "Mob_Goblin01");
    spawnAliveMonster(hero, 1, 3001, "Summon_Golem01");
    spawnAliveMonster(hero, 2, 3002, "Summon_Golem02");
    combat.registerSummonedNpc(3001, "Ep01Stage02");
    combat.registerSummonedNpc(3002, "Ep01Stage02");
    combat.monsterHp(3002, 0.0);
    combat.noteSummonedDeath(3002);

    Packet reviveReply =
        dispatchSingle(db, hero, P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0]);
    List<Integer> reviveIds = decodeReviveActorIds(reviveReply);
    check(
        reviveIds.equals(List.of(3002))
            && !reviveIds.contains(2001)
            && !reviveIds.contains(3001)
            && !reviveIds.contains(51003)
            && combat.monsterHp(3002) > 0.0
            && combat.isSummonedNpc(3002)
            && dao.loadProgressionLevel(8103, "stage_event_3b4c", 0) == 0,
        "0x3B4C revives only dead summoned NPC [3002] and excludes alive normal/summon actors");

    // 已复活处于存活态时再次发送 -> 返回空数组
    Packet alreadyAliveReply =
        dispatchSingle(db, hero, P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0]);
    check(
        decodeReviveActorIds(alreadyAliveReply).isEmpty(),
        "0x3B4C returns empty when previously revived summon is still alive");

    // 再次死亡并超出复活上限后发送 -> 返回空数组
    combat.monsterHp(3002, 0.0);
    combat.noteSummonedDeath(3002);
    Packet overLimitReply =
        dispatchSingle(db, hero, P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0]);
    check(
        decodeReviveActorIds(overLimitReply).isEmpty(),
        "0x3B4C returns empty after summon exceeds max revive count");
  }

  private static void verifyTransformMonsterWithNpcCatalog(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE NpcInfo (Id TEXT, Rank TEXT, Level INTEGER, MaxHp REAL)");
      st.execute("CREATE TABLE NamedNpc (Id TEXT, BaseNpcId TEXT, Rank TEXT, MaxHp REAL)");
      st.execute("CREATE TABLE NpcTransformInfo (source_npc_id TEXT, target_npc_id TEXT)");
      st.execute("INSERT INTO NpcInfo VALUES ('Boss_Goblin01', 'BOSS', 45, 4500.0)");
      st.execute("INSERT INTO NpcInfo VALUES ('Mob_Slime01', 'NORMAL', 10, 1200.0)");
      st.execute("INSERT INTO NpcInfo VALUES ('Mob_Slime02', 'NORMAL', 15, 3000.0)");
      st.execute("INSERT INTO NpcInfo VALUES ('QuestBoss_999', 'BOSS', 60, 99999.0)");
      st.execute("INSERT INTO NamedNpc VALUES ('Named_Shadow01', 'Boss_Goblin01', 'NAMED', 6000.0)");
      st.execute("INSERT INTO NpcTransformInfo VALUES ('Mob_Slime01', 'Mob_Slime02')");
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

    // 生成普通小怪 Mob_Slime01 后：不存在目标与非白名单任务目标均被拒绝
    spawnAliveMonster(hero, 0, 900201, "Mob_Slime01");
    byte[] fakeBossBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Fake_Boss_999")).u8(1).toByteArray();
    Map<String, Object> fakeReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, fakeBossBody);
    check(
        Boolean.FALSE.equals(fakeReply.get("IsValiationPass"))
            && StageLobbyStateStore.loadActiveTransform(dao, 8104, hero) == null,
        "0xD509 rejects non-existent Fake_Boss_999 against NpcInfo");

    byte[] spoofQuestBossBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("QuestBoss_999")).u8(1).toByteArray();
    Map<String, Object> spoofReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, spoofQuestBossBody);
    check(
        Boolean.FALSE.equals(spoofReply.get("IsValiationPass"))
            && "Mob_Slime01".equals(hero.questNpcId(900201)),
        "0xD509 rejects non-whitelisted QuestBoss_999 spoof and preserves questNpc");

    // 合法白名单变身 Mob_Slime01 -> Mob_Slime02：保留原 questNpc，刷新血量并记录当前形态
    StageCombatState combat = hero.stageRoom().combat();
    combat.monsterHp(900201, 600.0); // 50% HP
    byte[] slime2Body =
        new PacketWriter().bytes(RoleListBuilder.wstr("Mob_Slime02")).u8(1).toByteArray();
    Map<String, Object> okSlime2 =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, slime2Body);
    StageLobbyStateStore.TransformState slimeState =
        StageLobbyStateStore.loadActiveTransform(dao, 8104, hero);
    check(
        Boolean.TRUE.equals(okSlime2.get("IsValiationPass"))
            && Boolean.TRUE.equals(okSlime2.get("IsMovePosition"))
            && "Mob_Slime02".equals(okSlime2.get("NpcId"))
            && slimeState != null
            && slimeState.targetSerial() == 900201
            && "Mob_Slime02".equals(slimeState.npcId())
            && "Mob_Slime01".equals(hero.questNpcId(900201))
            && Math.abs(combat.monsterMaxHp(900201) - 3000.0) < 0.01
            && Math.abs(combat.monsterHp(900201) - 1500.0) < 0.01
            && "Mob_Slime02".equals(
                StageLobbyStateStore.resolveCombatTransformNpcId(dao, 8104, hero, 900201)),
        "0xD509 whitelisted transform refreshes HP proportionally without overwriting questNpc");

    // 击杀变身后小怪：任务死亡归属仍为原始 Mob_Slime01，不计入变身目标 Mob_Slime02
    hero.noteQuestDeath(900201);
    List<String> questDeaths = hero.takeQuestDeaths();
    check(
        questDeaths.equals(List.of("Mob_Slime01")),
        "killing transformed monster credits original questNpcId rather than spoofed/target form");

    // NamedNpc BaseNpcId 映射：Boss_Goblin01 -> Named_Shadow01 放行并保留原 questNpc
    spawnAliveMonster(hero, 1, 900202, "Boss_Goblin01");
    byte[] namedBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Named_Shadow01")).u8(0).toByteArray();
    Map<String, Object> okNamed =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, namedBody);
    StageLobbyStateStore.TransformState namedState =
        StageLobbyStateStore.loadActiveTransform(dao, 8104, hero);
    check(
        Boolean.TRUE.equals(okNamed.get("IsValiationPass"))
            && namedState != null
            && namedState.targetSerial() == 900202
            && "NamedNpc".equals(namedState.sourceTable())
            && "Boss_Goblin01".equals(namedState.baseNpcId())
            && "NAMED".equals(namedState.npcRank())
            && "Boss_Goblin01".equals(hero.questNpcId(900202))
            && Math.abs(combat.monsterMaxHp(900202) - 6000.0) < 0.01,
        "0xD509 accepts NamedNpc BaseNpcId mapping, refreshes HP, and preserves questNpc");

    // 房间怪物全部死亡后再次变身应被拒绝
    combat.markDestroyed(new int[] {900201, 900202});
    combat.monsterHp(900201, 0.0);
    combat.monsterHp(900202, 0.0);
    Map<String, Object> deadRoomReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, namedBody);
    check(
        Boolean.FALSE.equals(deadRoomReply.get("IsValiationPass")),
        "0xD509 rejects transform after room monsters are destroyed");
  }

  private static void verifyLiveSessionTransformSpoofBlocked(Database db, P12WaveStateDao dao) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session liveHero = new Session("c09-live-8107", channel, null);
      liveHero.characterId(8107);
      liveHero.playerSerial(51007);
      liveHero.account("LiveTransformHero");
      liveHero.currentStage("Ep01Stage05");
      liveHero.dungeonRunId("run-live-transform-001");
      spawnAliveMonster(liveHero, 0, 900301, "Mob_Slime01");

      byte[] spoofBody =
          new PacketWriter().bytes(RoleListBuilder.wstr("QuestBoss_999")).u8(1).toByteArray();
      Map<String, Object> spoofReply =
          dispatchAndDecode(db, liveHero, P12CombatStageService.OP_TRANSFORM_MONSTER, spoofBody);
      check(
          Boolean.FALSE.equals(spoofReply.get("IsValiationPass"))
              && "Mob_Slime01".equals(liveHero.questNpcId(900301)),
          "online 0xD509 rejects non-whitelisted QuestBoss_999 spoof");

      byte[] validBody =
          new PacketWriter().bytes(RoleListBuilder.wstr("Mob_Slime02")).u8(0).toByteArray();
      Map<String, Object> validReply =
          dispatchAndDecode(db, liveHero, P12CombatStageService.OP_TRANSFORM_MONSTER, validBody);
      check(
          Boolean.TRUE.equals(validReply.get("IsValiationPass"))
              && "Mob_Slime01".equals(liveHero.questNpcId(900301))
              && Math.abs(liveHero.stageRoom().combat().monsterMaxHp(900301) - 3000.0) < 0.01,
          "online 0xD509 accepts whitelisted transform without overwriting questNpc");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyTransformGuardsAndRateLimits(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO NamedNpc VALUES ('Named_WeakShadow01', 'Boss_Goblin01', 'NAMED', 800.0)");
      st.execute("INSERT INTO NpcInfo VALUES ('Mob_ZeroHpTarget', 'NORMAL', 20, 0.0)");
      st.execute("INSERT INTO NpcInfo VALUES ('Mob_LowLevelHighHp', 'NORMAL', 5, 4000.0)");
      st.execute("INSERT INTO NpcInfo VALUES ('Mob_Slime03', 'NORMAL', 20, 5000.0)");
      st.execute("INSERT INTO NpcTransformInfo VALUES ('Mob_Slime01', 'Mob_ZeroHpTarget')");
      st.execute("INSERT INTO NpcTransformInfo VALUES ('Mob_Slime01', 'Mob_LowLevelHighHp')");
      st.execute("INSERT INTO NpcTransformInfo VALUES ('Mob_Slime02', 'Mob_Slime03')");
    }

    verifyReverseAndSiblingDowngradeRejected(db, dao);
    verifyMissingMaxHpAndStrengthDowngradeRejected(db, dao);
    verifySelfAndSecondTransformRejected(db, dao);
    verifyTransformSessionRateLimit(db, dao);
  }

  private static void verifyReverseAndSiblingDowngradeRejected(Database db, P12WaveStateDao dao) {
    Session hero = makeOfflineSession(8111, 51011, "GuardDowngradeHero");
    hero.currentStage("Ep01Stage06");
    hero.dungeonRunId("run-guard-downgrade-001");
    spawnAliveMonsterWithHp(hero, 0, 900401, "Named_Shadow01", 6000L, 4200.0);
    StageCombatState combat = hero.stageRoom().combat();

    // 1. Named_Shadow01 -> Boss_Goblin01 反向降级必须被拒绝且血量与持久化状态不变
    byte[] reverseBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Boss_Goblin01")).u8(1).toByteArray();
    Map<String, Object> reverseReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, reverseBody);
    check(
        Boolean.FALSE.equals(reverseReply.get("IsValiationPass"))
            && Boolean.FALSE.equals(reverseReply.get("IsMovePosition"))
            && "".equals(reverseReply.get("NpcId"))
            && Math.abs(combat.monsterMaxHp(900401) - 6000.0) < 0.01
            && Math.abs(combat.monsterHp(900401) - 4200.0) < 0.01
            && StageLobbyStateStore.loadActiveTransform(dao, 8111, hero) == null,
        "0xD509 rejects reverse Named_Shadow01 -> Boss_Goblin01 downgrade without mutating HP");

    // 2. 同 BaseNpcId 弱兄弟 Named_Shadow01 (6000 HP) -> Named_WeakShadow01 (800 HP) 被拒绝
    byte[] weakSiblingBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Named_WeakShadow01")).u8(0).toByteArray();
    Map<String, Object> weakSiblingReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, weakSiblingBody);
    check(
        Boolean.FALSE.equals(weakSiblingReply.get("IsValiationPass"))
            && Math.abs(combat.monsterMaxHp(900401) - 6000.0) < 0.01
            && Math.abs(combat.monsterHp(900401) - 4200.0) < 0.01
            && StageLobbyStateStore.loadActiveTransform(dao, 8111, hero) == null,
        "0xD509 rejects same-BaseNpcId weak sibling Named_Shadow01 -> Named_WeakShadow01");
  }

  private static void verifyMissingMaxHpAndStrengthDowngradeRejected(
      Database db, P12WaveStateDao dao) {
    Session hero = makeOfflineSession(8112, 51012, "GuardStrengthHero");
    hero.currentStage("Ep01Stage06");
    hero.dungeonRunId("run-guard-strength-001");
    spawnAliveMonsterWithHp(hero, 0, 900402, "Mob_Slime01", 1200L, 900.0);
    StageCombatState combat = hero.stageRoom().combat();

    // 3. 目标 MaxHp = 0（缺失静态血量）被拒绝，不得触发下游 1000.0 HP 回退
    byte[] zeroHpBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Mob_ZeroHpTarget")).u8(0).toByteArray();
    Map<String, Object> zeroHpReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, zeroHpBody);
    check(
        Boolean.FALSE.equals(zeroHpReply.get("IsValiationPass"))
            && Math.abs(combat.monsterMaxHp(900402) - 1200.0) < 0.01
            && Math.abs(combat.monsterHp(900402) - 900.0) < 0.01
            && StageLobbyStateStore.loadActiveTransform(dao, 8112, hero) == null,
        "0xD509 rejects target with missing static MaxHp (0) and prevents 1000.0 HP fallback");

    // 4a. 双方均声明正 Level 且目标等级低于源形态等级 -> 拒绝
    byte[] lowLevelBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Mob_LowLevelHighHp")).u8(0).toByteArray();
    Map<String, Object> lowLevelReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, lowLevelBody);
    check(
        Boolean.FALSE.equals(lowLevelReply.get("IsValiationPass"))
            && Math.abs(combat.monsterMaxHp(900402) - 1200.0) < 0.01
            && StageLobbyStateStore.loadActiveTransform(dao, 8112, hero) == null,
        "0xD509 rejects target whose static Level is lower than source static Level");

    // 4b. 目标 MaxHp (3000) 低于当前房间 monsterMaxHp (4500) -> 拒绝
    Session boostedHero = makeOfflineSession(8113, 51013, "GuardLiveHpHero");
    boostedHero.currentStage("Ep01Stage06");
    boostedHero.dungeonRunId("run-guard-livehp-001");
    spawnAliveMonsterWithHp(boostedHero, 0, 900403, "Mob_Slime01", 4500L, 4500.0);
    byte[] slime2Body =
        new PacketWriter().bytes(RoleListBuilder.wstr("Mob_Slime02")).u8(0).toByteArray();
    Map<String, Object> liveHpDowngradeReply =
        dispatchAndDecode(db, boostedHero, P12CombatStageService.OP_TRANSFORM_MONSTER, slime2Body);
    check(
        Boolean.FALSE.equals(liveHpDowngradeReply.get("IsValiationPass"))
            && Math.abs(boostedHero.stageRoom().combat().monsterMaxHp(900403) - 4500.0) < 0.01
            && StageLobbyStateStore.loadActiveTransform(dao, 8113, boostedHero) == null,
        "0xD509 rejects target whose static MaxHp is lower than live monsterMaxHp");
  }

  private static void verifySelfAndSecondTransformRejected(Database db, P12WaveStateDao dao) {
    Session hero = makeOfflineSession(8114, 51014, "GuardSingleMonsterHero");
    hero.currentStage("Ep01Stage06");
    hero.dungeonRunId("run-guard-repeat-001");
    spawnAliveMonsterWithHp(hero, 0, 900404, "Mob_Slime01", 1200L, 600.0);
    StageCombatState combat = hero.stageRoom().combat();

    // 5a. 同形态自变身 Mob_Slime01 -> Mob_Slime01 被拒绝
    byte[] selfBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Mob_Slime01")).u8(0).toByteArray();
    Map<String, Object> selfReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, selfBody);
    check(
        Boolean.FALSE.equals(selfReply.get("IsValiationPass"))
            && Math.abs(combat.monsterHp(900404) - 600.0) < 0.01,
        "0xD509 rejects self-transform Mob_Slime01 -> Mob_Slime01");

    // 首次合法白名单变身 Mob_Slime01 -> Mob_Slime02 成功
    byte[] slime2Body =
        new PacketWriter().bytes(RoleListBuilder.wstr("Mob_Slime02")).u8(0).toByteArray();
    Map<String, Object> firstReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, slime2Body);
    check(
        Boolean.TRUE.equals(firstReply.get("IsValiationPass"))
            && Math.abs(combat.monsterMaxHp(900404) - 3000.0) < 0.01,
        "0xD509 allows first valid whitelisted transform for monster 900404");

    // 5b. 同一只怪物第二次合法变身 Mob_Slime02 -> Mob_Slime03 被单怪上限拒绝
    byte[] slime3Body =
        new PacketWriter().bytes(RoleListBuilder.wstr("Mob_Slime03")).u8(0).toByteArray();
    Map<String, Object> secondReply =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, slime3Body);
    check(
        Boolean.FALSE.equals(secondReply.get("IsValiationPass"))
            && Math.abs(combat.monsterMaxHp(900404) - 3000.0) < 0.01
            && "Mob_Slime02".equals(
                StageLobbyStateStore.resolveCombatTransformNpcId(dao, 8114, hero, 900404)),
        "0xD509 rejects second transform on the same monster after MAX_TRANSFORMS_PER_MONSTER");
  }

  private static void verifyTransformSessionRateLimit(Database db, P12WaveStateDao dao) {
    long baseMillis = 1_800_000_000_000L;
    try {
      StageLobbyStateStore.useClock(Clock.fixed(Instant.ofEpochMilli(baseMillis), ZoneOffset.UTC));
      Session hero = makeOfflineSession(8115, 51015, "GuardRateLimitHero");
      hero.currentStage("Ep01Stage06");
      hero.dungeonRunId("run-guard-ratelimit-001");
      int totalMonsters = StageLobbyStateStore.MAX_TRANSFORMS_PER_WINDOW + 2;
      for (int i = 0; i < totalMonsters; i++) {
        spawnAliveMonsterWithHp(hero, i, 900500 + i, "Mob_Slime01", 1200L, 1200.0);
      }

      byte[] slime2Body =
          new PacketWriter().bytes(RoleListBuilder.wstr("Mob_Slime02")).u8(0).toByteArray();
      for (int i = 0; i < StageLobbyStateStore.MAX_TRANSFORMS_PER_WINDOW; i++) {
        Map<String, Object> okReply =
            dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, slime2Body);
        check(
            Boolean.TRUE.equals(okReply.get("IsValiationPass")),
            "0xD509 accepts request #" + (i + 1) + " within rate limit window");
      }

      // 6. 同一滑窗内超过 MAX_TRANSFORMS_PER_WINDOW 的高频请求被拒绝
      Map<String, Object> rateLimitedReply =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, slime2Body);
      int transformedBeforeWindowReset = 0;
      for (int i = 0; i < totalMonsters; i++) {
        if (Math.abs(hero.stageRoom().combat().monsterMaxHp(900500 + i) - 3000.0) < 0.01) {
          transformedBeforeWindowReset++;
        }
      }
      check(
          Boolean.FALSE.equals(rateLimitedReply.get("IsValiationPass"))
              && transformedBeforeWindowReset == StageLobbyStateStore.MAX_TRANSFORMS_PER_WINDOW,
          "0xD509 rejects high-frequency transform exceeding session sliding window");

      // 推进时钟超出滑窗后恢复放行
      StageLobbyStateStore.useClock(
          Clock.fixed(
              Instant.ofEpochMilli(baseMillis + StageLobbyStateStore.TRANSFORM_RATE_WINDOW_MS + 1L),
              ZoneOffset.UTC));
      Map<String, Object> recoveredReply =
          dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, slime2Body);
      int transformedAfterWindowReset = 0;
      for (int i = 0; i < totalMonsters; i++) {
        if (Math.abs(hero.stageRoom().combat().monsterMaxHp(900500 + i) - 3000.0) < 0.01) {
          transformedAfterWindowReset++;
        }
      }
      check(
          Boolean.TRUE.equals(recoveredReply.get("IsValiationPass"))
              && transformedAfterWindowReset == StageLobbyStateStore.MAX_TRANSFORMS_PER_WINDOW + 1,
          "0xD509 accepts transform again after sliding window elapses");
    } finally {
      StageLobbyStateStore.resetClock();
    }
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
        verifyLiveSessionTransformSpoofBlocked(db, dao);
        verifyTransformGuardsAndRateLimits(db, dao);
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
