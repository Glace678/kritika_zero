// 【职责】验证 L075_StrictBooleanPropertyGuard 严格布尔属性解析胶囊的全部正反例与边界条件。
// 【上下游】直接测试 org.jfzr.redteam.guards.L075_StrictBooleanPropertyGuard.parseStrictBoolean 与 getStrictBoolean。
// 【线程/不变量】单进程独立执行，零外部网络与数据库依赖；所有系统属性变更均在 finally 中无损恢复。
// 【验证入口】javac --release 21 编译后运行 org.jfzr.redteam.fuzz.L075_StrictBooleanPropertyGuardTest。
package org.jfzr.redteam.fuzz;

import org.jfzr.redteam.guards.L075_StrictBooleanPropertyGuard;

public final class L075_StrictBooleanPropertyGuardTest {
  private static final String PROP_SECURE_COOKIE = "jfzr.p9.adminSecureCookie";
  private static final String PROP_ADMIN_WRITE = "jfzr.p9.adminWrite";
  private static final String PROP_INTEGRITY_FAIL_FAST = "jfzr.p9.integrityFailFast";
  private static int assertions;

  private L075_StrictBooleanPropertyGuardTest() {}

  public static void main(String[] args) {
    testUnsetAndBlankDefaultsToFalse();
    testValidTrueAndFalseValues();
    testInvalidValuesFailClosed();
    testInvalidPropertyNameRejected();
    testSystemPropertyIntegration();
    System.out.println("L075_StrictBooleanPropertyGuardTest PASS: assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void expectIllegalArgument(String propName, String rawValue, String label) {
    try {
      L075_StrictBooleanPropertyGuard.parseStrictBoolean(propName, rawValue);
    } catch (IllegalArgumentException expected) {
      String msg = expected.getMessage();
      check(msg != null && !msg.isBlank(), label + " 异常消息不能为空");
      if (propName != null && !propName.isBlank()) {
        check(msg.contains(propName.strip()), label + " 异常消息应包含属性名: " + msg);
      }
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException 但未抛出: " + label);
  }

  private static void testUnsetAndBlankDefaultsToFalse() {
    String[] blankValues = {null, "", " ", "   ", "\t", "\r\n", " \t\n "};
    for (String value : blankValues) {
      check(
          !L075_StrictBooleanPropertyGuard.parseStrictBoolean(PROP_SECURE_COOKIE, value),
          "未设置或空白值应默认返回 false: " + String.valueOf(value));
    }
  }

  private static void testValidTrueAndFalseValues() {
    String[] trueValues = {"true", "TRUE", "True", "tRuE", " true ", "true ", " true", "\tTRUE\n"};
    for (String value : trueValues) {
      check(
          L075_StrictBooleanPropertyGuard.parseStrictBoolean(PROP_SECURE_COOKIE, value),
          "合法真值修剪并忽略大小写后应返回 true: '" + value + "'");
    }

    String[] falseValues = {
      "false", "FALSE", "False", "fAlSe", " false ", "false ", " false", "\tFALSE\n"
    };
    for (String value : falseValues) {
      check(
          !L075_StrictBooleanPropertyGuard.parseStrictBoolean(PROP_ADMIN_WRITE, value),
          "合法假值修剪并忽略大小写后应返回 false: '" + value + "'");
    }
  }

  private static void testInvalidValuesFailClosed() {
    String[] invalidValues = {
      "1",
      "0",
      "yes",
      "YES",
      "no",
      "on",
      "ON",
      "off",
      "ture",
      "flase",
      "y",
      "n",
      "true1",
      "true false",
      "1 ",
      " yes ",
      "true\r\nX-Injected: 1"
    };
    for (String value : invalidValues) {
      expectIllegalArgument(PROP_SECURE_COOKIE, value, "非法布尔值 '" + value + "'");
    }

    try {
      L075_StrictBooleanPropertyGuard.parseStrictBoolean(PROP_SECURE_COOKIE, "bad\r\nval");
      throw new AssertionError("含控制字符的非法值应抛出 IllegalArgumentException");
    } catch (IllegalArgumentException expected) {
      String msg = expected.getMessage();
      check(
          msg != null && !msg.contains("\r") && !msg.contains("\n"),
          "异常诊断消息不得包含未转义的 CR/LF 控制字符");
    }
  }

  private static void testInvalidPropertyNameRejected() {
    expectIllegalArgument(null, "true", "null 属性名");
    expectIllegalArgument("", "true", "空串属性名");
    expectIllegalArgument("   ", "false", "空白属性名");

    boolean rejectedGet = false;
    try {
      L075_StrictBooleanPropertyGuard.getStrictBoolean("   ");
    } catch (IllegalArgumentException expected) {
      rejectedGet = true;
    }
    check(rejectedGet, "getStrictBoolean 应拒绝空白属性名");
  }

  private static void testSystemPropertyIntegration() {
    String prevSecure = System.getProperty(PROP_SECURE_COOKIE);
    String prevIntegrity = System.getProperty(PROP_INTEGRITY_FAIL_FAST);
    try {
      System.clearProperty(PROP_SECURE_COOKIE);
      check(
          !L075_StrictBooleanPropertyGuard.getStrictBoolean(PROP_SECURE_COOKIE),
          "未设置系统属性时 getStrictBoolean 应返回 false");

      System.setProperty(PROP_SECURE_COOKIE, " true ");
      check(
          L075_StrictBooleanPropertyGuard.getStrictBoolean(PROP_SECURE_COOKIE),
          "系统属性为 ' true ' 时 getStrictBoolean 应返回 true（不再静默降级为 false）");

      System.setProperty(PROP_SECURE_COOKIE, "FALSE");
      check(
          !L075_StrictBooleanPropertyGuard.getStrictBoolean(PROP_SECURE_COOKIE),
          "系统属性为 'FALSE' 时 getStrictBoolean 应返回 false");

      for (String bad : new String[] {"1", "yes", "on", "ture"}) {
        System.setProperty(PROP_INTEGRITY_FAIL_FAST, bad);
        boolean threw = false;
        try {
          L075_StrictBooleanPropertyGuard.getStrictBoolean(PROP_INTEGRITY_FAIL_FAST);
        } catch (IllegalArgumentException expected) {
          threw = expected.getMessage() != null && expected.getMessage().contains(PROP_INTEGRITY_FAIL_FAST);
        }
        check(threw, "系统属性为非法值 '" + bad + "' 时 getStrictBoolean 应 fail-closed 报错");
      }
    } finally {
      restoreProperty(PROP_SECURE_COOKIE, prevSecure);
      restoreProperty(PROP_INTEGRITY_FAIL_FAST, prevIntegrity);
    }
  }

  private static void restoreProperty(String key, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previousValue);
    }
  }
}
