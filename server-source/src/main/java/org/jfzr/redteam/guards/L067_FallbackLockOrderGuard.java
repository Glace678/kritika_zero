// 【模块职责】为回退交易首次确认提供“先算有效 SHA-256 快照哈希、后持久化 LOCKED”的原子顺序守卫胶囊。
// 【上游入口与下游输出】供 TradeSettlements.handleFirstConfirm 解锁期接线调用；拒绝空/非法哈希或异常，阻止半写 LOCKED 落盘。
// 【线程模型与不变量】无状态纯函数，线程安全；仅当非空有效 64 位 SHA-256 哈希就绪且状态为 LOCKED 时才触发 persistFn。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整哈希校验或 fail-closed 规则后，执行 build.py 与 L067_FallbackLockTearFuzzTest 验证。

package org.jfzr.redteam.guards;

import java.sql.SQLException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12SocialService.TradeEscrowState;

/**
 * Zero-conflict guard capsule preventing in-memory vs. SQLite state tearing in
 * {@code TradeSettlements.handleFirstConfirm} when snapshot hashing fails.
 */
public final class L067_FallbackLockOrderGuard {
  public static final int SHA256_HEX_LENGTH = 64;
  public static final String LOCKED_STATUS = "LOCKED";

  private L067_FallbackLockOrderGuard() {}

  @FunctionalInterface
  public interface SnapshotHashSupplier {
    String compute() throws SQLException;
  }

  public record LockTransitionResult(
      boolean accepted,
      String snapshotHash,
      TradeEscrowState lockedState,
      String rejectionReason) {
    public static LockTransitionResult accepted(String snapshotHash, TradeEscrowState lockedState) {
      return new LockTransitionResult(true, snapshotHash, lockedState, "");
    }

    public static LockTransitionResult rejected(String reason) {
      return new LockTransitionResult(false, null, null, reason == null ? "rejected" : reason);
    }
  }

  /**
   * Returns {@code true} only when {@code snapshotHash} is a non-blank 64-character hexadecimal
   * SHA-256 digest string.
   */
  public static boolean isValidSnapshotHash(String snapshotHash) {
    if (snapshotHash == null || snapshotHash.isBlank() || snapshotHash.length() != SHA256_HEX_LENGTH) {
      return false;
    }
    for (int i = 0; i < SHA256_HEX_LENGTH; i++) {
      if (!isHexChar(snapshotHash.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Enforces strict "hash before persist" ordering for fallback trade lock transitions.
   *
   * <p>Immediately rejects {@code null}, blank, or malformed SHA-256 hashes without invoking
   * {@code lockFactory} or {@code persistFn}, guaranteeing SQLite {@code p12_trade_escrow} is never
   * polluted with a torn {@code LOCKED} row.
   */
  public static TradeEscrowState prepareLockTransition(
      String snapshotHash,
      Supplier<TradeEscrowState> lockFactory,
      Consumer<TradeEscrowState> persistFn) {
    if (lockFactory == null) {
      throw new IllegalArgumentException("lockFactory must not be null");
    }
    if (persistFn == null) {
      throw new IllegalArgumentException("persistFn must not be null");
    }
    if (!isValidSnapshotHash(snapshotHash)) {
      throw new IllegalStateException(
          "Refusing LOCKED persistence without a valid SHA-256 snapshot hash");
    }
    TradeEscrowState nextLocked = lockFactory.get();
    if (nextLocked == null || !LOCKED_STATUS.equals(nextLocked.status())) {
      String actual = nextLocked == null ? "null" : String.valueOf(nextLocked.status());
      throw new IllegalStateException(
          "Refusing LOCKED persistence for non-LOCKED state: " + actual);
    }
    persistFn.accept(nextLocked);
    return nextLocked;
  }

  /**
   * Executes snapshot hash computation and guarded {@code LOCKED} persistence with fail-closed
   * handling for {@code stateDao == null}, {@link BusinessRejectionException}, and
   * {@link SQLException}.
   */
  public static LockTransitionResult executeLockTransition(
      P12WaveStateDao stateDao,
      boolean requireStateDao,
      SnapshotHashSupplier hashSupplier,
      Supplier<TradeEscrowState> lockFactory,
      Consumer<TradeEscrowState> persistFn) {
    if (requireStateDao && stateDao == null) {
      return LockTransitionResult.rejected("stateDao is null");
    }
    if (hashSupplier == null || lockFactory == null || persistFn == null) {
      return LockTransitionResult.rejected("lock transition callback is null");
    }
    String snapshotHash;
    try {
      snapshotHash = hashSupplier.compute();
    } catch (BusinessRejectionException | SQLException failure) {
      return LockTransitionResult.rejected("snapshot hash failed: " + failure.getMessage());
    }
    if (!isValidSnapshotHash(snapshotHash)) {
      return LockTransitionResult.rejected("snapshot hash is null, blank, or invalid SHA-256");
    }
    try {
      TradeEscrowState locked = prepareLockTransition(snapshotHash, lockFactory, persistFn);
      return LockTransitionResult.accepted(snapshotHash, locked);
    } catch (IllegalStateException rejected) {
      return LockTransitionResult.rejected(rejected.getMessage());
    }
  }

  private static boolean isHexChar(char c) {
    boolean digit = c >= '0' && c <= '9';
    boolean lower = c >= 'a' && c <= 'f';
    boolean upper = c >= 'A' && c <= 'F';
    return digit || lower || upper;
  }
}
