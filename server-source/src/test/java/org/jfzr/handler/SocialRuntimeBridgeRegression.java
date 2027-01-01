/* 【模块职责】在真实 GameHandler/FeatureCommandRouter/EmbeddedChannel 链路端到端验证好友三查穿透、在线状态与 8 条社交/师徒 S2C 实时推送及失败隔离。
 * 【上游入口与下游输出】创建隔离临时 SQLite 与双在线会话，经 GameHandler 派发真实二进制包并解包对端通道出站帧。
 * 【线程模型与不变量】所有状态隔离在临时目录，finally 重置静态钩子、关闭批引擎并删除临时库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P4ReadOnlyQueries、SocialRuntimeBridge 或好友/师徒推送后运行本类 main。
 */

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.social.community.FriendPushBridge;

public final class SocialRuntimeBridgeRegression {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private SocialRuntimeBridgeRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("social-runtime-bridge-reg-");
    SoloBalance soloEnabled = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    String resourceRoot = Path.of("resource-minimal").toAbsolutePath().toString();
    ServerConfig config = buildConfig(dir.resolve("test.db"), resourceRoot, soloEnabled);
    Database db = new Database(config.databasePath(), soloEnabled);
    GameContext ctx = null;
    EmbeddedChannel chAlice = new EmbeddedChannel();
    EmbeddedChannel chBob = new EmbeddedChannel();
    EmbeddedChannel chCasey = new EmbeddedChannel();
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      verifyRouteUnblocked();
      Session alice = loginAndBind(ctx, handler, chAlice, "Alice", "Wind", 60);
      Session bob = loginAndBind(ctx, handler, chBob, "Bob", "Snow", 40);
      Session casey = loginAndBind(ctx, handler, chCasey, "Casey", "Rain", 50);

      // 1. 加好友与同意好友（验证 28430 与 4532 实时推送、LastUpdateDate 为 Apple 微秒）
      dispatch(handler, alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind"));
      List<Packet> bobAddPushes = readOutboundPackets(chBob);
      Packet applyPush = requirePacket(bobAddPushes, FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO);
      Map<String, Object> applyDec =
          P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO, applyPush.body());
      check("Wind".equals(applyDec.get("Value1")), "28430 ChangeFriendApplyInfo Value1 expected Wind");
      drain(chAlice);

      // Casey 给 Bob 发好友申请，供 0x1803 RequestFriendApplyInfos 检验非空列表
      dispatch(handler, casey, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Rain"));
      drain(chCasey);
      drain(chBob);

      // Bob 同意 Alice 好友申请
      dispatch(handler, bob, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND, friendResp(1, "Wind", "Snow"));
      List<Packet> bobRespFrames = readOutboundPackets(chBob);
      Packet respAdd = requirePacket(bobRespFrames, 51767);
      Map<String, Object> respDec = P12BinaryWireCodec.decodeS2c(51767, respAdd.body());
      long respLastUpdate = ((Number) respDec.get("LastUpdateDate")).longValue();
      check(respLastUpdate > 19_000_000_000_000_000L,
          "ResponseAddFriend LastUpdateDate must be Apple micros, got " + respLastUpdate);
      List<Packet> aliceAcceptPushes = readOutboundPackets(chAlice);
      Packet addPush = requirePacket(aliceAcceptPushes, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
      Map<String, Object> addPushDec =
          P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, addPush.body());
      check("Snow".equals(addPushDec.get("FriendName"))
          && "Add".equals(addPushDec.get("ChangeType"))
          && Boolean.TRUE.equals(addPushDec.get("Value2")),
          "4532 ChangeFriendInfo(Add) mismatch: " + addPushDec);

      // Alice 拉黑 Casey，供 0x2427 RequestBlockingList 检验非空列表
      dispatch(handler, alice, P12FriendMentorService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Rain"));
      drain(chAlice);

      // 2. 好友三查穿透（0xA6B6 -> 0x07F6, 0x1803 -> 0x54EF, 0x2427 -> 0x5D87）
      verifyFriendThreeQueries(handler, alice, chAlice, bob, chBob, true);

      // 3. 挚友建立、上线回调（40550/21816/4532/65135）与挚友赠礼（6376）
      dispatch(handler, alice, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", bob.accountId()));
      dispatch(handler, bob, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(2, alice.accountId(), "Alice"));
      drain(chAlice);
      drain(chBob);

      SocialRuntimeBridge.onCharacterOnline(handler, alice);
      List<Packet> aliceOnlineFrames = readOutboundPackets(chAlice);
      List<Packet> bobOnlineFrames = readOutboundPackets(chBob);
      Packet initFriend = requirePacket(aliceOnlineFrames, FriendPushBridge.OP_S2C_INIT_FRIEND);
      Map<String, Object> initDec = P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_INIT_FRIEND, initFriend.body());
      check("Snow".equals(initDec.get("CharacterName")) && Boolean.TRUE.equals(initDec.get("OnLine")),
          "40550 InitFriend online mismatch: " + initDec);
      Packet bestList = requirePacket(aliceOnlineFrames, FriendPushBridge.OP_S2C_BEST_FRIEND_LIST);
      Map<String, Object> bestListDec = P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_BEST_FRIEND_LIST, bestList.body());
      check("Bob".equals(bestListDec.get("AccountId")) && Boolean.TRUE.equals(bestListDec.get("IsOnLine")),
          "21816 BestFriendList mismatch: " + bestListDec);
      Packet peerOnline = requirePacket(bobOnlineFrames, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
      Map<String, Object> peerOnlineDec = P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, peerOnline.body());
      check("Wind".equals(peerOnlineDec.get("FriendName"))
          && "OnLine".equals(peerOnlineDec.get("ChangeType"))
          && Boolean.TRUE.equals(peerOnlineDec.get("Value2")),
          "4532 ChangeFriendInfo(OnLine=true) mismatch: " + peerOnlineDec);
      Packet bestOnline = requirePacket(bobOnlineFrames, FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE);
      Map<String, Object> bestOnlineDec = P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE, bestOnline.body());
      check("Alice".equals(bestOnlineDec.get("TargetAccountId"))
          && Boolean.TRUE.equals(bestOnlineDec.get("IsOnLine")),
          "65135 UpdateBestFriendOnLine(true) mismatch: " + bestOnlineDec);

      dispatch(handler, alice, P12FriendMentorService.OP_SEND_BEST_PRESENT, new byte[0]);
      drain(chAlice);
      List<Packet> bobGiftFrames = readOutboundPackets(chBob);
      Packet giftPush = requirePacket(bobGiftFrames, FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT);
      Map<String, Object> giftDec = P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT, giftPush.body());
      check("Alice".equals(giftDec.get("RequesterAccountId"))
          && ((Number) giftDec.get("GiftCount")).intValue() == 1,
          "6376 UpdateBestFriendGiftCount mismatch: " + giftDec);

      // 4. 师徒审批（48288）与拒绝协商断绝（57063）
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      long registId = P12FriendMentorService.registerMentor(dao, alice.characterId(), "Wind", 1, "收徒", "欢迎");
      long applyId = P12FriendMentorService.applyMentor(dao, registId, alice.characterId(), bob.characterId());
      drain(chAlice);
      drain(chBob);
      dispatch(handler, alice, P12FriendMentorService.OP_REPLY_MENTOR,
          new PacketWriter().u64(applyId).u8(1).toByteArray());
      List<Packet> aliceMentorFrames = readOutboundPackets(chAlice);
      List<Packet> bobMentorFrames = readOutboundPackets(chBob);
      Packet aliceMentorChange = requirePacket(aliceMentorFrames, P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE);
      Packet bobMentorChange = requirePacket(bobMentorFrames, P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE);
      Map<String, Object> aliceMentorDec = P12BinaryWireCodec.decodeS2c(
          P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE, aliceMentorChange.body());
      Map<String, Object> bobMentorDec = P12BinaryWireCodec.decodeS2c(
          P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE, bobMentorChange.body());
      check(((Number) aliceMentorDec.get("OidPlayer")).longValue() == bob.characterId(),
          "48288 mentor push OidPlayer mismatch");
      check(((Number) bobMentorDec.get("OidPlayer")).longValue() == alice.characterId(),
          "48288 apprentice push OidPlayer mismatch");

      dispatch(handler, bob, P12FriendMentorService.OP_BREAK_MENTOR,
          new PacketWriter().u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE).u64(applyId).toByteArray());
      List<Packet> aliceBreakReqFrames = readOutboundPackets(chAlice);
      Packet breakReqPush =
          requirePacket(aliceBreakReqFrames, P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE);
      Map<String, Object> breakReqDec = P12BinaryWireCodec.decodeS2c(
          P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE, breakReqPush.body());
      check(((Number) breakReqDec.get("OidRequest")).longValue() == applyId
          && ((Number) breakReqDec.get("OidPlayer_35")).longValue() == bob.characterId()
          && ((Number) breakReqDec.get("OidPlayer_22")).longValue() == 0L
          && ((Number) breakReqDec.get("ExpireDate")).longValue() > 0L,
          "48288 negotiate break push mismatch: " + breakReqDec);
      drain(chBob);
      dispatch(handler, alice, P12FriendMentorService.OP_BREAK_MENTOR_AGREE,
          new PacketWriter().u64(applyId).u8(0).toByteArray());
      drain(chAlice);
      List<Packet> bobDenyFrames = readOutboundPackets(chBob);
      Packet denyPush = requirePacket(bobDenyFrames, P12FriendMentorService.S2C_OPPONENT_MENTORING_BREAK_DENIED);
      check(denyPush.bodyLength() == 0, "57063 OpponentMentoringBreakDenied expected empty body");

      // 4b. 再次发起协商断绝并同意 -> 发起方收到 48288 状态清空推送
      dispatch(handler, bob, P12FriendMentorService.OP_BREAK_MENTOR,
          new PacketWriter().u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE).u64(applyId).toByteArray());
      drain(chAlice);
      drain(chBob);
      dispatch(handler, alice, P12FriendMentorService.OP_BREAK_MENTOR_AGREE,
          new PacketWriter().u64(applyId).u8(1).toByteArray());
      drain(chAlice);
      List<Packet> bobAgreeFrames = readOutboundPackets(chBob);
      Packet agreePush =
          requirePacket(bobAgreeFrames, P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE);
      Map<String, Object> agreeDec = P12BinaryWireCodec.decodeS2c(
          P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE, agreePush.body());
      check("NONE".equals(agreeDec.get("Type"))
          && ((Number) agreeDec.get("OidPlayer")).longValue() == 0L
          && ((Number) agreeDec.get("OidPlayer_22")).longValue() == 0L
          && ((Number) agreeDec.get("OidRequest")).longValue() == 0L
          && ((Number) agreeDec.get("OidPlayer_35")).longValue() == 0L,
          "48288 agree break push mismatch: " + agreeDec);

      // 4c. 自动毕业实时推送 -> 师父(Alice)与徒弟(Bob)均在线收到 9317 金币同步包与 48288 师徒状态包
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "DELETE FROM p12_mentor_cooldown WHERE character_id IN ("
                + alice.characterId()
                + ","
                + bob.characterId()
                + ")");
      }
      long gradApplyId =
          P12FriendMentorService.applyMentor(dao, registId, alice.characterId(), bob.characterId());
      check(P12FriendMentorService.replyMentor(dao, alice.characterId(), gradApplyId, true),
          "re-accept Bob as apprentice after cooldown cleared");
      P12FriendMentorService.recordMilestone(dao, gradApplyId, P12FriendMentorService.GRADUATION_POINTS - 10);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET level=60, gold=10000 WHERE id=" + alice.characterId());
        st.execute("UPDATE game_character SET level=60, gold=5000 WHERE id=" + bob.characterId());
      }
      drain(chAlice);
      drain(chBob);
      check(
          P12SocialService.onPartyStageCleared(
                  dao, List.of((long) alice.characterId(), (long) bob.characterId()), 10, "bridge-grad-clear-1")
              == 1,
          "party stage clear triggers auto-graduation for Alice & Bob");
      List<Packet> aliceGradFrames = readOutboundPackets(chAlice);
      List<Packet> bobGradFrames = readOutboundPackets(chBob);
      Packet aliceGoldPkt = requirePacket(aliceGradFrames, P12FriendMentorService.S2C_PLAYER_INFO_CHANGE);
      Packet bobGoldPkt = requirePacket(bobGradFrames, P12FriendMentorService.S2C_PLAYER_INFO_CHANGE);
      Map<String, Object> aliceGoldDec =
          P12BinaryWireCodec.decodeS2c(P12FriendMentorService.S2C_PLAYER_INFO_CHANGE, aliceGoldPkt.body());
      Map<String, Object> bobGoldDec =
          P12BinaryWireCodec.decodeS2c(P12FriendMentorService.S2C_PLAYER_INFO_CHANGE, bobGoldPkt.body());
      check("Wind".equals(aliceGoldDec.get("PlayerId"))
          && Long.toString(10000L + P12FriendMentorService.GRADUATION_GOLD).equals(aliceGoldDec.get("Value")),
          "9317 mentor graduation gold sync mismatch: " + aliceGoldDec);
      check("Snow".equals(bobGoldDec.get("PlayerId"))
          && Long.toString(5000L + P12FriendMentorService.GRADUATION_GOLD).equals(bobGoldDec.get("Value")),
          "9317 apprentice graduation gold sync mismatch: " + bobGoldDec);
      Packet aliceGradInfo =
          requirePacket(aliceGradFrames, P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE);
      Packet bobGradInfo =
          requirePacket(bobGradFrames, P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE);
      Map<String, Object> aliceGradDec = P12BinaryWireCodec.decodeS2c(
          P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE, aliceGradInfo.body());
      Map<String, Object> bobGradDec = P12BinaryWireCodec.decodeS2c(
          P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE, bobGradInfo.body());
      check(((Number) aliceGradDec.get("GraduateCount")).intValue() == 1,
          "48288 mentor GraduateCount expected 1: " + aliceGradDec);
      check(Boolean.TRUE.equals(bobGradDec.get("IsGraduated"))
          && "Wind".equals(bobGradDec.get("GraduateMentorName")),
          "48288 apprentice IsGraduated expected true: " + bobGradDec);

      // 5. Bob 下线 -> Alice 收到 4532(OnLine=false) 与 65135(IsOnLine=false)，且 0xA6B6 显示 OnLine=false
      chBob.close();
      SessionGatewayRouter.onDisconnect(handler, bob);
      ctx.sessions().remove(bob);
      List<Packet> aliceOffFrames = readOutboundPackets(chAlice);
      Packet offFriend = requirePacket(aliceOffFrames, FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO);
      Map<String, Object> offFriendDec = P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, offFriend.body());
      check("Snow".equals(offFriendDec.get("FriendName"))
          && "OnLine".equals(offFriendDec.get("ChangeType"))
          && Boolean.FALSE.equals(offFriendDec.get("Value2")),
          "4532 ChangeFriendInfo(OnLine=false) mismatch: " + offFriendDec);
      Packet offBest = requirePacket(aliceOffFrames, FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE);
      Map<String, Object> offBestDec = P12BinaryWireCodec.decodeS2c(FriendPushBridge.OP_S2C_UPDATE_BEST_FRIEND_ONLINE, offBest.body());
      check("Bob".equals(offBestDec.get("TargetAccountId"))
          && Boolean.FALSE.equals(offBestDec.get("IsOnLine")),
          "65135 UpdateBestFriendOnLine(false) mismatch: " + offBestDec);

      // 再次查 0xA6B6，验证 OnLine=false 且对端离线时删除好友不抛异常不断开 Alice
      verifyFriendThreeQueries(handler, alice, chAlice, bob, chBob, false);
      dispatch(handler, alice, P12FriendMentorService.OP_DELETE_FRIEND, pair("Snow", "Wind"));
      List<Packet> aliceDelReply = readOutboundPackets(chAlice);
      requirePacket(aliceDelReply, 60978);
      check(chAlice.isActive(), "Alice channel must stay active when deleting offline peer");

      System.out.println("PASS: SocialRuntimeBridgeRegression assertions=" + CHECKS.get());
    } finally {
      P12SocialService.setSocialPresenceLookup(null);
      P12SocialService.setSocialPacketPusher(null);
      P12FriendMentorService.setPushHook(null);
      P12WaveRouter.shutdownBatchEngine(db);
      chAlice.finishAndReleaseAll();
      chBob.finishAndReleaseAll();
      chCasey.finishAndReleaseAll();
      NpcClassifier.bindDatabase(null);
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteDir(dir);
    }
  }

  private static void verifyRouteUnblocked() {
    var routes = GameHandler.buildRoutes();
    for (int op : new int[] {
        P12FriendMentorService.OP_REQ_FRIEND_INFOS,
        P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS,
        P12FriendMentorService.OP_REQ_BLOCKING_LIST}) {
      var target = routes.resolve(op, true, false);
      check(target != null && "binary".equals(target.name()),
          "opcode 0x" + Integer.toHexString(op) + " must route to binary, got "
              + (target == null ? "null" : target.name()));
    }
  }

  private static void verifyFriendThreeQueries(
      GameHandler handler,
      Session alice,
      EmbeddedChannel chAlice,
      Session bob,
      EmbeddedChannel chBob,
      boolean expectedBobOnline) {
    drain(chAlice);
    dispatch(handler, alice, P12FriendMentorService.OP_REQ_FRIEND_INFOS, new byte[0]);
    List<Packet> aliceFriendReplies = readOutboundPackets(chAlice);
    Packet friendReply = requirePacket(aliceFriendReplies, 2038);
    PacketReader fr = new PacketReader(friendReply.body());
    check(fr.u32() == 0L, "0x07F6 Result expected 0");
    check(fr.u16() == 7383 && fr.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG && fr.u32() == 1L,
        "0x07F6 Friends array count expected 1");
    check(fr.u16() == P12BinaryWireCodec.itemTag16(0)
        && fr.u16() == FriendPushBridge.FRIEND_INFO_TYPE16, "0x07F6 FriendInfo item header");
    check(fr.u64() == bob.characterId() && "Snow".equals(readWide(fr)), "0x07F6 FriendInfo identity");
    readWide(fr); // ChannelId
    readWide(fr); // ChannelName
    readWide(fr); // CurrentStageID
    readWide(fr); // ClassName
    readWide(fr); // Memo
    fr.u32(); // Level
    check((fr.u8() == 1) == expectedBobOnline, "0x07F6 FriendInfo OnLine expected " + expectedBobOnline);
    fr.u8(); // IsParty
    fr.u64(); // RankValue1
    fr.u64(); // RankValue2
    check(fr.u16() == 25232 && fr.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0x07F6 LastUpdateDate hdr");
    check(fr.u64() > 19_000_000_000_000_000L, "0x07F6 LastUpdateDate Apple micros");

    dispatch(handler, alice, P12FriendMentorService.OP_REQ_BLOCKING_LIST, new byte[0]);
    Packet blockReply = requirePacket(readOutboundPackets(chAlice), 23943);
    PacketReader br = new PacketReader(blockReply.body());
    check(br.u32() == 0L && br.u16() == 34785 && br.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG
        && br.u32() == 1L, "0x5D87 BlockingLists count expected 1");

    if (expectedBobOnline) {
      drain(chBob);
      dispatch(handler, bob, P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS, new byte[0]);
      Packet applyReply = requirePacket(readOutboundPackets(chBob), 21743);
      PacketReader ar = new PacketReader(applyReply.body());
      check(ar.u32() == 0L && ar.u16() == 59230 && ar.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG
          && ar.u32() == 0L && ar.u16() == 20711 && ar.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG
          && ar.u32() == 1L, "0x54EF ReceivedRequests count expected 1");
    }
  }

  private static void dispatch(GameHandler handler, Session session, int opcode, byte[] body) {
    handler.onPacket(session, new Packet(opcode, wrapNativeEnvelope(opcode, body)));
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    for (int b : new int[] {
        total & 0xFF, (total >>> 8) & 0xFF,
        stream & 0xFF, (stream >>> 8) & 0xFF,
        opcode & 0xFF, (opcode >>> 8) & 0xFF}) {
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
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private static Session loginAndBind(
      GameContext ctx,
      GameHandler handler,
      EmbeddedChannel channel,
      String account,
      String charName,
      int level) throws Exception {
    long accountId = ctx.accounts().findOrCreate(account, "").id();
    try (Connection conn = ctx.database().open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO game_character(account_id, slot_index, name, class_id, level) "
              + "VALUES(" + accountId + ", 0, '" + charName + "', 1, " + level + ")");
    }
    Session session = new Session("sess-" + account, channel, Stage.GAME);
    ctx.sessions().add(session);
    handler.onPacket(session, issueSwitchPacket(ctx, account));
    CharacterDao.Character ch = ctx.characters().findByLoginAndName(account, charName);
    session.selectCharacter(ch);
    session.currentStage("Town_01");
    drain(channel);
    return session;
  }

  private static Packet issueSwitchPacket(GameContext ctx, String account) {
    EmbeddedChannel gw = new EmbeddedChannel();
    try {
      Session gwSession = new Session("gw-" + account, gw, Stage.GATEWAY);
      gwSession.account(account);
      Packet allow = ctx.loginFrames().allowSwitchChannel(gwSession);
      PacketReader r = new PacketReader(allow.body());
      r.u32();
      String chId = readWide(r);
      String acct = readWide(r);
      String key = readWide(r);
      PacketWriter w = new PacketWriter();
      w.bytes(RoleListBuilder.wstr(chId))
          .bytes(RoleListBuilder.wstr(acct))
          .bytes(RoleListBuilder.wstr(key));
      return new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, w.toByteArray());
    } finally {
      gw.finishAndReleaseAll();
    }
  }

  private static List<Packet> readOutboundPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    for (Object msg = ch.readOutbound(); msg != null; msg = ch.readOutbound()) {
      if (msg instanceof Packet p) {
        out.add(p);
      } else if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int frameLen = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            if (frameLen < FrameCodec.HEADER_LEN || pos + frameLen > raw.length) {
              break;
            }
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[frameLen - FrameCodec.HEADER_LEN];
            System.arraycopy(raw, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
            out.add(new Packet(op, body));
            pos += frameLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void drain(EmbeddedChannel ch) {
    readOutboundPackets(ch);
  }

  private static Packet requirePacket(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return p;
      }
    }
    throw new AssertionError("missing outbound packet opcode=" + opcode
        + " actual=" + packets.stream().map(Packet::opcode).toList());
  }

  private static byte[] pair(String first, String second) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(first))
        .bytes(RoleListBuilder.wstr(second))
        .toByteArray();
  }

  private static byte[] friendResp(int type, String requester, String target) {
    return new PacketWriter()
        .u32(type)
        .bytes(RoleListBuilder.wstr(requester))
        .bytes(RoleListBuilder.wstr(target))
        .toByteArray();
  }

  private static byte[] target(String login, long accountId) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(login)).u64(accountId).toByteArray();
  }

  private static byte[] bestResp(int acceptType, long accountId, String login) {
    return new PacketWriter()
        .u32(acceptType)
        .u64(accountId)
        .bytes(RoleListBuilder.wstr(login))
        .toByteArray();
  }

  private static String readWide(PacketReader r) {
    int count = r.u16();
    if (count == 0) {
      return "";
    }
    byte[] raw = r.bytes(count * 2);
    int len = count;
    if (len > 0 && raw[(len - 1) * 2] == 0 && raw[(len - 1) * 2 + 1] == 0) {
      len--;
    }
    return new String(raw, 0, len * 2, StandardCharsets.UTF_16LE);
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0, kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0, is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT, returnee_grade INTEGER NOT NULL DEFAULT 0, yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0, return_attend_count INTEGER NOT NULL DEFAULT 0, returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0, leave_days INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS account_item_package_fever(account_id INTEGER NOT NULL, package_id INTEGER NOT NULL, point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      s.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      s.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
    }
  }

  private static void deleteDir(Path dir) throws Exception {
    if (Files.exists(dir)) {
      try (var stream = Files.walk(dir)) {
        stream.sorted(java.util.Comparator.reverseOrder())
            .forEach(p -> {
              try {
                Files.deleteIfExists(p);
              } catch (Exception ignored) {
              }
            });
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    CHECKS.incrementAndGet();
  }
}
