/* 【模块职责】提供选角前二级密码与安全键盘 P12 路由白名单及准入判定胶囊，解除选角前路由死锁同时阻断未选角业务包走私。
 * 【上游入口与下游输出】供 P12WaveRouter.tryHandle、P12WaveRouter.dispatchInternal 与 OpcodeCatalog 单行接线调用；仅读取 Session 状态与操作码常量。
 * 【线程模型与不变量】无状态纯函数、线程安全、零副作用；对 null、已撤销或未绑定账号会话默认拒绝（fail-closed），选角前仅放行 9 个最小白名单操作码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整白名单或准入条件后运行 L054_PreCharSecondPwdRouteTest 及 P12 二级密码/会话安全回归测试。
 */

package org.jfzr.redteam.guards;

import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.session.Session;

/**
 * 选角前二级密码与安全键盘 P12 路由准入零冲突胶囊。
 *
 * <p>用于在次日统一窗口以最小 1 行补丁接入 {@code P12WaveRouter.tryHandle}、{@code
 * P12WaveRouter.dispatchInternal} 与 {@code OpcodeCatalog}。全部入口均为无副作用纯函数。
 */
public final class L054_PreCharSecondPwdRouteGuard {
  public static final int OP_CREATE_SECOND_PWD = P12EventSessionService.OP_CREATE_SECOND_PWD;
  public static final int OP_DELETE_SECOND_PWD_RESET =
      P12EventSessionService.OP_DELETE_SECOND_PWD_RESET;
  public static final int OP_RESET_SECOND_PWD = P12EventSessionService.OP_RESET_SECOND_PWD;
  public static final int OP_CHANGE_SECOND_PWD = P12EventSessionService.OP_CHANGE_SECOND_PWD;
  public static final int OP_AUTH_SECOND_PWD = P12EventSessionService.OP_AUTH_SECOND_PWD;
  public static final int OP_DELETE_SECOND_PWD = P12EventSessionService.OP_DELETE_SECOND_PWD;
  public static final int OP_SWAP_SELECT_SLOT = P12ProgressionMiscService.OP_SWAP_SELECT_SLOT;
  public static final int OP_SORT_SELECT_SLOT = P12ProgressionMiscService.OP_SORT_SELECT_SLOT;
  public static final int OP_CREATE_SECURITY_KB = P12EventSessionService.OP_CREATE_SECURITY_KB;

  private L054_PreCharSecondPwdRouteGuard() {}

  /**
   * 判定操作码是否属于选角前允许进入 P12 路由的最小白名单集合。
   *
   * <p>覆盖 6 个二级密码操作码（{@code 0x22E7}、{@code 0x3B22}、{@code 0x6995}、{@code 0x85BE}、{@code
   * 0x9E2C}、{@code 0xD30B}）、2 个选角槽位操作码（{@code 0x3E07}、{@code 0xE411}）与安全键盘种子操作码（{@code
   * 0x841D}），其余所有操作码一律返回 {@code false}。
   */
  public static boolean isPreCharacterP12Allowed(int opcode) {
    return switch (opcode) {
      case OP_CREATE_SECOND_PWD,
          OP_DELETE_SECOND_PWD_RESET,
          OP_RESET_SECOND_PWD,
          OP_CHANGE_SECOND_PWD,
          OP_AUTH_SECOND_PWD,
          OP_DELETE_SECOND_PWD,
          OP_SWAP_SELECT_SLOT,
          OP_SORT_SELECT_SLOT,
          OP_CREATE_SECURITY_KB -> true;
      default -> false;
    };
  }

  /**
   * 判定会话是否已绑定有效账号且处于未撤销的活跃状态。
   *
   * <p>要求 {@code session != null}、{@code !session.isRevoked()}，且 {@code session.accountId() > 0 ||
   * !session.account().isBlank()}。
   */
  public static boolean hasBoundActiveAccount(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    if (session.accountId() > 0L) {
      return true;
    }
    String account = session.account();
    return account != null && !account.isBlank();
  }

  /**
   * 判定会话与操作码是否允许进入 {@code P12WaveRouter}。
   *
   * <p>规则（fail-closed）：
   * <ul>
   *   <li>会话为 {@code null}、已撤销或未绑定有效账号时一律拒绝。</li>
   *   <li>已选角（{@code session.characterId() > 0}）时允许进入常规 P12 路由。</li>
   *   <li>未选角（{@code session.characterId() <= 0}）时仅当命中 {@link #isPreCharacterP12Allowed(int)}
   *       的 9 个选角前白名单操作码时允许进入。</li>
   * </ul>
   */
  public static boolean canEnterP12WaveRouter(Session session, int opcode) {
    if (!hasBoundActiveAccount(session)) {
      return false;
    }
    if (session.characterId() > 0) {
      return true;
    }
    return isPreCharacterP12Allowed(opcode);
  }
}
