/* 【模块职责】端到端回归防流失特殊限时竞速 0x15A9/0xE2DB 状态机、发奖入包、06:00 CST 去重与回滚。
 * 【上游入口与下游输出】main 在隔离临时库驱动 P12WaveRouter 与 P12PreventLeavingTimeAttackService，输出断言计数。
 * 【线程模型与不变量】每组用例独占临时 SQLite 库并显式关闭批引擎与清理文件，不依赖真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.feature.P12PreventLeavingTimeAttackRegression 校验全部场景。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** End-to-end C11 regression for {@link P12PreventLeavingTimeAttackService}. */
public final class P12PreventLeavingTimeAttackRegression {
  private static final byte[] EMPTY = new byte[0];
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static int assertions;

  private P12PreventLeavingTimeAttackRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12PreventLeavingTimeAttackRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("c11-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(10000 + characterId);
    session.account(account);
    return session;
  }

  private static long cstMillis(int year, int month, int day, int hour, int minute, int second) {
    return ZonedDateTime.of(year, month, day, hour, minute, second, 0, CST)
        .toInstant()
        .toEpochMilli();
  }

  private static void seedStockTables(Database db, int maxPossession, int... characterIds)
      throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      for (int id : characterIds) {
        st.execute(
            "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
                + "VALUES (" + id + ", " + id + ", 'Hero" + id + "', 70, 500, 0)");
      }
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES (101, 'Event_Bind_EnhanceStone', 'MATERIAL', 99, "
              + maxPossession + ", 'RARE', 100.0)");
    }
  }

  private static long queryGold(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryItemCount(Database db, int characterId, String itemId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int dispatchClaim(Database db, Session session) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        db,
        session,
        new Packet(P12EventSessionService.OP_PREVENT_LEAVING_REWARD, EMPTY),
        sink::add);
    check(sink.size() == 1, "0x15A9 emits 1 reply packet");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_PREVENT_LEAVING_REWARD),
            sink.get(0).body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static void dispatchExpire(Database db, Session session) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        db,
        session,
        new Packet(P12EventSessionService.OP_PREVENT_LEAVING_EXPIRE, EMPTY),
        sink::add);
    check(sink.isEmpty(), "0xE2DB is stateful_ack with no reply");
  }

  private static int callClaimAt(
      P12WaveStateDao dao,
      Session session,
      long nowMillis,
      Map<String, Object> overrides) {
    try {
      P12PreventLeavingTimeAttackService.handle(
          dao,
          session.characterId(),
          session,
          new Packet(P12EventSessionService.OP_PREVENT_LEAVING_REWARD, EMPTY),
          overrides,
          nowMillis);
      return ((Number) overrides.getOrDefault("Result", 0)).intValue();
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      return 1;
    }
  }

  private static boolean callExpireAt(P12WaveStateDao dao, Session session, long nowMillis) {
    try {
      P12PreventLeavingTimeAttackService.handle(
          dao,
          session.characterId(),
          session,
          new Packet(P12EventSessionService.OP_PREVENT_LEAVING_EXPIRE, EMPTY),
          new LinkedHashMap<>(),
          nowMillis);
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static void verifyWireRoundTripAndSyncFlags(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-wire.db");
    int charClaim = 8101;
    int charExpire = 8102;
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockTables(db, 99, charClaim, charExpire);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session claimSession = makeSession(charClaim, "C11Claim");
        Session expireSession = makeSession(charExpire, "C11Expire");

        // 1. Event closed: 0x15A9 rejected even with legacy READY state.
        dao.upsertProgressionState(charClaim, "special_time_attack_state", "READY", 1);
        check(dispatchClaim(db, claimSession) == 1, "event closed rejects 0x15A9");
        check(queryGold(db, charClaim) == 500L, "closed event goldDelta=0");
        check(
            queryItemCount(db, charClaim, P12PreventLeavingTimeAttackService.DEFAULT_REWARD_ITEM)
                == 0,
            "closed event invDelta=0");

        // 2. Enable event window: 0x15A9 succeeds with real gold & item delta.
        long now = System.currentTimeMillis();
        P12EventConfigStore.configureWindow(
            dao,
            P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING,
            true,
            now - 60_000L,
            now + 3_600_000L);
        check(dispatchClaim(db, claimSession) == 0, "event open + READY succeeds 0x15A9");
        check(
            queryGold(db, charClaim) == 500L + P12PreventLeavingTimeAttackService.DEFAULT_REWARD_GOLD,
            "goldDelta > 0 after 0x15A9");
        check(
            queryItemCount(db, charClaim, P12PreventLeavingTimeAttackService.DEFAULT_REWARD_ITEM)
                == P12PreventLeavingTimeAttackService.DEFAULT_REWARD_COUNT,
            "invDelta > 0 after 0x15A9");
        check(
            "CLAIMED".equals(dao.loadProgressionValue(charClaim, "special_time_attack_state", "")),
            "p12_progression_state compat synced to CLAIMED");

        // 3. Same-day duplicate claim returns Result=1 and grants nothing.
        check(dispatchClaim(db, claimSession) == 1, "same-day duplicate 0x15A9 returns Result=1");
        check(
            queryGold(db, charClaim) == 500L + P12PreventLeavingTimeAttackService.DEFAULT_REWARD_GOLD,
            "duplicate claim goldDelta=0");
        check(
            queryItemCount(db, charClaim, P12PreventLeavingTimeAttackService.DEFAULT_REWARD_ITEM)
                == P12PreventLeavingTimeAttackService.DEFAULT_REWARD_COUNT,
            "duplicate claim invDelta=0");

        // 4. 0xE2DB on CLAIMED record does not revert CLAIMED state.
        dispatchExpire(db, claimSession);
        P12PreventLeavingTimeAttackService.TimeAttackState claimedRow =
            P12PreventLeavingTimeAttackService.loadState(dao, charClaim, now);
        check(claimedRow != null && "CLAIMED".equals(claimedRow.state()), "CLAIMED not reverted");

        // 5. 0xE2DB on ACTIVE/READY transitions to EXPIRED and blocks 0x15A9.
        P12PreventLeavingTimeAttackService.markReady(dao, charExpire, 60_000L, now);
        dispatchExpire(db, expireSession);
        P12PreventLeavingTimeAttackService.TimeAttackState expiredRow =
            P12PreventLeavingTimeAttackService.loadState(dao, charExpire, now);
        check(
            expiredRow != null
                && "EXPIRED".equals(expiredRow.state())
                && expiredRow.expireAtMs() > 0L,
            "0xE2DB persists EXPIRED with expire_at_ms");
        check(
            "EXPIRED".equals(dao.loadProgressionValue(charExpire, "special_time_attack_state", "")),
            "0xE2DB syncs p12_progression_state to EXPIRED");
        check(dispatchClaim(db, expireSession) == 1, "0x15A9 rejected after 0xE2DB");
        check(queryGold(db, charExpire) == 500L, "expired char goldDelta=0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyCstDailyResetTimeoutAndOnlineQualify(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-cst.db");
    int charCst = 8201;
    int charTimeout = 8202;
    int charOnline = 8203;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, 99, charCst, charTimeout, charOnline);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(
          dao, P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING, true, 0L, 0L);

      Session cstSession = makeSession(charCst, "C11Cst");
      Session timeoutSession = makeSession(charTimeout, "C11Timeout");
      Session onlineSession = makeSession(charOnline, "C11Online");

      // Day 1: 2026-06-14 23:00:00 CST (business day 2026-06-14)
      long day1Night = cstMillis(2026, 6, 14, 23, 0, 0);
      // Still Day 1: 2026-06-15 05:59:59 CST (before 06:00 CST cut)
      long beforeCut = cstMillis(2026, 6, 15, 5, 59, 59);
      // Day 2: 2026-06-15 06:00:00 CST (business day 2026-06-15)
      long afterCut = cstMillis(2026, 6, 15, 6, 0, 0);

      P12PreventLeavingTimeAttackService.markReady(dao, charCst, 3_600_000L, day1Night);
      Map<String, Object> day1Overrides = new LinkedHashMap<>();
      check(callClaimAt(dao, cstSession, day1Night, day1Overrides) == 0, "day1 claim succeeds");
      check(
          Boolean.TRUE.equals(day1Overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "STOCK_GOLD_SYNC_KEY set");
      check(
          day1Overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots
              && !slots.isEmpty(),
          "STOCK_INVENTORY_SYNC_KEY populated");

      // 05:59:59 CST next calendar morning is still the same 06:00 CST business day -> rejected.
      check(
          callClaimAt(dao, cstSession, beforeCut, new LinkedHashMap<>()) == 1,
          "05:59:59 CST same business day rejected");
      check(
          !callExpireAt(dao, cstSession, beforeCut),
          "0xE2DB rejected on already CLAIMED same business day");

      // 06:00:00 CST crosses business day -> eligible again!
      P12PreventLeavingTimeAttackService.markReady(dao, charCst, 3_600_000L, afterCut);
      Map<String, Object> day2Overrides = new LinkedHashMap<>();
      check(callClaimAt(dao, cstSession, afterCut, day2Overrides) == 0, "day2 after 06:00 CST succeeds");
      check(
          queryGold(db, charCst)
              == 500L + 2L * P12PreventLeavingTimeAttackService.DEFAULT_REWARD_GOLD,
          "day2 grants second gold reward");
      check(
          queryItemCount(db, charCst, P12PreventLeavingTimeAttackService.DEFAULT_REWARD_ITEM)
              == 2 * P12PreventLeavingTimeAttackService.DEFAULT_REWARD_COUNT,
          "day2 grants second item reward");

      // Timeout check: expire_at_ms passed -> 0x15A9 rejected.
      P12PreventLeavingTimeAttackService.markReady(dao, charTimeout, 60_000L, day1Night);
      check(
          callClaimAt(dao, timeoutSession, day1Night + 60_001L, new LinkedHashMap<>()) == 1,
          "claim after expire_at_ms rejected");
      check(queryGold(db, charTimeout) == 500L, "timed-out claim goldDelta=0");
      check(callExpireAt(dao, timeoutSession, day1Night + 60_002L), "0xE2DB expires timed-out row");
      // Next business day after expiry -> eligible again.
      P12PreventLeavingTimeAttackService.markReady(dao, charTimeout, 60_000L, afterCut);
      check(
          callClaimAt(dao, timeoutSession, afterCut, new LinkedHashMap<>()) == 0,
          "expired char can participate again after 06:00 CST");

      // Online duration qualification: too early -> rejected; >= 5 min -> lazy-init & claim succeeds.
      long connectedMs = onlineSession.connectedAt().toEpochMilli();
      check(
          callClaimAt(dao, onlineSession, connectedMs + 10_000L, new LinkedHashMap<>()) == 1,
          "fresh session without READY rejected");
      long qualifiedMs =
          connectedMs + P12PreventLeavingTimeAttackService.DEFAULT_ONLINE_QUALIFY_MS + 1_000L;
      check(
          callClaimAt(dao, onlineSession, qualifiedMs, new LinkedHashMap<>()) == 0,
          "online-qualified session lazy-inits and claims");
      check(
          queryGold(db, charOnline)
              == 500L + P12PreventLeavingTimeAttackService.DEFAULT_REWARD_GOLD,
          "online-qualified goldDelta > 0");
      check(
          queryItemCount(db, charOnline, P12PreventLeavingTimeAttackService.DEFAULT_REWARD_ITEM)
              == P12PreventLeavingTimeAttackService.DEFAULT_REWARD_COUNT,
          "online-qualified invDelta > 0");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyFullInventoryRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-rollback.db");
    int charFull = 8301;
    try (Database db = new Database(dbPath.toString())) {
      // MaxPossessionLimit = 1, while DEFAULT_REWARD_COUNT = 2 -> triggers RewardInventory.Full.
      seedStockTables(db, 1, charFull);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(
          dao, P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING, true, 0L, 0L);

      Session session = makeSession(charFull, "C11Full");
      long now = Instant.now().toEpochMilli();
      P12PreventLeavingTimeAttackService.markReady(dao, charFull, 60_000L, now);
      check(
          callClaimAt(dao, session, now, new LinkedHashMap<>()) == 1,
          "inventory full rejects 0x15A9");
      check(queryGold(db, charFull) == 500L, "inventory full rolls back gold");
      P12PreventLeavingTimeAttackService.TimeAttackState row =
          P12PreventLeavingTimeAttackService.loadState(dao, charFull, now);
      check(row != null && "READY".equals(row.state()), "inventory full keeps state READY");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static int callClaimZeroOnlineAt(
      P12WaveStateDao dao, int characterId, long nowMillis, Map<String, Object> overrides) {
    try {
      P12PreventLeavingTimeAttackService.handle(
          dao,
          characterId,
          null,
          new Packet(P12EventSessionService.OP_PREVENT_LEAVING_REWARD, EMPTY),
          overrides,
          nowMillis);
      return ((Number) overrides.getOrDefault("Result", 0)).intValue();
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      return 1;
    }
  }

  private static void seedCompatRowAt(
      Database db, int characterId, String stateValue, long updatedAtMs) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_progression_state "
                    + "(character_id, state_key, state_value, level_value, updated_at) "
                    + "VALUES (?, ?, ?, 1, ?) "
                    + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
                    + "state_value = excluded.state_value, updated_at = excluded.updated_at")) {
      ps.setInt(1, characterId);
      ps.setString(2, P12PreventLeavingTimeAttackService.STATE_KEY_COMPAT);
      ps.setString(3, stateValue);
      ps.setLong(4, updatedAtMs);
      ps.executeUpdate();
    }
  }

  private static void verifyCrossDayCompatIsolationAndTimeoutConvergence(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("c11-cross-day-isolation.db");
    int[] chars = {8401, 8402, 8403, 8404, 8405, 8406, 8407};
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, 99, chars);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(
          dao, P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING, true, 0L, 0L);

      long day1Night = cstMillis(2026, 6, 14, 23, 0, 0);
      long day1BeforeCut = cstMillis(2026, 6, 15, 5, 59, 59);
      long day2AfterCut1s = cstMillis(2026, 6, 15, 6, 0, 1);
      long day2AfterCut5s = cstMillis(2026, 6, 15, 6, 0, 5);
      long day2Morning = cstMillis(2026, 6, 15, 7, 0, 0);

      verifyTimeoutConvergenceAndNextDayZeroOnline(db, dao, 8401, 8402, day1Night, day2AfterCut1s);
      verifyLegacyCompatBusinessDayGate(
          db, dao, 8403, 8404, 8405, day1Night, day1BeforeCut, day2AfterCut1s);
      verifyDelayedExpireNextDay(db, dao, 8406, false, day1Night, day2AfterCut5s, day2Morning);
      verifyDelayedExpireNextDay(db, dao, 8407, true, day1Night, day2AfterCut5s, day2Morning);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyTimeoutConvergenceAndNextDayZeroOnline(
      Database db,
      P12WaveStateDao dao,
      int charTimeoutConverge,
      int charPrevDayReady,
      long day1Night,
      long day2AfterCut1s)
      throws SQLException {
    // 场景 2A-1：前日 READY 超时后发 0x15A9 被拒，主表与兼容键收敛为 EXPIRED；次日 06:00:01 零在线 0x15A9 被拒。
    P12PreventLeavingTimeAttackService.markReady(dao, charTimeoutConverge, 60_000L, day1Night);
    check(
        callClaimZeroOnlineAt(dao, charTimeoutConverge, day1Night + 60_001L, new LinkedHashMap<>())
            == 1,
        "day1 timed-out 0x15A9 rejected");
    P12PreventLeavingTimeAttackService.TimeAttackState day1Converged =
        P12PreventLeavingTimeAttackService.loadState(dao, charTimeoutConverge, day1Night);
    check(
        day1Converged != null && "EXPIRED".equals(day1Converged.state()),
        "day1 timed-out 0x15A9 converges main row to EXPIRED");
    check(
        "EXPIRED".equals(dao.loadProgressionValue(charTimeoutConverge, "special_time_attack_state", "")),
        "day1 timed-out 0x15A9 converges compat state to EXPIRED");
    check(
        callClaimZeroOnlineAt(dao, charTimeoutConverge, day2AfterCut1s, new LinkedHashMap<>()) == 1,
        "2A-1 next day 06:00:01 zero-online 0x15A9 rejected");
    check(queryGold(db, charTimeoutConverge) == 500L, "2A-1 goldDelta=0");
    check(
        queryItemCount(db, charTimeoutConverge, P12PreventLeavingTimeAttackService.DEFAULT_REWARD_ITEM)
            == 0,
        "2A-1 itemDelta=0");
    check(
        P12PreventLeavingTimeAttackService.loadState(dao, charTimeoutConverge, day2AfterCut1s)
            == null,
        "2A-1 next day has no CLAIMED row");

    // 场景 2A-2：前日 READY 过期后未发当日 0x15A9，次日 06:00:01 零在线 0x15A9 被拒；主表已有历史行时忽略兼容键。
    P12PreventLeavingTimeAttackService.markReady(dao, charPrevDayReady, 60_000L, day1Night);
    check(
        callClaimZeroOnlineAt(dao, charPrevDayReady, day2AfterCut1s, new LinkedHashMap<>()) == 1,
        "2A-2 next day 06:00:01 zero-online 0x15A9 rejected with previous-day READY compat");
    seedCompatRowAt(db, charPrevDayReady, "READY", day2AfterCut1s);
    check(
        callClaimZeroOnlineAt(dao, charPrevDayReady, day2AfterCut1s, new LinkedHashMap<>()) == 1,
        "2A-2 character with main-table history ignores compat READY even with same-day timestamp");
    check(queryGold(db, charPrevDayReady) == 500L, "2A-2 goldDelta=0");
    check(
        queryItemCount(db, charPrevDayReady, P12PreventLeavingTimeAttackService.DEFAULT_REWARD_ITEM)
            == 0,
        "2A-2 itemDelta=0");
    check(
        P12PreventLeavingTimeAttackService.loadState(dao, charPrevDayReady, day2AfterCut1s) == null,
        "2A-2 next day has no CLAIMED row");
  }

  private static void verifyLegacyCompatBusinessDayGate(
      Database db,
      P12WaveStateDao dao,
      int charLegacyStale,
      int charLegacyZeroTs,
      int charLegacySameDay,
      long day1Night,
      long day1BeforeCut,
      long day2AfterCut1s)
      throws SQLException {
    // 主表无历史行时，仅同营业日且 updated_at > 0 的旧兼容键允许一次性迁移。
    seedCompatRowAt(db, charLegacyStale, "READY", day1Night);
    seedCompatRowAt(db, charLegacyZeroTs, "READY", 0L);
    seedCompatRowAt(db, charLegacySameDay, "READY", day1Night);
    check(
        callClaimZeroOnlineAt(dao, charLegacyStale, day2AfterCut1s, new LinkedHashMap<>()) == 1,
        "legacy compat from previous business day rejected on next day");
    check(
        callClaimZeroOnlineAt(dao, charLegacyZeroTs, day2AfterCut1s, new LinkedHashMap<>()) == 1,
        "legacy compat with updated_at<=0 rejected");
    check(
        callClaimZeroOnlineAt(dao, charLegacySameDay, day1BeforeCut, new LinkedHashMap<>()) == 0,
        "legacy compat within same 06:00 CST business day migrates and claims");
    check(
        queryGold(db, charLegacySameDay)
            == 500L + P12PreventLeavingTimeAttackService.DEFAULT_REWARD_GOLD,
        "same-day legacy migration grants gold");
  }

  private static void verifyDelayedExpireNextDay(
      Database db,
      P12WaveStateDao dao,
      int characterId,
      boolean day1Ready,
      long day1Night,
      long day2AfterCut5s,
      long day2Morning)
      throws SQLException {
    Session session = makeSession(characterId, "C11Delay" + characterId);
    if (day1Ready) {
      P12PreventLeavingTimeAttackService.markReady(dao, characterId, 3_600_000L, day1Night);
    } else {
      P12PreventLeavingTimeAttackService.startChallenge(dao, characterId, 3_600_000L, day1Night);
    }
    String label = day1Ready ? "READY" : "ACTIVE";
    check(
        !callExpireAt(dao, session, day2AfterCut5s),
        "2B delayed 0xE2DB from day1 " + label + " rejected on day2 06:00:05");
    check(
        P12PreventLeavingTimeAttackService.loadState(dao, characterId, day2AfterCut5s) == null,
        "2B day2 has no EXPIRED row after delayed 0xE2DB (" + label + ")");

    P12PreventLeavingTimeAttackService.TimeAttackState started =
        P12PreventLeavingTimeAttackService.startChallenge(dao, characterId, 3_600_000L, day2Morning);
    check(
        "ACTIVE".equals(started.state()),
        "2B day2 07:00 startChallenge succeeds after delayed 0xE2DB (" + label + ")");
    P12PreventLeavingTimeAttackService.markReady(
        dao, characterId, 3_600_000L, day2Morning + 1_000L);
    check(
        callClaimAt(dao, session, day2Morning + 2_000L, new LinkedHashMap<>()) == 0,
        "2B day2 claim succeeds after startChallenge (" + label + ")");
    check(
        queryGold(db, characterId) == 500L + P12PreventLeavingTimeAttackService.DEFAULT_REWARD_GOLD,
        "2B day2 gold granted (" + label + ")");
    check(
        queryItemCount(db, characterId, P12PreventLeavingTimeAttackService.DEFAULT_REWARD_ITEM)
            == P12PreventLeavingTimeAttackService.DEFAULT_REWARD_COUNT,
        "2B day2 item granted (" + label + ")");
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-c11-prevent-leaving-");
    try {
      verifyWireRoundTripAndSyncFlags(tempDir);
      verifyCstDailyResetTimeoutAndOnlineQualify(tempDir);
      verifyFullInventoryRollback(tempDir);
      verifyCrossDayCompatIsolationAndTimeoutConvergence(tempDir);
      System.out.println(
          "{\"p12PreventLeavingTimeAttackAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
