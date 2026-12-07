package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Database implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(Database.class);
  private final String jdbcUrl;
  private final Path file;

  private final org.jfzr.balance.SoloBalance solo;
  public org.jfzr.balance.SoloBalance solo() { return solo; }
  public Database(String var1) { this(var1, org.jfzr.balance.SoloBalance.VANILLA); }
  public Database(String var1, org.jfzr.balance.SoloBalance rules) {
    this.solo = java.util.Objects.requireNonNull(rules);
    try {
      this.file = Path.of(var1).toAbsolutePath();
      Path var2 = this.file.getParent();
      if (var2 != null) {
        Files.createDirectories(var2);
      }

      this.jdbcUrl = "jdbc:sqlite:" + this.file;
      Class.forName("org.sqlite.JDBC");

      try (
        Connection var3 = this.open();
        Statement var4 = var3.createStatement();
      ) {
        var4.execute("PRAGMA journal_mode=WAL");
        var4.execute("PRAGMA synchronous=NORMAL");
        var4.execute("PRAGMA foreign_keys=ON");
      }

      log.info("SQLite \u5c31\u7eea: {}", this.file);
    } catch (Exception var11) {
      throw new IllegalStateException("\u6253\u5f00\u6570\u636e\u5e93\u5931\u8d25: " + var1, var11);
    }
  }

  // Reuse only closed, read-only, autocommit leases on their owning Netty loop. Threads outside
  // a loop (tools, migrations, golden probes) retain the original independent-handle semantics.
  // A write, unknown JDBC escape, or exception permanently retires that physical handle.
  private final java.util.Map<io.netty.util.concurrent.EventExecutor, ReadTurn> turns = new java.util.IdentityHashMap<>();
  private final java.util.Set<Connection> checkedOut = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
  // One idle physical reader per active loop; no result set or JDBC logical handle outlives its lease.
  private final java.util.IdentityHashMap<Connection,java.util.LinkedHashMap<String,java.sql.PreparedStatement>> prepared = new java.util.IdentityHashMap<>();
  private final java.util.concurrent.atomic.LongAdder statementHits = new java.util.concurrent.atomic.LongAdder();
  public long statementCacheHits() { return statementHits.sum(); }
  private synchronized java.sql.PreparedStatement take(ReadTurn turn,Connection c,String sql) {
    if(turn==null || turn.ended || closed)return null;
    var map=prepared.get(c);
    var p=map==null?null:map.remove(sql);
    if(p!=null)statementHits.increment();
    return p;
  }
  private synchronized boolean give(ReadTurn turn,Connection c,String sql,java.sql.PreparedStatement p) throws SQLException {
    if(closed || turn==null || turn.ended || c.isClosed())return false;
    var map=prepared.computeIfAbsent(c,unused->new java.util.LinkedHashMap<>());
    if(map.containsKey(sql))return false;
    if(map.size()>=32){var it=map.values().iterator();var drop=it.next();it.remove();drop.close();}
    map.put(sql,p);return true;
  }
  private boolean closed;
  private final java.util.Properties connectOptions = options();
  private static java.util.Properties options() {
    java.util.Properties p = new java.util.Properties();
    p.setProperty("foreign_keys","true"); p.setProperty("busy_timeout","5000");
    p.setProperty("synchronous","NORMAL"); p.setProperty("temp_store","MEMORY");
    p.setProperty("cache_size","-4096"); p.setProperty("mmap_size","16777216");
    return p;
  }
  public synchronized int[] openLeaseCounts(){return new int[]{checkedOut.size(),(int)turns.values().stream().filter(t->t.idle!=null).count(),prepared.values().stream().mapToInt(java.util.Map::size).sum()};}
  private static final class ReadTurn { Connection idle; boolean ended; }
  public Connection open() throws SQLException {
    io.netty.util.concurrent.EventExecutor executor = io.netty.util.internal.ThreadExecutorMap.currentExecutor();
    ReadTurn turn=null; Connection physical=null;
    synchronized (this) {
      if (closed) throw new SQLException("Database is closed");
      if (executor != null && executor.inEventLoop() && !executor.isShuttingDown()) {
        turn=turns.get(executor);
        if (turn == null) {
          ReadTurn installed=new ReadTurn(); turns.put(executor,installed);
          try { executor.terminationFuture().addListener(ignored -> finishTurn(executor,installed)); turn=installed; }
          catch (RuntimeException stopped) { turns.remove(executor,installed); }
        }
        if (turn!=null) {physical=turn.idle;turn.idle=null;}
      }
    }
    if (physical == null) physical=DriverManager.getConnection(jdbcUrl, connectOptions);
    synchronized (this) {
      if (closed) {physical.close(); throw new SQLException("Database is closed");}
      checkedOut.add(physical);
    }
    return new Lease(this,turn,physical).connection;
  }
  private synchronized void finishTurn(io.netty.util.concurrent.EventExecutor executor, ReadTurn turn) {
    turns.remove(executor,turn); turn.ended=true;
    if (turn.idle!=null) {closePhysical(turn.idle);turn.idle=null;}
  }
  private synchronized void release(ReadTurn turn,Connection c,boolean reusable) throws SQLException {
    checkedOut.remove(c);
    if (turn!=null && reusable && !closed && !turn.ended && turn.idle==null && !c.isClosed()) {turn.idle=c;return;}
    closePhysical(c);
  }
  private void closePhysical(Connection c) {
    // SQLite also finalizes statements on connection close. Explicitly release cache references even on errors.
    var map=prepared.remove(c);
    if(map!=null)for(var p:map.values())try{p.close();}catch(SQLException x){log.debug("Closing cached statement",x);}
    try {c.close();} catch(SQLException e){log.warn("Could not close SQLite connection",e);} }
  /** Close idle and outstanding connections, including off-loop owners. */
  public synchronized void close() {
    if (closed) return; closed=true;
    for (ReadTurn t:turns.values()) {t.ended=true; if(t.idle!=null){closePhysical(t.idle);t.idle=null;}}
    turns.clear();
    for (Connection c : checkedOut) closePhysical(c);
    checkedOut.clear();
    checkpoint();
  }

  /** After Netty shutdown has drained our handles, request SQLite's own atomic WAL truncation. */
  private void checkpoint() {
    if (!Files.isRegularFile(this.file)) return;
    try (var c = DriverManager.getConnection(this.jdbcUrl, this.connectOptions);
         var s = c.createStatement()) {
      // An external reader can pin the WAL; do not delete WAL files or block indefinitely.
      s.execute("PRAGMA busy_timeout=250");
      try (var result = s.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
        if (result.next() && result.getInt(1) != 0) {
          log.warn("SQLite WAL checkpoint was busy; leaving it for the next safe checkpoint");
        }
      }
    } catch (SQLException failure) {
      log.warn("SQLite WAL checkpoint did not complete: {}", failure.getMessage());
    }
  }
  private static final class Lease implements java.lang.reflect.InvocationHandler {
    final Database owner; final ReadTurn turn; final Connection physical,connection;
    final java.util.Set<Statement> children=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    boolean done, reusable=true;
    Lease(Database owner,ReadTurn turn,Connection physical){
      this.owner=owner;this.turn=turn;this.physical=physical;
      this.connection=proxy(Connection.class,this);
    }
    private static <T>T proxy(Class<T> type,java.lang.reflect.InvocationHandler h){
      return type.cast(java.lang.reflect.Proxy.newProxyInstance(Lease.class.getClassLoader(),new Class<?>[]{type},h));
    }
    private Object call(Object target,java.lang.reflect.Method method,Object[] args) throws Throwable {
      try{return method.invoke(target,args);}
      catch(java.lang.reflect.InvocationTargetException x){reusable=false;throw x.getCause();}
    }
    private static boolean readOnly(String sql){
      String s=sql.stripLeading();
      return s.length()>6 && s.regionMatches(true,0,"SELECT",0,6) && Character.isWhitespace(s.charAt(6))
        && s.indexOf(';')<0;
    }
    private void live() throws SQLException {if(done || physical.isClosed())throw new SQLException("SQLite lease is closed");}
    private static Object identity(Object handle,String name,Object[] args) {
      return switch(name){case "equals" -> handle==args[0];case "hashCode" -> System.identityHashCode(handle);default -> "SQLite request lease";};
    }
    public Object invoke(Object handle,java.lang.reflect.Method method,Object[] args)throws Throwable {
      String n=method.getName();
      if(method.getDeclaringClass()==Object.class)return identity(handle,n,args);
      if(n.equals("isClosed"))return done || physical.isClosed();
      if(n.equals("close")){
        if(!done){done=true;try {
          for(Statement s:children){try{s.close();}catch(SQLException e){reusable=false;}}
        }finally{children.clear();owner.release(turn,physical,reusable);}}
        return null;
      }
      live();
      if(n.equals("prepareStatement")||n.equals("createStatement")){
        boolean prep=n.equals("prepareStatement");
        if(prep&&!readOnly((String)args[0]))reusable=false;
        String key=prep && reusable && turn!=null && args.length==1?(String)args[0]:null;
        Statement s=key==null?null:owner.take(turn,physical,key);
        if(s==null)s=(Statement)call(physical,method,args);
        children.add(s);
        return statement(s,s instanceof java.sql.PreparedStatement,key);
      }
      if(!n.equals("getAutoCommit")&&!n.equals("isValid")&&!n.equals("isReadOnly"))reusable=false;
      return call(physical,method,args);
    }
    private Statement statement(Statement s,boolean prepared,String key){
      class Guard implements java.lang.reflect.InvocationHandler {
        boolean closed, clean=key!=null; long cursor; ResultSet current;
        void check() throws SQLException { live(); if(closed)throw new SQLException("Statement lease is closed"); }
        void close() throws SQLException {
          if(closed || done)return; closed=true;cursor++;children.remove(s);
          try {
            if(clean && reusable){
              var ps=(java.sql.PreparedStatement)s;
              if(current!=null){current.close();current=null;}
              ps.clearParameters();ps.clearBatch();ps.clearWarnings();
              if(owner.give(turn,physical,key,ps))return;
            }
            s.close();
          }catch(SQLException ex){reusable=false;try{s.close();}catch(SQLException x){ex.addSuppressed(x);}throw ex;}
        }
        public Object invoke(Object p,java.lang.reflect.Method m,Object[] a) throws Throwable {
          String n=m.getName();
          if(m.getDeclaringClass()==Object.class)return identity(p,n,a);
          if(n.equals("close")){close();return null;}
          if(n.equals("isClosed"))return closed || done || s.isClosed();
          check();
          if(n.equals("getConnection"))return connection;
          // Statements that escape, change execution modes, or issue SQL supplied at execute time are never cached.
          boolean bind=n.startsWith("set") && a!=null && a.length>=2 && a[0] instanceof Integer;
          if(!bind && !n.equals("clearParameters") && !n.equals("executeQuery") && !n.equals("getResultSet"))clean=false;
          if(n.equals("unwrap")||n.equals("setQueryTimeout")||n.equals("closeOnCompletion")||n.endsWith("Batch"))reusable=false;
          if(n.startsWith("execute") && a!=null && a.length>0 && a[0] instanceof String sql){clean=false;if(!readOnly(sql))reusable=false;}
          if(n.startsWith("execute") || n.equals("getMoreResults"))cursor++;
          Object result=call(s,m,a);
          if(result instanceof ResultSet rs) {
            current=rs; long serial=cursor; boolean[] rsClosed={false};
            return proxy(ResultSet.class,(rh,rm,ra)->{
              String rn=rm.getName();if(rm.getDeclaringClass()==Object.class)return identity(rh,rn,ra);
              boolean stale=closed || done || rsClosed[0] || cursor!=serial;
              if(rn.equals("isClosed"))return stale || rs.isClosed();
              if(rn.equals("close")){if(!stale){rsClosed[0]=true;current=null;return call(rs,rm,ra);}return null;}
              check(); if(stale)throw new SQLException("Result set lease is closed");
              if(rn.equals("getStatement"))return p;
              if(rn.equals("unwrap")){clean=false;reusable=false;}
              return call(rs,rm,ra);
            });
          }
          return result;
        }
      }
      var h=new Guard();
      return prepared?proxy(java.sql.PreparedStatement.class,h):proxy(Statement.class,h);
    }
  }

  public Path file() {
    return this.file;
  }

  public void applySchema() {
    String var1;
    try (InputStream var2 = Database.class.getResourceAsStream("/schema.sql")) {
      if (var2 == null) {
        throw new IllegalStateException("classpath \u4e0a\u627e\u4e0d\u5230 schema.sql");
      }

      var1 = new String(var2.readAllBytes(), StandardCharsets.UTF_8);
    } catch (Exception var13) {
      throw new IllegalStateException("\u8bfb\u53d6 schema.sql \u5931\u8d25", var13);
    }

    try {
      try (
        Connection var14 = this.open();
        Statement var3 = var14.createStatement();
      ) {
        for (String var5 : splitStatements(var1)) {
          var3.execute(var5);
        }

        // Fresh/minimal probe databases may not have imported SDB tables yet.
        ensureCatalogIndex(var14,"ClassInfo",java.util.Set.of("ClassType"),
          "CREATE INDEX IF NOT EXISTS idx_track4_class_type_numeric ON ClassInfo(CAST(ClassType AS INTEGER))");
        ensureCatalogIndex(var14,"Sector",java.util.Set.of("_parent_table","_parent_row_id","Id"),
          "CREATE INDEX IF NOT EXISTS idx_track4_sector_parent_id ON Sector(_parent_table,_parent_row_id,Id)");
        log.info("schema \u5df2\u5e94\u7528");
      }
    } catch (SQLException var11) {
      throw new IllegalStateException("\u5e94\u7528 schema \u5931\u8d25", var11);
    }
  }

  private static void ensureCatalogIndex(Connection c,String fixedTable,java.util.Set<String> needed,String sql) throws SQLException {
    var found=new java.util.HashSet<String>();
    // Only fixed, internal table/index definitions reach this method.
    try(Statement s=c.createStatement();ResultSet r=s.executeQuery("PRAGMA table_info("+fixedTable+")")){
      while(r.next())found.add(r.getString("name"));
    }
    if(found.containsAll(needed))try(Statement q=c.createStatement()){q.execute(sql);}
  }

  static List<String> splitStatements(String var0) {
    ArrayList var1 = new ArrayList();
    StringBuilder var2 = new StringBuilder();

    for (String var6 : var0.split("\\R")) {
      String var7 = var6;
      int var8 = var6.indexOf("--");
      if (var8 >= 0) {
        var7 = var6.substring(0, var8);
      }

      if (!var7.isBlank()) {
        var2.append(var7).append('\n');
        if (var7.indexOf(59) >= 0) {
          var1.add(var2.toString().trim());
          var2.setLength(0);
        }
      }
    }

    if (!var2.toString().isBlank()) {
      var1.add(var2.toString().trim());
    }

    return var1;
  }
}
