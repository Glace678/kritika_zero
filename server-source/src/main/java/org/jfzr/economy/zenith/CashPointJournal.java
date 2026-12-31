/* 【模块职责】维护点券与绑定点券的不可变复式子账本及懒加载表结构，隔离主账本版本。
 * 【上游入口与下游输出】主商城、P12 权益商城与直购扣款事务调用；写 economy_cash_* 不可变表。
 * 【线程模型与不变量】仅在调用方既有 BEGIN IMMEDIATE 写事务内执行；借贷互引与扣后余额必须配平。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不修改 LedgerSchema，改表或触发器须复测 ZenithLedgerRegression 篡改反例。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.update;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class CashPointJournal {
  public static final long DEFAULT_REPLAY_WINDOW_MS = 3_000L;
  private static final int MAX_REPLAY_ENTRIES = 1024;
  private static final int MAX_ACTOR_REPLAY_SLOTS = 16;
  private static final String CREATE_TX = """
      CREATE TABLE IF NOT EXISTS economy_cash_ledger_tx (
        tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
        reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
        request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
      ) STRICT
      """;

  private static final String CREATE_JOURNAL = """
      CREATE TABLE IF NOT EXISTS economy_cash_double_entry_journal (
        tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
        source_account TEXT NOT NULL, sink_account TEXT NOT NULL,
        asset_type TEXT NOT NULL,
        delta_amount INTEGER NOT NULL CHECK(delta_amount BETWEEN -2147483647 AND 2147483647),
        reason_opcode INTEGER NOT NULL, balance_after INTEGER NOT NULL,
        pair_no INTEGER NOT NULL CHECK(pair_no > 0),
        side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
        opposite INTEGER GENERATED ALWAYS AS (-delta_amount) STORED,
        PRIMARY KEY(tx_id,pair_no,side),
        CHECK(source_account <> sink_account),
        CHECK(asset_type IN ('CASH','BOUND_CASH')),
        CHECK((source_account GLOB 'account:[1-9]*' OR source_account GLOB 'system:?*')
              AND (sink_account GLOB 'account:[1-9]*' OR sink_account GLOB 'system:?*')),
        CHECK(balance_after>=0 OR (side<0 AND source_account GLOB 'system:*')
              OR (side>0 AND sink_account GLOB 'system:*')),
        FOREIGN KEY(tx_id,timestamp_ms,reason_opcode)
          REFERENCES economy_cash_ledger_tx(tx_id,timestamp_ms,reason_opcode),
        UNIQUE(tx_id,pair_no,source_account,sink_account,asset_type,delta_amount),
        FOREIGN KEY(tx_id,pair_no,source_account,sink_account,asset_type,opposite)
          REFERENCES economy_cash_double_entry_journal(
            tx_id,pair_no,source_account,sink_account,asset_type,delta_amount)
          DEFERRABLE INITIALLY DEFERRED
      ) STRICT, WITHOUT ROWID
      """;

  private static final String CREATE_SYSTEM_ACCOUNT = """
      CREATE TABLE IF NOT EXISTS economy_cash_system_account (
        account TEXT NOT NULL,
        asset TEXT NOT NULL CHECK(asset IN ('CASH','BOUND_CASH')),
        balance INTEGER NOT NULL,
        PRIMARY KEY(account,asset)
      ) STRICT, WITHOUT ROWID
      """;

  private static final String INSERT_TX = """
      INSERT INTO economy_cash_ledger_tx(timestamp_ms,reason_opcode,request_key)
      VALUES(?,?,?) ON CONFLICT(request_key) DO NOTHING RETURNING tx_id
      """;

  private static final String INSERT_PAIR = """
      INSERT INTO economy_cash_double_entry_journal
        (tx_id,timestamp_ms,source_account,sink_account,asset_type,
         delta_amount,reason_opcode,balance_after,pair_no,side)
      VALUES (?1,?2,?3,?4,?5,-?6,?7,?8,?9,-1),
             (?1,?2,?3,?4,?5, ?6,?7,?10,?9,1)
      """;

  private static final String SYSTEM_BALANCE = """
      INSERT INTO economy_cash_system_account(account,asset,balance) VALUES(?,?,?)
      ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance
      RETURNING balance
      """;

  private CashPointJournal() {}

  public static void consume(
      Connection connection,
      int opcode,
      String requestKey,
      long accountId,
      String sink,
      long cashCost,
      long boundCost,
      long cashAfter,
      long boundAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    validateArgs(opcode, accountId, sink, cashCost, boundCost, cashAfter, boundAfter);
    assertAccountBalances(connection, accountId, cashCost, boundCost, cashAfter, boundAfter);
    install(connection);
    long timestamp = System.currentTimeMillis();
    long txId = openTx(connection, timestamp, opcode, requestKey);
    String source = "account:" + accountId;
    String target = "system:" + sink;
    int pair = 0;
    if (cashCost > 0) {
      postLeg(connection, txId, timestamp, opcode, source, target, "CASH", cashCost, cashAfter, ++pair);
    }
    if (boundCost > 0) {
      postLeg(connection, txId, timestamp, opcode, source, target, "BOUND_CASH", boundCost, boundAfter, ++pair);
    }
  }

  public static void credit(
      Connection connection,
      int opcode,
      String requestKey,
      long accountId,
      String sourceSystem,
      long cashCredit,
      long boundCredit,
      long cashAfter,
      long boundAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    validateCreditArgs(opcode, accountId, sourceSystem, cashCredit, boundCredit, cashAfter, boundAfter);
    assertAccountBalances(connection, accountId, cashCredit, boundCredit, cashAfter, boundAfter);
    install(connection);
    long timestamp = System.currentTimeMillis();
    long txId = openTx(connection, timestamp, opcode, requestKey);
    String source = "system:" + sourceSystem;
    String target = "account:" + accountId;
    int pair = 0;
    if (cashCredit > 0) {
      postCreditLeg(connection, txId, timestamp, opcode, source, target, "CASH", cashCredit, cashAfter, ++pair);
    }
    if (boundCredit > 0) {
      postCreditLeg(
          connection, txId, timestamp, opcode, source, target, "BOUND_CASH", boundCredit, boundAfter, ++pair);
    }
  }

  private static void validateCreditArgs(
      int opcode,
      long accountId,
      String sourceSystem,
      long cashCredit,
      long boundCredit,
      long cashAfter,
      long boundAfter) {
    if (opcode < 1 || opcode > 65535 || accountId <= 0 || sourceSystem == null || sourceSystem.isBlank()) {
      throw new BusinessRejectionException("Invalid cash journal metadata");
    }
    if (cashCredit < 0 || boundCredit < 0 || (cashCredit == 0 && boundCredit == 0)
        || cashCredit > Integer.MAX_VALUE || boundCredit > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid cash journal credit amount");
    }
    if ((cashCredit > 0 && (cashAfter < 0 || cashAfter > Integer.MAX_VALUE))
        || (boundCredit > 0 && (boundAfter < 0 || boundAfter > Integer.MAX_VALUE))) {
      throw new BusinessRejectionException("Cash balance out of range after credit");
    }
  }

  private static void validateArgs(
      int opcode, long accountId, String sink, long cashCost, long boundCost, long cashAfter, long boundAfter) {
    if (opcode < 1 || opcode > 65535 || accountId <= 0 || sink == null || sink.isBlank()) {
      throw new BusinessRejectionException("Invalid cash journal metadata");
    }
    if (cashCost < 0 || boundCost < 0 || (cashCost == 0 && boundCost == 0)
        || cashCost > Integer.MAX_VALUE || boundCost > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid cash journal debit amount");
    }
    if ((cashCost > 0 && cashAfter < 0) || (boundCost > 0 && boundAfter < 0)) {
      throw new BusinessRejectionException("Negative cash balance after debit");
    }
  }

  private static void assertAccountBalances(
      Connection connection, long accountId, long cashCost, long boundCost, long cashAfter, long boundAfter)
      throws SQLException {
    if (cashCost > 0) {
      long matched = scalar(connection, """
          SELECT count(*) FROM account WHERE id=? AND typeof(cash_point)='integer' AND cash_point=?
          """, accountId, cashAfter);
      if (matched != 1) {
        throw new BusinessRejectionException("Cash point postcondition failed");
      }
    }
    if (boundCost > 0) {
      long matched = scalar(connection, """
          SELECT count(*) FROM account WHERE id=? AND typeof(bound_cash_point)='integer' AND bound_cash_point=?
          """, accountId, boundAfter);
      if (matched != 1) {
        throw new BusinessRejectionException("Bound cash point postcondition failed");
      }
    }
  }

  private static long openTx(Connection connection, long timestamp, int opcode, String requestKey)
      throws SQLException {
    if (requestKey != null
        && scalar(connection, "SELECT count(*) FROM economy_cash_ledger_tx WHERE request_key=?", requestKey) != 0) {
      throw new BusinessRejectionException("Duplicate cash settlement");
    }
    return scalar(connection, INSERT_TX, timestamp, opcode, requestKey);
  }

  private static void postLeg(
      Connection connection,
      long txId,
      long timestamp,
      int opcode,
      String source,
      String sink,
      String asset,
      long amount,
      long sourceAfter,
      int pair)
      throws SQLException {
    long sinkAfter = scalar(connection, SYSTEM_BALANCE, sink, asset, amount);
    int written = update(connection, INSERT_PAIR,
        txId, timestamp, source, sink, asset, amount, opcode, sourceAfter, pair, sinkAfter);
    if (written != 2) {
      throw new SQLException("Incomplete cash credit/debit pair");
    }
  }

  private static void postCreditLeg(
      Connection connection,
      long txId,
      long timestamp,
      int opcode,
      String source,
      String sink,
      String asset,
      long amount,
      long sinkAfter,
      int pair)
      throws SQLException {
    long sourceAfter = scalar(connection, SYSTEM_BALANCE, source, asset, -amount);
    int written = update(connection, INSERT_PAIR,
        txId, timestamp, source, sink, asset, amount, opcode, sourceAfter, pair, sinkAfter);
    if (written != 2) {
      throw new SQLException("Incomplete cash credit/debit pair");
    }
  }

  public static final class ReplayKeyWindow {
    private record SlotKey(String prefix, String actorKey, String scope, String fingerprint) {}

    private record Entry(String requestKey, long expiresAtMs) {}

    private final long windowMs;
    private final LongSupplier clockMs;
    private final ConcurrentHashMap<SlotKey, Entry> entries = new ConcurrentHashMap<>();

    public ReplayKeyWindow() {
      this(DEFAULT_REPLAY_WINDOW_MS, System::currentTimeMillis);
    }

    public ReplayKeyWindow(long windowMs, LongSupplier clockMs) {
      this.windowMs = Math.max(1L, windowMs);
      this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    }

    public String resolve(String prefix, String actorKey, String scope, String fingerprint) {
      long nowMs = this.clockMs.getAsLong();
      String safePrefix = prefix == null ? "" : prefix;
      String safeActorKey = actorKey == null ? "" : actorKey;
      String safeScope = scope == null ? "" : scope;
      String safeFingerprint = fingerprint == null ? "" : fingerprint;
      SlotKey slotKey = new SlotKey(safePrefix, safeActorKey, safeScope, safeFingerprint);
      if (!this.entries.containsKey(slotKey)) {
        if (this.entries.size() >= MAX_ACTOR_REPLAY_SLOTS) {
          evictActorOverflow(safePrefix, safeActorKey, slotKey, nowMs);
        }
        if (this.entries.size() >= MAX_REPLAY_ENTRIES) {
          evictGlobalOverflow(slotKey, nowMs);
        }
      }
      Entry active =
          this.entries.compute(
              slotKey,
              (id, previous) -> {
                if (previous != null && nowMs < previous.expiresAtMs()) {
                  return previous;
                }
                String key =
                    safePrefix + ":" + safeScope + ":" + safeActorKey + ":" + safeFingerprint + ":" + nowMs;
                return new Entry(key, nowMs + this.windowMs);
              });
      return active.requestKey();
    }

    private void evictActorOverflow(String prefix, String actorKey, SlotKey incoming, long nowMs) {
      int activeCount = 0;
      SlotKey oldestKey = null;
      Entry oldestEntry = null;
      for (var item : this.entries.entrySet()) {
        SlotKey key = item.getKey();
        if (!key.prefix().equals(prefix) || !key.actorKey().equals(actorKey) || key.equals(incoming)) {
          continue;
        }
        Entry value = item.getValue();
        if (nowMs >= value.expiresAtMs()) {
          this.entries.remove(key, value);
          continue;
        }
        activeCount++;
        if (oldestEntry == null || value.expiresAtMs() < oldestEntry.expiresAtMs()) {
          oldestKey = key;
          oldestEntry = value;
        }
      }
      if (activeCount >= MAX_ACTOR_REPLAY_SLOTS && oldestKey != null) {
        this.entries.remove(oldestKey, oldestEntry);
      }
    }

    private void evictGlobalOverflow(SlotKey incoming, long nowMs) {
      this.entries.entrySet().removeIf(entry -> nowMs >= entry.getValue().expiresAtMs());
      while (this.entries.size() >= MAX_REPLAY_ENTRIES) {
        SlotKey oldestKey = null;
        Entry oldestEntry = null;
        for (var item : this.entries.entrySet()) {
          SlotKey key = item.getKey();
          if (key.equals(incoming)) {
            continue;
          }
          Entry value = item.getValue();
          if (oldestEntry == null || value.expiresAtMs() < oldestEntry.expiresAtMs()) {
            oldestKey = key;
            oldestEntry = value;
          }
        }
        if (oldestKey == null) {
          break;
        }
        this.entries.remove(oldestKey, oldestEntry);
      }
    }
  }

  static void install(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      try (var rows = statement.executeQuery("PRAGMA foreign_keys")) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new SQLException("Cash ledger requires SQLite foreign keys");
        }
      }
      if (StockIdentity.table(connection, "economy_cash_double_entry_journal")) {
        return;
      }
      statement.execute(CREATE_TX);
      statement.execute(CREATE_JOURNAL);
      statement.execute(CREATE_SYSTEM_ACCOUNT);
      immutable(statement, "economy_cash_double_entry_journal",
          "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side");
      immutable(statement, "economy_cash_ledger_tx",
          "tx_id=NEW.tx_id OR request_key=NEW.request_key");
    }
  }

  private static void immutable(Statement statement, String table, String duplicate) throws SQLException {
    for (String action : new String[] {"UPDATE", "DELETE", "INSERT"}) {
      String guard = action.equals("INSERT")
          ? " WHEN EXISTS(SELECT 1 FROM " + table + " WHERE " + duplicate + ")"
          : "";
      String name = table + "_immutable_" + action;
      statement.execute("CREATE TRIGGER IF NOT EXISTS " + name + " BEFORE " + action + " ON " + table
          + guard + " BEGIN SELECT RAISE(ABORT,'Immutable economy record'); END");
    }
  }
}
