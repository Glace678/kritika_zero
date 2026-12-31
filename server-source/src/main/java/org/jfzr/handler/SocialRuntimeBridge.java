/* 【模块职责】将 GameHandler 在线会话表、下发通道与选角上线回调接线到社交与师徒推送钩子。
 * 【上游入口与下游输出】GameHandler 构造时调用 bind，RoleSelection 选角后调用 onCharacterOnline；下游调用 P12SocialService 与 P12FriendMentorService。
 * 【线程模型与不变量】无额外可变状态，基于 SessionManager 并发视图查询；单次推送或编码失败仅记录告警，绝不影响主请求提交或发送方连接。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改钩子接线后运行 FriendReadPushAndBestFriendRegression 与 MentorSecurityRegression。
 */

package org.jfzr.handler;

import java.util.Map;
import java.util.Optional;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.feature.P12WaveRouter;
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

  static void bind(GameHandler game) {
    if (game == null || game.ctx == null) {
      return;
    }
    P12SocialService.setSocialPresenceLookup(createPresenceLookup(game));
    P12SocialService.setSocialPacketPusher(createPacketPusher(game));
    P12FriendMentorService.setPushHook(SocialRuntimeBridge::pushMentorPacket);
  }

  static void onCharacterOnline(GameHandler game, Session session) {
    if (game == null || game.ctx == null || session == null || session.characterId() <= 0) {
      return;
    }
    try {
      P12WaveStateDao dao =
          new P12WaveStateDao(
              game.ctx.database(), P12WaveRouter.batchEngineFor(game.ctx.database()));
      P12SocialService.onCharacterOnline(dao, session);
    } catch (RuntimeException failure) {
      log.warn(
          "[social] onCharacterOnline failed char={}: {}",
          session.characterId(),
          failure.getMessage());
    }
  }

  private static SocialPresenceLookup createPresenceLookup(GameHandler game) {
    return new SocialPresenceLookup() {
      @Override
      public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
        if (characterId <= 0) {
          return Optional.empty();
        }
        Session live = findLiveCharacterSession(game, characterId);
        if (live == null) {
          return Optional.empty();
        }
        String worldName = safeText(game.ctx.config().worldName());
        String channelId = worldName.isEmpty() ? "CH-01" : worldName;
        String channelName = worldName.isEmpty() ? "Channel 1" : worldName;
        String stageId = safeText(live.currentStage());
        int stageHash = stageId.isEmpty() ? 0 : (int) OpcodeHash.hash(stageId);
        boolean inParty = !game.partyService.memberIdsOf(characterId).isEmpty();
        return Optional.of(
            new OnlineCharacterPresence(
                characterId, channelId, channelName, stageId, stageHash, inParty, 0));
      }

      @Override
      public boolean isAccountOnline(long accountId) {
        return accountId > 0L && findLiveAccountSession(game, accountId) != null;
      }
    };
  }

  private static SocialPacketPusher createPacketPusher(GameHandler game) {
    return new SocialPacketPusher() {
      @Override
      public void pushToCharacter(int characterId, int opcode, byte[] payload) {
        if (characterId <= 0 || payload == null) {
          return;
        }
        Session target = findLiveCharacterSession(game, characterId);
        sendIsolated(game, target, opcode, payload, "char=" + characterId);
      }

      @Override
      public void pushToAccount(long accountId, int opcode, byte[] payload) {
        if (accountId <= 0L || payload == null) {
          return;
        }
        Session target = findLiveAccountSession(game, accountId);
        sendIsolated(game, target, opcode, payload, "account=" + accountId);
      }
    };
  }

  private static void pushMentorPacket(
      long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    if (targetCharacterId <= 0L || targetCharacterId > Integer.MAX_VALUE) {
      return;
    }
    try {
      byte[] payload = P12BinaryWireCodec.encodeS2c(s2cOpcode, fields).body();
      P12SocialService.socialPacketPusher()
          .pushToCharacter((int) targetCharacterId, s2cOpcode, payload);
    } catch (RuntimeException failure) {
      log.warn(
          "[mentor] push failed char={} op={}: {}",
          targetCharacterId,
          s2cOpcode,
          failure.getMessage());
    }
  }

  private static Session findLiveCharacterSession(GameHandler game, int characterId) {
    for (Session session : game.ctx.sessions().byStage(Stage.GAME)) {
      if (isLiveSession(session) && session.characterId() == characterId) {
        return session;
      }
    }
    return null;
  }

  private static Session findLiveAccountSession(GameHandler game, long accountId) {
    for (Session session : game.ctx.sessions().byStage(Stage.GAME)) {
      if (isLiveSession(session) && session.accountId() == accountId) {
        return session;
      }
    }
    return null;
  }

  private static boolean isLiveSession(Session session) {
    return session != null
        && !session.isRevoked()
        && session.channel() != null
        && session.channel().isActive();
  }

  private static void sendIsolated(
      GameHandler game, Session target, int opcode, byte[] payload, String label) {
    if (target == null) {
      return;
    }
    try {
      game.ctx.sendPacket(target, new Packet(opcode, payload));
    } catch (RuntimeException failure) {
      log.warn("[social] push failed {} op={}: {}", label, opcode, failure.getMessage());
    }
  }

  private static String safeText(String text) {
    return text == null ? "" : text;
  }
}
