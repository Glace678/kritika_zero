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
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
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

  private static final Map<Database, ConcurrentHashMap<Long, RateState>> RATE_STATES =
      new WeakHashMap<>();

  private PlayerSubmissionStore() {}

  static ActionResult report(Database db, long reporter, String target, int category,
      String reason, long now) throws SQLException {
    if (reporter <= 0 || now <= 0) {
      return new ActionResult(false, "invalid_report", Map.of());
    }
    long nowSec = toEpochSeconds(now);
    RateState state = rateState(db, reporter, nowSec);
    if (!tryAcquireSlot(state, nowSec)) {
      return new ActionResult(false, "rate_limited", Map.of());
    }
    String name = normalizeField(target);
    if (name.isEmpty() || name.length() > MAX_FIELD_LEN || reason == null || reason.isBlank()) {
      recordFailure(state, nowSec);
      return new ActionResult(false, "invalid_report", Map.of());
    }
    ReportReceipt expected = new ReportReceipt(boundedReason(reason), "OPEN", now);
    String sql = "INSERT INTO e2_user_reports"
        + "(reporter_id,target_name,category,reason,status,created_at) VALUES(?,?,?,?,'OPEN',?)";
    try (var conn = db.open(); var tx = WriteTxn.withFiveSecondWait(conn)) {
      ContractAndLuckySchema.ensure(conn);
      if (hasDuplicateReport(conn, reporter, category, name)) {
        recordFailure(state, nowSec);
        return new ActionResult(false, "duplicate_report", Map.of());
      }
      int inserted = ContractAndLuckyService.exec(
          conn, sql, reporter, name, category, expected.reason(), now);
      if (inserted != 1 || !expected.equals(reportReceipt(conn, reporter, name, category))) {
        throw new SQLException("User report was not recorded exactly");
      }
      tx.commit();
      recordSuccess(state);
      return new ActionResult(true, "submitted", Map.of("TargetName", name, "Category", category));
    }
  }

  private record ReportReceipt(String reason, String status, long createdAt) {}

  private record CashReceipt(String product, int quantity, String status, long createdAt) {}

  private static ReportReceipt reportReceipt(Connection conn, long reporter, String target, int category)
      throws SQLException {
    String sql = "SELECT reason,status,created_at FROM e2_user_reports "
        + "WHERE reporter_id=? AND target_name=? AND category=?";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, reporter);
      query.setString(2, target);
      query.setInt(3, category);
      try (var row = query.executeQuery()) {
        return row.next() ? new ReportReceipt(row.getString(1), row.getString(2), row.getLong(3)) : null;
      }
    }
  }

  private static CashReceipt cashReceipt(Connection conn, long character, String code) throws SQLException {
    String sql = "SELECT product_key,quantity,status,created_at FROM e2_cash_item_inputs "
        + "WHERE character_id=? AND input_code=?";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setString(2, code);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new CashReceipt(row.getString(1), row.getInt(2), row.getString(3), row.getLong(4));
      }
    }
  }

  private static boolean hasDuplicateReport(
      Connection conn, long reporter, int category, String name) throws SQLException {
    String sql = "SELECT 1 FROM e2_user_reports"
        + " WHERE reporter_id=? AND category=? AND LOWER(target_name)=LOWER(?) LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, reporter);
      query.setInt(2, category);
      query.setString(3, name);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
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
    if (character <= 0 || now <= 0) {
      return new ActionResult(false, "invalid_input", Map.of());
    }
    long nowSec = toEpochSeconds(now);
    RateState state = rateState(db, character, nowSec);
    if (!tryAcquireSlot(state, nowSec)) {
      return new ActionResult(false, "rate_limited", Map.of());
    }
    String key = normalizeField(product);
    String normalizedCode = normalizeCode(code);
    if (key.isEmpty() || key.length() > MAX_FIELD_LEN || normalizedCode == null
        || quantity <= 0 || quantity > 999) {
      recordFailure(state, nowSec);
      return new ActionResult(false, "invalid_input", Map.of());
    }
    CashReceipt expected = new CashReceipt(key, quantity, "RECORDED", now);
    String sql = "INSERT INTO e2_cash_item_inputs"
        + "(character_id,product_key,input_code,quantity,status,created_at) VALUES(?,?,?,?,'RECORDED',?)";
    try (var conn = db.open(); var tx = WriteTxn.withFiveSecondWait(conn)) {
      ContractAndLuckySchema.ensure(conn);
      if (cashReceipt(conn, character, normalizedCode) != null) {
        recordFailure(state, nowSec);
        return new ActionResult(false, "duplicate_code", Map.of());
      }
      int inserted = ContractAndLuckyService.exec(
          conn, sql, character, key, normalizedCode, quantity, now);
      if (inserted != 1 || !expected.equals(cashReceipt(conn, character, normalizedCode))) {
        throw new SQLException("Cash item input was not recorded exactly");
      }
      tx.commit();
      recordSuccess(state);
      return new ActionResult(true, "recorded", Map.of("ProductKey", key, "Quantity", quantity));
    }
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
    if (cleaned.isEmpty() || cleaned.length() > MAX_FIELD_LEN) {
      return null;
    }
    for (int i = 0; i < cleaned.length(); ) {
      int cp = cleaned.codePointAt(i);
      if (!isAllowedCodeChar(cp)) {
        return null;
      }
      i += Character.charCount(cp);
    }
    return cleaned.toUpperCase(Locale.ROOT);
  }

  private static boolean isAllowedCodeChar(int cp) {
    if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp)) {
      return false;
    }
    int type = Character.getType(cp);
    return type != Character.UNASSIGNED
        && type != Character.CONTROL
        && type != Character.FORMAT
        && type != Character.PRIVATE_USE
        && type != Character.SURROGATE
        && type != Character.SPACE_SEPARATOR
        && type != Character.LINE_SEPARATOR
        && type != Character.PARAGRAPH_SEPARATOR;
  }

  private static long toEpochSeconds(long now) {
    return now >= MILLIS_THRESHOLD ? now / 1000L : now;
  }

  private static RateState rateState(Database db, long characterId, long nowSec) {
    ConcurrentHashMap<Long, RateState> perDb;
    synchronized (RATE_STATES) {
      perDb = RATE_STATES.computeIfAbsent(db, unused -> new ConcurrentHashMap<>());
    }
    if (perDb.size() >= MAX_TRACKED_CHARACTERS && !perDb.containsKey(characterId)) {
      evictExpiredStates(perDb, nowSec);
    }
    return perDb.computeIfAbsent(characterId, unused -> new RateState());
  }

  private static void evictExpiredStates(ConcurrentHashMap<Long, RateState> perDb, long nowSec) {
    perDb.entrySet().removeIf(entry -> isStateExpired(entry.getValue(), nowSec));
    if (perDb.size() >= MAX_TRACKED_CHARACTERS) {
      var iterator = perDb.keySet().iterator();
      if (iterator.hasNext()) {
        perDb.remove(iterator.next());
      }
    }
  }

  private static boolean isStateExpired(RateState state, long nowSec) {
    synchronized (state) {
      pruneWindow(state, nowSec);
      return state.windowTimestamps.isEmpty() && nowSec >= state.lockedUntilSec;
    }
  }

  private static boolean tryAcquireSlot(RateState state, long nowSec) {
    synchronized (state) {
      if (nowSec < state.lockedUntilSec) {
        return false;
      }
      pruneWindow(state, nowSec);
      if (state.windowTimestamps.size() >= MAX_WINDOW_ATTEMPTS) {
        return false;
      }
      state.windowTimestamps.addLast(nowSec);
      return true;
    }
  }

  private static void recordFailure(RateState state, long nowSec) {
    synchronized (state) {
      state.consecutiveFailures++;
      if (state.consecutiveFailures >= FAILURE_THRESHOLD) {
        int shift = Math.min(state.consecutiveFailures - FAILURE_THRESHOLD, 10);
        long backoff = Math.min(MAX_BACKOFF_SECONDS, BASE_BACKOFF_SECONDS << shift);
        state.lockedUntilSec = Math.max(state.lockedUntilSec, nowSec + backoff);
      }
    }
  }

  private static void recordSuccess(RateState state) {
    synchronized (state) {
      state.consecutiveFailures = 0;
      state.lockedUntilSec = 0L;
    }
  }

  private static void pruneWindow(RateState state, long nowSec) {
    long cutoff = nowSec - WINDOW_SECONDS;
    while (!state.windowTimestamps.isEmpty() && state.windowTimestamps.peekFirst() <= cutoff) {
      state.windowTimestamps.pollFirst();
    }
  }

  private static final class RateState {
    private final Deque<Long> windowTimestamps = new ArrayDeque<>();
    private int consecutiveFailures;
    private long lockedUntilSec;
  }
}
