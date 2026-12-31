// 【模块职责】定向红队与单元测试：验证 L008 存活态断言门禁、一次性重生令牌、P12 上报守卫、团本/组队代理与通关翻牌拦截。
// 【上游入口与下游输出】使用临时 SQLite、最小 XML 与 EmbeddedChannel 直接驱动 org.jfzr.expansion.l008 全部类。
// 【线程模型与不变量】单 JVM 串行执行 4 组红队拦截与正常流断言，测试前后重置静态指标与注册表并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 4 类绕过阻断率 100% 与正常流零误杀断言完整。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.expansion.l008.L008AliveStateGate;
import org.jfzr.expansion.l008.L008P12ReportGuard;
import org.jfzr.expansion.l008.L008RaidCombatLootProxy;
import org.jfzr.expansion.l008.L008RebirthTokenRegistry;
import org.jfzr.expansion.l008.L008SettlementClaimGuard;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L008DeadStateGateTest {
  private static final String STAGE = "L008GateStage01";
  private static final String BOSS_SECTOR = "Sector02";

  private L008DeadStateGateTest() {}

  public static void main(String[] args) throws Exception {
    L008RebirthTokenRegistry.resetForTests();
    L008P12ReportGuard.resetMetricsForTests();
    L008SettlementClaimGuard.resetMetricsForTests();

    testCase1UnauthorizedRebirthWithin150Blocked();
    testCase2AuthorizedRebirthOneTimeAndTtlAndDeathOrdinal();
    testCase3DeadFloorAndDeadlyGaugeBlockedWhileAliveAndWhitelistAllowed();
    testCase4RaidPartyAndSettlementGuards();

    System.out.println("PASS: L008DeadStateGateTest (all 4 suites verified)");
  }

  private static void testCase1UnauthorizedRebirthWithin150Blocked() {
    L008RebirthTokenRegistry.resetForTests();
    L008P12ReportGuard.resetMetricsForTests();
    Session session = newSession("l008-c1", 1001, 2001, "run-c1", 0.0, 100.0F, 0.0F, 100.0F);
    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      P12CombatReports.clearState(session);
      // 先经由 OP_LOCAL_DEAD 进入真实死亡态并记录死亡锚点 (100, 0, 100)
      boolean localDeadHandled =
          L008P12ReportGuard.handle(
              session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      require(localDeadHandled, "OP_LOCAL_DEAD whitelist must pass through");
      require(P12CombatReports.stateOf(session).dead, "state.dead must be true after OP_LOCAL_DEAD");
      require(!L008AliveStateGate.isSessionAlive(session), "dead session must fail alive gate");

      // 在默认 jfzr.p12.rebirthRequireToken=false 下，距死亡点仅 10.0F (<= 150.0F) 发送无令牌 OP_REBIRTH_POS
      Packet forgedRebirth =
          new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(2001, 110.0F, 0.0F, 100.0F));
      boolean accepted = L008P12ReportGuard.handle(session, forgedRebirth, buffs, null);
      require(!accepted, "unauthorized OP_REBIRTH_POS within 150F must be rejected");
      require(P12CombatReports.stateOf(session).dead, "state.dead must remain true after rejection");
      require(
          Math.abs(session.scenePosition()[0] - 100.0F) < 1e-4F,
          "scenePosition X must not be overwritten by forged OP_REBIRTH_POS");
      require(
          L008P12ReportGuard.unauthorizedRebirthRejectedCount() == 1L,
          "unauthorized rebirth counter must increment to 1");
    } finally {
      P12CombatReports.clearState(session);
      L008RebirthTokenRegistry.clear(session);
    }
  }

  private static void testCase2AuthorizedRebirthOneTimeAndTtlAndDeathOrdinal() {
    L008RebirthTokenRegistry.resetForTests();
    L008P12ReportGuard.resetMetricsForTests();
    AtomicLong fakeNow = new AtomicLong(1_000_000L);
    L008RebirthTokenRegistry.setClockForTests(fakeNow::get);

    Session session = newSession("l008-c2", 1002, 2002, "run-c2", 0.0, 200.0F, 0.0F, 200.0F);
    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      P12CombatReports.clearState(session);
      L008P12ReportGuard.handle(
          session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      require(P12CombatReports.stateOf(session).dead, "session should be dead");

      // 1) 权威复活颁发令牌 -> 首次 OP_REBIRTH_POS 放行并清除 state.dead
      String token = L008RebirthTokenRegistry.issueToken(session);
      require(token != null && !token.isBlank(), "issued token must be non-blank");
      Packet validRebirth =
          new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(2002, 210.0F, 0.0F, 200.0F));
      boolean firstAccepted = L008P12ReportGuard.handle(session, validRebirth, buffs, null);
      require(firstAccepted, "authorized OP_REBIRTH_POS must be accepted");
      require(!P12CombatReports.stateOf(session).dead, "authorized OP_REBIRTH_POS must clear dead");
      require(
          Math.abs(session.scenePosition()[0] - 210.0F) < 1e-4F,
          "authorized OP_REBIRTH_POS must update scenePosition");

      // 2) 紧接着重放同一 OP_REBIRTH_POS -> 必须被拒绝
      Packet replayRebirth =
          new Packet(P12CombatReports.OP_REBIRTH_POS, rebirthPoseBody(2002, 500.0F, 0.0F, 500.0F));
      boolean replayAccepted = L008P12ReportGuard.handle(session, replayRebirth, buffs, null);
      require(!replayAccepted, "replayed OP_REBIRTH_POS must be rejected");
      require(
          Math.abs(session.scenePosition()[0] - 210.0F) < 1e-4F,
          "replayed OP_REBIRTH_POS must not change position");

      // 3) TTL 过期校验：颁发后推进超过 10 秒 -> 必须拒绝
      L008RebirthTokenRegistry.issueToken(session);
      fakeNow.addAndGet(L008RebirthTokenRegistry.DEFAULT_TTL_MS + 1L);
      boolean expiredAccepted = L008P12ReportGuard.handle(session, replayRebirth, buffs, null);
      require(!expiredAccepted, "expired rebirth token must be rejected");

      // 4) 跨死亡序号作废：颁发后再次 OP_LOCAL_DEAD -> 旧令牌失效
      L008RebirthTokenRegistry.issueToken(session);
      session.combatPlayerHp(0.0);
      L008P12ReportGuard.handle(
          session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      boolean staleOrdinalAccepted = L008P12ReportGuard.handle(session, replayRebirth, buffs, null);
      require(!staleOrdinalAccepted, "token from previous deathOrdinal must be invalidated");
    } finally {
      P12CombatReports.clearState(session);
      L008RebirthTokenRegistry.resetForTests();
    }
  }

  private static void testCase3DeadFloorAndDeadlyGaugeBlockedWhileAliveAndWhitelistAllowed() {
    L008RebirthTokenRegistry.resetForTests();
    L008P12ReportGuard.resetMetricsForTests();
    Session session = newSession("l008-c3", 1003, 2003, "run-c3", 0.0, 50.0F, 0.0F, 50.0F);
    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      P12CombatReports.clearState(session);
      L008P12ReportGuard.handle(
          session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);

      Packet addFloor =
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              addFloorBody(2003, 101, "L008_Floor", 10.0F, 0.0F, 20.0F, 30.0F));
      Packet changeFloor =
          new Packet(
              P12CombatReports.OP_CHANGE_FLOOR,
              changeFloorBody(2003, 101, 15.0F, 0.0F, 25.0F));
      Packet deadlyGauge =
          new Packet(P12CombatReports.OP_DEADLY_GAUGE, deadlyGaugeBody(2003, 100, 50));
      Packet renewSector =
          new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]);

      // 死亡态全部阻断（含 OP_RENEW_SECTOR）
      require(!L008P12ReportGuard.handle(session, addFloor, buffs, null), "dead OP_ADD_FLOOR blocked");
      require(!L008P12ReportGuard.handle(session, changeFloor, buffs, null), "dead OP_CHANGE_FLOOR blocked");
      require(!L008P12ReportGuard.handle(session, deadlyGauge, buffs, null), "dead OP_DEADLY_GAUGE blocked");
      require(!L008P12ReportGuard.handle(session, renewSector, buffs, null), "dead OP_RENEW_SECTOR blocked");
      P12CombatReports.ActorReportState state = P12CombatReports.stateOf(session);
      require(state.floorOpCount == 0, "dead floorOpCount must remain 0");
      require(state.deadlyGauge == 0, "dead deadlyGauge must remain 0");
      require(state.sectorRenewals == 0, "dead sectorRenewals must remain 0");
      require(
          L008P12ReportGuard.deadCombatReportRejectedCount() == 4L,
          "dead report rejection counter must be 4");

      // 死亡态白名单透传：OP_STAGE_FAIL 与 OP_DETACH_ALL 必须放行
      require(
          L008P12ReportGuard.handle(
              session, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), buffs, null),
          "dead OP_STAGE_FAIL whitelist must pass through");
      require(state.stageFailed, "OP_STAGE_FAIL must update state.stageFailed");
      require(
          L008P12ReportGuard.handle(
              session,
              new Packet(
                  P12CombatReports.OP_DETACH_ALL,
                  new PacketWriter().u32(2003).u8(1).toByteArray()),
              buffs,
              null),
          "dead OP_DETACH_ALL whitelist must pass through");

      // 恢复存活态后，同一批报文正常递增；OP_DEADLY_GAUGE 须满足服务端权威觉醒槽上限
      session.combatPlayerHp(500.0);
      state.dead = false;
      require(L008AliveStateGate.isSessionAlive(session), "revived session must be alive");
      require(L008P12ReportGuard.handle(session, addFloor, buffs, null), "alive OP_ADD_FLOOR allowed");
      require(L008P12ReportGuard.handle(session, changeFloor, buffs, null), "alive OP_CHANGE_FLOOR allowed");
      Phase8GameplayRouter.chargeServerAwakeningGauge(1003, 100L);
      require(L008P12ReportGuard.handle(session, deadlyGauge, buffs, null), "alive OP_DEADLY_GAUGE allowed");
      require(state.floorOpCount == 2, "alive floorOpCount must increment to 2");
      require(state.deadlyGauge == 50, "alive deadlyGauge must update to 50");

      // 负例：上报 new=200 > serverGauge(50) 被权威校验拒绝，rejectedGaugeSpikes 递增且 deadlyGauge 不变
      long prevSpikes = state.rejectedGaugeSpikes;
      Packet forgedSpike =
          new Packet(P12CombatReports.OP_DEADLY_GAUGE, deadlyGaugeBody(2003, 50, 200));
      L008P12ReportGuard.handle(session, forgedSpike, buffs, null);
      require(
          state.rejectedGaugeSpikes == prevSpikes + 1,
          "forged deadly gauge spike must increment rejectedGaugeSpikes");
      require(state.deadlyGauge == 50, "deadlyGauge must stay 50 after forged spike rejection");

      // 负例：-1.0 满血哨兵伪造 OP_LOCAL_DEAD 必须被拦截，state.dead 与 deathOrdinal 均不变
      Session sentinelSession =
          newSession("l008-c3-sentinel", 1004, 2004, "run-c3-s", -1.0, 10.0F, 0.0F, 10.0F);
      try {
        P12CombatReports.clearState(sentinelSession);
        int ordinalBefore = L008RebirthTokenRegistry.currentDeathOrdinal(sentinelSession);
        long invalidBefore = L008P12ReportGuard.invalidLocalDeadRejectedCount();
        boolean forgedDeadAccepted =
            L008P12ReportGuard.handle(
                sentinelSession, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
        require(!forgedDeadAccepted, "forged OP_LOCAL_DEAD with -1.0 sentinel HP must be rejected");
        require(
            !P12CombatReports.stateOf(sentinelSession).dead,
            "state.dead must stay false for -1.0 sentinel HP");
        require(
            L008RebirthTokenRegistry.currentDeathOrdinal(sentinelSession) == ordinalBefore,
            "deathOrdinal must not advance for -1.0 sentinel HP");
        require(
            L008P12ReportGuard.invalidLocalDeadRejectedCount() == invalidBefore + 1L,
            "invalidLocalDeadRejectedCount must increment for -1.0 sentinel HP");
      } finally {
        P12CombatReports.clearState(sentinelSession);
        L008RebirthTokenRegistry.clear(sentinelSession);
      }
    } finally {
      Phase8GameplayRouter.clearAwakeningState(1003);
      P12CombatReports.clearState(session);
      L008RebirthTokenRegistry.clear(session);
    }
  }

  private static void testCase4RaidPartyAndSettlementGuards() throws Exception {
    verifyRaidDamageProxy();
    verifyPartyDamageAndDropProxy();
    verifySettlementClaimGuard();
  }

  private static void verifyRaidDamageProxy() throws Exception {
    Path dir = Files.createTempDirectory("l008-raid-test-");
    Path dbPath = dir.resolve("raid.db");
    Session deadSession = newSession("l008-r-dead", 5001, 6001, "run-r", 0.0, 0F, 0F, 0F);
    Session aliveSession = newSession("l008-r-alive", 5001, 6001, "run-r", 1000.0, 0F, 0F, 0F);
    Session inactiveMemberSession = newSession("l008-r-inact", 5002, 6002, "run-r", 1000.0, 0F, 0F, 0F);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int raidSerial =
          RaidInstanceService.createRaid(
              dao, 5001, 100L, "Leader", "L008Raid", "RAID_REGION_1", 2);
      require(raidSerial > 0, "raid created");
      require(
          RaidInstanceService.joinRaid(dao, raidSerial, 5002, 101L, "Member2", 1, "2026-W52"),
          "member2 joined raid");
      require(
          RaidInstanceService.startRaid(dao, raidSerial, 5001, "2026-W52"),
          "raid started");
      // 将 5002 的 member_state 置为 0（非活跃/已阵亡状态）
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE raid_member SET member_state=0 WHERE raid_serial=? AND character_id=?")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, 5002);
        require(ps.executeUpdate() == 1, "member 5002 marked member_state=0");
      }

      // 死亡会话记伤被拒，damage_dealt 保持 0
      require(
          !L008RaidCombatLootProxy.recordAliveRaidDamage(dao, raidSerial, deadSession, 5000L),
          "dead session raid damage must return false");
      require(queryRaidDamage(db, raidSerial, 5001) == 0L, "dead session damage_dealt must stay 0");

      // member_state=0 记伤被拒，damage_dealt 保持 0
      require(
          !L008RaidCombatLootProxy.recordAliveRaidDamage(
              dao, raidSerial, inactiveMemberSession, 4000L),
          "member_state=0 raid damage must return false");
      require(
          queryRaidDamage(db, raidSerial, 5002) == 0L,
          "member_state=0 damage_dealt must stay 0");

      // 存活且 member_state=1 正常放行
      require(
          L008RaidCombatLootProxy.recordAliveRaidDamage(dao, raidSerial, aliveSession, 7500L),
          "alive active raid member damage must succeed");
      require(
          queryRaidDamage(db, raidSerial, 5001) == 7500L,
          "alive active raid member damage_dealt must equal 7500");
    } finally {
      P12CombatReports.clearState(deadSession);
      P12CombatReports.clearState(aliveSession);
      P12CombatReports.clearState(inactiveMemberSession);
      deleteRecursively(dir);
    }
  }

  private static void verifyPartyDamageAndDropProxy() {
    PartyDungeonSync sync = new PartyDungeonSync();
    // 队长 7001 阵亡 (hp=0)，队员 7002 存活 (hp=1000)，规则 LEADER_MASTER 或 ROUND_ROBIN
    PartyModels.MemberSnapshot deadLeader =
        new PartyModels.MemberSnapshot(
            7001, 8001, "DeadLeader", 1, 70, 0L, 1000L, 100, 100, "V1", true, false, "", 0, 0, 0);
    PartyModels.MemberSnapshot aliveMember =
        new PartyModels.MemberSnapshot(
            7002, 8002, "AliveMember", 1, 70, 1000L, 1000L, 100, 100, "V1", true, false, "", 0, 0, 0);
    PartyModels.PartySnapshot party =
        new PartyModels.PartySnapshot(
            99, "R99", "L008Party", "REG", 1, STAGE, 1, 4, false, true,
            PartyModels.LootRule.ROUND_ROBIN, 7001, "DeadLeader", false, 0,
            List.of(deadLeader, aliveMember));
    sync.beginRun(party, STAGE, "S1", 1, 0);
    sync.advanceWave(99, 1, Map.of(9001, 5000L));

    Session deadLeaderSession = newSession("l008-p-dead", 7001, 8001, "run-p", 0.0, 0F, 0F, 0F);
    Session aliveMemberSession = newSession("l008-p-alive", 7002, 8002, "run-p", 1000.0, 0F, 0F, 0F);
    Map<Integer, Session> sessions = Map.of(7001, deadLeaderSession, 7002, aliveMemberSession);
    try {
      // 死亡队员打怪返回 null，怪物血量不变
      require(
          L008RaidCombatLootProxy.applyAlivePartyMonsterDamage(
                  sync, 99, 9001, 1200L, deadLeaderSession)
              == null,
          "dead party member damage must return null");
      require(
          sync.snapshot(99).monsters().get(9001).hp() == 5000L,
          "monster HP must remain unchanged after dead member attack");

      // 存活队员打怪正常扣血
      PartyDungeonSync.MonsterHpSnapshot afterHit =
          L008RaidCombatLootProxy.applyAlivePartyMonsterDamage(
              sync, 99, 9001, 1200L, aliveMemberSession);
      require(afterHit != null && afterHit.hp() == 3800L, "alive member damage must reduce HP");

      // 死亡队员作为击杀者分装被拒
      require(
          L008RaidCombatLootProxy.assignAlivePartyDrop(
                  sync, 99, "drop-dead-killer", "ItemA", 1, deadLeaderSession, sessions)
              == null,
          "dead killer drop assignment must return null");

      // 存活队员击杀时，ROUND_ROBIN 首个槽位本应轮到 7001（已死），代理层必须改派给存活的 7002 且不污染 sync.drops
      L008RaidCombatLootProxy.clearPartyDrops(99);
      sync.addListener(L008RaidCombatLootProxy.createRunCleanupListener());
      PartyDungeonSync.DropAssignment assigned =
          L008RaidCombatLootProxy.assignAlivePartyDrop(
              sync, 99, "drop-rr-1", "ItemEpic", 1, aliveMemberSession, sessions);
      require(assigned != null, "alive killer drop must be assigned");
      require(
          assigned.ownerCharId() == 7002,
          "dead member 7001 must not receive drop; expected alive owner 7002, got "
              + assigned.ownerCharId());
      require(
          sync.snapshot(99).drops().isEmpty(),
          "PartyDungeonSync.run.drops must not be polluted with dead owner when dead member exists");
      PartyDungeonSync.DropAssignment resolved =
          L008RaidCombatLootProxy.resolveEffectiveDrop(sync, 99, "drop-rr-1");
      require(
          resolved != null && resolved.ownerCharId() == 7002,
          "resolveEffectiveDrop must return authoritative alive owner 7002");
      require(
          L008RaidCombatLootProxy.canClaimDrop(sync, 99, "drop-rr-1", aliveMemberSession),
          "alive owner 7002 must pass canClaimDrop");
      require(
          !L008RaidCombatLootProxy.canClaimDrop(sync, 99, "drop-rr-1", deadLeaderSession),
          "dead member 7001 must be rejected by canClaimDrop");
      // 幂等重复调用返回同一归属
      PartyDungeonSync.DropAssignment idempotent =
          L008RaidCombatLootProxy.assignAlivePartyDrop(
              sync, 99, "drop-rr-1", "ItemEpic", 1, aliveMemberSession, sessions);
      require(
          idempotent != null && idempotent.ownerCharId() == 7002,
          "idempotent assignAlivePartyDrop must return same assignment");
      // 清理后归属表清空
      L008RaidCombatLootProxy.clearPartyDrops(99);
      require(
          L008RaidCombatLootProxy.resolveEffectiveDrop(sync, 99, "drop-rr-1") == null,
          "clearPartyDrops must remove authoritative drop entry");
    } finally {
      L008RaidCombatLootProxy.clearPartyDrops(99);
      P12CombatReports.clearState(deadLeaderSession);
      P12CombatReports.clearState(aliveMemberSession);
    }
  }

  private static void verifySettlementClaimGuard() throws Exception {
    Path root = Files.createTempDirectory("l008-settlement-test-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("settlement.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 150, 0);
    GameContext ctx = null;
    Database db = null;
    Session session = null;
    try {
      writeMinimalResources(resources);
      db = new Database(dbPath.toString(), solo);
      seedSettlementDb(db);
      ServerConfig config =
          new ServerConfig(
              "127.0.0.1", 23333, 23332, 23331,
              dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
              "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
              false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);

      StageSettlementSync sync = new StageSettlementSync(ctx);
      StageSettlementDao dao = new StageSettlementDao(db);
      session = createBossClearedSession(ctx, channel);
      session.dungeonRunId("run-l008-settle");
      sync.open(session);
      drainOpcodes(channel);

      // 死亡态调用 L008SettlementClaimGuard.claim -> 被拒、下发 3695 提示、不发放翻牌奖励
      session.combatPlayerHp(0.0);
      byte[] card0Payload = new PacketWriter().u32(0).toByteArray();
      boolean deadClaim = L008SettlementClaimGuard.claim(ctx, sync, session, card0Payload);
      require(!deadClaim, "dead settlement claim must be rejected");
      List<Integer> deadOpcodes = drainOpcodes(channel);
      require(
          deadOpcodes.contains(L008SettlementClaimGuard.NOTICE_OPCODE),
          "dead settlement claim must send 3695 notice packet");
      require(
          dao.find(1L, "run-l008-settle").chosenIndex() == null,
          "dead settlement claim must not commit reward");

      // 存活态调用 L008SettlementClaimGuard.claim -> 正常翻牌领奖
      session.combatPlayerHp(1000.0);
      P12CombatReports.stateOf(session).dead = false;
      boolean aliveClaim = L008SettlementClaimGuard.claim(ctx, sync, session, card0Payload);
      require(aliveClaim, "alive settlement claim must be accepted");
      require(
          Integer.valueOf(0).equals(dao.find(1L, "run-l008-settle").chosenIndex()),
          "alive settlement claim must commit card 0");
    } finally {
      if (session != null) {
        P12CombatReports.clearState(session);
      }
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static Session newSession(
      String id, int charId, int playerSerial, String runId, double hp, float x, float y, float z) {
    Session session = new Session(id, null, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(playerSerial);
    session.dungeonRunId(runId);
    session.combatPlayerHp(hp);
    session.scenePosition(new float[] {x, y, z});
    return session;
  }

  private static byte[] rebirthPoseBody(int serial, float px, float py, float pz) {
    return new PacketWriter()
        .u32(serial)
        .u32(Float.floatToRawIntBits(px))
        .u32(Float.floatToRawIntBits(py))
        .u32(Float.floatToRawIntBits(pz))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(1.0F))
        .toByteArray();
  }

  private static byte[] addFloorBody(
      int creator, int serial, String infoId, float px, float py, float pz, float durationSec) {
    PacketWriter w = new PacketWriter();
    w.u32(0).u32(creator).u32(serial).u32(0);
    w.bytes(RoleListBuilder.wstr(infoId));
    w.u32(0).u32(0).u32(0);
    w.bytes(new byte[24]);
    w.u32(Float.floatToRawIntBits(px))
        .u32(Float.floatToRawIntBits(py))
        .u32(Float.floatToRawIntBits(pz));
    w.u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(1.0F));
    w.bytes(new byte[13]);
    w.u32(Float.floatToRawIntBits(durationSec));
    return w.toByteArray();
  }

  private static byte[] changeFloorBody(int creator, int serial, float px, float py, float pz) {
    return new PacketWriter()
        .u32(0)
        .u32(creator)
        .u32(serial)
        .u32(Float.floatToRawIntBits(px))
        .u32(Float.floatToRawIntBits(py))
        .u32(Float.floatToRawIntBits(pz))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(1.0F))
        .toByteArray();
  }

  private static byte[] deadlyGaugeBody(int serial, int oldGauge, int newGauge) {
    return new PacketWriter().u32(serial).u32(oldGauge).u32(newGauge).toByteArray();
  }

  private static long queryRaidDamage(Database db, int raidSerial, int charId) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT damage_dealt FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static Session createBossClearedSession(GameContext ctx, EmbeddedChannel channel) {
    Session session = new Session("l008-settle", channel, Stage.GAME);
    session.account("l008User");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(3001);
    var role = ctx.characters().findById(1L);
    require(role != null, "seeded character missing");
    session.selectCharacter(role);
    session.villageEntry(false);
    session.currentStage(STAGE);
    session.combatSector(BOSS_SECTOR);
    session.combatBossSector(true);
    session.dungeonDifficulty(1);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 5000L);
    markBossSettlementDone(session.stageRoom().combat(), channel);
    return session;
  }

  private static void markBossSettlementDone(StageCombatState combat, EmbeddedChannel channel) {
    channel.eventLoop().execute(() -> {
      try {
        combat.setBossSerial(9901);
        Field f = StageCombatState.class.getDeclaredField("settlement");
        f.setAccessible(true);
        Object settlement = f.get(combat);
        var markDead = settlement.getClass().getDeclaredMethod("markDead", int.class);
        markDead.setAccessible(true);
        markDead.invoke(settlement, 9901);
        var publish = settlement.getClass().getDeclaredMethod("publish");
        publish.setAccessible(true);
        publish.invoke(settlement);
      } catch (Exception ex) {
        throw new AssertionError("Unable to mark settlement done", ex);
      }
    });
    channel.runPendingTasks();
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          for (int offset = 0; offset + 6 <= bytes.length; ) {
            int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
            if (length < 6 || length > bytes.length - offset) {
              break;
            }
            opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
            offset += length;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static void writeMinimalResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("DailyTodo"));
    Files.createDirectories(resources.resolve("Common/Script/Formula"));
    Files.writeString(
        resources.resolve("Common/Script/Formula/ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 10 + avgMultikill * 5 end\n");
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
  }

  private static void seedSettlementDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      StageSettlementMigration.createSettlementTables(s);
      for (String sql : List.of(
          "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_daily_date TEXT",
          "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN daily_time TEXT",
          "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)",
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, RecommandLevel TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT, StageClearRewardRule_VipAdditionalRewardId TEXT, LinkedStageId TEXT, QuickServiceNpcPosition TEXT)",
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT, OverrideQuickServiceNpcPosition TEXT)",
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))",
          "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
          "CREATE TABLE IF NOT EXISTS p4_daily_mission(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner, mission, period))",
          "CREATE TABLE IF NOT EXISTS p4_daily_counter(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, target TEXT NOT NULL, count INTEGER NOT NULL, PRIMARY KEY(owner, mission, period, target))",
          "CREATE TABLE IF NOT EXISTS p4_daily_evidence(owner INTEGER NOT NULL, event_id TEXT NOT NULL, PRIMARY KEY(owner, event_id))",
          "CREATE TABLE IF NOT EXISTS StageRewardGoldElement(row_id INTEGER PRIMARY KEY, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL CHECK(skill_points>=0), updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
          "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)")) {
        s.execute(sql);
      }
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('stage_license.level_unlock','false'),('progression.max_level','150'),('progression.experience_multiplier','1')");
      s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(10,1000),(11,2000)");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test'),('MASTER',3,'test')");
      s.execute("INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'" + STAGE + "','STAGE','Sector01','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','RuleL008','(8,12)','','','(18,0,0)')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector02','(20,0,0)','/Test/S2','true','')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + STAGE + "','NORMAL')");
      String goldRuleXml =
          "<Reward><RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
              + "<Gold><Probability value=\"1\"/><AmountRange value=\"(25,25)\"/></Gold>"
              + "<Equipable><Probability value=\"0\"/></Equipable><DropInfos/></RandomDropInfo></Reward>";
      for (String rank : List.of("SS", "S", "A", "B", "C", "D")) {
        s.execute("INSERT OR IGNORE INTO stage_settlement_rule VALUES('RuleL008','NORMAL','"
            + rank + "','" + goldRuleXml + "','test')");
      }
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
      s.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL',2,'SHARED')");
      s.execute("INSERT OR IGNORE INTO ItemInfo VALUES(1,'" + org.jfzr.balance.EnhanceService.MATERIAL + "','MATERIAL',999,0,'COMMON',0.0)");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'l008User','x',0,0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroL008',1,10,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + STAGE + "','NORMAL',1,0,'TEST')");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
