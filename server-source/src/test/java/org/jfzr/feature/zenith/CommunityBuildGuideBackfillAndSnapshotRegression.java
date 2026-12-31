// 【模块职责】回归验证旧版攻略书架点赞幂等回填、只读打开零 DDL 以及 WAL 并发 reactionSummary 零撕裂读。
// 【上游入口与下游输出】独立 main() 入口，仅在临时目录构造隔离 SQLite 书架与迷你目录，退出码 0 表示全部通过。
// 【线程模型与不变量】并发测试仅作用于临时 WAL 文件，绝不触碰线上数据库或原表资源；每条快照计数与本人状态严格一致。
// 【修改指南】验证入口为本类 main()；修改回填或快照逻辑时须保持旧赞累加（1->2）、回填幂等与 3000 次并发零撕裂。
package org.jfzr.feature.zenith;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.feature.zenith.guides.StockBuildCatalog;

public final class CommunityBuildGuideBackfillAndSnapshotRegression {
  private static final int SHELF_APP_ID = 0x50313847;
  private static final int CATALOG_APP_ID = 0x50313842;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("guide_backfill_snapshot_");
    try {
      Path catalogPath = tempDir.resolve("catalog.sqlite");
      String sha = createMiniCatalog(catalogPath);
      verifyLegacyBackfillConsistencyAndAccumulation(tempDir, catalogPath, sha);
      verifyReopenIdempotencyAndNoGhostBackfill(tempDir, catalogPath, sha);
      verifyReadOnlyEnsureReactionTablesNoDdl(tempDir, catalogPath, sha);
      verifyWalConcurrentReactionSummaryZeroTornReads(tempDir, catalogPath, sha);
      System.out.println("COMMUNITY_BUILD_GUIDE_BACKFILL_AND_SNAPSHOT_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyLegacyBackfillConsistencyAndAccumulation(
      Path dir, Path catalogPath, String sha) throws Exception {
    Path shelfPath = dir.resolve("legacy_shelf.sqlite");
    String likedId = "glegacy_liked_01";
    String unlikedId = "glegacy_unliked_02";
    createLegacyShelf(shelfPath, likedId, unlikedId);

    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      var listBefore = svc.list("WARRIOR");
      checkRowLikeCount(listBefore, likedId, 1);
      checkRowLikeCount(listBefore, unlikedId, 0);

      var summaryBefore = svc.reactionSummary("WARRIOR", likedId, 1001L);
      check(
          summaryBefore.likeCount() == 1 && !summaryBefore.likedByActor(),
          "升级打开后 reactionSummary 应为 likeCount=1, likedByActor=false，实际=" + summaryBefore);
      var unlikedSummary = svc.reactionSummary("WARRIOR", unlikedId, 1001L);
      check(
          unlikedSummary.likeCount() == 0 && !unlikedSummary.likedByActor(),
          "旧版未点赞攻略回填后应保持 0，实际=" + unlikedSummary);

      // 首位新角色点赞：1 -> 2，列表与详情摘要严格同步
      var afterNewActor = svc.toggleLike("WARRIOR", likedId, 1001L, true, 1_000L);
      check(
          afterNewActor.likeCount() == 2 && afterNewActor.likedByActor(),
          "首位新角色点赞后总数应由 1 增长为 2，实际=" + afterNewActor);
      checkRowLikeCount(svc.list("WARRIOR"), likedId, 2);
      var summaryAfter = svc.reactionSummary("WARRIOR", likedId, 1001L);
      check(
          summaryAfter.likeCount() == 2 && summaryAfter.likedByActor(),
          "reactionSummary 应与列表同步为 2，实际=" + summaryAfter);

      // 取消旧版点赞（actor_id=0）：2 -> 1
      svc.like("WARRIOR", likedId, false);
      checkRowLikeCount(svc.list("WARRIOR"), likedId, 1);
      var afterLegacyOff = svc.reactionSummary("WARRIOR", likedId, 1001L);
      check(
          afterLegacyOff.likeCount() == 1 && afterLegacyOff.likedByActor(),
          "取消旧赞后总数应扣减为 1 且保留新角色状态，实际=" + afterLegacyOff);

      // 取消新角色点赞：1 -> 0
      var afterAllOff = svc.toggleLike("WARRIOR", likedId, 1001L, false, 2_000L);
      check(
          afterAllOff.likeCount() == 0 && !afterAllOff.likedByActor(),
          "全部取消点赞后总数应归零，实际=" + afterAllOff);
      checkRowLikeCount(svc.list("WARRIOR"), likedId, 0);
    }
    System.out.println("[PASS] NEW-02 legacy backfill consistency and 1 -> 2 -> 1 -> 0 transitions");
  }

  private static void verifyReopenIdempotencyAndNoGhostBackfill(
      Path dir, Path catalogPath, String sha) throws Exception {
    Path legacyShelf = dir.resolve("legacy_reopen.sqlite");
    String likedId = "glegacy_reopen_01";
    createLegacyShelf(legacyShelf, likedId, "glegacy_reopen_02");

    for (int i = 0; i < 3; i++) {
      try (var catalog = new StockBuildCatalog(catalogPath, sha);
          var svc = new CommunityBuildGuideService(catalog, legacyShelf)) {
        checkRowLikeCount(svc.list("WARRIOR"), likedId, 1);
        var summary = svc.reactionSummary("WARRIOR", likedId, 3001L);
        check(
            summary.likeCount() == 1 && !summary.likedByActor(),
            "重复打开第 " + (i + 1) + " 次时旧赞计数应幂等保持为 1，实际=" + summary);
      }
    }
    check(
        countRows(legacyShelf, "SELECT COUNT(*) FROM p18_build_likes WHERE id='" + likedId + "'")
            == 1,
        "重复打开书架不得重复插入 p18_build_likes 行");

    // 已有真实角色点赞（无 actor_id=0）的书架重新打开时不得注入幽灵 actor_id=0
    Path modernShelf = dir.resolve("modern_reopen.sqlite");
    String modernId;
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, modernShelf)) {
      modernId = svc.save("WARRIOR", guideJson("WARRIOR", "Modern Liked Build"));
      var res = svc.toggleLike("WARRIOR", modernId, 2001L, true, 5_000L);
      check(res.likeCount() == 1, "真实角色点赞初始应为 1");
    }
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, modernShelf)) {
      checkRowLikeCount(svc.list("WARRIOR"), modernId, 1);
      var summary = svc.reactionSummary("WARRIOR", modernId, 2001L);
      check(
          summary.likeCount() == 1 && summary.likedByActor(),
          "重开现代书架后真实角色点赞应保持为 1，实际=" + summary);
    }
    check(
        countRows(modernShelf, "SELECT COUNT(*) FROM p18_build_likes WHERE actor_id=0") == 0,
        "重开已有真实角色点赞的书架不得注入 actor_id=0");
    System.out.println("[PASS] Backfill reopen idempotency and zero ghost actor_id=0 injection");
  }

  private static void verifyReadOnlyEnsureReactionTablesNoDdl(
      Path dir, Path catalogPath, String sha) throws Exception {
    Path shelfPath = dir.resolve("readonly_migrated.sqlite");
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var svc = new CommunityBuildGuideService(catalog, shelfPath)) {
      svc.save("WARRIOR", guideJson("WARRIOR", "Migrated Build"));
    }

    Method ensure =
        CommunityBuildGuideService.class.getDeclaredMethod("ensureReactionTables", Connection.class);
    ensure.setAccessible(true);
    String roUri =
        "jdbc:sqlite:file:" + shelfPath.toAbsolutePath().toString().replace('\\', '/') + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUri)) {
      ensure.invoke(null, roConn);
    }
    System.out.println("[PASS] Read-only connection on migrated shelf executes zero DDL/writes");
  }

  private static void verifyWalConcurrentReactionSummaryZeroTornReads(
      Path dir, Path catalogPath, String sha) throws Exception {
    Path shelfPath = dir.resolve("wal_snapshot.sqlite");
    String guideId;
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var setup = new CommunityBuildGuideService(catalog, shelfPath)) {
      guideId = setup.save("WARRIOR", guideJson("WARRIOR", "WAL Hot Build"));
    }
    try (Connection walConn =
            DriverManager.getConnection("jdbc:sqlite:" + shelfPath.toAbsolutePath());
        var st = walConn.createStatement()) {
      st.execute("PRAGMA journal_mode=WAL");
    }

    final int readerIterations = 3000;
    final long actorId = 7001L;
    AtomicBoolean stopWriter = new AtomicBoolean(false);
    AtomicInteger writerOps = new AtomicInteger(0);
    AtomicInteger tornReads = new AtomicInteger(0);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (var catalog = new StockBuildCatalog(catalogPath, sha);
        var writerSvc = new CommunityBuildGuideService(catalog, shelfPath);
        var readerSvc = new CommunityBuildGuideService(catalog, shelfPath)) {
      Future<?> writerFuture =
          pool.submit(
              () -> {
                runConcurrentToggleLoop(
                    writerSvc, guideId, actorId, ready, start, stopWriter, writerOps);
                return null;
              });
      Future<?> readerFuture =
          pool.submit(
              () -> {
                runConcurrentSummaryLoop(
                    readerSvc,
                    guideId,
                    actorId,
                    readerIterations,
                    ready,
                    start,
                    stopWriter,
                    tornReads);
                return null;
              });
      ready.await();
      start.countDown();
      readerFuture.get();
      writerFuture.get();
    } finally {
      pool.shutdownNow();
    }

    check(writerOps.get() > 0, "并发写线程应实际完成至少一次 toggleLike，实际=" + writerOps.get());
    check(
        tornReads.get() == 0,
        "WAL 并发 3000 次 reactionSummary 撕裂读必须为 0，实际 torn="
            + tornReads.get()
            + " / "
            + readerIterations
            + " (writerOps="
            + writerOps.get()
            + ")");
    System.out.println(
        "[PASS] NEW-03 WAL concurrent reactionSummary tornReads=0/"
            + readerIterations
            + " (writerOps="
            + writerOps.get()
            + ")");
  }

  private static void runConcurrentToggleLoop(
      CommunityBuildGuideService writerSvc,
      String guideId,
      long actorId,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicBoolean stopWriter,
      AtomicInteger writerOps)
      throws Exception {
    ready.countDown();
    start.await();
    boolean state = true;
    long ts = 10_000L;
    while (!stopWriter.get()) {
      writerSvc.toggleLike("WARRIOR", guideId, actorId, state, ts++);
      state = !state;
      writerOps.incrementAndGet();
    }
  }

  private static void runConcurrentSummaryLoop(
      CommunityBuildGuideService readerSvc,
      String guideId,
      long actorId,
      int readerIterations,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicBoolean stopWriter,
      AtomicInteger tornReads)
      throws Exception {
    ready.countDown();
    start.await();
    for (int i = 0; i < readerIterations; i++) {
      var summary = readerSvc.reactionSummary("WARRIOR", guideId, actorId);
      int expected = summary.likedByActor() ? 1 : 0;
      if (summary.likeCount() != expected) {
        tornReads.incrementAndGet();
      }
    }
    stopWriter.set(true);
  }

  private static void createLegacyShelf(Path shelfPath, String likedId, String unlikedId)
      throws Exception {
    try (Connection conn =
            DriverManager.getConnection("jdbc:sqlite:" + shelfPath.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + SHELF_APP_ID);
      st.execute("PRAGMA user_version=1");
      st.execute(
          "CREATE TABLE p18_community_builds(role TEXT,id TEXT,title TEXT,card TEXT,created INTEGER"
              + " NOT NULL,liked INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(role,id))");
      st.execute(
          "CREATE TABLE p18_pinned_builds(role TEXT PRIMARY KEY,id TEXT NOT NULL,FOREIGN"
              + " KEY(role,id) REFERENCES p18_community_builds(role,id))");
      st.execute(
          "INSERT INTO p18_community_builds VALUES('WARRIOR','"
              + likedId
              + "','Legacy Liked','"
              + guideJson("WARRIOR", "Legacy Liked")
              + "',1700000000,1)");
      st.execute(
          "INSERT INTO p18_community_builds VALUES('WARRIOR','"
              + unlikedId
              + "','Legacy Unliked','"
              + guideJson("WARRIOR", "Legacy Unliked")
              + "',1700000001,0)");
    }
  }

  private static int countRows(Path dbPath, String sql) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void checkRowLikeCount(
      List<Map<String, Object>> rows, String id, int expected) {
    for (var row : rows) {
      if (id.equals(row.get("id"))) {
        int likeCount = ((Number) row.get("like_count")).intValue();
        int liked = ((Number) row.get("liked")).intValue();
        check(
            likeCount == expected && liked == expected,
            "攻略 "
                + id
                + " 列表计数期望 like_count="
                + expected
                + " liked="
                + expected
                + "，实际 like_count="
                + likeCount
                + " liked="
                + liked);
        return;
      }
    }
    throw new AssertionError("未在列表中找到攻略: " + id);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static String createMiniCatalog(Path file) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("PRAGMA application_id=" + CATALOG_APP_ID);
      st.execute("PRAGMA user_version=1");
      st.execute("CREATE TABLE native_class(id TEXT)");
      st.execute("INSERT INTO native_class VALUES('WARRIOR')");
      st.execute(
          "CREATE TABLE skill(id TEXT,src TEXT,owner TEXT,min_level INTEGER,max_rank INTEGER,"
              + "learn_interval INTEGER,hits INTEGER,power_rate REAL,cooldown REAL)");
      st.execute("INSERT INTO skill VALUES('DoubleSlash','s1','WARRIOR',1,10,2,1,1.5,3.0)");
      st.execute("CREATE TABLE usable(id TEXT,src TEXT,class_id TEXT)");
      st.execute("INSERT INTO usable VALUES('DoubleSlash','s1','WARRIOR')");
      st.execute("CREATE TABLE prerequisite(id TEXT,src TEXT,prior TEXT,rank INTEGER)");
      st.execute(
          "CREATE TABLE item(id TEXT,part TEXT,category TEXT,min_level INTEGER,max_level INTEGER)");
      st.execute("INSERT INTO item VALUES('Default_Equip_SWORD','WEAPON','SWORD',1,70)");
      st.execute("CREATE TABLE class_link(class_id TEXT,kind TEXT,target TEXT)");
      st.execute("INSERT INTO class_link VALUES('WARRIOR','category','SWORD')");
      st.execute("CREATE TABLE imprint(id TEXT,target_class TEXT,target_skill TEXT)");
      st.execute("CREATE TABLE native_set(id TEXT,src TEXT)");
      st.execute("CREATE TABLE set_member(set_id TEXT,src TEXT,item_id TEXT)");
      st.execute("CREATE TABLE set_threshold(set_id TEXT,src TEXT,pieces INTEGER)");
      st.execute("CREATE TABLE preset(role TEXT,card TEXT)");
      st.execute(
          "INSERT INTO preset VALUES('WARRIOR','" + guideJson("WARRIOR", "Stock Warrior") + "')");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static String guideJson(String role, String title) {
    return "[1,\""
        + role
        + "\",\""
        + title
        + "\",["
        + "[15,[[\"DoubleSlash\",1]],[\"Default_Equip_SWORD\"],[],[]],"
        + "[50,[[\"DoubleSlash\",2]],[\"Default_Equip_SWORD\"],[],[]],"
        + "[70,[[\"DoubleSlash\",3]],[\"Default_Equip_SWORD\"],[],[]]"
        + "]]";
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
