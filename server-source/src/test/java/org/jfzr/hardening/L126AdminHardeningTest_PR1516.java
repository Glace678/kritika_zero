// 【模块职责】验证 AdminAuth 按 IP+账号 隔离登录退避并保障构造器空安全擦除。
// 【上游入口与下游输出】由独立红队回归测试入口执行，反射调用 org.jfzr.admin.AdminAuth。
// 【线程模型与不变量】单线程顺序执行，不触碰生产数据库、网络端口或全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 AdminAuth 退避或构造器清理后需运行本用例。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

public final class L126AdminHardeningTest_PR1516 {
  private static final String ADMIN_SECRET = "Admin-Secret-Password-2026!";
  private static final String VIEWER_SECRET = "Viewer-Secret-Password-2026!";
  private static final String WRONG_SECRET = "Wrong-Secret-Password-2026!";
  private static final String CLIENT_IP = "127.0.0.1";

  private L126AdminHardeningTest_PR1516() {}

  public static void main(String[] args) throws Exception {
    verifyCrossAccountThrottleIsolation();
    verifyNullSecretValueThrowsIllegalArgument();
    verifyUnknownUserThrottleIsolatedFromValidUser();
    System.out.println("L126_ADMIN_HARDENING_PASS");
  }

  private static void verifyCrossAccountThrottleIsolation() throws Exception {
    Object auth = newAdminAuth(Map.of(
        "admin", ADMIN_SECRET.toCharArray(),
        "viewer", VIEWER_SECRET.toCharArray()));

    // 第 1 次 admin 失败 -> 401，触发 500ms 退避（n=1）
    int firstStatus = loginExpectDenied(auth, CLIENT_IP, "admin", WRONG_SECRET);
    assertEquals(401, firstStatus, "admin 首次错误密码应返回 401");

    Thread.sleep(550L);

    // 第 2 次 admin 失败 -> 401，触发 1000ms 退避（n=2）
    int secondStatus = loginExpectDenied(auth, CLIENT_IP, "admin", WRONG_SECRET);
    assertEquals(401, secondStatus, "admin 二次错误密码应返回 401");

    // 同 IP 下 viewer 成功登录不应清零 admin 的退避窗口
    Object viewerIssued = invokeLogin(auth, CLIENT_IP, "viewer", VIEWER_SECRET);
    if (viewerIssued == null) {
      throw new AssertionError("viewer 合法凭据登录应成功");
    }

    int retryStatus = loginExpectDenied(auth, CLIENT_IP, "admin", ADMIN_SECRET);
    assertEquals(429, retryStatus, "viewer 登录后退避窗口内重试 admin 仍应被 429 拦截");

    // 等待 1000ms 退避窗口过期后，admin 使用正确密码应可正常登录
    Thread.sleep(1050L);
    Object adminIssued = invokeLogin(auth, CLIENT_IP, "admin", ADMIN_SECRET);
    if (adminIssued == null) {
      throw new AssertionError("退避窗口过期后 admin 合法凭据登录应成功");
    }
  }

  private static void verifyNullSecretValueThrowsIllegalArgument() throws Exception {
    char[] nonNullSecret = VIEWER_SECRET.toCharArray();
    Map<String, char[]> secrets = new HashMap<>();
    secrets.put("viewer", nonNullSecret);
    secrets.put("admin", null);

    Throwable caught = null;
    try {
      newAdminAuth(secrets);
    } catch (InvocationTargetException ex) {
      caught = ex.getCause();
    }

    if (!(caught instanceof IllegalArgumentException)) {
      throw new AssertionError(
          "含 null 值的 secrets 应抛出 IllegalArgumentException，实际为: " + caught);
    }
    for (char c : nonNullSecret) {
      if (c != '\0') {
        throw new AssertionError("构造器 finally 仍应擦除其余非空密码数组");
      }
    }
  }

  private static void verifyUnknownUserThrottleIsolatedFromValidUser() throws Exception {
    Object auth = newAdminAuth(Map.of("viewer", VIEWER_SECRET.toCharArray()));

    int unknownFirst = loginExpectDenied(auth, CLIENT_IP, "ghost_user", WRONG_SECRET);
    assertEquals(401, unknownFirst, "未知账号首次失败应返回 401");

    int unknownSecond = loginExpectDenied(auth, CLIENT_IP, "ghost_user", WRONG_SECRET);
    assertEquals(429, unknownSecond, "未知账号退避窗口内重试应返回 429");

    Object viewerIssued = invokeLogin(auth, CLIENT_IP, "viewer", VIEWER_SECRET);
    if (viewerIssued == null) {
      throw new AssertionError("未知账号退避不应阻塞同 IP 合法 viewer 登录");
    }
  }

  private static Object newAdminAuth(Map<String, char[]> secrets) throws Exception {
    Class<?> authClass = Class.forName("org.jfzr.admin.AdminAuth");
    Constructor<?> ctor = authClass.getDeclaredConstructor(Map.class);
    ctor.setAccessible(true);
    return ctor.newInstance(secrets);
  }

  private static Object invokeLogin(Object auth, String ip, String user, String password)
      throws Exception {
    Method login =
        auth.getClass().getDeclaredMethod("login", String.class, String.class, char[].class);
    login.setAccessible(true);
    return login.invoke(auth, ip, user, password.toCharArray());
  }

  private static int loginExpectDenied(Object auth, String ip, String user, String password)
      throws Exception {
    try {
      invokeLogin(auth, ip, user, password);
      throw new AssertionError("预期抛出 AdminAuth.Denied，但登录成功: user=" + user);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause == null || !"org.jfzr.admin.AdminAuth$Denied".equals(cause.getClass().getName())) {
        throw new AssertionError("预期 AdminAuth.Denied，实际异常: " + cause, cause);
      }
      Field statusField = cause.getClass().getDeclaredField("status");
      statusField.setAccessible(true);
      return statusField.getInt(cause);
    }
  }

  private static void assertEquals(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
