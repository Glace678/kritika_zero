// 【模块职责】适配 c76e293b7 的零冲突 L093 事务中段混沌与崩溃恢复 R2 回归套件（7 条核心写路径全量逐语句注入 + ReproA1/A2–ReproE3 缺陷与孤儿尸检）。
// 【上游入口与下游输出】独立 main 入口执行，测试层 ChaosJdbcDriver 代理拦截 JDBC 连接，输出结构化 JSON 摘要与退出码。
// 【线程模型与不变量】每次运行独占临时目录并在结束后清理；每次故障后丢弃内存对象重开连接验尸，严禁修改存量文件或真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整夹具列后运行 javac --release 21 -Xlint:all -Werror 与全量 7 路径实跑验收，详见 docs/redteam_audit/L093_exploit_dossier.md。

package org.jfzr.loadlab;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.economy.BankService;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard.EscrowMemorySnapshot;
import org.jfzr.redteam.guards.L093_P12TradeEscrowGuard.ReconciliationReport;
import org.jfzr.redteam.guards.L093_SaveGuardianAutopsyGuard;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class L093_ChaosMidTxCrashRecoveryR2Test {
  private static final long FIXED_NOW_SEC = 1_800_000_000L;
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(FIXED_NOW_SEC), ZoneOffset.UTC);

  private static final Set<String> REQUIRED_ITEM_INFO_COLUMNS =
      Set.of(
          "row_id",
          "Id",
          "InventoryTab",
          "BindType",
          "MarketCategory",
          "ItemLevel",
          "Grade",
          "MaxStackCount",
          "MaxPossessionLimit",
          "EquipInfo_MaxDurability",
          "EquipInfo_EquipPart",
          "EnhanceInfo_Enable",
          "src_file",
          "EquipInfo_Status_key",
          "EquipInfo_Status_value",
          "EquipInfo_BaseStatusId");

  private static final List<String> REQUIRED_EQUIP_META_TABLES =
      List.of(
          "item_detail",
          "equipment_level_status",
          "item_status_by_level",
          "equipment_instance_status");

  enum FaultMode {
    SQLITE_IOERR,
    SQLITE_BUSY,
    SIMULATED_CRASH
  }

  static final class SimulatedCrashError extends Error {
    private static final long serialVersionUID = 1L;

    SimulatedCrashError(String message) {
      super(message);
    }
  }

  // ==================== Test-Layer Chaos JDBC Driver (Zero Production Edits) ====================

  static final class ChaosJdbcDriver implements Driver {
    private static Driver realSqliteDriver;
    private static ChaosJdbcDriver installed;

    private volatile boolean armed;
    private volatile String targetDbPath;
    private volatile boolean dryRun;
    private volatile int targetK;
    private volatile FaultMode faultMode;
    private volatile String failOnSqlSubstring;
    private volatile FaultMode substringFaultMode;
    private volatile boolean persistentSubstringFault;
    private volatile boolean interceptRollback;
    private volatile int sqlCounter;
    private volatile boolean faultFired;
    private final List<String> recordedSqls = Collections.synchronizedList(new ArrayList<>());

    static synchronized ChaosJdbcDriver install() throws Exception {
      if (installed != null) {
        return installed;
      }
      Class.forName("org.sqlite.JDBC");
      List<Driver> sqliteDrivers = new ArrayList<>();
      Enumeration<Driver> drivers = DriverManager.getDrivers();
      while (drivers.hasMoreElements()) {
        Driver d = drivers.nextElement();
        if (d.getClass().getName().equals("org.sqlite.JDBC")) {
          sqliteDrivers.add(d);
        }
      }
      if (sqliteDrivers.isEmpty()) {
        throw new IllegalStateException("org.sqlite.JDBC driver not found in DriverManager");
      }
      realSqliteDriver = sqliteDrivers.getFirst();
      for (Driver d : sqliteDrivers) {
        DriverManager.deregisterDriver(d);
      }
      installed = new ChaosJdbcDriver();
      DriverManager.registerDriver(installed);
      return installed;
    }

    static synchronized void uninstall() {
      if (installed == null) {
        return;
      }
      try {
        DriverManager.deregisterDriver(installed);
      } catch (SQLException ignored) {
      }
      if (realSqliteDriver != null) {
        try {
          DriverManager.registerDriver(realSqliteDriver);
        } catch (SQLException ignored) {
        }
      }
      installed = null;
    }

    void armDryRun(Path dbFile) {
      recordedSqls.clear();
      this.targetDbPath = dbFile.toAbsolutePath().normalize().toString();
      this.dryRun = true;
      this.targetK = -1;
      this.faultMode = null;
      this.failOnSqlSubstring = null;
      this.substringFaultMode = null;
      this.persistentSubstringFault = false;
      this.interceptRollback = false;
      this.sqlCounter = 0;
      this.faultFired = false;
      this.armed = true;
    }

    void armInject(Path dbFile, int k, FaultMode mode) {
      recordedSqls.clear();
      this.targetDbPath = dbFile.toAbsolutePath().normalize().toString();
      this.dryRun = false;
      this.targetK = k;
      this.faultMode = mode;
      this.failOnSqlSubstring = null;
      this.substringFaultMode = null;
      this.persistentSubstringFault = false;
      this.interceptRollback = false;
      this.sqlCounter = 0;
      this.faultFired = false;
      this.armed = true;
    }

    void armSubstring(
        Path dbFile, String sqlSubstr, FaultMode mode, boolean includeRollback, boolean persistent) {
      recordedSqls.clear();
      this.targetDbPath = dbFile.toAbsolutePath().normalize().toString();
      this.dryRun = false;
      this.targetK = -1;
      this.faultMode = null;
      this.failOnSqlSubstring = sqlSubstr;
      this.substringFaultMode = mode;
      this.persistentSubstringFault = persistent;
      this.interceptRollback = includeRollback;
      this.sqlCounter = 0;
      this.faultFired = false;
      this.armed = true;
    }

    void disarm() {
      this.armed = false;
      this.targetDbPath = null;
      this.failOnSqlSubstring = null;
      this.persistentSubstringFault = false;
    }

    boolean wasFaultFired() {
      return faultFired;
    }

    List<String> recordedSqls() {
      synchronized (recordedSqls) {
        return new ArrayList<>(recordedSqls);
      }
    }

    static Connection openRaw(Path dbFile) throws SQLException {
      Properties props = new Properties();
      props.setProperty("foreign_keys", "true");
      props.setProperty("busy_timeout", "5000");
      return realSqliteDriver.connect("jdbc:sqlite:" + dbFile.toAbsolutePath().normalize(), props);
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
      if (!acceptsURL(url)) {
        return null;
      }
      Connection raw = realSqliteDriver.connect(url, info);
      if (raw == null) {
        return null;
      }
      String armedPath = this.targetDbPath;
      if (!armed || armedPath == null || !urlMatchesPath(url, armedPath)) {
        return raw;
      }
      return wrapConnection(raw);
    }

    private static boolean urlMatchesPath(String url, String targetPath) {
      if (url == null) {
        return false;
      }
      String normalizedUrl = url.replace('\\', '/');
      String normalizedTarget = targetPath.replace('\\', '/');
      return normalizedUrl.contains(normalizedTarget);
    }

    private Connection wrapConnection(Connection physical) {
      return (Connection)
          Proxy.newProxyInstance(
              ChaosJdbcDriver.class.getClassLoader(),
              new Class<?>[] {Connection.class},
              new ConnectionHandler(physical));
    }

    private void onBeforeSql(Connection physical, String sql) throws SQLException {
      if (!armed) {
        return;
      }
      String trimmed = sql == null ? "" : sql.stripLeading();
      String upper = trimmed.toUpperCase(Locale.ROOT);
      if (!interceptRollback && upper.startsWith("ROLLBACK")) {
        return;
      }
      if (dryRun) {
        sqlCounter++;
        recordedSqls.add(compactSql(trimmed));
        return;
      }
      String substr = this.failOnSqlSubstring;
      if (substr != null) {
        if ((persistentSubstringFault || !faultFired)
            && upper.contains(substr.toUpperCase(Locale.ROOT))) {
          faultFired = true;
          triggerFault(physical, substringFaultMode, ++sqlCounter, trimmed);
        }
        return;
      }
      int seq = ++sqlCounter;
      if (seq == targetK && !faultFired) {
        faultFired = true;
        triggerFault(physical, faultMode, seq, trimmed);
      }
    }

    private static void triggerFault(Connection physical, FaultMode mode, int seq, String sql)
        throws SQLException {
      String snippet = compactSql(sql);
      switch (mode) {
        case SQLITE_IOERR ->
            throw new SQLException(
                "[SQLITE_IOERR] disk I/O error (chaos k=" + seq + " sql=" + snippet + ")",
                "HY000",
                10);
        case SQLITE_BUSY ->
            throw new SQLException(
                "[SQLITE_BUSY] database is locked (chaos k=" + seq + " sql=" + snippet + ")",
                "HY000",
                5);
        case SIMULATED_CRASH -> {
          try {
            physical.close();
          } catch (SQLException ignored) {
          }
          throw new SimulatedCrashError(
              "Simulated process crash at k=" + seq + " sql=" + snippet);
        }
      }
    }

    private static String compactSql(String sql) {
      String s = sql.replaceAll("\\s+", " ").trim();
      return s.length() > 96 ? s.substring(0, 96) + "..." : s;
    }

    private final class ConnectionHandler implements InvocationHandler {
      private final Connection physical;

      ConnectionHandler(Connection physical) {
        this.physical = physical;
      }

      @Override
      public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if ("unwrap".equals(name) && args != null && args.length == 1) {
          Class<?> iface = (Class<?>) args[0];
          if (iface.isInstance(physical)) {
            return iface.cast(physical);
          }
          return physical.unwrap(iface);
        }
        if ("isWrapperFor".equals(name) && args != null && args.length == 1) {
          Class<?> iface = (Class<?>) args[0];
          return iface.isInstance(physical) || physical.isWrapperFor(iface);
        }
        try {
          Object res = method.invoke(physical, args);
          if ("createStatement".equals(name) && res instanceof Statement st) {
            return wrapStatement(physical, st, null);
          }
          if ("prepareStatement".equals(name)
              && res instanceof PreparedStatement ps
              && args != null
              && args.length >= 1
              && args[0] instanceof String sql) {
            return wrapPreparedStatement(physical, ps, sql);
          }
          return res;
        } catch (InvocationTargetException e) {
          throw e.getCause();
        }
      }
    }

    private Statement wrapStatement(Connection physical, Statement target, String fixedSql) {
      return (Statement)
          Proxy.newProxyInstance(
              ChaosJdbcDriver.class.getClassLoader(),
              new Class<?>[] {Statement.class},
              new StatementHandler(physical, target, fixedSql));
    }

    private PreparedStatement wrapPreparedStatement(
        Connection physical, PreparedStatement target, String sql) {
      return (PreparedStatement)
          Proxy.newProxyInstance(
              ChaosJdbcDriver.class.getClassLoader(),
              new Class<?>[] {PreparedStatement.class},
              new StatementHandler(physical, target, sql));
    }

    private final class StatementHandler implements InvocationHandler {
      private final Connection physical;
      private final Statement target;
      private final String fixedSql;

      StatementHandler(Connection physical, Statement target, String fixedSql) {
        this.physical = physical;
        this.target = target;
        this.fixedSql = fixedSql;
      }

      @Override
      public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if (name.startsWith("execute")) {
          String sql = fixedSql;
          if (sql == null && args != null && args.length >= 1 && args[0] instanceof String s) {
            sql = s;
          }
          onBeforeSql(physical, sql);
        }
        try {
          return method.invoke(target, args);
        } catch (InvocationTargetException e) {
          throw e.getCause();
        }
      }
    }

    @Override
    public boolean acceptsURL(String url) throws SQLException {
      return realSqliteDriver.acceptsURL(url);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
      return realSqliteDriver.getPropertyInfo(url, info);
    }

    @Override
    public int getMajorVersion() {
      return realSqliteDriver.getMajorVersion();
    }

    @Override
    public int getMinorVersion() {
      return realSqliteDriver.getMinorVersion();
    }

    @Override
    public boolean jdbcCompliant() {
      return realSqliteDriver.jdbcCompliant();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
      return realSqliteDriver.getParentLogger();
    }
  }

  // ==================== Disk Snapshot & Autopsy ====================

  record DiskSnapshot(
      Map<Long, String> wallets,
      List<String> inventoryRows,
      List<String> bankAccounts,
      List<String> bankItems,
      List<String> tradeSessions,
      List<String> tradeEscrowItems,
      List<String> tradeEscrowCurrency,
      List<String> auctionListings,
      List<String> auctionBids,
      List<String> auctionFeeLedger,
      List<String> p9Trades,
      List<String> auctionEscrow,
      List<String> mailRows,
      List<String> mailAttachments,
      List<String> systemAccounts,
      List<String> journalEntriesExcludingTimestamp,
      long ledgerTxCount,
      long journalRowCount,
      Map<Long, Integer> activeUidMultiplicity) {

    boolean stateEquals(DiskSnapshot other) {
      return wallets.equals(other.wallets)
          && inventoryRows.equals(other.inventoryRows)
          && bankAccounts.equals(other.bankAccounts)
          && bankItems.equals(other.bankItems)
          && tradeSessions.equals(other.tradeSessions)
          && tradeEscrowItems.equals(other.tradeEscrowItems)
          && tradeEscrowCurrency.equals(other.tradeEscrowCurrency)
          && auctionListings.equals(other.auctionListings)
          && auctionBids.equals(other.auctionBids)
          && auctionFeeLedger.equals(other.auctionFeeLedger)
          && p9Trades.equals(other.p9Trades)
          && auctionEscrow.equals(other.auctionEscrow)
          && mailRows.equals(other.mailRows)
          && mailAttachments.equals(other.mailAttachments)
          && systemAccounts.equals(other.systemAccounts)
          && journalEntriesExcludingTimestamp.equals(other.journalEntriesExcludingTimestamp)
          && ledgerTxCount == other.ledgerTxCount
          && journalRowCount == other.journalRowCount;
    }

    String diffSummary(DiskSnapshot before, DiskSnapshot after) {
      StringBuilder sb = new StringBuilder();
      if (!wallets.equals(before.wallets) && !wallets.equals(after.wallets)) {
        sb.append("wallets=").append(wallets).append(" ");
      }
      if (!inventoryRows.equals(before.inventoryRows)
          && !inventoryRows.equals(after.inventoryRows)) {
        sb.append("inv=").append(inventoryRows).append(" ");
      }
      if (!bankItems.equals(before.bankItems) && !bankItems.equals(after.bankItems)) {
        sb.append("bankItems=").append(bankItems).append(" ");
      }
      if (!tradeSessions.equals(before.tradeSessions)
          && !tradeSessions.equals(after.tradeSessions)) {
        sb.append("tradeSessions=").append(tradeSessions).append(" ");
      }
      if (!tradeEscrowItems.equals(before.tradeEscrowItems)
          && !tradeEscrowItems.equals(after.tradeEscrowItems)) {
        sb.append("tradeEscrowItems=").append(tradeEscrowItems).append(" ");
      }
      if (!auctionListings.equals(before.auctionListings)
          && !auctionListings.equals(after.auctionListings)) {
        sb.append("auctionListings=").append(auctionListings).append(" ");
      }
      if (!auctionEscrow.equals(before.auctionEscrow)
          && !auctionEscrow.equals(after.auctionEscrow)) {
        sb.append("auctionEscrow=").append(auctionEscrow).append(" ");
      }
      if (!journalEntriesExcludingTimestamp.equals(before.journalEntriesExcludingTimestamp)
          && !journalEntriesExcludingTimestamp.equals(after.journalEntriesExcludingTimestamp)) {
        sb.append("journal=").append(journalEntriesExcludingTimestamp).append(" ");
      }
      if (sb.isEmpty()) {
        sb.append("partial-mix-between-before-and-after");
      }
      return sb.toString().trim();
    }
  }

  record AutopsyResult(
      boolean integrityOk,
      boolean fkOk,
      boolean ledgerBalanced,
      int dupesDetected,
      int evaporationsDetected,
      int danglingSlots,
      int logicalOrphans,
      DiskSnapshot snapshot) {}

  private static AutopsyResult performDiskAutopsy(Path dbFile, Set<Long> expectedBaselineUids)
      throws SQLException {
    try (Connection conn = ChaosJdbcDriver.openRaw(dbFile)) {
      boolean integrityOk = checkIntegrity(conn);
      boolean fkOk = queryLong(conn, "SELECT count(*) FROM pragma_foreign_key_check") == 0L;
      boolean ledgerBalanced = checkDoubleEntryBalance(conn);
      int danglingSlots =
          (int)
              queryLong(
                  conn,
                  "SELECT count(*) FROM character_inventory WHERE slot_index < 0 OR stack_count < 1");
      int logicalOrphans = countLogicalOrphans(conn);
      DiskSnapshot snap = readDiskSnapshot(conn);
      int dupes = 0;
      for (Map.Entry<Long, Integer> e : snap.activeUidMultiplicity().entrySet()) {
        if (e.getKey() <= 0L || e.getValue() > 1) {
          dupes++;
        }
      }
      int evaps = 0;
      if (expectedBaselineUids != null) {
        for (Long uid : expectedBaselineUids) {
          if (!snap.activeUidMultiplicity().containsKey(uid)) {
            evaps++;
          }
        }
      }
      return new AutopsyResult(
          integrityOk, fkOk, ledgerBalanced, dupes, evaps, danglingSlots, logicalOrphans, snap);
    }
  }

  private static boolean checkIntegrity(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
      return rs.next() && "ok".equalsIgnoreCase(rs.getString(1)) && !rs.next();
    }
  }

  private static boolean checkDoubleEntryBalance(Connection conn) throws SQLException {
    if (!tableExists(conn, "economy_double_entry_journal")) {
      return true;
    }
    long bad =
        queryLong(
            conn,
            "SELECT count(*) FROM ("
                + "SELECT tx_id, pair_no FROM economy_double_entry_journal GROUP BY tx_id, pair_no "
                + "HAVING count(*) <> 2 OR sum(delta_amount) <> 0 OR sum(side) <> 0"
                + ")");
    return bad == 0L;
  }

  private static int countLogicalOrphans(Connection conn) throws SQLException {
    int orphans = 0;
    if (tableExists(conn, "trade_escrow_items") && tableExists(conn, "trade_sessions")) {
      orphans +=
          (int)
              queryLong(
                  conn,
                  "SELECT count(*) FROM trade_escrow_items e LEFT JOIN trade_sessions s "
                      + "ON e.trade_id = s.trade_id "
                      + "WHERE e.state = 'HELD' AND (s.trade_id IS NULL OR s.status IN ('COMMITTED','ROLLED_BACK'))");
    }
    if (tableExists(conn, "trade_escrow_currency") && tableExists(conn, "trade_sessions")) {
      orphans +=
          (int)
              queryLong(
                  conn,
                  "SELECT count(*) FROM trade_escrow_currency c LEFT JOIN trade_sessions s "
                      + "ON c.trade_id = s.trade_id "
                      + "WHERE c.state = 'HELD' AND (s.trade_id IS NULL OR s.status IN ('COMMITTED','ROLLED_BACK'))");
    }
    if (tableExists(conn, "economy_auction_escrow") && tableExists(conn, "p9_trades")) {
      orphans +=
          (int)
              queryLong(
                  conn,
                  "SELECT count(*) FROM economy_auction_escrow e LEFT JOIN p9_trades t "
                      + "ON e.oid = t.oid WHERE t.oid IS NULL OR t.qty <> e.qty");
    }
    return orphans;
  }

  private static DiskSnapshot readDiskSnapshot(Connection conn) throws SQLException {
    Map<Long, String> wallets = new TreeMap<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT id, gold, dia FROM game_character ORDER BY id")) {
      while (rs.next()) {
        wallets.put(rs.getLong(1), rs.getLong(2) + ":" + rs.getLong(3));
      }
    }
    List<String> inv =
        queryLines(
            conn,
            "SELECT character_id, tab, slot_index, "
                + "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id), "
                + "item_id, stack_count, enhance_level, equipped "
                + "FROM character_inventory ORDER BY character_id, tab, slot_index, item_id");
    List<String> bankAccounts =
        tableExists(conn, "p8_bank_account")
            ? queryLines(
                conn,
                "SELECT owner_id, category, gold, capacity FROM p8_bank_account ORDER BY owner_id, category")
            : List.of();
    List<String> bankItems =
        tableExists(conn, "p8_bank_item")
            ? queryLines(
                conn,
                "SELECT owner_id, category, page, slot, item_id, stack_count, enhance_level "
                    + "FROM p8_bank_item ORDER BY owner_id, category, page, slot")
            : List.of();
    List<String> tradeSessions =
        tableExists(conn, "trade_sessions")
            ? queryLines(
                conn,
                "SELECT trade_id, initiator_id, partner_id, status, first_confirmer_id, version "
                    + "FROM trade_sessions ORDER BY trade_id")
            : List.of();
    List<String> tradeEscrowItems =
        tableExists(conn, "trade_escrow_items")
            ? queryLines(
                conn,
                "SELECT trade_id, owner_id, item_uid, item_id, stack_count, state "
                    + "FROM trade_escrow_items ORDER BY trade_id, item_uid")
            : List.of();
    List<String> tradeEscrowCurrency =
        tableExists(conn, "trade_escrow_currency")
            ? queryLines(
                conn,
                "SELECT trade_id, owner_id, asset, amount, state "
                    + "FROM trade_escrow_currency ORDER BY trade_id, owner_id, asset")
            : List.of();
    List<String> auctionListings =
        tableExists(conn, "auction_listings")
            ? queryLines(
                conn,
                "SELECT listing_id, seller_id, item_uid, item_id, stack_count, buyout_price, "
                    + "current_bid, current_bidder_id, status FROM auction_listings ORDER BY listing_id")
            : List.of();
    List<String> auctionBids =
        tableExists(conn, "auction_bids")
            ? queryLines(
                conn,
                "SELECT listing_id, bidder_id, bid_amount, status FROM auction_bids ORDER BY bid_id")
            : List.of();
    List<String> auctionFeeLedger =
        tableExists(conn, "auction_fee_ledger")
            ? queryLines(
                conn,
                "SELECT listing_id, gross_price, fee_amount, net_proceeds FROM auction_fee_ledger ORDER BY listing_id")
            : List.of();
    List<String> p9Trades =
        tableExists(conn, "p9_trades")
            ? queryLines(conn, "SELECT oid, owner, item, qty, price FROM p9_trades ORDER BY oid")
            : List.of();
    List<String> auctionEscrow =
        tableExists(conn, "economy_auction_escrow")
            ? queryLines(
                conn,
                "SELECT oid, seller, item_uid, item_id, qty, price FROM economy_auction_escrow ORDER BY oid")
            : List.of();
    List<String> mailRows =
        tableExists(conn, "track2_mail")
            ? queryLines(
                conn,
                "SELECT owner, title, gold, item, quantity, claimed FROM track2_mail ORDER BY id")
            : List.of();
    List<String> mailAttachments =
        tableExists(conn, "mail_attachments")
            ? queryLines(
                conn,
                "SELECT mail_id, item_uid, item_id, stack_count, state FROM mail_attachments ORDER BY attach_id")
            : List.of();
    List<String> systemAccounts =
        tableExists(conn, "economy_system_account")
            ? queryLines(
                conn,
                "SELECT account, asset, balance FROM economy_system_account ORDER BY account, asset")
            : List.of();
    // Explicitly exclude wall-clock jitter column economy_double_entry_journal.timestamp_ms.
    List<String> journalEntries =
        tableExists(conn, "economy_double_entry_journal")
            ? queryLines(
                conn,
                "SELECT tx_id, pair_no, side, source_account, sink_account, asset_type, "
                    + "item_uid, delta_amount, balance_after, reason_opcode "
                    + "FROM economy_double_entry_journal ORDER BY tx_id, pair_no, side")
            : List.of();
    long ledgerTxCount =
        tableExists(conn, "economy_ledger_tx")
            ? queryLong(conn, "SELECT count(*) FROM economy_ledger_tx")
            : 0L;
    long journalRowCount =
        tableExists(conn, "economy_double_entry_journal")
            ? queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal")
            : 0L;

    Map<Long, Integer> uidMult = new TreeMap<>();
    addUids(
        conn,
        "SELECT COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id) "
            + "FROM character_inventory",
        uidMult);
    if (tableExists(conn, "trade_escrow_items")) {
      addUids(conn, "SELECT item_uid FROM trade_escrow_items WHERE state='HELD'", uidMult);
    }
    if (tableExists(conn, "auction_listings")) {
      addUids(conn, "SELECT item_uid FROM auction_listings WHERE status='ACTIVE'", uidMult);
    }
    if (tableExists(conn, "economy_auction_escrow")) {
      addUids(conn, "SELECT item_uid FROM economy_auction_escrow", uidMult);
    }
    if (tableExists(conn, "mail_attachments")) {
      addUids(conn, "SELECT item_uid FROM mail_attachments WHERE state='HELD'", uidMult);
    }

    return new DiskSnapshot(
        wallets,
        inv,
        bankAccounts,
        bankItems,
        tradeSessions,
        tradeEscrowItems,
        tradeEscrowCurrency,
        auctionListings,
        auctionBids,
        auctionFeeLedger,
        p9Trades,
        auctionEscrow,
        mailRows,
        mailAttachments,
        systemAccounts,
        journalEntries,
        ledgerTxCount,
        journalRowCount,
        uidMult);
  }

  private static void addUids(Connection conn, String sql, Map<Long, Integer> uidMult)
      throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        long uid = rs.getLong(1);
        uidMult.merge(uid, 1, Integer::sum);
      }
    }
  }

  // ==================== Schema & Fixture Seeding (c76e293b7 Complete) ====================

  private static void bindInventoryBusiness(Database db) {
    InventoryItemBusiness.bind(db, new EquipmentDao(db));
  }

  private static void installCanonicalSchema(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      P12ContentCatalogDao.applyContentSchema(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character ("
                + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, account_id INTEGER NOT NULL,"
                + " level INTEGER NOT NULL DEFAULT 65,"
                + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
                + " updated_at TEXT, delete_at TEXT)");
        st.execute(
            "INSERT INTO game_character(id,name,account_id,gold,dia) VALUES "
                + "(1,'ChaosAlice',101,1000000,10000),"
                + "(2,'ChaosBob',102,1000000,10000),"
                + "(3,'ChaosCarol',103,1000000,10000)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL REFERENCES game_character(id),"
                + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
                + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
                + "item_id TEXT NOT NULL, item_row_id INTEGER,"
                + "grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 80.25,"
                + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
                + "tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
                + "expire_time TEXT, option_choice TEXT, is_bound INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "CREATE UNIQUE INDEX IF NOT EXISTS ux_char_inv_slot "
                + "ON character_inventory(character_id, tab, slot_index) WHERE equipped = 0");
        st.execute(
            "CREATE TABLE IF NOT EXISTS solo_enhance_blessing ("
                + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
                + "character_id INTEGER NOT NULL,"
                + "misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 10))");
        // Complete ItemInfo DDL aligned with InventoryStatusSource & BankService/BackpackSender.
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,"
                + "BindType TEXT DEFAULT 'NONE', MarketCategory TEXT DEFAULT '050200',"
                + "ItemLevel INTEGER DEFAULT 65, Grade TEXT DEFAULT 'MIDDLE',"
                + "MaxStackCount INTEGER DEFAULT 9999, MaxPossessionLimit INTEGER DEFAULT 29997,"
                + "EquipInfo_MaxDurability REAL DEFAULT 100.0,"
                + "EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT,"
                + "src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,"
                + "EquipInfo_BaseStatusId TEXT,"
                + "UsableInfo_CooldownCategory TEXT, UsableInfo_UseEffect TEXT,"
                + "SellPrice INTEGER DEFAULT 100, CanSellTotheShop TEXT DEFAULT 'true')");
        st.execute(
            "INSERT INTO ItemInfo(row_id,Id,InventoryTab,BindType,MarketCategory,ItemLevel,Grade,"
                + "MaxStackCount,EquipInfo_MaxDurability,EquipInfo_EquipPart,EnhanceInfo_Enable,"
                + "src_file,EquipInfo_Status_key,EquipInfo_Status_value,EquipInfo_BaseStatusId) VALUES "
                + "(1,'Material_Accessory_01','MATERIAL_TAB','NONE','050200',30,'MIDDLE',9999,100.0,NULL,'false',NULL,NULL,NULL,NULL),"
                + "(2,'Potion_Hp_01','CONSUME_TAB','NONE','030100',10,'LOW',999,100.0,NULL,'false',NULL,NULL,NULL,NULL),"
                + "(3,'Sword_Hero_01','EQUIPMENT_TAB','NONE','010100',65,'RARE',1,100.0,'MAIN_WEAPON','true',NULL,'AttackPower','500',NULL),"
                + "(4,'Event_Bind_EnhanceStone','MATERIAL_TAB','NONE','050200',1,'MIDDLE',9999,100.0,NULL,'false',NULL,NULL,NULL,NULL),"
                + "(5,'Armor_Knight_01','EQUIPMENT_TAB','NONE','020100',65,'RARE',1,100.0,'UPPER','true',NULL,'Defense','300',NULL)");
        // 4 equipment metadata tables aligned with EquipmentMigration.java:L332-L340.
        st.execute(
            "CREATE TABLE IF NOT EXISTS item_detail ("
                + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, name_key TEXT,"
                + "name_cn TEXT, icon_path TEXT, mesh_path TEXT, item_level INTEGER, grade TEXT,"
                + "equip_category TEXT, equip_part TEXT, base_status_id TEXT,"
                + "drop_model_category TEXT, attack_power REAL, uid_lo INTEGER, uid_mid INTEGER,"
                + "uid_hi INTEGER, src_file TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS equipment_level_status ("
                + "level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL,"
                + "source TEXT NOT NULL, PRIMARY KEY(level, status_key))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS item_status_by_level ("
                + "level INTEGER PRIMARY KEY, attack_power REAL)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS equipment_instance_status ("
                + "instance_id INTEGER NOT NULL,"
                + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
                + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL,"
                + "PRIMARY KEY(instance_id, kind, status_key))");
        st.execute(
            "INSERT OR IGNORE INTO item_detail(equip_id, item_def_id, item_level, grade, equip_part, attack_power) "
                + "VALUES (3, 'Sword_Hero_01', 65, 'RARE', 'MAIN_WEAPON', 500.0),"
                + "(5, 'Armor_Knight_01', 65, 'RARE', 'UPPER', 0.0)");
        st.execute(
            "INSERT OR IGNORE INTO equipment_level_status(level, status_key, factor, source) "
                + "VALUES (65, 'AttackPower', 1.0, 'R2_FIXTURE'), (65, 'Defense', 1.0, 'R2_FIXTURE')");
        st.execute(
            "INSERT OR IGNORE INTO item_status_by_level(level, attack_power) VALUES (65, 1.0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS track2_mail ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
                + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
                + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
                + "item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
                + "is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
                + "deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
                + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
                + "source_key TEXT NOT NULL,"
                + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
                + "PRIMARY KEY(owner,source_key))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS p4_character_level ("
                + "character_id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO p4_character_level(character_id, level) VALUES (1,65),(2,65),(3,65)");
        installLedgerSchema(conn);
        verifySchemaCompleteness(conn);
      }
      Phase9Endgame.install(db);
      TradeTransactionService.installSchema(db);
      Phase9Auction.installSchema(db);
      new BankService(db).initialize(1L, 0);
      new MailService(db).listDetailed(1L);
    }
  }

  private static void verifySchemaCompleteness(Connection conn) throws SQLException {
    Set<String> existingCols = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(ItemInfo)")) {
      while (rs.next()) {
        existingCols.add(rs.getString("name"));
      }
    }
    for (String requiredCol : REQUIRED_ITEM_INFO_COLUMNS) {
      if (!existingCols.contains(requiredCol)) {
        throw new AssertionError("Fixture ItemInfo missing required column: " + requiredCol);
      }
    }
    for (String requiredTable : REQUIRED_EQUIP_META_TABLES) {
      if (!tableExists(conn, requiredTable)) {
        throw new AssertionError("Fixture missing required equipment metadata table: " + requiredTable);
      }
    }
  }

  private static long seedItem(
      Connection conn,
      long charId,
      int tab,
      int slot,
      long uid,
      long itemRowId,
      String itemId,
      int stackCount,
      int enhanceLevel)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id, tab, slot_index, slot_key, item_serial, item_serial_hi, "
            + "item_id, item_row_id, grade, durability, stack_count, equipped, enhance_level) "
            + "VALUES(?,?,?,?,?,?,?,?,'RARE',80.25,?,0,?) RETURNING id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setInt(4, SlotKey.of(slot));
      ps.setLong(5, uid & 0xFFFFFFFFL);
      ps.setLong(6, uid >>> 32);
      ps.setString(7, itemId);
      ps.setLong(8, itemRowId);
      ps.setInt(9, stackCount);
      ps.setInt(10, enhanceLevel);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  // ==================== Part 1: 7 Core Economic Write Paths ====================

  @FunctionalInterface
  interface PathOperation {
    void execute(Database db) throws Exception;
  }

  record PathSetup(Path templateDb, PathOperation operation, Set<Long> trackedUids) {}

  record PathReport(
      String pathName,
      int midpoints,
      int totalCases,
      int passed,
      int failed,
      int committedCases,
      int rolledBackCases,
      int dupesDetected,
      int evaporationsDetected,
      int integrityFailures,
      long elapsedMs,
      List<String> failures) {}

  private static PathSetup buildTradePutItemSetup(Path workDir) throws Exception {
    Path tpl = workDir.resolve("tpl_trade_put_item.db");
    installCanonicalSchema(tpl);
    String tradeId;
    try (Database db = new Database(tpl.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedItem(conn, 1L, 0, 0, 10001L, 3L, "Sword_Hero_01", 1, 5);
      }
      var svc = new TradeTransactionService(db, FIXED_CLOCK, 0L);
      tradeId = svc.beginOpenTrade(1L, 2L, "ChaosBob").tradeId();
    }
    return new PathSetup(
        tpl,
        db -> new TradeTransactionService(db, FIXED_CLOCK, 0L).putItem(1L, tradeId, 0, 0, 1, 10001L),
        Set.of(10001L));
  }

  private static PathSetup buildTradeSecondConfirmSetup(Path workDir) throws Exception {
    Path tpl = workDir.resolve("tpl_trade_settle.db");
    installCanonicalSchema(tpl);
    String tradeId;
    int expectedVersion;
    try (Database db = new Database(tpl.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedItem(conn, 1L, 0, 0, 20001L, 3L, "Sword_Hero_01", 1, 7);
        seedItem(conn, 2L, 0, 0, 20002L, 5L, "Armor_Knight_01", 1, 4);
      }
      var svc = new TradeTransactionService(db, FIXED_CLOCK, 0L);
      var s = svc.beginOpenTrade(1L, 2L, "ChaosBob");
      tradeId = s.tradeId();
      svc.putItem(1L, tradeId, 0, 0, 1, 20001L);
      svc.putItem(2L, tradeId, 0, 0, 1, 20002L);
      svc.putCurrencyOffer(1L, tradeId, 5000L, 200L);
      svc.putCurrencyOffer(2L, tradeId, 1200L, 0L);
      var c1 = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
      expectedVersion = c1.version();
    }
    return new PathSetup(
        tpl,
        db ->
            new TradeTransactionService(db, FIXED_CLOCK, 0L)
                .secondConfirmAndSettle(2L, tradeId, expectedVersion),
        Set.of(20001L, 20002L));
  }

  private static PathSetup buildBankPutItemSetup(Path workDir) throws Exception {
    Path tpl = workDir.resolve("tpl_bank_put_item.db");
    installCanonicalSchema(tpl);
    try (Database db = new Database(tpl.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedItem(conn, 1L, 0, 0, 30001L, 3L, "Sword_Hero_01", 1, 6);
      }
    }
    return new PathSetup(
        tpl,
        db -> new BankService(db).putItem(1L, 0, 0, 1, 0, 0, 0),
        Set.of());
  }

  private static PathSetup buildBankTakeItemSetup(Path workDir) throws Exception {
    Path tpl = workDir.resolve("tpl_bank_take_item.db");
    installCanonicalSchema(tpl);
    try (Database db = new Database(tpl.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedItem(conn, 1L, 0, 0, 40001L, 3L, "Sword_Hero_01", 1, 8);
      }
      new BankService(db).putItem(1L, 0, 0, 1, 0, 0, 0);
    }
    return new PathSetup(
        tpl,
        db -> new BankService(db).takeItem(1L, 0, 0, 0, 1, 0, 0),
        Set.of());
  }

  private static PathSetup buildEnhanceApplySetup(Path workDir) throws Exception {
    Path tpl = workDir.resolve("tpl_enhance_apply.db");
    installCanonicalSchema(tpl);
    try (Database db = new Database(tpl.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedItem(conn, 1L, 0, 0, 50001L, 3L, "Sword_Hero_01", 1, 3);
        seedItem(conn, 1L, 3, 0, 50002L, 4L, "Event_Bind_EnhanceStone", 20, 0);
      }
    }
    return new PathSetup(
        tpl,
        db ->
            new EnhanceService(db, new Random(42L))
                .apply(1L, 0, 0, 3, 0, EnhanceService.MATERIAL),
        Set.of(50001L, 50002L));
  }

  private static PathSetup buildAuctionPhase9BuyoutSetup(Path workDir) throws Exception {
    Path tpl = workDir.resolve("tpl_auction_buyout.db");
    installCanonicalSchema(tpl);
    long listingId;
    try (Database db = new Database(tpl.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedItem(conn, 1L, 0, 0, 60001L, 3L, "Sword_Hero_01", 1, 9);
      }
      var listing =
          Phase9Auction.listItem(db, 1L, 0, 0, 1, 10000L, 2000L, 1, FIXED_NOW_SEC);
      listingId = listing.listingId();
      Phase9Auction.placeBid(db, 3L, listingId, 3000L, FIXED_NOW_SEC + 10L);
    }
    return new PathSetup(
        tpl,
        db -> Phase9Auction.buyout(db, 2L, listingId, FIXED_NOW_SEC + 20L),
        Set.of(60001L));
  }

  private static PathSetup buildAuctionEscrowSettleSetup(Path workDir) throws Exception {
    Path tpl = workDir.resolve("tpl_auction_escrow_settle.db");
    installCanonicalSchema(tpl);
    long oid;
    try (Database db = new Database(tpl.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      long rowId;
      try (Connection conn = db.open()) {
        rowId = seedItem(conn, 1L, 3, 0, 70001L, 1L, "Material_Accessory_01", 5, 0);
        try (WriteTxn tx = new WriteTxn(conn)) {
          AuctionEscrow.register(conn, 1L, rowId, 5, 500L, FIXED_NOW_SEC + 86400L);
          tx.commit();
        }
        oid = queryLong(conn, "SELECT oid FROM p9_trades LIMIT 1");
      }
    }
    return new PathSetup(
        tpl,
        db -> {
          try (Connection conn = db.open();
              WriteTxn tx = new WriteTxn(conn)) {
            AuctionEscrow.settle(conn, 2L, oid, 5, FIXED_NOW_SEC + 30L, false);
            tx.commit();
          }
        },
        Set.of(70001L));
  }

  private static PathReport runChaosSweepForPath(
      ChaosJdbcDriver driver, Path workDir, String pathName, PathSetup setup) throws Exception {
    long startMs = System.currentTimeMillis();
    Path dryDb = workDir.resolve(pathName.replace('.', '_') + "_dry.db");
    copyDbFile(setup.templateDb(), dryDb);

    DiskSnapshot beforeSnap = performDiskAutopsy(dryDb, setup.trackedUids()).snapshot();
    List<String> recordedSqls;
    try (Database db = new Database(dryDb.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      driver.armDryRun(dryDb);
      try {
        setup.operation().execute(db);
      } finally {
        driver.disarm();
      }
      recordedSqls = driver.recordedSqls();
    }
    AutopsyResult dryAfter = performDiskAutopsy(dryDb, setup.trackedUids());
    DiskSnapshot afterSnap = dryAfter.snapshot();
    deleteDbFiles(dryDb);

    if (!dryAfter.integrityOk() || !dryAfter.fkOk() || !dryAfter.ledgerBalanced()) {
      throw new AssertionError(pathName + " dry-run failed baseline integrity/FK/ledger check");
    }
    if (beforeSnap.stateEquals(afterSnap)) {
      throw new AssertionError(pathName + " dry-run produced no disk state change");
    }

    int n = recordedSqls.size();
    int totalCases = 0;
    int passed = 0;
    int failed = 0;
    int committedCases = 0;
    int rolledBackCases = 0;
    int dupes = 0;
    int evaps = 0;
    int integrityFailures = 0;
    List<String> failureDetails = new ArrayList<>();

    for (int k = 1; k <= n; k++) {
      String sqlSnippet = recordedSqls.get(k - 1);
      for (FaultMode mode : FaultMode.values()) {
        totalCases++;
        Path caseDb = workDir.resolve(pathName.replace('.', '_') + "_k" + k + "_" + mode + ".db");
        copyDbFile(setup.templateDb(), caseDb);
        try {
          try (Database db = new Database(caseDb.toString(), SoloBalance.from(new Properties()))) {
            bindInventoryBusiness(db);
            driver.armInject(caseDb, k, mode);
            try {
              setup.operation().execute(db);
            } catch (Throwable ignoredFault) {
              // Expected chaos fault (SQLException, IllegalStateException, SimulatedCrashError, etc.)
            } finally {
              driver.disarm();
            }
          } catch (Throwable ignoredClose) {
            // Connection may already be closed under SIMULATED_CRASH
          }

          AutopsyResult autopsy = performDiskAutopsy(caseDb, setup.trackedUids());
          boolean isBefore = autopsy.snapshot().stateEquals(beforeSnap);
          boolean isAfter = autopsy.snapshot().stateEquals(afterSnap);

          if (!autopsy.integrityOk()) {
            integrityFailures++;
          }
          dupes += autopsy.dupesDetected();
          evaps += autopsy.evaporationsDetected();

          boolean ok =
              autopsy.integrityOk()
                  && autopsy.fkOk()
                  && autopsy.ledgerBalanced()
                  && autopsy.dupesDetected() == 0
                  && autopsy.evaporationsDetected() == 0
                  && autopsy.danglingSlots() == 0
                  && autopsy.logicalOrphans() == 0
                  && (isBefore || isAfter);

          if (ok) {
            passed++;
            if (isAfter) {
              committedCases++;
            } else {
              rolledBackCases++;
            }
          } else {
            failed++;
            String detail =
                String.format(
                    Locale.ROOT,
                    "%s k=%d/%d mode=%s sql=[%s] integrity=%s fk=%s ledger=%s dupes=%d evaps=%d dangling=%d orphans=%d state=%s",
                    pathName,
                    k,
                    n,
                    mode,
                    sqlSnippet,
                    autopsy.integrityOk(),
                    autopsy.fkOk(),
                    autopsy.ledgerBalanced(),
                    autopsy.dupesDetected(),
                    autopsy.evaporationsDetected(),
                    autopsy.danglingSlots(),
                    autopsy.logicalOrphans(),
                    autopsy.snapshot().diffSummary(beforeSnap, afterSnap));
            failureDetails.add(detail);
          }
        } finally {
          deleteDbFiles(caseDb);
        }
      }
    }

    long elapsedMs = System.currentTimeMillis() - startMs;
    return new PathReport(
        pathName,
        n,
        totalCases,
        passed,
        failed,
        committedCases,
        rolledBackCases,
        dupes,
        evaps,
        integrityFailures,
        elapsedMs,
        failureDetails);
  }

  // ==================== Part 2: Targeted Defect & Guard Regressions (ReproA1/A2-ReproE3) ====================

  record ReproResult(String id, String title, String status, boolean passed, String evidence) {}

  private static List<ReproResult> runPart2Repros(ChaosJdbcDriver driver, Path workDir)
      throws Exception {
    List<ReproResult> results = new ArrayList<>();
    results.add(runReproA1SingleShotIoErr(driver, workDir));
    results.add(runReproA2PersistentIoErrAndGuards(driver, workDir));
    results.add(runReproB(workDir));
    results.add(runReproC(driver, workDir));
    results.add(runReproD(driver, workDir));
    results.add(runReproE1(workDir));
    results.add(runReproE2(driver, workDir));
    results.add(runReproE3(workDir));
    return results;
  }

  private static void seedIsolatedTradeCharacters(Connection conn, int charA, String nameA,
      int charB, String nameB, long uidA, long uidB) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO game_character(id,name,account_id,gold,dia) VALUES "
              + "(" + charA + ",'" + nameA + "'," + (10000 + charA) + ",1000000,10000),"
              + "(" + charB + ",'" + nameB + "'," + (10000 + charB) + ",1000000,10000)");
      st.execute(
          "INSERT INTO p4_character_level(character_id, level) VALUES ("
              + charA + ",65),(" + charB + ",65)");
    }
    seedItem(conn, charA, 0, 0, uidA, 3L, "Sword_Hero_01", 1, 0);
    seedItem(conn, charB, 0, 0, uidB, 5L, "Armor_Knight_01", 1, 0);
  }

  private static String driveVersionedTradeToLocked(
      P12WaveStateDao dao, int charA, String nameA, int charB, String nameB)
      throws InterruptedException {
    Session alice = new Session("r2-" + charA, null, null);
    alice.account(nameA);
    alice.characterId(charA);
    Map<String, Object> ov = new HashMap<>();

    // 1. Begin trade (version=0)
    PacketWriter beginWriter = new PacketWriter();
    Phase9Wire.wide(beginWriter, nameB);
    P12SocialService.handleWave3(
        dao, charA, alice, "TradeSystem",
        new Packet(P12SocialService.OP_TRADE_BEGIN, beginWriter.toByteArray()), ov);

    // 2. Partner registers gold escrow (bumps version -> 1, sets OFFER_UPDATED_MS)
    boolean reg = P12SocialService.registerPartnerEscrow(dao, charA, charB, 1000L, Set.of());
    if (!reg) {
      throw new AssertionError("Trade setup failed: registerPartnerEscrow returned false");
    }

    // 3. Respect TradeSettlements minimum cooldown (1000ms under CONFIRM_COOLDOWN_MS_PROP=1000)
    Thread.sleep(TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS + 60L);

    // 4. First confirm with explicit 4-byte expectedVersion=1 -> LOCKED (bumps version -> 2)
    ov.clear();
    byte[] v1Payload = new PacketWriter().u32(1).toByteArray();
    P12SocialService.handleWave3(
        dao, charA, alice, "TradeSystem",
        new Packet(P12SocialService.OP_TRADE_FIRST_CONFIRM, v1Payload), ov);
    TradeEscrowState locked = P12SocialService.currentTrade(charA);
    if (locked == null || !"LOCKED".equals(locked.status())) {
      throw new AssertionError(
          "Trade setup failed: expected LOCKED in memory, got=" + locked + " ov=" + ov);
    }
    return locked.tradeId();
  }

  /**
   * ReproA1: Single-shot SQLITE_IOERR during P12 commitAtomicTrade (c76e293b7).
   * With explicit version payload and cooldown compliance, commitAtomicTrade hits single-shot
   * SQLITE_IOERR on INSERT INTO p12_trade_escrow, catches RuntimeException, sets Result=1, and
   * executes rollbackEscrowOnCommitFailure -> disk transitions cleanly to ROLLED_BACK (0 orphan).
   */
  private static ReproResult runReproA1SingleShotIoErr(ChaosJdbcDriver driver, Path workDir)
      throws Exception {
    final int charA = 93101;
    final int charB = 93102;
    final String nameA = "R2AliceSingle";
    final String nameB = "R2BobSingle";
    Path dbFile = workDir.resolve("repro_a1_single.db");
    installCanonicalSchema(dbFile);
    String prevCooldown = System.getProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    System.setProperty(
        TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP,
        String.valueOf(TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS));
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedIsolatedTradeCharacters(conn, charA, nameA, charB, nameB, 81101L, 81102L);
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String tradeId = driveVersionedTradeToLocked(dao, charA, nameA, charB, nameB);

      Session bob = new Session("r2-" + charB, null, null);
      bob.account(nameB);
      bob.characterId(charB);
      Map<String, Object> ov = new HashMap<>();
      byte[] v2Payload = new PacketWriter().u32(2).toByteArray();

      driver.armSubstring(dbFile, "INSERT INTO p12_trade_escrow", FaultMode.SQLITE_IOERR, false, false);
      boolean threw = false;
      try {
        P12SocialService.handleWave3(
            dao, charB, bob, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, v2Payload), ov);
      } catch (RuntimeException unexpected) {
        threw = true;
      } finally {
        driver.disarm();
      }

      boolean memCleared =
          P12SocialService.currentTrade(charA) == null && P12SocialService.currentTrade(charB) == null;
      int resultCode = ov.get("Result") instanceof Number n ? n.intValue() : -1;
      String diskState;
      try (Connection raw = ChaosJdbcDriver.openRaw(dbFile)) {
        diskState =
            queryString(
                raw, "SELECT state FROM p12_trade_escrow WHERE trade_id='" + tradeId + "'");
      }
      ReconciliationReport reconcile = L093_P12TradeEscrowGuard.reconcile(dbFile, Map.of());
      var autopsy = L093_SaveGuardianAutopsyGuard.inspect(dbFile, Set.of());
      boolean ok =
          driver.wasFaultFired()
              && !threw
              && resultCode == 1
              && memCleared
              && "ROLLED_BACK".equals(diskState)
              && reconcile.consistent()
              && autopsy.healthy();
      return new ReproResult(
          "ReproA1",
          "P12 trade single-shot SQLITE_IOERR auto-rolls back to ROLLED_BACK with 0 orphan",
          ok ? "VERIFIED_CLEAN_ROLLBACK" : "FAILED",
          ok,
          String.format(
              Locale.ROOT,
              "faultFired=%s threw=%s result=%d memCleared=%s diskState=%s reconcileConsistent=%s autopsyHealthy=%s",
              driver.wasFaultFired(),
              threw,
              resultCode,
              memCleared,
              diskState,
              reconcile.consistent(),
              autopsy.healthy()));
    } finally {
      restoreCooldownProperty(prevCooldown);
      driver.disarm();
      deleteDbFiles(dbFile);
    }
  }

  /**
   * ReproA2: Persistent SQLITE_IOERR during P12 commitAtomicTrade + rollbackEscrowOnCommitFailure.
   * When I/O fault persists across rollbackEscrowOnCommitFailure, memory is cleared (memA=null,
   * memB=null) while disk p12_trade_escrow remains LOCKED; verifies L093_P12TradeEscrowGuard
   * reconcile detection, L093_SaveGuardianAutopsyGuard snapshot blocking, and guarded recovery.
   */
  private static ReproResult runReproA2PersistentIoErrAndGuards(
      ChaosJdbcDriver driver, Path workDir) throws Exception {
    final int charA = 93201;
    final int charB = 93202;
    final String nameA = "R2AlicePersist";
    final String nameB = "R2BobPersist";
    Path dbFile = workDir.resolve("repro_a2_persistent.db");
    installCanonicalSchema(dbFile);
    String prevCooldown = System.getProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    System.setProperty(
        TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP,
        String.valueOf(TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS));
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedIsolatedTradeCharacters(conn, charA, nameA, charB, nameB, 81201L, 81202L);
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String tradeId = driveVersionedTradeToLocked(dao, charA, nameA, charB, nameB);

      Session bob = new Session("r2-" + charB, null, null);
      bob.account(nameB);
      bob.characterId(charB);
      Map<String, Object> ov = new HashMap<>();
      byte[] v2Payload = new PacketWriter().u32(2).toByteArray();

      // Persistent fault: fails BOTH StockTradeSettlement commit AND rollbackEscrowOnCommitFailure.
      driver.armSubstring(dbFile, "INSERT INTO p12_trade_escrow", FaultMode.SQLITE_IOERR, false, true);
      try {
        P12SocialService.handleWave3(
            dao, charB, bob, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, v2Payload), ov);
      } catch (RuntimeException ignored) {
      } finally {
        driver.disarm();
      }

      boolean memDeleted =
          P12SocialService.currentTrade(charA) == null && P12SocialService.currentTrade(charB) == null;
      String diskState;
      try (Connection raw = ChaosJdbcDriver.openRaw(dbFile)) {
        diskState =
            queryString(
                raw, "SELECT state FROM p12_trade_escrow WHERE trade_id='" + tradeId + "'");
      }
      ReconciliationReport tear = L093_P12TradeEscrowGuard.reconcile(dbFile, Map.of());
      boolean tearDetected =
          !tear.consistent() && tear.dbOnlyActiveTradeIds().contains(tradeId + ":LOCKED");
      boolean autopsyBlocked = false;
      try {
        L093_SaveGuardianAutopsyGuard.assertSnapshotSafe(dbFile, Set.of());
      } catch (IllegalStateException expected) {
        autopsyBlocked = true;
      }

      // Verify L093_P12TradeEscrowGuard preserves memory snapshot on persistent fault and allows clean cancel.
      String guardedId = "tr-r2-guarded-" + charA;
      TradeEscrowState locked =
          new TradeEscrowState(
              guardedId, charA, charB, nameB, 100L, 0L, 50L, 0L, Set.of(), Set.of(), "LOCKED");
      Map<String, TradeEscrowState> guardedBook = new LinkedHashMap<>();
      guardedBook.put(guardedId, locked);
      dao.upsertTradeEscrow(guardedId, charA, charB, 100L, 50L, 0L, 0L, "", "", "LOCKED");
      EscrowMemorySnapshot snap =
          EscrowMemorySnapshot.capture(guardedId, locked, charA, System.currentTimeMillis(), Map.of(), null);
      TradeEscrowState committed =
          new TradeEscrowState(
              guardedId, charA, charB, nameB, 50L, 0L, 100L, 0L, Set.of(), Set.of(), "COMMITTED");
      driver.armSubstring(dbFile, "INSERT INTO p12_trade_escrow", FaultMode.SQLITE_IOERR, false, true);
      boolean guardPropagated = false;
      try {
        L093_P12TradeEscrowGuard.executeAtomicCommit(
            snap,
            () -> P12StockSaveBridge.commitBilateralTradeAtomic(dao, locked, committed, "", ""),
            () -> guardedBook.remove(guardedId),
            () -> guardedBook.remove(guardedId),
            s -> {
              guardedBook.remove(s.tradeId());
              if (s.existed()) {
                guardedBook.put(s.tradeId(), s.state());
              }
            });
      } catch (RuntimeException expected) {
        guardPropagated = true;
      } finally {
        driver.disarm();
      }
      boolean guardPreservedLocked =
          guardedBook.get(guardedId) != null && "LOCKED".equals(guardedBook.get(guardedId).status());

      boolean ok =
          driver.wasFaultFired()
              && memDeleted
              && "LOCKED".equals(diskState)
              && tearDetected
              && autopsyBlocked
              && guardPropagated
              && guardPreservedLocked;
      return new ReproResult(
          "ReproA2",
          "P12 trade persistent SQLITE_IOERR orphan detection + autopsy block + guard rollback",
          ok ? "REPRODUCED_AND_GUARDED" : "FAILED",
          ok,
          String.format(
              Locale.ROOT,
              "faultFired=%s memDeleted=%s diskState=%s tearDetected=%s autopsyBlocked=%s guardPropagated=%s guardPreservedLocked=%s",
              driver.wasFaultFired(),
              memDeleted,
              diskState,
              tearDetected,
              autopsyBlocked,
              guardPropagated,
              guardPreservedLocked));
    } finally {
      restoreCooldownProperty(prevCooldown);
      driver.disarm();
      deleteDbFiles(dbFile);
    }
  }

  /**
   * ReproB: Phase9MarketActivities.deliverPurchasedItem calls connection.setSavepoint(...) inside
   * WriteTxn (where JDBC autoCommit is still true), leaking autoCommit=false across WriteTxn.
   */
  private static ReproResult runReproB(Path workDir) throws Exception {
    Path dbFile = workDir.resolve("repro_b.db");
    installCanonicalSchema(dbFile);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      long epoch = FIXED_NOW_SEC / 1800L;
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO p9_market(oid, epoch, item, price, stock) "
                + "VALUES(101, " + epoch + ", 'Potion_Hp_01', 100, 12)");
      }
      boolean autoCommitBefore;
      boolean autoCommitAfterSavepoint;
      boolean savepointThrew = false;
      String savepointError = "";
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        autoCommitBefore = conn.getAutoCommit();
        try {
          var sp = conn.setSavepoint("p9_mkt_inv");
          conn.releaseSavepoint(sp);
        } catch (SQLException ex) {
          savepointThrew = true;
          savepointError = ex.getMessage();
        }
        autoCommitAfterSavepoint = conn.getAutoCommit();
        tx.rollback();
      }
      var p9 = new Phase9Endgame(db, 1L, workDir.toString(), FIXED_CLOCK, null);
      var shape =
          Phase9Wire.shapes().stream()
              .filter(s -> s.opcode() == 0x3356)
              .findFirst()
              .orElseThrow();
      byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(101L, 1)));
      Packet reply =
          Phase9GameplayRouter.dispatch(p9, signedPacket(0x3356, payload), null, 1, 0L);
      int replyStatus = reply != null && reply.body().length > 0 ? reply.body()[0] : -1;

      boolean leakedAutoCommit = autoCommitBefore && !autoCommitAfterSavepoint;
      boolean reproduced = leakedAutoCommit || savepointThrew;
      return new ReproResult(
          "ReproB",
          "Phase9MarketActivities.deliverPurchasedItem savepoint autoCommit leak under WriteTxn",
          reproduced ? "REPRODUCED" : "FAILED",
          reproduced,
          String.format(
              Locale.ROOT,
              "autoCommitBefore=%s autoCommitAfterSavepoint=%s savepointThrew=%s err=[%s] marketBuyReplyStatus=%d",
              autoCommitBefore,
              autoCommitAfterSavepoint,
              savepointThrew,
              savepointError,
              replyStatus));
    } finally {
      deleteDbFiles(dbFile);
    }
  }

  /**
   * ReproC: WriteTxn.rollback zombie transaction & TransactionRollback.connection autoCommit trap.
   */
  private static ReproResult runReproC(ChaosJdbcDriver driver, Path workDir) throws Exception {
    Path dbFile = workDir.resolve("repro_c.db");
    installCanonicalSchema(dbFile);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      boolean zombieDetected = false;
      String zombieErr = "";
      driver.armSubstring(dbFile, "ROLLBACK", FaultMode.SQLITE_BUSY, true, false);
      try (Connection conn = db.open()) {
        WriteTxn tx = new WriteTxn(conn);
        try {
          tx.rollback();
        } catch (SQLException ignoredBusy) {
        } finally {
          driver.disarm();
        }
        try {
          new WriteTxn(conn);
        } catch (SQLException nested) {
          zombieDetected =
              nested.getMessage() != null
                  && nested.getMessage().contains("cannot start a transaction within a transaction");
          zombieErr = nested.getMessage();
        }
        try (Statement cleanup = conn.createStatement()) {
          cleanup.execute("ROLLBACK");
        }
      }

      boolean autoCommitTrapDetected = false;
      boolean txnStillOpenAfterTrap = false;
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        Exception primary = new SQLException("simulated primary failure");
        TransactionRollback.connection(conn, primary);
        for (Throwable sup : primary.getSuppressed()) {
          if (sup.getMessage() != null
              && sup.getMessage().toLowerCase(Locale.ROOT).contains("auto-commit")) {
            autoCommitTrapDetected = true;
          }
        }
        try {
          st.execute("BEGIN IMMEDIATE");
        } catch (SQLException stillOpen) {
          txnStillOpenAfterTrap =
              stillOpen.getMessage() != null
                  && stillOpen.getMessage().contains("cannot start a transaction within a transaction");
        }
        st.execute("ROLLBACK");
      }

      boolean ok = zombieDetected && autoCommitTrapDetected && txnStillOpenAfterTrap;
      return new ReproResult(
          "ReproC",
          "WriteTxn.rollback zombie transaction & TransactionRollback.connection autoCommit trap",
          ok ? "REPRODUCED" : "FAILED",
          ok,
          String.format(
              Locale.ROOT,
              "zombieDetected=%s zombieErr=[%s] autoCommitTrap=%s txnStillOpen=%s",
              zombieDetected,
              zombieErr,
              autoCommitTrapDetected,
              txnStillOpenAfterTrap));
    } finally {
      driver.disarm();
      deleteDbFiles(dbFile);
    }
  }

  /**
   * ReproD: recoverPendingEscrows and settleExpiredListings swallow per-record SQLITE_IOERR
   * silently while records remain stranded on disk.
   */
  private static ReproResult runReproD(ChaosJdbcDriver driver, Path workDir) throws Exception {
    Path dbFile = workDir.resolve("repro_d.db");
    installCanonicalSchema(dbFile);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedItem(conn, 1L, 0, 0, 84001L, 3L, "Sword_Hero_01", 1, 4);
        seedItem(conn, 1L, 0, 1, 84002L, 5L, "Armor_Knight_01", 1, 6);
      }
      var tradeSvc = new TradeTransactionService(db, FIXED_CLOCK, 0L);
      var s = tradeSvc.beginOpenTrade(1L, 2L, "ChaosBob");
      tradeSvc.putItem(1L, s.tradeId(), 0, 0, 1, 84001L);

      driver.armSubstring(dbFile, "UPDATE trade_sessions", FaultMode.SQLITE_IOERR, false, false);
      TradeModels.RecoveryReport tradeReport;
      try {
        tradeReport = TradeTransactionService.recoverPendingEscrows(db);
      } finally {
        driver.disarm();
      }
      long remainingHeldTrade;
      try (Connection raw = ChaosJdbcDriver.openRaw(dbFile)) {
        remainingHeldTrade =
            queryLong(raw, "SELECT count(*) FROM trade_escrow_items WHERE state='HELD'");
      }
      boolean tradeSwallowed =
          tradeReport.sessionsRolledBack() == 0
              && tradeReport.itemsReturned() == 0
              && remainingHeldTrade == 1L;

      var listing =
          Phase9Auction.listItem(db, 1L, 0, 1, 1, 5000L, 1000L, 1, FIXED_NOW_SEC - 200_000L);
      driver.armSubstring(dbFile, "UPDATE auction_listings", FaultMode.SQLITE_IOERR, false, false);
      Phase9Auction.ExpiryReport auctionReport;
      try {
        auctionReport = Phase9Auction.settleExpiredListings(db, FIXED_NOW_SEC);
      } finally {
        driver.disarm();
      }
      String listingStatus;
      try (Connection raw = ChaosJdbcDriver.openRaw(dbFile)) {
        listingStatus =
            queryString(
                raw,
                "SELECT status FROM auction_listings WHERE listing_id=" + listing.listingId());
      }
      boolean auctionSwallowed =
          auctionReport.expiredReturned() == 0
              && auctionReport.wonSettled() == 0
              && "ACTIVE".equals(listingStatus);

      boolean ok = tradeSwallowed && auctionSwallowed;
      return new ReproResult(
          "ReproD",
          "recoverPendingEscrows & settleExpiredListings swallow SQLITE_IOERR silently",
          ok ? "REPRODUCED" : "FAILED",
          ok,
          String.format(
              Locale.ROOT,
              "tradeReport=%s remainingHeldTrade=%d auctionReport=%s listingStatus=%s",
              tradeReport,
              remainingHeldTrade,
              auctionReport,
              listingStatus));
    } finally {
      driver.disarm();
      deleteDbFiles(dbFile);
    }
  }

  /**
   * ReproE1: StockInventoryTransactions.UID_SEQUENCE static AtomicLong drifts permanently when a
   * transaction allocates a UID and subsequently rolls back.
   */
  private static ReproResult runReproE1(Path workDir) throws Exception {
    Path dbFile = workDir.resolve("repro_e1.db");
    installCanonicalSchema(dbFile);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      Class<?> sitClass = Class.forName("org.jfzr.feature.StockInventoryTransactions");
      Field seqField = sitClass.getDeclaredField("UID_SEQUENCE");
      seqField.setAccessible(true);
      AtomicLong uidSeq = (AtomicLong) seqField.get(null);
      long seqBefore = uidSeq.get();

      Method allocMethod =
          sitClass.getDeclaredMethod("allocateInventoryUidInTx", Connection.class);
      allocMethod.setAccessible(true);

      boolean rolledBack = false;
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        allocMethod.invoke(null, conn);
        tx.rollback();
        rolledBack = true;
      }
      long seqAfter = uidSeq.get();
      boolean drifted = rolledBack && seqAfter > seqBefore;
      return new ReproResult(
          "ReproE1",
          "StockInventoryTransactions.UID_SEQUENCE permanent static drift after tx rollback",
          drifted ? "REPRODUCED" : "FAILED",
          drifted,
          String.format(
              Locale.ROOT,
              "uidSeqBefore=%d uidSeqAfter=%d rolledBack=%s",
              seqBefore,
              seqAfter,
              rolledBack));
    } finally {
      deleteDbFiles(dbFile);
    }
  }

  /**
   * ReproE2: Phase9GameplayRouter splits business execution and Phase9Expansion.observe
   * (p9_wire_statistics) into two separate transactions.
   */
  private static ReproResult runReproE2(ChaosJdbcDriver driver, Path workDir) throws Exception {
    Path dbFile = workDir.resolve("repro_e2.db");
    installCanonicalSchema(dbFile);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open()) {
        seedItem(conn, 1L, 3, 0, 85001L, 1L, "Material_Accessory_01", 5, 0);
      }
      var p9 = new Phase9Endgame(db, 1L, workDir.toString(), FIXED_CLOCK, null);
      var shape =
          Phase9Wire.shapes().stream()
              .filter(s -> s.opcode() == 0x7373)
              .findFirst()
              .orElseThrow();
      byte[] payload =
          Phase9Wire.encode(new Phase9Wire.Request(shape, List.of("mat", 3, 0, 500L, 0, 2)));

      driver.armSubstring(dbFile, "p9_wire_statistics", FaultMode.SQLITE_IOERR, false, false);
      boolean replyDroppedByException = false;
      try {
        Phase9GameplayRouter.dispatch(p9, signedPacket(0x7373, payload), null, 1, 0L);
      } catch (SQLException expectedStatsIoErr) {
        replyDroppedByException = true;
      } finally {
        driver.disarm();
      }
      long committedListings;
      try (Connection raw = ChaosJdbcDriver.openRaw(dbFile)) {
        committedListings = queryLong(raw, "SELECT count(*) FROM p9_trades");
      }
      boolean reproduced = replyDroppedByException && committedListings == 1L;
      return new ReproResult(
          "ReproE2",
          "Phase9GameplayRouter split p9_wire_statistics txn drops reply after business commit",
          reproduced ? "REPRODUCED" : "FAILED",
          reproduced,
          String.format(
              Locale.ROOT,
              "replyDroppedByException=%s committedP9Trades=%d",
              replyDroppedByException,
              committedListings));
    } finally {
      driver.disarm();
      deleteDbFiles(dbFile);
    }
  }

  /**
   * ReproE3: SaveGuardianService.healthy only checks physical PRAGMA integrity_check and is blind
   * to logical orphan escrow records.
   */
  private static ReproResult runReproE3(Path workDir) throws Exception {
    Path dbFile = workDir.resolve("repro_e3.db");
    installCanonicalSchema(dbFile);
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
      bindInventoryBusiness(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
                + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms) "
                + "VALUES('tr-orphan-r2-1',1,2,'ChaosBob','ROLLED_BACK',0,1,1000,1000,0)");
        st.execute(
            "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,"
                + "item_row_id,grade,durability,stack_count,enhance_level,option_choice,tab,"
                + "origin_slot,state) "
                + "VALUES('tr-orphan-r2-1',1,99001,99001,'Sword_Hero_01',3,'RARE',80.25,1,5,NULL,0,0,'HELD')");
      }
    }

    boolean orphanSnapshotOk = false;
    boolean orphanRecover = true;
    SaveGuardianService guardian = new SaveGuardianService(dbFile, 2);
    try {
      Path manifest = guardian.snapshot();
      orphanSnapshotOk = manifest != null && Files.isRegularFile(manifest);
      orphanRecover = guardian.recoverIfNeeded();
    } finally {
      guardian.close();
    }
    AutopsyResult autopsy = performDiskAutopsy(dbFile, null);
    var guardAutopsy = L093_SaveGuardianAutopsyGuard.inspect(dbFile, Set.of());
    boolean detectorCaughtOrphan =
        autopsy.logicalOrphans() >= 1
            && autopsy.integrityOk()
            && guardAutopsy.physicallyHealthy()
            && !guardAutopsy.logicallyHealthy();
    boolean blindSpotReproduced = orphanSnapshotOk && !orphanRecover && detectorCaughtOrphan;

    deleteTree(dbFile.resolveSibling(dbFile.getFileName() + ".guard"));
    deleteDbFiles(dbFile);
    return new ReproResult(
        "ReproE3",
        "SaveGuardianService logical orphan blind spot vs loadlab & autopsy guard",
        blindSpotReproduced ? "REPRODUCED" : "FAILED",
        blindSpotReproduced,
        String.format(
            Locale.ROOT,
            "orphanSnapshotOk=%s orphanRecover=%s physicalIntegrity=%s autopsyLogicalOrphans=%d guardLogicallyHealthy=%s",
            orphanSnapshotOk,
            orphanRecover,
            autopsy.integrityOk(),
            autopsy.logicalOrphans(),
            guardAutopsy.logicallyHealthy()));
  }

  // ==================== Helpers ====================

  private static void restoreCooldownProperty(String prev) {
    if (prev == null) {
      System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    } else {
      System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, prev);
    }
  }

  private static void installLedgerSchema(Connection conn) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.economy.zenith.LedgerSchema");
    Method install = cls.getDeclaredMethod("install", Connection.class);
    install.setAccessible(true);
    install.invoke(null, conn);
  }

  private static Packet signedPacket(int opcode, byte[] body) {
    byte[] wire = java.util.Arrays.copyOf(body, body.length + 3);
    byte[] frame =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + wire.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode)
            .bytes(body)
            .u8(0)
            .toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static boolean tableExists(Connection conn, String table) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? String.valueOf(rs.getObject(1)) : "";
    }
  }

  private static List<String> queryLines(Connection conn, String sql) throws SQLException {
    List<String> out = new ArrayList<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      int cols = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= cols; i++) {
          if (i > 1) {
            sb.append('|');
          }
          sb.append(rs.getObject(i));
        }
        out.add(sb.toString());
      }
    }
    return out;
  }

  private static void copyDbFile(Path src, Path dst) throws Exception {
    deleteDbFiles(dst);
    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
  }

  private static void deleteDbFiles(Path dbFile) {
    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
      try {
        Files.deleteIfExists(Path.of(dbFile.toString() + suffix));
      } catch (Exception ignored) {
      }
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Collections.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
              });
    } catch (Exception ignored) {
    }
  }

  private static String jsonEscape(String s) {
    if (s == null) {
      return "";
    }
    return s.replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r");
  }

  private static String buildJsonSummary(
      List<PathReport> part1, List<ReproResult> part2, long totalElapsedMs) {
    int totalMidpoints = 0;
    int totalCases = 0;
    int totalPassed = 0;
    int totalFailed = 0;
    int totalDupes = 0;
    int totalEvaps = 0;
    int totalIntegrityFailures = 0;
    for (PathReport r : part1) {
      totalMidpoints += r.midpoints();
      totalCases += r.totalCases();
      totalPassed += r.passed();
      totalFailed += r.failed();
      totalDupes += r.dupesDetected();
      totalEvaps += r.evaporationsDetected();
      totalIntegrityFailures += r.integrityFailures();
    }
    int part2Passed = (int) part2.stream().filter(ReproResult::passed).count();
    int part2Failed = part2.size() - part2Passed;

    StringBuilder sb = new StringBuilder();
    sb.append("{\n");
    sb.append("  \"suite\": \"L093_ChaosMidTxCrashRecoveryR2Test\",\n");
    sb.append("  \"elapsed_ms\": ").append(totalElapsedMs).append(",\n");
    sb.append("  \"part1\": {\n");
    sb.append("    \"distinct_midpoints\": ").append(totalMidpoints).append(",\n");
    sb.append("    \"total_cases\": ").append(totalCases).append(",\n");
    sb.append("    \"passed\": ").append(totalPassed).append(",\n");
    sb.append("    \"failed\": ").append(totalFailed).append(",\n");
    sb.append("    \"dupes_detected\": ").append(totalDupes).append(",\n");
    sb.append("    \"evaporations_detected\": ").append(totalEvaps).append(",\n");
    sb.append("    \"integrity_failures\": ").append(totalIntegrityFailures).append(",\n");
    sb.append("    \"paths\": [\n");
    for (int i = 0; i < part1.size(); i++) {
      PathReport r = part1.get(i);
      sb.append("      {\"path\": \"").append(jsonEscape(r.pathName()))
          .append("\", \"midpoints\": ").append(r.midpoints())
          .append(", \"cases\": ").append(r.totalCases())
          .append(", \"passed\": ").append(r.passed())
          .append(", \"failed\": ").append(r.failed())
          .append(", \"committed\": ").append(r.committedCases())
          .append(", \"rolled_back\": ").append(r.rolledBackCases())
          .append(", \"dupes\": ").append(r.dupesDetected())
          .append(", \"evaps\": ").append(r.evaporationsDetected())
          .append(", \"integrity_failures\": ").append(r.integrityFailures())
          .append(", \"elapsed_ms\": ").append(r.elapsedMs())
          .append("}")
          .append(i + 1 < part1.size() ? "," : "")
          .append("\n");
    }
    sb.append("    ]\n");
    sb.append("  },\n");
    sb.append("  \"part2\": {\n");
    sb.append("    \"total\": ").append(part2.size()).append(",\n");
    sb.append("    \"passed\": ").append(part2Passed).append(",\n");
    sb.append("    \"failed\": ").append(part2Failed).append(",\n");
    sb.append("    \"repros\": [\n");
    for (int i = 0; i < part2.size(); i++) {
      ReproResult r = part2.get(i);
      sb.append("      {\"id\": \"").append(jsonEscape(r.id()))
          .append("\", \"status\": \"").append(jsonEscape(r.status()))
          .append("\", \"passed\": ").append(r.passed())
          .append(", \"title\": \"").append(jsonEscape(r.title()))
          .append("\", \"evidence\": \"").append(jsonEscape(r.evidence()))
          .append("\"}")
          .append(i + 1 < part2.size() ? "," : "")
          .append("\n");
    }
    sb.append("    ]\n");
    sb.append("  }\n");
    sb.append("}\n");
    return sb.toString();
  }

  // ==================== Standalone Main Entry ====================

  public static void main(String[] args) throws Exception {
    Path jsonOut = null;
    for (int i = 0; i < args.length - 1; i++) {
      if ("--json-out".equals(args[i])) {
        jsonOut = Path.of(args[i + 1]);
      }
    }

    long suiteStart = System.currentTimeMillis();
    Path workDir = Files.createTempDirectory("jfzr-l093-chaos-r2-");
    ChaosJdbcDriver driver = ChaosJdbcDriver.install();
    try {
      Map<String, PathSetup> setups = new LinkedHashMap<>();
      setups.put("Trade.putItem", buildTradePutItemSetup(workDir));
      setups.put("Trade.secondConfirmAndSettle", buildTradeSecondConfirmSetup(workDir));
      setups.put("Bank.putItem", buildBankPutItemSetup(workDir));
      setups.put("Bank.takeItem", buildBankTakeItemSetup(workDir));
      setups.put("Enhance.apply", buildEnhanceApplySetup(workDir));
      setups.put("Auction.Phase9Buyout", buildAuctionPhase9BuyoutSetup(workDir));
      setups.put("Auction.EscrowSettle", buildAuctionEscrowSettleSetup(workDir));

      List<PathReport> part1Reports = new ArrayList<>();
      for (Map.Entry<String, PathSetup> entry : setups.entrySet()) {
        PathReport report =
            runChaosSweepForPath(driver, workDir, entry.getKey(), entry.getValue());
        part1Reports.add(report);
        if (!report.failures().isEmpty()) {
          for (String f : report.failures()) {
            System.err.println("FAIL [Part1] " + f);
          }
        }
      }

      List<ReproResult> part2Results = runPart2Repros(driver, workDir);
      for (ReproResult r : part2Results) {
        if (!r.passed()) {
          System.err.println("FAIL [Part2] " + r.id() + ": " + r.evidence());
        }
      }

      long totalElapsed = System.currentTimeMillis() - suiteStart;
      String json = buildJsonSummary(part1Reports, part2Results, totalElapsed);
      System.out.print(json);
      if (jsonOut != null) {
        if (jsonOut.getParent() != null) {
          Files.createDirectories(jsonOut.getParent());
        }
        Files.writeString(jsonOut, json);
      }

      int totalMidpoints = part1Reports.stream().mapToInt(PathReport::midpoints).sum();
      int totalFailed = part1Reports.stream().mapToInt(PathReport::failed).sum();
      int totalDupes = part1Reports.stream().mapToInt(PathReport::dupesDetected).sum();
      int totalEvaps = part1Reports.stream().mapToInt(PathReport::evaporationsDetected).sum();
      int totalIntegrity = part1Reports.stream().mapToInt(PathReport::integrityFailures).sum();
      long part2Failed = part2Results.stream().filter(r -> !r.passed()).count();

      if (totalMidpoints < 443
          || totalFailed > 0
          || totalDupes > 0
          || totalEvaps > 0
          || totalIntegrity > 0
          || part2Failed > 0) {
        System.exit(1);
      }
    } finally {
      driver.disarm();
      ChaosJdbcDriver.uninstall();
      P12EconomyService.clearArbitrageCache(null);
      deleteTree(workDir);
    }
  }
}
