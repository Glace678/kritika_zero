// 【职责】保管玩家举报和兑换输入的真实数据库记录，执行输入规范化、去重、进程内退避限速与查询边界守卫。
// 【入口】原 ContractAndLuckyService API 保留；写操作先过进程内限速再开 WriteTxn，只读列表强制非正拦截与 LIMIT 200。
// 【不变量】同角色/账号经 NFKC 与大小写折叠去重；举报 512 个 UTF-16 单元上限不截坏代理对；常量时间比对无侧信道。
// 【复核】核对 PhaseEWorldBossEndgameRegression 与 L146SubmissionStoreSecurityTest 并发、退避、边界与只读查询断言。
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.feature.ContractAndLuckyService.CashInputRow;
import org.jfzr.feature.ContractAndLuckyService.UserReportRow;

final class PlayerSubmissionStore {
  private static final int REPORT_TEXT_LIMIT = 512;
  private static final int MAX_FIELD_LEN = 64;
  private static final int MAX_QUERY_ROWS = 200;
  private static final long WINDOW_SECONDS = 60L;
  private static final int MAX_WINDOW_ATTEMPTS = 10;
  private static final int FAILURE_THRESHOLD = 5;
  private static final long BASE_BACKOFF_SECONDS = 30L;
  private static final long MAX_BACKOFF_SECONDS = 900L;
  private static final int MAX_TRACKED_CHARACTERS = 4096;
  private static final long MILLIS_THRESHOLD = 100_000_000_000L;
  private static final String GLOBAL_SCOPE = "GLOBAL";
  private static final String CODE_UNIQUE_INDEX = "idx_e2_cash_item_inputs_code_unique";
  private static final AtomicLong STATE_SEQ = new AtomicLong();

  private static final Map<Database, ConcurrentHashMap<String, RateState>> RATE_STATES =
      new WeakHashMap<>();

  private enum SubmissionKind { REPORT, CASH_INPUT }

  private PlayerSubmissionStore() {}

  static ActionResult report(Database db, long reporter, String target, int category,
      String reason, long now) throws SQLException {
    return report(db, reporter, 0L, null, target, category, reason, now);
  }

  static ActionResult report(Database db, long reporter, long accountId, String clientIp,
      String target, int category, String reason, long now) throws SQLException {
    if (reporter <= 0 || now <= 0) {
      return new ActionResult(false, "invalid_report", Map.of());
    }
    long nowSec = toEpochSeconds(now);
    List<RateState> states = resolveStates(
        db, buildRateKeys(SubmissionKind.REPORT, reporter, accountId, clientIp), nowSec);
    if (states == null || !tryAcquireSlots(states, nowSec)) {
      return new ActionResult(false, "rate_limited", Map.of());
    }
    String name = normalizeField(target);
    if (name.isEmpty() || name.length() > MAX_FIELD_LEN || reason == null || reason.isBlank()) {
      recordFailures(states, nowSec);
      return new ActionResult(false, "invalid_report", Map.of());
    }
    String sql = "INSERT OR IGNORE INTO e2_user_reports"
        + "(reporter_id,target_name,category,reason,status,created_at) VALUES(?,?,?,?,'OPEN',?)";
    try (var conn = db.open(); var tx = WriteTxn.withFiveSecondWait(conn)) {
      ContractAndLuckySchema.ensure(conn);
      if (queryExists(conn, "SELECT 1 FROM e2_user_reports"
          + " WHERE reporter_id=? AND category=? AND LOWER(target_name)=LOWER(?) LIMIT 1",
          reporter, category, name)) {
        recordFailures(states, nowSec);
        return new ActionResult(false, "duplicate_report", Map.of());
      }
      int inserted = ContractAndLuckyService.exec(
          conn, sql, reporter, name, category, boundedReason(reason), now);
      tx.commit();
      if (inserted == 0) {
        recordFailures(states, nowSec);
        return new ActionResult(false, "duplicate_report", Map.of());
      }
      recordSuccesses(states);
      return new ActionResult(true, "submitted", Map.of("TargetName", name, "Category", category));
    }
  }

  private static String boundedReason(String reason) {
    if (reason.length() <= REPORT_TEXT_LIMIT) {
      return reason;
    }
    int end = REPORT_TEXT_LIMIT;
    if (Character.isSurrogatePair(reason.charAt(end - 1), reason.charAt(end))) {
      end--;
    }
    return reason.substring(0, end);
  }

  static ActionResult cashInput(Database db, long character, String product, String code,
      int quantity, long now) throws SQLException {
    return cashInput(db, character, 0L, null, GLOBAL_SCOPE, product, code, quantity, now);
  }

  static ActionResult cashInput(Database db, long character, long accountId, String clientIp,
      String product, String code, int quantity, long now) throws SQLException {
    return cashInput(db, character, accountId, clientIp, GLOBAL_SCOPE, product, code, quantity, now);
  }

  static ActionResult cashInput(Database db, long character, long accountId, String clientIp,
      String scopeKey, String product, String code, int quantity, long now) throws SQLException {
    if (character <= 0 || now <= 0) {
      return new ActionResult(false, "invalid_input", Map.of());
    }
    long nowSec = toEpochSeconds(now);
    List<RateState> states = resolveStates(
        db, buildRateKeys(SubmissionKind.CASH_INPUT, character, accountId, clientIp), nowSec);
    if (states == null || !tryAcquireSlots(states, nowSec)) {
      return new ActionResult(false, "rate_limited", Map.of());
    }
    String key = normalizeField(product);
    String normalizedCode = normalizeCode(code);
    if (key.isEmpty() || key.length() > MAX_FIELD_LEN || normalizedCode == null
        || quantity <= 0 || quantity > 999) {
      recordFailures(states, nowSec);
      return new ActionResult(false, "invalid_input", Map.of());
    }
    String resolvedScope = normalizeScope(scopeKey);
    try (var conn = db.open(); var tx = WriteTxn.withFiveSecondWait(conn)) {
      ContractAndLuckySchema.ensure(conn);
      ensureCashRedemptionGuards(conn);
      if (!persistCashInput(conn, character, resolvedScope, key, normalizedCode, quantity, now)) {
        recordFailures(states, nowSec);
        return new ActionResult(false, "duplicate_code", Map.of());
      }
      tx.commit();
      recordSuccesses(states);
      return new ActionResult(true, "recorded", Map.of("ProductKey", key, "Quantity", quantity));
    }
  }

  private static boolean persistCashInput(Connection conn, long character, String scope, String key,
      String code, int quantity, long now) throws SQLException {
    if (queryExists(conn, "SELECT 1 FROM e2_cash_item_inputs WHERE input_code=? LIMIT 1", code)) {
      return false;
    }
    if (ContractAndLuckyService.exec(conn, "INSERT OR IGNORE INTO e2_cash_input_redemptions"
        + "(scope_key,input_code,character_id,created_at) VALUES(?,?,?,?)",
        scope, code, character, now) == 0) {
      return false;
    }
    return ContractAndLuckyService.exec(conn, "INSERT OR IGNORE INTO e2_cash_item_inputs"
        + "(character_id,product_key,input_code,quantity,status,created_at)"
        + " VALUES(?,?,?,?,'RECORDED',?)", character, key, code, quantity, now) > 0;
  }

  private static void ensureCashRedemptionGuards(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS e2_cash_input_redemptions ("
          + "scope_key TEXT NOT NULL, input_code TEXT NOT NULL,"
          + "character_id INTEGER NOT NULL, created_at INTEGER NOT NULL,"
          + "PRIMARY KEY(scope_key, input_code))");
      st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_e2_cash_input_redemptions_scope_code"
          + " ON e2_cash_input_redemptions(scope_key, input_code)");
      boolean hasIdx = queryExists(conn,
          "SELECT 1 FROM sqlite_master WHERE type='index' AND name=? LIMIT 1", CODE_UNIQUE_INDEX);
      boolean hasLegacyDup = !hasIdx && queryExists(conn,
          "SELECT 1 FROM e2_cash_item_inputs GROUP BY input_code HAVING COUNT(*) > 1 LIMIT 1");
      if (!hasIdx && !hasLegacyDup) {
        st.execute("CREATE UNIQUE INDEX IF NOT EXISTS " + CODE_UNIQUE_INDEX
            + " ON e2_cash_item_inputs(input_code)");
      }
    }
  }

  private static boolean queryExists(Connection conn, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static String normalizeScope(String scopeKey) {
    String normalized = normalizeField(scopeKey);
    return normalized.isEmpty() ? GLOBAL_SCOPE : normalized.toUpperCase(Locale.ROOT);
  }

  static List<UserReportRow> reports(Database db, long reporter) throws SQLException {
    if (reporter <= 0) {
      return List.of();
    }
    String sql = "SELECT report_id,reporter_id,target_name,category,status"
        + " FROM e2_user_reports WHERE reporter_id=? ORDER BY report_id LIMIT " + MAX_QUERY_ROWS;
    try (var conn = db.open()) {
      if (!TradeModels.tableExists(conn, "e2_user_reports")) {
        return List.of();
      }
      var rows = new ArrayList<UserReportRow>();
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setLong(1, reporter);
        try (ResultSet data = query.executeQuery()) {
          while (data.next()) {
            rows.add(new UserReportRow(data.getLong(1), data.getLong(2),
                data.getString(3), data.getInt(4), data.getString(5)));
          }
        }
      }
      return List.copyOf(rows);
    }
  }

  static List<CashInputRow> cashInputs(Database db, long character) throws SQLException {
    if (character <= 0) {
      return List.of();
    }
    String sql = "SELECT input_id,character_id,product_key,input_code,quantity,status"
        + " FROM e2_cash_item_inputs WHERE character_id=? ORDER BY input_id LIMIT "
        + MAX_QUERY_ROWS;
    try (var conn = db.open()) {
      if (!TradeModels.tableExists(conn, "e2_cash_item_inputs")) {
        return List.of();
      }
      var rows = new ArrayList<CashInputRow>();
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setLong(1, character);
        try (ResultSet data = query.executeQuery()) {
          while (data.next()) {
            rows.add(new CashInputRow(data.getLong(1), data.getLong(2), data.getString(3),
                data.getString(4), data.getInt(5), data.getString(6)));
          }
        }
      }
      return List.copyOf(rows);
    }
  }

  static boolean constantTimeCodeEquals(String candidate, String expected) {
    String left = normalizeCode(candidate);
    String right = normalizeCode(expected);
    if (left == null || right == null) {
      return false;
    }
    return MessageDigest.isEqual(
        left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
  }

  private static String normalizeField(String raw) {
    if (raw == null) {
      return "";
    }
    String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC);
    StringBuilder cleaned = new StringBuilder(nfkc.length());
    nfkc.codePoints().forEach(cp -> {
      if (!Character.isISOControl(cp) && Character.getType(cp) != Character.FORMAT) {
        cleaned.appendCodePoint(cp);
      }
    });
    return cleaned.toString().strip();
  }

  private static String normalizeCode(String raw) {
    String cleaned = normalizeField(raw);
    if (cleaned.isEmpty()) {
      return null;
    }
    for (int i = 0; i < cleaned.length(); ) {
      int cp = cleaned.codePointAt(i);
      if (!isAllowedCodeChar(cp)) {
        return null;
      }
      i += Character.charCount(cp);
    }
    String upper = cleaned.toUpperCase(Locale.ROOT);
    return (upper.isEmpty() || upper.length() > MAX_FIELD_LEN) ? null : upper;
  }

  private static boolean isAllowedCodeChar(int cp) {
    if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp)) {
      return false;
    }
    return switch (Character.getType(cp)) {
      case Character.UNASSIGNED, Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE,
          Character.SURROGATE, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR,
          Character.PARAGRAPH_SEPARATOR -> false;
      default -> true;
    };
  }

  private static long toEpochSeconds(long now) {
    return now >= MILLIS_THRESHOLD ? now / 1000L : now;
  }

  private static List<String> buildRateKeys(
      SubmissionKind kind, long characterId, long accountId, String clientIp) {
    String prefix = kind.name() + ":";
    List<String> keys = new ArrayList<>(3);
    keys.add(prefix + "CHAR:" + characterId);
    if (accountId > 0) {
      keys.add(prefix + "ACCT:" + accountId);
    }
    String normalizedIp = normalizeField(clientIp).toLowerCase(Locale.ROOT);
    if (!normalizedIp.isEmpty()) {
      keys.add(prefix + "IP:" + normalizedIp);
    }
    Collections.sort(keys);
    return keys;
  }

  private static List<RateState> resolveStates(Database db, List<String> keys, long nowSec) {
    ConcurrentHashMap<String, RateState> perDb;
    synchronized (RATE_STATES) {
      perDb = RATE_STATES.computeIfAbsent(db, unused -> new ConcurrentHashMap<>());
    }
    List<RateState> existing = lookupExistingStates(perDb, keys);
    if (existing != null) {
      return existing;
    }
    synchronized (perDb) {
      int missing = (int) keys.stream().filter(key -> !perDb.containsKey(key)).count();
      if (perDb.size() + missing > MAX_TRACKED_CHARACTERS
          && !evictExpiredStates(perDb, new HashSet<>(keys), missing, nowSec)) {
        return null;
      }
      List<RateState> states = new ArrayList<>(keys.size());
      for (String key : keys) {
        states.add(perDb.computeIfAbsent(
            key, unused -> new RateState(STATE_SEQ.incrementAndGet(), nowSec)));
      }
      return states;
    }
  }

  private static List<RateState> lookupExistingStates(
      ConcurrentHashMap<String, RateState> perDb, List<String> keys) {
    List<RateState> states = new ArrayList<>(keys.size());
    for (String key : keys) {
      RateState state = perDb.get(key);
      if (state == null) {
        return null;
      }
      states.add(state);
    }
    return states;
  }

  private static boolean evictExpiredStates(ConcurrentHashMap<String, RateState> perDb,
      Set<String> protectedKeys, int needed, long nowSec) {
    perDb.entrySet().removeIf(
        entry -> !protectedKeys.contains(entry.getKey()) && isStateExpired(entry.getValue(), nowSec));
    while (perDb.size() + needed > MAX_TRACKED_CHARACTERS) {
      String victim = findOldestUnlockedKey(perDb, protectedKeys, nowSec);
      if (victim == null) {
        return false;
      }
      perDb.remove(victim);
    }
    return true;
  }

  private static String findOldestUnlockedKey(
      ConcurrentHashMap<String, RateState> perDb, Set<String> protectedKeys, long nowSec) {
    String victim = null;
    long bestTime = Long.MAX_VALUE;
    long bestSeq = Long.MAX_VALUE;
    for (Map.Entry<String, RateState> entry : perDb.entrySet()) {
      if (protectedKeys.contains(entry.getKey())) {
        continue;
      }
      RateState state = entry.getValue();
      long activityTime = unlockedActivityTime(state, nowSec);
      if (activityTime == Long.MIN_VALUE) {
        continue;
      }
      if (activityTime < bestTime || (activityTime == bestTime && state.createdSeq < bestSeq)) {
        bestTime = activityTime;
        bestSeq = state.createdSeq;
        victim = entry.getKey();
      }
    }
    return victim;
  }

  private static long unlockedActivityTime(RateState state, long nowSec) {
    synchronized (state) {
      if (nowSec < state.lockedUntilSec) {
        return Long.MIN_VALUE;
      }
      pruneWindow(state, nowSec);
      return state.windowTimestamps.isEmpty()
          ? state.lastTouchSec
          : state.windowTimestamps.peekFirst();
    }
  }

  private static boolean isStateExpired(RateState state, long nowSec) {
    synchronized (state) {
      pruneWindow(state, nowSec);
      return state.windowTimestamps.isEmpty() && nowSec >= state.lockedUntilSec;
    }
  }

  private static boolean tryAcquireSlots(List<RateState> states, long nowSec) {
    return runLocked(states, 0, () -> {
      for (RateState state : states) {
        pruneWindow(state, nowSec);
        if (nowSec < state.lockedUntilSec || state.windowTimestamps.size() >= MAX_WINDOW_ATTEMPTS) {
          return false;
        }
      }
      for (RateState state : states) {
        state.windowTimestamps.addLast(nowSec);
        state.lastTouchSec = nowSec;
      }
      return true;
    });
  }

  private static void recordFailures(List<RateState> states, long nowSec) {
    runLocked(states, 0, () -> {
      for (RateState state : states) {
        state.lastTouchSec = nowSec;
        state.consecutiveFailures++;
        if (state.consecutiveFailures >= FAILURE_THRESHOLD) {
          int shift = Math.min(state.consecutiveFailures - FAILURE_THRESHOLD, 10);
          long backoff = Math.min(MAX_BACKOFF_SECONDS, BASE_BACKOFF_SECONDS << shift);
          state.lockedUntilSec = Math.max(state.lockedUntilSec, nowSec + backoff);
        }
      }
      return true;
    });
  }

  private static void recordSuccesses(List<RateState> states) {
    runLocked(states, 0, () -> {
      for (RateState state : states) {
        state.consecutiveFailures = 0;
        state.lockedUntilSec = 0L;
      }
      return true;
    });
  }

  private static boolean runLocked(List<RateState> states, int index, BooleanSupplier action) {
    if (index >= states.size()) {
      return action.getAsBoolean();
    }
    synchronized (states.get(index)) {
      return runLocked(states, index + 1, action);
    }
  }

  private static void pruneWindow(RateState state, long nowSec) {
    long cutoff = nowSec - WINDOW_SECONDS;
    while (!state.windowTimestamps.isEmpty() && state.windowTimestamps.peekFirst() <= cutoff) {
      state.windowTimestamps.pollFirst();
    }
  }

  private static final class RateState {
    private final long createdSeq;
    private final Deque<Long> windowTimestamps = new ArrayDeque<>();
    private int consecutiveFailures;
    private long lockedUntilSec;
    private long lastTouchSec;

    private RateState(long createdSeq, long nowSec) {
      this.createdSeq = createdSeq;
      this.lastTouchSec = nowSec;
    }
  }
}
