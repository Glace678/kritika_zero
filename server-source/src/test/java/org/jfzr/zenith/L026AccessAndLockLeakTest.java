/* 【模块职责】无尽裂隙 L026 红队准入与字符锁泄漏回归测试，验证封禁账号、软删角色拦截及 characterLocks 零残留回收。
 * 【上游入口与下游输出】独立 main() 测试入口，在隔离临时 SQLite 库中驱动 EndlessRiftSessionService 验证准入与锁生命周期。
 * 【线程模型与不变量】隔离临时目录单进程运行，测试结束后自动清理临时库，断言无活跃会话时 characterLocks 严格清零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖封禁/软删准入与字符锁回收边界，不得放宽任何状态码或锁数量断言。
 */

package org.jfzr.zenith;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class L026AccessAndLockLeakTest {
  private static final long ACTIVE_CHAR = 401L;
  private static final long BANNED_CHAR = 402L;
  private static final long SOFT_DELETED_CHAR = 403L;
  private static final long LATE_BAN_CHAR = 404L;
  private static final long LATE_DELETE_CHAR = 405L;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l026-access-lock-leak-");
    try {
      String dbPath = tmpDir.resolve("l026_access_lock.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedAccountsAndCharacters(db);
        testBannedAndSoftDeletedRejectedOnEnter(db);
        testBannedAndSoftDeletedRejectedOnResume(db);
        testGhostRequestsAndDisconnectZeroLockLeak(db);
        testConcurrentLockCleanup(db);
      }
      System.out.println("PASS L026AccessAndLockLeakTest: bannedBlocked=OK softDeletedBlocked=OK"
          + " resumeBlocked=OK ghostLockLeak=0 disconnectLockLeak=0 concurrentCleanup=OK");
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedAccountsAndCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account ("
          + "id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE,"
          + "banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + "name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 70,"
          + "gold INTEGER NOT NULL DEFAULT 10000, delete_at TEXT)");
      st.execute("INSERT INTO account(id,login,banned) VALUES"
          + " (1,'active_user',0),"
          + " (2,'banned_user',1),"
          + " (3,'deleted_char_user',0),"
          + " (4,'late_ban_user',0),"
          + " (5,'late_delete_user',0)");
      st.execute("INSERT INTO game_character(id,account_id,name,level,gold,delete_at) VALUES"
          + " (401,1,'ActiveHero',70,10000,NULL),"
          + " (402,2,'BannedHero',70,10000,NULL),"
          + " (403,3,'SoftDeletedHero',70,10000,'2026-12-31T00:00:00Z'),"
          + " (404,4,'LateBanHero',70,10000,NULL),"
          + " (405,5,'LateDeleteHero',70,10000,NULL)");
    }
    EndlessRiftSessionService.ensureSchema(db);
  }

  private static void testBannedAndSoftDeletedRejectedOnEnter(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();

    Packet bannedEnter = rift.handleEnter(db, BANNED_CHAR, 11111L, 4100L);
    check(readStatus(bannedEnter) == 1L, "封禁账号角色入场必须返回状态码 1");
    check(queryLong(db, "SELECT count(*) FROM rift_sessions WHERE character_id=?", BANNED_CHAR) == 0L,
        "封禁账号角色被拒后不得写入 rift_sessions");
    check(rift.resumeRun(db, BANNED_CHAR).isEmpty(), "封禁账号角色不得恢复会话");

    Packet deletedEnter = rift.handleEnter(db, SOFT_DELETED_CHAR, 22222L, 4100L);
    check(readStatus(deletedEnter) == 1L, "软删除角色入场必须返回状态码 1");
    check(queryLong(db, "SELECT count(*) FROM rift_sessions WHERE character_id=?", SOFT_DELETED_CHAR) == 0L,
        "软删除角色被拒后不得写入 rift_sessions");
    check(rift.resumeRun(db, SOFT_DELETED_CHAR).isEmpty(), "软删除角色不得恢复会话");

    check(characterLocksSize(rift) == 0, "非法入场被拒后 characterLocks 必须清零");

    Packet activeEnter = rift.handleEnter(db, ACTIVE_CHAR, 33333L, 4100L);
    check(readStatus(activeEnter) == 0L, "正常未封禁、未软删角色入场必须成功");
    check(characterLocksSize(rift) == 1, "活跃会话期间应保留对应字符锁");
    rift.handleExit(db, ACTIVE_CHAR);
    check(characterLocksSize(rift) == 0, "正常退出后 characterLocks 必须清零");
  }

  private static void testBannedAndSoftDeletedRejectedOnResume(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();

    check(readStatus(rift.handleEnter(db, LATE_BAN_CHAR, 44444L, 4100L)) == 0L, "初始正常角色 404 入场成功");
    check(readStatus(rift.handleEnter(db, LATE_DELETE_CHAR, 55555L, 4100L)) == 0L, "初始正常角色 405 入场成功");
    rift.disconnectSession(LATE_BAN_CHAR);
    rift.disconnectSession(LATE_DELETE_CHAR);
    check(characterLocksSize(rift) == 0, "disconnectSession 后 characterLocks 必须清零");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE account SET banned = 1 WHERE id = 4");
      st.executeUpdate("UPDATE game_character SET delete_at = '2026-12-31T01:00:00Z' WHERE id = 405");
    }

    Optional<EndlessRiftSessionService.RiftFloorState> bannedResume = rift.resumeRun(db, LATE_BAN_CHAR);
    check(bannedResume.isEmpty(), "断线后账号被封禁的角色 resumeRun 必须返回 empty");
    check(readStatus(rift.handleQueryStatus(db, LATE_BAN_CHAR)) == 1L, "封禁角色查询状态不得恢复会话");
    check(readStatus(rift.handleMove(db, LATE_BAN_CHAR, 1)) == 1L, "封禁角色移动不得恢复会话");

    Optional<EndlessRiftSessionService.RiftFloorState> deletedResume = rift.resumeRun(db, LATE_DELETE_CHAR);
    check(deletedResume.isEmpty(), "断线后被软删的角色 resumeRun 必须返回 empty");
    check(readStatus(rift.handleQueryStatus(db, LATE_DELETE_CHAR)) == 1L, "软删角色查询状态不得恢复会话");
    check(readStatus(rift.handleMove(db, LATE_DELETE_CHAR, 1)) == 1L, "软删角色移动不得恢复会话");

    check(characterLocksSize(rift) == 0, "封禁/软删恢复被拒后 characterLocks 必须保持为 0");
  }

  private static void testGhostRequestsAndDisconnectZeroLockLeak(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();

    // 非法非正 characterId 快速返回，不得创建锁
    check(readStatus(rift.handleEnter(db, 0L, 1L, 4100L)) == 1L, "characterId=0 必须拒绝");
    check(readStatus(rift.handleEnter(db, -7L, 1L, 4100L)) == 1L, "characterId<0 必须拒绝");
    check(readStatus(rift.handleMove(db, -7L, 0)) == 1L, "handleMove characterId<0 必须拒绝");
    check(readStatus(rift.handleQueryStatus(db, 0L)) == 1L, "handleQueryStatus characterId=0 必须拒绝");
    check(readStatus(rift.handleExit(db, -1L)) == 1L, "handleExit characterId<0 必须拒绝");
    rift.disconnectSession(0L);
    rift.disconnectSession(-1L);
    check(characterLocksSize(rift) == 0, "非法 characterId 请求后 characterLocks 必须为 0");

    // 连续 1,000 次不存在角色 ID 请求，验证 characterLocks 零残留
    for (int i = 0; i < 1000; i++) {
      long ghostId = 900_000L + i;
      Packet enter = rift.handleEnter(db, ghostId, 7777L + i, 4100L);
      check(readStatus(enter) == 1L, "幽灵角色 " + ghostId + " 入场必须返回状态码 1");
      if ((i & 3) == 0) {
        check(rift.resumeRun(db, ghostId).isEmpty(), "幽灵角色 resumeRun 必须为空");
        check(readStatus(rift.handleQueryStatus(db, ghostId)) == 1L, "幽灵角色状态查询必须返回 1");
        check(readStatus(rift.handleExit(db, ghostId)) == 1L, "幽灵角色退出必须返回 1");
      }
    }
    check(characterLocksSize(rift) == 0,
        "连续 1,000 次幽灵角色请求后 characterLocks.size() 必须为 0，实际=" + characterLocksSize(rift));

    // 合法角色反复入场 + disconnectSession，验证锁完全释放
    for (int round = 0; round < 20; round++) {
      check(readStatus(rift.handleEnter(db, ACTIVE_CHAR, 8888L + round, 4100L)) == 0L,
          "合法角色第 " + round + " 轮入场成功");
      check(characterLocksSize(rift) == 1, "活跃会话存在时保留 1 条锁");
      rift.disconnectSession(ACTIVE_CHAR);
      check(characterLocksSize(rift) == 0, "disconnectSession 后锁必须立即回收");
    }
  }

  private static void testConcurrentLockCleanup(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    int workers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      CountDownLatch gate = new CountDownLatch(1);
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < workers; t++) {
        final int tid = t;
        futures.add(pool.submit(() -> {
          try {
            gate.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for gate", interrupted);
          }
          for (int i = 0; i < 40; i++) {
            long ghostId = 880_000L + (i % 4);
            check(readStatus(rift.handleEnter(db, ghostId, tid * 100L + i, 4100L)) == 1L,
                "并发幽灵角色入场必须被拒");
            if ((tid & 1) == 0) {
              check(readStatus(rift.handleEnter(db, ACTIVE_CHAR, 12345L, 4100L)) == 0L,
                  "并发合法角色入场必须成功");
            } else {
              rift.disconnectSession(ACTIVE_CHAR);
            }
          }
        }));
      }
      gate.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      rift.disconnectSession(ACTIVE_CHAR);
      check(characterLocksSize(rift) == 0,
          "8 线程并发入场/断线与幽灵请求结束后 characterLocks.size() 必须为 0，实际="
              + characterLocksSize(rift));
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private static long readStatus(Packet packet) {
    return new PacketReader(packet.body()).u32();
  }

  private static int characterLocksSize(EndlessRiftSessionService service) throws Exception {
    Field f = EndlessRiftSessionService.class.getDeclaredField("characterLocks");
    f.setAccessible(true);
    Map<?, ?> map = (Map<?, ?>) f.get(service);
    return map.size();
  }

  private static long queryLong(Database db, String sql, long param) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "Expected row for " + sql);
        return rs.getLong(1);
      }
    }
  }
}
