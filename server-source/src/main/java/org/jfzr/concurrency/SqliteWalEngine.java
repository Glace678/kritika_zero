package org.jfzr.concurrency;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lock-free read-only SQLite WAL pool + serialized single-writer reuse with
 * per-connection LRU PreparedStatement caching + Group-Commit write batching queue.
 */
public final class SqliteWalEngine implements AutoCloseable {
  private static final int STMT_CACHE_CAPACITY = 64;
  private static final int BATCH_QUEUE_CAPACITY = 4096;
  private static final int MAX_BATCH_SIZE = 64;
  private static final int BUSY_TIMEOUT_MS = 15_000;
  private static final long MMAP_BYTES = 33_554_432L;

  @FunctionalInterface
  public interface SqlFunction<I, O> {
    O apply(I input) throws Exception;
  }

  @FunctionalInterface
  public interface SqlWriteTask {
    void execute(Connection connection) throws Exception;
  }

  private record QueuedWrite(SqlWriteTask task, CompletableFuture<Void> future, boolean barrier) {}

  private static final class StatementCache extends LinkedHashMap<String, PreparedStatement> {
    private StatementCache() {
      super(STMT_CACHE_CAPACITY + 16, 0.75f, true);
    }

    @Override
    protected boolean removeEldestEntry(Map.Entry<String, PreparedStatement> eldest) {
      if (size() <= STMT_CACHE_CAPACITY) return false;
      closeQuietly(eldest.getValue());
      return true;
    }

    void closeAll() {
      for (PreparedStatement stmt : values()) closeQuietly(stmt);
      clear();
    }
  }

  private final class ManagedConnection {
    final Connection raw;
    final boolean readOnly;
    final StatementCache statements = new StatementCache();
    boolean explicitTxn;

    ManagedConnection(Connection raw, boolean readOnly) {
      this.raw = raw;
      this.readOnly = readOnly;
    }

    PreparedStatement acquireStatement(String sql, Connection ownerProxy) throws SQLException {
      PreparedStatement cached = statements.remove(sql);
      if (cached != null) {
        try {
          if (!cached.isClosed()) {
            cached.clearParameters();
            statementHits.increment();
            return wrapCachedStatement(sql, cached, ownerProxy);
          }
        } catch (SQLException ignored) {
          closeQuietly(cached);
        }
      }
      return wrapCachedStatement(sql, raw.prepareStatement(sql), ownerProxy);
    }

    private PreparedStatement wrapCachedStatement(
        String sql, PreparedStatement delegate, Connection ownerProxy) {
      AtomicBoolean handleClosed = new AtomicBoolean(false);
      AtomicInteger execSerial = new AtomicInteger();
      ResultSet[] activeRs = new ResultSet[1];
      InvocationHandler handler = (proxy, method, args) -> {
        String name = method.getName();
        if (method.getDeclaringClass() == Object.class) {
          return switch (name) {
            case "equals" -> proxy == args[0];
            case "hashCode" -> System.identityHashCode(proxy);
            default -> "SqliteWalPreparedStatement";
          };
        }
        if ("close".equals(name) && (args == null || args.length == 0)) {
          if (handleClosed.compareAndSet(false, true)) {
            execSerial.incrementAndGet();
            if (activeRs[0] != null) {
              closeQuietly(activeRs[0]);
              activeRs[0] = null;
            }
            try {
              if (!closed.get() && !delegate.isClosed()) {
                delegate.clearParameters();
                delegate.clearWarnings();
                PreparedStatement displaced = statements.put(sql, delegate);
                if (displaced != null && displaced != delegate) closeQuietly(displaced);
              } else {
                closeQuietly(delegate);
              }
            } catch (SQLException ex) {
              closeQuietly(delegate);
            }
          }
          return null;
        }
        if ("isClosed".equals(name) && (args == null || args.length == 0)) {
          return handleClosed.get() || ownerProxy.isClosed() || delegate.isClosed();
        }
        if (handleClosed.get() || ownerProxy.isClosed()) {
          throw new SQLException("Statement lease is closed");
        }
        if ("getConnection".equals(name)) return ownerProxy;
        if (name.startsWith("execute") || "getMoreResults".equals(name)) execSerial.incrementAndGet();
        try {
          Object out = method.invoke(delegate, args);
          if (out instanceof ResultSet rs) {
            activeRs[0] = rs;
            int snap = execSerial.get();
            AtomicBoolean rsClosed = new AtomicBoolean(false);
            return Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (rh, rm, ra) -> {
                  String rn = rm.getName();
                  if (rm.getDeclaringClass() == Object.class) {
                    return "equals".equals(rn) ? rh == ra[0] : System.identityHashCode(rh);
                  }
                  boolean stale = handleClosed.get() || ownerProxy.isClosed() || rsClosed.get() || execSerial.get() != snap;
                  if ("isClosed".equals(rn)) return stale || rs.isClosed();
                  if ("close".equals(rn)) {
                    if (rsClosed.compareAndSet(false, true)) {
                      activeRs[0] = null;
                      if (!stale) rs.close();
                    }
                    return null;
                  }
                  if (stale) throw new SQLException("Result set lease is closed");
                  if ("getStatement".equals(rn)) return proxy;
                  try {
                    return rm.invoke(rs, ra);
                  } catch (InvocationTargetException ite) {
                    throw ite.getTargetException();
                  }
                });
          }
          return out;
        } catch (InvocationTargetException ex) {
          throw ex.getTargetException();
        }
      };
      return (PreparedStatement) Proxy.newProxyInstance(
          PreparedStatement.class.getClassLoader(),
          new Class<?>[] {PreparedStatement.class},
          handler);
    }

    int cachedCount() {
      return statements.size();
    }

    void destroy() {
      statements.closeAll();
      closeQuietly(raw);
    }
  }

  private final Path dbFile;
  private final String jdbcUrl;
  private final int maxReaders;
  private final ConcurrentLinkedDeque<ManagedConnection> readPool = new ConcurrentLinkedDeque<>();
  private final AtomicInteger pooledReaders = new AtomicInteger();
  private final AtomicInteger activeLeases = new AtomicInteger();
  private final LongAdder statementHits = new LongAdder();
  private final Set<AutoCloseable> liveHandles = ConcurrentHashMap.newKeySet();
  private final ReentrantLock writerLock = new ReentrantLock(true);
  private ManagedConnection writerConn;
  private final ArrayBlockingQueue<QueuedWrite> writeQueue = new ArrayBlockingQueue<>(BATCH_QUEUE_CAPACITY);
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final Thread batchWorker;

  public SqliteWalEngine(Path dbFile) {
    this.dbFile = Objects.requireNonNull(dbFile, "dbFile").toAbsolutePath().normalize();
    this.jdbcUrl = "jdbc:sqlite:" + this.dbFile;
    this.maxReaders = Math.max(8, Runtime.getRuntime().availableProcessors() * 4);
    try {
      Class.forName("org.sqlite.JDBC");
    } catch (ClassNotFoundException ignored) {
    }
    initializeWalFile();
    this.batchWorker = new Thread(this::runBatchLoop, "jfzr-sqlite-wal-batch");
    this.batchWorker.setDaemon(true);
    this.batchWorker.start();
  }

  public Path file() { return this.dbFile; }
  public String url() { return this.jdbcUrl; }
  public long statementCacheHits() { return this.statementHits.sum(); }

  public int[] openLeaseCounts() {
    int cachedStmts = 0;
    for (ManagedConnection mc : readPool) cachedStmts += mc.cachedCount();
    if (writerConn != null) cachedStmts += writerConn.cachedCount();
    return new int[] {Math.max(0, activeLeases.get()), Math.max(0, pooledReaders.get()), cachedStmts};
  }

  private void initializeWalFile() {
    writerLock.lock();
    try {
      ManagedConnection writer = ensureWriterLocked();
      try (Statement stmt = writer.raw.createStatement()) {
        stmt.execute("PRAGMA journal_mode=WAL");
        stmt.execute("PRAGMA synchronous=NORMAL");
        stmt.execute("PRAGMA foreign_keys=ON");
        stmt.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MS);
        stmt.execute("PRAGMA wal_autocheckpoint=1000");
        stmt.execute("PRAGMA temp_store=MEMORY");
        stmt.execute("PRAGMA mmap_size=" + MMAP_BYTES);
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to initialize SQLite WAL engine: " + dbFile, ex);
    } finally {
      writerLock.unlock();
    }
  }

  private ManagedConnection ensureWriterLocked() throws SQLException {
    if (writerConn != null) {
      try {
        if (!writerConn.raw.isClosed()) return writerConn;
      } catch (SQLException ignored) {
      }
      writerConn.destroy();
      writerConn = null;
    }
    Connection raw = DriverManager.getConnection(jdbcUrl);
    configureConnection(raw, false);
    writerConn = new ManagedConnection(raw, false);
    return writerConn;
  }

  private static void configureConnection(Connection raw, boolean readOnly) throws SQLException {
    try (Statement stmt = raw.createStatement()) {
      stmt.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MS);
      stmt.execute("PRAGMA foreign_keys=ON");
      stmt.execute("PRAGMA synchronous=NORMAL");
      stmt.execute("PRAGMA temp_store=MEMORY");
      stmt.execute("PRAGMA mmap_size=" + MMAP_BYTES);
      if (readOnly) stmt.execute("PRAGMA query_only=ON");
    }
  }

  private ManagedConnection borrowReader() throws SQLException {
    ensureOpen();
    while (true) {
      ManagedConnection candidate = readPool.pollFirst();
      if (candidate == null) break;
      pooledReaders.decrementAndGet();
      try {
        if (!candidate.raw.isClosed()) return candidate;
      } catch (SQLException ignored) {
      }
      candidate.destroy();
    }
    Connection raw = DriverManager.getConnection(jdbcUrl);
    configureConnection(raw, true);
    return new ManagedConnection(raw, true);
  }

  private void releaseReader(ManagedConnection reader) {
    if (reader == null) return;
    if (closed.get()) {
      reader.destroy();
      return;
    }
    try {
      if (reader.raw.isClosed()) {
        reader.destroy();
        return;
      }
      if (!reader.raw.getAutoCommit()) {
        try { reader.raw.rollback(); } catch (SQLException ignored) {}
        reader.raw.setAutoCommit(true);
      }
    } catch (SQLException ex) {
      reader.destroy();
      return;
    }
    if (pooledReaders.incrementAndGet() <= maxReaders) {
      readPool.offerFirst(reader);
    } else {
      pooledReaders.decrementAndGet();
      reader.destroy();
    }
  }

  private void releaseWriterLocked() {
    if (writerConn == null) return;
    try {
      if (writerConn.explicitTxn) {
        try (Statement stmt = writerConn.raw.createStatement()) { stmt.execute("ROLLBACK"); }
        catch (SQLException ignored) {}
        writerConn.explicitTxn = false;
      }
      if (!writerConn.raw.getAutoCommit()) {
        try { writerConn.raw.rollback(); } catch (SQLException ignored) {}
        writerConn.raw.setAutoCommit(true);
      }
    } catch (SQLException ex) {
      writerConn.destroy();
      writerConn = null;
    }
  }

  public Connection openReadOnly() throws SQLException {
    ManagedConnection reader = borrowReader();
    activeLeases.incrementAndGet();
    AtomicBoolean handleClosed = new AtomicBoolean(false);
    Connection[] box = new Connection[1];
    InvocationHandler handler = (proxy, method, args) -> {
      String name = method.getName();
      if ("close".equals(name) && (args == null || args.length == 0)) {
        if (handleClosed.compareAndSet(false, true)) {
          liveHandles.remove(box[0]);
          activeLeases.decrementAndGet();
          releaseReader(reader);
        }
        return null;
      }
      if ("isClosed".equals(name) && (args == null || args.length == 0)) return handleClosed.get() || closed.get();
      if ("isReadOnly".equals(name) && (args == null || args.length == 0)) return Boolean.TRUE;
      if (handleClosed.get() || closed.get()) throw new SQLException("Read-only WAL connection handle already closed");
      if ("prepareStatement".equals(name) && args != null && args.length == 1 && args[0] instanceof String sql) {
        return reader.acquireStatement(sql, (Connection) proxy);
      }
      try {
        return method.invoke(reader.raw, args);
      } catch (InvocationTargetException ex) {
        throw ex.getTargetException();
      }
    };
    Connection proxy = (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, handler);
    box[0] = proxy;
    liveHandles.add(proxy);
    return proxy;
  }

  public Connection openRouting() throws SQLException {
    ensureOpen();
    activeLeases.incrementAndGet();
    RoutingConnectionHandler routing = new RoutingConnectionHandler();
    Connection proxy = (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, routing);
    routing.selfProxy = proxy;
    liveHandles.add(proxy);
    return proxy;
  }

  private final class RoutingConnectionHandler implements InvocationHandler {
    private Connection selfProxy;
    private ManagedConnection borrowedReader;
    private ManagedConnection lockedWriter;
    private boolean handleClosed;
    private final List<AutoCloseable> childStatements = new ArrayList<>(4);

    private ManagedConnection ensureReader() throws SQLException {
      if (lockedWriter != null) return lockedWriter;
      if (borrowedReader == null) borrowedReader = borrowReader();
      return borrowedReader;
    }

    private ManagedConnection escalateToWriter() throws SQLException {
      if (lockedWriter != null) return lockedWriter;
      if (borrowedReader != null) {
        releaseReader(borrowedReader);
        borrowedReader = null;
      }
      writerLock.lock();
      try {
        lockedWriter = ensureWriterLocked();
        return lockedWriter;
      } catch (SQLException | RuntimeException ex) {
        lockedWriter = null;
        writerLock.unlock();
        throw ex;
      }
    }

    private Statement wrapStatement(Statement rawStmt, ManagedConnection owner) {
      AtomicBoolean stClosed = new AtomicBoolean(false);
      InvocationHandler stmtHandler = (proxy, method, args) -> {
        String mName = method.getName();
        if (method.getDeclaringClass() == Object.class) {
          return "equals".equals(mName) ? proxy == args[0] : System.identityHashCode(proxy);
        }
        if ("close".equals(mName) && (args == null || args.length == 0)) {
          if (stClosed.compareAndSet(false, true)) closeQuietly(rawStmt);
          return null;
        }
        if ("isClosed".equals(mName) && (args == null || args.length == 0)) {
          return stClosed.get() || handleClosed || closed.get() || rawStmt.isClosed();
        }
        if (stClosed.get() || handleClosed || closed.get()) {
          throw new SQLException("Statement lease is closed");
        }
        if ("getConnection".equals(mName)) return selfProxy;
        if (("execute".equals(mName) || "executeUpdate".equals(mName) || "addBatch".equals(mName))
            && args != null && args.length >= 1 && args[0] instanceof String sqlText) {
          String upper = stripLeadingSqlNoise(sqlText);
          try {
            Object res = method.invoke(rawStmt, args);
            if (owner == lockedWriter) trackExplicitTxn(owner, upper);
            return res;
          } catch (InvocationTargetException ex) {
            throw ex.getTargetException();
          }
        }
        try {
          return method.invoke(rawStmt, args);
        } catch (InvocationTargetException ex) {
          throw ex.getTargetException();
        }
      };
      Statement wrapped = (Statement) Proxy.newProxyInstance(
          Statement.class.getClassLoader(), new Class<?>[] {Statement.class}, stmtHandler);
      childStatements.add(wrapped);
      return wrapped;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      String name = method.getName();
      if ("close".equals(name) && (args == null || args.length == 0)) {
        if (!handleClosed) {
          handleClosed = true;
          liveHandles.remove(selfProxy);
          activeLeases.decrementAndGet();
          for (AutoCloseable child : childStatements) closeQuietly(child);
          childStatements.clear();
          if (borrowedReader != null) {
            releaseReader(borrowedReader);
            borrowedReader = null;
          }
          if (lockedWriter != null) {
            try { releaseWriterLocked(); }
            finally { lockedWriter = null; writerLock.unlock(); }
          }
        }
        return null;
      }
      if ("isClosed".equals(name) && (args == null || args.length == 0)) return handleClosed || closed.get();
      if ("equals".equals(name) && args != null && args.length == 1) return proxy == args[0];
      if ("hashCode".equals(name) && (args == null || args.length == 0)) return System.identityHashCode(proxy);
      if ("toString".equals(name) && (args == null || args.length == 0)) return "SqliteWalRoutingConnection[" + dbFile + "]";
      if (handleClosed || closed.get()) throw new SQLException("SQLite lease is closed");

      if ("setAutoCommit".equals(name) && args != null && args.length == 1 && args[0] instanceof Boolean auto) {
        if (!auto) {
          escalateToWriter().raw.setAutoCommit(false);
        } else if (lockedWriter != null) {
          lockedWriter.raw.setAutoCommit(true);
        }
        return null;
      }
      if ("getAutoCommit".equals(name) && (args == null || args.length == 0)) {
        return lockedWriter != null ? lockedWriter.raw.getAutoCommit() : Boolean.TRUE;
      }
      if ("commit".equals(name) || "rollback".equals(name) || "setSavepoint".equals(name) || "releaseSavepoint".equals(name)) {
        ManagedConnection writer = escalateToWriter();
        try {
          Object result = method.invoke(writer.raw, args);
          if ("commit".equals(name) || ("rollback".equals(name) && (args == null || args.length == 0))) {
            writer.explicitTxn = false;
          }
          return result;
        } catch (InvocationTargetException ex) {
          throw ex.getTargetException();
        }
      }
      if ("prepareStatement".equals(name) && args != null && args.length >= 1 && args[0] instanceof String sql) {
        boolean pureRead = lockedWriter == null && isPureReadOnlySql(sql);
        ManagedConnection target = pureRead ? ensureReader() : escalateToWriter();
        if (args.length == 1) {
          PreparedStatement ps = target.acquireStatement(sql, selfProxy);
          childStatements.add(ps);
          return ps;
        }
        try {
          return method.invoke(target.raw, args);
        } catch (InvocationTargetException ex) {
          throw ex.getTargetException();
        }
      }
      if ("createStatement".equals(name)) {
        ManagedConnection writer = escalateToWriter();
        try {
          return wrapStatement((Statement) method.invoke(writer.raw, args), writer);
        } catch (InvocationTargetException ex) {
          throw ex.getTargetException();
        }
      }
      ManagedConnection target = lockedWriter != null ? lockedWriter : escalateToWriter();
      try {
        return method.invoke(target.raw, args);
      } catch (InvocationTargetException ex) {
        throw ex.getTargetException();
      }
    }
  }

  private static void trackExplicitTxn(ManagedConnection conn, String upperSql) {
    if (upperSql.startsWith("BEGIN")) {
      conn.explicitTxn = true;
    } else if ((upperSql.startsWith("COMMIT") || upperSql.startsWith("END") || upperSql.startsWith("ROLLBACK"))
        && !upperSql.contains("TO ")) {
      conn.explicitTxn = false;
    }
  }

  public static boolean isPureReadOnlySql(String sql) {
    if (sql == null) return false;
    String upper = stripLeadingSqlNoise(sql);
    if (!upper.startsWith("SELECT") && !upper.startsWith("WITH")) return false;
    return upper.indexOf(';') < 0
        && !upper.contains("INSERT ")
        && !upper.contains("UPDATE ")
        && !upper.contains("DELETE ")
        && !upper.contains("REPLACE ")
        && !upper.contains("CREATE ")
        && !upper.contains("DROP ")
        && !upper.contains("ALTER ");
  }

  private static String stripLeadingSqlNoise(String sql) {
    int len = sql.length(), idx = 0;
    while (idx < len) {
      char ch = sql.charAt(idx);
      if (Character.isWhitespace(ch)) { idx++; continue; }
      if (ch == '-' && idx + 1 < len && sql.charAt(idx + 1) == '-') {
        idx += 2;
        while (idx < len && sql.charAt(idx) != '\n') idx++;
        continue;
      }
      if (ch == '/' && idx + 1 < len && sql.charAt(idx + 1) == '*') {
        idx += 2;
        while (idx + 1 < len && !(sql.charAt(idx) == '*' && sql.charAt(idx + 1) == '/')) idx++;
        idx = Math.min(len, idx + 2);
        continue;
      }
      break;
    }
    return sql.substring(idx, Math.min(len, idx + 128)).toUpperCase(Locale.ROOT);
  }

  public <T> T withReadOnly(SqlFunction<Connection, T> action) {
    Objects.requireNonNull(action, "action");
    try (Connection conn = openReadOnly()) {
      return action.apply(conn);
    } catch (RuntimeException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new IllegalStateException("Read-only WAL query failed", ex);
    }
  }

  public <T> T withWriteTxn(SqlFunction<Connection, T> action) {
    Objects.requireNonNull(action, "action");
    if (closed.get()) throw new IllegalStateException("SQLite WAL engine is closed: " + dbFile);
    writerLock.lock();
    try {
      ManagedConnection writer = ensureWriterLocked();
      try (Statement stmt = writer.raw.createStatement()) {
        stmt.execute("BEGIN IMMEDIATE");
        writer.explicitTxn = true;
        try {
          T out = action.apply(writer.raw);
          stmt.execute("COMMIT");
          writer.explicitTxn = false;
          return out;
        } catch (Throwable err) {
          try { stmt.execute("ROLLBACK"); } catch (SQLException ignored) {}
          writer.explicitTxn = false;
          if (err instanceof RuntimeException runtimeEx) throw runtimeEx;
          throw new IllegalStateException("SQLite write transaction rolled back", err);
        }
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("SQLite write transaction failed", ex);
    } finally {
      releaseWriterLocked();
      writerLock.unlock();
    }
  }

  public CompletableFuture<Void> enqueueWrite(SqlWriteTask task) {
    Objects.requireNonNull(task, "task");
    if (closed.get()) return CompletableFuture.failedFuture(new SQLException("SQLite WAL engine is closed: " + dbFile));
    CompletableFuture<Void> future = new CompletableFuture<>();
    if (!writeQueue.offer(new QueuedWrite(task, future, false))) {
      try {
        withWriteTxn(conn -> { task.execute(conn); return null; });
        future.complete(null);
      } catch (Throwable err) {
        future.completeExceptionally(err);
      }
    }
    return future;
  }

  public void flushWrites(Duration timeout) {
    Duration effective = timeout == null ? Duration.ofSeconds(10) : timeout;
    if (closed.get() && writeQueue.isEmpty()) return;
    CompletableFuture<Void> barrierFuture = new CompletableFuture<>();
    try {
      if (!writeQueue.offer(new QueuedWrite(conn -> {}, barrierFuture, true), effective.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new IllegalStateException("Timed out enqueuing WAL write flush barrier");
      }
      barrierFuture.get(effective.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while flushing WAL write queue", ex);
    } catch (TimeoutException ex) {
      throw new IllegalStateException("Timed out flushing WAL write queue", ex);
    } catch (Exception ex) {
      throw new IllegalStateException("Failed flushing WAL write queue", ex);
    }
  }

  private void runBatchLoop() {
    List<QueuedWrite> batch = new ArrayList<>(MAX_BATCH_SIZE);
    while (!closed.get() || !writeQueue.isEmpty()) {
      try {
        QueuedWrite first = writeQueue.poll(100, TimeUnit.MILLISECONDS);
        if (first == null) continue;
        batch.clear();
        batch.add(first);
        writeQueue.drainTo(batch, MAX_BATCH_SIZE - 1);
        executeCoalescedBatch(batch);
      } catch (InterruptedException ignored) {
        if (closed.get() && writeQueue.isEmpty()) break;
      } catch (Throwable unexpected) {
        for (QueuedWrite item : batch) {
          if (!item.future().isDone()) item.future().completeExceptionally(unexpected);
        }
      }
    }
  }

  private void executeCoalescedBatch(List<QueuedWrite> batch) {
    List<QueuedWrite> succeeded = new ArrayList<>(batch.size());
    writerLock.lock();
    try {
      ManagedConnection writer = ensureWriterLocked();
      try (Statement stmt = writer.raw.createStatement()) {
        stmt.execute("BEGIN IMMEDIATE");
        writer.explicitTxn = true;
        int idx = 0;
        for (QueuedWrite item : batch) {
          if (item.barrier()) { succeeded.add(item); continue; }
          String sp = "s02_b" + (idx++);
          stmt.execute("SAVEPOINT " + sp);
          try {
            item.task().execute(writer.raw);
            stmt.execute("RELEASE SAVEPOINT " + sp);
            succeeded.add(item);
          } catch (Throwable taskErr) {
            try {
              stmt.execute("ROLLBACK TO SAVEPOINT " + sp);
              stmt.execute("RELEASE SAVEPOINT " + sp);
            } catch (SQLException ignored) {}
            item.future().completeExceptionally(taskErr);
          }
        }
        stmt.execute("COMMIT");
        writer.explicitTxn = false;
      }
    } catch (Throwable batchErr) {
      for (QueuedWrite item : batch) {
        if (!item.future().isDone()) item.future().completeExceptionally(batchErr);
      }
      return;
    } finally {
      releaseWriterLocked();
      writerLock.unlock();
    }
    for (QueuedWrite ok : succeeded) ok.future().complete(null);
  }

  private void ensureOpen() throws SQLException {
    if (closed.get()) throw new SQLException("SQLite WAL engine is closed: " + dbFile);
  }

  private static void closeQuietly(AutoCloseable closeable) {
    if (closeable != null) {
      try { closeable.close(); } catch (Exception ignored) {}
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    batchWorker.interrupt();
    try { batchWorker.join(3000L); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
    for (AutoCloseable handle : List.copyOf(liveHandles)) closeQuietly(handle);
    liveHandles.clear();
    QueuedWrite pending;
    while ((pending = writeQueue.poll()) != null) {
      pending.future().completeExceptionally(new SQLException("Database closed"));
    }
    ManagedConnection reader;
    while ((reader = readPool.pollFirst()) != null) {
      pooledReaders.decrementAndGet();
      reader.destroy();
    }
    writerLock.lock();
    try {
      if (writerConn != null) {
        writerConn.destroy();
        writerConn = null;
      }
    } finally {
      writerLock.unlock();
    }
    if (Files.isRegularFile(this.dbFile)) {
      try (Connection ck = DriverManager.getConnection(this.jdbcUrl); Statement st = ck.createStatement()) {
        st.execute("PRAGMA busy_timeout=250");
        try (ResultSet ignored = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {}
      } catch (SQLException ignored) {}
    }
  }
}
