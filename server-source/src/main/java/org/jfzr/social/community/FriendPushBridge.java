/* 【模块职责】编码好友/挚友核心 S2C 实时推送并桥接登录、断线与只读列表查询。
 * 【上游入口与下游输出】P12SocialService、P12FriendMentorService 与 FriendRequests 调入，按 p12_s2c_catalog.tsv 编码并通过静态回调发送。
 * 【线程模型与不变量】无状态纯函数加 volatile 回调读取；只读列表走 DAO runRead，绝不在事务失败时推送。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 p12_s2c_catalog.tsv 字段名后运行 FriendReadPushAndBestFriendRegression。
 */

package org.jfzr.social.community;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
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

  public static final int FRIEND_INFO_TYPE16 = 17610;
  public static final int FRIEND_APPLY_INFO_TYPE16 = 17668;
  public static final int BLOCKING_INFO_TYPE16 = 25601;

  private static final int LAST_UPDATE_DATE_TAG16 = 25232;
  private static final int PRESENT_SEND_DATE_TIME_TAG16 = 26403;
  private static final int DELETED_DATE_TIME_TAG16 = 42008;

  private static final Logger log = LoggerFactory.getLogger(FriendPushBridge.class);

  private FriendPushBridge() {}

  public static long toAppleMicrosFromMillis(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    LocalDateTime utc = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }

  private record OnlineSnapshot(
      CommunityIdentity actor,
      List<FriendQueries.FriendRecord> friends,
      Optional<FriendQueries.BestFriendSnapshot> bestFriend,
      FriendQueries.OnlineNotifyTargets targets) {}

  private record DisconnectSnapshot(
      CommunityIdentity actor, FriendQueries.OnlineNotifyTargets targets) {}

  private record FriendReadSnapshot(
      CommunityIdentity actor,
      List<FriendQueries.FriendRecord> friends,
      Optional<FriendQueries.BestFriendSnapshot> bestFriend,
      FriendQueries.CharacterRankSnapshot myRank,
      Map<Integer, FriendQueries.CharacterRankSnapshot> friendRanks,
      Map<Integer, FriendQueries.FriendPresentState> presentStates) {}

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
    fields.put("FriendName", safeText(friendName));
    fields.put("ChangeType", safeText(changeType));
    fields.put("Value1", safeText(value1));
    fields.put("Value2", value2);
    fields.put("Value3", value3);
    safePushToCharacter(
        P12SocialService.socialPacketPusher(), targetCharId, OP_S2C_CHANGE_FRIEND_INFO, fields);
  }

  public static void pushChangeFriendApplyInfo(
      int targetCharId, long oidApply, int changeType, String value1) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("OidFriend_Apply", oidApply);
    fields.put("ChangeType", changeType);
    fields.put("Value1", safeText(value1));
    safePushToCharacter(
        P12SocialService.socialPacketPusher(), targetCharId, OP_S2C_CHANGE_FRIEND_APPLY_INFO, fields);
  }

  public static void pushBestFriendGiftCount(
      long targetAccountId, String targetLogin, String requesterLogin, int giftCount) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("TargetAccountId", safeText(targetLogin));
    fields.put("RequesterAccountId", safeText(requesterLogin));
    fields.put("GiftCount", Math.max(0, giftCount));
    safePushToAccount(
        P12SocialService.socialPacketPusher(),
        targetAccountId,
        OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT,
        fields);
  }

  public static void pushBestFriendOnline(
      long targetAccountId, String actorLogin, boolean online) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("TargetAccountId", safeText(actorLogin));
    fields.put("IsOnLine", online);
    safePushToAccount(
        P12SocialService.socialPacketPusher(),
        targetAccountId,
        OP_S2C_UPDATE_BEST_FRIEND_ONLINE,
        fields);
  }

  private static void safePushToCharacter(
      SocialPacketPusher pusher, int targetCharId, int opcode, Map<String, Object> fields) {
    if (pusher == null || targetCharId <= 0) {
      return;
    }
    try {
      byte[] payload = P12BinaryWireCodec.encodeS2c(opcode, fields).body();
      pusher.pushToCharacter(targetCharId, opcode, payload);
    } catch (RuntimeException failure) {
      log.warn("[friend] push char={} op={} failed: {}", targetCharId, opcode, failure.getMessage());
    }
  }

  private static void safePushToAccount(
      SocialPacketPusher pusher, long targetAccountId, int opcode, Map<String, Object> fields) {
    if (pusher == null || targetAccountId <= 0L) {
      return;
    }
    try {
      byte[] payload = P12BinaryWireCodec.encodeS2c(opcode, fields).body();
      pusher.pushToAccount(targetAccountId, opcode, payload);
    } catch (RuntimeException failure) {
      log.warn("[friend] push account={} op={} failed: {}", targetAccountId, opcode, failure.getMessage());
    }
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
      safePushToCharacter(pusher, targetCharId, OP_S2C_INIT_FRIEND, init);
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
    safePushToCharacter(pusher, targetCharId, OP_S2C_BEST_FRIEND_LIST, best);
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
    FriendReadSnapshot snap = dao.runRead(conn -> {
      CommunityIdentity actor = CommunityIdentity.owner(conn, session);
      SocialBody.require(characterId == actor.characterId(), "character changed during operation");
      FriendQueries.CharacterRankSnapshot myRank =
          FriendQueries.readCharacterRankSnapshot(conn, actor.characterId());
      if (!CommunityIdentity.hasTables(conn, "p12_friend_relation")) {
        return new FriendReadSnapshot(
            actor, List.of(), Optional.empty(), myRank, Map.of(), Map.of());
      }
      List<FriendQueries.FriendRecord> friends = FriendLedger.listFriends(conn, actor.characterId());
      Optional<FriendQueries.BestFriendSnapshot> best =
          FriendLedger.findBestFriendSnapshot(conn, actor.accountId());
      Map<Integer, FriendQueries.CharacterRankSnapshot> friendRanks =
          FriendQueries.readCharacterRankSnapshots(conn, friends);
      Map<Integer, FriendQueries.FriendPresentState> presentStates =
          FriendQueries.readFriendPresentStates(conn, actor.characterId(), friends);
      return new FriendReadSnapshot(actor, friends, best, myRank, friendRanks, presentStates);
    });
    overrides.put("Result", 0);
    overrides.put(
        "Friends",
        encodeFriendInfos(snap.friends(), snap.friendRanks(), snap.presentStates(), presence));
    overrides.put("RankValue1", snap.myRank().rankValue1());
    overrides.put("RankValue2", snap.myRank().rankValue2());
    overrides.put("LastUpdateDate", toAppleMicrosFromMillis(snap.myRank().updatedAtMillis()));
    pushFriendSnapshots(snap.actor().characterId(), snap.friends(), snap.bestFriend(),
        presence, P12SocialService.socialPacketPusher());
  }

  private static void handleFriendApplyInfosRead(
      P12WaveStateDao dao, int characterId, Session session, Map<String, Object> overrides) {
    Map<String, ContainerPayload> data = dao.runRead(conn -> {
      CommunityIdentity actor = CommunityIdentity.owner(conn, session);
      SocialBody.require(characterId == actor.characterId(), "character changed during operation");
      if (!CommunityIdentity.hasTables(conn, "p12_friend_relation")) {
        ContainerPayload empty = ContainerPayload.arrayOf(List.of(), FRIEND_APPLY_INFO_TYPE16);
        return Map.of("ReceivedRequests", empty, "SentRequests", empty);
      }
      List<FriendQueries.FriendApplyRecord> incoming =
          FriendLedger.listIncomingFriendApplies(conn, actor.name());
      List<FriendQueries.FriendApplyRecord> outgoing =
          FriendLedger.listOutgoingFriendApplies(conn, actor.characterId(), actor.name());
      return Map.of(
          "ReceivedRequests", encodeFriendApplyInfos(incoming),
          "SentRequests", encodeFriendApplyInfos(outgoing));
    });
    overrides.put("Result", 0);
    overrides.put("SentRequests", data.get("SentRequests"));
    overrides.put("ReceivedRequests", data.get("ReceivedRequests"));
  }

  private static void handleBlockingListRead(
      P12WaveStateDao dao, int characterId, Session session, Map<String, Object> overrides) {
    ContainerPayload rows = dao.runRead(conn -> {
      CommunityIdentity actor = CommunityIdentity.owner(conn, session);
      SocialBody.require(characterId == actor.characterId(), "character changed during operation");
      if (!CommunityIdentity.hasTables(conn, "p12_friend_relation")) {
        return ContainerPayload.arrayOf(List.of(), BLOCKING_INFO_TYPE16);
      }
      List<FriendQueries.BlockingRecord> blocking = FriendLedger.listBlocking(conn, actor.characterId());
      return encodeBlockingInfos(blocking);
    });
    overrides.put("Result", 0);
    overrides.put("BlockingLists", rows);
  }

  private static ContainerPayload encodeFriendInfos(
      List<FriendQueries.FriendRecord> friends,
      Map<Integer, FriendQueries.CharacterRankSnapshot> friendRanks,
      Map<Integer, FriendQueries.FriendPresentState> presentStates,
      SocialPresenceLookup presence) {
    if (friends == null || friends.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), FRIEND_INFO_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(friends.size());
    for (FriendQueries.FriendRecord friend : friends) {
      FriendQueries.CharacterRankSnapshot rank = friendRanks.getOrDefault(
          friend.characterId(), FriendQueries.CharacterRankSnapshot.EMPTY);
      FriendQueries.FriendPresentState present = presentStates.getOrDefault(
          friend.characterId(), FriendQueries.FriendPresentState.EMPTY);
      items.add(encodeFriendInfo(
          friend, rank, present, presence.findOnlineCharacter(friend.characterId())));
    }
    return ContainerPayload.arrayOf(items, FRIEND_INFO_TYPE16);
  }

  private static byte[] encodeFriendInfo(
      FriendQueries.FriendRecord friend,
      FriendQueries.CharacterRankSnapshot rank,
      FriendQueries.FriendPresentState present,
      Optional<OnlineCharacterPresence> live) {
    long lastUpdateAt = Math.max(friend.updatedAt(), rank.updatedAtMillis());
    return new PacketWriter()
        .u64((long) friend.characterId())
        .bytes(RoleListBuilder.wstr(safeText(friend.characterName())))
        .bytes(RoleListBuilder.wstr(live.map(OnlineCharacterPresence::channelId).orElse("")))
        .bytes(RoleListBuilder.wstr(live.map(OnlineCharacterPresence::channelName).orElse("")))
        .bytes(RoleListBuilder.wstr(live.map(OnlineCharacterPresence::currentStageId).orElse("")))
        .bytes(RoleListBuilder.wstr(safeText(friend.className())))
        .bytes(RoleListBuilder.wstr(safeText(friend.memo())))
        .u32(friend.level())
        .u8(live.isPresent() ? 1 : 0)
        .u8(live.map(OnlineCharacterPresence::inParty).orElse(false) ? 1 : 0)
        .u64(rank.rankValue1())
        .u64(rank.rankValue2())
        .u16(LAST_UPDATE_DATE_TAG16)
        .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
        .u64(toAppleMicrosFromMillis(lastUpdateAt))
        .u32(live.map(OnlineCharacterPresence::pvpGradeNumber).orElse(0))
        .u64(present.oidPresentSend())
        .u16(PRESENT_SEND_DATE_TIME_TAG16)
        .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
        .u64(toAppleMicrosFromMillis(present.presentSendAtMillis()))
        .u64(present.oidPresentReceive())
        .u8(friend.level() >= 70 ? 1 : 0)
        .toByteArray();
  }

  private static ContainerPayload encodeFriendApplyInfos(
      List<FriendQueries.FriendApplyRecord> records) {
    if (records == null || records.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), FRIEND_APPLY_INFO_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(records.size());
    for (FriendQueries.FriendApplyRecord item : records) {
      items.add(
          new PacketWriter()
              .u64(item.oidApply())
              .u64(item.accountId())
              .u64((long) item.characterId())
              .bytes(RoleListBuilder.wstr(safeText(item.characterName())))
              .bytes(RoleListBuilder.wstr(safeText(item.className())))
              .u32(item.level())
              .u8(0)
              .u16(DELETED_DATE_TIME_TAG16)
              .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
              .u64(0L)
              .toByteArray());
    }
    return ContainerPayload.arrayOf(items, FRIEND_APPLY_INFO_TYPE16);
  }

  private static ContainerPayload encodeBlockingInfos(List<FriendQueries.BlockingRecord> blocking) {
    if (blocking == null || blocking.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), BLOCKING_INFO_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(blocking.size());
    for (FriendQueries.BlockingRecord item : blocking) {
      items.add(
          new PacketWriter()
              .u64(item.oidBlock())
              .u64((long) item.characterId())
              .bytes(RoleListBuilder.wstr(safeText(item.characterName())))
              .bytes(RoleListBuilder.wstr(safeText(item.className())))
              .u32(item.level())
              .bytes(RoleListBuilder.wstr(safeText(item.memo())))
              .toByteArray());
    }
    return ContainerPayload.arrayOf(items, BLOCKING_INFO_TYPE16);
  }

  private static String safeText(String text) {
    return text == null ? "" : text;
  }
}
