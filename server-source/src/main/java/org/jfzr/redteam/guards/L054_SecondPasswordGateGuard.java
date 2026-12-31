/* 【模块职责】提供二级密码会话门控胶囊，隔离已配置态未认证前的选角阻断与协议白名单判定。
 * 【上游入口与下游输出】供 RoleSelection.onSelectPlayer 与 GameHandler.dispatchTarget 单行接线调用；仅读取 Session 与 SessionValuesDao 状态常量。
 * 【线程模型与不变量】无状态纯函数、线程安全、零副作用；严格区分已配置态(0)与未配置态(!=0)，空或已撤销会话默认拒绝(fail-closed)。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改白名单或判定逻辑后运行 L054_SecondPasswordGateTest 与 CaptchaBypassFuzzTest 核对四类边界。
 */

package org.jfzr.redteam.guards;

import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.session.Session;

/**
 * Standalone L054 second-password session gate capsule.
 *
 * <p>Designed for zero-conflict merge and 1-line wiring into {@code RoleSelection.onSelectPlayer}
 * and {@code GameHandler.dispatchTarget}. All entry points are pure, side-effect-free predicates.
 */
public final class L054_SecondPasswordGateGuard {
  public static final int STATE_CONFIGURED = SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED;
  public static final int STATE_NOT_CONFIGURED =
      SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED;

  public static final int OP_SELECT_PLAYER = 0x8CAF;
  public static final int OP_SECOND_PASSWORD_STATE = 0xBEDB;
  public static final int OP_CREATE_SECOND_PWD = P12EventSessionService.OP_CREATE_SECOND_PWD;
  public static final int OP_DELETE_SECOND_PWD_RESET =
      P12EventSessionService.OP_DELETE_SECOND_PWD_RESET;
  public static final int OP_RESET_SECOND_PWD = P12EventSessionService.OP_RESET_SECOND_PWD;
  public static final int OP_CHANGE_SECOND_PWD = P12EventSessionService.OP_CHANGE_SECOND_PWD;
  public static final int OP_AUTH_SECOND_PWD = P12EventSessionService.OP_AUTH_SECOND_PWD;
  public static final int OP_DELETE_SECOND_PWD = P12EventSessionService.OP_DELETE_SECOND_PWD;
  public static final int OP_CREATE_SECURITY_KB = P12EventSessionService.OP_CREATE_SECURITY_KB;
  public static final int OP_ISSUE_CAPTCHA = P12EventSessionService.OP_ISSUE_CAPTCHA;
  public static final int OP_VALIDATE_CAPTCHA = P12EventSessionService.OP_VALIDATE_CAPTCHA;
  public static final int OP_LOGOFF = P12EventSessionService.OP_LOGOFF;
  public static final int OP_SHUTDOWN = 0xE349;
  public static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  public static final int OP_HEARTBEAT = 0x0237;
  public static final int OP_LIST_PLAYERS = 0xE3BC;

  private L054_SecondPasswordGateGuard() {}

  /** Returns {@code true} iff {@code secondPasswordState} denotes an active configured password. */
  public static boolean isSecondPasswordConfigured(int secondPasswordState) {
    return secondPasswordState == STATE_CONFIGURED;
  }

  /**
   * Pure gate predicate for character selection ({@code RoleSelection.onSelectPlayer}).
   *
   * <p>Rules:
   * <ul>
   *   <li>Null or revoked sessions are always rejected (fail-closed).</li>
   *   <li>Unconfigured accounts ({@code secondPasswordState != 0}) are always allowed.</li>
   *   <li>Configured accounts ({@code secondPasswordState == 0}) require {@code
   *       session.secondPasswordAuthenticated() == true}.</li>
   * </ul>
   */
  public static boolean requireAuthenticatedForSelect(Session session, int secondPasswordState) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    if (!isSecondPasswordConfigured(secondPasswordState)) {
      return true;
    }
    return session.secondPasswordAuthenticated();
  }

  /**
   * Pure dispatch gate predicate for packets arriving before second-password verification ({@code
   * GameHandler.dispatchTarget}).
   *
   * <p>When an account has a configured second password ({@code secondPasswordState == 0}) and the
   * session has not yet authenticated, only second-password authentication/management, state query,
   * security keyboard/captcha, logoff/shutdown, heartbeat/server-time, and pre-select role list
   * opcodes are permitted. {@code OP_SELECT_PLAYER} ({@code 0x8CAF}) and all character/business
   * opcodes are strictly blocked.
   */
  public static boolean allowPacketBeforeSecondPassword(
      Session session, int secondPasswordState, int opcode) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    if (!isSecondPasswordConfigured(secondPasswordState)) {
      return true;
    }
    if (session.secondPasswordAuthenticated()) {
      return true;
    }
    return isWhitelistedPreSecondPasswordOpcode(opcode);
  }

  /** Returns {@code true} iff {@code opcode} is permitted prior to second-password auth. */
  public static boolean isWhitelistedPreSecondPasswordOpcode(int opcode) {
    return switch (opcode) {
      case OP_CREATE_SECOND_PWD,
          OP_DELETE_SECOND_PWD_RESET,
          OP_RESET_SECOND_PWD,
          OP_CHANGE_SECOND_PWD,
          OP_AUTH_SECOND_PWD,
          OP_DELETE_SECOND_PWD,
          OP_SECOND_PASSWORD_STATE,
          OP_CREATE_SECURITY_KB,
          OP_ISSUE_CAPTCHA,
          OP_VALIDATE_CAPTCHA,
          OP_LOGOFF,
          OP_SHUTDOWN,
          OP_REQUEST_SERVER_TIME,
          OP_HEARTBEAT,
          OP_LIST_PLAYERS -> true;
      default -> false;
    };
  }
}
