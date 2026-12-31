// 【模块职责】端到端验证 L008RaidFacade 四处跨模块互锁消除与 -Djfzr.l008.enabled=false 瞬时回退能力。
// 【上游入口与下游输出】在独立临时 SQLite 库上验证双轨防黑踢人、翻牌双门禁、四监听器复合链与团本复活重生令牌闭环。
// 【线程模型与不变量】单 JVM 串行执行，测试前后清理静态监听链、会话映射、令牌表与系统属性，零副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L008RaidFacade 任一门面契约后必须同步扩展本测试。
package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008KickWireAdapter;
import org.jfzr.expansion.l008.L008P12ReportGuard;
import org.jfzr.expansion.l008.L008RaidContributionLedger;
import org.jfzr.expansion.l008.L008RaidFacade;
import org.jfzr.expansion.l008.L008RaidGuardStore;
import org.jfzr.expansion.l008.L008RaidReviveCoordinator;
import org.jfzr.expansion.l008.L008RaidS2cBroadcaster;
import org.jfzr.expansion.l008.L008RebirthTokenRegistry;
import org.jfzr.expansion.l008.L008SettlementClaimGuard;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidEventListener;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L008RaidFacadeWiringTest {
  private L008RaidFacadeWiringTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l008-facade-wiring-");
    Path dbPath = dir.resolve("facade.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = L008RaidFacade.resolveDao(db);
      seedCharacters(db);
      testInterlock1AntiKickBeforeDualTrackWire(dao);
      testInterlock2SettlementDualGateChain(dao);
      testInterlock3CompositeEventListenerChain(db, dao);
      testInterlock4ReviveAndRebirthTokenClosedLoop(db, dao);
      testGlobalKillSwitchRollback(dao);
    } finally {
      L008RaidFacade.uninstallEventListeners();
      L008RaidS2cBroadcaster.clearSessions();
      L008RebirthTokenRegistry.resetForTests();
      System.clearProperty(L008RaidFacade.ENABLED_PROP);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L008RaidFacadeWiringTest (all 5 suites passed)");
  }

  private static void testInterlock1AntiKickBeforeDualTrackWire(P12WaveStateDao dao) throws Exception {
    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(P12WaveRouter::isRedlineOpcode);
    L008RaidFacade.registerRoutes(builder);
    var dispatcher = builder.freeze(
        P12BinaryWireCodec::supportsC2s, op -> false, op -> false,
        new UnifiedOpcodeDispatcher.Target<>("bin", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
        new UnifiedOpcodeDispatcher.Target<>("unreg", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));
    for (int op : new int[] {0x7227, 0x7CF9, 0x4701, 0x97F0, 0x723E}) {
      var t = dispatcher.resolve(op, false, false);
      check(t != null && "l008.raid.kick".equals(t.name()),
          "facade registered kick opcode 0x" + Integer.toHexString(op));
    }
    var simpleT = dispatcher.resolve(0xF20B, false, false);
    check(simpleT != null && "l008.raid.simpleInfo".equals(simpleT.name()),
        "facade registered 0xF20B");
    var delayT = dispatcher.resolve(0x555D, false, false);
    check(delayT != null && "l008.raid.autoJoinDelay".equals(delayT.name()),
        "facade registered 0x555D");

    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-25T12:00:00Z"));
    long now = System.currentTimeMillis();
    int raid = RaidInstanceService.createRaid(dao, 7001, 7001L, "Lead7001", "Interlock1", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raid, 7002, 7002L, "Mate7002", 2, wk), "7002 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 7003, 7003L, "Mate7003", 3, wk), "7003 joined");
    check(RaidInstanceService.startRaid(dao, raid, 7001, wk), "interlock1 raid started");

    Session s1 = mockSession(7001, "Lead7001", "run-i1");
    Session s2 = mockSession(7002, "Mate7002", "run-i1");
    Session s3 = mockSession(7003, "Mate7003", "run-i1");
    L008RaidS2cBroadcaster.clearSessions();
    L008RaidS2cBroadcaster.registerSession(s1);
    L008RaidS2cBroadcaster.registerSession(s2);
    L008RaidS2cBroadcaster.registerSession(s3);

    // Boss low HP (20%) -> 0x7227 kick MUST be blocked by L008AntiKickPolicyEngine before L008KickWireAdapter
    L008RaidGuardStore.updateBossHpRatio(dao, raid, 2_000, now);
    List<Packet> blockedReplies = new ArrayList<>();
    Packet kickReply = L008RaidFacade.dispatchKick(
        dao, s1, new Packet(0x7227, u64Bytes(7002L)), blockedReplies::add, now);
    check(kickReply != null && kickReply.opcode() == L008KickWireAdapter.S2C_STD_KICK_MEMBER,
        "blocked 0x7227 returns S2C_STD_KICK_MEMBER");
    check(new PacketReader(kickReply.body()).u32() == RaidInstanceService.COND_INVALID_STATE,
        "blocked 0x7227 returns COND_INVALID_STATE");
    check(blockedReplies.stream().anyMatch(p -> p.opcode() == 0xCD99),
        "blocked 0x7227 emits 0xCD99 anti-kick notice");
    check(!hasActiveKickVote(dao, raid), "no kick vote created when anti-kick hard locked");

    // 2-player raid -> instant kick blocked even with full Boss HP
    int duoRaid = RaidInstanceService.createRaid(dao, 7011, 7011L, "Duo1", "DuoRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, duoRaid, 7012, 7012L, "Duo2", 2, wk), "duo2 joined");
    check(RaidInstanceService.startRaid(dao, duoRaid, 7011, wk), "duo raid started");
    L008RaidGuardStore.updateBossHpRatio(dao, duoRaid, 8_000, now);
    Session sDuo1 = mockSession(7011, "Duo1", "run-duo");
    Packet duoBlocked = L008RaidFacade.dispatchKick(
        dao, sDuo1, new Packet(0x7227, u64Bytes(7012L)), null, now);
    check(duoBlocked != null
        && new PacketReader(duoBlocked.body()).u32() == RaidInstanceService.COND_INVALID_STATE,
        "2-player instant kick blocked through facade");

    // Healthy 3-player raid (Boss HP 80%) -> policy allows -> KickWireAdapter executes vote + 12B answer
    int okRaid = RaidInstanceService.createRaid(dao, 7021, 7021L, "Ok1", "OkRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, okRaid, 7022, 7022L, "Ok2", 2, wk), "ok2 joined");
    check(RaidInstanceService.joinRaid(dao, okRaid, 7023, 7023L, "Ok3", 3, wk), "ok3 joined");
    check(RaidInstanceService.startRaid(dao, okRaid, 7021, wk), "ok raid started");
    L008RaidGuardStore.updateBossHpRatio(dao, okRaid, 8_000, now);
    Session sOk1 = mockSession(7021, "Ok1", "run-ok");
    Session sOk3 = mockSession(7023, "Ok3", "run-ok");
    L008RaidS2cBroadcaster.registerSession(sOk1);
    L008RaidS2cBroadcaster.registerSession(sOk3);

    Packet startOk = L008RaidFacade.dispatchKick(
        dao, sOk1, new Packet(0x7227, u64Bytes(7022L)), null, now);
    check(startOk != null && new PacketReader(startOk.body()).u32() == 0L,
        "healthy 3-player kick vote started");
    byte[] approve12B = new PacketWriter().u64(7022L).u32(1).toByteArray();
    Packet ansOk = L008RaidFacade.dispatchKick(
        dao, sOk3, new Packet(0x7CF9, approve12B), null, now);
    check(ansOk != null && new PacketReader(ansOk.body()).u32() == 0L,
        "12-byte 0x7CF9 approve executed kick via facade");
    check(!isRaidMember(dao, okRaid, 7022), "7022 kicked after majority 12-byte vote");

    closeChannels(s1, s2, s3, sDuo1, sOk1, sOk3);
  }

  private static void testInterlock2SettlementDualGateChain(P12WaveStateDao dao) throws Exception {
    L008SettlementClaimGuard.resetMetricsForTests();
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-25T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 7101, 7101L, "Dps7101", "Interlock2", "SKY_RAID", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 7102, 7102L, "Leech7102", 2, wk), "leech joined");
    check(RaidInstanceService.startRaid(dao, raid, 7101, wk), "interlock2 raid started");
    check(L008RaidContributionLedger.recordDamage(dao, raid, 7101, 10_000_000L), "dps damage");
    check(L008RaidContributionLedger.recordDamage(dao, raid, 7102, 1L), "leech 1 damage");

    Session dpsSession = mockSession(7101, "Dps7101", "run-i2");
    Session leechSession = mockSession(7102, "Leech7102", "run-i2");

    // Dead contributor -> blocked by alive gate (step 1)
    dpsSession.combatPlayerHp(0.0);
    check(!L008RaidFacade.guardStageSettlementClaim(null, dao, null, dpsSession, new byte[0], raid),
        "dead contributor blocked at alive gate");
    check(L008SettlementClaimGuard.deadClaimRejectedCount() == 1L,
        "deadClaimRejectedCount incremented to 1");

    // Alive 1-damage leecher -> passes alive gate, blocked at contribution gate (step 2)
    leechSession.combatPlayerHp(1000.0);
    check(!L008RaidFacade.guardStageSettlementClaim(null, dao, null, leechSession, new byte[0], raid),
        "alive 1-damage leecher blocked at contribution gate");
    check(!L008RaidFacade.guardStageSettlementOpen(null, dao, null, leechSession, raid),
        "alive 1-damage leecher blocked on settlement open");
    check(L008SettlementClaimGuard.deadClaimRejectedCount() == 1L,
        "leecher rejection did not miscount as dead claim");

    // Alive qualified contributor -> passes both gates
    dpsSession.combatPlayerHp(1000.0);
    check(L008RaidFacade.guardStageSettlementOpen(null, dao, null, dpsSession, raid),
        "alive contributor allowed on settlement open");
    check(L008RaidFacade.guardStageSettlementClaim(null, dao, null, dpsSession, new byte[0], raid),
        "alive contributor allowed on settlement claim");

    closeChannels(dpsSession, leechSession);
  }

  private static void testInterlock3CompositeEventListenerChain(Database db, P12WaveStateDao dao)
      throws Exception {
    L008RaidFacade.uninstallEventListeners();
    L008RaidS2cBroadcaster.clearSessions();
    AtomicInteger baselineStartedHits = new AtomicInteger(0);
    RaidEventListener baseline = event -> {
      if (event.type() == RaidInstanceService.RaidEventType.STARTED) {
        baselineStartedHits.incrementAndGet();
      }
    };
    RaidInstanceService.setEventListener(baseline);

    // Idempotent double install must not duplicate baseline invocation
    L008RaidFacade.installEventListeners(db);
    L008RaidFacade.installEventListeners(db);

    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-25T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 7201, 7201L, "Lead7201", "Interlock3", "SKY_RAID", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 7202, 7202L, "Mate7202", 2, wk), "7202 joined");
    Session s1 = mockSession(7201, "Lead7201", "run-i3");
    Session s2 = mockSession(7202, "Mate7202", "run-i3");
    L008RaidS2cBroadcaster.registerSession(s1);
    L008RaidS2cBroadcaster.registerSession(s2);

    check(RaidInstanceService.startRaid(dao, raid, 7201, wk), "interlock3 raid started");
    check(baselineStartedHits.get() == 1, "baseline listener invoked exactly once on STARTED");

    // Revive coordinator initialized phase 1 quota on STARTED
    var reviveCoord = L008RaidReviveCoordinator.forDatabase(db);
    var phase1Quota = reviveCoord.store().readQuotaSnapshot(raid, 1);
    check(phase1Quota != null && phase1Quota.raidLimit() > 0,
        "revive quota initialized on STARTED via composite chain");

    // Stage advance -> triggers broadcaster (0x3105 + 0x0432) AND revive coordinator (phase 2 quota)
    check(RaidInstanceService.completeCurrentStage(dao, raid, "STAGE_1", 50) != null, "stage 1 done");
    List<Packet> advPkts = drainPackets((EmbeddedChannel) s2.channel());
    check(hasOpcode(advPkts, 0x3105) && hasOpcode(advPkts, 0x0432),
        "broadcaster delivered 0x3105 + 0x0432 on STAGE_ADVANCED");
    check(reviveCoord.store().readQuotaSnapshot(raid, 2) != null,
        "revive quota initialized for phase 2 on STAGE_ADVANCED");

    // Mark member delayed + create stale vote, then fail raid -> both vote coordinator & delay reconciler fire
    check(RaidInstanceService.markMemberDelayed(dao, raid, 7202, System.currentTimeMillis()),
        "7202 marked delayed");
    insertDummyKickVote(dao, raid, 7201, 7202);
    check(RaidInstanceService.failRaid(dao, raid), "raid failed");
    check(!hasActiveKickVote(dao, raid), "vote coordinator cleared kick vote on FAILED");
    check(!isMemberDelayed(dao, raid, 7202), "delay reconciler cleared is_delayed on FAILED");

    // Uninstall restores baseline listener
    L008RaidFacade.uninstallEventListeners();
    check(RaidInstanceService.eventListener() == baseline,
        "uninstallEventListeners restored baseline listener");
    closeChannels(s1, s2);
  }

  private static void testInterlock4ReviveAndRebirthTokenClosedLoop(Database db, P12WaveStateDao dao)
      throws Exception {
    L008RebirthTokenRegistry.resetForTests();
    L008P12ReportGuard.resetMetricsForTests();

    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-25T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 7301, 7301L, "Rev7301", "Interlock4", "SKY_RAID", 2);
    check(RaidInstanceService.startRaid(dao, raid, 7301, wk), "interlock4 raid started");

    L008RaidReviveCoordinator coordinator = L008RaidReviveCoordinator.forDatabase(db);
    coordinator.initializeRaidPhase(raid, 1, 8, 4);

    Session session = mockSession(7301, "Rev7301", "run-i4");
    session.playerSerial(9301);
    session.combatPlayerHp(0.0);
    session.scenePosition(new float[] {100.0F, 0.0F, 100.0F});
    Packet rebirthPos = new Packet(
        P12CombatReports.OP_REBIRTH_POS,
        new PacketWriter()
            .u32(9301)
            .u32(Float.floatToRawIntBits(110.0F))
            .u32(Float.floatToRawIntBits(0.0F))
            .u32(Float.floatToRawIntBits(110.0F))
            .toByteArray());

    try (BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      P12CombatReports.clearState(session);
      L008P12ReportGuard.handle(
          session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);

      // Without raid revive -> OP_REBIRTH_POS must be rejected
      check(!L008P12ReportGuard.handle(session, rebirthPos, buffs, null),
          "unauthorized OP_REBIRTH_POS blocked before revive");

      // Execute raid revive -> must issue one-time rebirth token in L008RebirthTokenRegistry
      var decision = coordinator.tryClaimRevive(
          raid, 1, 7301, "Rev7301", "run-i4", 1L, false, session);
      check(decision.succeeded(), "raid revive succeeded");

      // First OP_REBIRTH_POS after raid revive -> allowed!
      check(L008P12ReportGuard.handle(session, rebirthPos, buffs, null),
          "authorized OP_REBIRTH_POS allowed after raid revive");

      // Replay OP_REBIRTH_POS -> blocked!
      check(!L008P12ReportGuard.handle(session, rebirthPos, buffs, null),
          "replayed OP_REBIRTH_POS blocked");
    } finally {
      P12CombatReports.clearState(session);
      closeChannels(session);
    }
  }

  private static void testGlobalKillSwitchRollback(P12WaveStateDao dao) {
    Session deadSession = mockSession(7401, "Off7401", "run-off");
    deadSession.combatPlayerHp(0.0);
    try {
      System.setProperty(L008RaidFacade.ENABLED_PROP, "false");
      check(!L008RaidFacade.isEnabled(), "facade disabled when jfzr.l008.enabled=false");
      check(L008RaidFacade.guardStageSettlementClaim(null, dao, null, deadSession, new byte[0], 1),
          "disabled facade bypasses settlement claim guard");
      check(L008RaidFacade.guardStageSettlementOpen(null, dao, null, deadSession, 1),
          "disabled facade bypasses settlement open guard");
      Map<String, Object> overrides = new LinkedHashMap<>();
      check(!L008RaidFacade.beforeRaidPacket(
          dao, 7401, deadSession, new Packet(RaidInstanceService.OP_REMOVE_TIMEOUT, new byte[0]), overrides),
          "disabled facade beforeRaidPacket returns false for baseline fallback");
    } finally {
      System.clearProperty(L008RaidFacade.ENABLED_PROP);
      closeChannels(deadSession);
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, "
              + "account TEXT NOT NULL DEFAULT '', "
              + "name TEXT NOT NULL DEFAULT '', "
              + "class_type INTEGER NOT NULL DEFAULT 1, "
              + "level INTEGER NOT NULL DEFAULT 70, "
              + "gold INTEGER NOT NULL DEFAULT 0, "
              + "cash INTEGER NOT NULL DEFAULT 0, "
              + "revive_stone INTEGER NOT NULL DEFAULT 5, "
              + "revive_stone_daily INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS solo_revive_history ("
              + "character_id INTEGER NOT NULL, "
              + "run_id TEXT NOT NULL, "
              + "death_ordinal INTEGER NOT NULL, "
              + "source TEXT NOT NULL, "
              + "PRIMARY KEY (character_id, run_id, death_ordinal))");
      for (int id : new int[] {7001, 7002, 7003, 7011, 7012, 7021, 7022, 7023, 7101, 7102, 7201, 7202, 7301}) {
        st.executeUpdate(
            "INSERT OR IGNORE INTO game_character(id, account, name, class_type, level, gold, cash, revive_stone) "
                + "VALUES(" + id + ", 'acc_" + id + "', 'Char" + id + "', 1, 70, 0, 0, 5)");
      }
    }
  }

  private static Session mockSession(int charId, String name, String runId) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l008-facade-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(charId);
    s.account(name);
    s.dungeonRunId(runId);
    s.combatPlayerHp(1000.0);
    return s;
  }

  private static void closeChannels(Session... sessions) {
    for (Session s : sessions) {
      if (s != null && s.channel() instanceof EmbeddedChannel ch) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[Math.max(0, len - FrameCodec.HEADER_LEN)];
            if (body.length > 0) {
              System.arraycopy(raw, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
            }
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    return packets.stream().anyMatch(p -> p.opcode() == opcode);
  }

  private static byte[] u64Bytes(long v) {
    return new PacketWriter().u64(v).toByteArray();
  }

  private static boolean hasActiveKickVote(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open()) {
      try (PreparedStatement check = conn.prepareStatement(
          "SELECT 1 FROM sqlite_master WHERE type='table' AND name='raid_kick_vote'")) {
        try (ResultSet rs = check.executeQuery()) {
          if (!rs.next()) {
            return false;
          }
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT 1 FROM raid_kick_vote WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
  }

  private static void insertDummyKickVote(
      P12WaveStateDao dao, int raidSerial, int initiatorId, int targetId) {
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS raid_kick_vote ("
                + "raid_serial INTEGER PRIMARY KEY, initiator_id INTEGER NOT NULL, "
                + "target_id INTEGER NOT NULL, yes_voters TEXT NOT NULL, no_voters TEXT NOT NULL, "
                + "started_at INTEGER NOT NULL, expires_at INTEGER NOT NULL)");
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO raid_kick_vote VALUES(?,?,?,?,?,?,?)")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, initiatorId);
        ps.setInt(3, targetId);
        ps.setString(4, String.valueOf(initiatorId));
        ps.setString(5, "");
        ps.setLong(6, now);
        ps.setLong(7, now + 60_000L);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static boolean isRaidMember(P12WaveStateDao dao, int raidSerial, int charId)
      throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isMemberDelayed(P12WaveStateDao dao, int raidSerial, int charId)
      throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT is_delayed FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
