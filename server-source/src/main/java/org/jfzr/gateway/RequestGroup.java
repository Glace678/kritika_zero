// 【模块职责】声明可同时供主分派表和旧入口调用的请求组。
// 【上游入口与下游输出】特性、邮件和商城注册处理器 → 主游戏表或兼容请求入口。
// 【线程模型与不变量】只在类初始化构建；处理器不能捕获具体会话或把未知协议当成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改业务所属后同时执行兼容套件与全空间互斥验证。
package org.jfzr.gateway;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class RequestGroup {
  private RequestGroup() {}

  @FunctionalInterface
  public interface Request {
    boolean handle(GameContext context, Session session, Packet packet);
  }

  @FunctionalInterface
  public interface Registrar {
    void bind(String domain, UnifiedOpcodeDispatcher.Scope scope, Request action, int... codes);
  }

  public static final class Compatibility implements Registrar {
    private final Request[] standard = new Request[1 << 16];
    private final Request[] solo = new Request[1 << 16];

    @Override
    public void bind(String domain, UnifiedOpcodeDispatcher.Scope scope, Request action, int... codes) {
      if (scope != UnifiedOpcodeDispatcher.Scope.ALL && scope != UnifiedOpcodeDispatcher.Scope.SOLO) {
        throw new IllegalArgumentException("unexpected group scope");
      }
      for (int code : codes) {
        if (solo[code] != null) {
          throw new IllegalStateException("duplicate request: " + code);
        }
        solo[code] = action;
        if (scope == UnifiedOpcodeDispatcher.Scope.ALL) {
          standard[code] = action;
        }
      }
    }

    public boolean run(GameContext context, Session session, Packet packet) {
      int op = packet.opcode();
      if (op < 0 || op >= solo.length) {
        return false;
      }
      var request = standard[op];
      if (request == null && solo[op] != null && context.database().solo().enabled()) {
        request = solo[op];
      }
      return request != null && request.handle(context, session, packet);
    }
  }
}
