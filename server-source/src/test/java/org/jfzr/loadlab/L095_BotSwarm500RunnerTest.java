// 【模块职责】提供零冲突独占的 500 机器人主城 AOI 压测启动入口，在本地回环压测前自动放宽建连限流与预认证超时并在退出后还原。
// 【上游入口与下游输出】由研发或 CI 通过 main(args) 调用，记录生效的限流/预认证系统属性后委托 BotSwarm500TownAoiLoadTest.main(args) 执行实弹压测。
// 【线程模型与不变量】仅在单线程入口以 try/finally 维护 JVM 系统属性；若调用方已显式传入 -D 覆盖则优先尊重外部值，finally 必还原原值防污染同 JVM 后续测试。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽 ConnectionRateLimiter 生产默认值；修改本入口后须验证 500 机器人零限流握手并单独回归 ConnectionRateLimiterRegression。
package org.jfzr.loadlab;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L095_BotSwarm500RunnerTest {
  private static final Logger log = LoggerFactory.getLogger(L095_BotSwarm500RunnerTest.class);

  static final String PROP_MAX_CONNECTS_PER_SEC_PER_IP = "jfzr.net.maxConnectsPerSecPerIp";
  static final String PROP_MAX_CONNECT_BURST_PER_IP = "jfzr.net.maxConnectBurstPerIp";
  static final String PROP_PRE_AUTH_DEADLINE_SEC = "jfzr.net.preAuthDeadlineSec";

  static final String DEFAULT_LOADTEST_CPS_PER_IP = "10000";
  static final String DEFAULT_LOADTEST_BURST_PER_IP = "2000";
  static final String DEFAULT_LOADTEST_PRE_AUTH_DEADLINE_SEC = "30";

  private static final String[][] LOADTEST_DEFAULTS = {
    {PROP_MAX_CONNECTS_PER_SEC_PER_IP, DEFAULT_LOADTEST_CPS_PER_IP},
    {PROP_MAX_CONNECT_BURST_PER_IP, DEFAULT_LOADTEST_BURST_PER_IP},
    {PROP_PRE_AUTH_DEADLINE_SEC, DEFAULT_LOADTEST_PRE_AUTH_DEADLINE_SEC},
  };

  @FunctionalInterface
  interface CheckedAction {
    void run() throws Exception;
  }

  private L095_BotSwarm500RunnerTest() {}

  public static void main(String[] args) throws Exception {
    if (args != null && args.length == 1 && "--self-test".equals(args[0])) {
      runPropertyLifecycleSelfTest();
      return;
    }
    runWithLoadtestProperties(() -> BotSwarm500TownAoiLoadTest.main(args));
  }

  static void runWithLoadtestProperties(CheckedAction action) throws Exception {
    Map<String, String> previousValues = applyLoadtestDefaultsIfUnset();
    try {
      logEffectiveProperties(previousValues);
      action.run();
    } finally {
      restoreProperties(previousValues);
    }
  }

  private static Map<String, String> applyLoadtestDefaultsIfUnset() {
    Map<String, String> previousValues = new LinkedHashMap<>();
    for (String[] entry : LOADTEST_DEFAULTS) {
      String key = entry[0];
      String defaultValue = entry[1];
      String previous = System.getProperty(key);
      previousValues.put(key, previous);
      if (previous == null) {
        System.setProperty(key, defaultValue);
      }
    }
    return previousValues;
  }

  private static void logEffectiveProperties(Map<String, String> previousValues) {
    StringBuilder summary = new StringBuilder("[L095-RUNNER] Effective loopback rate-limit/pre-auth properties:");
    for (String[] entry : LOADTEST_DEFAULTS) {
      String key = entry[0];
      String effective = System.getProperty(key);
      String source = previousValues.get(key) == null ? "runner-default" : "caller-override";
      summary.append(String.format(Locale.ROOT, " %s=%s(%s)", key, effective, source));
    }
    String line = summary.toString();
    log.info(line);
    System.out.println(line);
  }

  private static void restoreProperties(Map<String, String> previousValues) {
    for (Map.Entry<String, String> entry : previousValues.entrySet()) {
      String key = entry.getKey();
      String previous = entry.getValue();
      if (previous == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, previous);
      }
    }
  }

  private static void runPropertyLifecycleSelfTest() throws Exception {
    Map<String, String> initialSnapshot = snapshotCurrentProperties();
    try {
      clearAllManagedProperties();
      runWithLoadtestProperties(L095_BotSwarm500RunnerTest::assertDefaultPropertiesActive);
      assertAllManagedPropertiesCleared();

      System.setProperty(PROP_MAX_CONNECTS_PER_SEC_PER_IP, "16");
      runWithLoadtestProperties(
          () -> {
            require(
                "16".equals(System.getProperty(PROP_MAX_CONNECTS_PER_SEC_PER_IP)),
                "caller override for maxConnectsPerSecPerIp was overwritten");
            require(
                DEFAULT_LOADTEST_BURST_PER_IP.equals(System.getProperty(PROP_MAX_CONNECT_BURST_PER_IP)),
                "unset burst property did not receive runner default");
            require(
                DEFAULT_LOADTEST_PRE_AUTH_DEADLINE_SEC.equals(System.getProperty(PROP_PRE_AUTH_DEADLINE_SEC)),
                "unset preAuthDeadlineSec did not receive runner default");
          });
      require(
          "16".equals(System.getProperty(PROP_MAX_CONNECTS_PER_SEC_PER_IP)),
          "caller override was not preserved after finally");
      require(
          System.getProperty(PROP_MAX_CONNECT_BURST_PER_IP) == null,
          "unset burst property was not cleared after finally");
      require(
          System.getProperty(PROP_PRE_AUTH_DEADLINE_SEC) == null,
          "unset preAuthDeadlineSec was not cleared after finally");

      verifyRestoreOnException();
    } finally {
      restoreProperties(initialSnapshot);
    }
    System.out.println("ALL PASS: L095_BotSwarm500RunnerTest --self-test");
  }

  private static void verifyRestoreOnException() {
    clearAllManagedProperties();
    boolean threw = false;
    try {
      runWithLoadtestProperties(
          () -> {
            assertDefaultPropertiesActive();
            throw new AssertionError("simulated loadtest failure");
          });
    } catch (AssertionError expected) {
      threw = "simulated loadtest failure".equals(expected.getMessage());
    } catch (Exception unexpected) {
      throw new AssertionError("unexpected checked exception: " + unexpected, unexpected);
    }
    require(threw, "expected simulated AssertionError to propagate");
    assertAllManagedPropertiesCleared();
  }

  private static Map<String, String> snapshotCurrentProperties() {
    Map<String, String> snapshot = new LinkedHashMap<>();
    for (String[] entry : LOADTEST_DEFAULTS) {
      snapshot.put(entry[0], System.getProperty(entry[0]));
    }
    return snapshot;
  }

  private static void clearAllManagedProperties() {
    for (String[] entry : LOADTEST_DEFAULTS) {
      System.clearProperty(entry[0]);
    }
  }

  private static void assertDefaultPropertiesActive() {
    for (String[] entry : LOADTEST_DEFAULTS) {
      String actual = System.getProperty(entry[0]);
      require(entry[1].equals(actual), "expected " + entry[0] + "=" + entry[1] + ", got " + actual);
    }
  }

  private static void assertAllManagedPropertiesCleared() {
    for (String[] entry : LOADTEST_DEFAULTS) {
      String actual = System.getProperty(entry[0]);
      require(actual == null, "expected " + entry[0] + " cleared after finally, got " + actual);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
