// 【职责】逐项显示原审计指名的 18 号业务请求在真实分派器中的所有者。
// 【入口】编入测试类目录后运行本类，不连接线上账号或启动游戏。
// 【边界】生产路由可达不等于奖励、邮件、任务或 UI 行为已经端到端验证。
// 【复核】打印独立功能、通用二进制路由、以及未注册项；不得把后三者混称实装。
package org.jfzr.handler;

import java.util.Locale;

public final class Phase19PlayerRoutesProof {
  private static final int[] OPS = {
      0x0641, 0x746B, 0xFF4C, 0xD3DA, 0xA135, 0x2F1A, 0x78A0, 0x9CCC, 0x3096,
      0x28F6, 0xD84B, 0xFF24, 0xADD9, 0xCEA8, 0x1803, 0x2427, 0xA6B6, 0x7C2A
  };

  public static void main(String[] args) {
    var routes = GameHandler.buildRoutes();
    for (int code : OPS) {
      var target = routes.resolve(code, true, false);
      String name = target == null ? "absent" : target.name();
      System.out.printf(Locale.ROOT, "%04X\t%s%n", code, name);
    }
  }
}
