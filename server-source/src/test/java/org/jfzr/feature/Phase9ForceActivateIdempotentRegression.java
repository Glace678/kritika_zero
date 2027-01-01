/* 【模块职责】验证 Phase9ForceCatalog.activate 与 0xD652 原力魔方的 locked 幂等/未锁定重随语义及 force-discard CLI 入口。
 * 【上游入口与下游输出】独立命令行回归入口，使用临时 SQLite 与临时 XML 静态目录，不触碰生产库与现有资源。
 * 【线程模型与不变量】覆盖单线程与多线程并发激活；locked=1 严格幂等不变，locked=0 允许重随并单行更新 p9_cube_roll，goldDelta 恒为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 Phase9ForceCatalog.activate、0xD652 或 force-discard 后必须重新运行本回归。
 */
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9ForceActivateIdempotentRegression {
  private record CubeRoll(String name, float value) {}

  private static int assertions;

  private Phase9ForceActivateIdempotentRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("p9-force-activate-idem-");
    try {
      writeWideBandForceXmlFixture(tmp);
      try (Database db =
          new Database(
              tmp.resolve("force-idem.db").toString(),
              new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedDatabase(db);
        String root = tmp.toString();
        testDirectActivateIdempotentAndOutOfRange(db, root);
        testWire0xD652UnlockedReplayIdempotent(db, root);
        testConcurrentFirstActivateIdempotent(db, root);
        testOfflineForceDiscardCli(db, root);
      }
      System.out.println("PASS Phase9ForceActivateIdempotentRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmp)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'idem_user','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES (1,1,0,'IdemHero1',1,70,50000),"
              + "(2,1,1,'IdemHero2',1,70,50000)");
    }
  }

  private static void writeWideBandForceXmlFixture(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    StringBuilder forceXml = new StringBuilder("<allm><ForceInfo>");
    StringBuilder optionXml = new StringBuilder("<allm><ForceOptionInfo>");
    for (int i = 1; i <= 7; i++) {
      String id = "Force0" + i;
      String next = i < 7 ? "Force0" + (i + 1) : "";
      forceXml
          .append("<item><Id value=\"")
          .append(id)
          .append("\"/><NextForceId value=\"")
          .append(next)
          .append("\"/><UnlockGold value=\"100\"/>")
          .append("<ForceStatuses><item><key value=\"AttackPower\"/><value>"
              + "<MaxValue value=\"100\"/></value></item></ForceStatuses></item>");
      for (String tier : List.of("_LOW", "_MIDDLE", "_HIGH")) {
        optionXml
            .append("<item><Id value=\"")
            .append(id)
            .append(tier)
            .append("\"/><MaxSelectStatusCount value=\"1\"/><StatusInfos>"
                + "<item><StatusId value=\"AttackPower\"/><Probability value=\"1.0\"/>"
                + "<DetailStatusInfos><item><Range value=\"(0,100)\"/>"
                + "<FluctuationProbabilities><item><Value value=\"(5,5)\"/>"
                + "<Probability value=\"1.0\"/></item></FluctuationProbabilities>"
                + "</item></DetailStatusInfos></item></StatusInfos></item>");
      }
    }
    forceXml.append("</ForceInfo></allm>");
    optionXml.append("</ForceOptionInfo></allm>");

    StringBuilder cubeXml =
        new StringBuilder("<allm><PowerOfChaosInfo><MaxCubeCount value=\"5\"/><RandomCubeStatus>");
    for (int slot = 1; slot <= 5; slot++) {
      cubeXml.append("<item><key value=\"").append(slot).append("\"/><value>");
      for (String stat : List.of("CubeAttack_", "CubeCrit_", "CubeSpeed_")) {
        cubeXml
            .append("<item><Id value=\"")
            .append(stat)
            .append(slot)
            .append("\"/><Range><item><key value=\"MIDDLE\"/><value value=\"(1,10000)\"/>"
                + "</item></Range></item>");
      }
      cubeXml.append("</value></item>");
    }
    cubeXml.append("</RandomCubeStatus></PowerOfChaosInfo></allm>");

    Files.writeString(dbDir.resolve("ForceInfo.xml"), forceXml.toString());
    Files.writeString(dbDir.resolve("ForceOptionInfo.xml"), optionXml.toString());
    Files.writeString(dbDir.resolve("PowerOfChaosInfo.xml"), cubeXml.toString());
  }

  private static void testDirectActivateIdempotentAndOutOfRange(Database db, String root)
      throws Exception {
    Phase9ForceCatalog catalog = Phase9ForceCatalog.from(root);
    try (Connection conn = db.open()) {
      catalog.activate(conn, 1L, 0, false);
      CubeRoll initial = readRoll(conn, 1L, 0);
      check(initial != null && !initial.name().isEmpty(), "空槽位首次 activate 应写入词条名称");
      check(initial.value() >= 1.0f && initial.value() <= 10000.0f, "首次词条数值在配置区间内");
      check(scalar(conn, "SELECT COUNT(*) FROM p9_cube_roll WHERE owner=1 AND slot=0") == 1,
          "首次写入仅存在 1 条槽位记录");

      for (int i = 0; i < 5; i++) {
        catalog.activate(conn, 1L, 0, true);
        check(initial.equals(readRoll(conn, 1L, 0)), "锁定重放 activate 词条不得变化");
      }

      boolean rerolled = false;
      for (int i = 0; i < 30; i++) {
        catalog.activate(conn, 1L, 0, false);
        CubeRoll after = readRoll(conn, 1L, 0);
        check(after != null && !after.name().isEmpty(), "未锁定重随词条名称有效");
        check(after.value() >= 1.0f && after.value() <= 10000.0f, "未锁定重随数值在配置区间内");
        check(scalar(conn, "SELECT COUNT(*) FROM p9_cube_roll WHERE owner=1 AND slot=0") == 1,
            "未锁定重随保持单行记录");
        if (!initial.equals(after)) {
          rerolled = true;
        }
      }
      check(rerolled, "未锁定 activate 应允许重新 roll 并更新 p9_cube_roll");

      catalog.activate(conn, 1L, 99, false);
      check(scalar(conn, "SELECT COUNT(*) FROM p9_cube_roll WHERE owner=1 AND slot=99") == 0,
          "未知槽位安全早退不写库");
    }
  }

  private static void testWire0xD652UnlockedReplayIdempotent(Database db, String root)
      throws Exception {
    var game = new Phase9Endgame(db, 1L, root, Clock.systemUTC());
    Phase9ForceActivities.unlock(game, (int) OpcodeHash.hash("Force01"));
    Phase9ForceActivities.unlock(game, (int) OpcodeHash.hash("Force02"));

    long goldBefore = readGold(db, 1L);
    Phase9ResponseData.Cube firstCube = invoke0xD652(game, 1, -1, 0);
    CubeRoll initial = readRoll(db, 1L, 1);
    check(initial != null && firstCube.stat().equals(initial.name()), "首次 0xD652 回包词条与库一致");
    check(Float.compare(firstCube.value(), initial.value()) == 0, "首次 0xD652 回包数值与库一致");
    check(readGold(db, 1L) == goldBefore, "首次 0xD652 不扣减金币");

    for (int i = 0; i < 5; i++) {
      Phase9ResponseData.Cube lockedReplay = invoke0xD652(game, 1, 1, 1);
      check(initial.equals(readRoll(db, 1L, 1)), "0xD652 锁定重放库内词条不变");
      check(lockedReplay.stat().equals(initial.name())
              && Float.compare(lockedReplay.value(), initial.value()) == 0,
          "0xD652 锁定重放回包快照不变");
      check(readGold(db, 1L) == goldBefore, "0xD652 锁定重放 goldDelta 恒为 0");
    }

    boolean wireRerolled = false;
    for (int i = 0; i < 25; i++) {
      Phase9ResponseData.Cube replayed = invoke0xD652(game, 1, -1, 0);
      CubeRoll current = readRoll(db, 1L, 1);
      check(current != null && replayed.stat().equals(current.name())
              && Float.compare(replayed.value(), current.value()) == 0,
          "0xD652 未锁定重随第 " + (i + 1) + " 次回包快照与库一致");
      check(current.value() >= 1.0f && current.value() <= 10000.0f, "0xD652 未锁定重随数值在配置区间内");
      check(readGold(db, 1L) == goldBefore, "0xD652 未锁定重随 goldDelta 恒为 0");
      if (!initial.equals(current)) {
        wireRerolled = true;
      }
    }
    check(wireRerolled, "0xD652 locked=0 应允许重新 roll 并更新词条");
  }

  private static void testConcurrentFirstActivateIdempotent(Database db, String root)
      throws Exception {
    var game = new Phase9Endgame(db, 2L, root, Clock.systemUTC());
    Phase9ForceActivities.unlock(game, (int) OpcodeHash.hash("Force01"));

    int workers = 8;
    CountDownLatch ready = new CountDownLatch(workers);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    List<Future<Phase9ResponseData.Cube>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < workers; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          return invoke0xD652(game, 0, 0, 1);
        }));
      }
      ready.await();
      start.countDown();

      CubeRoll persisted = null;
      for (Future<Phase9ResponseData.Cube> f : futures) {
        Phase9ResponseData.Cube cube = f.get();
        CubeRoll observed = new CubeRoll(cube.stat(), cube.value());
        if (persisted == null) {
          persisted = observed;
        } else {
          check(persisted.equals(observed), "并发锁定首激所有调用方读取到同一份词条快照");
        }
      }
      check(persisted != null && !persisted.name().isEmpty(), "并发锁定首激成功生成有效词条");
      check(persisted.equals(readRoll(db, 2L, 0)), "并发锁定首激落库词条与回读快照完全一致");
      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT COUNT(*) FROM p9_cube_roll WHERE owner=2 AND slot=0") == 1,
            "并发锁定首激仅写入 1 条槽位记录");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testOfflineForceDiscardCli(Database db, String root) throws Exception {
    var game = new Phase9Endgame(db, 2L, root, Clock.systemUTC());
    int f1 = (int) OpcodeHash.hash("Force01");
    int optLow = (int) OpcodeHash.hash("Force01_LOW");
    int optMid = (int) OpcodeHash.hash("Force01_MIDDLE");
    game.change(f1, optLow);
    Phase9Offline.dispatch(game, new String[] {"2", "force-discard", Integer.toString(f1)});
    try (Connection conn = db.open()) {
      check(scalar(conn, "SELECT opt FROM p9_force WHERE owner=2 AND k=" + f1) == 0,
          "force-discard CLI 应清空暂存槽 opt");
      check(scalar(conn, "SELECT COUNT(*) FROM p9_force_stats WHERE owner=2 AND k=" + f1) == 0,
          "force-discard CLI 应清理未应用暂存词条");
    }

    boolean rejectedEmpty = false;
    try {
      Phase9Offline.dispatch(game, new String[] {"2", "force-discard", Integer.toString(f1)});
    } catch (IllegalArgumentException expected) {
      rejectedEmpty = true;
    }
    check(rejectedEmpty, "无暂存词条时 force-discard CLI 应拒绝");

    boolean rejectedMissingArg = false;
    try {
      Phase9Offline.dispatch(game, new String[] {"2", "force-discard"});
    } catch (IllegalArgumentException expected) {
      rejectedMissingArg = true;
    }
    check(rejectedMissingArg, "缺参时 force-discard CLI 应拒绝");

    game.change(f1, optLow);
    game.save(f1);
    game.change(f1, optMid);
    Phase9Offline.dispatch(game, new String[] {"2", "force-discard", Integer.toString(f1)});
    try (Connection conn = db.open()) {
      check(scalar(conn, "SELECT saved FROM p9_force WHERE owner=2 AND k=" + f1) == optLow,
          "force-discard CLI 保留原有已确认词条");
      check(scalar(conn, "SELECT opt FROM p9_force WHERE owner=2 AND k=" + f1) == 0,
          "force-discard CLI 清空新暂存词条");
    }
  }

  private static Phase9ResponseData.Cube invoke0xD652(
      Phase9Endgame game, int cube, int lockedSlot, int locked) throws Exception {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == 0xD652).findFirst().orElseThrow();
    var req = new Phase9Wire.Request(shape, List.of(cube, lockedSlot, locked));
    var expansion = new Phase9Expansion(game);
    int result = expansion.execute(req, null, 0, 0);
    check(result == cube, "0xD652 返回目标槽位索引");
    return expansion.data.cubes.stream()
        .filter(c -> c.index() == cube)
        .findFirst()
        .orElseThrow(() -> new AssertionError("0xD652 回包缺少槽位 " + cube));
  }

  private static CubeRoll readRoll(Database db, long owner, int slot) throws Exception {
    try (Connection conn = db.open()) {
      return readRoll(conn, owner, slot);
    }
  }

  private static CubeRoll readRoll(Connection conn, long owner, int slot) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT name,value FROM p9_cube_roll WHERE owner=? AND slot=?")) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new CubeRoll(rs.getString(1), rs.getFloat(2)) : null;
      }
    }
  }

  private static long readGold(Database db, long charId) throws Exception {
    try (Connection conn = db.open()) {
      return scalar(conn, "SELECT gold FROM game_character WHERE id=" + charId);
    }
  }

  private static long scalar(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }
}
