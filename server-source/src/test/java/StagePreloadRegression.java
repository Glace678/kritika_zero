// 【职责】核对物理关卡索引、源表大小写和同代 WAL 快照。
// 【上下游】真实 SQLite 临时库和只读静态源输入；登记的普通运行入口输出索引与查询对照。
// 【不变量】读索引不得提交外层事务；关卡、地图和刷新数必须来自同一代。
// 【修改指南】只用自建关卡或经确认不含玩家行的静态数据，不启动原版游戏。
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.physics.*;

public final class StagePreloadRegression {
  // Compare precisely one operation on the same 256 deterministic keys.
  // The SQL control reuses one prepared statement; neither timing includes connection setup.
  private static long[] paired(Connection db, StagePreloadCache cache) throws SQLException {
    var sample = new ArrayList<>(cache.all());
    sample.sort(
        Comparator.comparing(StagePreloadCache.Sector::stage)
            .thenComparing(StagePreloadCache.Sector::id));
    long[] sqlNs = new long[256], indexNs = new long[256];
    String sql =
        """
            SELECT s.SectorPath FROM Sector s JOIN StageInfo i ON i.row_id=CAST(s._parent_row_id AS INTEGER)
              WHERE s._parent_table='StageInfo' AND i.Id=? AND s.Id=?
                AND s.SectorPath LIKE '%.exportedmap' ORDER BY s.row_id LIMIT 1
            """;
    try (PreparedStatement currentStatement = db.prepareStatement(sql)) {
      for (int i = 0; i < sqlNs.length + 32; i++) {
        var key = sample.get(i * 73 % sample.size());
        long start = System.nanoTime();
        String name = queryMapName(currentStatement, key);
        long end = System.nanoTime();
        var hit = cache.get(key.stage(), key.id());
        String actual = hit.map();
        long end2 = System.nanoTime();
        if (!name.equals(actual)) {
          throw new AssertionError("SQL path mismatch: " + key);
        }

        if (i >= 32) {
          sqlNs[i - 32] = end - start;
          indexNs[i - 32] = end2 - end;
        }
      }
    }
    Arrays.sort(sqlNs);
    Arrays.sort(indexNs);
    return new long[] {sqlNs[127], indexNs[127]};
  }

  private static String queryMapName(PreparedStatement statement, StagePreloadCache.Sector key)
      throws SQLException {
    statement.setString(1, key.stage());
    statement.setString(2, key.id());
    try (ResultSet rows = statement.executeQuery()) {
      if (!rows.next()) {
        throw new AssertionError("missing sector: " + key);
      }
      String path = rows.getString(1);
      int lastSeparator = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
      return path.substring(lastSeparator + 1, path.length() - ".exportedmap".length());
    }
  }

  private static void authored(String name) throws Exception {
    Path path = Files.createTempFile("stage-preload-authored-", ".db");
    try (var reader = DriverManager.getConnection("jdbc:sqlite:" + path);
        var writer = DriverManager.getConnection("jdbc:sqlite:" + path)) {
      install(reader, name.equals("mixed-case"));
      switch (name) {
        case "direct-waves" -> directWaves(reader);
        case "snapshot" -> checkSnapshot(reader, writer);
        case "mixed-case" -> checkMixedCase(reader);
        case "caller" -> checkCallerTransaction(reader, writer);
        default -> throw new IllegalArgumentException(name);
      }
    } finally {
      Files.deleteIfExists(path);
    }
    System.out.println("STAGE_PRELOAD " + name + " PASS");
  }

  private static void install(Connection db, boolean mixed) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("CREATE TABLE " + (mixed ? "stageINFO" : "StageInfo") + "(row_id INTEGER PRIMARY KEY,Id TEXT)");
      sql.execute("CREATE TABLE " + (mixed ? "SeCtOr" : "Sector")
          + "(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,"
          + "Id TEXT,SectorPath TEXT,IsBossSector TEXT)");
      sql.execute("CREATE TABLE " + (mixed ? "POPinfo" : "PopInfo") + "(_parent_table TEXT,_parent_row_id TEXT)");
      sql.execute("INSERT INTO StageInfo VALUES(1,'Stage-A')");
      sql.execute("INSERT INTO Sector VALUES(10,'StageInfo','1','Entry','Map/Old.exportedmap','true')");
      sql.execute("INSERT INTO PopInfo VALUES('Sector','10')");
      sql.execute("CREATE TABLE caller_work(value INTEGER)");
    }
  }

  private static void directWaves(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      String parentColumns = "(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT)";
      sql.execute("CREATE TABLE AdditionalNpcPopInfo" + parentColumns);
      sql.execute("CREATE TABLE PopGroupInfo(_parent_table TEXT,_parent_row_id TEXT)");
      sql.execute("INSERT INTO AdditionalNpcPopInfo VALUES(20,'Sector','10'),"
          + "(21,'AdditionalNpcPopInfosType','30')");
      sql.execute("INSERT INTO PopGroupInfo VALUES('AdditionalNpcPopInfo','20'),('AdditionalNpcPopInfo','20')," +
          "('AdditionalNpcPopInfo','21'),('unrelated','20'),('AdditionalNpcPopInfo','999')");
      int direct = StagePreloadCache.read(db).get("Stage-A", "Entry").waves();
      sql.execute("CREATE TABLE AdditionalNpcPopInfosType" + parentColumns);
      sql.execute("INSERT INTO AdditionalNpcPopInfosType VALUES(30,'Sector','10')");
      int both = StagePreloadCache.read(db).get("Stage-A", "Entry").waves();
      System.out.println("STAGE_WAVES direct=" + direct + " both=" + both);
      if (direct != 2 || both != 3) {
        throw new AssertionError("direct waves do not depend on a grouped-wave table");
      }
    }
  }

  private static void checkMixedCase(Connection reader) throws SQLException {
    var result = StagePreloadCache.read(reader).get("Stage-A", "Entry");
    if (result == null || result.initialSpawns() != 1 || !result.boss() || !result.map().equals("Old")) {
      throw new AssertionError("SQLite accepted ordinary mixed-case tables but the stage index ignored them");
    }
  }

  private static void checkSnapshot(Connection reader, Connection writer) throws Exception {
    var once = new java.util.concurrent.atomic.AtomicBoolean();
    Runnable beforeMap = () -> {
      if (once.compareAndSet(false, true)) {
        changeMapAndSpawns(writer);
      }
    };
    var snapshot = StagePreloadCache.read(atMapQuery(reader, beforeMap)).get("Stage-A", "Entry");
    var after = StagePreloadCache.read(reader).get("Stage-A", "Entry");
    if (!once.get() || !snapshot.map().equals("Old") || snapshot.initialSpawns() != 1
        || !after.map().equals("New") || after.initialSpawns() != 2) {
      throw new AssertionError("map and spawn count crossed WAL generations: first="
          + snapshot + ", next=" + after);
    }
  }

  private static void changeMapAndSpawns(Connection writer) {
    try (var sql = writer.createStatement()) {
      writer.setAutoCommit(false);
      sql.executeUpdate("UPDATE Sector SET SectorPath='Map/New.exportedmap' WHERE row_id=10");
      sql.executeUpdate("INSERT INTO PopInfo VALUES('Sector','10')");
      writer.commit();
    } catch (SQLException problem) {
      throw new IllegalStateException(problem);
    }
  }

  private static Connection atMapQuery(Connection actual, Runnable boundary) {
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
        (unused, method, args) -> {
          Object result = invoke(method, actual, args);
          if (method.getName().equals("createStatement") && result instanceof Statement sql) {
            return atQuery(sql, boundary);
          }
          return result;
        });
  }

  private static Statement atQuery(Statement actual, Runnable boundary) {
    return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class},
        (unused, method, args) -> {
          if (method.getName().equals("executeQuery")
              && ((String) args[0]).contains("FROM Sector s JOIN StageInfo i")) {
            boundary.run();
          }
          return invoke(method, actual, args);
        });
  }

  private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException failure) {
      throw failure.getCause();
    }
  }

  private static void checkCallerTransaction(Connection reader, Connection observer) throws Exception {
    try (var sql = reader.createStatement()) {
      reader.setAutoCommit(false);
      sql.execute("INSERT INTO caller_work VALUES(17)");
      checkMixedCase(reader);
      if (count(observer) != 0 || count(reader) != 1 || reader.getAutoCommit()) {
        throw new AssertionError("successful preload committed caller-owned work");
      }
      expectReadFailure(reader);
      reader.rollback();
      if (count(reader) != 0 || count(observer) != 0) {
        throw new AssertionError("failed preload interfered with caller rollback");
      }
    }
  }

  private static void expectReadFailure(Connection reader) throws SQLException {
    Runnable fail = () -> {
      throw new IllegalStateException("authored read failure");
    };
    try {
      StagePreloadCache.read(atMapQuery(reader, fail));
    } catch (IllegalStateException expected) {
      if (!"authored read failure".equals(expected.getMessage())) {
        throw expected;
      }
      return;
    }
    throw new AssertionError("failed preload reported success");
  }

  private static int count(Connection db) throws SQLException {
    try (var sql = db.createStatement(); var rows = sql.executeQuery("SELECT count(*) FROM caller_work")) {
      rows.next();
      return rows.getInt(1);
    }
  }

  private static void projection(Path source) throws Exception {
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    var order = Comparator.comparing(StagePreloadCache.Sector::stage).thenComparing(StagePreloadCache.Sector::id);
    String url = "jdbc:sqlite:" + source.toAbsolutePath().toUri() + "?mode=ro&immutable=1";
    try (var db = DriverManager.getConnection(url);
        var bytes = new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest);
        var output = new java.io.DataOutputStream(bytes)) {
      var all = StagePreloadCache.read(db).all().stream().sorted(order).toList();
      if (all.isEmpty()) {
        throw new AssertionError("expected a real static sector catalog");
      }
      for (var sector : all) {
        output.writeUTF(sector.stage());
        output.writeUTF(sector.id());
        output.writeUTF(sector.map());
        output.writeBoolean(sector.boss());
        output.writeInt(sector.initialSpawns());
        output.writeInt(sector.waves());
      }
      output.flush();
      System.out.println("STAGE_PROJECTION " + all.size() + " " + HexFormat.of().formatHex(digest.digest()));
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--projection")) {
      projection(Path.of(args[1]));
      return;
    }
    if (args.length == 2 && args[0].equals("--authored")) {
      authored(args[1]);
      return;
    }
    for (String name : List.of("snapshot", "mixed-case", "caller", "direct-waves")) {
      authored(name);
    }
    runStaticIndex(Path.of(args[0]));
  }

  private static void runStaticIndex(Path source) throws Exception {
    String url = "jdbc:sqlite:" + source.toUri() + "?mode=ro&immutable=1";
    try (var currentConnection = DriverManager.getConnection(url)) {
      long t = System.nanoTime();
      var idx = StagePreloadCache.read(currentConnection);
      long elapsed = System.nanoTime() - t;
      var all = idx.all();
      if (!idx.get("Ep05Stage03", "Sector06").map().equals("Rg05_St03_06")
          || !idx.get("Ep05Stage0B", "Sector01").map().equals("Rg05_St0B_01")
          || !idx.get("Rg08_Adv02", "Sector04").map().equals("Rg08_Adv02_0405")) {
        throw new AssertionError("stage/sector lookup");
      }

      int groups = all.stream().mapToInt(StagePreloadCache.Sector::waves).sum();
      int spawns = all.stream().mapToInt(StagePreloadCache.Sector::initialSpawns).sum();
      if (groups <= 0 || spawns <= 0) {
        throw new AssertionError("missing overlays");
      }

      var pair = paired(currentConnection, idx);
      int count = 100;
      long[] runs = measureAllClients(idx, all, count, 1000);
      System.out.printf(
          Locale.ROOT,
          "{\"sectors\":%d,\"spawnRows\":%d,\"waveGroups\":%d,\"clients\":%d,\"lookups\":%d,\"coldIndexMs\":%.4f,"
              + "\"hotP99us\":%.4f,\"pairedKeys\":256,"
              + "\"sqlMedianUs\":%.4f,\"indexMedianUs\":%.4f,\"medianSpeedup\":%.3f}%n",
          all.size(),
          spawns,
          groups,
          count,
          runs.length,
          elapsed / 1e6,
          runs[98999] / 1e3,
          pair[0] / 1e3,
          pair[1] / 1e3,
          (double) pair[0] / pair[1]);
    }
  }

  private static long[] measureAllClients(StagePreloadCache index, List<StagePreloadCache.Sector> sectors,
      int clients, int passes) throws Exception {
    long[] timings = new long[clients * passes];
    var start = new CountDownLatch(1);
    var ready = new CountDownLatch(clients);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var futures = new ArrayList<Future<?>>();
      for (int client = 0; client < clients; client++) {
        int id = client;
        futures.add(pool.submit(() -> {
          measureClientLookups(index, sectors, passes, timings, ready, start, id);
          return null;
        }));
      }
      ready.await();
      start.countDown();
      for (var job : futures) {
        job.get();
      }
    }
    Arrays.sort(timings);
    return timings;
  }

  private static void measureClientLookups(
      StagePreloadCache idx,
      List<StagePreloadCache.Sector> all,
      int passes,
      long[] runs,
      CountDownLatch ready,
      CountDownLatch start,
      int id)
      throws InterruptedException {
    ready.countDown();
    start.await();
    for (int i = 0; i < passes; i++) {
      var expected = all.get((i * 19 + id) % all.size());
      long time = System.nanoTime();
      var hit = idx.get(expected.stage(), expected.id());
      runs[id * passes + i] = System.nanoTime() - time;
      if (hit != expected) {
        throw new AssertionError("cache drift");
      }
    }
  }
}
