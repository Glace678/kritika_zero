/* 【模块职责】让每次货币和物品转移具有可核对的借贷双方、同一流水号和真实余额。
 * 【上游入口与下游输出】交易、拍卖、点券、出售和强化服务传入已加锁连接；写 economy_double_entry_journal。
 * 【线程模型与不变量】仅在调用方的写事务内使用，不自行提交；单边分录、重复业务键、越界余额均不得入账。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增资金出口必须传入实际扣后余额，运行 ZenithLedgerRegression 和属性测试。
 */

package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class UnifiedGameLedgerRepository {
  private static final String ENTRY = """
      INSERT INTO economy_double_entry_journal
        (tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,
         delta_amount,reason_opcode,balance_after,pair_no,side)
      VALUES (?1,?2,?3,?4,?5,?6,-?7,?8,?9,?10,-1),
             (?1,?2,?3,?4,?5,?6, ?7,?8,?11,?10,1)
      """;
  private static final String SYSTEM_BALANCE = """
      INSERT INTO economy_system_account(account,asset,balance) VALUES(?,?,?)
      ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance
      RETURNING balance
      """;
  private final Connection connection;
  private final long txId;
  private final long timestamp;
  private final int opcode;
  private int pair;

  public static boolean enabled() {
    return !Boolean.getBoolean("jfzr.ledger.legacyFallback");
  }

  public static String player(long id) {
    if (id <= 0) {
      throw new BusinessRejectionException("Unknown character");
    }
    return "character:" + id;
  }

  public static String account(long accountId) {
    if (accountId <= 0) {
      throw new BusinessRejectionException("Unknown account");
    }
    return "account:" + accountId;
  }

  public static String item(String definition) {
    if (definition == null || definition.isBlank()) {
      throw new BusinessRejectionException("Missing item definition");
    }
    return "ITEM:" + definition;
  }

  public UnifiedGameLedgerRepository(Connection connection, int opcode, String key) throws SQLException {
    this.connection = connection;
    this.opcode = opcode;
    this.timestamp = System.currentTimeMillis();
    LedgerSchema.install(connection);
    String sql = """
        INSERT INTO economy_ledger_tx(timestamp_ms,reason_opcode,request_key)
        VALUES(?,?,?) RETURNING tx_id
        """;
    if (key != null && scalar(connection, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?", key) != 0) {
      throw new BusinessRejectionException("Duplicate settlement");
    }
    txId = scalar(connection, sql, timestamp, opcode, key);
  }

  public void transfer(
      String source, String sink, String asset, long uid, long units, long sourceAfter, long sinkAfter)
      throws SQLException {
    validateAccounts(source, sink);
    validateUnits(units);
    validateAsset(asset);
    int changes = update(connection, ENTRY, txId, timestamp, source, sink, asset, uid, units,
        opcode, sourceAfter, ++pair, sinkAfter);
    if (changes != 2) {
      throw new SQLException("Incomplete credit/debit pair");
    }
  }

  public void consume(long owner, String sink, String asset, long uid, long units, long remaining)
      throws SQLException {
    validateUnits(units);
    String sourceAccount = player(owner);
    String sinkAccount = systemAccount(sink);
    validateAccounts(sourceAccount, sinkAccount);
    validateAsset(asset);
    long total = systemDelta(sinkAccount, asset, units);
    transfer(sourceAccount, sinkAccount, asset, uid, units, remaining, total);
  }

  public void grant(long owner, String source, String asset, long uid, long units, long remaining)
      throws SQLException {
    validateUnits(units);
    String sourceAccount = systemAccount(source);
    String sinkAccount = player(owner);
    validateAccounts(sourceAccount, sinkAccount);
    validateAsset(asset);
    long total = systemDelta(sourceAccount, asset, Math.negateExact(units));
    transfer(sourceAccount, sinkAccount, asset, uid, units, total, remaining);
  }

  public void consumeAccount(long accountId, String sink, String asset, long units, long remaining)
      throws SQLException {
    String systemAccount = "system:" + sink;
    long total = scalar(connection, SYSTEM_BALANCE, systemAccount, asset, units);
    transfer(account(accountId), systemAccount, asset, 0L, units, remaining, total);
  }

  public void grantAccount(long accountId, String source, String asset, long units, long remaining)
      throws SQLException {
    String systemAccount = "system:" + source;
    long total = scalar(connection, SYSTEM_BALANCE, systemAccount, asset, -units);
    transfer(systemAccount, account(accountId), asset, 0L, units, total, remaining);
  }

  public void fee(String escrow, long units) throws SQLException {
    validateUnits(units);
    String account = "system:trade_fee";
    validateAccounts(escrow, account);
    long total = systemDelta(account, "DIA", units);
    transfer(escrow, account, "DIA", 0, units, 0, total);
  }

  public void forfeitToOrphanEscrow(String escrow, String asset, long units) throws SQLException {
    forfeitToOrphanEscrow(escrow, asset, 0L, units);
  }

  public void forfeitToOrphanEscrow(String escrow, String asset, long itemUid, long units)
      throws SQLException {
    validateUnits(units);
    String account = "system:orphan_escrow";
    validateAccounts(escrow, account);
    validateAsset(asset);
    long total = systemDelta(account, asset, units);
    transfer(escrow, account, asset, itemUid, units, 0, total);
  }

  public void remapEscrowUid(
      String escrowAccount, String ownerAccount, String asset, long oldUid, long newUid, int units)
      throws SQLException {
    validateAccounts(escrowAccount, ownerAccount);
    validateAsset(asset);
    validateUnits(units);
    if (oldUid == 0L || newUid == 0L || oldUid == newUid) {
      throw new BusinessRejectionException("Invalid UID remap");
    }
    String transit = "system:uid_remap";
    long transitAfter = systemDelta(transit, asset, units);
    transfer(escrowAccount, transit, asset, oldUid, units, 0L, transitAfter);
    int written = update(connection,
        "INSERT INTO economy_uid_split(child_uid,parent_uid,tx_id,units) VALUES(?,?,?,?)",
        newUid, oldUid, txId, units);
    if (written != 1) {
      throw new SQLException("Incomplete UID remap lineage");
    }
    long settledTransit = systemDelta(transit, asset, Math.negateExact((long) units));
    transfer(transit, ownerAccount, asset, newUid, units, settledTransit, units);
  }

  private static void validateUnits(long units) {
    if (units <= 0L || units > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid posting");
    }
  }

  private static void validateAccounts(String source, String sink) {
    if (source == null || source.isBlank() || sink == null || sink.isBlank() || source.equals(sink)) {
      throw new BusinessRejectionException("Invalid posting");
    }
  }

  private static void validateAsset(String asset) {
    if (asset == null || asset.isBlank()) {
      throw new BusinessRejectionException("Invalid posting");
    }
  }

  private static String systemAccount(String suffix) {
    if (suffix == null || suffix.isBlank()) {
      throw new BusinessRejectionException("Invalid posting");
    }
    return "system:" + suffix;
  }

  private long systemDelta(String account, String asset, long delta) throws SQLException {
    return scalar(connection, SYSTEM_BALANCE, account, asset, delta);
  }

  long split(long parent, int units) throws SQLException {
    if (txId > 0x0000FFFFFFFFFFFFL) {
      throw new BusinessRejectionException("Split UID space exhausted");
    }
    long child = 0x6000000000000000L | txId;
    StockIdentity.verify(connection, child, 0);
    int written = update(connection,
        "INSERT INTO economy_uid_split(child_uid,parent_uid,tx_id,units) VALUES(?,?,?,?)",
        child, parent, txId, units);
    if (written != 1) {
      throw new SQLException("Incomplete split lineage");
    }
    return child;
  }

  static int update(Connection connection, String sql, Object... parameters) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      bind(statement, parameters);
      return statement.executeUpdate();
    }
  }

  static long scalar(Connection connection, String sql, Object... parameters) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      bind(statement, parameters);
      try (var rows = statement.executeQuery()) {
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

  private static void bind(PreparedStatement statement, Object[] parameters) throws SQLException {
    for (int i = 0; i < parameters.length; i++) {
      statement.setObject(i + 1, parameters[i]);
    }
  }
}
