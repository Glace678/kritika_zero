/* 【模块职责】装配师徒生产推送钩子并桥接至 SessionManager 与 GameContext.sendPacket。
 * 【上游入口与下游输出】L009ExtensionRegistrar 启动装配；调用 P12FriendMentorService.setPushHook 并发送 0xDEE7/0xBCA0/0xEBEA。
 * 【线程模型与不变量】钩子引用 volatile 发布；仅在数据库事务提交后推送，目标离线时安全丢弃且绝不抛异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整会话定位或推送封装后运行 L009MentorBreakProtocolTest。
 */

package org.jfzr.expansion.l009;

import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12FriendMentorService.MentorPushHook;
import org.jfzr.feature.P12SocialService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009MentorPushBootstrap {
  private static final Logger log = LoggerFactory.getLogger(L009MentorPushBootstrap.class);
  private static volatile MentorPushHook installedHook;
  private static volatile SessionManager boundSessions;

  private L009MentorPushBootstrap() {}

  public static void install(GameContext ctx) {
    Objects.requireNonNull(ctx, "ctx");
    install(ctx.sessions(), ctx::sendPacket);
  }

  public static void install(SessionManager sessions, BiConsumer<Session, Packet> sender) {
    Objects.requireNonNull(sessions, "sessions");
    Objects.requireNonNull(sender, "sender");
    MentorPushHook hook =
        (targetCharacterId, s2cOpcode, fields) ->
            dispatchToOnlineSession(sessions, sender, targetCharacterId, s2cOpcode, fields);
    boundSessions = sessions;
    installedHook = hook;
    P12FriendMentorService.setPushHook(hook);
    log.info("[L009] 师徒推送钩子已装配 (0xDEE7/0xBCA0/0xEBEA)");
  }

  public static void setPushHook(MentorPushHook hook) {
    installedHook = hook;
    P12FriendMentorService.setPushHook(hook);
  }

  public static void uninstall() {
    installedHook = null;
    boundSessions = null;
    P12FriendMentorService.setPushHook(null);
  }

  public static boolean isInstalled() {
    return installedHook != null || P12SocialService.hasSocialPacketPusher();
  }

  public static boolean isCharacterOnline(long characterId) {
    if (characterId <= 0L) {
      return false;
    }
    SessionManager sessions = boundSessions;
    if (sessions != null) {
      return findOnlineGameSession(sessions, characterId) != null;
    }
    if (characterId <= Integer.MAX_VALUE) {
      return P12SocialService.socialPresenceLookup()
          .findOnlineCharacter((int) characterId)
          .isPresent();
    }
    return false;
  }

  public static void emitPush(long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    if (targetCharacterId <= 0L) {
      return;
    }
    Map<String, Object> safeFields = fields == null ? Map.of() : fields;
    MentorPushHook hook = installedHook;
    if (hook != null) {
      hook.push(targetCharacterId, s2cOpcode, safeFields);
      return;
    }
    if (P12SocialService.hasSocialPacketPusher() && targetCharacterId <= Integer.MAX_VALUE) {
      dispatchViaSocialPusher((int) targetCharacterId, s2cOpcode, safeFields);
    }
  }

  public static void pushBreakDenied(long requesterId, Map<String, Object> requesterTotalFields) {
    if (requesterId <= 0L) {
      return;
    }
    emitPush(requesterId, L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED, Map.of());
    if (requesterTotalFields != null) {
      emitPush(
          requesterId,
          L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE,
          requesterTotalFields);
    }
  }

  public static void pushBreakDenied(
      long mentorId,
      Map<String, Object> mentorTotalFields,
      long apprenticeId,
      Map<String, Object> apprenticeTotalFields,
      long requesterId) {
    if (requesterId > 0L) {
      emitPush(
          requesterId,
          L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED,
          Map.of());
    }
    if (mentorId > 0L && mentorTotalFields != null) {
      emitPush(
          mentorId,
          L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE,
          mentorTotalFields);
    }
    if (apprenticeId > 0L && apprenticeId != mentorId && apprenticeTotalFields != null) {
      emitPush(
          apprenticeId,
          L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE,
          apprenticeTotalFields);
    }
  }

  private static void dispatchViaSocialPusher(
      int targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    try {
      byte[] payload = P12BinaryWireCodec.encodeS2c(s2cOpcode, fields).body();
      P12SocialService.socialPacketPusher().pushToCharacter(targetCharacterId, s2cOpcode, payload);
    } catch (RuntimeException failure) {
      log.warn(
          "[L009] 通过 SocialRuntimeBridge 推送师徒消息失败，已安全忽略 char={} op=0x{}: {}",
          targetCharacterId,
          Integer.toHexString(s2cOpcode).toUpperCase(),
          failure.getMessage());
    }
  }

  public static void pushBreakStateSync(
      long mentorId,
      Map<String, Object> mentorTotalFields,
      long apprenticeId,
      Map<String, Object> apprenticeTotalFields,
      int changeType,
      String changeValue) {
    Map<String, Object> changeFields =
        L009MentorSnapshotEncoder.buildMentoringInfoChangeFields(changeType, changeValue);
    pushPairTarget(mentorId, mentorTotalFields, changeFields);
    if (apprenticeId != mentorId) {
      pushPairTarget(apprenticeId, apprenticeTotalFields, changeFields);
    }
  }

  private static void pushPairTarget(
      long characterId, Map<String, Object> totalFields, Map<String, Object> changeFields) {
    if (characterId <= 0L) {
      return;
    }
    if (totalFields != null) {
      emitPush(
          characterId, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, totalFields);
    }
    emitPush(characterId, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE, changeFields);
  }

  private static void dispatchToOnlineSession(
      SessionManager sessions,
      BiConsumer<Session, Packet> sender,
      long targetCharacterId,
      int s2cOpcode,
      Map<String, Object> fields) {
    if (targetCharacterId <= 0L) {
      return;
    }
    Session target = findOnlineGameSession(sessions, targetCharacterId);
    if (target == null) {
      log.debug(
          "[L009] 目标角色离线，安全丢弃师徒推送 char={} op=0x{}",
          targetCharacterId,
          Integer.toHexString(s2cOpcode).toUpperCase());
      return;
    }
    try {
      Packet packet = P12BinaryWireCodec.encodeS2c(s2cOpcode, fields == null ? Map.of() : fields);
      sender.accept(target, packet);
    } catch (RuntimeException failure) {
      log.warn(
          "[L009] 发送师徒推送失败，已安全忽略 char={} op=0x{}: {}",
          targetCharacterId,
          Integer.toHexString(s2cOpcode).toUpperCase(),
          failure.getMessage());
    }
  }

  private static Session findOnlineGameSession(SessionManager sessions, long characterId) {
    for (Session session : sessions.byStage(Stage.GAME)) {
      if (session != null && !session.isRevoked() && session.characterId() == characterId) {
        return session;
      }
    }
    return null;
  }
}
