/* 【模块职责】在角色级并发锁与单笔 WriteTxn 内原子执行技能剥离、SP/AP 零误差返还、CAS 切职与新职业技能初始化。
 * 【上游入口与下游输出】上游转职券服务传入 Request，返回 Result 或抛出 Rejected；复用 AwakeningProgressionDao/SkillGrowthDao/SkillInstanceDao。
 * 【线程模型与不变量】先取 L003CharacterLockTable 租约再启 WriteTxn.withFiveSecondWait；任一步骤异常整笔回滚，杜绝脏写与双倍退点。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整事务顺序或校验逻辑后必须运行 L003SkillRefundAndConcurrencyTest 与既有回归。
 */

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jfzr.data.Database;
import org.jfzr.expansion.l003.L003SkillLedgerSupport.ClassTransition;
import org.jfzr.expansion.l003.L003SkillLedgerSupport.RefundSummary;
import org.jfzr.expansion.l003.L003SkillStateSupport.InitSummary;
import org.jfzr.expansion.l003.L003SkillStateSupport.StripSummary;
import org.jfzr.feature.WriteTxn;

public final class L003SkillMigrationEngine {
  public static final String CHANGE_KEY_PREFIX = "l003:voucher:";

  private final Database db;
  private final L003CharacterLockTable lockTable;
  private final long defaultLockTimeoutMs;

  public L003SkillMigrationEngine(Database db) {
    this(db, new L003CharacterLockTable(), 0L);
  }

  public L003SkillMigrationEngine(
      Database db, L003CharacterLockTable lockTable, long defaultLockTimeoutMs) {
    this.db = Objects.requireNonNull(db, "db");
    this.lockTable = Objects.requireNonNull(lockTable, "lockTable");
    if (defaultLockTimeoutMs < 0L) {
      throw new IllegalArgumentException("Negative defaultLockTimeoutMs: " + defaultLockTimeoutMs);
    }
    this.defaultLockTimeoutMs = defaultLockTimeoutMs;
  }

  public L003CharacterLockTable lockTable() {
    return lockTable;
  }

  public Result migrate(Request request) {
    return migrate(request, defaultLockTimeoutMs);
  }

  public Result migrate(Request request, long lockTimeoutMs) {
    Objects.requireNonNull(request, "request");
    validateRequestAndTimeout(request, lockTimeoutMs);
    L003CharacterLockTable.LockLease lease =
        lockTable.tryAcquire(request.characterId(), lockTimeoutMs);
    if (lease == null) {
      throw new Rejected(
          Reason.LOCK_BUSY,
          "Concurrent migration in progress for character " + request.characterId());
    }
    try (lease) {
      return executeAtomic(request);
    }
  }

  /**
   * Executes skill migration inside an existing caller-managed {@link WriteTxn} connection
   * (for example inside {@code L003SafeZoneGate.executeGuarded}) to avoid nested SQLite write-lock
   * self-deadlock ({@code SQLITE_BUSY}). Caller owns transaction commit/rollback and connection
   * lifecycle.
   */
  public Result migrateInTxn(Connection conn, Request request) {
    return migrateInTxn(conn, request, defaultLockTimeoutMs);
  }

  public Result migrateInTxn(Connection conn, Request request, long lockTimeoutMs) {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(request, "request");
    validateRequestAndTimeout(request, lockTimeoutMs);
    L003CharacterLockTable.LockLease lease =
        lockTable.tryAcquire(request.characterId(), lockTimeoutMs);
    if (lease == null) {
      throw new Rejected(
          Reason.LOCK_BUSY,
          "Concurrent migration in progress for character " + request.characterId());
    }
    try (lease) {
      return executeInTxn(conn, request);
    }
  }

  private static void validateRequestAndTimeout(Request request, long lockTimeoutMs) {
    if (request.characterId() <= 0L) {
      throw new Rejected(Reason.INVALID_REQUEST, "Invalid characterId: " + request.characterId());
    }
    if (lockTimeoutMs < 0L) {
      throw new Rejected(Reason.INVALID_REQUEST, "Negative lockTimeoutMs: " + lockTimeoutMs);
    }
  }

  private Result executeAtomic(Request request) {
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      Result result = executeInTxn(conn, request);
      txn.commit();
      return result;
    } catch (Rejected rejected) {
      throw rejected;
    } catch (Exception failure) {
      throw new IllegalStateException("L003 atomic skill migration failed", failure);
    }
  }

  private Result executeInTxn(Connection conn, Request request) {
    String changeKey = resolveChangeKey(request.voucherUid());
    try {
      ClassTransition transition = L003SkillLedgerSupport.validateAndLoadTransition(conn, request);
      L003SkillLedgerSupport.ensureChangeKeyUnused(conn, request.characterId(), changeKey);
      L003SkillLedgerSupport.debitVoucherIfPresent(
          conn, request.characterId(), request.voucherInventoryId());
      RefundSummary refund =
          L003SkillLedgerSupport.refundLedgerSpAndAp(conn, request.characterId());
      StripSummary stripped =
          L003SkillStateSupport.stripOldSkillsAndInvalidQuickSlots(
              conn, request.characterId(), transition.newClassCode());
      long resetMarkLastId =
          L003SkillStateSupport.casUpdateClassAndAdvanceWatermark(
              conn, transition, request.characterId(), changeKey, refund.highestSpendingId());
      InitSummary initialized =
          L003SkillStateSupport.initializeNewClassSkills(
              conn, transition, request.characterId(), changeKey);
      return new Result(
          request.characterId(),
          transition.oldClassId(),
          transition.oldClassCode(),
          transition.newClassId(),
          transition.newClassCode(),
          changeKey,
          refund.spBefore(),
          refund.spRefunded(),
          refund.spAfter(),
          refund.apBefore(),
          refund.apRefunded(),
          refund.apAfter(),
          resetMarkLastId,
          stripped.removedSkills(),
          initialized.grantedSkills(),
          initialized.protocolSkillOids(),
          stripped.clearedItemQuickSlots());
    } catch (Rejected rejected) {
      throw rejected;
    } catch (Exception failure) {
      throw new IllegalStateException("L003 atomic skill migration failed", failure);
    }
  }

  private static String resolveChangeKey(String voucherUid) {
    if (voucherUid == null || voucherUid.isBlank()) {
      return CHANGE_KEY_PREFIX + UUID.randomUUID();
    }
    String trimmed = voucherUid.trim();
    return trimmed.startsWith(CHANGE_KEY_PREFIX) ? trimmed : CHANGE_KEY_PREFIX + trimmed;
  }

  public record Request(
      long characterId,
      int expectedOldClassId,
      int targetClassId,
      Long voucherInventoryId,
      String voucherUid) {}

  public record Result(
      long characterId,
      int oldClassId,
      String oldClassCode,
      int newClassId,
      String newClassCode,
      String changeRecordKey,
      int spBefore,
      int spRefunded,
      int spAfter,
      int apBefore,
      int apRefunded,
      int apAfter,
      long resetMarkLastId,
      List<String> removedSkills,
      List<String> grantedSkills,
      Map<String, Long> protocolSkillOids,
      int clearedItemQuickSlots) {}

  public enum Reason {
    LOCK_BUSY,
    INVALID_REQUEST,
    CLASS_MISMATCH,
    VOUCHER_UNAVAILABLE,
    DUPLICATE_VOUCHER_UID,
    INVALID_CLASS_TRANSITION
  }

  public static final class Rejected extends RuntimeException {
    private final Reason reason;

    public Rejected(Reason reason, String message) {
      super(message);
      this.reason = Objects.requireNonNull(reason, "reason");
    }

    public Reason reason() {
      return reason;
    }
  }
}
