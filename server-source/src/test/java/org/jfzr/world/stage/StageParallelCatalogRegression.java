/* 【模块职责】验证自有静态目录并行读取失败时的原有错误优先级与线程收尾。
 * 【上下游】UniversalStageCatalog 的新隔离 XML 目录及故意缺失的静态 StageList。
 * 【不变量】坏 XML 仍先被报告，未完成目录不发布，失败后无 native loader 留活。
 * 【修改指南】正常全量真实图另由 StageCatalogColdWitness 验证；不要使用真实玩家库。
 */
package org.jfzr.world.stage;

import java.nio.file.Files;
import java.nio.file.Path;

public final class StageParallelCatalogRegression {
  private static void rejects(Path root, Path binary) {
    try {
      UniversalStageCatalog.load(root, binary);
      throw new AssertionError("bad static stage unexpectedly accepted");
    } catch (IllegalStateException expected) {
      String message = expected.getCause().getMessage();
      if (!message.contains("Invalid stage document bad.xml")) {
        throw new AssertionError("XML failure lost precedence: " + message, expected);
      }
    }
    long alive = Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.isAlive() && thread.getName().startsWith("stage-native-reference-loader"))
        .count();
    if (alive != 0) {
      throw new AssertionError("native stage reader still alive after rejected catalog");
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createDirectory(Path.of(args[0]));
    Path stage = Files.createDirectories(root.resolve("Common/Database/Stage"));
    Files.writeString(stage.resolve("bad.xml"), "<allm><Stage><item>");
    rejects(root, null);
    rejects(root, root.resolve("missing.sqlite"));
    System.out.println("PASS invalid XML precedence, no partial catalog or live native reader");
  }
}
