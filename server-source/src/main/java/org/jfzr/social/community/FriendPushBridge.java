/* 【模块职责】编码好友/挚友核心 S2C 实时推送并桥接登录、断线与只读列表查询。
 * 【上游入口与下游输出】P12SocialService、P12FriendMentorService 与 FriendRequests 调入，按 p12_s2c_catalog.tsv 编码并通过静态回调发送。
 * 【线程模型与不变量】无状态纯函数加 volatile 回调读取；只读列表走 DAO runRead，绝不在事务失败时推送。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 p12_s2c_catalog.tsv 字段名后运行 FriendReadPushAndBestFriendRegression。
 */

package org.jfzr.social.community;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FriendPushBridge {
  public static final int OP_S2C_CHANGE_FRIEND_INFO = 4532;
  public static final int OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT = 6376;
  public static final int OP_S2C_BEST_FRIEND_LIST = 21816;
  public static final int OP_S2C_CHANGE_FRIEND_APPLY_INFO = 28430;
  public static final int OP_S2C_INIT_FRIEND = 40550;
  public static final int OP_S2C_UPDATE_BEST_FRIEND_ONLINE = 65135;

  private static final Logger log = LoggerFactory.getLogger(FriendPushBridge.class);

  private FriendPushBridge() {}

  private record OnlineSnapshot(
      CommunityIdentity actor,
      List<FriendQueries.FriendRecord> friends,
      Optional<FriendQueries.BestFriendSnapshot> bestFriend,
      FriendQueries.OnlineNotifyTargets targets) {}

  private record DisconnectSnapshot(
      CommunityIdentity actor, FriendQueries.OnlineNotifyTargets targets) {}

  public static void onCharacterOnline(P12WaveStateDao dao, Session session) {
    if (dao == null || session == null || session.characterId() <= 0) {
      return;
    }
    OnlineSnapshot snapshot = readOnlineSnapshot(dao, session);
    if (snapshot == null) {
      return;
    }
    SocialPresenceLookup presence = P12SocialService.socialPresenceLookup();
    SocialPacketPusher pusher = P12SocialService.socialPacketPusher();
    pushFriendSnapshots(snapshot.actor().characterId(), snapshot.friends(), snapshot.bestFriend(),
        presence, pusher);
    for (int friendCharId : snapshot.targets().friendCharacterIds()) {
      if (presence.findOnlineCharacter(friendCharId).isPresent()) {
        pushChangeFriendInfo(friendCharId, snapshot.actor().name(), "OnLine", "", true, 0L);
      }
    }
    for (long bestAccountId : snapshot.targets().bestFriendAccountIds()) {
      if (presence.isAccountOnline(bestAccountId)) {
        pushBestFriendOnline(bestAccountId, snapshot.actor().login(), true);
      }
    }
  }

  public static void onCharacterDisconnect(Database db, long characterId) {
    if (db == null || characterId <= 0L || characterId > Integer.MAX_VALUE
        || !P12SocialService.hasSocialPacketPusher()) {
      return;
    }
    DisconnectSnapshot snapshot = readDisconnectSnapshot(db, (int) characterId);
    if (snapshot == null) {
      return;
    }
    SocialPresenceLookup presence = P12SocialService.socialPresenceLookup();
    for (int friendCharId : snapshot.targets().friendCharacterIds()) {
      if (presence.findOnlineCharacter(friendCharId).isPresent()) {
        pushChangeFriendInfo(friendCharId, snapshot.actor().name(), "OnLine", "", false, 0L);
      }
    }
    for (long bestAccountId : snapshot.targets().bestFriendAccountIds()) {
      if (presence.isAccountOnline(bestAccountId)) {
        pushBestFriendOnline(bestAccountId, snapshot.actor().login(), false);
      }
    }
  }

  public static boolean handleReadList(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode != P12FriendMentorService.OP_REQ_FRIEND_INFOS
        && opcode != P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS
        && opcode != P12FriendMentorService.OP_REQ_BLOCKING_LIST) {
      return false;
    }
    new SocialBody(packet).done();
    SocialPresenceLookup presence = P12SocialService.socialPresenceLookup();
    if (opcode == P12FriendMentorService.OP_REQ_FRIEND_INFOS) {
      handleFriendInfosRead(dao, characterId, session, overrides, presence);
      return true;
    }
    if (opcode == P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS) {
      handleFriendApplyInfosRead(dao, characterId, session, overrides);
      return true;
    }
    handleBlockingListRead(dao, characterId, session, overrides);
    return true;
  }

  public static void pushChangeFriendInfo(
      int targetCharId,
      String friendName,
      String changeType,
      String value1,
      boolean value2,
      long value3) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("FriendName", friendName == null ? "" : friendName);
    fields.put("ChangeType", changeType == null ? "" : changeType);
    fields.put("Value1", value1 == null ? "" : value1);
    fields.put("Value2", value2);
    fields.put("Value3", value3);
    byte[] payload = P12BinaryWireCodec.encodeS2c(OP_S2C_CHANGE_FRIEND_INFO, fields).body();
    P12SocialService.socialPacketPusher().pushToCharacter(
        targetCharId, OP_S2C_CHANGE_FRIEND_INFO, payload);
  }

  public static void pushChangeFriendApplyInfo(
      int targetCharId, long oidApply, int changeType, String value1) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("OidFriend_Apply", oidApply);
    fields.put("ChangeType", changeType);
    fields.put("Value1", value1 == null ? "" : value1);
    byte[] payload = P12BinaryWireCodec.encodeS2c(OP_S2C_CHANGE_FRIEND_APPLY_INFO, fields).body();
    P12SocialService.socialPacketPusher().pushToCharacter(
        targetCharId, OP_S2C_CHANGE_FRIEND_APPLY_INFO, payload);
  }

  public static void pushBestFriendGiftCount(
      long targetAccountId, String targetLogin, String requesterLogin, int giftCount) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("TargetAccountId", targetLogin == null ? "" : targetLogin);
    fields.put("RequesterAccountId", requesterLogin == null ? "" : requesterLogin);
    fields.put("GiftCount", Math.max(0, giftCount));
    byte[] payload = P12BinaryWireCodec.encodeS2c(
        OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT, fields).body();
    P12SocialService.socialPacketPusher().pushToAccount(
        targetAccountId, OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT, payload);
  }

  public static void pushBestFriendOnline(
      long targetAccountId, String actorLogin, boolean online) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("TargetAccountId", actorLogin == null ? "" : actorLogin);
    fields.put("IsOnLine", online);
    byte[] payload = P12BinaryWireCodec.encodeS2c(OP_S2C_UPDATE_BEST_FRIEND_ONLINE, fields).body();
    P12SocialService.socialPacketPusher().pushToAccount(
        targetAccountId, OP_S2C_UPDATE_BEST_FRIEND_ONLINE, payload);
  }

  private static void pushFriendSnapshots(
      int targetCharId,
      List<FriendQueries.FriendRecord> friends,
      Optional<FriendQueries.BestFriendSnapshot> bestFriend,
      SocialPresenceLookup presence,
      SocialPacketPusher pusher) {
    for (FriendQueries.FriendRecord friend : friends) {
      Optional<OnlineCharacterPresence> live = presence.findOnlineCharacter(friend.characterId());
      Map<String, Object> init = new LinkedHashMap<>();
      init.put("CharacterName", friend.characterName());
      init.put("ChannelId", live.map(OnlineCharacterPresence::channelId).orElse(""));
      init.put("ChannelName", live.map(OnlineCharacterPresence::channelName).orElse(""));
      init.put("CurrentStageHash", live.map(OnlineCharacterPresence::currentStageHash).orElse(0));
      init.put("OnLine", live.isPresent());
      init.put("IsParty", live.map(OnlineCharacterPresence::inParty).orElse(false));
      init.put("PvpGradeNumber", live.map(OnlineCharacterPresence::pvpGradeNumber).orElse(0));
      byte[] payload = P12BinaryWireCodec.encodeS2c(OP_S2C_INIT_FRIEND, init).body();
      pusher.pushToCharacter(targetCharId, OP_S2C_INIT_FRIEND, payload);
    }
    Map<String, Object> best = new LinkedHashMap<>();
    best.put("Result", 0);
    if (bestFriend.isPresent()) {
      FriendQueries.BestFriendSnapshot snap = bestFriend.get();
      best.put("OidAccount", snap.targetAccountId());
      best.put("AccountId", snap.targetAccountLogin());
      best.put("AcceptType", snap.acceptType());
      best.put("GiftCount", snap.giftCount());
      best.put("Memo", snap.memo());
      best.put("IsOnLine", presence.isAccountOnline(snap.targetAccountId()));
    } else {
      best.put("OidAccount", 0L);
      best.put("AccountId", "");
      best.put("AcceptType", 0);
      best.put("GiftCount", 0);
      best.put("Memo", "");
      best.put("IsOnLine", false);
    }
    byte[] bestPayload = P12BinaryWireCodec.encodeS2c(OP_S2C_BEST_FRIEND_LIST, best).body();
    pusher.pushToCharacter(targetCharId, OP_S2C_BEST_FRIEND_LIST, bestPayload);
  }

  private static OnlineSnapshot readOnlineSnapshot(P12WaveStateDao dao, Session session) {
    try {
      return dao.runRead(conn -> {
        if (!CommunityIdentity.hasTables(conn, "account", "game_character", "p12_friend_relation")) {
          return null;
        }
        CommunityIdentity actor = CommunityIdentity.owner(conn, session);
        List<FriendQueries.FriendRecord> friends =
            FriendLedger.listFriends(conn, actor.characterId());
        Optional<FriendQueries.BestFriendSnapshot> best =
            FriendLedger.findBestFriendSnapshot(conn, actor.accountId());
        FriendQueries.OnlineNotifyTargets targets =
            FriendLedger.listOnlineNotifyTargets(conn, actor.characterId(), actor.accountId());
        return new OnlineSnapshot(actor, friends, best, targets);
      });
    } catch (RuntimeException failure) {
      log.warn("[friend] online snapshot skipped char={}: {}",
          session.characterId(), failure.getMessage());
      return null;
    }
  }

  private static DisconnectSnapshot readDisconnectSnapshot(Database db, int characterId) {
    try (Connection conn = db.open()) {
      if (!CommunityIdentity.hasTables(conn, "account", "game_character", "p12_friend_relation")) {
        return null;
      }
      Optional<CommunityIdentity> actor = CommunityIdentity.findByCharacterId(conn, characterId);
      if (actor.isEmpty()) {
        return null;
      }
      FriendQueries.OnlineNotifyTargets targets = FriendLedger.listOnlineNotifyTargets(
          conn, actor.get().characterId(), actor.get().accountId());
      return new DisconnectSnapshot(actor.get(), targets);
    } catch (SQLException | RuntimeException failure) {
      log.warn("[friend] disconnect notify skipped char={}: {}", characterId, failure.getMessage());
      return null;
    }
  }

  private static void handleFriendInfosRead(
      P12WaveStateDao dao,
      int characterId,
      Session session,
      Map<String, Object> overrides,
      SocialPresenceLookup presence) {
    OnlineSnapshot snap = dao.runRead(conn -> {
      CommunityIdentity actor = CommunityIdentity.owner(conn, session);
      SocialBody.require(characterId == actor.characterId(), "character changed during operation");
      List<FriendQueries.FriendRecord> friends = FriendLedger.listFriends(conn, actor.characterId());
      Optional<FriendQueries.BestFriendSnapshot> best =
          FriendLedger.findBestFriendSnapshot(conn, actor.accountId());
      return new OnlineSnapshot(actor, friends, best, new FriendQueries.OnlineNotifyTargets(
          List.of(), List.of()));
    });
    List<Map<String, Object>> friendViews = new ArrayList<>(snap.friends().size());
    for (FriendQueries.FriendRecord friend : snap.friends()) {
      friendViews.add(toFriendInfoMap(friend, presence.findOnlineCharacter(friend.characterId())));
    }
    overrides.put("Result", 0);
    overrides.put("Friends", List.copyOf(friendViews));
    snap.bestFriend().ifPresent(best -> overrides.put("BestFriend", best));
    pushFriendSnapshots(snap.actor().characterId(), snap.friends(), snap.bestFriend(),
        presence, P12SocialService.socialPacketPusher());
  }

  private static void handleFriendApplyInfosRead(
      P12WaveStateDao dao, int characterId, Session session, Map<String, Object> overrides) {
    Map<String, List<Map<String, Object>>> data = dao.runRead(conn -> {
      CommunityIdentity actor = CommunityIdentity.owner(conn, session);
      SocialBody.require(characterId == actor.characterId(), "character changed during operation");
      List<FriendQueries.FriendApplyRecord> incoming =
          FriendLedger.listIncomingFriendApplies(conn, actor.name());
      List<FriendQueries.FriendApplyRecord> outgoing =
          FriendLedger.listOutgoingFriendApplies(conn, actor.characterId(), actor.name());
      return Map.of(
          "ReceivedRequests", toApplyMaps(incoming),
          "SentRequests", toApplyMaps(outgoing));
    });
    overrides.put("Result", 0);
    overrides.put("ReceivedRequests", data.get("ReceivedRequests"));
    overrides.put("SentRequests", data.get("SentRequests"));
  }

  private static void handleBlockingListRead(
      P12WaveStateDao dao, int characterId, Session session, Map<String, Object> overrides) {
    List<Map<String, Object>> rows = dao.runRead(conn -> {
      CommunityIdentity actor = CommunityIdentity.owner(conn, session);
      SocialBody.require(characterId == actor.characterId(), "character changed during operation");
      List<FriendQueries.BlockingRecord> blocking = FriendLedger.listBlocking(conn, actor.characterId());
      List<Map<String, Object>> mapped = new ArrayList<>(blocking.size());
      for (FriendQueries.BlockingRecord item : blocking) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("OidFriend_Block", item.oidBlock());
        view.put("OidPlayer", (long) item.characterId());
        view.put("CharacterName", item.characterName());
        view.put("ClassName", item.className());
        view.put("Level", item.level());
        view.put("Memo", item.memo());
        mapped.add(Map.copyOf(view));
      }
      return List.copyOf(mapped);
    });
    overrides.put("Result", 0);
    overrides.put("BlockingLists", rows);
  }

  private static Map<String, Object> toFriendInfoMap(
      FriendQueries.FriendRecord friend, Optional<OnlineCharacterPresence> live) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("OidPlayer", (long) friend.characterId());
    view.put("CharacterName", friend.characterName());
    view.put("ChannelId", live.map(OnlineCharacterPresence::channelId).orElse(""));
    view.put("ChannelName", live.map(OnlineCharacterPresence::channelName).orElse(""));
    view.put("CurrentStageID", live.map(OnlineCharacterPresence::currentStageId).orElse(""));
    view.put("ClassName", friend.className());
    view.put("Memo", friend.memo());
    view.put("Level", friend.level());
    view.put("OnLine", live.isPresent());
    view.put("IsParty", live.map(OnlineCharacterPresence::inParty).orElse(false));
    view.put("RankValue1", 0L);
    view.put("RankValue2", 0L);
    view.put("LastUpdateDate", friend.updatedAt());
    view.put("PvpGradeNumber", live.map(OnlineCharacterPresence::pvpGradeNumber).orElse(0));
    view.put("OidFriend_Present_Send", 0L);
    view.put("PresentSendDateTime", 0L);
    view.put("OidFriend_Present_Receive", 0L);
    view.put("IsOvercome", false);
    return Map.copyOf(view);
  }

  private static List<Map<String, Object>> toApplyMaps(
      List<FriendQueries.FriendApplyRecord> records) {
    List<Map<String, Object>> mapped = new ArrayList<>(records.size());
    for (FriendQueries.FriendApplyRecord item : records) {
      Map<String, Object> view = new LinkedHashMap<>();
      view.put("OidFriend_Apply", item.oidApply());
      view.put("OidAccount", item.accountId());
      view.put("OidPlayer", (long) item.characterId());
      view.put("CharacterName", item.characterName());
      view.put("ClassName", item.className());
      view.put("Level", item.level());
      view.put("IsOvercome", false);
      mapped.add(Map.copyOf(view));
    }
    return List.copyOf(mapped);
  }
}
