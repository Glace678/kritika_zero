/*
 * 【模块职责】复现切换资源根时卡组目录是否跟随当前服务器配置。
 * 【上游入口与下游输出】两套合成表进入既有 configured()，输出可重放的对照结果。
 * 【线程模型与不变量】单测试 JVM，属性只影响本进程，禁止访问玩家状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不要用原件覆盖合成目录，也不要削弱合法根或字段校验。
 */
package org.jfzr.pvp.arena.autobattle;

import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class AutoBattleResourceRootRegression {
  private AutoBattleResourceRootRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("auto-root-");
    try {
      run(work);
    } finally {
      try (var paths = Files.walk(work)) {
        for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.delete(path);
        }
      }
    }
  }

  private static void run(Path work) throws Exception {
    var a = create(work.resolve("alpha"), "Alpha");
    var b = create(work.resolve("beta"), "Beta");
    var invalid = work.resolve("missing");
    check(a, "Alpha");
    check(b, "Beta");
    System.setProperty("jfzr.resourceRoot", invalid.toString());
    try {
      AutoBattleRules.configured();
      throw new AssertionError("Missing root accepted");
    } catch (BusinessRejectionException expected) {
      System.out.println("missing_rejected=true");
    }
    check(a, "Alpha");
    concurrent(a, b);
    System.out.println("pid=" + ProcessHandle.current().pid() + " roots=4 samples=256 passed=true");
  }

  private static void concurrent(Path a, Path b) throws Exception {
    var step = new java.util.concurrent.Phaser(3);
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(3)) {
      var writer = pool.submit(() -> {
        for (int i = 0; i < 128; i++) {
          System.setProperty("jfzr.resourceRoot", (i % 2 == 0 ? a : b).toString());
          step.arriveAndAwaitAdvance();
          step.arriveAndAwaitAdvance();
        }
      });
      var left = pool.submit(() -> observe(step));
      var right = pool.submit(() -> observe(step));
      writer.get();
      left.get();
      right.get();
    }
  }

  private static void observe(java.util.concurrent.Phaser step) {
    try {
      for (int i = 0; i < 128; i++) {
        step.arriveAndAwaitAdvance();
        var rules = AutoBattleRules.configured();
        String card = i % 2 == 0 ? "Alpha" : "Beta";
        if (!rules.cards().containsKey(card) || !rules.stages().contains("Stage_" + card)) {
          throw new AssertionError("Mixed snapshot in concurrent lookup");
        }
        step.arriveAndAwaitAdvance();
      }
    } catch (RuntimeException | Error failure) {
      step.forceTermination();
      throw failure;
    }
  }

  private static void check(Path root, String name) {
    System.setProperty("jfzr.resourceRoot", root.toString());
    var rules = AutoBattleRules.configured();
    if (!rules.cards().containsKey(name) || !rules.stages().contains("Stage_" + name)) {
      throw new AssertionError("Cache did not follow synthetic root " + name);
    }
  }

  private static Path create(Path root, String id) throws Exception {
    Path folder = root.resolve("Common/Database");
    Files.createDirectories(folder);
    String xml = """
        <allm><AutoBattleInfo>
          <Cards><item><key value='%s'/><value><NpcId value='SyntheticNpc'/>
          <AttackType value='MELEE'/><BattleCost value='2'/></value></item></Cards>
          <Stages><item><key value='Stage_%s'/><value><RedTeam/><BlueTeam/></value></item></Stages>
          <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item></MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Dummy'/>
        </AutoBattleInfo></allm>
        """.formatted(id, id);
    Files.writeString(folder.resolve("AutoBattleInfo.xml"), xml);
    return root;
  }
}
