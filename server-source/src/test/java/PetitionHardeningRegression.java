// 【模块职责】独立 SQLite 回归验证 AchievementAndPetitionService 的请愿配额、GM 鉴权、单事务原子关闭与一次性建表。
// 【上游入口与下游输出】在临时目录创建独立 SQLite 库运行，验证 submitPetition/listPetitions/getPetitionStatus/closePetition。
// 【线程模型与不变量】严禁触碰 ser/data/jfzr.db；并发测试覆盖冷却竞争、并发结单不覆盖与持写锁下的无写只读查询。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例使用独立角色或时间偏移，避免断言互相干扰，不吞异常。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.AchievementAndPetitionService;
import org.jfzr.feature.AchievementAndPetitionService.PetitionTicket;
import org.jfzr.feature.WriteTxn;

public final class PetitionHardeningRegression {
  private static int passed;

  private PetitionHardeningRegression() {}

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void rejects(ThrowingOp op, Class<? extends Throwable> expected, String label)
      throws Exception {
    try {
      op.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        passed++;
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for " + label + ", got " + ex, ex);
    }
    throw new AssertionError("Expected rejection: " + label);
  }

  private static void seedCharacters(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash) "
              + "VALUES(1,'gm_acc',''),(2,'p2',''),(3,'p3',''),(4,'p4',''),(5,'p5','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(1,1,0,'GmChar',1,70,5000),"
              + "(2,2,0,'PlayerTwo',2,30,1000),"
              + "(3,3,0,'PlayerThree',2,30,1000),"
              + "(4,4,0,'PlayerFour',2,30,1000),"
              + "(5,5,0,'PlayerFive',2,30,1000)");
    }
  }

  private static void testSubmitValidationAndQuotas(Database db) throws Exception {
    // 1. Ghost character rejected
    rejects(
        () -> AchievementAndPetitionService.submitPetition(db, 999999L, "Ghost", "Missing char", 1),
        IllegalArgumentException.class,
        "ghost character submit rejected");
    check(scalar(db, "SELECT COUNT(*) FROM p9_tickets WHERE owner=999999") == 0,
        "ghost character inserts no ticket");

    // 2. NUL byte in title/content rejected
    rejects(
        () -> AchievementAndPetitionService.submitPetition(db, 2L, "Bad\0Title", "Body", 1),
        IllegalArgumentException.class,
        "NUL in title rejected");
    rejects(
        () -> AchievementAndPetitionService.submitPetition(db, 2L, "Title", "Bad\0Content", 1),
        IllegalArgumentException.class,
        "NUL in content rejected");

    // 3. Cooldown: first succeeds, immediate second fails, after >60s succeeds
    PetitionTicket first =
        AchievementAndPetitionService.submitPetition(db, 2L, "Ticket 1", "Help me", 2);
    check(first.id() > 0 && "OPEN".equals(first.status()), "first valid submit succeeds");
    rejects(
        () -> AchievementAndPetitionService.submitPetition(db, 2L, "Ticket 2", "Too fast", 2),
        IllegalStateException.class,
        "second submit within 60s cooldown rejected");

    long now = Instant.now().getEpochSecond();
    exec(db, "UPDATE p9_tickets SET created=? WHERE id=?", now - 61, first.id());
    PetitionTicket second =
        AchievementAndPetitionService.submitPetition(db, 2L, "Ticket 2", "After cooldown", 2);
    check(second.id() > first.id(), "submit succeeds after cooldown expires");

    // 4. Open/IN_REVIEW cap (< 20)
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      for (int i = 0; i < 20; i++) {
        long ts = now - 7200 + i;
        execOn(conn, "INSERT INTO p9_tickets(owner,created,title,content,category) VALUES(?,?,?,?,?)",
            3L, ts, "Open-" + i, "Content-" + i, 1);
        long tid = scalarOn(conn, "SELECT last_insert_rowid()");
        String st = (i == 19) ? "IN_REVIEW" : "OPEN";
        execOn(conn, "INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(?,?,?,?)",
            tid, st, "", ts);
      }
      tx.commit();
    }
    rejects(
        () -> AchievementAndPetitionService.submitPetition(db, 3L, "Open-21", "Over cap", 1),
        IllegalStateException.class,
        "21st open/in-review petition rejected");

    long oneOpenId = scalar(db, "SELECT id FROM p9_tickets WHERE owner=3 ORDER BY id ASC LIMIT 1");
    AchievementAndPetitionService.closePetition(db, 1L, oneOpenId, "Resolved one", true);
    PetitionTicket afterClose =
        AchievementAndPetitionService.submitPetition(db, 3L, "Open-20-again", "Room freed", 1);
    check(afterClose.id() > 0, "submit succeeds after closing an open petition");

    // 5. Daily 24h cap (< 50), even when all 50 are CLOSED
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      for (int i = 0; i < 50; i++) {
        long ts = now - 3600 + i;
        execOn(conn, "INSERT INTO p9_tickets(owner,created,title,content,category) VALUES(?,?,?,?,?)",
            4L, ts, "Daily-" + i, "Body-" + i, 1);
        long tid = scalarOn(conn, "SELECT last_insert_rowid()");
        execOn(conn, "INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(?,'CLOSED','done',?)",
            tid, ts);
      }
      tx.commit();
    }
    rejects(
        () -> AchievementAndPetitionService.submitPetition(db, 4L, "Daily-51", "Over daily cap", 1),
        IllegalStateException.class,
        "51st petition in 24h rejected even if all prior are closed");

    long oldestDailyId = scalar(db, "SELECT id FROM p9_tickets WHERE owner=4 ORDER BY id ASC LIMIT 1");
    exec(db, "UPDATE p9_tickets SET created=? WHERE id=?", now - 90_000, oldestDailyId);
    PetitionTicket afterWindow =
        AchievementAndPetitionService.submitPetition(db, 4L, "Daily-50-ok", "Old ticket aged out", 1);
    check(afterWindow.id() > 0, "submit succeeds once 24h count drops below 50");

    // 6. Concurrent burst submit respects cooldown atomically
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger rejectedCount = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    AchievementAndPetitionService.submitPetition(db, 5L, "Burst-" + idx, "Spam", 1);
                    okCount.incrementAndGet();
                  } catch (IllegalStateException ex) {
                    rejectedCount.incrementAndGet();
                  }
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      check(okCount.get() == 1 && rejectedCount.get() == 7,
          "concurrent burst submit allows exactly 1 ticket, got ok=" + okCount.get() + " rej=" + rejectedCount.get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testListPetitionsAuth(Database db) throws Exception {
    rejects(
        () -> AchievementAndPetitionService.listPetitions(db, 0L, true),
        IllegalArgumentException.class,
        "3-arg listPetitions(owner=0, includeClosed=true) rejected");
    rejects(
        () -> AchievementAndPetitionService.listPetitions(db, 0L, false),
        IllegalArgumentException.class,
        "3-arg listPetitions(owner=0, includeClosed=false) rejected");
    rejects(
        () -> AchievementAndPetitionService.listPetitions(db, 0L, true, false),
        IllegalArgumentException.class,
        "4-arg non-GM listPetitions(owner=0) rejected");
    rejects(
        () -> AchievementAndPetitionService.listPetitions(db, 0L, false, false),
        IllegalArgumentException.class,
        "4-arg non-GM listPetitions(owner=0, open) rejected");
    rejects(
        () -> AchievementAndPetitionService.listPetitions(db, -1L, true, true),
        IllegalArgumentException.class,
        "4-arg GM listPetitions(owner=-1) rejected");

    List<PetitionTicket> gmAll = AchievementAndPetitionService.listPetitions(db, 0L, true, true);
    long distinctOwners = gmAll.stream().map(PetitionTicket::owner).distinct().count();
    check(gmAll.size() >= 4 && distinctOwners >= 3,
        "4-arg GM listPetitions(owner=0, isGm=true) returns cross-owner global tickets");

    List<PetitionTicket> ownerOnly = AchievementAndPetitionService.listPetitions(db, 2L, true);
    check(ownerOnly.size() == 2 && ownerOnly.stream().allMatch(t -> t.owner() == 2L),
        "3-arg listPetitions(owner>0) still works for owner");
  }

  private static void testAtomicClosePetition(Database db) throws Exception {
    long now = Instant.now().getEpochSecond();
    exec(db, "UPDATE p9_tickets SET created=? WHERE owner=2", now - 120);
    PetitionTicket seqTicket =
        AchievementAndPetitionService.submitPetition(db, 2L, "Seq close", "Body", 1);

    // NUL byte in resolution rejected
    rejects(
        () -> AchievementAndPetitionService.closePetition(db, 1L, seqTicket.id(), "Fix\0ed", true),
        IllegalArgumentException.class,
        "NUL in resolution rejected");
    // Non-owner non-GM rejected
    rejects(
        () -> AchievementAndPetitionService.closePetition(db, 3L, seqTicket.id(), "Hijack", false),
        IllegalArgumentException.class,
        "non-owner non-GM close rejected");

    // Sequential close: second close must not overwrite resolution or updated_at
    PetitionTicket firstClose =
        AchievementAndPetitionService.closePetition(db, 1L, seqTicket.id(), "First GM resolution", true);
    check("CLOSED".equals(firstClose.status()) && "First GM resolution".equals(firstClose.resolution()),
        "first close succeeds");
    long fixedUpdatedAt = 1_700_000_123L;
    exec(db, "UPDATE p9_petition_status SET updated_at=? WHERE ticket_id=?", fixedUpdatedAt, seqTicket.id());

    PetitionTicket secondClose =
        AchievementAndPetitionService.closePetition(db, 2L, seqTicket.id(), "Player overwrite", false);
    check("CLOSED".equals(secondClose.status()) && "First GM resolution".equals(secondClose.resolution()),
        "second close returns original resolution");
    check(scalar(db, "SELECT updated_at FROM p9_petition_status WHERE ticket_id=?", seqTicket.id()) == fixedUpdatedAt,
        "second close does not overwrite updated_at");
    rejects(
        () -> AchievementAndPetitionService.closePetition(db, 3L, seqTicket.id(), "Sneak", false),
        IllegalArgumentException.class,
        "non-owner still denied even on already-closed ticket");

    // Concurrent close race: 8 threads closing same OPEN ticket
    exec(db, "UPDATE p9_tickets SET created=? WHERE owner=2", now - 240);
    PetitionTicket raceTicket =
        AchievementAndPetitionService.submitPetition(db, 2L, "Race close", "Body", 1);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<PetitionTicket>> futures = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        final String res = "Winner-" + i;
        final boolean asGm = (i % 2 == 0);
        final long actor = asGm ? 1L : 2L;
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return AchievementAndPetitionService.closePetition(db, actor, raceTicket.id(), res, asGm);
                }));
      }
      start.countDown();
      List<PetitionTicket> results = new ArrayList<>();
      for (Future<PetitionTicket> f : futures) {
        results.add(f.get());
      }
      PetitionTicket persisted =
          AchievementAndPetitionService.getPetitionStatus(db, 1L, raceTicket.id(), true);
      check("CLOSED".equals(persisted.status()) && persisted.resolution().startsWith("Winner-"),
          "concurrent close leaves single persisted winning resolution");
      for (PetitionTicket r : results) {
        check("CLOSED".equals(r.status()) && persisted.resolution().equals(r.resolution()),
            "every concurrent closer observes the same winning resolution");
      }
      PetitionTicket afterRace =
          AchievementAndPetitionService.closePetition(db, 1L, raceTicket.id(), "Late overwrite", true);
      check(persisted.resolution().equals(afterRace.resolution()),
          "post-race close does not overwrite winning resolution");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testOnceOnlySchemaInitAndIndex(Database db, Path dbFile) throws Exception {
    // 1. Composite index exists
    long idxCount =
        scalar(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='idx_p9_tickets_owner_created'");
    check(idxCount == 1, "idx_p9_tickets_owner_created index created");

    // 2. While another connection holds SQLite's write lock (BEGIN IMMEDIATE), read-only calls
    //    succeed immediately without attempting DDL or seed writes.
    long sampleTicketId = scalar(db, "SELECT id FROM p9_tickets WHERE owner=2 LIMIT 1");
    try (Connection lockConn = db.open();
        WriteTxn holdWriteLock = new WriteTxn(lockConn)) {
      List<PetitionTicket> ownerList = AchievementAndPetitionService.listPetitions(db, 2L, true);
      List<PetitionTicket> gmList = AchievementAndPetitionService.listPetitions(db, 0L, true, true);
      PetitionTicket status =
          AchievementAndPetitionService.getPetitionStatus(db, 2L, sampleTicketId, false);
      var achievements = AchievementAndPetitionService.listAchievements(db, 2L);
      check(!ownerList.isEmpty() && !gmList.isEmpty() && status.id() == sampleTicketId && !achievements.isEmpty(),
          "read-only calls execute zero DDL/seed writes while write lock is held");
      holdWriteLock.rollback();
    }

    // 3. Read-only snapshot Database can also call read-only queries without DDL/seed failure
    try (Database roDb = Database.readOnlySnapshot(dbFile, SoloBalance.VANILLA)) {
      List<PetitionTicket> roList = AchievementAndPetitionService.listPetitions(roDb, 2L, true);
      PetitionTicket roStatus =
          AchievementAndPetitionService.getPetitionStatus(roDb, 2L, sampleTicketId, false);
      check(!roList.isEmpty() && roStatus.id() == sampleTicketId,
          "readOnlySnapshot supports listPetitions and getPetitionStatus without writes");
    }
  }

  private static void exec(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open()) {
      execOn(conn, sql, args);
    }
  }

  private static void execOn(Connection conn, String sql, Object... args) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open()) {
      return scalarOn(conn, sql, args);
    }
  }

  private static long scalarOn(Connection conn, String sql, Object... args) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("petition-hardening-");
    Path dbFile = dir.resolve("petition.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(props))) {
      seedCharacters(db);
      testSubmitValidationAndQuotas(db);
      testListPetitionsAuth(db);
      testAtomicClosePetition(db);
      testOnceOnlySchemaInitAndIndex(db, dbFile);
      System.out.println("PetitionHardeningRegression PASS assertions=" + passed);
    } finally {
      deleteTree(dir);
    }
  }
}
