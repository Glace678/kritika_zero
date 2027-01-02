/* 【模块职责】独立回归验证 L009 好友三查编码、Apple 微秒、在线态填充、社交推送装配与 0x3BF5 分片推送。
 * 【上游入口与下游输出】创建临时合成 SQLite，验证 L009FriendQueryHandler、L009FriendQueryCodec、L009SocialPushBootstrap 与 L009BlockListPartialPusher。
 * 【线程模型与不变量】独立临时库与 SessionManager；finally 中重置静态回调、系统属性并清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 expansion/l009 下任意类后编译并运行本类 main 核验所有断言。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l009.L009BlockListPartialPusher;
import org.jfzr.expansion.l009.L009BlockListPartialPusher.DecodedBlockListChunk;
import org.jfzr.expansion.l009.L009FriendQueryCodec;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedBlockingList;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedFriendApplyInfos;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedFriendEntry;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedFriendInfos;
import org.jfzr.expansion.l009.L009FriendQueryHandler;
import org.jfzr.expansion.l009.L009SocialPushBootstrap;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.social.community.FriendPushBridge;

public final class L009FriendQueriesAndPushTest {
  private static final byte[] EMPTY = new byte[0];
  private static final long ACCT_ALICE = 7001L;
  private static final long ACCT_BOB = 7002L;
  private static final long ACCT_CASEY = 7003L;
  private static final long ACCT_DANA = 7004L;

  private record DeliveredPacket(int charId, long accountId, int opcode, byte[] body) {}

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final SessionManager sessions = new SessionManager();
  private final List<DeliveredPacket> delivered = new CopyOnWriteArrayList<>();
  private final Session alice = makeSession(301, ACCT_ALICE, "Alice", "Village_01");
  private final Session bob = makeSession(302, ACCT_BOB, "Bob", "Town_02");
  private final Session casey = makeSession(303, ACCT_CASEY, "Casey", "Village_03");
  private final Session dana = makeSession(304, ACCT_DANA, "Dana", "");

  private L009FriendQueriesAndPushTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    seedBaseCharacters();
    this.dao = new P12WaveStateDao(db);
    try (Connection conn = db.open()) {
      this.dao.ensureSchema(conn);
    }
    sessions.add(alice);
    sessions.add(bob);
    sessions.add(casey);
  }

  private void seedBaseCharacters() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, "
          + "Id TEXT, ClassName TEXT)");
      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id, ClassName) VALUES"
          + "(1, 10, 'WARRIOR', '剑魔'), (2, 20, 'ROGUE', '风舞星'), (3, 30, 'MAGE', '霜语者')");
      st.execute("INSERT INTO account(id,login) VALUES"
          + "(7001,'Alice'),(7002,'Bob'),(7003,'Casey'),(7004,'Dana')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
          + "(301,7001,0,'Wind',10,65),(302,7002,0,'Snow',20,62),"
          + "(303,7003,0,'Rain',30,58),(304,7004,0,'Cloud',10,51)");
    }
  }

  private static Session makeSession(int charId, long accountId, String login, String stage) {
    Session session = new Session("l009-s-" + charId, null, Stage.GAME);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(login);
    session.currentStage(stage);
    session.playerSerial(charId + 2000);
    return session;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private void installBootstrap() {
    boolean installed =
        L009SocialPushBootstrap.install(
            sessions,
            (session, packet) ->
                delivered.add(
                    new DeliveredPacket(
                        session.characterId(),
                        session.accountId(),
                        packet.opcode(),
                        packet.body())),
            session -> {
              boolean isBob = session.characterId() == 302;
              return new OnlineCharacterPresence(
                  session.characterId(),
                  isBob ? "CH-02" : "CH-01",
                  isBob ? "艾尔特里亚2线" : "艾尔特里亚1线",
                  session.currentStage(),
                  isBob ? 2002 : 1001,
                  isBob,
                  isBob ? 9 : 4);
            });
    check(installed, "L009SocialPushBootstrap.install expected true");
    check(P12SocialService.hasSocialPacketPusher(), "hasSocialPacketPusher expected true");
  }

  private void testThreeQueriesAndAppleMicros() throws Exception {
    long friendEpochMs = 1_735_689_600_123L;
    long expectedAppleMicros =
        LoginProtocolCodec.appleMicroseconds(
            LocalDateTime.ofInstant(Instant.ofEpochMilli(friendEpochMs), ZoneOffset.UTC));
    check(
        L009FriendQueryCodec.toAppleMicros(friendEpochMs) == expectedAppleMicros,
        "Apple micros formula mismatch");
    check(expectedAppleMicros > friendEpochMs * 1000L, "Apple micros must include 1400->1970 offset");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      // Alice(301, Wind) <-> Bob(302, Snow) 双向好友
      st.execute("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) VALUES"
          + "(301,'Snow','FRIEND','战友备注'," + friendEpochMs + "),"
          + "(302,'Wind','FRIEND',''," + friendEpochMs + ")");
      // Alice(301) -> Dana(304, Cloud) 发出待审申请；Casey(303, Rain) -> Alice(301, Wind) 收到待审申请
      st.execute("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) VALUES"
          + "(301,'Cloud','FRIEND',''," + (friendEpochMs + 1000L) + "),"
          + "(303,'Wind','FRIEND',''," + (friendEpochMs + 2000L) + ")");
      // Alice(301) 拉黑 Dana(304, Cloud) 与 Casey(303, Rain) 备查（仅拉黑 Rain 保持 Cloud 为发出申请）
      st.execute("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) VALUES"
          + "(301,'Rain','BLOCKED','屏蔽备注'," + (friendEpochMs + 3000L) + ")");
    }

    // (a)(b) 0xA6B6 -> 0x07F6: 非空二进制数组、Apple 微秒、MyRankInfo、实时在线状态
    Packet friendReply =
        L009FriendQueryHandler.query(
            dao, alice, new Packet(L009FriendQueryHandler.OP_REQ_FRIEND_INFOS, EMPTY));
    check(friendReply.opcode() == L009FriendQueryCodec.OP_S2C_FRIEND_INFOS, "0x07F6 opcode mismatch");
    check(friendReply.body().length > 0, "0x07F6 body must be non-empty");
    DecodedFriendInfos decodedFriends = L009FriendQueryCodec.decodeFriendInfos(friendReply.body());
    check(decodedFriends.result() == 0, "0x07F6 result expected 0");
    check(decodedFriends.friends().size() == 1, "0x07F6 friends size expected 1");
    DecodedFriendEntry snow = decodedFriends.friends().getFirst();
    check(snow.oidPlayer() == 302L && "Snow".equals(snow.characterName()), "friend identity mismatch");
    check("风舞星".equals(snow.className()) && "战友备注".equals(snow.memo()), "friend class/memo mismatch");
    check(snow.online() && snow.inParty(), "online friend must have OnLine=true and IsParty=true");
    check("CH-02".equals(snow.channelId()) && "艾尔特里亚2线".equals(snow.channelName()),
        "online friend channel info mismatch");
    check("Town_02".equals(snow.currentStageId()) && snow.pvpGradeNumber() == 9,
        "online friend stage/pvp mismatch");
    check(snow.lastUpdateDateMicros() == expectedAppleMicros,
        "LastUpdateDate expected Apple micros=" + expectedAppleMicros
            + " actual=" + snow.lastUpdateDateMicros());
    check(decodedFriends.myRankInfo() != null
        && decodedFriends.myRankInfo().lastUpdateDateMicros() == expectedAppleMicros,
        "MyRankInfo missing or timestamp mismatch");

    // (a) 0x1803 -> 0x54EF: 发出与收到申请非空数组
    Packet applyReply =
        L009FriendQueryHandler.query(
            dao, alice, new Packet(L009FriendQueryHandler.OP_REQ_FRIEND_APPLY_INFOS, EMPTY));
    check(applyReply.opcode() == L009FriendQueryCodec.OP_S2C_FRIEND_APPLY_INFOS,
        "0x54EF opcode mismatch");
    DecodedFriendApplyInfos decodedApplies =
        L009FriendQueryCodec.decodeFriendApplyInfos(applyReply.body());
    check(decodedApplies.result() == 0, "0x54EF result expected 0");
    check(decodedApplies.sentRequests().size() == 1
        && "Cloud".equals(decodedApplies.sentRequests().getFirst().characterName()),
        "0x54EF SentRequests mismatch: " + decodedApplies.sentRequests());
    check(decodedApplies.receivedRequests().size() == 1
        && "Rain".equals(decodedApplies.receivedRequests().getFirst().characterName())
        && "霜语者".equals(decodedApplies.receivedRequests().getFirst().className()),
        "0x54EF ReceivedRequests mismatch: " + decodedApplies.receivedRequests());

    // (a) 0x2427 -> 0x5D87: 黑名单非空数组
    Packet blockReply =
        L009FriendQueryHandler.query(
            dao, alice, new Packet(L009FriendQueryHandler.OP_REQ_BLOCKING_LIST, EMPTY));
    check(blockReply.opcode() == L009FriendQueryCodec.OP_S2C_BLOCKING_LIST,
        "0x5D87 opcode mismatch");
    DecodedBlockingList decodedBlocks = L009FriendQueryCodec.decodeBlockingList(blockReply.body());
    check(decodedBlocks.result() == 0 && decodedBlocks.blockingLists().size() == 1,
        "0x5D87 BlockingLists size expected 1");
    check("Rain".equals(decodedBlocks.blockingLists().getFirst().characterName())
        && "屏蔽备注".equals(decodedBlocks.blockingLists().getFirst().memo()),
        "0x5D87 entry mismatch");

    // 校验多余字节与伪造会话归属（防 IDOR）被拒绝
    expectRejected(
        () -> L009FriendQueryHandler.query(
            dao, alice, new Packet(L009FriendQueryHandler.OP_REQ_FRIEND_INFOS, new byte[] {1})),
        "extra request bytes must be rejected");
    Session forged = makeSession(302, ACCT_ALICE, "Alice", "Village_01");
    expectRejected(
        () -> L009FriendQueryHandler.query(
            dao, forged, new Packet(L009FriendQueryHandler.OP_REQ_FRIEND_INFOS, EMPTY)),
        "cross-account forged characterId must be rejected");
  }

  private void testPushBootstrapLifecycle() throws Exception {
    // (c) 上线通知 -> 捕获 Bob 收到的 0x11B4 (4532 ChangeFriendInfo OnLine=true)
    delivered.clear();
    L009SocialPushBootstrap.onCharacterOnline(dao, alice);
    DeliveredPacket onlinePush =
        findDelivered(302, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> onlineDec =
        P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, onlinePush.body());
    check("Wind".equals(onlineDec.get("FriendName"))
        && "OnLine".equals(onlineDec.get("ChangeType"))
        && Boolean.TRUE.equals(onlineDec.get("Value2")),
        "online 0x11B4 mismatch: " + onlineDec);

    // (c) 新增好友申请 (Bob -> Casey) -> 捕获 Casey 收到的 0x6F0E (28430 ChangeFriendApplyInfo)
    delivered.clear();
    byte[] addBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("Rain"))
            .bytes(RoleListBuilder.wstr("Snow"))
            .toByteArray();
    List<Packet> replies = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db, bob, new Packet(P12FriendMentorService.OP_ADD_FRIEND, addBody), replies::add);
    check(handled && replies.size() == 1, "AddFriend dispatch failed");
    DeliveredPacket applyPush =
        findDelivered(303, FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO);
    Map<String, Object> applyDec =
        P12BinaryWireCodec.decodeS2c(
            FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO, applyPush.body());
    check(((Number) applyDec.get("ChangeType")).intValue() == 1
        && "Snow".equals(applyDec.get("Value1")),
        "apply 0x6F0E mismatch: " + applyDec);

    // (c) 下线通知 -> 捕获 Bob 收到的 0x11B4 (4532 ChangeFriendInfo OnLine=false)
    delivered.clear();
    P12SocialService.onCharacterDisconnect(db, 301L);
    DeliveredPacket offlinePush =
        findDelivered(302, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> offlineDec =
        P12BinaryWireCodec.decodeS2c(
            FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, offlinePush.body());
    check("Wind".equals(offlineDec.get("FriendName"))
        && "OnLine".equals(offlineDec.get("ChangeType"))
        && Boolean.FALSE.equals(offlineDec.get("Value2")),
        "offline 0x11B4 mismatch: " + offlineDec);
  }

  private void testBlockListPartialPush120() throws Exception {
    // 写入 120 条真实黑名单记录给 Dana(304)，并将 Dana 加入在线会话
    sessions.add(dana);
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement insertAcct =
              conn.prepareStatement("INSERT INTO account(id,login) VALUES(?,?)");
          PreparedStatement insertChar =
              conn.prepareStatement(
                  "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) "
                      + "VALUES(?,?,0,?,10,?)");
          PreparedStatement insertBlock =
              conn.prepareStatement(
                  "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
                      + "VALUES(304,?,'BLOCKED',?,?)")) {
        long baseTime = 1_735_700_000_000L;
        for (int i = 1; i <= 120; i++) {
          long acctId = 8000L + i;
          int charId = 1000 + i;
          String name = String.format("Blocked_%03d", i);
          insertAcct.setLong(1, acctId);
          insertAcct.setString(2, "BlkAcct_" + i);
          insertAcct.addBatch();
          insertChar.setInt(1, charId);
          insertChar.setLong(2, acctId);
          insertChar.setString(3, name);
          insertChar.setInt(4, 20 + (i % 40));
          insertChar.addBatch();
          insertBlock.setString(1, name);
          insertBlock.setString(2, "原因#" + i);
          insertBlock.setLong(3, baseTime + i);
          insertBlock.addBatch();
        }
        insertAcct.executeBatch();
        insertChar.executeBatch();
        insertBlock.executeBatch();
        conn.commit();
      }
    }

    // (d) 默认每片 50 条 -> 120 条应分为 3 包 (50 + 50 + 20)
    delivered.clear();
    int chunkCount = L009BlockListPartialPusher.pushAllForCharacter(dao, dana);
    check(chunkCount == 3, "expected 3 chunks for 120 blocks, actual=" + chunkCount);

    List<DeliveredPacket> chunks =
        delivered.stream()
            .filter(
                p ->
                    p.charId() == 304
                        && p.opcode()
                            == L009BlockListPartialPusher.OP_S2C_PARTIAL_LIST_BLOCK_REQUEST_INFO)
            .toList();
    check(chunks.size() == 3, "expected 3 delivered 0x3BF5 frames, actual=" + chunks.size());

    Map<String, String> allDecoded = new HashMap<>();
    int[] expectedSizes = {50, 50, 20};
    for (int i = 0; i < chunks.size(); i++) {
      DecodedBlockListChunk decoded = L009BlockListPartialPusher.decodeChunk(chunks.get(i).body());
      check("Dana".equals(decoded.accountId()), "chunk AccountId mismatch: " + decoded.accountId());
      check("Cloud".equals(decoded.playerId()), "chunk PlayerId mismatch: " + decoded.playerId());
      check(
          decoded.entries().size() == expectedSizes[i],
          "chunk " + i + " size expected " + expectedSizes[i] + " actual=" + decoded.entries().size());
      decoded.entries().forEach((k, v) -> allDecoded.put(k, v.memo()));
    }
    check(allDecoded.size() == 120, "total unique decoded block entries expected 120");
    check("原因#1".equals(allDecoded.get("Blocked_001"))
        && "原因#120".equals(allDecoded.get("Blocked_120")),
        "boundary block memo mismatch");

    // 核验 -Djfzr.l009.enabled=false 一键回滚旁路
    System.setProperty("jfzr.l009.enabled", "false");
    try {
      check(!L009FriendQueryHandler.isEnabled(), "l009 flag expected false");
      check(L009BlockListPartialPusher.pushAllForCharacter(dao, dana) == 0,
          "disabled pusher must emit 0 chunks");
    } finally {
      System.clearProperty("jfzr.l009.enabled");
    }
  }

  private void testCodecAndPartialPusherHardening() {
    // 1) 超大 / 负数 count 畸形帧在 0x07F6 / 0x54EF / 0x5D87 / 0x3BF5 均安全拒绝
    int[] badCounts = {0x7FFF_FFFF, 0x8000_0000, -1, L009FriendQueryCodec.MAX_DECODE_ENTRIES + 1, 10};
    for (int badCount : badCounts) {
      byte[] badFriends =
          new PacketWriter()
              .u32(0)
              .u16(L009FriendQueryCodec.TAG_FRIENDS)
              .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
              .u32(badCount)
              .toByteArray();
      expectIllegalArgument(
          () -> L009FriendQueryCodec.decodeFriendInfos(badFriends),
          "0x07F6 malformed count=" + badCount + " must throw IllegalArgumentException");

      byte[] badApplies =
          new PacketWriter()
              .u32(0)
              .u16(L009FriendQueryCodec.TAG_SENT_REQUESTS)
              .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
              .u32(badCount)
              .toByteArray();
      expectIllegalArgument(
          () -> L009FriendQueryCodec.decodeFriendApplyInfos(badApplies),
          "0x54EF malformed count=" + badCount + " must throw IllegalArgumentException");

      byte[] badBlocks =
          new PacketWriter()
              .u32(0)
              .u16(L009FriendQueryCodec.TAG_BLOCKING_LISTS)
              .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
              .u32(badCount)
              .toByteArray();
      expectIllegalArgument(
          () -> L009FriendQueryCodec.decodeBlockingList(badBlocks),
          "0x5D87 malformed count=" + badCount + " must throw IllegalArgumentException");

      byte[] badPartial =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("Dana"))
              .bytes(RoleListBuilder.wstr("Cloud"))
              .u16(L009BlockListPartialPusher.TAG_BLOCK_REQUEST)
              .u16(L009BlockListPartialPusher.TYPE_BLOCK_REQUEST)
              .u16(L009BlockListPartialPusher.TAG_LIST_MAP)
              .u16(P12BinaryWireCodec.MAP_TYPE_TAG)
              .u32(badCount)
              .toByteArray();
      expectIllegalArgument(
          () -> L009BlockListPartialPusher.decodeChunk(badPartial),
          "0x3BF5 malformed count=" + badCount + " must throw IllegalArgumentException");
    }

    // 2) 0x3BF5 空黑名单 (count = 0) 必须合法通过
    byte[] emptyPartial =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("Dana"))
            .bytes(RoleListBuilder.wstr("Cloud"))
            .u16(L009BlockListPartialPusher.TAG_BLOCK_REQUEST)
            .u16(L009BlockListPartialPusher.TYPE_BLOCK_REQUEST)
            .u16(L009BlockListPartialPusher.TAG_LIST_MAP)
            .u16(P12BinaryWireCodec.MAP_TYPE_TAG)
            .u32(0)
            .toByteArray();
    DecodedBlockListChunk emptyDecoded = L009BlockListPartialPusher.decodeChunk(emptyPartial);
    check(
        "Dana".equals(emptyDecoded.accountId())
            && "Cloud".equals(emptyDecoded.playerId())
            && emptyDecoded.entries().isEmpty(),
        "0x3BF5 empty block list (count=0) must decode cleanly");

    // 3) readWideString 拒绝内嵌 NUL (\u0000)
    byte[] embeddedNulWstr =
        new PacketWriter()
            .u16(4)
            .u16('A')
            .u16(0)
            .u16('B')
            .u16(0)
            .toByteArray();
    expectIllegalArgument(
        () -> L009FriendQueryCodec.readWideString(new PacketReader(embeddedNulWstr)),
        "readWideString must reject embedded NUL");

    // 4) 非法布尔值 2 在 0x07F6 与 0x54EF 必须抛出 IllegalArgumentException
    byte[] invalidBoolFriend =
        new PacketWriter()
            .u32(0)
            .u16(L009FriendQueryCodec.TAG_FRIENDS)
            .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
            .u32(1)
            .u16(P12BinaryWireCodec.itemTag16(0))
            .u16(L009FriendQueryCodec.TYPE_FRIEND_INFO)
            .u64(302L)
            .bytes(RoleListBuilder.wstr("Snow"))
            .bytes(RoleListBuilder.wstr(""))
            .bytes(RoleListBuilder.wstr(""))
            .bytes(RoleListBuilder.wstr(""))
            .bytes(RoleListBuilder.wstr("ROGUE"))
            .bytes(RoleListBuilder.wstr(""))
            .u32(60)
            .u8(2) // 非法 online 布尔值
            .u8(0)
            .u64(0L)
            .u64(0L)
            .u16(L009FriendQueryCodec.TAG_LAST_UPDATE_DATE)
            .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
            .u64(0L)
            .u32(0)
            .u64(0L)
            .u16(L009FriendQueryCodec.TAG_PRESENT_SEND_DATETIME)
            .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
            .u64(0L)
            .u64(0L)
            .u8(0)
            .u16(L009FriendQueryCodec.TAG_MY_RANK_INFO)
            .u16(L009FriendQueryCodec.TYPE_RANK_INFO)
            .u64(0L)
            .u64(0L)
            .u16(L009FriendQueryCodec.TAG_LAST_UPDATE_DATE)
            .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
            .u64(0L)
            .toByteArray();
    expectIllegalArgument(
        () -> L009FriendQueryCodec.decodeFriendInfos(invalidBoolFriend),
        "0x07F6 boolean byte=2 must throw IllegalArgumentException");

    byte[] invalidBoolApply =
        new PacketWriter()
            .u32(0)
            .u16(L009FriendQueryCodec.TAG_SENT_REQUESTS)
            .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
            .u32(1)
            .u16(P12BinaryWireCodec.itemTag16(0))
            .u16(L009FriendQueryCodec.TYPE_FRIEND_APPLY_INFO)
            .u64(1L)
            .u64(7004L)
            .u64(304L)
            .bytes(RoleListBuilder.wstr("Cloud"))
            .bytes(RoleListBuilder.wstr("WARRIOR"))
            .u32(51)
            .u8(2) // 非法 overcome 布尔值
            .u16(L009FriendQueryCodec.TAG_DELETED_DATETIME)
            .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
            .u64(0L)
            .u16(L009FriendQueryCodec.TAG_RECEIVED_REQUESTS)
            .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
            .u32(0)
            .toByteArray();
    expectIllegalArgument(
        () -> L009FriendQueryCodec.decodeFriendApplyInfos(invalidBoolApply),
        "0x54EF boolean byte=2 must throw IllegalArgumentException");
  }

  private DeliveredPacket findDelivered(int charId, int opcode) {
    for (DeliveredPacket frame : delivered) {
      if (frame.charId() == charId && frame.opcode() == opcode) {
        return frame;
      }
    }
    throw new AssertionError(
        "Missing delivered packet char=" + charId + " op=0x" + Integer.toHexString(opcode)
            + " total=" + delivered.size());
  }

  private void expectRejected(Runnable action, String message) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks.incrementAndGet();
      return;
    }
    throw new AssertionError(message);
  }

  private void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks.incrementAndGet();
      return;
    }
    throw new AssertionError(message);
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l009-friend-push-test-");
    Database db = new Database(dir.resolve("l009.db").toString());
    try {
      L009FriendQueriesAndPushTest suite = new L009FriendQueriesAndPushTest(db);
      suite.installBootstrap();
      suite.testThreeQueriesAndAppleMicros();
      suite.testPushBootstrapLifecycle();
      suite.testBlockListPartialPush120();
      suite.testCodecAndPartialPusherHardening();
      System.out.println(
          "PASS: L009FriendQueriesAndPushTest assertions=" + suite.checks.get());
    } finally {
      System.clearProperty("jfzr.l009.enabled");
      L009SocialPushBootstrap.uninstall();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      for (Path file :
          Set.of(
              dir.resolve("l009.db"),
              dir.resolve("l009.db-wal"),
              dir.resolve("l009.db-shm"))) {
        Files.deleteIfExists(file);
      }
      Files.deleteIfExists(dir);
    }
  }
}
