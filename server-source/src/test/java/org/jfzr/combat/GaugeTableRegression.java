/*
 * 【模块职责】验证同一数据库下三张小表的逐字节复用、换根和损坏拒绝，不碰真实运行时。
 * 【上游入口与下游输出】由隔离回归启动，借实际 SQLite 空库作作用域，断言重载后的级别与图标分类。
 * 【线程模型与不变量】每轮单独目录；并行任务使用不同根和同一库，旧房必须保留原有不可变视图。
 * 【安全修改指南（供人类与轻量 AI 阅读）】同长度同修改时间的替换仍须可见，不得让旧缓存掩盖坏表。
 */
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.jfzr.data.Database;

public final class GaugeTableRegression {
  private static final String LEVEL = "NpcGaugeUnitValueByLevelInfo.xml";
  private static final String ARMOR = "ArmorGaugeInfo.xml";
  private static final String GAUGE = "ToughnessGaugeInfo.xml";

  private static void check(boolean okay, String detail) {
    if (!okay) {
      throw new AssertionError(detail);
    }
  }

  private static String levels(int amount) {
    return "<list><item><key value=\"1\"/><value value=\"" + amount + "\"/></item></list>";
  }

  private static Path fixture(Path root, int amount) throws Exception {
    var directory = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(directory.resolve(LEVEL), levels(amount));
    Files.writeString(directory.resolve(ARMOR), "<a><Id value=\"A\"/></a>");
    Files.writeString(directory.resolve(GAUGE), "<a><ToughnessGaugeInfo/></a>");
    return root;
  }

  private static void invalid(Path root, Database owner, String filename) throws Exception {
    var path = root.resolve("Common/Database").resolve(filename);
    var before = Files.readAllBytes(path);
    try {
      Files.writeString(path, "<broken>");
      new ToughnessCatalog(owner, root);
      throw new AssertionError("invalid table hidden by cache: " + filename);
    } catch (IllegalStateException failure) {
      check(failure.getCause() != null, "missing parse failure");
    } finally {
      Files.write(path, before);
    }
    check(new ToughnessCatalog(owner, root).unit(1) == 320, "valid table not restored");
  }

  private static void replace(Path root, Database owner) throws Exception {
    var old = new ToughnessCatalog(owner, root);
    var home = root.resolve("Common/Database");
    var file = home.resolve(LEVEL);
    var stamp = Files.getLastModifiedTime(file);
    long size = Files.size(file);
    Files.writeString(file, levels(320));
    Files.setLastModifiedTime(file, stamp);
    check(size == Files.size(file) && stamp.equals(Files.getLastModifiedTime(file)), "fixture not equivalent");
    check(new ToughnessCatalog(owner, root).unit(1) == 320, "changed value hidden by timestamp cache");
    Files.writeString(home.resolve(ARMOR), "<a><Id value=\"A\"/><Id value=\"B\"/></a>");
    check(new ToughnessCatalog(owner, root).armorCount() == 2, "armor edit hidden");
    Files.writeString(home.resolve(GAUGE), """
        <doc><ToughnessGaugeInfo><item><Id value="G"/><ArmorIcons>
          <item><MaxToughnessGaugeValue value="9"/></item>
        </ArmorIcons></item></ToughnessGaugeInfo></doc>
        """);
    var current = new ToughnessCatalog(owner, root);
    check(current.gaugeCount() == 1 && current.armorCount() == 2, "gauge edit hidden");
    check(old.gaugeCount() == 0 && old.armorCount() == 1 && old.unit(1) == 110, "cross-generation change");
  }

  private static void alternate(Database db, Path left, Path right) throws Exception {
    var work = new ArrayList<Callable<Boolean>>();
    for (int i = 0; i < 64; ++i) {
      boolean original = i % 2 == 0;
      Path root = original ? left : right;
      int value = original ? 320 : 850;
      work.add(() -> new ToughnessCatalog(db, root).unit(1) == value);
    }
    try (var pool = Executors.newFixedThreadPool(4)) {
      for (var test : pool.invokeAll(work)) {
        check(test.get(), "resource root leaked");
      }
    }
  }

  public static void main(String[] args) throws Exception {
    var top = Files.createTempDirectory("gauge-table-proof-");
    var left = fixture(top.resolve("left"), 110);
    var right = fixture(top.resolve("right"), 850);
    try (var db = new Database(top.resolve("empty.db").toString())) {
      replace(left, db);
      for (String file : new String[] {LEVEL, ARMOR, GAUGE}) {
        invalid(left, db, file);
      }
      alternate(db, left, right);
      check(db.openLeaseCounts()[0] == 0, "database lease remains");
    }
    System.out.println("GAUGE_TABLES replacements=3 malformed=3 parallel=64");
  }
}
