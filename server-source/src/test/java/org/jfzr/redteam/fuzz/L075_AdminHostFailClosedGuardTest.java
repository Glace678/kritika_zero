// 【职责】复现并验证 L075_AdminHostFailClosedGuard 的全部 fail-closed 解析契约与边界条件。
// 【上下游】直接测试 org.jfzr.redteam.guards.L075_AdminHostFailClosedGuard 与 AdminSupport::isValidHost 校验组合。
// 【线程/不变量】单进程独立执行，零外部网络、数据库与系统属性副作用；覆盖回归用例中全部 5 个非法主机名。
// 【验证入口】javac 编译后直接运行 java org.jfzr.redteam.fuzz.L075_AdminHostFailClosedGuardTest，退出码 0 即通过。
package org.jfzr.redteam.fuzz;

import java.util.List;
import org.jfzr.admin.AdminSupport;
import org.jfzr.redteam.guards.L075_AdminHostFailClosedGuard;

public final class L075_AdminHostFailClosedGuardTest {
  private static final List<String> REGRESSION_BAD_HOSTS =
      List.of("*.example.com", "a/b", "a@b", "999.0.0.1", "0.0.0.0");

  private static int assertions;

  private L075_AdminHostFailClosedGuardTest() {}

  public static void main(String[] args) {
    testInvalidHostsRejectedAcrossBinds();
    testWildcardBindRequiresNonBlankHost();
    testNonWildcardBindAllowsUnsetOrBlankHost();
    testValidHostsNormalizedAndReturned();
    testNullValidatorRejected();
    System.out.println("L075_AdminHostFailClosedGuardTest PASS: assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void expectIllegalArgument(String bind, String rawHost, String expectedMessage) {
    try {
      String actual =
          L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
              bind, rawHost, AdminSupport::isValidHost);
      throw new AssertionError(
          "预期抛出 IllegalArgumentException("
              + expectedMessage
              + ")，但返回了: "
              + actual
              + " (bind="
              + bind
              + ", rawHost="
              + rawHost
              + ")");
    } catch (IllegalArgumentException ex) {
      check(
          expectedMessage.equals(ex.getMessage()),
          "bind="
              + bind
              + ", rawHost="
              + rawHost
              + " 预期错误码 "
              + expectedMessage
              + "，实际为 "
              + ex.getMessage());
    }
  }

  private static void testInvalidHostsRejectedAcrossBinds() {
    for (String badHost : REGRESSION_BAD_HOSTS) {
      expectIllegalArgument("127.0.0.1", badHost, "admin_host");
      expectIllegalArgument("0.0.0.0", badHost, "admin_host");
      expectIllegalArgument("127.0.0.1", "  " + badHost + "  ", "admin_host");
      expectIllegalArgument("192.168.1.10", badHost, "admin_host");
    }
  }

  private static void testWildcardBindRequiresNonBlankHost() {
    expectIllegalArgument("0.0.0.0", null, "admin_host_required");
    expectIllegalArgument("0.0.0.0", "", "admin_host_required");
    expectIllegalArgument("0.0.0.0", "   ", "admin_host_required");
    expectIllegalArgument("0.0.0.0", "\t\r\n", "admin_host_required");
  }

  private static void testNonWildcardBindAllowsUnsetOrBlankHost() {
    for (String bind : List.of("127.0.0.1", "192.168.1.10")) {
      check(
          L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                  bind, null, AdminSupport::isValidHost)
              == null,
          bind + " 未配置 rawHost 应返回 null");
      check(
          L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                  bind, "", AdminSupport::isValidHost)
              == null,
          bind + " 空串 rawHost 应返回 null");
      check(
          L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                  bind, "   ", AdminSupport::isValidHost)
              == null,
          bind + " 纯空白 rawHost 应返回 null");
    }
    check(
        L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                null, "   ", AdminSupport::isValidHost)
            == null,
        "null bind 且纯空白 rawHost 应返回 null");
  }

  private static void testValidHostsNormalizedAndReturned() {
    check(
        "admin.example.com"
            .equals(
                L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                    "0.0.0.0", "admin.example.com", AdminSupport::isValidHost)),
        "0.0.0.0 绑定传入合法域名应原样返回");
    check(
        "admin.example.com"
            .equals(
                L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                    "0.0.0.0", "  admin.example.com \t", AdminSupport::isValidHost)),
        "0.0.0.0 绑定传入带首尾空白的合法域名应规范化去空白返回");
    check(
        "admin.example.com"
            .equals(
                L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                    "127.0.0.1", "  admin.example.com  ", AdminSupport::isValidHost)),
        "127.0.0.1 绑定传入带首尾空白的合法域名应规范化去空白返回");
    check(
        "127.0.0.1"
            .equals(
                L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                    "127.0.0.1", "127.0.0.1", AdminSupport::isValidHost)),
        "127.0.0.1 绑定传入合法回环 IP 应正常返回");
    check(
        "10.20.30.40"
            .equals(
                L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed(
                    "0.0.0.0", "10.20.30.40", AdminSupport::isValidHost)),
        "0.0.0.0 绑定传入合法非零 IPv4 应正常返回");
  }

  private static void testNullValidatorRejected() {
    try {
      L075_AdminHostFailClosedGuard.resolveAdminHostFailClosed("127.0.0.1", "admin.example.com", null);
      throw new AssertionError("预期抛出 NullPointerException");
    } catch (NullPointerException expected) {
      assertions++;
    }
  }
}
