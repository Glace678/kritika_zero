/* 【模块职责】验证账号级挚友键对齐、职业名与好友展示字段补齐、只读列表查询及 6 条核心 S2C 实时推送字节。
 * 【上游入口与下游输出】创建临时合成 SQLite，调用 P12WaveRouter、P12FriendMentorService 与 P12SocialService 并用 P12BinaryWireCodec 双向校验。
 * 【线程模型与不变量】单测独立临时库并在 finally 中重置静态回调与关闭批引擎；不修改任何仓库数据库或外部状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改社交好友/挚友逻辑或推送字段后运行本类 main。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.FriendPushBridge;
import org.jfzr.social.community.FriendQueries;

public final class FriendReadPushAndBestFriendRegression {
  private static final long ACCT_ALICE = 5001L;
  private static final long ACCT_BOB = 5002L;
  private static final long ACCT_CASEY = 5003L;
  private static final byte[] EMPTY = new byte[0];

  private record PushedFrame(String scope, long targetId, int opcode, byte[] payload) {}

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final Session alice1 = actor(201, ACCT_ALICE, "Alice");
  private final Session alice2 = actor(204, ACCT_ALICE, "Alice");
  private final Session bob1 = actor(202, ACCT_BOB, "Bob");
  private final Session bob2 = actor(205, ACCT_BOB, "Bob");
  private final Session casey1 = actor(203, ACCT_CASEY, "Casey");
  private final List<PushedFrame> pushed = new CopyOnWriteArrayList<>();
  private final Map<Integer, OnlineCharacterPresence> onlineChars = new HashMap<>();
  private final Map<Long, Boolean> onlineAccounts = new HashMap<>();

  private FriendReadPushAndBestFriendRegression(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, "
          + "Id TEXT, ClassName TEXT)");
      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id, ClassName) VALUES"
          + "(1, 10, 'WARRIOR', '剑魔'), (2, 20, 'ROGUE', ''), (3, 30, 'MAGE', '霜语者')");
      st.execute("INSERT INTO account(id,login) VALUES(5001,'Alice'),(5002,'Bob'),(5003,'Casey')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
          + "(201,5001,0,'Wind',10,50),(204,5001,1,'Breeze',20,42),"
          + "(202,5002,0,'Snow',10,48),(205,5002,1,'Frost',30,40),"
          + "(203,5003,0,'Rain',20,55)");
    }
    dao = new P12WaveStateDao(db);
    installStubCallbacks();
  }

  private void installStubCallbacks() {
    P12SocialService.setSocialPresenceLookup(new SocialPresenceLookup() {
      @Override
      public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
        return Optional.ofNullable(onlineChars.get(characterId));
      }

      @Override
      public boolean isAccountOnline(long accountId) {
        return Boolean.TRUE.equals(onlineAccounts.get(accountId));
      }
    });
    P12SocialService.setSocialPacketPusher(new SocialPacketPusher() {
      @Override
      public void pushToCharacter(int characterId, int opcode, byte[] payload) {
        pushed.add(new PushedFrame("char", characterId, opcode, payload));
      }

      @Override
      public void pushToAccount(long accountId, int opcode, byte[] payload) {
        pushed.add(new PushedFrame("acct", accountId, opcode, payload));
      }
    });
  }

  private static Session actor(int charId, long accountId, String login) {
    Session s = new Session("friend-reg-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.account(login);
    s.playerSerial(charId + 1000);
    return s;
  }

  private void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
    checks.incrementAndGet();
  }

  private static byte[] wide(String s) {
    return RoleListBuilder.wstr(s);
  }

  private static byte[] pair(String a, String b) {
    return new PacketWriter().bytes(wide(a)).bytes(wide(b)).toByteArray();
  }

  private static byte[] target(String acct, long oid) {
    return new PacketWriter().bytes(wide(acct)).u64(oid).toByteArray();
  }

  private static byte[] friendResp(int response, String peer, String self) {
    return new PacketWriter().u32(response).bytes(wide(peer)).bytes(wide(self)).toByteArray();
  }

  private static byte[] bestResp(int accept, long oid, String login) {
    return new PacketWriter().u32(accept).u64(oid).bytes(wide(login)).toByteArray();
  }

  private Map<String, Object> callRoute(Session session, int opcode, byte[] body, boolean expectOk) {
    List<Packet> frames = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), frames::add);
    check(handled && frames.size() == 1, "dispatch failed for 0x" + Integer.toHexString(opcode));
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), frames.getFirst().body());
    boolean ok = ((Number) decoded.get("Result")).intValue() == 0;
    check(ok == expectOk, "unexpected Result for 0x" + Integer.toHexString(opcode) + ": " + decoded);
    return decoded;
  }

  private void testBestFriendCrossCharacter() throws Exception {
    pushed.clear();
    callRoute(alice1, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_BOB), true);
    callRoute(bob1, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(2, ACCT_ALICE, "Alice"), true);

    // 切同账号小号 alice2 修改挚友备注、赠礼、收礼与解绑
    var memoReply = callRoute(alice2, P12FriendMentorService.OP_UPDATE_BEST_MEMO, pair("Bob", "跨角色挚友备注"), true);
    check("跨角色挚友备注".equals(memoReply.get("Memo")), "alt best friend memo mismatch");

    pushed.clear();
    var sendReply = callRoute(alice2, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
    check(((Number) sendReply.get("GiftCount")).intValue() == 1, "alt best gift count expected 1");
    PushedFrame giftPush = findPush("acct", ACCT_BOB, FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT);
    Map<String, Object> giftDecoded =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT, giftPush.payload());
    check("Bob".equals(giftDecoded.get("TargetAccountId"))
        && "Alice".equals(giftDecoded.get("RequesterAccountId"))
        && ((Number) giftDecoded.get("GiftCount")).intValue() == 1,
        "UpdateBestFriendGiftCount payload mismatch: " + giftDecoded);

    // Bob 切小号 bob2 领取礼物，并防重复领取
    callRoute(bob2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("Alice"), true);
    pushed.clear();
    callRoute(bob2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("Alice"), false);
    check(pushed.isEmpty(), "rejected receive must not emit push");

    // 反向赠礼：bob2 发给 Alice，alice2 领取
    callRoute(bob2, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
    callRoute(alice2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("Bob"), true);

    // 存量旧键 best_friend_pending:<peerCharId> 兼容领取
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) "
          + "VALUES(201,'best_friend_pending:202',1,1000)");
    }
    callRoute(alice2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("Bob"), true);

    // alice2 解绑挚友，双方均清空
    var cancelReply = callRoute(alice2, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);
    check("Bob".equals(cancelReply.get("TargetAccountId")), "alt cancel target mismatch");
    callRoute(bob2, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, false);
  }

  private void testBestFriendSoftDeletedAnchorHealing() throws Exception {
    callRoute(alice1, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_BOB), true);
    callRoute(bob1, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(2, ACCT_ALICE, "Alice"), true);
    try {
      // 验证 1（单侧软删）：软删 A1(201) 后切至 A2(204)
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=201");
      }
      try (Connection conn = db.open()) {
        Optional<FriendQueries.BestFriendSnapshot> snap = FriendLedger.findBestFriendSnapshot(conn, ACCT_ALICE);
        check(snap.isPresent()
            && snap.get().targetAccountId() == ACCT_BOB
            && "Bob".equals(snap.get().targetAccountLogin())
            && snap.get().acceptType() == 2,
            "soft-deleted anchor snapshot mismatch: " + snap);
        Optional<FriendQueries.RelationMeta> meta =
            FriendQueries.findRelationMeta(conn, 204, "Bob", "BEST_FRIEND");
        check(meta.isPresent(), "findRelationMeta must resolve soft-deleted best friend anchor");
      }

      var memoReply = callRoute(alice2, P12FriendMentorService.OP_UPDATE_BEST_MEMO, pair("Bob", "软删自愈备注"), true);
      check("软删自愈备注".equals(memoReply.get("Memo")), "soft-deleted anchor memo update mismatch");
      var sendReply = callRoute(alice2, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
      int giftCountAfterSend = ((Number) sendReply.get("GiftCount")).intValue();
      check(giftCountAfterSend >= 1, "soft-deleted anchor send present gift count");
      callRoute(bob2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("Alice"), true);

      // 未解绑前绑定第二位挚友仍受 MAX_BEST_FRIENDS = 1 拒绝
      callRoute(alice2, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Casey", ACCT_CASEY), false);

      // 对端同时软删 B1(202)：双向关系判定、在线通知目标与反向赠礼/收礼仍生效
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=202");
      }
      try (Connection conn = db.open()) {
        Optional<FriendQueries.BestFriendSnapshot> snap = FriendLedger.findBestFriendSnapshot(conn, ACCT_ALICE);
        check(snap.isPresent()
            && snap.get().acceptType() == 2
            && "软删自愈备注".equals(snap.get().memo())
            && snap.get().giftCount() == giftCountAfterSend,
            "dual soft-deleted anchor snapshot mismatch: " + snap);
        FriendQueries.OnlineNotifyTargets notify =
            FriendLedger.listOnlineNotifyTargets(conn, 204, ACCT_ALICE);
        check(notify.bestFriendAccountIds().contains(ACCT_BOB),
            "listOnlineNotifyTargets must keep mutual best friend when anchors are soft-deleted");
      }
      callRoute(bob2, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
      callRoute(alice2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("Bob"), true);

      // 验证 2（解绑与重绑）：A2 解绑成功，快照清空，且可立即绑定新挚友 Casey
      var cancelReply = callRoute(alice2, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);
      check("Bob".equals(cancelReply.get("TargetAccountId")), "soft-deleted anchor cancel target mismatch");
      try (Connection conn = db.open()) {
        check(FriendLedger.findBestFriendSnapshot(conn, ACCT_ALICE).isEmpty(),
            "alice snapshot must be empty after cancel");
        check(FriendLedger.findBestFriendSnapshot(conn, ACCT_BOB).isEmpty(),
            "bob snapshot must be empty after cancel");
      }
      callRoute(alice2, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Casey", ACCT_CASEY), true);
      callRoute(alice2, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);

      // 验证 3（对端软删与拒绝待处理申请）：A1 发起申请后软删 A1，B1 仍可拒绝并清除 A1 残留行
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at=NULL WHERE id IN (201, 202)");
      }
      callRoute(alice1, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_BOB), true);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=201");
      }
      callRoute(bob1, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(0, ACCT_ALICE, "Alice"), true);
      callRoute(bob1, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(0, ACCT_ALICE, "Alice"), false);
      try (Connection conn = db.open(); Statement st = conn.createStatement();
          var rows = st.executeQuery("SELECT count(*) FROM p12_best_friend_relation WHERE character_id=201")) {
        check(rows.next() && rows.getInt(1) == 0, "soft-deleted pending best invite row must be cleared");
      }
      try (Connection conn = db.open()) {
        check(FriendLedger.findBestFriendSnapshot(conn, ACCT_ALICE).isEmpty(),
            "alice snapshot must be empty after bob declined soft-deleted invite");
      }
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET delete_at=NULL WHERE id IN (201, 202)");
        st.execute("DELETE FROM p12_best_friend_relation WHERE character_id IN (201, 202, 204, 205)");
      }
    }
  }

  private void testDisplayFieldsAndPostCommitPushes() throws Exception {
    onlineChars.put(201, new OnlineCharacterPresence(201, "CH-01", "艾尔特里亚1线", "Village_01", 1001, true, 7));
    onlineChars.put(202, new OnlineCharacterPresence(202, "CH-02", "艾尔特里亚2线", "Town_02", 2002, false, 3));
    onlineAccounts.put(ACCT_ALICE, true);
    onlineAccounts.put(ACCT_BOB, true);

    // AddFriend: 校验 ClassName 与 ChangeFriendApplyInfo (28430) 推送
    pushed.clear();
    var addReply = callRoute(alice1, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind"), true);
    check("剑魔".equals(addReply.get("ClassName")), "AddFriend ClassName mismatch: " + addReply);
    PushedFrame applyPush = findPush("char", 202, FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO);
    Map<String, Object> applyDecoded =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO, applyPush.payload());
    check(((Number) applyDecoded.get("ChangeType")).intValue() == 1
        && "Wind".equals(applyDecoded.get("Value1")),
        "ChangeFriendApplyInfo mismatch: " + applyDecoded);

    // ResponseAddFriend (accept): 校验 16 项展示字段与 ChangeFriendInfo (4532) 推送
    pushed.clear();
    var respReply = callRoute(bob1, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
        friendResp(1, "Wind", "Snow"), true);
    check("剑魔".equals(respReply.get("ClassName")), "ResponseAddFriend ClassName mismatch");
    check(Boolean.TRUE.equals(respReply.get("OnLine")), "ResponseAddFriend OnLine expected true");
    check("CH-01".equals(respReply.get("ChannelId")), "ResponseAddFriend ChannelId mismatch");
    check("艾尔特里亚1线".equals(respReply.get("ChannelName")), "ResponseAddFriend ChannelName mismatch");
    check("Village_01".equals(respReply.get("CurrentStageID")), "ResponseAddFriend CurrentStageID mismatch");
    check(Boolean.TRUE.equals(respReply.get("IsParty")), "ResponseAddFriend IsParty expected true");
    check(((Number) respReply.get("PvpGradeNumber")).intValue() == 7, "PvpGradeNumber mismatch");
    check(((Number) respReply.get("LastUpdateDate")).longValue() > 19_000_000_000_000_000L,
        "ResponseAddFriend LastUpdateDate must be Apple micros");
    check(((Number) respReply.get("RankValue1")).longValue() == 0L
        && ((Number) respReply.get("RankValue2")).longValue() == 0L, "RankValue expected 0");
    check(Boolean.FALSE.equals(respReply.get("IsOvercome")), "IsOvercome expected false");

    PushedFrame addFriendPush = findPush("char", 201, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> changeDecoded =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, addFriendPush.payload());
    check("Snow".equals(changeDecoded.get("FriendName"))
        && "Add".equals(changeDecoded.get("ChangeType"))
        && Boolean.TRUE.equals(changeDecoded.get("Value2")),
        "ChangeFriendInfo(Add) mismatch: " + changeDecoded);

    // 备注修改 & 拉黑测试 ClassName（ClassName 为空时回退 Id='ROGUE'）
    callRoute(alice1, P12FriendMentorService.OP_CHANGE_MEMO, pair("Snow", "老战友"), true);
    var blockReply = callRoute(alice1, P12FriendMentorService.OP_ADD_BLOCKING, wide("Rain"), true);
    check("ROGUE".equals(blockReply.get("ClassName")), "Blocking ClassName fallback mismatch: " + blockReply);
    byte[] changeBlockBody = new PacketWriter()
        .bytes(wide("Rain")).bytes(wide("Memo")).bytes(wide("拉黑备注")).toByteArray();
    var changeBlockReply = callRoute(alice1, P12FriendMentorService.OP_CHANGE_BLOCKING, changeBlockBody, true);
    check("ROGUE".equals(changeBlockReply.get("ClassName")), "ChangeBlocking ClassName mismatch");

    // 伪造同意（无待处理申请）不得发送推送
    pushed.clear();
    callRoute(casey1, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND, friendResp(1, "Snow", "Rain"), false);
    check(pushed.isEmpty(), "rejected ResponseAddFriend must not emit push");
  }

  @SuppressWarnings("unchecked")
  private void testReadListsAndOnlineDisconnectPushes() throws Exception {
    // 额外建立待处理好友申请 Casey -> Bob(Snow) 与互为挚友 Alice <-> Bob
    callRoute(casey1, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Rain"), true);
    callRoute(alice1, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_BOB), true);
    callRoute(bob1, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(2, ACCT_ALICE, "Alice"), true);
    callRoute(alice2, P12FriendMentorService.OP_UPDATE_BEST_MEMO, pair("Bob", "在线挚友"), true);

    // 42678 RequestFriendInfos -> 2038 (0x07F6) 真实线协议编码与 Apple 微秒校验
    pushed.clear();
    Map<String, Object> friendOut = new LinkedHashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, 201, alice1, new Packet(P12FriendMentorService.OP_REQ_FRIEND_INFOS, EMPTY), friendOut);
    check(Integer.valueOf(0).equals(friendOut.get("Result")), "42678 Result expected 0");
    ContainerPayload friends = (ContainerPayload) friendOut.get("Friends");
    check(
        friends != null
            && friends.elemType16() == FriendPushBridge.FRIEND_INFO_TYPE16
            && friends.arrayItems().size() == 1,
        "42678 Friends ContainerPayload mismatch");
    Packet friendWire = P12BinaryWireCodec.encodeS2c(2038, friendOut);
    PacketReader friendReader = new PacketReader(friendWire.body());
    check(friendReader.u32() == 0L, "2038 Result expected 0");
    check(friendReader.u16() == 7383 && friendReader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "2038 Friends array header mismatch");
    check(friendReader.u32() == 1L, "2038 Friends array count expected 1");
    check(friendReader.u16() == P12BinaryWireCodec.itemTag16(0)
        && friendReader.u16() == FriendPushBridge.FRIEND_INFO_TYPE16,
        "2038 FriendInfo item header mismatch");
    check(friendReader.u64() == 202L, "2038 FriendInfo OidPlayer expected 202");
    check("Snow".equals(readWide(friendReader)), "2038 FriendInfo CharacterName expected Snow");
    check("CH-02".equals(readWide(friendReader)), "2038 FriendInfo ChannelId expected CH-02");
    check("艾尔特里亚2线".equals(readWide(friendReader)), "2038 FriendInfo ChannelName expected 艾尔特里亚2线");
    check("Town_02".equals(readWide(friendReader)), "2038 FriendInfo CurrentStageID expected Town_02");
    check("剑魔".equals(readWide(friendReader)), "2038 FriendInfo ClassName expected 剑魔");
    check("老战友".equals(readWide(friendReader)), "2038 FriendInfo Memo expected 老战友");
    check(friendReader.u32() == 48L, "2038 FriendInfo Level expected 48");
    check(friendReader.u8() == 1, "2038 FriendInfo OnLine expected true");
    check(friendReader.u8() == 0, "2038 FriendInfo IsParty expected false");
    check(friendReader.u64() == 0L && friendReader.u64() == 0L, "2038 FriendInfo RankValues expected 0");
    check(friendReader.u16() == 25232 && friendReader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "2038 FriendInfo LastUpdateDate header mismatch");
    long friendLastUpdateMicros = friendReader.u64();
    check(friendLastUpdateMicros > 19_000_000_000_000_000L,
        "2038 FriendInfo LastUpdateDate must be Apple micros, got " + friendLastUpdateMicros);
    check(friendReader.u32() == 3L, "2038 FriendInfo PvpGradeNumber expected 3");
    check(friendReader.u64() == 0L, "2038 FriendInfo OidFriend_Present_Send expected 0");
    check(friendReader.u16() == 26403 && friendReader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "2038 FriendInfo PresentSendDateTime header mismatch");
    check(friendReader.u64() == 0L, "2038 FriendInfo PresentSendDateTime expected 0");
    check(friendReader.u64() == 0L && friendReader.u8() == 0,
        "2038 FriendInfo tail mismatch");
    check(friendReader.u16() == 61449 && friendReader.u16() == 30264,
        "2038 MyRankInfo struct header mismatch");
    check(friendReader.u64() == 0L && friendReader.u64() == 0L, "2038 MyRankInfo values expected 0");
    check(friendReader.u16() == 25232 && friendReader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG
        && friendReader.u64() == 0L && friendReader.remaining() == 0,
        "2038 MyRankInfo tail mismatch");

    // 6147 RequestFriendApplyInfos -> 21743 (0x54EF) (Bob 收到 Casey 的申请)
    Map<String, Object> applyOut = new LinkedHashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, 202, bob1, new Packet(P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS, EMPTY), applyOut);
    ContainerPayload received = (ContainerPayload) applyOut.get("ReceivedRequests");
    check(
        received != null
            && received.elemType16() == FriendPushBridge.FRIEND_APPLY_INFO_TYPE16
            && received.arrayItems().size() == 1,
        "6147 ReceivedRequests ContainerPayload mismatch");
    Packet applyWire = P12BinaryWireCodec.encodeS2c(21743, applyOut);
    PacketReader applyReader = new PacketReader(applyWire.body());
    check(applyReader.u32() == 0L, "21743 Result expected 0");
    check(applyReader.u16() == 59230 && applyReader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG
        && applyReader.u32() == 0L, "21743 SentRequests expected empty");
    check(applyReader.u16() == 20711 && applyReader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG
        && applyReader.u32() == 1L, "21743 ReceivedRequests count expected 1");
    check(applyReader.u16() == P12BinaryWireCodec.itemTag16(0)
        && applyReader.u16() == FriendPushBridge.FRIEND_APPLY_INFO_TYPE16,
        "21743 FriendApplyInfo header mismatch");
    check(applyReader.u64() > 0L && applyReader.u64() == ACCT_CASEY && applyReader.u64() == 203L,
        "21743 FriendApplyInfo ids mismatch");
    check("Rain".equals(readWide(applyReader)) && "ROGUE".equals(readWide(applyReader))
        && applyReader.u32() == 55L && applyReader.u8() == 0,
        "21743 FriendApplyInfo fields mismatch");
    check(applyReader.u16() == 42008 && applyReader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG
        && applyReader.u64() == 0L && applyReader.remaining() == 0,
        "21743 FriendApplyInfo DeletedDateTime tail mismatch");

    // 9255 RequestBlockingList -> 23943 (0x5D87) (Alice 黑名单含 Rain)
    Map<String, Object> blockOut = new LinkedHashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, 201, alice1, new Packet(P12FriendMentorService.OP_REQ_BLOCKING_LIST, EMPTY), blockOut);
    ContainerPayload blocks = (ContainerPayload) blockOut.get("BlockingLists");
    check(
        blocks != null
            && blocks.elemType16() == FriendPushBridge.BLOCKING_INFO_TYPE16
            && blocks.arrayItems().size() == 1,
        "9255 BlockingLists ContainerPayload mismatch");
    Packet blockWire = P12BinaryWireCodec.encodeS2c(23943, blockOut);
    PacketReader blockReader = new PacketReader(blockWire.body());
    check(blockReader.u32() == 0L, "23943 Result expected 0");
    check(blockReader.u16() == 34785 && blockReader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG
        && blockReader.u32() == 1L, "23943 BlockingLists count expected 1");
    check(blockReader.u16() == P12BinaryWireCodec.itemTag16(0)
        && blockReader.u16() == FriendPushBridge.BLOCKING_INFO_TYPE16,
        "23943 BlockingInfo header mismatch");
    check(blockReader.u64() > 0L && blockReader.u64() == 203L, "23943 BlockingInfo ids mismatch");
    check("Rain".equals(readWide(blockReader)) && "ROGUE".equals(readWide(blockReader))
        && blockReader.u32() == 55L && "拉黑备注".equals(readWide(blockReader))
        && blockReader.remaining() == 0,
        "23943 BlockingInfo fields mismatch");

    // onCharacterOnline: 验证 40550 InitFriend, 21816 BestFriendList, 4532 ChangeFriendInfo, 65135 UpdateBestFriendOnLine
    pushed.clear();
    P12SocialService.onCharacterOnline(dao, alice1);
    PushedFrame initPush = findPush("char", 201, FriendPushBridge.OP_S2C_INIT_FRIEND);
    Map<String, Object> initDec =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_INIT_FRIEND, initPush.payload());
    check("Snow".equals(initDec.get("CharacterName"))
        && "CH-02".equals(initDec.get("ChannelId"))
        && ((Number) initDec.get("CurrentStageHash")).intValue() == 2002
        && Boolean.TRUE.equals(initDec.get("OnLine")),
        "InitFriend(40550) mismatch: " + initDec);

    PushedFrame bestPush = findPush("char", 201, FriendPushBridge.OP_S2C_BEST_FRIEND_LIST);
    Map<String, Object> bestDec =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_BEST_FRIEND_LIST, bestPush.payload());
    check(((Number) bestDec.get("Result")).intValue() == 0
        && ((Number) bestDec.get("OidAccount")).longValue() == ACCT_BOB
        && "Bob".equals(bestDec.get("AccountId"))
        && ((Number) bestDec.get("AcceptType")).intValue() == 2
        && "在线挚友".equals(bestDec.get("Memo"))
        && Boolean.TRUE.equals(bestDec.get("IsOnLine")),
        "BestFriendList(21816) mismatch: " + bestDec);

    PushedFrame peerOnlinePush = findPush("char", 202, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> peerOnlineDec =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, peerOnlinePush.payload());
    check("Wind".equals(peerOnlineDec.get("FriendName"))
        && "OnLine".equals(peerOnlineDec.get("ChangeType"))
        && Boolean.TRUE.equals(peerOnlineDec.get("Value2")),
        "ChangeFriendInfo(OnLine=true) mismatch: " + peerOnlineDec);

    PushedFrame bestOnlinePush = findPush("acct", ACCT_BOB, FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE);
    Map<String, Object> bestOnlineDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE, bestOnlinePush.payload());
    check("Alice".equals(bestOnlineDec.get("TargetAccountId"))
        && Boolean.TRUE.equals(bestOnlineDec.get("IsOnLine")),
        "UpdateBestFriendOnLine(true) mismatch: " + bestOnlineDec);

    // onCharacterDisconnect: 验证 4532 ChangeFriendInfo(OnLine=false) 与 65135 UpdateBestFriendOnLine(false)
    pushed.clear();
    P12SocialService.onCharacterDisconnect(db, 201L);
    PushedFrame peerOffPush = findPush("char", 202, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> peerOffDec =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, peerOffPush.payload());
    check("Wind".equals(peerOffDec.get("FriendName"))
        && "OnLine".equals(peerOffDec.get("ChangeType"))
        && Boolean.FALSE.equals(peerOffDec.get("Value2")),
        "ChangeFriendInfo(OnLine=false) mismatch: " + peerOffDec);

    PushedFrame bestOffPush = findPush("acct", ACCT_BOB, FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE);
    Map<String, Object> bestOffDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE, bestOffPush.payload());
    check("Alice".equals(bestOffDec.get("TargetAccountId"))
        && Boolean.FALSE.equals(bestOffDec.get("IsOnLine")),
        "UpdateBestFriendOnLine(false) mismatch: " + bestOffDec);

    // DeleteFriend 触发 ChangeFriendInfo(Delete)
    pushed.clear();
    callRoute(alice1, P12FriendMentorService.OP_DELETE_FRIEND, pair("Snow", "Wind"), true);
    PushedFrame delPush = findPush("char", 202, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> delDec =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, delPush.payload());
    check("Wind".equals(delDec.get("FriendName"))
        && "Delete".equals(delDec.get("ChangeType"))
        && Boolean.FALSE.equals(delDec.get("Value2")),
        "ChangeFriendInfo(Delete) mismatch: " + delDec);
  }

  private static String readWide(PacketReader reader) {
    int count = reader.u16();
    if (count == 0) {
      return "";
    }
    byte[] raw = reader.bytes(count * 2);
    int len = count;
    if (len > 0 && raw[(len - 1) * 2] == 0 && raw[(len - 1) * 2 + 1] == 0) {
      len--;
    }
    return new String(raw, 0, len * 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private void testMissingClassInfoFallback() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DROP TABLE ClassInfo");
    }
    var addReply = callRoute(bob1, P12FriendMentorService.OP_ADD_FRIEND, pair("Wind", "Snow"), true);
    check("".equals(addReply.get("ClassName")), "missing ClassInfo must fallback to empty string");
  }

  private void verifyFriendInfosWire(
      byte[] body, String expectedName, String expectedMemo, boolean expectedOnline) {
    PacketReader r = new PacketReader(body);
    check(r.u32() == 0L, "0x07F6 Result expected 0");
    check(r.u16() == 7383 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x07F6 Friends header");
    check(r.u32() == 1L, "0x07F6 Friends count expected 1");
    check(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == FriendPushBridge.FRIEND_INFO_TYPE16, "0x07F6 FriendInfo item header");
    r.u64(); // OidPlayer
    check(expectedName.equals(readWstr(r)), "0x07F6 CharacterName mismatch");
    readWstr(r); // ChannelId
    readWstr(r); // ChannelName
    readWstr(r); // CurrentStageID
    readWstr(r); // ClassName
    check(expectedMemo.equals(readWstr(r)), "0x07F6 Memo mismatch");
    r.u32(); // Level
    check((r.u8() == 1) == expectedOnline, "0x07F6 OnLine mismatch");
    r.u8(); // IsParty
    r.u64(); // RankValue1
    r.u64(); // RankValue2
    check(r.u16() == 25232 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x07F6 LastUpdateDate tag");
    long lastUpdate = r.u64();
    check(lastUpdate > 10_000_000_000_000_000L, "0x07F6 LastUpdateDate must be Apple micros: " + lastUpdate);
    r.u32(); // PvpGradeNumber
    r.u64(); // OidFriend_Present_Send
    check(r.u16() == 26403 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x07F6 PresentSendDateTime tag");
    r.u64(); // PresentSendDateTime
    r.u64(); // OidFriend_Present_Receive
    r.u8(); // IsOvercome
    check(r.u16() == 61449 && r.u16() == 30264, "0x07F6 MyRankInfo struct_hdr");
    r.u64(); // RankValue1
    r.u64(); // RankValue2
    check(r.u16() == 25232 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x07F6 MyRankInfo date tag");
    r.u64(); // MyRankInfo.LastUpdateDate
    check(r.remaining() == 0, "0x07F6 unread bytes: " + r.remaining());
  }

  private void verifyFriendApplyInfosWire(
      byte[] body, int expectedSent, int expectedReceived, String expectedName, String expectedClass) {
    PacketReader r = new PacketReader(body);
    check(r.u32() == 0L, "0x54EF Result expected 0");
    check(r.u16() == 59230 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x54EF SentRequests header");
    check(r.u32() == expectedSent, "0x54EF SentRequests count mismatch");
    check(r.u16() == 20711 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x54EF ReceivedRequests header");
    check(r.u32() == expectedReceived, "0x54EF ReceivedRequests count mismatch");
    for (int i = 0; i < expectedReceived; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i)
          && r.u16() == FriendPushBridge.FRIEND_APPLY_INFO_TYPE16, "0x54EF FriendApplyInfo header");
      r.u64(); // OidFriend_Apply
      r.u64(); // OidAccount
      r.u64(); // OidPlayer
      check(expectedName.equals(readWstr(r)), "0x54EF CharacterName mismatch");
      check(expectedClass.equals(readWstr(r)), "0x54EF ClassName mismatch");
      r.u32(); // Level
      r.u8(); // IsOvercome
      check(r.u16() == 42008 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x54EF DeletedDateTime tag");
      r.u64(); // DeletedDateTime
    }
    check(r.remaining() == 0, "0x54EF unread bytes: " + r.remaining());
  }

  private void verifyBlockingListWire(byte[] body, String expectedName, String expectedMemo) {
    PacketReader r = new PacketReader(body);
    check(r.u32() == 0L, "0x5D87 Result expected 0");
    check(r.u16() == 34785 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x5D87 BlockingLists header");
    check(r.u32() == 1L, "0x5D87 BlockingLists count expected 1");
    check(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == FriendPushBridge.BLOCKING_INFO_TYPE16, "0x5D87 BlockingInfo header");
    r.u64(); // OidFriend_Block
    r.u64(); // OidPlayer
    check(expectedName.equals(readWstr(r)), "0x5D87 CharacterName mismatch");
    readWstr(r); // ClassName
    r.u32(); // Level
    check(expectedMemo.equals(readWstr(r)), "0x5D87 Memo mismatch");
    check(r.remaining() == 0, "0x5D87 unread bytes: " + r.remaining());
  }

  private static String readWstr(PacketReader r) {
    int codeUnits = r.u16();
    byte[] raw = r.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private PushedFrame findPush(String scope, long targetId, int opcode) {
    for (PushedFrame frame : pushed) {
      if (scope.equals(frame.scope()) && targetId == frame.targetId() && opcode == frame.opcode()) {
        return frame;
      }
    }
    throw new AssertionError("missing push scope=" + scope + " target=" + targetId
        + " op=" + opcode + " actual=" + pushed.size());
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("friend-read-push-reg-");
    Database db = new Database(dir.resolve("synthetic.db").toString());
    try {
      FriendReadPushAndBestFriendRegression suite = new FriendReadPushAndBestFriendRegression(db);
      suite.testBestFriendCrossCharacter();
      suite.testBestFriendSoftDeletedAnchorHealing();
      suite.testDisplayFieldsAndPostCommitPushes();
      suite.testReadListsAndOnlineDisconnectPushes();
      suite.testMissingClassInfoFallback();
      System.out.println("PASS: FriendReadPushAndBestFriendRegression assertions="
          + suite.checks.get());
    } finally {
      P12SocialService.setSocialPresenceLookup(null);
      P12SocialService.setSocialPacketPusher(null);
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Set<Path> cleanup = Set.of(
          dir.resolve("synthetic.db"),
          dir.resolve("synthetic.db-wal"),
          dir.resolve("synthetic.db-shm"));
      for (Path p : cleanup) {
        Files.deleteIfExists(p);
      }
      Files.deleteIfExists(dir);
    }
  }
}
