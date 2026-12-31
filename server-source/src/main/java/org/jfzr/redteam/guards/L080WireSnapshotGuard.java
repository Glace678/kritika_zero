/* 【模块职责】提供每会话回购视图串行锁、瞬时 SQLITE_BUSY 分类判断及事务内槽位元数据快照载体。
 * 【上游入口与下游输出】供 RebuyWire、TownShopSync、DisassembleSync、InventoryActionDao 与 P12TownConvenienceService 统一挂载，零侵入存量逻辑。
 * 【线程模型与不变量】每会话使用 WeakHashMap 绑定独立 ReentrantLock，释放会话无内存泄漏；快照只在活跃写事务内读取，杜绝跨连接 TOCTOU。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L080WireSnapshotGuardTest 与 BuyBackSellConsumeRaceTest，确保串行与降级语义不变。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.economy.DisassembleService;
import org.jfzr.feature.FeatureDb;
import org.jfzr.session.Session;

/**
 * Self-contained protocol & snapshot defense capsule for L080 red-team findings.
 *
 * <p>Addresses three sync-layer lifecycle gaps without touching existing production classes until
 * scheduled wiring:
 * <ol>
 *   <li>Per-session serialization of {@code RebuyWire.VIEW} publish/restore cycles.
 *   <li>Transient {@code SQLITE_BUSY}/{@code SQLITE_LOCKED} classification for graceful client
 *       degradation instead of uncaught {@link IllegalStateException}.
 *   <li>In-transaction metadata snapshot carriers for {@code DisassembleSync} and
 *       {@code TownShopSync} to eliminate cross-connection TOCTOU reads.
 * </ol>
 */
public final class L080WireSnapshotGuard {
  public static final String TRANSIENT_BUSY_PROMPT = "系统繁忙，请稍后重试。";

  private static final int SQLITE_BUSY_CODE = 5;
  private static final int SQLITE_LOCKED_CODE = 6;
  private static final int SQLITE_PRIMARY_MASK = 0xFF;

  private static final Map<Session, ReentrantLock> SESSION_REBUY_LOCKS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private L080WireSnapshotGuard() {}

  @FunctionalInterface
  public interface CheckedSupplier<T> {
    T get() throws Exception;
  }

  @FunctionalInterface
  public interface CheckedRunnable {
    void run() throws Exception;
  }

  /**
   * Metadata snapshot of an unequipped equipment slot captured inside an active write transaction
   * before {@code DisassembleService} consumes the row.
   */
  public record DisassembleSlotMeta(
      long instanceId, int tab, int slotIndex, String itemId, String grade, int stackCount) {
    public DisassembleSlotMeta {
      itemId = itemId == null ? "" : itemId;
      grade = grade == null ? "" : grade;
    }

    public DisassembleService.Slot slot() {
      return new DisassembleService.Slot(tab, slotIndex);
    }
  }

  /**
   * Post-deduction snapshot of a sold bag slot captured inside the same {@code BEGIN IMMEDIATE}
   * transaction as {@code TownShopSync.tradeInConnection}.
   */
  public record SoldSlotSnapshot(int tab, int slotIndex, FeatureDb.InvRow remainingOrNull) {
    public boolean isEmpty() {
      return remainingOrNull == null;
    }

    public Optional<FeatureDb.InvRow> remaining() {
      return Optional.ofNullable(remainingOrNull);
    }
  }

  /**
   * Serializes rebuy view mutations ({@code RebuyWire.publish}/{@code restore}/{@code clear}) per
   * {@link Session} so concurrent {@code 0xBF00} requests cannot interleave {@code VIEW} overwrites.
   */
  public static <T> T withSessionRebuyLock(Session session, CheckedSupplier<T> action)
      throws Exception {
    Objects.requireNonNull(session, "session");
    Objects.requireNonNull(action, "action");
    ReentrantLock lock = sessionLock(session);
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }

  /** Void overload of {@link #withSessionRebuyLock(Session, CheckedSupplier)}. */
  public static void withSessionRebuyLock(Session session, CheckedRunnable action)
      throws Exception {
    Objects.requireNonNull(action, "action");
    withSessionRebuyLock(
        session,
        () -> {
          action.run();
          return null;
        });
  }

  /** Returns the current lock entry count for diagnostics and GC/leak tests. */
  public static int trackedSessionLockCount() {
    synchronized (SESSION_REBUY_LOCKS) {
      return SESSION_REBUY_LOCKS.size();
    }
  }

  private static ReentrantLock sessionLock(Session session) {
    synchronized (SESSION_REBUY_LOCKS) {
      return SESSION_REBUY_LOCKS.computeIfAbsent(session, ignored -> new ReentrantLock());
    }
  }

  /**
   * Classifies whether {@code failure} (or any nested cause / suppressed exception) represents a
   * transient SQLite lock contention ({@code SQLITE_BUSY} / {@code SQLITE_LOCKED}) that should
   * degrade gracefully to a retryable user prompt rather than throwing an uncaught error.
   */
  public static boolean isTransientBusy(Throwable failure) {
    if (failure == null) {
      return false;
    }
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    return scanTransientBusy(failure, visited);
  }

  /** Returns the canonical client-facing prompt for transient busy degradation. */
  public static String transientBusyPrompt() {
    return TRANSIENT_BUSY_PROMPT;
  }

  private static boolean scanTransientBusy(Throwable current, Set<Throwable> visited) {
    if (current == null || !visited.add(current)) {
      return false;
    }
    if (matchesBusyDirectly(current)) {
      return true;
    }
    if (scanTransientBusy(current.getCause(), visited)) {
      return true;
    }
    for (Throwable suppressed : current.getSuppressed()) {
      if (scanTransientBusy(suppressed, visited)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesBusyDirectly(Throwable current) {
    if (current instanceof SQLException sqlEx && isBusySqlCode(sqlEx.getErrorCode())) {
      return true;
    }
    String message = current.getMessage();
    if (message == null || message.isBlank()) {
      return false;
    }
    String upper = message.toUpperCase(Locale.ROOT);
    return upper.contains("SQLITE_BUSY")
        || upper.contains("SQLITE_LOCKED")
        || upper.contains("DATABASE IS LOCKED")
        || upper.contains("DATABASE TABLE IS LOCKED")
        || upper.contains("DATABASE SCHEMA IS LOCKED");
  }

  private static boolean isBusySqlCode(int errorCode) {
    if (errorCode <= 0) {
      return false;
    }
    int primary = errorCode & SQLITE_PRIMARY_MASK;
    return primary == SQLITE_BUSY_CODE || primary == SQLITE_LOCKED_CODE;
  }

  /**
   * Captures slot metadata for the requested disassembly slots inside the active {@code BEGIN
   * IMMEDIATE} transaction, replacing cross-connection pre-reads in {@code DisassembleSync}.
   */
  public static Map<DisassembleService.Slot, DisassembleSlotMeta> captureDisassembleMetadataInTx(
      Connection txConnection, long owner, List<DisassembleService.Slot> slots)
      throws SQLException {
    Objects.requireNonNull(txConnection, "txConnection");
    Objects.requireNonNull(slots, "slots");
    if (owner <= 0 || slots.isEmpty()) {
      return Map.of();
    }
    Map<DisassembleService.Slot, DisassembleSlotMeta> snapshot = new HashMap<>();
    String sql =
        "SELECT id, item_id, COALESCE(grade, ''), stack_count FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0";
    try (PreparedStatement query = txConnection.prepareStatement(sql)) {
      for (DisassembleService.Slot slot : slots) {
        if (slot == null || slot.tab() < 0 || slot.index() < 0) {
          continue;
        }
        readDisassembleSlot(query, owner, slot, snapshot);
      }
    }
    return Map.copyOf(snapshot);
  }

  private static void readDisassembleSlot(
      PreparedStatement query,
      long owner,
      DisassembleService.Slot slot,
      Map<DisassembleService.Slot, DisassembleSlotMeta> out)
      throws SQLException {
    query.setLong(1, owner);
    query.setInt(2, slot.tab());
    query.setInt(3, slot.index());
    try (ResultSet rows = query.executeQuery()) {
      if (rows.next()) {
        out.put(
            slot,
            new DisassembleSlotMeta(
                rows.getLong(1),
                slot.tab(),
                slot.index(),
                rows.getString(2),
                rows.getString(3),
                rows.getInt(4)));
      }
    }
  }

  /**
   * Captures the remaining state of a sold inventory slot inside the active {@code BEGIN IMMEDIATE}
   * transaction, eliminating the post-commit cross-connection query in {@code TownShopSync}.
   */
  public static SoldSlotSnapshot captureSoldSlotInTx(
      Connection txConnection, long owner, int tab, int slotIndex) throws SQLException {
    Objects.requireNonNull(txConnection, "txConnection");
    if (owner <= 0 || tab < 0 || slotIndex < 0) {
      return new SoldSlotSnapshot(tab, slotIndex, null);
    }
    String sql =
        "SELECT id, item_row_id, item_id, stack_count, option_choice FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0 LIMIT 1";
    try (PreparedStatement query = txConnection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setInt(2, tab);
      query.setInt(3, slotIndex);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return new SoldSlotSnapshot(tab, slotIndex, null);
        }
        FeatureDb.InvRow remaining = FeatureDb.InvRow.fromBagResultSet(rows, tab, slotIndex);
        return new SoldSlotSnapshot(tab, slotIndex, remaining);
      }
    }
  }
}
