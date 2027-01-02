// 【模块职责】基于真实 SQLite 实弹验证 StageEventLimitStore 零击杀放行、高金币吞奖、0 限次反转、跨 06:00 CST 回拨与 32 线程并发结算防线。
// 【上游入口与下游输出】main 驱动 StageEventLimitStore 基线复现与 L086_StageEventHuntingGuard 守卫核验，输出结构化实测日志。
// 【线程模型与不变量】每组用例使用隔离临时 SQLite 数据库并在 finally 中重置时钟与清理临时文件，不触碰真实玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】在 JFZR_RESOURCE_ROOT=resource-minimal 下以 JDK 21 运行本测试类。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L086_StageEventHuntingGuard;
import org.jfzr.redteam.guards.L086_StageEventHuntingGuard.MonotonicPeriodWindow;
import org.jfzr.redteam.guards.L086_StageEventHuntingGuard.StrictClearAuthorization;
import org.jfzr.redteam.guards.L086_StageEventHuntingGuard.StrictClearSnapshot;
import org.jfzr.redteam.guards.L086_StageEventHuntingGuard.StrictHuntingOutcome;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** L086 StageEventLimitStore 零击杀 fail-open、高金币吞奖回滚、0 限次反转、跨 06:00 CST 回拨与 32 线程并发实弹测试。 */
public final class L086_StageEventHuntingRaceTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final int CONCURRENCY_THREADS = 32;
  private static final long HIGH_GOLD = 2_147_483_600L;
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static final Method HANDLE_START_EVENT_STAGE = resolveStageLimitMethod("handleStartEventStage");
  private static final Method HANDLE_NPC_HUNTING_END = resolveStageLimitMethod("handleNpcHuntingEnd");
  private static final Method RESET_HIGH_WATER = resolveResetHighWaterMethod();
  private static int assertions;

  private L086_StageEventHuntingRaceTest() {}

  private static Method resolveStageLimitMethod(String name) {
    try {
      Method m =
          StageEventLimitStore.class.getDeclaredMethod(
              name, P12WaveStateDao.class, int.class, Session.class, Packet.class, Map.class);
      m.setAccessible(true);
      return m;
    } catch (NoSuchMethodException missing) {
      throw new IllegalStateException("missing StageEventLimitStore." + name, missing);
    }
  }

  private static Method resolveResetHighWaterMethod() {
    try {
      Method m = P12EventConfigStore.class.getDeclaredMethod("resetHighWaterForTesting");
      m.setAccessible(true);
      return m;
    } catch (NoSuchMethodException missing) {
      throw new IllegalStateException("missing P12EventConfigStore.resetHighWaterForTesting", missing);
    }
  }

  private static void resetMonotonicHighWater() {
    try {
      RESET_HIGH_WATER.invoke(null);
    } catch (IllegalAccessException | InvocationTargetException failure) {
      throw new IllegalStateException("failed to reset monotonic high water", failure);
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L086_StageEventHuntingRaceTest failed: " + label);
    }
  }

  private static long cstMillis(int year, int month, int day, int hour, int minute, int second) {
    return ZonedDateTime.of(year, month, day, hour, minute, second, 0, CST)
        .toInstant()
        .toEpochMilli();
  }

  private static int[] buildCrc16Table() {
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

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static Packet wrapNativeRequest(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = 0; // sequence byte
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
    return new Packet(opcode, body);
  }

  private static Session makeOnlineSession(
      EmbeddedChannel channel, int characterId, long accountId, String stage) {
    Session session = new Session("l086-" + characterId, channel, Stage.GAME);
    session.accountId(accountId);
    session.account("L086Acct" + accountId);
    session.characterId(characterId);
    session.currentStage(stage);
    return session;
  }

  private static void seedCharacterTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, "
              + "account_id INTEGER NOT NULL, "
              + "level INTEGER NOT NULL DEFAULT 50, "
              + "exp INTEGER NOT NULL DEFAULT 0, "
              + "gold INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
    }
  }

  private static void insertCharacter(
      Database db, int characterId, long accountId, int level, long exp, long gold)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO game_character(id, account_id, level, exp, gold) "
                    + "VALUES (?, ?, ?, ?, ?)")) {
      ps.setInt(1, characterId);
      ps.setLong(2, accountId);
      ps.setInt(3, level);
      ps.setLong(4, exp);
      ps.setLong(5, gold);
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static Map<String, Object> invokeBaselineStart(
      P12WaveStateDao dao, int characterId, Session session, String stageKey) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    byte[] payload = RoleListBuilder.wstr(stageKey);
    Packet pkt =
        session.channel() == null
            ? new Packet(P12CombatStageService.OP_START_EVENT_STAGE, payload)
            : wrapNativeRequest(P12CombatStageService.OP_START_EVENT_STAGE, payload);
    try {
      HANDLE_START_EVENT_STAGE.invoke(null, dao, characterId, session, pkt, overrides);
      return overrides;
    } catch (InvocationTargetException wrapped) {
      throw new IllegalStateException("baseline start failed", wrapped.getCause());
    } catch (IllegalAccessException illegal) {
      throw new IllegalStateException("cannot invoke baseline start", illegal);
    }
  }

  private static Map<String, Object> invokeBaselineEnd(
      P12WaveStateDao dao, int characterId, Session session, int endType) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    byte[] payload = new PacketWriter().u32(endType).toByteArray();
    Packet pkt =
        session.channel() == null
            ? new Packet(P12CombatStageService.OP_NPC_HUNTING_END, payload)
            : wrapNativeRequest(P12CombatStageService.OP_NPC_HUNTING_END, payload);
    try {
      HANDLE_NPC_HUNTING_END.invoke(null, dao, characterId, session, pkt, overrides);
      return overrides;
    } catch (InvocationTargetException wrapped) {
      throw new IllegalStateException("baseline end failed", wrapped.getCause());
    } catch (IllegalAccessException illegal) {
      throw new IllegalStateException("cannot invoke baseline end", illegal);
    }
  }

  /** 用例 1：验证事务外按 Database 缓存的幂等建表在业务回滚后依然稳健存在。 */
  private static void verifyEnsureSchemaOutsideTx(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-schema-cache.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(!L086_StageEventHuntingGuard.isSchemaCached(db), "fresh db not yet in schema cache");
      L086_StageEventHuntingGuard.ensureSchemaOutsideTx(dao);
      check(L086_StageEventHuntingGuard.isSchemaCached(db), "db cached after ensureSchemaOutsideTx");
      // 幂等重复调用
      L086_StageEventHuntingGuard.ensureSchemaOutsideTx(dao);

      // 触发后续写事务业务回滚，验证事务外建表不会被回滚撤销
      boolean rolledBack = false;
      try {
        dao.runAtomic(
            true,
            conn -> {
              throw new BusinessRejectionException("simulated rollback after outside-tx DDL");
            });
      } catch (BusinessRejectionException expected) {
        rolledBack = true;
      }
      check(rolledBack, "simulated rollback thrown");
      long tables =
          queryLong(
              db,
              "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ("
                  + "'g12_account_stage_limit_rule',"
                  + "'g12_account_stage_limit_usage',"
                  + "'g12_npc_hunting_session',"
                  + "'g12_npc_hunting_reward_ledger')");
      check(tables == 4L, "all 4 g12 tables persist outside tx rollback");
      System.out.println("CASE1_SCHEMA_OUTSIDE_TX_PASS cached=true tables=" + tables);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** 用例 2：复现基线零击杀 fail-open，并验证守卫对 hasCombatInstance=false / combatHits=0 / 非 eventLoop 100% 拒绝且不关闭会话。 */
  private static void verifyZeroKillFailOpenAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-zero-kill.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db);
      insertCharacter(db, 1001, 5001L, 50, 0L, 1_000L);
      insertCharacter(db, 1002, 5002L, 50, 0L, 1_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L086_StageEventHuntingGuard.configureStageLimitRuleStrict(
          dao, "Event_HuntVault", 3, 10, true, 1);

      Instant t0 = Instant.parse("2026-12-28T10:00:00Z");
      Instant t1 = t0.plusSeconds(6);
      StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));

      // 基线复现：在线会话在副本内但无战斗实例（hasCombatInstance=false, combatHits=0）直接被放行发奖
      Session attacker = makeOnlineSession(channel, 1001, 5001L, "Event_HuntVault");
      Map<String, Object> startRes = invokeBaselineStart(dao, 1001, attacker, "Event_HuntVault");
      check(Boolean.TRUE.equals(startRes.get("IsValidationPass")), "baseline start succeeds");
      StageEventLimitStore.useClock(Clock.fixed(t1, ZoneOffset.UTC));
      Map<String, Object> baselineEnd = invokeBaselineEnd(dao, 1001, attacker, 0);
      int baselineEndType = ((Number) baselineEnd.getOrDefault("EndType", 1)).intValue();
      long baselineGoldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id = ?", 1001);
      String baselineState =
          queryString(db, "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?", 1001);
      check(baselineEndType == 0, "baseline zero-kill fail-open returns EndType=0");
      check("ENDED".equals(baselineState), "baseline zero-kill closes session as ENDED");
      check(baselineGoldAfter == 6_000L, "baseline zero-kill grants 5000 gold with 0 kills");

      // 守卫验证：开启 char 1002 狩猎会话
      resetMonotonicHighWater();
      MonotonicPeriodWindow w0 =
          L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(t0.toEpochMilli());
      boolean entered =
          dao.runAtomic(
              true,
              conn ->
                  L086_StageEventHuntingGuard.tryConsumeEventEntryStrictInTx(
                      conn, 5002L, 1002, null, "Event_HuntVault", w0));
      check(entered, "guard entry succeeds for char 1002");

      // 2a. hasCombatInstance=false -> 100% 拒绝且会话保持 ACTIVE（不误判为 STATE_ENDED）
      StrictClearSnapshot noCombatSnap =
          new StrictClearSnapshot(
              true, true, "Event_HuntVault", true, false, false, false, false, 0);
      check(
          L086_StageEventHuntingGuard.evaluateStrictOnlineClear(
                  noCombatSnap, "Event_HuntVault", t0.toEpochMilli(), t1.toEpochMilli())
              == StrictClearAuthorization.SOFT_REJECT,
          "guard soft-rejects hasCombatInstance=false");
      StrictHuntingOutcome noCombatOutcome =
          L086_StageEventHuntingGuard.handleNpcHuntingEndStrict(
              dao, 1002, noCombatSnap, 0, Clock.fixed(t1, ZoneOffset.UTC));
      check(!noCombatOutcome.closed() && !noCombatOutcome.rewardGranted(), "noCombat rejected");
      check(
          "ACTIVE"
              .equals(
                  queryString(
                      db, "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?", 1002)),
          "noCombat keeps session ACTIVE (not STATE_ENDED)");
      check(
          queryLong(
                  db, "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?", 1002)
              == 0L,
          "noCombat writes 0 ledger rows");

      // 2b. hasCombatInstance=true 但 combatHits=0 -> 100% 拒绝且会话保持 ACTIVE
      L086_StageEventHuntingGuard.clearSoftRejectsForTesting(1002);
      StrictClearSnapshot zeroHitsSnap =
          new StrictClearSnapshot(
              true, true, "Event_HuntVault", true, true, true, true, true, 0);
      check(
          L086_StageEventHuntingGuard.evaluateStrictOnlineClear(
                  zeroHitsSnap, "Event_HuntVault", t0.toEpochMilli(), t1.toEpochMilli())
              == StrictClearAuthorization.SOFT_REJECT,
          "guard soft-rejects combatHits=0 even when settlementDone=true");
      StrictHuntingOutcome zeroHitsOutcome =
          L086_StageEventHuntingGuard.handleNpcHuntingEndStrict(
              dao, 1002, zeroHitsSnap, 0, Clock.fixed(t1, ZoneOffset.UTC));
      check(!zeroHitsOutcome.closed() && !zeroHitsOutcome.rewardGranted(), "zeroHits rejected");
      check(
          "ACTIVE"
              .equals(
                  queryString(
                      db, "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?", 1002)),
          "zeroHits keeps session ACTIVE");

      // 2c. 非 eventLoop（onOwnerLane=false）-> 100% 拒绝且会话保持 ACTIVE
      L086_StageEventHuntingGuard.clearSoftRejectsForTesting(1002);
      StrictClearSnapshot offLaneSnap =
          new StrictClearSnapshot(
              true, false, "Event_HuntVault", true, true, false, true, true, 5);
      check(
          L086_StageEventHuntingGuard.evaluateStrictOnlineClear(
                  offLaneSnap, "Event_HuntVault", t0.toEpochMilli(), t1.toEpochMilli())
              == StrictClearAuthorization.SOFT_REJECT,
          "guard soft-rejects off-eventLoop missing combat snapshot");
      StrictHuntingOutcome offLaneOutcome =
          L086_StageEventHuntingGuard.handleNpcHuntingEndStrict(
              dao, 1002, offLaneSnap, 0, Clock.fixed(t1, ZoneOffset.UTC));
      check(!offLaneOutcome.closed() && !offLaneOutcome.rewardGranted(), "offLane rejected");
      check(
          "ACTIVE"
              .equals(
                  queryString(
                      db, "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?", 1002)),
          "offLane keeps session ACTIVE");

      // 2d. 正常在 eventLoop 击杀怪物清场 -> 放行并原子到账
      StrictClearSnapshot validSnap =
          new StrictClearSnapshot(
              true, true, "Event_HuntVault", true, true, false, true, true, 7);
      StrictHuntingOutcome validOutcome =
          L086_StageEventHuntingGuard.handleNpcHuntingEndStrict(
              dao, 1002, validSnap, 0, Clock.fixed(t1, ZoneOffset.UTC));
      check(
          validOutcome.closed()
              && validOutcome.endType() == 0
              && validOutcome.rewardGranted()
              && validOutcome.goldGranted(),
          "valid clear succeeds");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id = ?", 1002) == 6_000L,
          "valid clear grants 5000 gold (tier 1)");
      check(
          queryLong(db, "SELECT exp FROM game_character WHERE id = ?", 1002) == 2_000L,
          "valid clear grants 2000 exp (tier 1)");
      check(
          dao.loadProgressionLevel(1002, "npc_hunting_clears", 0) == 1,
          "valid clear increments npc_hunting_clears in tx");
      System.out.println(
          "CASE2_ZERO_KILL_FAILOPEN_AND_GUARD_PASS baseline_failopen_gold="
              + baselineGoldAfter
              + " guard_noCombat=REJECT guard_zeroHits=REJECT guard_offLane=REJECT guard_valid_gold=6000");
    } finally {
      StageEventLimitStore.resetClock();
      channel.finishAndReleaseAll();
      deleteDbFiles(dbPath);
    }
  }

  /** 用例 3：复现高金币（2,147,483,600）基线静默吞奖，并验证守卫整单回滚、台账 0 残留与清理金币后可重试领奖。 */
  private static void verifyHighGoldSwallowRollbackAndRetry(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-high-gold.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db);
      insertCharacter(db, 2001, 6001L, 50, 0L, HIGH_GOLD);
      insertCharacter(db, 2002, 6002L, 50, 0L, HIGH_GOLD);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L086_StageEventHuntingGuard.configureStageLimitRuleStrict(
          dao, "Event_GoldCeiling", 3, 10, true, 1);

      Instant t0 = Instant.parse("2026-12-28T11:00:00Z");
      Instant t1 = t0.plusSeconds(8);
      StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));

      // 基线复现：高金币角色结算时会话被置 ENDED 且写入 5000 金币台账，但角色金币仍为 2,147,483,600（永久吞奖）
      Session baselineSession = makeOnlineSession(channel, 2001, 6001L, "Event_GoldCeiling");
      check(
          Boolean.TRUE.equals(
              invokeBaselineStart(dao, 2001, baselineSession, "Event_GoldCeiling")
                  .get("IsValidationPass")),
          "baseline high-gold start");
      StageEventLimitStore.useClock(Clock.fixed(t1, ZoneOffset.UTC));
      Map<String, Object> baselineEnd = invokeBaselineEnd(dao, 2001, baselineSession, 0);
      long baselineGoldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id = ?", 2001);
      long baselineLedgerGold =
          queryLong(
              db,
              "SELECT COALESCE(SUM(gold_granted), 0) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?",
              2001);
      String baselineState =
          queryString(db, "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?", 2001);
      check(((Number) baselineEnd.get("EndType")).intValue() == 0, "baseline high-gold returns EndType=0");
      check("ENDED".equals(baselineState), "baseline high-gold permanently closes session as ENDED");
      check(baselineLedgerGold == 5_000L, "baseline high-gold writes phantom ledgerGold=5000");
      check(baselineGoldAfter == HIGH_GOLD, "baseline high-gold swallows gold (unchanged at 2147483600)");

      // 守卫验证：高金币角色触发 BusinessRejectionException 整单回滚
      resetMonotonicHighWater();
      MonotonicPeriodWindow w0 =
          L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(t0.toEpochMilli());
      boolean entered =
          dao.runAtomic(
              true,
              conn ->
                  L086_StageEventHuntingGuard.tryConsumeEventEntryStrictInTx(
                      conn, 6002L, 2002, null, "Event_GoldCeiling", w0));
      check(entered, "guard high-gold entry succeeds");

      StrictClearSnapshot validSnap =
          new StrictClearSnapshot(
              true, true, "Event_GoldCeiling", true, true, true, true, true, 9);
      StrictHuntingOutcome rollbackOutcome =
          L086_StageEventHuntingGuard.handleNpcHuntingEndStrict(
              dao, 2002, validSnap, 0, Clock.fixed(t1, ZoneOffset.UTC));
      check(!rollbackOutcome.closed(), "guard rollback does not close session");
      check(!rollbackOutcome.rewardGranted() && !rollbackOutcome.goldGranted(), "guard rollback grants nothing");
      check(
          "ACTIVE"
              .equals(
                  queryString(
                      db, "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?", 2002)),
          "guard rollback keeps session ACTIVE for retry");
      check(
          queryLong(
                  db, "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?", 2002)
              == 0L,
          "guard rollback leaves 0 ledger rows");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id = ?", 2002) == HIGH_GOLD,
          "guard rollback leaves gold unchanged");
      check(
          queryLong(db, "SELECT exp FROM game_character WHERE id = ?", 2002) == 0L,
          "guard rollback also rolls back exp");
      check(
          dao.loadProgressionLevel(2002, "npc_hunting_clears", 0) == 0,
          "guard rollback leaves npc_hunting_clears at 0");

      // 玩家清理金币后重试结算 -> 成功领奖
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement("UPDATE game_character SET gold = 1000000 WHERE id = ?")) {
        ps.setInt(1, 2002);
        ps.executeUpdate();
      }
      Instant t2 = t1.plusSeconds(2);
      StrictHuntingOutcome retryOutcome =
          L086_StageEventHuntingGuard.handleNpcHuntingEndStrict(
              dao, 2002, validSnap, 0, Clock.fixed(t2, ZoneOffset.UTC));
      check(retryOutcome.closed() && retryOutcome.rewardGranted() && retryOutcome.goldGranted(),
          "retry after spending gold succeeds");
      check(
          "ENDED"
              .equals(
                  queryString(
                      db, "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?", 2002)),
          "retry closes session as ENDED");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id = ?", 2002) == 1_005_000L,
          "retry credits 5000 gold");
      check(
          queryLong(db, "SELECT exp FROM game_character WHERE id = ?", 2002) == 2_000L,
          "retry credits 2000 exp");
      check(
          queryLong(
                  db, "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?", 2002)
              == 1L,
          "retry writes exactly 1 ledger row");
      check(
          dao.loadProgressionLevel(2002, "npc_hunting_clears", 0) == 1,
          "retry increments npc_hunting_clears to 1");
      System.out.println(
          "CASE3_HIGH_GOLD_SWALLOW_AND_ROLLBACK_PASS baseline_ledger="
              + baselineLedgerGold
              + " baseline_gold="
              + baselineGoldAfter
              + " guard_rollback_ledger=0 guard_retry_gold=1005000");
    } finally {
      StageEventLimitStore.resetClock();
      channel.finishAndReleaseAll();
      deleteDbFiles(dbPath);
    }
  }

  /** 用例 4：验证 dailyLimit=0 / weeklyLimit=0 禁止入场语义修复（仅负值表示无限制）。 */
  private static void verifyZeroLimitSemantics(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-zero-limit.db");
    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db);
      insertCharacter(db, 3001, 7001L, 50, 0L, 0L);
      insertCharacter(db, 3002, 7002L, 50, 0L, 0L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 纯语义检查
      check(!L086_StageEventHuntingGuard.isQuotaAllowed(0, 0), "limit=0 forbids entry");
      check(L086_StageEventHuntingGuard.isQuotaAllowed(-1, 0), "limit=-1 means unlimited (used=0)");
      check(L086_StageEventHuntingGuard.isQuotaAllowed(-1, 999), "limit=-1 means unlimited (used=999)");
      check(L086_StageEventHuntingGuard.isQuotaAllowed(2, 1), "limit=2 allows used=1");
      check(!L086_StageEventHuntingGuard.isQuotaAllowed(2, 2), "limit=2 blocks used=2");

      // 基线复现：dailyLimit=0 在 StageEventLimitStore 中语义反转为无限制放行
      StageEventLimitStore.configureStageLimitRule(dao, "Event_ZeroDaily", 0, 5, true, 1);
      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-28T12:00:00Z"), ZoneOffset.UTC));
      Session offlineSession = new Session("l086-off-3001", null, Stage.GAME);
      offlineSession.accountId(7001L);
      offlineSession.characterId(3001);
      Map<String, Object> baselineStart =
          invokeBaselineStart(dao, 3001, offlineSession, "Event_ZeroDaily");
      check(
          Boolean.TRUE.equals(baselineStart.get("IsValidationPass")),
          "baseline dailyLimit=0 inverted to unlimited");

      // 守卫验证：dailyLimit=0 与 weeklyLimit=0 均严格拒绝，负值 -1 放行
      L086_StageEventHuntingGuard.configureStageLimitRuleStrict(dao, "Event_ZeroWeekly", 5, 0, true, 1);
      L086_StageEventHuntingGuard.configureStageLimitRuleStrict(dao, "Event_Unlimited", -1, -1, true, 1);
      resetMonotonicHighWater();
      MonotonicPeriodWindow window =
          L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(
              Instant.parse("2026-12-28T12:00:00Z").toEpochMilli());
      boolean zeroDailyAllowed =
          dao.runAtomic(
              true,
              conn ->
                  L086_StageEventHuntingGuard.tryConsumeEventEntryStrictInTx(
                      conn, 7002L, 3002, null, "Event_ZeroDaily", window));
      boolean zeroWeeklyAllowed =
          dao.runAtomic(
              true,
              conn ->
                  L086_StageEventHuntingGuard.tryConsumeEventEntryStrictInTx(
                      conn, 7002L, 3002, null, "Event_ZeroWeekly", window));
      boolean unlimitedAllowed =
          dao.runAtomic(
              true,
              conn ->
                  L086_StageEventHuntingGuard.tryConsumeEventEntryStrictInTx(
                      conn, 7002L, 3002, null, "Event_Unlimited", window));
      check(!zeroDailyAllowed, "guard denies dailyLimit=0");
      check(!zeroWeeklyAllowed, "guard denies weeklyLimit=0");
      check(unlimitedAllowed, "guard allows negative unlimited rule (-1/-1)");
      System.out.println(
          "CASE4_ZERO_LIMIT_SEMANTICS_PASS baseline_zeroDaily=ALLOWED guard_zeroDaily=DENIED guard_zeroWeekly=DENIED guard_negative=ALLOWED");
    } finally {
      StageEventLimitStore.resetClock();
      deleteDbFiles(dbPath);
    }
  }

  /** 用例 5：验证跨 06:00 CST 时钟回拨被 P12EventConfigStore.monotonicNowMillis 钳位，无法刷新日/周配额。 */
  private static void verifyCross0600CstClockRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-cst-rollback.db");
    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db);
      insertCharacter(db, 4001, 8001L, 50, 0L, 0L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L086_StageEventHuntingGuard.configureStageLimitRuleStrict(
          dao, "Event_CstRollback", 1, 5, true, 1);

      resetMonotonicHighWater();
      long before0600 = cstMillis(2026, 12, 29, 5, 59, 59);
      long at0600 = cstMillis(2026, 12, 29, 6, 0, 0);
      long after0600 = cstMillis(2026, 12, 29, 6, 1, 0);

      MonotonicPeriodWindow wBefore =
          L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(before0600);
      check("2026-12-28".equals(wBefore.dayKey()), "05:59:59 CST belongs to 2026-12-28");
      check("2026-12-24".equals(wBefore.weekKey()), "Tuesday 05:59:59 CST belongs to week 2026-12-24");

      MonotonicPeriodWindow wAt = L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(at0600);
      check("2026-12-29".equals(wAt.dayKey()), "06:00:00 CST switches to 2026-12-29");

      // 在 06:01 CST 消耗当日唯一 1 次配额并关闭会话
      MonotonicPeriodWindow wAfter =
          L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(after0600);
      boolean firstEntry =
          dao.runAtomic(
              true,
              conn ->
                  L086_StageEventHuntingGuard.tryConsumeEventEntryStrictInTx(
                      conn, 8001L, 4001, null, "Event_CstRollback", wAfter));
      check(firstEntry, "06:01 CST entry 1/1 succeeds");
      StrictHuntingOutcome aborted =
          L086_StageEventHuntingGuard.handleNpcHuntingEndStrict(
              dao,
              4001,
              null,
              L086_StageEventHuntingGuard.END_TYPE_ABORT,
              Clock.fixed(Instant.ofEpochMilli(after0600 + 1_000L), ZoneOffset.UTC));
      check(aborted.closed() && aborted.endType() == L086_StageEventHuntingGuard.END_TYPE_ABORT,
          "abort closes active session");

      // 将系统时钟回拨至 05:59:00 CST（裸时钟会落回 2026-12-28），单调时钟应保持 2026-12-29 并拒绝再次入场
      long rolledBackMs = cstMillis(2026, 12, 29, 5, 59, 0);
      MonotonicPeriodWindow wRolledBack =
          L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(rolledBackMs);
      check("2026-12-29".equals(wRolledBack.dayKey()), "clock rollback clamped to 2026-12-29");
      check(wRolledBack.monotonicNowMillis() >= after0600, "monotonicNowMillis never decreases");
      boolean rollbackEntry =
          dao.runAtomic(
              true,
              conn ->
                  L086_StageEventHuntingGuard.tryConsumeEventEntryStrictInTx(
                      conn, 8001L, 4001, null, "Event_CstRollback", wRolledBack));
      check(!rollbackEntry, "clock rollback cannot reset daily quota");

      // 周四 06:00 CST 周切边界保持不变
      long thu0600 = cstMillis(2026, 12, 31, 6, 0, 0);
      MonotonicPeriodWindow wThu = L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(thu0600);
      check("2026-12-31".equals(wThu.weekKey()), "Thursday 06:00 CST switches to new week 2026-12-31");
      System.out.println(
          "CASE5_CROSS_0600_CST_ROLLBACK_PASS rolledBackDay="
              + wRolledBack.dayKey()
              + " rollbackEntry=DENIED thuWeek="
              + wThu.weekKey());
    } finally {
      resetMonotonicHighWater();
      deleteDbFiles(dbPath);
    }
  }

  /** 用例 6：32 线程并发齐射狩猎结算，严格仅 1/32 到账且金币/经验/台账/npc_hunting_clears 完全一致。 */
  private static void verify32ThreadConcurrentSettlement(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-32t-race.db");
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db);
      insertCharacter(db, 5001, 9001L, 50, 0L, 10_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      // min_level=20 -> tier = (20+9)/10 = 2 -> exp=4000, gold=10000
      L086_StageEventHuntingGuard.configureStageLimitRuleStrict(
          dao, "Event_Race32", 3, 10, true, 20);

      resetMonotonicHighWater();
      Instant t0 = Instant.parse("2026-12-28T13:00:00Z");
      Instant t1 = t0.plusSeconds(10);
      MonotonicPeriodWindow w0 =
          L086_StageEventHuntingGuard.captureMonotonicPeriodWindow(t0.toEpochMilli());
      boolean entered =
          dao.runAtomic(
              true,
              conn ->
                  L086_StageEventHuntingGuard.tryConsumeEventEntryStrictInTx(
                      conn, 9001L, 5001, null, "Event_Race32", w0));
      check(entered, "32t setup entry succeeds");

      StrictClearSnapshot validSnap =
          new StrictClearSnapshot(
              true, true, "Event_Race32", true, true, true, true, true, 12);
      Clock settleClock = Clock.fixed(t1, ZoneOffset.UTC);

      CountDownLatch ready = new CountDownLatch(CONCURRENCY_THREADS);
      CountDownLatch fire = new CountDownLatch(1);
      AtomicInteger grantedCount = new AtomicInteger();
      AtomicInteger rejectedCount = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>(CONCURRENCY_THREADS);

      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  fire.await();
                  StrictHuntingOutcome outcome =
                      L086_StageEventHuntingGuard.handleNpcHuntingEndStrict(
                          dao, 5001, validSnap, 0, settleClock);
                  if (outcome.closed() && outcome.rewardGranted()) {
                    grantedCount.incrementAndGet();
                  } else {
                    rejectedCount.incrementAndGet();
                  }
                  return null;
                }));
      }
      ready.await();
      fire.countDown();
      for (Future<?> future : futures) {
        future.get();
      }

      long finalGold = queryLong(db, "SELECT gold FROM game_character WHERE id = ?", 5001);
      long finalExp = queryLong(db, "SELECT exp FROM game_character WHERE id = ?", 5001);
      long ledgerRows =
          queryLong(
              db, "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?", 5001);
      int clears = dao.loadProgressionLevel(5001, "npc_hunting_clears", 0);
      String finalState =
          queryString(db, "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?", 5001);

      check(grantedCount.get() == 1, "32t strictly 1/32 granted");
      check(rejectedCount.get() == CONCURRENCY_THREADS - 1, "32t strictly 31/32 rejected");
      check(finalGold == 20_000L, "32t gold credited once (tier2 = +10000)");
      check(finalExp == 4_000L, "32t exp credited once (tier2 = +4000)");
      check(ledgerRows == 1L, "32t ledger has exactly 1 row");
      check(clears == 1, "32t npc_hunting_clears == 1");
      check("ENDED".equals(finalState), "32t session state == ENDED");
      System.out.println(
          "CASE6_32T_CONCURRENT_SETTLE_PASS threads="
              + CONCURRENCY_THREADS
              + " granted="
              + grantedCount.get()
              + " rejected="
              + rejectedCount.get()
              + " finalGold="
              + finalGold
              + " finalExp="
              + finalExp
              + " ledgerRows="
              + ledgerRows
              + " clears="
              + clears);
    } finally {
      pool.shutdownNow();
      resetMonotonicHighWater();
      deleteDbFiles(dbPath);
    }
  }

  private static void deleteDbFiles(Path dbPath) {
    for (String suffix : new String[] {"", "-wal", "-shm"}) {
      try {
        Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
      } catch (Exception ignored) {
        // best-effort temp cleanup
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l086-stage-hunting-race-");
    try {
      verifyEnsureSchemaOutsideTx(tempDir);
      verifyZeroKillFailOpenAndGuard(tempDir);
      verifyHighGoldSwallowRollbackAndRetry(tempDir);
      verifyZeroLimitSemantics(tempDir);
      verifyCross0600CstClockRollback(tempDir);
      verify32ThreadConcurrentSettlement(tempDir);
      System.out.println(
          "{\"l086StageEventHuntingRaceAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try {
        Files.deleteIfExists(tempDir);
      } catch (Exception ignored) {
        // best-effort temp cleanup
      }
    }
  }
}
