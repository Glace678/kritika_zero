// 【职责】为在线 0x3356 买断硬拦截提供基于请求/事务上下文的单次审计去重门控，阻断 WriteTxn.onRollback 与外层 catch 双写。
// 【上下游】供 AuctionMarket.registerHardBlockAuditIfPresent 与 Phase9Expansion.executeMarketTrade 接入；下游写入 P12MarketAudit。
// 【线程与不变量】线程封闭作用域结合弱引用异常身份表，确保同一硬拦截异常（含 BusinessRejectionException 包装）至多落库 1 条 blocked=1 记录；DB 写失败时释放占坑不吞错。
// 【验证入口】运行 org.jfzr.redteam.guards.L077_OnlineAuditDedupGuard 自检或 org.jfzr.redteam.race.L077_OnlineAuditDoubleWriteTest 回归。

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict guard capsule for L077: guarantees at-most-once {@code blocked=1} audit
 * persistence when online {@code 0x3356} buyout hard-blocks propagate across {@link WriteTxn}
 * rollback callbacks and outer catch layers.
 */
public final class L077_OnlineAuditDedupGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L077_OnlineAuditDedupGuard.class);
  private static final int MAX_UNWRAP_DEPTH = 16;
  private static final ThreadLocal<DedupContext> ACTIVE_SCOPE = new ThreadLocal<>();
  private static final Set<Throwable> RECORDED_INSTANCES =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

  @FunctionalInterface
  public interface CheckedAction<T> {
    T execute() throws Exception;
  }

  private record AuditKey(
      String eventType,
      String channel,
      long refId,
      long sellerId,
      long buyerId,
      String itemId,
      long unitPrice,
      long referencePrice) {}

  private static final class DedupContext {
    private final DedupContext parent;
    private final Set<Throwable> seenRoots = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<AuditKey> seenKeys = new HashSet<>();

    private DedupContext(DedupContext parent) {
      this.parent = parent;
    }
  }

  /** Request/transaction-scoped deduplication handle; always close via try-with-resources. */
  public static final class DedupScope implements AutoCloseable {
    private final DedupContext context;
    private boolean closed;

    private DedupScope(DedupContext context) {
      this.context = context;
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      if (ACTIVE_SCOPE.get() == context) {
        if (context.parent == null) {
          ACTIVE_SCOPE.remove();
        } else {
          ACTIVE_SCOPE.set(context.parent);
        }
      }
    }
  }

  private L077_OnlineAuditDedupGuard() {}

  /** Opens a thread-local request/transaction deduplication scope (supports nesting). */
  public static DedupScope openScope() {
    DedupContext ctx = new DedupContext(ACTIVE_SCOPE.get());
    ACTIVE_SCOPE.set(ctx);
    return new DedupScope(ctx);
  }

  /**
   * Executes an online market action inside a deduplication scope and persists a hard-block audit
   * row at most once if the inner path did not already persist it.
   */
  public static <T> T executeWithDedupAudit(Database db, CheckedAction<T> action) throws Exception {
    return executeWithDedupAudit(db, action, System.currentTimeMillis());
  }

  public static <T> T executeWithDedupAudit(Database db, CheckedAction<T> action, long nowMillis)
      throws Exception {
    if (action == null) {
      throw new IllegalArgumentException("action must not be null");
    }
    try (DedupScope ignored = openScope()) {
      return action.execute();
    } catch (Exception failure) {
      recordOnceOnHardBlock(db, failure, nowMillis);
      throw failure;
    }
  }

  /**
   * Unwraps wrapper exceptions (e.g. {@link BusinessRejectionException} or
   * {@link IllegalArgumentException}) to locate the root hard-block audit exception.
   */
  public static Throwable unwrapHardBlock(Throwable failure) {
    Throwable cursor = failure;
    for (int depth = 0; cursor != null && depth < MAX_UNWRAP_DEPTH; depth++) {
      if (cursor instanceof P12MarketAudit.SameAccountTradeException
          || cursor instanceof P12MarketAudit.AbnormalPriceBlockedException) {
        return cursor;
      }
      Throwable next = cursor.getCause();
      if (next == cursor) {
        return null;
      }
      cursor = next;
    }
    return null;
  }

  /**
   * Registers a post-rollback callback on the active {@link WriteTxn} that persists the hard-block
   * audit row at most once after SQLite {@code ROLLBACK} completes.
   */
  public static boolean registerRollbackAuditOnce(Throwable failure, long nowMillis) {
    Throwable root = unwrapHardBlock(failure);
    if (root == null) {
      return false;
    }
    return WriteTxn.onRollback(conn -> recordOnceOnHardBlock(conn, root, nowMillis));
  }

  /**
   * Persists a {@code blocked=1} audit row on {@code conn} at most once for the given hard-block
   * exception within the active request scope and exception lifetime.
   */
  public static boolean recordOnceOnHardBlock(Connection conn, Throwable failure, long nowMillis)
      throws SQLException {
    Throwable root = unwrapHardBlock(failure);
    if (conn == null || root == null) {
      return false;
    }
    AuditKey key = auditKeyOf(root);
    if (!tryClaim(root, key)) {
      return false;
    }
    try {
      persistInConnection(conn, root, nowMillis);
      return true;
    } catch (SQLException | RuntimeException ex) {
      releaseClaim(root, key);
      throw ex;
    }
  }

  /** Persists a {@code blocked=1} audit row out-of-transaction on {@code db} at most once. */
  public static boolean recordOnceOnHardBlock(Database db, Throwable failure) {
    return recordOnceOnHardBlock(db, failure, System.currentTimeMillis());
  }

  public static boolean recordOnceOnHardBlock(Database db, Throwable failure, long nowMillis) {
    Throwable root = unwrapHardBlock(failure);
    if (db == null || root == null) {
      return false;
    }
    AuditKey key = auditKeyOf(root);
    if (!tryClaim(root, key)) {
      return false;
    }
    try {
      TradeModels.runImmediate(
          db,
          conn -> {
            persistInConnection(conn, root, nowMillis);
            return null;
          });
      return true;
    } catch (Exception ex) {
      releaseClaim(root, key);
      LOG.warn("[L077-audit-dedup] Failed to persist deduplicated audit row: {}", ex.getMessage());
      return false;
    }
  }

  private static void persistInConnection(Connection conn, Throwable root, long nowMillis)
      throws SQLException {
    if (root instanceof P12MarketAudit.SameAccountTradeException blocked) {
      P12MarketAudit.recordAuditEventInTx(
          conn,
          "SAME_ACCOUNT_BLOCK",
          blocked.channel(),
          blocked.refId(),
          blocked.sellerId(),
          blocked.buyerId(),
          "",
          0L,
          0L,
          0.0,
          true,
          "same-account online auction blocked",
          nowMillis);
      return;
    }
    if (root instanceof P12MarketAudit.AbnormalPriceBlockedException blocked) {
      P12MarketAudit.recordAuditEventInTx(
          conn,
          "ABNORMAL_PRICE",
          blocked.channel(),
          blocked.refId(),
          blocked.sellerId(),
          blocked.buyerId(),
          blocked.itemId(),
          blocked.unitPrice(),
          blocked.referencePrice(),
          blocked.deviationRatio(),
          true,
          "hard-blocked by price deviation threshold",
          nowMillis);
    }
  }

  private static AuditKey auditKeyOf(Throwable root) {
    if (root instanceof P12MarketAudit.SameAccountTradeException blocked) {
      return new AuditKey(
          "SAME_ACCOUNT_BLOCK",
          blocked.channel(),
          blocked.refId(),
          blocked.sellerId(),
          blocked.buyerId(),
          "",
          0L,
          0L);
    }
    P12MarketAudit.AbnormalPriceBlockedException abnormal =
        (P12MarketAudit.AbnormalPriceBlockedException) root;
    return new AuditKey(
        "ABNORMAL_PRICE",
        abnormal.channel(),
        abnormal.refId(),
        abnormal.sellerId(),
        abnormal.buyerId(),
        abnormal.itemId(),
        abnormal.unitPrice(),
        abnormal.referencePrice());
  }

  private static boolean tryClaim(Throwable root, AuditKey key) {
    DedupContext ctx = ACTIVE_SCOPE.get();
    if (ctx != null && (ctx.seenRoots.contains(root) || ctx.seenKeys.contains(key))) {
      return false;
    }
    if (!RECORDED_INSTANCES.add(root)) {
      return false;
    }
    if (ctx != null) {
      ctx.seenRoots.add(root);
      ctx.seenKeys.add(key);
    }
    return true;
  }

  private static void releaseClaim(Throwable root, AuditKey key) {
    RECORDED_INSTANCES.remove(root);
    DedupContext ctx = ACTIVE_SCOPE.get();
    if (ctx != null) {
      ctx.seenRoots.remove(root);
      ctx.seenKeys.remove(key);
    }
  }

  /** Standalone self-test validating multi-layer dedup, BusinessRejectionException unwrap, and scope isolation. */
  public static boolean selfTest() {
    Path tempDir = null;
    try {
      tempDir = Files.createTempDirectory("l077-audit-dedup-selftest-");
      try (Database db = new Database(tempDir.resolve("selftest.db").toString(), SoloBalance.VANILLA)) {
        TradeModels.runImmediate(db, conn -> {
          P12MarketAudit.ensureAuditSchema(conn);
          return null;
        });
        verifyRollbackAndOuterCatchDedup(db);
        verifyWrappedBusinessRejectionDedup(db);
        verifySeparateRequestsNotSuppressed(db);
      }
      return true;
    } catch (Exception ex) {
      throw new IllegalStateException("L077_OnlineAuditDedupGuard.selfTest failed", ex);
    } finally {
      deleteTempDir(tempDir);
    }
  }

  private static void verifyRollbackAndOuterCatchDedup(Database db) throws Exception {
    var sameAcc = new P12MarketAudit.SameAccountTradeException("AUCTION_BUYOUT", 1001L, 101L, 102L);
    try {
      executeWithDedupAudit(db, () -> {
        try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
          registerRollbackAuditOnce(sameAcc, 5_000L);
          throw sameAcc;
        }
      }, 5_000L);
      throw new AssertionError("Expected SameAccountTradeException");
    } catch (P12MarketAudit.SameAccountTradeException expected) {
      check(!recordOnceOnHardBlock(db, expected, 5_001L), "third catch layer must be deduped");
    }
    check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_BUYOUT", 1001L) == 1L,
        "rollback + outer catch must persist exactly 1 row");
  }

  private static void verifyWrappedBusinessRejectionDedup(Database db) throws Exception {
    var abnormal = new P12MarketAudit.AbnormalPriceBlockedException(
        "AUCTION_ESCROW", 2002L, 101L, 201L, "Material_Ore_01", 20_000L, 200L, 100.0);
    var biz = new BusinessRejectionException("escrow hard-blocked");
    biz.initCause(abnormal);
    var outer = new IllegalArgumentException("Auction settlement refused", biz);
    check(unwrapHardBlock(outer) == abnormal, "unwrapHardBlock must penetrate BusinessRejectionException");
    try {
      executeWithDedupAudit(db, () -> {
        try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
          registerRollbackAuditOnce(biz, 6_000L);
          throw outer;
        }
      }, 6_000L);
      throw new AssertionError("Expected IllegalArgumentException");
    } catch (IllegalArgumentException expected) {
      check(!recordOnceOnHardBlock(db, expected, 6_001L), "wrapped re-catch must be deduped");
    }
    check(countAudit(db, "ABNORMAL_PRICE", "AUCTION_ESCROW", 2002L) == 1L,
        "wrapped BusinessRejectionException must persist exactly 1 row");
  }

  private static void verifySeparateRequestsNotSuppressed(Database db) throws Exception {
    for (int i = 0; i < 2; i++) {
      var ex = new P12MarketAudit.SameAccountTradeException("AUCTION_LEGACY", 3003L, 101L, 102L);
      try {
        executeWithDedupAudit(db, () -> {
          throw ex;
        }, 7_000L + i);
      } catch (P12MarketAudit.SameAccountTradeException ignored) {
        // expected in self-test
      }
    }
    check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_LEGACY", 3003L) == 2L,
        "separate requests must each persist 1 audit row");
    check(!recordOnceOnHardBlock(db, new IllegalArgumentException("unrelated")),
        "unrelated exception must return false");
  }

  private static long countAudit(Database db, String eventType, String channel, long refId)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_market_audit_log "
            + "WHERE event_type=? AND channel=? AND ref_id=? AND blocked=1";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, eventType);
      ps.setString(2, channel);
      ps.setLong(3, refId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTempDir(Path dir) {
    if (dir == null) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("L077_OnlineAuditDedupGuard selfTest failed: " + message);
    }
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L077_OnlineAuditDedupGuard.selfTest");
  }
}
