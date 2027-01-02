/* 【模块职责】无头自包含单测：验证 StageListWaves 击杀目标严格无重复双射比对与构造期边界不变量。
 * 【上游入口与下游输出】直接驱动 StageListWaves 构造器与 matches()/matchesProjection() 双源比对路径。
 * 【线程模型与不变量】纯内存不可变记录夹具，无外部文件、数据库或网络依赖，不修改任何全局状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 StageListWaves 构造不变量或 condition() 字段比对规则时同步补充正反例并重跑本测试。
 */

package org.jfzr.hardening;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageGraph.Condition;
import org.jfzr.world.stage.StageGraph.Key;
import org.jfzr.world.stage.StageGraph.Point;
import org.jfzr.world.stage.StageGraph.Population;
import org.jfzr.world.stage.StageGraph.Trigger;
import org.jfzr.world.stage.StageGraph.Vector;
import org.jfzr.world.stage.StageListGraph;
import org.jfzr.world.stage.StageListWaves;
import org.jfzr.world.stage.WaveDependencies;

public final class L143StageListWavesGuardTest {
  private static final WaveDependencies EMPTY_DEPS =
      new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of());
  private static int checks;

  private L143StageListWavesGuardTest() {}

  public static void main(String[] args) {
    testDuplicateTargetsRejected();
    testUnorderedBijectionMatches();
    testEmptyTargetsMatches();
    testConstructorInvariants();
    testExtraEmptyGroupsPreserved();
    System.out.println("PASS L143StageListWavesGuardTest checks=" + checks);
  }

  private static void testDuplicateTargetsRejected() {
    var key = new Key(0, 0);
    var waves = new StageListWaves(
        Map.of(key, nativeInfo(2, List.of("MobA", "MobA"))),
        List.of(false),
        EMPTY_DEPS);
    var xmlTrigger = xmlTrigger(key, 2, Set.of("MobA", "MobB"));
    check(!waves.matches(xmlTrigger),
        "二进制重复击杀目标 [MobA, MobA] 对照 XML {MobA, MobB} 必须返回 false");

    var xmlSingle = xmlTrigger(key, 2, Set.of("MobA"));
    check(!waves.matches(xmlSingle),
        "二进制重复击杀目标 [MobA, MobA] 对照 XML {MobA} 必须返回 false");
  }

  private static void testUnorderedBijectionMatches() {
    var key = new Key(0, 0);
    var waves = new StageListWaves(
        Map.of(key, nativeInfo(2, List.of("MobB", "MobA"))),
        List.of(false),
        EMPTY_DEPS);
    var xmlTrigger = xmlTrigger(key, 2, Set.of("MobA", "MobB"));
    check(waves.matches(xmlTrigger),
        "合法无序无重复击杀目标 [MobB, MobA] 对照 XML {MobA, MobB} 必须返回 true");
  }

  private static void testEmptyTargetsMatches() {
    var key = new Key(0, 0);
    var waves = new StageListWaves(
        Map.of(key, nativeInfo(0, List.of())),
        List.of(false),
        EMPTY_DEPS);
    var xmlTrigger = xmlTrigger(key, 0, Set.of());
    check(waves.matches(xmlTrigger),
        "双方击杀目标均为空集且阈值为 0 时必须返回 true");
  }

  private static void testConstructorInvariants() {
    var info = nativeInfo(0, List.of());

    expectThrows(IllegalArgumentException.class,
        () -> new StageListWaves(Map.of(new Key(0, 0), info), List.of(), EMPTY_DEPS),
        "key.group() == ignoreSafety.size() (0 vs 0) 必须在构造期抛出 IllegalArgumentException");

    expectThrows(IllegalArgumentException.class,
        () -> new StageListWaves(Map.of(new Key(2, 0), info), List.of(false, true), EMPTY_DEPS),
        "key.group() >= ignoreSafety.size() (2 vs 2) 必须在构造期抛出 IllegalArgumentException");

    expectThrows(IllegalArgumentException.class,
        () -> new StageListWaves(Map.of(new Key(-1, 0), info), List.of(false), EMPTY_DEPS),
        "负数 key.group() 必须在构造期抛出 IllegalArgumentException");

    var nullKeyMap = new LinkedHashMap<Key, StageListGraph.Info>();
    nullKeyMap.put(null, info);
    expectThrows(IllegalArgumentException.class,
        () -> new StageListWaves(nullKeyMap, List.of(false), EMPTY_DEPS),
        "infos 含 null key 必须在构造期抛出 IllegalArgumentException");

    expectThrows(NullPointerException.class,
        () -> new StageListWaves(Map.of(new Key(0, 0), info), List.of(false), null),
        "dependencies == null 必须在构造期抛出 NullPointerException");
  }

  private static void testExtraEmptyGroupsPreserved() {
    var key = new Key(0, 0);
    var waves = new StageListWaves(
        Map.of(key, nativeInfo(0, List.of())),
        List.of(false, true, false),
        EMPTY_DEPS);
    check(waves.ignoreSafety().size() == 3,
        "有空组时应允许 ignoreSafety.size() > maxGroup + 1");
    check(waves.matches(xmlTrigger(key, 0, Set.of())),
        "存在尾部空组时合法触发器仍应匹配成功");

    var emptyInfos = new StageListWaves(Map.of(), List.of(true, false), EMPTY_DEPS);
    check(emptyInfos.infos().isEmpty() && emptyInfos.ignoreSafety().size() == 2,
        "全部组内 entries 为空时仍应保留各组 ignoreSafety 标记");
  }

  private static StageListGraph.Info nativeInfo(int threshold, List<String> targets) {
    var actor = new StageListGraph.Actor(
        "Goblin", "Spawn", "LocA", "Enemy", new Point(1.0, 2.0), new Vector(0.0, 0.0, 1.0));
    var pool = new StageListGraph.Pool(1.0f, List.of(actor));
    String comparison = threshold > 0 ? "MULTIPLE" : "GREATER_EQUAL";
    return new StageListGraph.Info(
        1, 0.0f, -1.0f, "NONE", false, 0, -1.0f, "", threshold, targets,
        comparison, false, "", "", List.of(pool), "", false);
  }

  private static Trigger xmlTrigger(Key key, int killCount, Set<String> killTargets) {
    var pop = new Population(
        0, "Goblin", "Spawn", "Enemy", "LocA", "1,2", "0,0,1",
        new Point(1.0, 2.0), new Vector(0.0, 0.0, 1.0), false);
    var pool = new StageGraph.Pool(1.0, List.of(pop));
    var cond = new Condition(0L, 0L, 0, "", "", "", "", killCount, killTargets, false, false);
    return new Trigger(key, 1, 0L, false, false, false, cond, List.of(pool));
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    checks++;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, Runnable action, String message) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        checks++;
        return;
      }
      throw new AssertionError(
          message + " (expected " + expected.getSimpleName() + ", got " + thrown + ")", thrown);
    }
    throw new AssertionError(message + " (expected " + expected.getSimpleName() + ", got none)");
  }
}
