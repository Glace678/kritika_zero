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
        currentStatement.setString(1, key.stage());
        currentStatement.setString(2, key.id());
        String path;
        try (ResultSet rows = currentStatement.executeQuery()) {
          if (!rows.next()) {
            throw new AssertionError("missing sector: " + key);
          }

          path = rows.getString(1);
        }
        String name =
            path.substring(
                Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1,
                path.length() - ".exportedmap".length());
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

  public static void main(String[] args) throws Exception {
    try (var currentConnection =
        DriverManager.getConnection(
            "jdbc:sqlite:" + Path.of(args[0]).toUri() + "?mode=ro&immutable=1")) {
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
      int count = 100, passes = 1000;
      long[] runs = new long[count * passes];
      var start = new CountDownLatch(1);
      var ready = new CountDownLatch(count);
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        var futures = new ArrayList<Future<?>>();
        for (int j = 0; j < count; j++) {
          int id = j;
          futures.add(
              pool.submit(
                  () -> {
                    measureClientLookups(idx, all, passes, runs, ready, start, id);
                    return true;
                  }));
        }
        ready.await();
        start.countDown();
        for (var job : futures) {
          job.get();
        }
      }
      Arrays.sort(runs);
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
