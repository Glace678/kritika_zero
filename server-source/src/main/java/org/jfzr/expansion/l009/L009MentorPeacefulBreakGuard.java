/* 【模块职责】保留 P12FriendMentorService 兼容挂载入口并委托至统一师徒解约引擎。
 * 【上游入口与下游输出】供 P12FriendMentorService 或回归测试调用；全部委托 L009MentorBreakEngine 与 L009MentorPushBootstrap。
 * 【线程模型与不变量】与 L009MentorBreakRouter 共享同一事务状态机、时钟与推送通道，无重复状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改委托签名后运行 L009MentorBreakGuardTest 与 L009MentorBreakProtocolTest。
 */

package org.jfzr.expansion.l009;

import java.time.Clock;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12FriendMentorService.MentorPushHook;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Facade over {@link L009MentorBreakEngine} preserving the override-map hook contract for
 * {@link P12FriendMentorService} while sharing the unified cooldown, snapshot, and push pipeline.
 */
public final class L009MentorPeacefulBreakGuard {
  public static final int OP_BREAK_MENTOR = P12FriendMentorService.OP_BREAK_MENTOR;
  public static final int OP_BREAK_MENTOR_AGREE = P12FriendMentorService.OP_BREAK_MENTOR_AGREE;
  public static final int OP_BREAK_MENTOR_AGREE_ALT =
      L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5;

  public static final String PROP_ENABLED = L009MentorBreakEngine.PROP_ENABLED;
  public static final String PROP_DENY_COOLDOWN_SECONDS =
      L009MentorBreakEngine.PROP_DENY_COOLDOWN_SECONDS;
  public static final String PROP_PEACEFUL_COOLDOWN_SECONDS =
      L009MentorBreakEngine.PROP_PEACEFUL_COOLDOWN_SECONDS;
  public static final String PROP_DENY_DAILY_LIMIT = L009MentorBreakEngine.PROP_DENY_DAILY_LIMIT;

  public static final long DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS =
      L009MentorBreakEngine.DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS;
  public static final long DEFAULT_PEACEFUL_UNBIND_COOLDOWN_SECONDS =
      L009MentorBreakEngine.DEFAULT_PEACEFUL_UNBIND_COOLDOWN_SECONDS;
  public static final int DEFAULT_DENY_DAILY_LIMIT = L009MentorBreakEngine.DEFAULT_DENY_DAILY_LIMIT;

  private L009MentorPeacefulBreakGuard() {}

  public static boolean isEnabled() {
    return L009MentorBreakEngine.isEnabled();
  }

  public static long peacefulDenyCooldownSeconds() {
    return L009MentorBreakEngine.peacefulDenyCooldownSeconds();
  }

  public static long peacefulUnbindCooldownSeconds() {
    return L009MentorBreakEngine.peacefulUnbindCooldownSeconds();
  }

  public static int dailyDenyLimit() {
    return L009MentorBreakEngine.dailyDenyLimit();
  }

  public static void setClock(Clock newClock) {
    L009MentorBreakEngine.setClock(newClock);
  }

  public static void resetClock() {
    L009MentorBreakEngine.resetClock();
  }

  public static void setPushHook(MentorPushHook hook) {
    L009MentorPushBootstrap.setPushHook(hook);
  }

  public static boolean handleBreakOpcode(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isEnabled() || packet == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (opcode == OP_BREAK_MENTOR) {
      handleMentorBreak(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_BREAK_MENTOR_AGREE || opcode == OP_BREAK_MENTOR_AGREE_ALT) {
      handleMentorBreakAgree(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    return false;
  }

  public static void handleMentorBreak(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    L009MentorBreakEngine.BreakRequestInput input =
        L009MentorBreakEngine.parseBreakRequest(clientSession, packet);
    L009MentorBreakEngine.BreakRequestCommit committed =
        L009MentorBreakEngine.executeBreakRequest(
            stateDao, clientSession, characterId, input.requestType(), input.targetId());
    overrides.put("RequestType", committed.requestType());
    overrides.put("PenaltyExpireTime", committed.penaltyMicros());
    L009MentorBreakEngine.emitBreakRequestPushes(committed);
  }

  public static void handleMentorBreakAgree(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    L009MentorBreakEngine.BreakAgreeInput input =
        L009MentorBreakEngine.parseBreakAgree(clientSession, packet);
    L009MentorBreakEngine.BreakAgreeCommit committed =
        L009MentorBreakEngine.executeBreakAgree(
            stateDao, clientSession, characterId, input.bindingId(), input.agree());
    L009MentorBreakEngine.emitBreakAgreePushes(committed);
  }
}
