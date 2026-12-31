/* 【模块职责】无尽裂隙 L026 红队反作弊回归测试，验证服务端权威熵源、活跃局锁定、EXIT->ENTER 防 SL 与幽灵角色拦截。
 * 【上游入口与下游输出】独立 main() 回归入口，使用隔离临时 SQLite 库验证 OP_RIFT_ENTER/PROGRESS/EXIT 反作弊契约。
 * 【线程模型与不变量】单测试进程隔离运行，运行结束后自动清理临时目录，不触碰线上数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅验证 EndlessRiftSessionService 反作弊边界，不得放宽任何权威熵源或锁定断言。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.feature.zenith.EndlessRiftSessionService.RiftAffix;
import org.jfzr.feature.zenith.EndlessRiftSessionService.RiftFloorState;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

public final class L026AffixAndSlAnticheatTest {
  private static final long CHAR_A = 101L;
  private static final long CHAR_B = 102L;
  private static final long CHAR_C = 103L;
  private static final long GHOST_CHAR = 999999L;
  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l026-rift-anticheat-");
    try {
      String dbPath = tmpDir.resolve("l026_test.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedCharacters(db);
        testForgedSeedWeekAndActiveSessionLock(db);
        testExitEnterAntiSlBeforeFloor1Clear(db);
        testGhostAndInvalidCharacterRejected(db);
        testWeekRolloverUnlocksUnclearedSeed(db);
      }
      System.out.println("PASS L026AffixAndSlAnticheatTest: forgedSeedBlocked=OK"
          + " activeSessionLock=OK exitEnterAntiSl=OK ghostRejected=OK weekRollover=OK");
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + "name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 70,"
          + "gold INTEGER NOT NULL DEFAULT 10000)");
      st.execute("INSERT INTO game_character(id,account_id,name,level,gold) VALUES"
          + " (101,1,'AnticheatHeroA',70,10000),"
          + " (102,2,'AnticheatHeroB',70,10000),"
          + " (103,3,'AnticheatHeroC',70,10000)");
    }
  }

  private static void testForgedSeedWeekAndActiveSessionLock(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    long weekBefore = currentUtcWeekId();
    Packet firstEnter = sendEnter(rift, db, CHAR_A, 0x1111222233334444L, 99999L);
    long weekAfter = currentUtcWeekId();
    check(readStatus(firstEnter) == 0L, "首次正常入场必须成功");

    long persistedWeek = queryLong(db, "SELECT week_id FROM rift_sessions WHERE character_id=?", CHAR_A);
    long initialSeed = queryLong(db, "SELECT seed FROM rift_sessions WHERE character_id=?", CHAR_A);
    check(persistedWeek >= weekBefore && persistedWeek <= weekAfter,
        "服务端必须强制锁定当前 UTC weekId，忽略客户端伪造周次 99999");
    check(initialSeed != 0x1111222233334444L, "服务端必须忽略客户端伪造种子");

    // 推进至第 11 层（通关 10 次）模拟红队 PoC 局中 SL 场景
    for (int i = 0; i < 10; i++) {
      moveToBossCell(rift, db, CHAR_A);
      Packet prog = rift.handlePacket(db, CHAR_A,
          new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS,
              new PacketWriter().u32(i % 3).u8(1).toByteArray()));
      check(readStatus(prog) == 0L, "第 " + (i + 1) + " 层推进应成功");
    }
    RiftFloorState floor11Before = rift.resumeRun(db, CHAR_A).orElseThrow();
    List<RiftAffix> affixesBefore = rift.currentAffixes(CHAR_A);
    check(floor11Before.floor() == 11, "应处于第 11 层");

    // 活跃局中连续重发不同伪造 seed/weekId 的 OP_RIFT_ENTER
    long[] forgedSeeds = {1L, 42L, 0x5555666677778888L, -123456789L};
    long[] forgedWeeks = {1L, 3001L, 88888L, 0L};
    for (int i = 0; i < forgedSeeds.length; i++) {
      Packet reenter = sendEnter(rift, db, CHAR_A, forgedSeeds[i], forgedWeeks[i]);
      PacketReader r = new PacketReader(reenter.body());
      check(r.u32() == 0L && r.u32() == 11L, "活跃局重发入场应幂等返回第 11 层原局");
      RiftFloorState after = rift.resumeRun(db, CHAR_A).orElseThrow();
      check(after.seed() == initialSeed, "活跃局中伪造入场不得改写种子");
      check(Arrays.equals(after.doorMasks(), floor11Before.doorMasks()), "活跃局中门拓扑不得改写");
      check(rift.currentAffixes(CHAR_A).equals(affixesBefore), "活跃局中词缀必须纹丝不动");
      check(queryLong(db, "SELECT week_id FROM rift_sessions WHERE character_id=?", CHAR_A) == persistedWeek,
          "数据库中 week_id 不得被伪造载荷改写");
    }

    // 断线后仅存数据库活跃局（active=1），重发伪造 OP_RIFT_ENTER 也必须恢复原局
    rift.disconnectSession(CHAR_A);
    Packet reconnect = sendEnter(rift, db, CHAR_A, 777777L, 44444L);
    PacketReader rr = new PacketReader(reconnect.body());
    check(rr.u32() == 0L && rr.u32() == 11L, "断线重连后重发入场必须恢复第 11 层原局");
    check(rift.resumeRun(db, CHAR_A).orElseThrow().seed() == initialSeed, "断线重连不得重置种子");
    check(rift.currentAffixes(CHAR_A).equals(affixesBefore), "断线重连不得重置词缀");
  }

  private static void testExitEnterAntiSlBeforeFloor1Clear(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    Packet enter1 = sendEnter(rift, db, CHAR_B, 11111L, 2001L);
    check(readStatus(enter1) == 0L, "角色 B 首次入场成功");
    RiftFloorState run1 = rift.resumeRun(db, CHAR_B).orElseThrow();
    long weekId = queryLong(db, "SELECT week_id FROM rift_sessions WHERE character_id=?", CHAR_B);
    List<RiftAffix> floor1Affixes = rift.currentAffixes(CHAR_B);
    List<RiftAffix> floor3Affixes = EndlessRiftSessionService.resolveAffixes(weekId, run1.seed(), 3);
    List<RiftAffix> floor6Affixes = EndlessRiftSessionService.resolveAffixes(weekId, run1.seed(), 6);

    // 未通关第 1 层反复 EXIT -> ENTER，验证种子、拓扑与各层派生词缀均被锁定
    for (int attempt = 0; attempt < 3; attempt++) {
      Packet exit = rift.handlePacket(db, CHAR_B,
          new Packet(EndlessRiftSessionService.OP_RIFT_EXIT, new byte[0]));
      check(readStatus(exit) == 0L, "未通关退出应成功");
      EndlessRiftSessionService serviceToUse = attempt == 2 ? new EndlessRiftSessionService() : rift;
      Packet reenter = sendEnter(serviceToUse, db, CHAR_B, 22222L + attempt, 3001L + attempt);
      check(readStatus(reenter) == 0L, "退出后重开应成功");
      RiftFloorState reentered = serviceToUse.resumeRun(db, CHAR_B).orElseThrow();
      check(reentered.seed() == run1.seed(), "未通关第 1 层 EXIT->ENTER 必须锁定原种子，阻断 SL");
      check(Arrays.equals(reentered.doorMasks(), run1.doorMasks()), "未通关重开拓扑必须保持一致");
      check(serviceToUse.currentAffixes(CHAR_B).equals(floor1Affixes), "第 1 层词缀必须锁定");
      check(EndlessRiftSessionService.resolveAffixes(weekId, reentered.seed(), 3).equals(floor3Affixes),
          "第 3 层派生词缀不得因未通关 EXIT->ENTER 变化");
      check(EndlessRiftSessionService.resolveAffixes(weekId, reentered.seed(), 6).equals(floor6Affixes),
          "第 6 层派生词缀不得因未通关 EXIT->ENTER 变化");
      rift = serviceToUse;
    }

    // 通关第 1 层后再 EXIT -> ENTER，应允许开启新局并生成新的权威随机种子
    moveToBossCell(rift, db, CHAR_B);
    Packet clear1 = rift.handlePacket(db, CHAR_B,
        new Packet(EndlessRiftSessionService.OP_RIFT_PROGRESS, new PacketWriter().u32(0).u8(1).toByteArray()));
    check(readStatus(clear1) == 0L, "通关第 1 层应成功");
    Packet exitAfterClear = rift.handlePacket(db, CHAR_B,
        new Packet(EndlessRiftSessionService.OP_RIFT_EXIT, new byte[0]));
    check(readStatus(exitAfterClear) == 0L, "通关后退出应成功");
    Packet freshEnter = sendEnter(rift, db, CHAR_B, 987654321L, 12345L);
    check(readStatus(freshEnter) == 0L, "通关后重开应成功");
    RiftFloorState freshRun = rift.resumeRun(db, CHAR_B).orElseThrow();
    check(freshRun.floor() == 1 && freshRun.seed() != run1.seed() && freshRun.seed() != 987654321L,
        "通关第 1 层后 EXIT->ENTER 应生成全新的服务端权威随机种子");
  }

  private static void testGhostAndInvalidCharacterRejected(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    EndlessRiftSessionService.ensureSchema(db);
    long rowsBefore = queryLong(db, "SELECT count(*) FROM rift_sessions WHERE character_id=?", GHOST_CHAR);
    check(rowsBefore == 0L, "测试前幽灵角色在 rift_sessions 中应无记录");

    Packet ghostReply = sendEnter(rift, db, GHOST_CHAR, 123456L, 2026L);
    check(readStatus(ghostReply) == 1L, "不存在的角色 999999 发送 OP_RIFT_ENTER 必须返回状态码 1");
    long rowsAfter = queryLong(db, "SELECT count(*) FROM rift_sessions WHERE character_id=?", GHOST_CHAR);
    check(rowsAfter == 0L, "幽灵角色被拒后不得在 rift_sessions 中残留新增行");
    check(rift.resumeRun(db, GHOST_CHAR).isEmpty(), "幽灵角色不得建立内存或数据库会话");

    Packet zeroReply = sendEnter(rift, db, 0L, 123456L, 2026L);
    check(readStatus(zeroReply) == 1L, "characterId=0 必须返回状态码 1");
    Packet negReply = sendEnter(rift, db, -5L, 123456L, 2026L);
    check(readStatus(negReply) == 1L, "负数 characterId 必须返回状态码 1");
  }

  private static void testWeekRolloverUnlocksUnclearedSeed(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    long week1 = 2900L;
    long week2 = 2901L;
    Packet enterW1 = rift.handleEnter(db, CHAR_C, 424242L, week1);
    check(readStatus(enterW1) == 0L, "第 2900 周入场成功");
    Packet exitW1 = rift.handleExit(db, CHAR_C);
    check(readStatus(exitW1) == 0L, "第 2900 周未通关退出成功");

    // 同一周重开仍被锁定在 424242L
    Packet reenterW1 = rift.handleEnter(db, CHAR_C, 999999L, week1);
    check(readStatus(reenterW1) == 0L, "同周未通关重开应成功并复用锁定种子");
    check(rift.resumeRun(db, CHAR_C).orElseThrow().seed() == 424242L, "同周未通关必须复用原种子");
    rift.handleExit(db, CHAR_C);

    // 跨周后解锁，允许使用新周次的新种子
    Packet enterW2 = rift.handleEnter(db, CHAR_C, 777777L, week2);
    check(readStatus(enterW2) == 0L, "跨周后入场应成功");
    check(rift.resumeRun(db, CHAR_C).orElseThrow().seed() == 777777L, "跨周后应解除未通关种子锁定");
    check(queryLong(db, "SELECT week_id FROM rift_sessions WHERE character_id=?", CHAR_C) == week2,
        "跨周后持久化 week_id 应更新为新周次");
  }

  private static void moveToBossCell(
      EndlessRiftSessionService rift, Database db, long characterId) {
    RiftFloorState state = rift.resumeRun(db, characterId).orElseThrow();
    List<Integer> path = findShortestDoorPath(state.doorMasks(), state.currentCell(), state.bossCell());
    check(!path.isEmpty(), "BFS 必须找到抵达 bossCell 的合法连通路径");
    for (int dir : path) {
      Packet step = rift.handlePacket(db, characterId,
          new Packet(EndlessRiftSessionService.OP_RIFT_MOVE, new PacketWriter().u32(dir).toByteArray()));
      check(readStatus(step) == 0L, "合法门方向移动必须成功: dir=" + dir);
    }
  }

  private static List<Integer> findShortestDoorPath(byte[] doorMasks, int start, int target) {
    int total = GRID * GRID;
    int[] prevCell = new int[total];
    int[] prevDir = new int[total];
    Arrays.fill(prevCell, -1);
    Arrays.fill(prevDir, -1);

    ArrayDeque<Integer> queue = new ArrayDeque<>();
    queue.add(start);
    prevCell[start] = start;

    while (!queue.isEmpty()) {
      int cur = queue.removeFirst();
      if (cur == target) {
        break;
      }
      int r = cur / GRID;
      int c = cur % GRID;
      for (int dir = 0; dir < 4; dir++) {
        if ((doorMasks[cur] & (1 << dir)) == 0) {
          continue;
        }
        int next = (r + DIR_DR[dir]) * GRID + (c + DIR_DC[dir]);
        if (prevCell[next] == -1) {
          prevCell[next] = cur;
          prevDir[next] = dir;
          queue.add(next);
        }
      }
    }

    if (prevCell[target] == -1) {
      return List.of();
    }
    List<Integer> dirs = new ArrayList<>();
    for (int cur = target; cur != start; cur = prevCell[cur]) {
      dirs.add(prevDir[cur]);
    }
    Collections.reverse(dirs);
    return dirs;
  }

  private static Packet sendEnter(
      EndlessRiftSessionService rift, Database db, long characterId, long forgedSeed, long forgedWeek) {
    byte[] body = new PacketWriter().u64(forgedSeed).u64(forgedWeek).toByteArray();
    return rift.handlePacket(db, characterId, new Packet(EndlessRiftSessionService.OP_RIFT_ENTER, body));
  }

  private static long readStatus(Packet packet) {
    return new PacketReader(packet.body()).u32();
  }

  private static long currentUtcWeekId() {
    return Math.max(1L, Instant.now().getEpochSecond() / (7L * 86400L));
  }

  private static long queryLong(Database db, String sql, long param) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "query missing row: " + sql);
        return rs.getLong(1);
      }
    }
  }
}
