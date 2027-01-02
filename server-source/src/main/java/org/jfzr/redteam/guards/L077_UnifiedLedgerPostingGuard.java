// 【职责】封装 UnifiedGameLedgerRepository 账号级过账前置校验、安全取反与同事务多拆单子 UID 编码守卫。
// 【上下游】供 UnifiedGameLedgerRepository.consumeAccount/grantAccount/split 1 行接线；依赖 StockIdentity 与 BusinessRejectionException。
// 【线程与不变量】完全无状态且零外部新依赖；非法入参零落库、防 Long.MIN_VALUE 补码溢出、splitSeq ∈ [0,4095] 唯一编码不撞键。
// 【验证入口】运行 org.jfzr.redteam.guards.L077_UnifiedLedgerPostingGuard 自检或 org.jfzr.redteam.race.L077_UnifiedLedgerGuardTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * Zero-conflict guard capsule for L077 UnifiedGameLedgerRepository defects:
 * 1) Validates accountId, units in [1, Integer.MAX_VALUE], non-blank suffix/asset, and computes
 *    negated delta via Math.negateExact before any economy_system_account write.
 * 2) Encodes intra-transaction split sequence [0, 4095] into bits 48..59 of split child UIDs.
 */
public final class L077_UnifiedLedgerPostingGuard {
  public static final long SPLIT_UID_PREFIX = 0x6000000000000000L;
  public static final long MAX_TX_ID = 0x0000FFFFFFFFFFFFL;
  public static final int MAX_SPLIT_SEQ = 4095;
  public static final int SPLIT_SEQ_SHIFT = 48;

  private static final String SYSTEM_BALANCE_SQL = """
      INSERT INTO economy_system_account(account,asset,balance) VALUES(?,?,?)
      ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance
      RETURNING balance
      """;
  private static final String INSERT_SPLIT_SQL =
      "INSERT INTO economy_uid_split(child_uid,parent_uid,tx_id,units) VALUES(?,?,?,?)";

  public record ValidatedAccountPosting(
      String accountRef,
      String systemAccount,
      String asset,
      long units,
      long negatedUnits) {}

  private L077_UnifiedLedgerPostingGuard() {}

  /**
   * Validates account-level ledger posting arguments before any database write.
   * Checks accountId > 0, units in [1, Integer.MAX_VALUE], non-blank suffix and asset,
   * and computes negatedUnits via Math.negateExact(units).
   */
  public static ValidatedAccountPosting validateAccountPosting(
      long accountId, String suffix, String asset, long units) {
    if (accountId <= 0L) {
      throw new BusinessRejectionException("Unknown account");
    }
    if (units <= 0L || units > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid posting");
    }
    if (suffix == null || suffix.isBlank()) {
      throw new BusinessRejectionException("Invalid posting");
    }
    if (asset == null || asset.isBlank()) {
      throw new BusinessRejectionException("Invalid posting");
    }
    String accountRef = UnifiedGameLedgerRepository.account(accountId);
    String systemAccount = "system:" + suffix;
    long negatedUnits = Math.negateExact(units);
    return new ValidatedAccountPosting(accountRef, systemAccount, asset, units, negatedUnits);
  }

  /**
   * Generates a unique positive 64-bit split child UID for (txId, splitSeq) by encoding
   * splitSeq in [0, 4095] into the unused 12 bits (bits 48..59) above the 48-bit txId.
   * For splitSeq == 0, the output is bit-identical to legacy (0x6000000000000000L | txId).
   */
  public static long nextSplitChildUid(long txId, int splitSeq) {
    if (txId <= 0L || txId > MAX_TX_ID) {
      throw new BusinessRejectionException("Split UID space exhausted");
    }
    if (splitSeq < 0 || splitSeq > MAX_SPLIT_SEQ) {
      throw new BusinessRejectionException("Split sequence exhausted: " + splitSeq);
    }
    return SPLIT_UID_PREFIX | (((long) splitSeq) << SPLIT_SEQ_SHIFT) | txId;
  }

  /**
   * Guarded account-level consume: validates all arguments before touching economy_system_account.
   */
  public static void consumeAccountGuarded(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      long accountId,
      String sink,
      String asset,
      long units,
      long remaining)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(ledger, "ledger");
    ValidatedAccountPosting posting = validateAccountPosting(accountId, sink, asset, units);
    long total = applySystemDelta(connection, posting.systemAccount(), posting.asset(), posting.units());
    ledger.transfer(
        posting.accountRef(), posting.systemAccount(), posting.asset(), 0L, posting.units(), remaining, total);
  }

  /**
   * Guarded account-level grant: validates all arguments and uses Math.negateExact before DB write.
   */
  public static void grantAccountGuarded(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      long accountId,
      String source,
      String asset,
      long units,
      long remaining)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(ledger, "ledger");
    ValidatedAccountPosting posting = validateAccountPosting(accountId, source, asset, units);
    long total = applySystemDelta(connection, posting.systemAccount(), posting.asset(), posting.negatedUnits());
    ledger.transfer(
        posting.systemAccount(), posting.accountRef(), posting.asset(), 0L, posting.units(), total, remaining);
  }

  /**
   * Guarded split lineage insertion supporting up to 4096 distinct splits within a single txId.
   */
  public static long splitGuarded(
      Connection connection, long txId, int splitSeq, long parentUid, int units) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (units <= 0) {
      throw new BusinessRejectionException("Invalid split units");
    }
    long child = nextSplitChildUid(txId, splitSeq);
    StockIdentity.verify(connection, child, 0);
    try (PreparedStatement stmt = connection.prepareStatement(INSERT_SPLIT_SQL)) {
      stmt.setLong(1, child);
      stmt.setLong(2, parentUid);
      stmt.setLong(3, txId);
      stmt.setInt(4, units);
      if (stmt.executeUpdate() != 1) {
        throw new SQLException("Incomplete split lineage");
      }
    }
    return child;
  }

  private static long applySystemDelta(
      Connection connection, String systemAccount, String asset, long delta) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SYSTEM_BALANCE_SQL)) {
      stmt.setString(1, systemAccount);
      stmt.setString(2, asset);
      stmt.setLong(3, delta);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Expected one ledger row");
        }
        long value = rows.getLong(1);
        if (rows.wasNull() || rows.next()) {
          throw new BusinessRejectionException("Missing or ambiguous ledger balance");
        }
        return value;
      }
    }
  }

  /**
   * Independent self-test covering validation bounds, Long.MIN_VALUE safety, and split UID encoding.
   */
  public static boolean selfTest() {
    verifyAccountPostingValidation();
    verifySplitChildUidEncoding();
    return true;
  }

  private static void verifyAccountPostingValidation() {
    ValidatedAccountPosting min = validateAccountPosting(1L, "stage_clear", "GOLD", 1L);
    check("account:1".equals(min.accountRef()), "accountRef must format as account:<id>");
    check("system:stage_clear".equals(min.systemAccount()), "systemAccount must format as system:<suffix>");
    check(min.units() == 1L && min.negatedUnits() == -1L, "units=1 negatedUnits=-1");

    ValidatedAccountPosting max =
        validateAccountPosting(42L, "cash_sink", "CASH_POINT", Integer.MAX_VALUE);
    check(max.negatedUnits() == -((long) Integer.MAX_VALUE), "MAX_VALUE negation exact");

    expectReject(() -> validateAccountPosting(0L, "sink", "GOLD", 10L), "accountId=0 rejected");
    expectReject(() -> validateAccountPosting(-5L, "sink", "GOLD", 10L), "accountId<0 rejected");
    expectReject(() -> validateAccountPosting(1L, "sink", "GOLD", 0L), "units=0 rejected");
    expectReject(() -> validateAccountPosting(1L, "sink", "GOLD", -500L), "units=-500 rejected");
    expectReject(
        () -> validateAccountPosting(1L, "sink", "GOLD", Long.MIN_VALUE), "units=Long.MIN_VALUE rejected");
    expectReject(
        () -> validateAccountPosting(1L, "sink", "GOLD", (long) Integer.MAX_VALUE + 1L),
        "units>INT_MAX rejected");
    expectReject(() -> validateAccountPosting(1L, null, "GOLD", 10L), "suffix=null rejected");
    expectReject(() -> validateAccountPosting(1L, "", "GOLD", 10L), "suffix empty rejected");
    expectReject(() -> validateAccountPosting(1L, "   \t", "GOLD", 10L), "suffix blank rejected");
    expectReject(() -> validateAccountPosting(1L, "sink", null, 10L), "asset=null rejected");
    expectReject(() -> validateAccountPosting(1L, "sink", "   ", 10L), "asset blank rejected");
  }

  private static void verifySplitChildUidEncoding() {
    long txId = 12345L;
    long seq0 = nextSplitChildUid(txId, 0);
    long seq1 = nextSplitChildUid(txId, 1);
    long seqMax = nextSplitChildUid(txId, MAX_SPLIT_SEQ);
    check(seq0 == (SPLIT_UID_PREFIX | txId), "splitSeq=0 must remain legacy-compatible");
    check(seq1 == (SPLIT_UID_PREFIX | (1L << SPLIT_SEQ_SHIFT) | txId), "splitSeq=1 encoded in bits 48..59");
    check(seqMax == (SPLIT_UID_PREFIX | (4095L << SPLIT_SEQ_SHIFT) | txId), "splitSeq=4095 encoded");
    check(seq0 != seq1 && seq1 != seqMax && seq0 > 0L && seqMax > 0L, "child UIDs distinct and positive");

    long maxTxUid = nextSplitChildUid(MAX_TX_ID, MAX_SPLIT_SEQ);
    check(maxTxUid == 0x6FFFFFFFFFFFFFFFL, "max txId + max splitSeq must equal 0x6FFFFFFFFFFFFFFFL");

    expectReject(() -> nextSplitChildUid(0L, 0), "txId=0 rejected");
    expectReject(() -> nextSplitChildUid(-1L, 0), "txId<0 rejected");
    expectReject(() -> nextSplitChildUid(MAX_TX_ID + 1L, 0), "txId>48bit rejected");
    expectReject(() -> nextSplitChildUid(txId, -1), "splitSeq=-1 rejected");
    expectReject(() -> nextSplitChildUid(txId, MAX_SPLIT_SEQ + 1), "splitSeq=4096 rejected");
  }

  private static void expectReject(Runnable action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L077_UnifiedLedgerPostingGuard selfTest failed: " + message);
    }
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L077_UnifiedLedgerPostingGuard.selfTest");
  }
}
