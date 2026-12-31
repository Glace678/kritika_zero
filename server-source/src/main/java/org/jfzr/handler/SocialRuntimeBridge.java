/* 【模块职责】向社交与师徒服务注入基于主循环真实在线会话表的在线查询与 S2C 实时推送钩子。
 * 【上游入口与下游输出】GameHandler 构造时调用 bind，向 P12SocialService 与 P12FriendMentorService 注入回调并通过 GameContext.sendPacket 下发。
 * 【线程模型与不变量】无额外可变状态，遍历 SessionManager 并发快照；对端离线、通道关闭或编码异常均隔离记录，不影响主请求提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动在线判定或推送路径后运行 FriendReadPushAndBestFriendRegression。
 */

package org.jfzr.handler;

import java.util.Map;
import java.util.Optional;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class SocialRuntimeBridge {
  private static final Logger log = LoggerFactory.getLogger(SocialRuntimeBridge.class);

  private SocialRuntimeBridge() {}

  static void bind(GameContext ctx, PartyRuntimeService partyService) {
    if (ctx == null) {
      return;
    }
    P12SocialService.setSocialPresenceLookup(new LivePresenceLookup(ctx, partyService));
    P12SocialService.setSocialPacketPusher(new LivePacketPusher(ctx));
    P12FriendMentorService.setPushHook((targetCharId, s2cOpcode, fields) ->
        pushMentorPacket(ctx, targetCharId, s2cOpcode, fields));
  }

  private static boolean isOnlineGameSession(Session session) {
    if (session == null || session.stage() != Stage.GAME || session.isRevoked()) {
      return false;
    }
    return session.channel() == null || session.channel().isActive();
  }

  private static Session findOnlineCharacterSession(GameContext ctx, int characterId) {
    if (characterId <= 0) {
      return null;
    }
    for (Session session : ctx.sessions().byStage(Stage.GAME)) {
      if (isOnlineGameSession(session) && session.characterId() == characterId) {
        return session;
      }
    }
    return null;
  }

  private static Session findOnlineAccountSession(GameContext ctx, long accountId) {
    if (accountId <= 0L) {
      return null;
    }
    for (Session session : ctx.sessions().byStage(Stage.GAME)) {
      if (isOnlineGameSession(session) && session.accountId() == accountId) {
        return session;
      }
    }
    return null;
  }

  private static void sendSafely(GameContext ctx, Session target, Packet packet, String tag) {
    if (target == null || target.channel() == null || !target.channel().isActive()) {
      return;
    }
    try {
      ctx.sendPacket(target, packet);
    } catch (RuntimeException failure) {
      log.warn(
          "[{}] push send failed session={} char={} op=0x{}: {}",
          tag,
          target.id(),
          target.characterId(),
          Integer.toHexString(packet.opcode()),
          failure.getMessage());
    }
  }

  private static void pushMentorPacket(
      GameContext ctx, long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    if (targetCharacterId <= 0L || targetCharacterId > Integer.MAX_VALUE) {
      return;
    }
    Session target = findOnlineCharacterSession(ctx, (int) targetCharacterId);
    if (target == null || target.channel() == null || !target.channel().isActive()) {
      return;
    }
    try {
      Packet packet = P12BinaryWireCodec.encodeS2c(s2cOpcode, fields);
      sendSafely(ctx, target, packet, "mentor-push");
    } catch (RuntimeException failure) {
      log.warn(
          "[mentor-push] encode failed char={} op=0x{}: {}",
          targetCharacterId,
          Integer.toHexString(s2cOpcode),
          failure.getMessage());
    }
  }

  private record LivePresenceLookup(GameContext ctx, PartyRuntimeService partyService)
      implements SocialPresenceLookup {
    @Override
    public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
      Session session = findOnlineCharacterSession(ctx, characterId);
      if (session == null) {
        return Optional.empty();
      }
      String channelId = ctx.config() == null ? "" : "CH-" + ctx.config().gamePort();
      String channelName =
          ctx.config() == null || ctx.config().worldName() == null ? "" : ctx.config().worldName();
      String stageId = session.currentStage() == null ? "" : session.currentStage();
      int stageHash = stageId.isEmpty() ? 0 : OpcodeHash.hash16(stageId);
      boolean inParty =
          partyService != null && partyService.memberIdsOf(characterId).size() > 1;
      return Optional.of(
          new OnlineCharacterPresence(
              characterId, channelId, channelName, stageId, stageHash, inParty, 0));
    }

    @Override
    public boolean isAccountOnline(long accountId) {
      return findOnlineAccountSession(ctx, accountId) != null;
    }
  }

  private record LivePacketPusher(GameContext ctx) implements SocialPacketPusher {
    @Override
    public void pushToCharacter(int characterId, int opcode, byte[] payload) {
      Session target = findOnlineCharacterSession(ctx, characterId);
      sendSafely(ctx, target, new Packet(opcode, payload == null ? new byte[0] : payload), "social-push");
    }

    @Override
    public void pushToAccount(long accountId, int opcode, byte[] payload) {
      Session target = findOnlineAccountSession(ctx, accountId);
      sendSafely(ctx, target, new Packet(opcode, payload == null ? new byte[0] : payload), "social-push");
    }
  }
}
