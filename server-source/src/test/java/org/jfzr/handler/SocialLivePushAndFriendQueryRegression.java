/* 【模块职责】在真实 GameHandler/FeatureCommandRouter/SessionGatewayRouter 链路上验收好友三查穿透与 8 条社交/师徒实时推送。
 * 【上游入口与下游输出】构造隔离临时 SQLite、GameContext 与双角色 EmbeddedChannel，验证 0xA6B6/0x1803/0x2427 及全部 8 条 S2C 推送字节。
 * 【线程模型与不变量】单 JVM 嵌入式通道顺序执行；finally 中清理静态回调、批量写引擎、NpcClassifier 绑定与临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SocialRuntimeBridge、P4ReadOnlyQueries 或 FriendPushBridge 后运行本类 main。
 */

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.social.community.FriendPushBridge;

public final class SocialLivePushAndFriendQueryRegression {
  private static final byte[] EMPTY = new byte[0];
  private final AtomicInteger checks = new AtomicInteger();

  private SocialLivePushAndFriendQueryRegression() {}

  public static void main(String[] args) throws Exception {
    new SocialLivePushAndFriendQueryRegression().run();
  }

  private void run() throws Exception {
    Path tempDir = Files.createTempDirectory("social-live-push-reg-");
    Path dbPath = tempDir.resolve("fixture.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    Database db = new Database(dbPath.toString(), config.soloBalance());
    GameContext ctx = null;
    try {
      db.applySchema();
      bootstrapTables(db);
      ctx = openTestContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      verifyRoutesBypassP4();
      verifyLiveEndToEnd(ctx, handler, db);
      System.out.println(
          "PASS: SocialLivePushAndFriendQueryRegression assertions=" + checks.get());
    } finally {
      P12SocialService.setSocialPresenceLookup(null);
      P12SocialService.setSocialPacketPusher(null);
      P12FriendMentorService.setPushHook(null);
      P12WaveRouter.shutdownBatchEngine(db);
      NpcClassifier.bindDatabase(null);
      if (ctx != null) {
        ctx.close();
      }
      db.close();
      cleanupTempDir(tempDir);
    }
  }

  private void verifyRoutesBypassP4() {
    var routes = GameHandler.buildRoutes();
    check("binary".equals(routes.resolve(0xA6B6, true, false).name()),
        "0xA6B6 must route to binary instead of P4ReadOnlyQueries");
    check("binary".equals(routes.resolve(0x1803, true, false).name()),
        "0x1803 must route to binary instead of P4ReadOnlyQueries");
    check("binary".equals(routes.resolve(0x2427, true, false).name()),
        "0x2427 must route to binary instead of P4ReadOnlyQueries");
    check(P12SocialService.hasSocialPacketPusher(),
        "GameHandler constructor must wire live SocialPacketPusher");
  }

  private void verifyLiveEndToEnd(GameContext ctx, GameHandler handler, Database db)
      throws Exception {
    var accAlice = new AccountDao(db).findOrCreate("LiveAlice", "");
    var accBob = new AccountDao(db).findOrCreate("LiveBob", "");
    var accCasey = new AccountDao(db).findOrCreate("LiveCasey", "");
    var chAlice = new CharacterDao(db).create(accAlice.id(), 0, "AliceHero", 11);
    var chBob = new CharacterDao(db).create(accBob.id(), 0, "BobHero", 11);
    var chCasey = new CharacterDao(db).create(accCasey.id(), 0, "CaseyHero", 11);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET level=70 WHERE id=" + chAlice.id());
      st.execute("UPDATE game_character SET level=20 WHERE id=" + chBob.id());
      st.execute("UPDATE game_character SET level=30 WHERE id=" + chCasey.id());
    }

    EmbeddedChannel aliceCh = new EmbeddedChannel();
    EmbeddedChannel bobCh = new EmbeddedChannel();
    Session alice = bindLiveSession(ctx, aliceCh, accAlice.id(), "LiveAlice", chAlice, "Village_01");
    Session bob = bindLiveSession(ctx, bobCh, accBob.id(), "LiveBob", chBob, "Village_02");
    Session casey = bindLiveSession(
        ctx, new EmbeddedChannel(), accCasey.id(), "LiveCasey", chCasey, "Village_03");

    // 1. AddFriend -> Bob 收到 28430 ChangeFriendApplyInfo
    sendUplink(handler, alice, P12FriendMentorService.OP_ADD_FRIEND, pair("BobHero", "AliceHero"));
    List<Packet> aliceAfterAdd = drainPackets(aliceCh);
    Packet addReplyPkt = findPacket(aliceAfterAdd, 31748);
    Map<String, Object> addReplyDec = P12BinaryWireCodec.decodeS2c(31748, addReplyPkt.body());
    check(((Number) addReplyDec.get("Result")).intValue() == 0,
        "AddFriend Result expected 0, got " + addReplyDec);
    List<Packet> bobAfterAdd = drainPackets(bobCh);
    Packet applyPush = findPacket(bobAfterAdd, FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO);
    Map<String, Object> applyDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO, applyPush.body());
    check("AliceHero".equals(applyDec.get("Value1")), "28430 Value1 expected AliceHero");

    // 2. RequestFriendApplyInfos (0x1803) 经 FeatureCommandRouter 穿透返回非空 0x54EF
    sendUplink(handler, bob, P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS, EMPTY);
    Packet applyListReply = findPacket(drainPackets(bobCh), 0x54EF);
    verifyNonEmptyApplyList(applyListReply.body(), "AliceHero");

    // 3. ResponseAddFriend (accept) -> Alice 收到 4532 ChangeFriendInfo(Add)
    sendUplink(handler, bob, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
        new PacketWriter().u32(1).bytes(wide("AliceHero")).bytes(wide("BobHero")).toByteArray());
    drainPackets(bobCh);
    Packet addFriendPush = findPacket(drainPackets(aliceCh), FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> addDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, addFriendPush.body());
    check("BobHero".equals(addDec.get("FriendName")) && "Add".equals(addDec.get("ChangeType")),
        "4532 Add push mismatch: " + addDec);

    // 4. AddBlocking -> RequestBlockingList (0x2427) 经 FeatureCommandRouter 返回非空 0x5D87
    sendUplink(handler, alice, P12FriendMentorService.OP_ADD_BLOCKING, wide("CaseyHero"));
    drainPackets(aliceCh);
    sendUplink(handler, alice, P12FriendMentorService.OP_REQ_BLOCKING_LIST, EMPTY);
    Packet blockListReply = findPacket(drainPackets(aliceCh), 0x5D87);
    verifyNonEmptyBlockingList(blockListReply.body(), "CaseyHero");

    // 5. 互为挚友 + 挚友赠礼 -> Bob 收到 6376 UpdateBestFriendGiftCount
    sendUplink(handler, alice, P12FriendMentorService.OP_ADD_BEST_FRIEND,
        new PacketWriter().bytes(wide("LiveBob")).u64(accBob.id()).toByteArray());
    sendUplink(handler, bob, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND,
        new PacketWriter().u32(2).u64(accAlice.id()).bytes(wide("LiveAlice")).toByteArray());
    drainPackets(aliceCh);
    drainPackets(bobCh);
    sendUplink(handler, alice, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY);
    drainPackets(aliceCh);
    Packet giftPush = findPacket(drainPackets(bobCh), FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT);
    Map<String, Object> giftDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT, giftPush.body());
    check(((Number) giftDec.get("GiftCount")).intValue() == 1, "6376 GiftCount expected 1");

    // 6. RequestFriendInfos (0xA6B6) 经 FeatureCommandRouter 返回非空 0x07F6 且 OnLine=true
    sendUplink(handler, alice, P12FriendMentorService.OP_REQ_FRIEND_INFOS, EMPTY);
    List<Packet> aliceFriendQueryFrames = drainPackets(aliceCh);
    Packet friendInfosReply = findPacket(aliceFriendQueryFrames, 0x07F6);
    verifyNonEmptyFriendInfos(friendInfosReply.body(), "BobHero", true);

    // 7. 角色上线回调 -> Alice 收到 40550 & 21816，Bob 收到 4532(OnLine=true) & 65135(true)
    drainPackets(aliceCh);
    drainPackets(bobCh);
    P12WaveStateDao socialDao =
        new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    P12SocialService.onCharacterOnline(socialDao, alice);
    List<Packet> aliceOnlinePushes = drainPackets(aliceCh);
    List<Packet> bobOnlinePushes = drainPackets(bobCh);
    findPacket(aliceOnlinePushes, FriendPushBridge.OP_S2C_INIT_FRIEND);
    findPacket(aliceOnlinePushes, FriendPushBridge.OP_S2C_BEST_FRIEND_LIST);
    Packet bobFriendOn = findPacket(bobOnlinePushes, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> bobFriendOnDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, bobFriendOn.body());
    check("OnLine".equals(bobFriendOnDec.get("ChangeType"))
        && Boolean.TRUE.equals(bobFriendOnDec.get("Value2")),
        "4532 OnLine=true mismatch: " + bobFriendOnDec);
    Packet bobBestOn = findPacket(bobOnlinePushes, FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE);
    Map<String, Object> bobBestOnDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE, bobBestOn.body());
    check(Boolean.TRUE.equals(bobBestOnDec.get("IsOnLine")), "65135 IsOnLine expected true");

    // 8. 师徒审批 -> 双方收到 48288 TotalMentoringInfoChange；拒绝协商断绝 -> 发起方收到 57063
    long registId = P12FriendMentorService.registerMentor(
        socialDao, chAlice.id(), "AliceHero", 1, "收徒", "欢迎");
    long applyId = P12FriendMentorService.applyMentor(socialDao, registId, chAlice.id(), chBob.id());
    drainPackets(aliceCh);
    drainPackets(bobCh);
    sendUplink(handler, alice, P12FriendMentorService.OP_REPLY_MENTOR,
        new PacketWriter().u64(applyId).u8(1).toByteArray());
    findPacket(drainPackets(aliceCh), P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE);
    findPacket(drainPackets(bobCh), P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE);

    sendUplink(handler, bob, P12FriendMentorService.OP_BREAK_MENTOR,
        new PacketWriter().u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE)
            .u64(chAlice.id()).toByteArray());
    drainPackets(bobCh);
    sendUplink(handler, alice, P12FriendMentorService.OP_BREAK_MENTOR_AGREE,
        new PacketWriter().u64(applyId).u8(0).toByteArray());
    drainPackets(aliceCh);
    findPacket(drainPackets(bobCh), P12FriendMentorService.S2C_OPPONENT_MENTORING_BREAK_DENIED);

    // 9. Bob 下线 -> Alice 收到 4532(OnLine=false) 与 65135(false)，随后 0xA6B6 中 Bob OnLine=false
    bobCh.close();
    ctx.sessions().remove(bob);
    SessionGatewayRouter.detachCharacterRuntime(handler, bob, true);
    List<Packet> aliceAfterBobOff = drainPackets(aliceCh);
    Packet bobFriendOff = findPacket(aliceAfterBobOff, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
    Map<String, Object> bobFriendOffDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, bobFriendOff.body());
    check("OnLine".equals(bobFriendOffDec.get("ChangeType"))
        && Boolean.FALSE.equals(bobFriendOffDec.get("Value2")),
        "4532 OnLine=false mismatch: " + bobFriendOffDec);
    Packet bobBestOff = findPacket(aliceAfterBobOff, FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE);
    Map<String, Object> bobBestOffDec = P12BinaryWireCodec.decodeS2c(
        FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE, bobBestOff.body());
    check(Boolean.FALSE.equals(bobBestOffDec.get("IsOnLine")), "65135 IsOnLine expected false");

    sendUplink(handler, alice, P12FriendMentorService.OP_REQ_FRIEND_INFOS, EMPTY);
    Packet friendInfosOffline = findPacket(drainPackets(aliceCh), 0x07F6);
    verifyNonEmptyFriendInfos(friendInfosOffline.body(), "BobHero", false);

    // 10. 推送失败隔离：对端离线且通道关闭时，DeleteFriend 仍正常提交并回包，发送方不断线
    sendUplink(handler, alice, P12FriendMentorService.OP_DELETE_FRIEND, pair("BobHero", "AliceHero"));
    Packet deleteReply = findPacket(drainPackets(aliceCh), 60978);
    Map<String, Object> delDec = P12BinaryWireCodec.decodeS2c(60978, deleteReply.body());
    check(((Number) delDec.get("Result")).intValue() == 0, "DeleteFriend must succeed when peer offline");
    check(aliceCh.isActive(), "sender channel must stay active on offline peer push");
    casey.channel().close();
    aliceCh.close();
  }

  private Session bindLiveSession(
      GameContext ctx,
      EmbeddedChannel channel,
      long accountId,
      String login,
      CharacterDao.Character ch,
      String stageId) {
    Session s = new Session("live-" + ch.id(), channel, Stage.GAME);
    s.account(login);
    s.accountId(accountId);
    s.selectCharacter(ch);
    s.currentStage(stageId);
    ctx.sessions().add(s);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private void verifyNonEmptyFriendInfos(byte[] body, String expectedName, boolean expectedOnline) {
    PacketReader r = new PacketReader(body);
    check(r.u32() == 0L, "0x07F6 Result expected 0");
    check(r.u16() == 7383 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x07F6 Friends array");
    check(r.u32() == 1L, "0x07F6 Friends count expected 1");
    check(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == FriendPushBridge.FRIEND_INFO_TYPE16, "0x07F6 FriendInfo elemType16");
    r.u64();
    check(expectedName.equals(readWstr(r)), "0x07F6 CharacterName mismatch");
    readWstr(r);
    readWstr(r);
    readWstr(r);
    readWstr(r);
    readWstr(r);
    r.u32();
    check((r.u8() == 1) == expectedOnline, "0x07F6 OnLine expected " + expectedOnline);
    r.u8();
    r.u64();
    r.u64();
    check(r.u16() == 25232 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x07F6 LastUpdateDate hdr");
    check(r.u64() > 10_000_000_000_000_000L, "0x07F6 LastUpdateDate must be Apple micros");
    r.u32();
    r.u64();
    check(r.u16() == 26403 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x07F6 PresentSendDateTime hdr");
    r.u64();
    r.u64();
    r.u8();
    check(r.u16() == 61449 && r.u16() == 30264, "0x07F6 MyRankInfo hdr");
    r.u64();
    r.u64();
    check(r.u16() == 25232 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x07F6 MyRankInfo date");
    r.u64();
    check(r.remaining() == 0, "0x07F6 trailing bytes=" + r.remaining());
  }

  private void verifyNonEmptyApplyList(byte[] body, String expectedSender) {
    PacketReader r = new PacketReader(body);
    check(r.u32() == 0L, "0x54EF Result expected 0");
    check(r.u16() == 59230 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x54EF SentRequests hdr");
    check(r.u32() == 0L, "0x54EF SentRequests count expected 0");
    check(r.u16() == 20711 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x54EF ReceivedRequests hdr");
    check(r.u32() == 1L, "0x54EF ReceivedRequests count expected 1");
    check(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == FriendPushBridge.FRIEND_APPLY_INFO_TYPE16, "0x54EF FriendApplyInfo elemType16");
    r.u64();
    r.u64();
    r.u64();
    check(expectedSender.equals(readWstr(r)), "0x54EF CharacterName mismatch");
    readWstr(r);
    r.u32();
    r.u8();
    check(r.u16() == 42008 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x54EF DeletedDateTime hdr");
    r.u64();
    check(r.remaining() == 0, "0x54EF trailing bytes=" + r.remaining());
  }

  private void verifyNonEmptyBlockingList(byte[] body, String expectedBlocked) {
    PacketReader r = new PacketReader(body);
    check(r.u32() == 0L, "0x5D87 Result expected 0");
    check(r.u16() == 34785 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x5D87 BlockingLists hdr");
    check(r.u32() == 1L, "0x5D87 BlockingLists count expected 1");
    check(r.u16() == P12BinaryWireCodec.itemTag16(0)
        && r.u16() == FriendPushBridge.BLOCKING_INFO_TYPE16, "0x5D87 BlockingInfo elemType16");
    r.u64();
    r.u64();
    check(expectedBlocked.equals(readWstr(r)), "0x5D87 CharacterName mismatch");
    readWstr(r);
    r.u32();
    readWstr(r);
    check(r.remaining() == 0, "0x5D87 trailing bytes=" + r.remaining());
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      try {
        while (buf.readableBytes() >= 6) {
          int len = buf.readUnsignedShortLE();
          buf.readUnsignedShortLE(); // serial/tag
          int opcode = buf.readUnsignedShortLE();
          int bodyLen = Math.max(0, len - 6);
          byte[] body = new byte[bodyLen];
          buf.readBytes(body);
          out.add(new Packet(opcode, body));
        }
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private Packet findPacket(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        checks.incrementAndGet();
        return p;
      }
    }
    throw new AssertionError("missing packet opcode=" + opcode + " (0x"
        + Integer.toHexString(opcode) + ") in " + packets.stream().map(Packet::opcode).toList());
  }

  private static String readWstr(PacketReader r) {
    int codeUnits = r.u16();
    byte[] raw = r.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void sendUplink(
      GameHandler handler, Session session, int opcode, byte[] payload) throws Exception {
    FeatureCommandRouter.binaryRequest(handler, session, new Packet(opcode, wrapEnvelope(opcode, payload)));
  }

  private static byte[] wrapEnvelope(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int total = 6 + body.length;
    int stream = 21984;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crcStep(int crc, int input) {
    int val = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      val = ((val << 1) ^ ((val & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ val;
  }

  private static byte[] wide(String s) {
    return RoleListBuilder.wstr(s);
  }

  private static byte[] pair(String a, String b) {
    return new PacketWriter().bytes(wide(a)).bytes(wide(b)).toByteArray();
  }

  private void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
    checks.incrementAndGet();
  }

  private static void bootstrapTables(Database db) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, ClassName TEXT, DefaultStage TEXT)");
      stmt.execute(
          "INSERT INTO ClassInfo(ClassType, Id, ClassName, DefaultStage)"
              + " VALUES ('11', 'WARRIOR', '剑魔', 'FixtureStage')");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT,"
              + " DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS Quest("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      stmt.execute(
          "INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('default_village', 'FixtureVillage')");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS class_skill("
              + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
    }
  }

  private static GameContext openTestContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void cleanupTempDir(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
        }
      });
    } catch (Exception ignored) {
    }
  }
}
