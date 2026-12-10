package org.jfzr.concurrency;

import io.netty.util.concurrent.EventExecutor;
import io.netty.util.internal.ThreadExecutorMap;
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
import java.util.Collections;
import java.util.IdentityHashMap;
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
 * Thread-safe SQLite WAL read/write separation engine with pooled read-only connections,
 * per-reader LRU PreparedStatement caching, serialized single-writer reuse, and a FIFO
 * Group-Commit write batching queue.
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
      if (size() <= STMT_CACHE_CAPACITY) {
        return false;
      }
      closeQuietly(eldest.getValue());
      return true;
    }

    synchronized PreparedStatement take(String sql) {
      return remove(sql);
    }

    synchronized PreparedStatement store(String sql, PreparedStatement stmt) {
      return put(sql, stmt);
    }

    synchronized int count() {
      return size();
    }

    synchronized void closeAll() {
      for (PreparedStatement stmt : values()) {
        closeQuietly(stmt);
      }
      clear();
    }
  }

  private static Object handleObjectMethod(Object proxy, String name, Object[] args, String label) {
    return switch (name) {
      case "equals" -> proxy == (args != null && args.length > 0 ? args[0] : null);
      case "hashCode" -> System.identityHashCode(proxy);
      case "toString" -> label;
      default -> label;
    };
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

    PreparedStatement acquireStatement(String sql, Connection ownerProxy, boolean cacheable)
        throws SQLException {
      if (cacheable && readOnly) {
        PreparedStatement cached = statements.take(sql);
        if (cached != null) {
          try {
            if (!cached.isClosed()) {
              cached.clearParameters();
              cached.clearWarnings();
              statementHits.increment();
              return wrapCachedStatement(sql, cached, ownerProxy, true);
            }
          } catch (SQLException ignored) {
            closeQuietly(cached);
          }
        }
      }
      return wrapCachedStatement(sql, raw.prepareStatement(sql), ownerProxy, cacheable && readOnly);
    }

    private PreparedStatement wrapCachedStatement(
        String sql, PreparedStatement delegate, Connection ownerProxy, boolean allowReturn) {
      AtomicBoolean handleClosed = new AtomicBoolean(false);
      AtomicInteger execSerial = new AtomicInteger();
      ResultSet[] activeRs = new ResultSet[1];
      AtomicBoolean clean = new AtomicBoolean(allowReturn);
      InvocationHandler handler = (proxy, method, args) -> {
        String name = method.getName();
        if (method.getDeclaringClass() == Object.class) {
          return handleObjectMethod(proxy, name, args, "SqliteWalPreparedStatement");
        }
        if ("close".equals(name) && (args == null || args.length == 0)) {
          if (handleClosed.compareAndSet(false, true)) {
            execSerial.incrementAndGet();
            if (activeRs[0] != null) {
              closeQuietly(activeRs[0]);
              activeRs[0] = null;
            }
            try {
              if (clean.get() && !closed.get() && !delegate.isClosed()) {
                delegate.clearParameters();
                delegate.clearBatch();
                delegate.clearWarnings();
                PreparedStatement displaced = statements.store(sql, delegate);
                if (displaced != null && displaced != delegate) {
                  closeQuietly(displaced);
                }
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
        if ("getConnection".equals(name)) {
          return ownerProxy;
        }
        boolean bind = name.startsWith("set") && args != null && args.length >= 2 && args[0] instanceof Integer;
        if (!bind && !"clearParameters".equals(name) && !"executeQuery".equals(name) && !"getResultSet".equals(name)) {
          clean.set(false);
        }
        if (name.startsWith("execute") || "getMoreResults".equals(name)) {
          execSerial.incrementAndGet();
        }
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
                    return handleObjectMethod(rh, rn, ra, "SqliteWalResultSet");
                  }
                  boolean stale =
                      handleClosed.get() || ownerProxy.isClosed() || rsClosed.get() || execSerial.get() != snap;
                  if ("isClosed".equals(rn)) {
                    return stale || rs.isClosed();
                  }
                  if ("close".equals(rn)) {
                    if (rsClosed.compareAndSet(false, true)) {
                      activeRs[0] = null;
                      if (!stale) {
                        rs.close();
                      }
                    }
                    return null;
                  }
                  if (stale) {
                    throw new SQLException("Result set lease is closed");
                  }
                  if ("getStatement".equals(rn)) {
                    return proxy;
                  }
                  try {
                    return rm.invoke(rs, ra);
                  } catch (InvocationTargetException ite) {
                    throw ite.getTargetException();
                  }
                });
          }
          return out;
        } catch (InvocationTargetException ex) {
          clean.set(false);
          throw ex.getTargetException();
        }
      };
      return (PreparedStatement) Proxy.newProxyInstance(
          PreparedStatement.class.getClassLoader(),
          new Class<?>[] {PreparedStatement.class},
          handler);
    }

    int cachedCount() {
      return statements.count();
    }

    void destroy() {
      statements.closeAll();
      closeQuietly(raw);
    }
  }

  private static final class LoopTurn {
    ManagedConnection idle;
    boolean ended;
  }

  private final Path dbFile;
  private final String jdbcUrl;
  private final int maxReaders;
  private final ConcurrentLinkedDeque<ManagedConnection> readPool = new ConcurrentLinkedDeque<>();
  private final Map<EventExecutor, LoopTurn> loopTurns = new IdentityHashMap<>();
  private final AtomicInteger pooledReaders = new AtomicInteger();
  private final AtomicInteger activeLeases = new AtomicInteger();
  private final LongAdder statementHits = new LongAdder();
  private final Set<AutoCloseable> liveHandles = ConcurrentHashMap.newKeySet();
  private final ReentrantLock writerLock = new ReentrantLock(true);
  private volatile ManagedConnection writerConn;
  private int writerBorrowDepth;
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
    int loopIdle = 0;
    synchronized (loopTurns) {
      for (LoopTurn t : loopTurns.values()) {
        if (t.idle != null) {
          loopIdle++;
          cachedStmts += t.idle.cachedCount();
        }
      }
    }
    for (ManagedConnection mc : readPool) {
      cachedStmts += mc.cachedCount();
    }
    ManagedConnection w = this.writerConn;
    if (w != null) {
      cachedStmts += w.cachedCount();
    }
    return new int[] {
        Math.max(0, activeLeases.get()),
        Math.max(0, pooledReaders.get()) + loopIdle,
        cachedStmts
    };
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
        if (!writerConn.raw.isClosed()) {
          return writerConn;
        }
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
      if (readOnly) {
        stmt.execute("PRAGMA query_only=ON");
      }
    }
  }

  private EventExecutor currentLoop() {
    EventExecutor exec = ThreadExecutorMap.currentExecutor();
    return (exec != null && exec.inEventLoop() && !exec.isShuttingDown()) ? exec : null;
  }

  private LoopTurn ensureLoopTurn(EventExecutor exec) {
    if (exec == null) {
      return null;
    }
    synchronized (loopTurns) {
      if (closed.get()) {
        return null;
      }
      LoopTurn existing = loopTurns.get(exec);
      if (existing != null) {
        return existing.ended ? null : existing;
      }
      LoopTurn created = new LoopTurn();
      loopTurns.put(exec, created);
      try {
        exec.terminationFuture().addListener(ignored -> retireLoopTurn(exec, created));
        return created;
      } catch (RuntimeException stopped) {
        loopTurns.remove(exec, created);
        return null;
      }
    }
  }

  private void retireLoopTurn(EventExecutor exec, LoopTurn turn) {
    ManagedConnection idle;
    synchronized (loopTurns) {
      loopTurns.remove(exec, turn);
      turn.ended = true;
      idle = turn.idle;
      turn.idle = null;
    }
    if (idle != null) {
      idle.destroy();
    }
  }

  private void retireCurrentLoopIdleReader() {
    EventExecutor exec = currentLoop();
    if (exec == null) {
      return;
    }
    ManagedConnection idle = null;
    synchronized (loopTurns) {
      LoopTurn turn = loopTurns.get(exec);
      if (turn != null && turn.idle != null) {
        idle = turn.idle;
        turn.idle = null;
      }
    }
    if (idle != null) {
      idle.destroy();
    }
  }

  private ManagedConnection borrowReader(LoopTurn turn) throws SQLException {
    ensureOpen();
    if (turn != null) {
      ManagedConnection loopCandidate = null;
      synchronized (loopTurns) {
        if (!turn.ended && turn.idle != null) {
          loopCandidate = turn.idle;
          turn.idle = null;
        }
      }
      if (loopCandidate != null) {
        try {
          if (!loopCandidate.raw.isClosed()) {
            return loopCandidate;
          }
        } catch (SQLException ignored) {
        }
        loopCandidate.destroy();
      }
    }
    while (true) {
      ManagedConnection candidate = readPool.pollFirst();
      if (candidate == null) {
        break;
      }
      pooledReaders.decrementAndGet();
      try {
        if (!candidate.raw.isClosed()) {
          return candidate;
        }
      } catch (SQLException ignored) {
      }
      candidate.destroy();
    }
    Connection raw = DriverManager.getConnection(jdbcUrl);
    configureConnection(raw, true);
    return new ManagedConnection(raw, true);
  }

  private void releaseReader(ManagedConnection reader, LoopTurn turn) {
    if (reader == null) {
      return;
    }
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
    if (turn != null) {
      synchronized (loopTurns) {
        if (!closed.get() && !turn.ended && turn.idle == null) {
          turn.idle = reader;
          return;
        }
      }
    }
    if (pooledReaders.incrementAndGet() <= maxReaders) {
      readPool.offerFirst(reader);
    } else {
      pooledReaders.decrementAndGet();
      reader.destroy();
    }
  }

  private void releaseWriterLocked() {
    if (writerConn == null) {
      return;
    }
    try {
      if (writerConn.explicitTxn) {
        try (Statement stmt = writerConn.raw.createStatement()) {
          stmt.execute("ROLLBACK");
        } catch (SQLException ignored) {}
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
    LoopTurn turn = ensureLoopTurn(currentLoop());
    ManagedConnection reader = borrowReader(turn);
    activeLeases.incrementAndGet();
    AtomicBoolean handleClosed = new AtomicBoolean(false);
    List<AutoCloseable> children = Collections.synchronizedList(new ArrayList<>(4));
    Connection[] box = new Connection[1];
    InvocationHandler handler = (proxy, method, args) -> {
      String name = method.getName();
      if (method.getDeclaringClass() == Object.class) {
        return handleObjectMethod(proxy, name, args, "SqliteWalReadOnlyConnection[" + dbFile + "]");
      }
      if ("close".equals(name) && (args == null || args.length == 0)) {
        if (handleClosed.compareAndSet(false, true)) {
          liveHandles.remove(box[0]);
          activeLeases.decrementAndGet();
          synchronized (children) {
            for (AutoCloseable child : children) {
              closeQuietly(child);
            }
            children.clear();
          }
          releaseReader(reader, turn);
        }
        return null;
      }
      if ("isClosed".equals(name) && (args == null || args.length == 0)) {
        return handleClosed.get() || closed.get();
      }
      if ("isReadOnly".equals(name) && (args == null || args.length == 0)) {
        return Boolean.TRUE;
      }
      if (handleClosed.get() || closed.get()) {
        throw new SQLException("Read-only WAL connection handle already closed");
      }
      if ("prepareStatement".equals(name) && args != null && args.length == 1 && args[0] instanceof String sql) {
        PreparedStatement ps = reader.acquireStatement(sql, (Connection) proxy, isPureReadOnlySql(sql));
        children.add(ps);
        return ps;
      }
      try {
        Object res = method.invoke(reader.raw, args);
        if (res instanceof AutoCloseable c && res instanceof Statement) {
          children.add(c);
        }
        return res;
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
    LoopTurn turn = ensureLoopTurn(currentLoop());
    RoutingConnectionHandler routing = new RoutingConnectionHandler(turn);
    Connection proxy = (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, routing);
    routing.selfProxy = proxy;
    liveHandles.add(proxy);
    return proxy;
  }

  private final class RoutingConnectionHandler implements InvocationHandler {
    private final LoopTurn loopTurn;
    private Connection selfProxy;
    private ManagedConnection borrowedReader;
    private ManagedConnection lockedWriter;
    private Thread writerOwnerThread;
    private boolean desiredAutoCommit = true;
    private boolean readerInDeferredTx;
    private boolean modifiedWriterAutoCommit;
    private boolean prevWriterAutoCommit = true;
    private boolean startedExplicitTxn;
    private volatile boolean handleClosed;
    private final List<AutoCloseable> readerChildren = Collections.synchronizedList(new ArrayList<>(4));
    private final List<AutoCloseable> writerChildren = Collections.synchronizedList(new ArrayList<>(4));

    RoutingConnectionHandler(LoopTurn loopTurn) {
      this.loopTurn = loopTurn;
    }

    private ManagedConnection ensureReader() throws SQLException {
      if (lockedWriter != null) {
        return lockedWriter;
      }
      if (borrowedReader == null) {
        borrowedReader = borrowReader(loopTurn);
      }
      if (!desiredAutoCommit && !readerInDeferredTx) {
        borrowedReader.raw.setAutoCommit(false);
        readerInDeferredTx = true;
      }
      return borrowedReader;
    }

    private ManagedConnection escalateToWriter() throws SQLException {
      if (lockedWriter != null) {
        return lockedWriter;
      }
      // Retire any idle reader owned by this Netty loop so write turns do not leave stale readers cached.
      retireCurrentLoopIdleReader();
      // Do NOT return borrowedReader to readPool while readerChildren may still be open; keep it
      // attached until this routing handle closes (or destroy it if already clean).
      writerLock.lock();
      try {
        lockedWriter = ensureWriterLocked();
        writerBorrowDepth++;
        writerOwnerThread = Thread.currentThread();
        if (!desiredAutoCommit) {
          boolean currentAuto = lockedWriter.raw.getAutoCommit();
          if (currentAuto) {
            prevWriterAutoCommit = true;
            modifiedWriterAutoCommit = true;
            lockedWriter.raw.setAutoCommit(false);
          }
        }
        return lockedWriter;
      } catch (SQLException | RuntimeException ex) {
        if (lockedWriter != null) {
          writerBorrowDepth = Math.max(0, writerBorrowDepth - 1);
          lockedWriter = null;
        }
        writerOwnerThread = null;
        writerLock.unlock();
        throw ex;
      }
    }

    private Statement wrapStatement(Statement rawStmt, ManagedConnection owner, List<AutoCloseable> bucket) {
      AtomicBoolean stClosed = new AtomicBoolean(false);
      InvocationHandler stmtHandler = (proxy, method, args) -> {
        String mName = method.getName();
        if (method.getDeclaringClass() == Object.class) {
          return handleObjectMethod(proxy, mName, args, "SqliteWalStatement");
        }
        if ("close".equals(mName) && (args == null || args.length == 0)) {
          if (stClosed.compareAndSet(false, true)) {
            closeQuietly(rawStmt);
          }
          return null;
        }
        if ("isClosed".equals(mName) && (args == null || args.length == 0)) {
          return stClosed.get() || handleClosed || closed.get() || rawStmt.isClosed();
        }
        if (stClosed.get() || handleClosed || closed.get()) {
          throw new SQLException("Statement lease is closed");
        }
        if ("getConnection".equals(mName)) {
          return selfProxy;
        }
        if (("execute".equals(mName) || "executeUpdate".equals(mName) || "addBatch".equals(mName))
            && args != null && args.length >= 1 && args[0] instanceof String sqlText) {
          String upper = stripLeadingSqlNoise(sqlText);
          try {
            Object res = method.invoke(rawStmt, args);
            if (owner == lockedWriter) {
              boolean wasTxn = owner.explicitTxn;
              trackExplicitTxn(owner, upper);
              if (!wasTxn && owner.explicitTxn) {
                startedExplicitTxn = true;
              } else if (!owner.explicitTxn) {
                startedExplicitTxn = false;
              }
            }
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
      Class<?> iface = rawStmt instanceof PreparedStatement ? PreparedStatement.class : Statement.class;
      Statement wrapped = (Statement) Proxy.newProxyInstance(
          iface.getClassLoader(), new Class<?>[] {iface}, stmtHandler);
      bucket.add(wrapped);
      return wrapped;
    }

    void closeFromEngineShutdown() {
      if (handleClosed) {
        return;
      }
      handleClosed = true;
      liveHandles.remove(selfProxy);
      activeLeases.decrementAndGet();
      closeChildren(readerChildren);
      closeChildren(writerChildren);
      if (borrowedReader != null) {
        borrowedReader.destroy();
        borrowedReader = null;
        readerInDeferredTx = false;
      }
      // Only unlock writerLock if called on the thread that acquired it; otherwise let
      // the owning thread unlock cleanly or wait in engine.close().
      if (lockedWriter != null && writerOwnerThread == Thread.currentThread()) {
        releaseWriterOnOwnerThread();
      }
    }

    private void closeChildren(List<AutoCloseable> bucket) {
      synchronized (bucket) {
        for (AutoCloseable child : bucket) {
          closeQuietly(child);
        }
        bucket.clear();
      }
    }

    private void releaseWriterOnOwnerThread() {
      try {
        if (lockedWriter != null) {
          try {
            if (startedExplicitTxn && lockedWriter.explicitTxn) {
              try (Statement stmt = lockedWriter.raw.createStatement()) {
                stmt.execute("ROLLBACK");
              } catch (SQLException ignored) {}
              lockedWriter.explicitTxn = false;
              startedExplicitTxn = false;
            }
            if (modifiedWriterAutoCommit) {
              if (prevWriterAutoCommit && !lockedWriter.raw.getAutoCommit()) {
                try { lockedWriter.raw.rollback(); } catch (SQLException ignored) {}
                lockedWriter.raw.setAutoCommit(true);
              }
              modifiedWriterAutoCommit = false;
            }
          } catch (SQLException ignored) {}
        }
        writerBorrowDepth = Math.max(0, writerBorrowDepth - 1);
        if (writerBorrowDepth == 0) {
          releaseWriterLocked();
        }
      } finally {
        lockedWriter = null;
        writerOwnerThread = null;
        writerLock.unlock();
      }
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      String name = method.getName();
      if (method.getDeclaringClass() == Object.class) {
        return handleObjectMethod(proxy, name, args, "SqliteWalRoutingConnection[" + dbFile + "]");
      }
      if ("close".equals(name) && (args == null || args.length == 0)) {
        boolean firstClose = !handleClosed;
        handleClosed = true;
        if (firstClose) {
          liveHandles.remove(selfProxy);
          activeLeases.decrementAndGet();
          closeChildren(readerChildren);
          closeChildren(writerChildren);
          if (borrowedReader != null) {
            if (lockedWriter != null) {
              borrowedReader.destroy();
            } else {
              releaseReader(borrowedReader, loopTurn);
            }
            borrowedReader = null;
            readerInDeferredTx = false;
          }
        }
        if (lockedWriter != null && writerOwnerThread == Thread.currentThread()) {
          releaseWriterOnOwnerThread();
        }
        return null;
      }
      if ("isClosed".equals(name) && (args == null || args.length == 0)) {
        return handleClosed || closed.get();
      }
      if (handleClosed || closed.get()) {
        throw new SQLException("SQLite lease is closed");
      }

      if ("setAutoCommit".equals(name) && args != null && args.length == 1 && args[0] instanceof Boolean auto) {
        desiredAutoCommit = auto;
        if (!auto) {
          // Keep pure-read snapshot transactions (e.g. MailService.list, AvatarDyes, BackpackSender)
          // on a pooled WAL reader without taking writerLock unless a write actually occurs.
          if (lockedWriter != null) {
            if (!modifiedWriterAutoCommit) {
              prevWriterAutoCommit = lockedWriter.raw.getAutoCommit();
              modifiedWriterAutoCommit = true;
            }
            lockedWriter.raw.setAutoCommit(false);
          } else if (borrowedReader != null && !readerInDeferredTx) {
            borrowedReader.raw.setAutoCommit(false);
            readerInDeferredTx = true;
          }
        } else {
          if (lockedWriter != null) {
            lockedWriter.raw.setAutoCommit(true);
            modifiedWriterAutoCommit = false;
          }
          if (borrowedReader != null && readerInDeferredTx) {
            borrowedReader.raw.setAutoCommit(true);
            readerInDeferredTx = false;
          }
        }
        return null;
      }
      if ("getAutoCommit".equals(name) && (args == null || args.length == 0)) {
        return lockedWriter != null ? lockedWriter.raw.getAutoCommit() : Boolean.valueOf(desiredAutoCommit);
      }
      if ("commit".equals(name) || "rollback".equals(name)) {
        if (lockedWriter != null) {
          try {
            Object result = method.invoke(lockedWriter.raw, args);
            if ("commit".equals(name) || (args == null || args.length == 0)) {
              lockedWriter.explicitTxn = false;
              startedExplicitTxn = false;
            }
            return result;
          } catch (InvocationTargetException ex) {
            throw ex.getTargetException();
          }
        }
        if (borrowedReader != null && readerInDeferredTx) {
          try {
            return method.invoke(borrowedReader.raw, args);
          } catch (InvocationTargetException ex) {
            throw ex.getTargetException();
          }
        }
        return null;
      }
      if ("setSavepoint".equals(name) || "releaseSavepoint".equals(name)) {
        ManagedConnection writer = escalateToWriter();
        try {
          return method.invoke(writer.raw, args);
        } catch (InvocationTargetException ex) {
          throw ex.getTargetException();
        }
      }
      if ("prepareStatement".equals(name) && args != null && args.length >= 1 && args[0] instanceof String sql) {
        boolean pureRead = lockedWriter == null && isPureReadOnlySql(sql);
        ManagedConnection target = pureRead ? ensureReader() : escalateToWriter();
        List<AutoCloseable> bucket = pureRead ? readerChildren : writerChildren;
        if (args.length == 1) {
          PreparedStatement ps = target.acquireStatement(sql, selfProxy, pureRead);
          bucket.add(ps);
          return ps;
        }
        try {
          Statement rawStmt = (Statement) method.invoke(target.raw, args);
          return wrapStatement(rawStmt, target, bucket);
        } catch (InvocationTargetException ex) {
          throw ex.getTargetException();
        }
      }
      if ("createStatement".equals(name)) {
        ManagedConnection writer = escalateToWriter();
        try {
          return wrapStatement((Statement) method.invoke(writer.raw, args), writer, writerChildren);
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
    if (sql == null) {
      return false;
    }
    String upper = stripLeadingSqlNoise(sql);
    if (!upper.startsWith("SELECT") && !upper.startsWith("WITH")) {
      return false;
    }
    if (upper.indexOf(';') >= 0) {
      return false;
    }
    return !containsWriteKeyword(upper);
  }

  private static boolean containsWriteKeyword(String upperSql) {
    String[] keywords = {"INSERT", "UPDATE", "DELETE", "REPLACE", "CREATE", "DROP", "ALTER", "ATTACH", "DETACH", "PRAGMA", "VACUUM"};
    int len = upperSql.length();
    boolean inSingle = false;
    boolean inDouble = false;
    for (int i = 0; i < len; i++) {
      char c = upperSql.charAt(i);
      if (inSingle) {
        if (c == '\'') inSingle = false;
        continue;
      }
      if (inDouble) {
        if (c == '"') inDouble = false;
        continue;
      }
      if (c == '\'') { inSingle = true; continue; }
      if (c == '"') { inDouble = true; continue; }
      if (c == '-' && i + 1 < len && upperSql.charAt(i + 1) == '-') {
        while (i < len && upperSql.charAt(i) != '\n') i++;
        continue;
      }
      if (c == '/' && i + 1 < len && upperSql.charAt(i + 1) == '*') {
        i += 2;
        while (i + 1 < len && !(upperSql.charAt(i) == '*' && upperSql.charAt(i + 1) == '/')) i++;
        i++;
        continue;
      }
      if (i == 0 || !isIdentChar(upperSql.charAt(i - 1))) {
        for (String kw : keywords) {
          int kLen = kw.length();
          if (i + kLen <= len && upperSql.regionMatches(i, kw, 0, kLen)
              && (i + kLen == len || !isIdentChar(upperSql.charAt(i + kLen)))) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static boolean isIdentChar(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
  }

  private static String stripLeadingSqlNoise(String sql) {
    int len = sql.length();
    int idx = 0;
    while (idx < len) {
      char ch = sql.charAt(idx);
      if (Character.isWhitespace(ch)) {
        idx++;
        continue;
      }
      if (ch == '-' && idx + 1 < len && sql.charAt(idx + 1) == '-') {
        idx += 2;
        while (idx < len && sql.charAt(idx) != '\n') {
          idx++;
        }
        continue;
      }
      if (ch == '/' && idx + 1 < len && sql.charAt(idx + 1) == '*') {
        idx += 2;
        while (idx + 1 < len && !(sql.charAt(idx) == '*' && sql.charAt(idx + 1) == '/')) {
          idx++;
        }
        idx = Math.min(len, idx + 2);
        continue;
      }
      break;
    }
    return sql.substring(idx).toUpperCase(Locale.ROOT);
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
    if (closed.get()) {
      throw new IllegalStateException("SQLite WAL engine is closed: " + dbFile);
    }
    writerLock.lock();
    writerBorrowDepth++;
    try {
      ManagedConnection writer = ensureWriterLocked();
      boolean nested = writer.explicitTxn || writerBorrowDepth > 1;
      if (nested) {
        String sp = "s02_nested_" + writerBorrowDepth;
        try (Statement stmt = writer.raw.createStatement()) {
          stmt.execute("SAVEPOINT " + sp);
          try {
            T out = action.apply(writer.raw);
            stmt.execute("RELEASE SAVEPOINT " + sp);
            return out;
          } catch (Throwable err) {
            try {
              stmt.execute("ROLLBACK TO SAVEPOINT " + sp);
              stmt.execute("RELEASE SAVEPOINT " + sp);
            } catch (SQLException ignored) {}
            if (err instanceof RuntimeException runtimeEx) {
              throw runtimeEx;
            }
            throw new IllegalStateException("Nested SQLite write transaction rolled back", err);
          }
        }
      }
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
          if (err instanceof RuntimeException runtimeEx) {
            throw runtimeEx;
          }
          throw new IllegalStateException("SQLite write transaction rolled back", err);
        }
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("SQLite write transaction failed", ex);
    } finally {
      writerBorrowDepth = Math.max(0, writerBorrowDepth - 1);
      if (writerBorrowDepth == 0) {
        releaseWriterLocked();
      }
      writerLock.unlock();
    }
  }

  public CompletableFuture<Void> enqueueWrite(SqlWriteTask task) {
    Objects.requireNonNull(task, "task");
    if (closed.get()) {
      return CompletableFuture.failedFuture(new SQLException("SQLite WAL engine is closed: " + dbFile));
    }
    CompletableFuture<Void> future = new CompletableFuture<>();
    QueuedWrite entry = new QueuedWrite(task, future, false);
    if (!writeQueue.offer(entry)) {
      // Preserve strict FIFO ordering under backpressure instead of jumping ahead of queued writes.
      try {
        if (!writeQueue.offer(entry, 5, TimeUnit.SECONDS)) {
          future.completeExceptionally(new TimeoutException("WAL write queue full after 5s backpressure"));
        }
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        future.completeExceptionally(ex);
      }
    }
    return future;
  }

  public void flushWrites(Duration timeout) {
    Duration effective = timeout == null ? Duration.ofSeconds(10) : timeout;
    if (closed.get() && writeQueue.isEmpty()) {
      return;
    }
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
        if (first == null) {
          continue;
        }
        batch.clear();
        batch.add(first);
        writeQueue.drainTo(batch, MAX_BATCH_SIZE - 1);
        executeCoalescedBatch(batch);
      } catch (InterruptedException ignored) {
        if (closed.get() && writeQueue.isEmpty()) {
          break;
        }
      } catch (Throwable unexpected) {
        for (QueuedWrite item : batch) {
          if (!item.future().isDone()) {
            item.future().completeExceptionally(unexpected);
          }
        }
      }
    }
  }

  private Connection wrapBatchConnection(Connection raw) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          String name = method.getName();
          if (method.getDeclaringClass() == Object.class) {
            return handleObjectMethod(proxy, name, args, "SqliteWalBatchConnection");
          }
          if ("close".equals(name)) {
            return null;
          }
          if ("setAutoCommit".equals(name) || "commit".equals(name) || "rollback".equals(name)) {
            throw new SQLException("Queued batch write tasks cannot manage outer transaction boundaries");
          }
          try {
            return method.invoke(raw, args);
          } catch (InvocationTargetException ex) {
            throw ex.getTargetException();
          }
        });
  }

  private void executeCoalescedBatch(List<QueuedWrite> batch) {
    List<QueuedWrite> succeeded = new ArrayList<>(batch.size());
    writerLock.lock();
    writerBorrowDepth++;
    try {
      ManagedConnection writer = ensureWriterLocked();
      Connection guarded = wrapBatchConnection(writer.raw);
      try (Statement stmt = writer.raw.createStatement()) {
        stmt.execute("BEGIN IMMEDIATE");
        writer.explicitTxn = true;
        int idx = 0;
        for (QueuedWrite item : batch) {
          if (item.barrier()) {
            succeeded.add(item);
            continue;
          }
          String sp = "s02_b" + (idx++);
          stmt.execute("SAVEPOINT " + sp);
          try {
            item.task().execute(guarded);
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
        if (!item.future().isDone()) {
          item.future().completeExceptionally(batchErr);
        }
      }
      return;
    } finally {
      writerBorrowDepth = Math.max(0, writerBorrowDepth - 1);
      if (writerBorrowDepth == 0) {
        releaseWriterLocked();
      }
      writerLock.unlock();
    }
    for (QueuedWrite ok : succeeded) {
      ok.future().complete(null);
    }
  }

  private void ensureOpen() throws SQLException {
    if (closed.get()) {
      throw new SQLException("SQLite WAL engine is closed: " + dbFile);
    }
  }

  private static void closeQuietly(AutoCloseable closeable) {
    if (closeable != null) {
      try {
        closeable.close();
      } catch (Exception ignored) {
      }
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    batchWorker.interrupt();
    try {
      batchWorker.join(3000L);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
    for (AutoCloseable handle : List.copyOf(liveHandles)) {
      if (Proxy.isProxyClass(handle.getClass())
          && Proxy.getInvocationHandler(handle) instanceof RoutingConnectionHandler rch) {
        rch.closeFromEngineShutdown();
      } else {
        closeQuietly(handle);
      }
    }
    liveHandles.clear();
    QueuedWrite pending;
    while ((pending = writeQueue.poll()) != null) {
      pending.future().completeExceptionally(new SQLException("Database closed"));
    }
    synchronized (loopTurns) {
      for (LoopTurn t : loopTurns.values()) {
        t.ended = true;
        if (t.idle != null) {
          t.idle.destroy();
          t.idle = null;
        }
      }
      loopTurns.clear();
    }
    ManagedConnection reader;
    while ((reader = readPool.pollFirst()) != null) {
      pooledReaders.decrementAndGet();
      reader.destroy();
    }
    boolean locked = false;
    try {
      locked = writerLock.tryLock(3, TimeUnit.SECONDS);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
    try {
      if (writerConn != null) {
        writerConn.destroy();
        writerConn = null;
      }
    } finally {
      if (locked) {
        writerLock.unlock();
      }
    }
    if (Files.isRegularFile(this.dbFile)) {
      try (Connection ck = DriverManager.getConnection(this.jdbcUrl); Statement st = ck.createStatement()) {
        st.execute("PRAGMA busy_timeout=250");
        try (ResultSet ignored = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {}
      } catch (SQLException ignored) {}
    }
  }
}
