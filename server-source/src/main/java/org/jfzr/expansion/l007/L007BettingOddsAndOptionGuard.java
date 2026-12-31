/* 【模块职责】维护竞猜轮次正整数选项白名单，并提供精确 BigInteger 封顶赔率与展示赔率计算。
 * 【上游入口与下游输出】L007BettingConservationEngine 与竞猜入口调用；读写 l007_betting_round_option 表与内存白名单。
 * 【线程模型与不变量】内存注册表使用 ConcurrentHashMap 存放不可变集合；任何 <=0、-1 或未注册选项必须 100% 拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改赔率上限或白名单校验后，运行 L007BettingConservationTest 验证拒单与无溢出封顶。
 */

package org.jfzr.expansion.l007;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

public final class L007BettingOddsAndOptionGuard {
  public static final long ODDS_BPS_SCALE = 10_000L;
  public static final long DEFAULT_MAX_ODDS_BPS = 1_000_000L;
  public static final int MAX_FEE_BPS = 10_000;
  public static final long U32_MAX_VALUE = 0xFFFFFFFFL;

  private static final BigInteger BIG_BPS_SCALE = BigInteger.valueOf(ODDS_BPS_SCALE);
  private static final Map<Database, ConcurrentHashMap<Integer, Set<Integer>>> DB_ROUND_OPTIONS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final ConcurrentHashMap<Integer, Set<Integer>> STANDALONE_OPTIONS =
      new ConcurrentHashMap<>();

  public record DisplayOddsQuote(
      long totalPool,
      long optionPool,
      long distributablePool,
      long uncappedOddsBps,
      long cappedOddsBps,
      double displayMultiplier,
      boolean capped,
      boolean displayOnly) {}

  public record CappedPayoutQuote(
      long stake,
      long uncappedPayout,
      long cappedPayout,
      long oddsCapOverflow,
      long effectiveOddsBps,
      boolean capped,
      boolean exceedsU32) {}

  private L007BettingOddsAndOptionGuard() {}

  public static void ensureSchemaInTx(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS l007_betting_round_option ("
              + "round_id INTEGER NOT NULL,"
              + "option_id INTEGER NOT NULL CHECK(option_id > 0),"
              + "PRIMARY KEY (round_id, option_id))");
    }
  }

  public static Set<Integer> registerRoundOptions(int roundId, Collection<Integer> options) {
    Set<Integer> normalized = validateAndFreezeOptions(roundId, options);
    STANDALONE_OPTIONS.put(roundId, normalized);
    return normalized;
  }

  public static Set<Integer> registerRoundOptions(
      P12WaveStateDao stateDao, int roundId, Collection<Integer> options) {
    if (stateDao == null) {
      throw new BusinessRejectionException("Missing P12WaveStateDao for option registration");
    }
    Set<Integer> normalized = validateAndFreezeOptions(roundId, options);
    stateDao.runAtomic(
        true,
        conn -> {
          registerRoundOptionsInTx(conn, roundId, normalized);
          return null;
        });
    cacheCommittedRoundOptions(stateDao.database(), roundId, normalized);
    return normalized;
  }

  public static Set<Integer> registerRoundOptionsInTx(
      Connection conn, int roundId, Collection<Integer> options) throws SQLException {
    Set<Integer> normalized = validateAndFreezeOptions(roundId, options);
    ensureSchemaInTx(conn);
    try (PreparedStatement del =
        conn.prepareStatement("DELETE FROM l007_betting_round_option WHERE round_id = ?")) {
      del.setInt(1, roundId);
      del.executeUpdate();
    }
    String insertSql =
        "INSERT INTO l007_betting_round_option(round_id, option_id) VALUES (?, ?)";
    try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
      for (int optionId : normalized) {
        ins.setInt(1, roundId);
        ins.setInt(2, optionId);
        ins.addBatch();
      }
      ins.executeBatch();
    }
    return normalized;
  }

  static void cacheCommittedRoundOptions(Database db, int roundId, Set<Integer> normalized) {
    if (db == null || roundId <= 0 || normalized == null || normalized.isEmpty()) {
      return;
    }
    synchronized (DB_ROUND_OPTIONS) {
      DB_ROUND_OPTIONS
          .computeIfAbsent(db, ignored -> new ConcurrentHashMap<>())
          .put(roundId, normalized);
    }
  }

  public static void clearRoundOptions(int roundId) {
    STANDALONE_OPTIONS.remove(roundId);
    synchronized (DB_ROUND_OPTIONS) {
      for (ConcurrentHashMap<Integer, Set<Integer>> map : DB_ROUND_OPTIONS.values()) {
        map.remove(roundId);
      }
    }
  }

  public static void clearRoundOptions(Database db, int roundId) {
    if (db == null) {
      return;
    }
    synchronized (DB_ROUND_OPTIONS) {
      ConcurrentHashMap<Integer, Set<Integer>> map = DB_ROUND_OPTIONS.get(db);
      if (map != null) {
        map.remove(roundId);
      }
    }
  }

  public static void clearAllInMemoryOptions() {
    STANDALONE_OPTIONS.clear();
    synchronized (DB_ROUND_OPTIONS) {
      DB_ROUND_OPTIONS.clear();
    }
  }

  public static Set<Integer> allowedOptions(int roundId) {
    Set<Integer> standalone = STANDALONE_OPTIONS.get(roundId);
    if (standalone != null) {
      return standalone;
    }
    synchronized (DB_ROUND_OPTIONS) {
      if (DB_ROUND_OPTIONS.size() == 1) {
        Set<Integer> single = DB_ROUND_OPTIONS.values().iterator().next().get(roundId);
        return single == null ? Set.of() : single;
      }
    }
    return Set.of();
  }

  public static Set<Integer> allowedOptions(Database db, int roundId) {
    if (db == null) {
      return Set.of();
    }
    synchronized (DB_ROUND_OPTIONS) {
      ConcurrentHashMap<Integer, Set<Integer>> map = DB_ROUND_OPTIONS.get(db);
      Set<Integer> options = map == null ? null : map.get(roundId);
      return options == null ? Set.of() : options;
    }
  }

  public static boolean isOptionAllowed(int roundId, int optionId) {
    if (roundId <= 0 || optionId <= 0) {
      return false;
    }
    return allowedOptions(roundId).contains(optionId);
  }

  public static boolean isOptionAllowed(Database db, int roundId, int optionId) {
    if (db == null || roundId <= 0 || optionId <= 0) {
      return false;
    }
    return allowedOptions(db, roundId).contains(optionId);
  }

  public static boolean isOptionAllowed(Connection conn, int roundId, int optionId)
      throws SQLException {
    if (roundId <= 0 || optionId <= 0) {
      return false;
    }
    if (conn == null) {
      return isOptionAllowed(roundId, optionId);
    }
    if (!TradeModels.tableExists(conn, "l007_betting_round_option")) {
      return false;
    }
    return queryDbWhitelistContains(conn, roundId, optionId);
  }

  public static boolean hasRoundWhitelistInTx(Connection conn, int roundId) throws SQLException {
    if (conn == null || roundId <= 0 || !TradeModels.tableExists(conn, "l007_betting_round_option")) {
      return false;
    }
    return hasDbWhitelistForRound(conn, roundId);
  }

  public static int requireAllowedOption(int roundId, int optionId) {
    if (!isOptionAllowed(roundId, optionId)) {
      throw new BusinessRejectionException(
          "Rejected illegal betting optionId=" + optionId + " for roundId=" + roundId);
    }
    return optionId;
  }

  public static int requireAllowedOption(Connection conn, int roundId, int optionId)
      throws SQLException {
    if (!isOptionAllowed(conn, roundId, optionId)) {
      throw new BusinessRejectionException(
          "Rejected illegal betting optionId=" + optionId + " for roundId=" + roundId);
    }
    return optionId;
  }

  public static int requireAllowedRawOptionU32(long rawU32, int roundId) {
    if (rawU32 <= 0L || rawU32 > Integer.MAX_VALUE) {
      throw new BusinessRejectionException(
          "Rejected malformed raw u32 optionId=" + rawU32 + " for roundId=" + roundId);
    }
    return requireAllowedOption(roundId, (int) rawU32);
  }

  public static int requireAllowedRawOptionU32(Connection conn, long rawU32, int roundId)
      throws SQLException {
    if (rawU32 <= 0L || rawU32 > Integer.MAX_VALUE) {
      throw new BusinessRejectionException(
          "Rejected malformed raw u32 optionId=" + rawU32 + " for roundId=" + roundId);
    }
    return requireAllowedOption(conn, roundId, (int) rawU32);
  }

  public static long normalizeMaxOddsBps(long maxOddsBps) {
    if (maxOddsBps <= 0L) {
      return DEFAULT_MAX_ODDS_BPS;
    }
    return maxOddsBps;
  }

  public static long computeDistributablePool(long totalPool, int feeBps) {
    if (totalPool <= 0L) {
      return 0L;
    }
    int safeFeeBps = Math.max(0, Math.min(MAX_FEE_BPS, feeBps));
    BigInteger total = BigInteger.valueOf(totalPool);
    BigInteger fee = total.multiply(BigInteger.valueOf(safeFeeBps)).divide(BIG_BPS_SCALE);
    return total.subtract(fee).longValueExact();
  }

  public static DisplayOddsQuote computeDisplayOdds(
      long totalPool, long optionPool, int feeBps, long maxOddsBps) {
    long safeMaxOdds = normalizeMaxOddsBps(maxOddsBps);
    long distributable = computeDistributablePool(totalPool, feeBps);
    if (distributable <= 0L || optionPool <= 0L) {
      return new DisplayOddsQuote(totalPool, optionPool, distributable, 0L, 0L, 0.0, false, true);
    }
    BigInteger uncappedBig =
        BigInteger.valueOf(distributable)
            .multiply(BIG_BPS_SCALE)
            .divide(BigInteger.valueOf(optionPool));
    BigInteger capBig = BigInteger.valueOf(safeMaxOdds);
    boolean capped = uncappedBig.compareTo(capBig) > 0;
    BigInteger cappedBig = capped ? capBig : uncappedBig;
    long uncappedBps = saturatingLong(uncappedBig);
    long cappedBps = cappedBig.longValueExact();
    double multiplier = (double) cappedBps / (double) ODDS_BPS_SCALE;
    return new DisplayOddsQuote(
        totalPool, optionPool, distributable, uncappedBps, cappedBps, multiplier, capped, true);
  }

  public static CappedPayoutQuote computeCappedTicketPayout(
      long stake, long distributablePool, long winningPool, long maxOddsBps) {
    long safeMaxOdds = normalizeMaxOddsBps(maxOddsBps);
    if (stake <= 0L || distributablePool <= 0L || winningPool <= 0L) {
      return new CappedPayoutQuote(stake, 0L, 0L, 0L, 0L, false, false);
    }
    BigInteger stakeBig = BigInteger.valueOf(stake);
    BigInteger uncappedBig =
        stakeBig
            .multiply(BigInteger.valueOf(distributablePool))
            .divide(BigInteger.valueOf(winningPool));
    BigInteger capLimitBig =
        stakeBig.multiply(BigInteger.valueOf(safeMaxOdds)).divide(BIG_BPS_SCALE);
    boolean capped = uncappedBig.compareTo(capLimitBig) > 0;
    BigInteger cappedBig = capped ? capLimitBig : uncappedBig;
    BigInteger overflowBig = capped ? uncappedBig.subtract(cappedBig) : BigInteger.ZERO;
    long uncapped = exactLong(uncappedBig, "Uncapped betting payout exceeds 64-bit range");
    long cappedPayout = exactLong(cappedBig, "Capped betting payout exceeds 64-bit range");
    long overflow = exactLong(overflowBig, "Odds cap overflow exceeds 64-bit range");
    long effectiveOddsBps =
        saturatingLong(cappedBig.multiply(BIG_BPS_SCALE).divide(stakeBig));
    boolean exceedsU32 = cappedPayout > U32_MAX_VALUE;
    return new CappedPayoutQuote(
        stake, uncapped, cappedPayout, overflow, effectiveOddsBps, capped, exceedsU32);
  }

  public static long clampForU32Display(long amount) {
    if (amount <= 0L) {
      return 0L;
    }
    return Math.min(U32_MAX_VALUE, amount);
  }

  private static Set<Integer> validateAndFreezeOptions(int roundId, Collection<Integer> options) {
    if (roundId <= 0) {
      throw new BusinessRejectionException("Invalid betting roundId: " + roundId);
    }
    if (options == null || options.isEmpty()) {
      throw new BusinessRejectionException("Betting round option whitelist must not be empty");
    }
    Set<Integer> normalized = new LinkedHashSet<>();
    for (Integer option : options) {
      if (option == null || option <= 0) {
        throw new BusinessRejectionException(
            "Betting round option must be positive: " + option);
      }
      normalized.add(option);
    }
    return Collections.unmodifiableSet(normalized);
  }

  private static boolean queryDbWhitelistContains(Connection conn, int roundId, int optionId)
      throws SQLException {
    String sql =
        "SELECT 1 FROM l007_betting_round_option WHERE round_id = ? AND option_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      ps.setInt(2, optionId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasDbWhitelistForRound(Connection conn, int roundId) throws SQLException {
    String sql = "SELECT 1 FROM l007_betting_round_option WHERE round_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long exactLong(BigInteger value, String errorMessage) {
    try {
      return value.longValueExact();
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException(errorMessage);
    }
  }

  private static long saturatingLong(BigInteger value) {
    if (value.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) >= 0) {
      return Long.MAX_VALUE;
    }
    return value.longValue();
  }
}
