/* 【模块职责】在服务启动与角色上线时装配 P12SocialService 推送器、在线态查询与上线通知钩子。
 * 【上游入口与下游输出】启动挂载调用 install，上线回调调用 onCharacterOnline；向在线会话转发 0x6F0E、0x11B4 等推送。
 * 【线程模型与不变量】推送委托给非阻塞发送器，离线目标安全跳过；关闭开关或 uninstall 可立即回滚为 NOOP。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更会话解析或通道字段后运行 L009FriendQueriesAndPushTest 与 FriendReadPushAndBestFriendRegression。
 */

package org.jfzr.expansion.l009;

import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Production bootstrapper wiring {@link P12SocialService} packet pushers and live presence lookup
 * onto {@link SessionManager} and {@link GameContext#sendPacket(Session, Packet)}.
 */
public final class L009SocialPushBootstrap {
  private static final Logger log = LoggerFactory.getLogger(L009SocialPushBootstrap.class);
  private static final String DEFAULT_CHANNEL_ID = "CH-01";

  private L009SocialPushBootstrap() {}

  public static boolean isEnabled() {
    return L009FriendQueryHandler.isEnabled();
  }

  public static boolean install(GameContext ctx) {
    Objects.requireNonNull(ctx, "ctx");
    if (!isEnabled()) {
      return false;
    }
    String channelId = System.getProperty("jfzr.channel.id", DEFAULT_CHANNEL_ID);
    String channelName = resolveChannelName(ctx);
    return install(
        ctx.sessions(),
        ctx::sendPacket,
        session -> buildPresence(session, channelId, channelName));
  }

  public static boolean install(
      SessionManager sessions,
      BiConsumer<Session, Packet> packetSender,
      Function<Session, OnlineCharacterPresence> presenceMapper) {
    Objects.requireNonNull(sessions, "sessions");
    Objects.requireNonNull(packetSender, "packetSender");
    Objects.requireNonNull(presenceMapper, "presenceMapper");
    if (!isEnabled()) {
      return false;
    }
    P12SocialService.setSocialPresenceLookup(createPresenceLookup(sessions, presenceMapper));
    P12SocialService.setSocialPacketPusher(createPacketPusher(sessions, packetSender));
    return true;
  }

  public static void uninstall() {
    P12SocialService.setSocialPacketPusher(null);
    P12SocialService.setSocialPresenceLookup(null);
  }

  public static void onCharacterOnline(P12WaveStateDao dao, Session session) {
    if (!isEnabled() || dao == null || session == null || session.characterId() <= 0) {
      return;
    }
    P12SocialService.onCharacterOnline(dao, session);
  }

  private static SocialPresenceLookup createPresenceLookup(
      SessionManager sessions, Function<Session, OnlineCharacterPresence> presenceMapper) {
    return new SocialPresenceLookup() {
      @Override
      public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
        if (!isEnabled() || characterId <= 0) {
          return Optional.empty();
        }
        Session live = findActiveByCharacter(sessions, characterId);
        return live == null ? Optional.empty() : Optional.ofNullable(presenceMapper.apply(live));
      }

      @Override
      public boolean isAccountOnline(long accountId) {
        if (!isEnabled() || accountId <= 0L) {
          return false;
        }
        return hasActiveAccount(sessions, accountId);
      }
    };
  }

  private static SocialPacketPusher createPacketPusher(
      SessionManager sessions, BiConsumer<Session, Packet> packetSender) {
    return new SocialPacketPusher() {
      @Override
      public void pushToCharacter(int characterId, int opcode, byte[] payload) {
        if (!isEnabled() || characterId <= 0 || payload == null) {
          return;
        }
        for (Session candidate : sessions.all()) {
          if (isLiveGameSession(candidate) && candidate.characterId() == characterId) {
            safeSend(packetSender, candidate, opcode, payload);
          }
        }
      }

      @Override
      public void pushToAccount(long accountId, int opcode, byte[] payload) {
        if (!isEnabled() || accountId <= 0L || payload == null) {
          return;
        }
        for (Session candidate : sessions.all()) {
          if (isLiveGameSession(candidate) && candidate.accountId() == accountId) {
            safeSend(packetSender, candidate, opcode, payload);
          }
        }
      }
    };
  }

  private static void safeSend(
      BiConsumer<Session, Packet> packetSender, Session target, int opcode, byte[] payload) {
    try {
      packetSender.accept(target, new Packet(opcode, payload.clone()));
    } catch (RuntimeException failure) {
      log.warn(
          "[l009] social push failed session={} char={} account={} op=0x{}: {}",
          target.id(),
          target.characterId(),
          target.accountId(),
          Integer.toHexString(opcode),
          failure.getMessage());
    }
  }

  private static Session findActiveByCharacter(SessionManager sessions, int characterId) {
    for (Session candidate : sessions.all()) {
      if (isLiveGameSession(candidate) && candidate.characterId() == characterId) {
        return candidate;
      }
    }
    return null;
  }

  private static boolean hasActiveAccount(SessionManager sessions, long accountId) {
    for (Session candidate : sessions.all()) {
      if (isLiveGameSession(candidate) && candidate.accountId() == accountId) {
        return true;
      }
    }
    return false;
  }

  private static boolean isLiveGameSession(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    if (session.channel() != null && !session.channel().isActive()) {
      return false;
    }
    return session.stage() == Stage.GAME;
  }

  public static OnlineCharacterPresence buildPresence(
      Session session, String channelId, String channelName) {
    String stageId = session.currentStage() == null ? "" : session.currentStage();
    int stageHash = stageId.isEmpty() ? 0 : ItemHash.of(stageId);
    boolean inParty = P12SocialService.currentPartyRoster(session.characterId()) != null;
    return new OnlineCharacterPresence(
        session.characterId(), channelId, channelName, stageId, stageHash, inParty, 0);
  }

  private static String resolveChannelName(GameContext ctx) {
    if (ctx.config() == null || ctx.config().worldName() == null) {
      return DEFAULT_CHANNEL_ID;
    }
    return ctx.config().worldName();
  }
}
