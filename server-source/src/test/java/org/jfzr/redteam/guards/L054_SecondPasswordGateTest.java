/* 【模块职责】单测验证 L054_SecondPasswordGateGuard 四类门控边界与无副作用不变量。
 * 【上游入口与下游输出】直接调用 L054_SecondPasswordGateGuard 与隔离 Session 实例；输出 JSON 断言摘要。
 * 【线程模型与不变量】单线程顺序执行，无数据库与网络副作用；所有已配置未认证场景下选角与业务包必须 100% 阻断。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展白名单或修改状态码映射后，同步更新本单测并全绿通过。
 */

package org.jfzr.redteam.guards;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L054_SecondPasswordGateTest {
  private static final int CONFIGURED = SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED;
  private static final int NOT_CONFIGURED = SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED;

  private static final int[] BLOCKED_PRE_AUTH_OPCODES = {
    L054_SecondPasswordGateGuard.OP_SELECT_PLAYER, // 0x8CAF 选角
    52247, // OP_CREATE_PLAYER
    14686, // OP_DELETE_PLAYER
    27262, // OP_RESTORE_PLAYER
    26606, // OP_STAGE_ENTER
    53775, // OP_STAGE_ENTER_MID
    43422, // OP_USE_SKILL
    42680, // OP_REQUEST_PROJECTILE_HIT
    0x0C66, // OP_INVENTORY_MOVE
    0x825B, // OP_INVENTORY_PICKUP
    0xE61E, // OP_ECONOMY_ENHANCE
    0x2878, // OP_ECONOMY_SHOP_2878
    61776, // MailList
    12438, // GetAttachments
    0xDEDD, // OP_UPDATE_CUSTOM_HUD_OFFSET
    0xA177, // P12 non-second-password business packet
    -1, // 非法负值
    0x18CAF // 越界高位伪造
  };

  private static final int[] WHITELISTED_PRE_AUTH_OPCODES = {
    L054_SecondPasswordGateGuard.OP_CREATE_SECOND_PWD,
    L054_SecondPasswordGateGuard.OP_DELETE_SECOND_PWD_RESET,
    L054_SecondPasswordGateGuard.OP_RESET_SECOND_PWD,
    L054_SecondPasswordGateGuard.OP_CHANGE_SECOND_PWD,
    L054_SecondPasswordGateGuard.OP_AUTH_SECOND_PWD,
    L054_SecondPasswordGateGuard.OP_DELETE_SECOND_PWD,
    L054_SecondPasswordGateGuard.OP_SECOND_PASSWORD_STATE,
    L054_SecondPasswordGateGuard.OP_CREATE_SECURITY_KB,
    L054_SecondPasswordGateGuard.OP_ISSUE_CAPTCHA,
    L054_SecondPasswordGateGuard.OP_VALIDATE_CAPTCHA,
    L054_SecondPasswordGateGuard.OP_LOGOFF,
    L054_SecondPasswordGateGuard.OP_SHUTDOWN,
    L054_SecondPasswordGateGuard.OP_REQUEST_SERVER_TIME,
    L054_SecondPasswordGateGuard.OP_HEARTBEAT,
    L054_SecondPasswordGateGuard.OP_LIST_PLAYERS
  };

  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L054_SecondPasswordGateTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static Session newSession(EmbeddedChannel channel, long accountId, String login) {
    Session session = new Session("l054-unit-" + accountId, channel, Stage.GAME);
    session.account(login);
    session.accountId(accountId);
    return session;
  }

  private static void verifyConfiguredUnauthenticatedBlocked() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, 1001L, "l054_locked");
      check(!session.secondPasswordAuthenticated(), "新会话默认未完成二级密码认证");
      check(
          !L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, CONFIGURED),
          "已配置且未认证时必须阻断选角");

      for (int op : BLOCKED_PRE_AUTH_OPCODES) {
        check(
            !L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(session, CONFIGURED, op),
            "已配置且未认证时必须阻断非白名单包 0x" + Integer.toHexString(op));
      }
      for (int op : WHITELISTED_PRE_AUTH_OPCODES) {
        check(
            L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(session, CONFIGURED, op),
            "已配置且未认证时必须放行白名单包 0x" + Integer.toHexString(op));
      }

      // 无副作用不变量校验
      check(!session.secondPasswordAuthenticated(), "纯判断不得篡改 secondPasswordAuthenticated");
      check(session.characterId() == -1, "纯判断不得篡改 characterId");
      check(!session.isRevoked(), "纯判断不得撤销会话");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAuthenticatedAllowed() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, 1002L, "l054_authed");
      session.secondPasswordAuthenticated(true);
      check(
          L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, CONFIGURED),
          "完成二级密码认证后必须放行选角");
      for (int op : BLOCKED_PRE_AUTH_OPCODES) {
        check(
            L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(session, CONFIGURED, op),
            "认证通过后应放行选角及业务包 0x" + Integer.toHexString(op));
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyResetAndRevokeRelock() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, 1003L, "l054_relock");
      session.secondPasswordAuthenticated(true);
      check(
          L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, CONFIGURED),
          "认证后初始放行");

      // 模拟改密/删密/登出清除认证标志
      session.secondPasswordAuthenticated(false);
      check(
          !L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, CONFIGURED),
          "标志复位后必须再次阻断选角");
      check(
          !L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(
              session, CONFIGURED, L054_SecondPasswordGateGuard.OP_SELECT_PLAYER),
          "标志复位后必须再次阻断 OP_SELECT_PLAYER");

      // 模拟切换账号导致认证标志清空
      session.secondPasswordAuthenticated(true);
      session.accountId(2003L);
      check(!session.secondPasswordAuthenticated(), "切换 accountId 应清空认证标志");
      check(
          !L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, CONFIGURED),
          "切换账号后必须再次阻断选角");

      // 模拟会话撤销 (revoke) 导致全面拒绝
      session.secondPasswordAuthenticated(true);
      session.revoke();
      check(!session.secondPasswordAuthenticated(), "revoke 应清空认证标志");
      check(
          !L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, NOT_CONFIGURED),
          "已撤销会话即使未配置二级密码也必须 fail-closed 拒绝选角");
      check(
          !L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(
              session, CONFIGURED, L054_SecondPasswordGateGuard.OP_AUTH_SECOND_PWD),
          "已撤销会话连白名单包也必须 fail-closed 拒绝");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyUnconfiguredZeroFalsePositiveAndNullFailClosed() {
    check(
        !L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(null, NOT_CONFIGURED),
        "null 会话选角必须 fail-closed");
    check(
        !L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(
            null, NOT_CONFIGURED, L054_SecondPasswordGateGuard.OP_AUTH_SECOND_PWD),
        "null 会话分发必须 fail-closed");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(channel, 1004L, "l054_unconfigured");
      int[] unconfiguredStates = {NOT_CONFIGURED, 1, 2, -1, 99};
      for (int state : unconfiguredStates) {
        check(
            !L054_SecondPasswordGateGuard.isSecondPasswordConfigured(state),
            "非 0 状态应判定为未配置: state=" + state);
        check(
            L054_SecondPasswordGateGuard.requireAuthenticatedForSelect(session, state),
            "未配置二级密码账号选角零误杀: state=" + state);
        for (int op : BLOCKED_PRE_AUTH_OPCODES) {
          check(
              L054_SecondPasswordGateGuard.allowPacketBeforeSecondPassword(session, state, op),
              "未配置二级密码账号业务包零误杀: state=" + state + " op=0x" + Integer.toHexString(op));
        }
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) {
    verifyConfiguredUnauthenticatedBlocked();
    verifyAuthenticatedAllowed();
    verifyResetAndRevokeRelock();
    verifyUnconfiguredZeroFalsePositiveAndNullFailClosed();
    System.out.println(
        "{\"suite\":\"L054_SecondPasswordGateTest\",\"assertions\":"
            + CHECKS.get()
            + ",\"status\":\"PASS\"}");
  }
}
