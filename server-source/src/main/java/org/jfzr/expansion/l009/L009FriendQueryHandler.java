/* 【模块职责】接管好友总览(0xA6B6)、申请列表(0x1803)与黑名单(0x2427)三查，执行防 IDOR 会话鉴权与只读数据库读取。
 * 【上游入口与下游输出】GameHandler 路由分发调用；只读查询 FriendLedger 与 CommunityIdentity，经 L009FriendQueryCodec 回包。
 * 【线程模型与不变量】无状态；全部走 P12WaveStateDao.runRead 事务不产生写锁，仅返回当前会话绑定角色的自有数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动鉴权或查询逻辑后运行 L009FriendQueriesAndPushTest；置 -Djfzr.l009.enabled=false 可一键回退。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.FriendPushBridge;
import org.jfzr.social.community.FriendQueries.BestFriendSnapshot;
import org.jfzr.social.community.FriendQueries.BlockingRecord;
import org.jfzr.social.community.FriendQueries.FriendApplyRecord;
import org.jfzr.social.community.FriendQueries.FriendRecord;
import org.jfzr.social.community.SocialBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone L009 handler for RequestFriendInfos (0xA6B6), RequestFriendApplyInfos (0x1803),
 * and RequestBlockingList (0x2427).
 */
public final class L009FriendQueryHandler {
  public static final int OP_REQ_FRIEND_INFOS = P12FriendMentorService.OP_REQ_FRIEND_INFOS;
  public static final int OP_REQ_FRIEND_APPLY_INFOS =
      P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS;
  public static final int OP_REQ_BLOCKING_LIST = P12FriendMentorService.OP_REQ_BLOCKING_LIST;

  private static final Logger log = LoggerFactory.getLogger(L009FriendQueryHandler.class);

  private record FriendOverviewSnapshot(
      int actorCharacterId,
      List<FriendRecord> friends,
      Optional<BestFriendSnapshot> bestFriend) {}

  private record ApplySnapshot(
      List<FriendApplyRecord> sent, List<FriendApplyRecord> received) {}

  private L009FriendQueryHandler() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty("jfzr.l009.enabled", "true"));
  }

  public static boolean supports(int opcode) {
    return opcode == OP_REQ_FRIEND_INFOS
        || opcode == OP_REQ_FRIEND_APPLY_INFOS
        || opcode == OP_REQ_BLOCKING_LIST;
  }

  public static int[] supportedOpcodes() {
    return new int[] {OP_REQ_FRIEND_INFOS, OP_REQ_FRIEND_APPLY_INFOS, OP_REQ_BLOCKING_LIST};
  }

  public static boolean handle(GameContext ctx, Session session, Packet packet) {
    if (!isEnabled() || ctx == null || packet == null || !supports(packet.opcode())) {
      return false;
    }
    try {
      P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
      Packet reply = query(dao, session, packet);
      ctx.sendPacket(session, reply);
      return true;
    } catch (BusinessRejectionException | IllegalArgumentException rejected) {
      log.debug(
          "[l009] rejected friend query op=0x{} char={}: {}",
          Integer.toHexString(packet.opcode()),
          session == null ? -1 : session.characterId(),
          rejected.getMessage());
      return true;
    }
  }

  public static Packet query(P12WaveStateDao dao, Session session, Packet packet) {
    SocialBody.require(isEnabled(), "l009 disabled");
    SocialBody.require(dao != null && packet != null, "missing query context");
    int opcode = packet.opcode();
    SocialBody.require(supports(opcode), "unsupported friend query opcode");
    Packet business = SocialBody.businessPacket(session, packet);
    new SocialBody(business).done();
    if (opcode == OP_REQ_FRIEND_INFOS) {
      return queryFriendInfos(dao, session);
    }
    if (opcode == OP_REQ_FRIEND_APPLY_INFOS) {
      return queryFriendApplyInfos(dao, session);
    }
    return queryBlockingList(dao, session);
  }

  private static Packet queryFriendInfos(P12WaveStateDao dao, Session session) {
    FriendOverviewSnapshot snapshot =
        dao.runRead(
            conn -> {
              if (!hasTables(conn, "account", "game_character")) {
                return new FriendOverviewSnapshot(0, List.of(), Optional.empty());
              }
              CommunityIdentity actor = CommunityIdentity.owner(conn, session);
              if (!hasTables(conn, "p12_friend_relation")) {
                return new FriendOverviewSnapshot(actor.characterId(), List.of(), Optional.empty());
              }
              List<FriendRecord> friends = FriendLedger.listFriends(conn, actor.characterId());
              Optional<BestFriendSnapshot> best =
                  FriendLedger.findBestFriendSnapshot(conn, actor.accountId());
              return new FriendOverviewSnapshot(actor.characterId(), friends, best);
            });
    SocialPresenceLookup presence = P12SocialService.socialPresenceLookup();
    long latestUpdateMs = resolveLatestUpdateMs(snapshot);
    if (snapshot.actorCharacterId() > 0) {
      pushCompanionSnapshots(
          snapshot.actorCharacterId(),
          snapshot.friends(),
          snapshot.bestFriend(),
          presence,
          P12SocialService.socialPacketPusher());
    }
    return L009FriendQueryCodec.encodeFriendInfos(0, snapshot.friends(), presence, latestUpdateMs);
  }

  private static Packet queryFriendApplyInfos(P12WaveStateDao dao, Session session) {
    ApplySnapshot snapshot =
        dao.runRead(
            conn -> {
              if (!hasTables(conn, "account", "game_character")) {
                return new ApplySnapshot(List.of(), List.of());
              }
              CommunityIdentity actor = CommunityIdentity.owner(conn, session);
              if (!hasTables(conn, "p12_friend_relation")) {
                return new ApplySnapshot(List.of(), List.of());
              }
              List<FriendApplyRecord> incoming =
                  FriendLedger.listIncomingFriendApplies(conn, actor.name());
              List<FriendApplyRecord> outgoing =
                  FriendLedger.listOutgoingFriendApplies(conn, actor.characterId(), actor.name());
              return new ApplySnapshot(outgoing, incoming);
            });
    return L009FriendQueryCodec.encodeFriendApplyInfos(0, snapshot.sent(), snapshot.received());
  }

  private static Packet queryBlockingList(P12WaveStateDao dao, Session session) {
    List<BlockingRecord> blocking =
        dao.runRead(
            conn -> {
              if (!hasTables(conn, "account", "game_character")) {
                return List.of();
              }
              CommunityIdentity actor = CommunityIdentity.owner(conn, session);
              if (!hasTables(conn, "p12_friend_relation")) {
                return List.of();
              }
              return FriendLedger.listBlocking(conn, actor.characterId());
            });
    return L009FriendQueryCodec.encodeBlockingList(0, blocking);
  }

  static boolean hasTables(Connection conn, String... names) throws SQLException {
    StringBuilder sql =
        new StringBuilder("SELECT count(*) FROM sqlite_schema WHERE type='table' AND name IN (");
    for (int i = 0; i < names.length; i++) {
      if (i > 0) {
        sql.append(',');
      }
      sql.append('?');
    }
    sql.append(')');
    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
      for (int i = 0; i < names.length; i++) {
        ps.setString(i + 1, names[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == names.length;
      }
    }
  }

  private static void pushCompanionSnapshots(
      int targetCharId,
      List<FriendRecord> friends,
      Optional<BestFriendSnapshot> bestFriend,
      SocialPresenceLookup presence,
      SocialPacketPusher pusher) {
    if (pusher == null || targetCharId <= 0) {
      return;
    }
    for (FriendRecord friend : friends) {
      Optional<OnlineCharacterPresence> live =
          presence == null ? Optional.empty() : presence.findOnlineCharacter(friend.characterId());
      Map<String, Object> init = new LinkedHashMap<>();
      init.put("CharacterName", safeText(friend.characterName()));
      init.put("ChannelId", live.map(OnlineCharacterPresence::channelId).orElse(""));
      init.put("ChannelName", live.map(OnlineCharacterPresence::channelName).orElse(""));
      init.put("CurrentStageHash", live.map(OnlineCharacterPresence::currentStageHash).orElse(0));
      init.put("OnLine", live.isPresent());
      init.put("IsParty", live.map(OnlineCharacterPresence::inParty).orElse(false));
      init.put("PvpGradeNumber", live.map(OnlineCharacterPresence::pvpGradeNumber).orElse(0));
      safePushToCharacter(pusher, targetCharId, FriendPushBridge.OP_S2C_INIT_FRIEND, init);
    }
    Map<String, Object> best = buildBestFriendFields(bestFriend, presence);
    safePushToCharacter(pusher, targetCharId, FriendPushBridge.OP_S2C_BEST_FRIEND_LIST, best);
  }

  private static Map<String, Object> buildBestFriendFields(
      Optional<BestFriendSnapshot> bestFriend, SocialPresenceLookup presence) {
    Map<String, Object> best = new LinkedHashMap<>();
    best.put("Result", 0);
    if (bestFriend.isPresent()) {
      BestFriendSnapshot snap = bestFriend.get();
      best.put("OidAccount", snap.targetAccountId());
      best.put("AccountId", safeText(snap.targetAccountLogin()));
      best.put("AcceptType", snap.acceptType());
      best.put("GiftCount", snap.giftCount());
      best.put("Memo", safeText(snap.memo()));
      best.put("IsOnLine", presence != null && presence.isAccountOnline(snap.targetAccountId()));
    } else {
      best.put("OidAccount", 0L);
      best.put("AccountId", "");
      best.put("AcceptType", 0);
      best.put("GiftCount", 0);
      best.put("Memo", "");
      best.put("IsOnLine", false);
    }
    return best;
  }

  private static void safePushToCharacter(
      SocialPacketPusher pusher, int targetCharId, int opcode, Map<String, Object> fields) {
    try {
      byte[] payload = P12BinaryWireCodec.encodeS2c(opcode, fields).body();
      pusher.pushToCharacter(targetCharId, opcode, payload);
    } catch (RuntimeException failure) {
      log.warn(
          "[l009] companion push failed char={} op=0x{}: {}",
          targetCharId,
          Integer.toHexString(opcode),
          failure.getMessage());
    }
  }

  private static String safeText(String text) {
    return text == null ? "" : text;
  }

  private static long resolveLatestUpdateMs(FriendOverviewSnapshot snapshot) {
    long latest = snapshot.bestFriend().map(BestFriendSnapshot::updatedAt).orElse(0L);
    for (FriendRecord friend : snapshot.friends()) {
      if (friend.updatedAt() > latest) {
        latest = friend.updatedAt();
      }
    }
    return latest > 0L ? latest : System.currentTimeMillis();
  }
}
