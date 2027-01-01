/* 【职责】一个 SQLite 逻辑连接与其语句、结果集共享相同的租约生命周期。
 * 【上下游】Database.open 创建租约；关闭时只将合格的纯读语句交回其所属循环。
 * 【不变量】保留查询缓存、游标关闭和事务语义，不更改任何业务 SQL 或游戏数值。
 * 【验证】用独立 SQLite、正常 DAO 查询、自有 Netty 事件循环和普通线程对比关闭前后状态。
 */
package org.jfzr.data;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database.ReadTurn;

final class DatabaseLease implements java.lang.reflect.InvocationHandler {
  final Database owner;
  final ReadTurn turn;
  final Connection physical, connection;
  final java.util.Set<Statement> children =
      java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
  boolean done, reusable = true;

  DatabaseLease(Database owner, ReadTurn turn, Connection physical) {
    this.owner = owner;
    this.turn = turn;
    this.physical = physical;
    this.connection = proxy(Connection.class, this);
  }

  private static <T> T proxy(
      Class<T> type, java.lang.reflect.InvocationHandler invocationHandler) {
    return type.cast(
        java.lang.reflect.Proxy.newProxyInstance(
            DatabaseLease.class.getClassLoader(), new Class<?>[] {type}, invocationHandler));
  }

  private Object call(Object target, java.lang.reflect.Method method, Object[] args)
      throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (java.lang.reflect.InvocationTargetException invocationTargetException) {
      reusable = false;
      throw invocationTargetException.getCause();
    }
  }

  private static final java.util.Set<String> READ_ONLY_BLOCKED_CONN_METHODS =
      java.util.Set.of(
          "setSavepoint", "releaseSavepoint", "commit", "rollback", "prepareCall", "unwrap");

  private static boolean readOnly(String sql) {
    if (sql == null) {
      return false;
    }
    String stripLeading = sql.stripLeading();
    return stripLeading.length() > 6
        && stripLeading.regionMatches(true, 0, "SELECT", 0, 6)
        && Character.isWhitespace(stripLeading.charAt(6))
        && stripLeading.indexOf(';') < 0;
  }

  private SQLException rejectReadOnlySql(String message) {
    reusable = false;
    return new SQLException(message);
  }

  private SQLException rejectReadOnlyWriteTxn() {
    return rejectReadOnlySql(ReadOnlySqlGuard.READ_ONLY_TXN_ERROR);
  }

  private void enforceReadOnlySnapshotSql(String sql) throws SQLException {
    String violation = ReadOnlySqlGuard.violationReason(sql);
    if (violation != null) {
      throw rejectReadOnlySql(violation);
    }
  }

  private void enforceReadOnlySnapshotMethod(String currentName, Object[] args)
      throws SQLException {
    boolean falseArg = args != null && args.length == 1 && Boolean.FALSE.equals(args[0]);
    if (currentName.equals("setAutoCommit") && falseArg) {
      throw rejectReadOnlyWriteTxn();
    }
    if (currentName.equals("setReadOnly") && falseArg) {
      throw rejectReadOnlySql("Read-only snapshot does not allow disabling read-only mode");
    }
    if (READ_ONLY_BLOCKED_CONN_METHODS.contains(currentName)) {
      throw rejectReadOnlySql("Read-only snapshot does not allow Connection." + currentName);
    }
  }

  private void live() throws SQLException {
    if (done || physical.isClosed()) {
      throw new SQLException("SQLite lease is closed");
    }
  }

  private static Object identity(Object handle, String name, Object[] args) {
    return switch (name) {
      case "equals" -> handle == args[0];
      case "hashCode" -> System.identityHashCode(handle);
      default -> "SQLite request lease";
    };
  }

  private void validatePreparedSql(Object[] args) throws SQLException {
    String sql = args != null && args.length > 0 ? (String) args[0] : null;
    if (sql == null) {
      reusable = false;
      throw new SQLException("SQL statement cannot be null");
    }
    if (owner.isReadOnlySnapshot()) {
      enforceReadOnlySnapshotSql(sql);
    }
    if (!readOnly(sql)) {
      reusable = false;
    }
  }

  public Object invoke(Object handle, java.lang.reflect.Method method, Object[] args)
      throws Throwable {
    String currentName = method.getName();
    if (method.getDeclaringClass() == Object.class) {
      return identity(handle, currentName, args);
    }

    if (currentName.equals("isClosed")) {
      return done || physical.isClosed();
    }

    if (currentName.equals("close")) {
      closeLease();
      return null;
    }
    live();
    if (owner.isReadOnlySnapshot()) {
      enforceReadOnlySnapshotMethod(currentName, args);
    }
    if (currentName.equals("prepareStatement") || currentName.equals("createStatement")) {
      boolean prep = currentName.equals("prepareStatement");
      if (prep) {
        validatePreparedSql(args);
      }

      String key = prep && reusable && turn != null && args.length == 1 ? (String) args[0] : null;
      Statement localStatement = key == null ? null : owner.take(turn, physical, key);
      if (localStatement == null) {
        localStatement = (Statement) call(physical, method, args);
      }

      children.add(localStatement);
      return statement(localStatement, localStatement instanceof java.sql.PreparedStatement, key);
    }
    if (currentName.equals("getMetaData") && owner.isReadOnlySnapshot()) {
      reusable = false;
      DatabaseMetaData meta = (DatabaseMetaData) call(physical, method, args);
      return meta == null ? null : wrapMetaData(meta);
    }
    if (!currentName.equals("getAutoCommit")
        && !currentName.equals("isValid")
        && !currentName.equals("isReadOnly")) {
      reusable = false;
    }

    return call(physical, method, args);
  }

  private void closeLease() throws Throwable {
    if (done) {
      return;
    }
    done = true;
    Throwable primary = null;
    try {
      for (Statement currentStatement : children) {
        try {
          currentStatement.close();
        } catch (Throwable failure) {
          reusable = false;
          primary = recordFailure(primary, failure);
        }
      }
    } finally {
      children.clear();
      try {
        owner.release(turn, physical, reusable);
      } catch (Throwable releaseFailure) {
        primary = recordFailure(primary, releaseFailure);
      }
    }
    if (primary != null) {
      throw primary;
    }
  }

  private static Throwable recordFailure(Throwable primary, Throwable failure) {
    if (primary == null) {
      return failure;
    }
    if (failure != primary) {
      primary.addSuppressed(failure);
    }
    return primary;
  }

  private static void closeStatementSuppressed(Statement statement, Throwable primary) {
    try {
      statement.close();
    } catch (Throwable closeFailure) {
      if (closeFailure != primary) {
        primary.addSuppressed(closeFailure);
      }
    }
  }

  private Statement statement(Statement inputStatement, boolean prepared, String key) {
    var guard = new Guard(inputStatement, key);
    return prepared
        ? proxy(java.sql.PreparedStatement.class, guard)
        : proxy(Statement.class, guard);
  }

  private DatabaseMetaData wrapMetaData(DatabaseMetaData metaData) {
    return proxy(
        DatabaseMetaData.class,
        (mh, mm, ma) -> {
          String mn = mm.getName();
          if (mm.getDeclaringClass() == Object.class) {
            return identity(mh, mn, ma);
          }
          live();
          if (mn.equals("getConnection")) {
            return connection;
          }
          if (mn.equals("unwrap")) {
            throw rejectReadOnlySql("Read-only snapshot does not allow DatabaseMetaData.unwrap");
          }
          Object result = call(metaData, mm, ma);
          return result instanceof ResultSet rs ? wrapMetaDataResultSet(rs) : result;
        });
  }

  private ResultSet wrapMetaDataResultSet(ResultSet rs) {
    boolean[] rsClosed = {false};
    return proxy(
        ResultSet.class,
        (rh, rm, ra) -> {
          String rn = rm.getName();
          if (rm.getDeclaringClass() == Object.class) {
            return identity(rh, rn, ra);
          }
          boolean stale = done || rsClosed[0];
          if (rn.equals("isClosed")) {
            return stale || rs.isClosed();
          }
          if (rn.equals("close")) {
            if (stale) {
              return null;
            }
            rsClosed[0] = true;
            return call(rs, rm, ra);
          }
          live();
          if (stale) {
            throw new SQLException("Result set lease is closed");
          }
          if (rn.equals("getStatement")) {
            return null;
          }
          if (rn.equals("unwrap")) {
            throw rejectReadOnlySql("Read-only snapshot does not allow ResultSet.unwrap");
          }
          return call(rs, rm, ra);
        });
  }

  private final class Guard implements java.lang.reflect.InvocationHandler {
    private final Statement inputStatement;
    private final String key;
    boolean closed, clean;

    Guard(Statement inputStatement, String key) {
      this.inputStatement = inputStatement;
      this.key = key;
      this.clean = key != null;
    }

    long cursor;
    ResultSet current;

    void check() throws SQLException {
      live();
      if (closed) {
        throw new SQLException("Statement lease is closed");
      }
    }

    void close() throws Throwable {
      if (closed || done) {
        return;
      }
      closed = true;
      cursor++;
      children.remove(inputStatement);
      boolean closingStatement = false;
      try {
        if (clean && reusable && recyclePrepared()) {
          return;
        }
        closingStatement = true;
        inputStatement.close();
      } catch (Throwable ex) {
        reusable = false;
        if (!closingStatement) {
          closeStatementSuppressed(inputStatement, ex);
        }
        throw ex;
      }
    }

    private boolean recyclePrepared() throws SQLException {
      var ps = (java.sql.PreparedStatement) inputStatement;
      if (current != null) {
        current.close();
        current = null;
      }
      ps.clearParameters();
      ps.clearBatch();
      ps.clearWarnings();
      return owner.give(turn, physical, key, ps);
    }

    public Object invoke(Object value, java.lang.reflect.Method inputMethod, Object[] arguments)
        throws Throwable {
      String currentName = inputMethod.getName();
      if (inputMethod.getDeclaringClass() == Object.class) {
        return identity(value, currentName, arguments);
      }

      if (currentName.equals("close")) {
        close();
        return null;
      }
      if (currentName.equals("isClosed")) {
        return closed || done || inputStatement.isClosed();
      }

      check();
      if (currentName.equals("getConnection")) {
        return connection;
      }

      trackStatementUse(currentName, arguments);
      Object result = call(inputStatement, inputMethod, arguments);
      if (result instanceof ResultSet rs) {
        return wrapResultSet(value, rs);
      }
      return result;
    }

    private void trackStatementUse(String currentName, Object[] arguments) throws SQLException {
      // Statements that escape, change execution modes, or issue SQL supplied at execute time
      // are never cached.
      boolean bind =
          currentName.startsWith("set")
              && arguments != null
              && arguments.length >= 2
              && arguments[0] instanceof Integer;
      if (!bind
          && !currentName.equals("clearParameters")
          && !currentName.equals("executeQuery")
          && !currentName.equals("getResultSet")) {
        clean = false;
      }

      if (currentName.equals("unwrap")) {
        clean = false;
        reusable = false;
        if (owner.isReadOnlySnapshot()) {
          throw rejectReadOnlySql("Read-only snapshot does not allow Statement.unwrap");
        }
      } else if (currentName.equals("setQueryTimeout")
          || currentName.equals("closeOnCompletion")
          || currentName.endsWith("Batch")) {
        reusable = false;
      }

      if ((currentName.startsWith("execute") || currentName.equals("addBatch"))
          && arguments != null
          && arguments.length > 0) {
        trackSqlArgument(arguments[0]);
      }
      if (currentName.startsWith("execute") || currentName.equals("getMoreResults")) {
        cursor++;
      }
    }

    private void trackSqlArgument(Object firstArg) throws SQLException {
      if (firstArg == null) {
        clean = false;
        reusable = false;
        throw new SQLException("SQL statement cannot be null");
      }
      if (!(firstArg instanceof String sql)) {
        return;
      }
      clean = false;
      if (owner.isReadOnlySnapshot()) {
        enforceReadOnlySnapshotSql(sql);
      }
      if (!readOnly(sql)) {
        reusable = false;
      }
    }

    private ResultSet wrapResultSet(Object value, ResultSet rs) {
      current = rs;
      long serial = cursor;
      boolean[] rsClosed = {false};
      return proxy(
          ResultSet.class,
          (rh, rm, ra) -> {
            String rn = rm.getName();
            if (rm.getDeclaringClass() == Object.class) {
              return identity(rh, rn, ra);
            }

            boolean stale = closed || done || rsClosed[0] || cursor != serial;
            if (rn.equals("isClosed")) {
              return stale || rs.isClosed();
            }

            if (rn.equals("close")) {
              if (!stale) {
                rsClosed[0] = true;
                current = null;
                return call(rs, rm, ra);
              }
              return null;
            }
            check();
            if (stale) {
              throw new SQLException("Result set lease is closed");
            }

            if (rn.equals("getStatement")) {
              return value;
            }

            if (rn.equals("unwrap")) {
              clean = false;
              reusable = false;
              if (owner.isReadOnlySnapshot()) {
                throw rejectReadOnlySql("Read-only snapshot does not allow ResultSet.unwrap");
              }
            }
            return call(rs, rm, ra);
          });
    }
  }
}
