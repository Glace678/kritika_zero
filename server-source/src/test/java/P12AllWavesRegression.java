// 【模块职责】在临时库验证 P12 的 482 条历史路由及目录权限、会话、道具和 SDB 硬边界。
// 【上游入口与下游输出】main 创建隔离 Database 和 Session；逐条调用 verifyAll482Routes 等测试，输出断言总数。
// 【线程模型与不变量】每组测试独占临时库，异步消息在关闭会话与事件循环前必须可回收；不读取玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】改路由或好友权限时补正反两例，以 java -ea P12AllWavesRegression 复查事件和计数。

import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12ConfiguredEventService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/**
 * Full-coverage integration regression for Phase 12 Waves 1-5 on isolated temporary SQLite DBs.
 *
 * <p>Verifies: (1) all 482 C2S routes (369 binary-verified replies + 113 stateful acks) encode and
 * decode with 0 unread bytes; (2) all 904 binary-verified S2C catalog packets round-trip cleanly;
 * (3) shared per-Database SqliteWriteBatchEngine live wiring and shutdown lifecycle; (4) live
 * P12ContentCatalogDao + non-tautological Bellman-Ford NPC shop arbitrage guard; (5) live Trade
 * UID conservation + bilateral swap/rollback; (6) deepened Wave 1-5 domain persistence across all
 * 15 p12_* tables; (7) concurrent 8-thread 1,928-case malformed payload fuzzing; and (8) rollback
 * flag (-Djfzr.p12.waves=false) + strict rejection of all 8 compliance redline opcodes.
 */
public final class P12AllWavesRegression {
  private static final int[] REDLINE_OPCODES = {
    0x0019, 0x764E, 0xA528, 0x35DF, 0x38F0, 0xA14C, 0xD9D9, 0xDCE6
  };
  private static int assertions;

  private P12AllWavesRegression() {}

  private static synchronized void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12 regression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session clientSession = new Session("p12-test-" + characterId, null, null);
    clientSession.characterId(characterId);
    clientSession.playerSerial(serial);
    clientSession.account(accountName);
    return clientSession;
  }

  // 仅为隔离回归建立真实类型的公开身份投影，不载入存档或帐号凭证。
  private static void seedFriendDirectory(Database database) throws Exception {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE,"
          + "banned INTEGER NOT NULL DEFAULT 0)");
      statement.execute("CREATE TABLE character_tutorial_state(character_id INTEGER NOT NULL,"
          + "tutorial_id TEXT NOT NULL,PRIMARY KEY(character_id,tutorial_id))");
      statement.execute("INSERT INTO character_tutorial_state VALUES(7001,'TUT_COMBAT_01')");
      statement.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,"
          + "name TEXT,level INTEGER,delete_at TEXT,class_id INTEGER NOT NULL DEFAULT 1)");
      statement.execute("INSERT INTO account(id,login) VALUES (42014002,'AetherTester'),(998877,'BestPal'),"
          + "(998878,'SoulMate'),(998879,'AetherAlly'),(998880,'Spammer'),(998881,'BlockLogin'),(998882,'HostLogin')");
      statement.execute("INSERT INTO game_character(id,account_id,name,level,delete_at) VALUES (7001,42014002,'AetherTester',39,NULL),"
          + "(7002,998877,'BestPal',33,NULL),(7003,998878,'SoulMate',34,NULL),"
          + "(7004,998879,'AetherAlly',65,NULL),(7005,998880,'Spammer',36,NULL),"
          + "(7006,998881,'BlockChar',37,NULL),(7007,998882,'HostChar',65,NULL)");
    }
  }

  private static void verifyFriendDirectory(Path path) throws Exception {
    try (Database directory = new Database(path.toString())) {
      try {
        seedFriendDirectory(directory);
        Session actor = makeSession(7001, 42001, "AetherTester");
        actor.accountId(42014002L);
        verifyFriendIdentities(directory, actor);
        verifySocialMemoSanitization(directory, actor);
        verifyFriendInviteResponseGuards(directory, actor);
        verifyMentorSecurity(directory, actor);
        verifyBlocklistEnforcement(directory, actor);
        verifyBidirectionalCleanupAndBlockAccept(directory);
        verifyTutorialIdentity(directory, actor);
        verifyAggroTargetRoomState(directory, actor);
      } finally {
        P12WaveRouter.shutdownBatchEngine(directory);
      }
    } finally {
      Files.deleteIfExists(path);
      Files.deleteIfExists(Path.of(path + "-wal"));
      Files.deleteIfExists(Path.of(path + "-shm"));
    }
  }

  private static void verifyTutorialIdentity(Database database, Session clientSession) {
    List<Packet> sink = new ArrayList<>();
    byte[] tutBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("AetherTester"))
            .bytes(RoleListBuilder.wstr("TUT_COMBAT_01"))
            .toByteArray();
    P12WaveRouter.dispatch(
        database, clientSession, new Packet(P12EventSessionService.OP_REMOVE_TUTORIAL, tutBody), sink::add);
    Map<String, Object> decTut =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_REMOVE_TUTORIAL), sink.get(0).body());
    check("TUT_COMBAT_01".equals(decTut.get("TutorialId")), "0x136A RemoveTutorial second wstring decoded");
  }

  private static void verifyAggroTargetRoomState(Database database, Session actor) {
    byte[] identityBody = new PacketWriter().u32(0).u32(actor.playerSerial()).toByteArray();
    actor.stageRoom().combat().noteFrame(actor, 0, 0x1DD9, identityBody);
    check(
        P12ProgressionMiscService.currentAggroTarget(actor.stageRoom()) == null,
        "room aggro target starts null");

    byte[] setBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("AetherTester")).u8(1).toByteArray();
    Map<String, Object> setReply =
        dispatchAndDecode(database, actor, P12ProgressionMiscService.OP_SET_AGGRO_TARGET, setBody);
    check("AetherTester".equals(setReply.get("PlayerId")), "0xCD02 set reply PlayerId");
    check(Boolean.TRUE.equals(setReply.get("IsSet")), "0xCD02 set reply IsSet=true");
    P12ProgressionMiscService.AggroTargetState active =
        P12ProgressionMiscService.currentAggroTarget(actor.stageRoom());
    check(
        active != null
            && active.isSet()
            && active.playerSerial() == actor.playerSerial()
            && "AetherTester".equals(active.playerName())
            && active.updatedAtMs() > 0L,
        "0xCD02 persists room-scoped aggro target state");

    byte[] clearBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("AetherTester")).u8(0).toByteArray();
    Map<String, Object> clearReply =
        dispatchAndDecode(
            database, actor, P12ProgressionMiscService.OP_SET_AGGRO_TARGET, clearBody);
    check("AetherTester".equals(clearReply.get("PlayerId")), "0xCD02 clear reply PlayerId");
    check(Boolean.FALSE.equals(clearReply.get("IsSet")), "0xCD02 clear reply IsSet=false");
    P12ProgressionMiscService.AggroTargetState cleared =
        P12ProgressionMiscService.currentAggroTarget(actor.stageRoom());
    check(
        cleared != null
            && !cleared.isSet()
            && cleared.playerSerial() == actor.playerSerial()
            && "AetherTester".equals(cleared.playerName())
            && cleared.updatedAtMs() >= active.updatedAtMs(),
        "0xCD02 updates room-scoped aggro target state to cleared");
  }

  private static void verifyFriendIdentities(Database database, Session clientSession) {
    int characterId = clientSession.characterId();
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(
            P12SocialService.OP_ADD_FRIEND,
            new PacketWriter()
                .bytes(RoleListBuilder.wstr("AetherAlly"))
                .bytes(RoleListBuilder.wstr("AetherTester"))
                .toByteArray()),
        sink::add);
    Map<String, Object> addFriend =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_ADD_FRIEND), sink.get(0).body());
    String expectedApplyHdr =
        OpcodeHash.hash16("FriendApply") + ":" + OpcodeHash.hash16("Apple::FriendApplyInfo");
    check(expectedApplyHdr.equals(addFriend.get("FriendApply")), "AddFriend Apple::FriendApplyInfo");
    check("AetherAlly".equals(addFriend.get("CharacterName")), "FriendApplyInfo CharacterName set");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Spammer")),
        sink::add);
    Map<String, Object> block =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_ADD_BLOCKING), sink.get(0).body());
    String expectedBlockHdr =
        OpcodeHash.hash16("BlockingInfo") + ":" + OpcodeHash.hash16("Apple::BlockingInfo");
    check(expectedBlockHdr.equals(block.get("BlockingInfo")), "BlockingInfo struct header");

    sink.clear();
    P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(
            P12FriendMentorService.OP_ADD_BEST_FRIEND,
            new PacketWriter().bytes(RoleListBuilder.wstr("SoulMate")).u64(998878L).toByteArray()),
        sink::add);
    check(
        hasBestFriend(database, characterId, "SoulMate"),
        "Wave 3 BestFriend persisted");

    Session bestPal = makeSession(7002, 42002, "BestPal");
    bestPal.accountId(998877L);
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        bestPal,
        new Packet(
            P12FriendMentorService.OP_ADD_BEST_FRIEND,
            new PacketWriter().bytes(RoleListBuilder.wstr("AetherTester")).u64(42014002L).toByteArray()),
        sink::add);
    check(
        hasBestFriend(database, 7002, "AetherTester"),
        "BestPal incoming best-friend invite persisted");

    sink.clear();
    byte[] bfBody = new PacketWriter().u32(2).u64(998877L).bytes(RoleListBuilder.wstr("BestPal")).toByteArray();
    P12WaveRouter.dispatch(
        database, clientSession, new Packet(P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bfBody), sink::add);
    Map<String, Object> rejectedBf =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND), sink.get(0).body());
    check(((Number) rejectedBf.get("Result")).intValue() != 0, "second best friend rejected while SoulMate bound");

    sink.clear();
    P12WaveRouter.dispatch(
        database, clientSession, new Packet(P12FriendMentorService.OP_CANCEL_BEST_FRIEND, new byte[0]), sink::add);
    check(!hasBestFriend(database, characterId, "SoulMate"), "SoulMate best friend cancelled");

    sink.clear();
    P12WaveRouter.dispatch(
        database, clientSession, new Packet(P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bfBody), sink::add);
    Map<String, Object> decBf =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND), sink.get(0).body());
    check(
        ((Number) decBf.get("AcceptType")).intValue() == 2
            && ((Number) decBf.get("TargetOidAccount")).longValue() == 998877L
            && "BestPal".equals(decBf.get("TargetAccountId")),
        "0xA682 ResponseAddBestFriend offsets 0/4/12 decoded");
  }

  private static boolean hasBestFriend(Database database, int characterId, String targetLogin) {
    try (Connection conn = database.open();
        java.sql.PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM p12_best_friend_relation WHERE character_id=? AND target_login=? LIMIT 1")) {
      ps.setInt(1, characterId);
      ps.setString(2, targetLogin);
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private static int bestFriendCount(Database database, int characterId) {
    try (Connection conn = database.open();
        java.sql.PreparedStatement ps = conn.prepareStatement(
            "SELECT count(*) FROM p12_best_friend_relation WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private static Map<String, Object> dispatchAndDecode(
      Database database, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(database, session, new Packet(opcode, body), sink::add);
    check(sink.size() == 1, "expected 1 reply for op=" + opcode);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static boolean replySucceeded(Map<String, Object> decoded) {
    Object value = decoded.get("Result");
    return value instanceof Boolean flag ? flag : ((Number) value).intValue() == 0;
  }

  private static String queryFriendMemo(
      Database database, int characterId, String targetName, String relationType) throws Exception {
    boolean best = "BEST_FRIEND".equals(relationType);
    String sql = best
        ? "SELECT memo FROM p12_best_friend_relation WHERE character_id=? AND target_login=?"
        : "SELECT memo FROM p12_friend_relation WHERE character_id=? AND target_name=? AND relation_type=?";
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, targetName);
      if (!best) {
        ps.setString(3, relationType);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "missing friend relation row for memo check: " + relationType);
        return rs.getString(1);
      }
    }
  }

  private static byte[] buildMemoRequest(int opcode, String target, String memo) {
    PacketWriter writer = new PacketWriter().bytes(RoleListBuilder.wstr(target));
    if (opcode == P12SocialService.OP_CHANGE_BLOCKING) {
      writer.bytes(RoleListBuilder.wstr("Memo"));
    }
    return writer.bytes(RoleListBuilder.wstr(memo)).toByteArray();
  }

  private static void verifyMemoRoute(
      Database database,
      Session actor,
      int opcode,
      String target,
      String relationType)
      throws Exception {
    int charId = actor.characterId();
    Map<String, Object> normal =
        dispatchAndDecode(database, actor, opcode, buildMemoRequest(opcode, target, "好友备注 Hello 🌙"));
    check(replySucceeded(normal), relationType + " normal memo accepted");
    check("好友备注 Hello 🌙".equals(normal.get("Memo")), relationType + " normal S2C memo");
    check(
        "好友备注 Hello 🌙".equals(queryFriendMemo(database, charId, target, relationType)),
        relationType + " normal DB memo");

    String rawMarkup = "<font color='#ff0000'>hi & ok</font>";
    String escapedMarkup = "&lt;font color='#ff0000'&gt;hi &amp; ok&lt;/font&gt;";
    Map<String, Object> markup =
        dispatchAndDecode(database, actor, opcode, buildMemoRequest(opcode, target, rawMarkup));
    check(replySucceeded(markup), relationType + " markup memo accepted and escaped");
    check(escapedMarkup.equals(markup.get("Memo")), relationType + " escaped S2C memo");
    check(
        escapedMarkup.equals(queryFriendMemo(database, charId, target, relationType)),
        relationType + " escaped DB memo");

    String emoji120 = "🌙".repeat(120);
    Map<String, Object> maxEmoji =
        dispatchAndDecode(database, actor, opcode, buildMemoRequest(opcode, target, emoji120));
    check(replySucceeded(maxEmoji), relationType + " 120-emoji memo accepted");
    check(
        emoji120.equals(queryFriendMemo(database, charId, target, relationType)),
        relationType + " 120-emoji DB memo");

    String amp120 = "&".repeat(120);
    String escapedAmp120 = "&amp;".repeat(120);
    Map<String, Object> maxEscaped =
        dispatchAndDecode(database, actor, opcode, buildMemoRequest(opcode, target, amp120));
    check(replySucceeded(maxEscaped), relationType + " 120-amp memo accepted");
    check(
        escapedAmp120.equals(maxEscaped.get("Memo"))
            && escapedAmp120.equals(queryFriendMemo(database, charId, target, relationType)),
        relationType + " 120-amp escaped memo");

    for (String bad :
        List.of(
            "A".repeat(10_000),
            "a".repeat(121),
            "🌙".repeat(121),
            "hi\u202Eok",
            "hi\nok",
            "hi\tok",
            "hi\u0007ok",
            "hi\u2028ok",
            "hi\u2029ok")) {
      Map<String, Object> rejected =
          dispatchAndDecode(database, actor, opcode, buildMemoRequest(opcode, target, bad));
      check(!replySucceeded(rejected), relationType + " invalid memo rejected");
      check(
          escapedAmp120.equals(queryFriendMemo(database, charId, target, relationType)),
          relationType + " rejected memo preserved DB value");
    }

    Map<String, Object> cleared =
        dispatchAndDecode(database, actor, opcode, buildMemoRequest(opcode, target, ""));
    check(replySucceeded(cleared), relationType + " empty memo clears memo");
    check("".equals(cleared.get("Memo")), relationType + " cleared S2C memo");
    check(
        "".equals(queryFriendMemo(database, charId, target, relationType)),
        relationType + " cleared DB memo");
  }

  private static void verifySocialMemoSanitization(Database database, Session actor)
      throws Exception {
    verifyMemoRoute(database, actor, P12SocialService.OP_CHANGE_MEMO, "AetherAlly", "FRIEND");
    verifyMemoRoute(database, actor, P12FriendMentorService.OP_UPDATE_BEST_MEMO, "BestPal", "BEST_FRIEND");
    verifyMemoRoute(database, actor, P12SocialService.OP_CHANGE_BLOCKING, "Spammer", "BLOCKED");
  }

  private static void verifyFriendInviteResponseGuards(Database database, Session clientSession) {
    P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    Session soulMate = makeSession(7003, 42003, "SoulMate");
    soulMate.accountId(998878L);
    Session ally = makeSession(7004, 42004, "AetherAlly");
    ally.accountId(998879L);
    verifyFriendDeclineGuards(database, stateDao, clientSession, soulMate, ally);
    verifyForgedInviteResponses(database, stateDao, clientSession, ally);
  }

  private static void verifyFriendDeclineGuards(
      Database database, P12WaveStateDao stateDao, Session clientSession, Session soulMate, Session ally) {
    byte[] declineEstablishedBf =
        new PacketWriter().u32(0).u64(998877L).bytes(RoleListBuilder.wstr("BestPal")).toByteArray();
    check(
        !replySucceeded(
            dispatchAndDecode(
                database, clientSession, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, declineEstablishedBf)),
        "decline must reject established reciprocal best friend");
    check(
        hasBestFriend(database, 7002, "AetherTester"),
        "decline must not delete peer row of established best friend");

    check(
        replySucceeded(
            dispatchAndDecode(
                database,
                ally,
                P12FriendMentorService.OP_ADD_BEST_FRIEND,
                new PacketWriter().bytes(RoleListBuilder.wstr("SoulMate")).u64(998878L).toByteArray())),
        "ally sends pending best-friend invite to SoulMate");
    byte[] declinePendingBf =
        new PacketWriter().u32(0).u64(998879L).bytes(RoleListBuilder.wstr("AetherAlly")).toByteArray();
    check(
        replySucceeded(
            dispatchAndDecode(
                database, soulMate, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, declinePendingBf)),
        "decline pending best-friend invite returns Result=0");
    check(
        !hasBestFriend(database, 7004, "SoulMate"),
        "decline pending best-friend invite deletes sender row");
    check(
        !replySucceeded(
            dispatchAndDecode(
                database, soulMate, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, declinePendingBf)),
        "repeat best-friend decline without pending invite fails");

    byte[] declinePendingFriend =
        new PacketWriter()
            .u32(0)
            .bytes(RoleListBuilder.wstr("AetherTester"))
            .bytes(RoleListBuilder.wstr("AetherAlly"))
            .toByteArray();
    check(
        replySucceeded(
            dispatchAndDecode(database, ally, P12SocialService.OP_RESPONSE_ADD_FRIEND, declinePendingFriend)),
        "decline pending friend invite returns Result=0");
    check(
        stateDao.loadFriendRelations(7001).get("AetherAlly") == null,
        "decline pending friend invite deletes sender row");
    check(
        !replySucceeded(
            dispatchAndDecode(database, ally, P12SocialService.OP_RESPONSE_ADD_FRIEND, declinePendingFriend)),
        "repeat friend decline without pending invite fails");
  }

  private static void verifyForgedInviteResponses(
      Database database, P12WaveStateDao stateDao, Session clientSession, Session ally) {
    P12WaveRouter.dispatch(
        database, ally, new Packet(P12FriendMentorService.OP_UPDATE_FRIEND_OPTION, new byte[] {1}), p -> {});
    for (int mode : new int[] {1, 2}) {
      byte[] forgedFriend =
          new PacketWriter()
              .u32(mode)
              .bytes(RoleListBuilder.wstr("AetherAlly"))
              .bytes(RoleListBuilder.wstr("AetherTester"))
              .toByteArray();
      check(
          !replySucceeded(
              dispatchAndDecode(database, clientSession, P12SocialService.OP_RESPONSE_ADD_FRIEND, forgedFriend)),
          "friend response without pending invite rejected under deny mode=" + mode);
      byte[] forgedBf =
          new PacketWriter().u32(mode).u64(998879L).bytes(RoleListBuilder.wstr("AetherAlly")).toByteArray();
      check(
          !replySucceeded(
              dispatchAndDecode(
                  database, clientSession, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, forgedBf)),
          "best-friend response without pending invite rejected under deny mode=" + mode);
    }
    check(
        stateDao.loadFriendRelations(7001).get("AetherAlly") == null,
        "forged responses must not persist unilateral rows");
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = java.util.Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }


  private static long queryCount(Database database, String sql) throws Exception {
    try (Connection conn = database.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "count row present");
      return rs.getLong(1);
    }
  }

  private static void verifyMentorSecurity(Database database, Session actor) throws Exception {
    try (Connection conn = database.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR IGNORE INTO account(id,login,banned) VALUES (1,'MentorOneAcc',0),(998891,'BannedAcc',1)");
      st.execute("INSERT OR IGNORE INTO game_character(id,account_id,name,level,delete_at) VALUES "
          + "(1,1,'MentorOne',70,NULL),(7016,42014002,'AetherAlt',65,NULL),"
          + "(7017,998879,'DeletedChar',35,'2026-01-01'),(7018,998891,'BannedChar',35,NULL)");
    }
    Session mentorOne = makeSession(1, 42000, "MentorOneAcc");
    Session bestPal = makeSession(7002, 42002, "BestPal");
    Session aetherAlt = makeSession(7016, 42016, "AetherTester");
    Session aetherAlly = makeSession(7004, 42004, "AetherAlly");

    byte[] mentorOneRegBody =
        new PacketWriter()
            .u16(0)
            .bytes(RoleListBuilder.wstr("M1"))
            .bytes(RoleListBuilder.wstr("Hi"))
            .toByteArray();
    Map<String, Object> reg1 = dispatchAndDecode(database, mentorOne, P12FriendMentorService.OP_REGIST_MENTOR, mentorOneRegBody);
    check(((Number) reg1.get("Result")).intValue() == 0, "char 1 mentor regist ok");
    long char1RegistId = ((Number) reg1.get("OidRegist")).longValue();
    check(char1RegistId > 0 && "MentorOne".equals(reg1.get("CharacterName")), "char 1 regist authoritative name");

    byte[] applyChar1 = new PacketWriter().u64(char1RegistId).u64(1L).toByteArray();
    Map<String, Object> app1 = dispatchAndDecode(database, bestPal, P12FriendMentorService.OP_APPLY_MENTOR, applyChar1);
    check(((Number) app1.get("Result")).intValue() == 0, "cross-account apply to char 1 ok");
    long char1ApplyId = ((Number) app1.get("OidApply")).longValue();

    // 1. Unselected session (characterId == 0) rejected on all 11 mentor opcodes; char 1 untouched
    Session unselected = makeSession(0, 99999, "AetherTester");
    int[] allMentorOps = {
      P12FriendMentorService.OP_REGIST_MENTOR, P12FriendMentorService.OP_DELETE_MENTOR,
      P12FriendMentorService.OP_APPLY_MENTOR, P12FriendMentorService.OP_REPLY_MENTOR,
      P12FriendMentorService.OP_BREAK_MENTOR, P12FriendMentorService.OP_BREAK_MENTOR_AGREE,
      P12FriendMentorService.OP_MENTOR_APPLY_LIST, P12FriendMentorService.OP_MENTOR_REGIST_LIST,
      P12FriendMentorService.OP_MENTOR_BOARD_LIST, P12FriendMentorService.OP_MENTOR_BOARD_POST,
      P12FriendMentorService.OP_MENTOR_BOARD_REPLY
    };
    for (int op : allMentorOps) {
      byte[] payload = op == P12FriendMentorService.OP_APPLY_MENTOR ? applyChar1
          : (op == P12FriendMentorService.OP_REPLY_MENTOR ? new PacketWriter().u64(char1ApplyId).toByteArray() : new byte[0]);
      List<Packet> deniedSink = new ArrayList<>();
      boolean handled = P12WaveRouter.dispatch(database, unselected, new Packet(op, payload), deniedSink::add);
      check(!handled && deniedSink.isEmpty(), "unselected session rejected by router for 0x" + Integer.toHexString(op));
    }
    Session wrongOwner = makeSession(1, 99998, "AetherTester");
    check(((Number) dispatchAndDecode(database, wrongOwner, P12FriendMentorService.OP_DELETE_MENTOR, new byte[0]).get("Result")).intValue() != 0,
        "mismatched owner rejected for OP_DELETE_MENTOR");
    check(queryCount(database, "SELECT COUNT(*) FROM p12_mentor_registration WHERE id=" + char1RegistId + " AND active=1") == 1,
        "char 1 registration untouched after spoofing");
    check(queryCount(database, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=" + char1ApplyId + " AND status='PENDING'") == 1,
        "char 1 binding untouched after spoofing");

    // 2. EmbeddedChannel requires NativeRequestEnvelope
    EmbeddedChannel channel = new EmbeddedChannel();
    long allyRegistId;
    try {
      Session netAlly = new Session("p12-net-ally", channel, null);
      netAlly.characterId(7004);
      netAlly.playerSerial(42004);
      netAlly.account("AetherAlly");
      byte[] validRegistBody =
          new PacketWriter()
              .u16(0)
              .bytes(RoleListBuilder.wstr("M"))
              .bytes(RoleListBuilder.wstr("Hi"))
              .toByteArray();
      Map<String, Object> bareDenied = dispatchAndDecode(database, netAlly, P12FriendMentorService.OP_REGIST_MENTOR, validRegistBody);
      check(((Number) bareDenied.get("Result")).intValue() != 0, "bare mentor packet rejected on real channel");
      check(queryCount(database, "SELECT COUNT(*) FROM p12_mentor_registration WHERE character_id=7004 AND active=1") == 0,
          "bare packet did not persist registration");
      byte[] wrapped = wrapNativeEnvelope(P12FriendMentorService.OP_REGIST_MENTOR, validRegistBody, 1);
      Map<String, Object> envOk = dispatchAndDecode(database, netAlly, P12FriendMentorService.OP_REGIST_MENTOR, wrapped);
      check(((Number) envOk.get("Result")).intValue() == 0, "enveloped mentor packet accepted on real channel");
      allyRegistId = ((Number) envOk.get("OidRegist")).longValue();
    } finally {
      channel.finishAndReleaseAll();
    }

    // 3. Invalid OP_APPLY_MENTOR payloads rejected without clamping to 1L or fallback registerMentor
    byte[] altRegistBody =
        new PacketWriter()
            .u16(0)
            .bytes(RoleListBuilder.wstr("Alt"))
            .bytes(RoleListBuilder.wstr("Hi"))
            .toByteArray();
    Map<String, Object> altReg = dispatchAndDecode(database, aetherAlt, P12FriendMentorService.OP_REGIST_MENTOR, altRegistBody);
    check(((Number) altReg.get("Result")).intValue() == 0, "alt mentor regist ok");
    long altRegistId = ((Number) altReg.get("OidRegist")).longValue();
    long regCountBefore = queryCount(database, "SELECT COUNT(*) FROM p12_mentor_registration");
    long bindCountBefore = queryCount(database, "SELECT COUNT(*) FROM p12_mentor_binding");
    List<byte[]> badApplies = List.of(
        new byte[0],
        new byte[15],
        new PacketWriter().u64(-1L).u64(7004L).toByteArray(),
        new PacketWriter().u64(0L).u64(0L).toByteArray(),
        new PacketWriter().u64(0L).u64(-1L).toByteArray(),
        new PacketWriter().u64(0L).u64(7001L).toByteArray(),
        new PacketWriter().u64(0L).u64(99999L).toByteArray(),
        new PacketWriter().u64(0L).u64(7017L).toByteArray(),
        new PacketWriter().u64(0L).u64(7018L).toByteArray(),
        new PacketWriter().u64(altRegistId).u64(7016L).toByteArray(),
        new PacketWriter().u64(0L).u64(7003L).toByteArray(),
        new PacketWriter().u64(char1RegistId).u64(7004L).toByteArray());
    for (byte[] bad : badApplies) {
      Map<String, Object> denied = dispatchAndDecode(database, actor, P12FriendMentorService.OP_APPLY_MENTOR, bad);
      check(((Number) denied.get("Result")).intValue() != 0, "invalid OP_APPLY_MENTOR rejected len=" + bad.length);
    }
    check(queryCount(database, "SELECT COUNT(*) FROM p12_mentor_registration") == regCountBefore,
        "invalid OP_APPLY_MENTOR did not insert registration");
    check(queryCount(database, "SELECT COUNT(*) FROM p12_mentor_binding") == bindCountBefore,
        "invalid OP_APPLY_MENTOR did not insert binding");

    // 4. Unauthorized / invalid OP_REPLY_MENTOR rejected
    byte[] replyChar1 = new PacketWriter().u64(char1ApplyId).u8(1).toByteArray();
    check(((Number) dispatchAndDecode(database, actor, P12FriendMentorService.OP_REPLY_MENTOR, replyChar1).get("Result")).intValue() != 0,
        "third-party OP_REPLY_MENTOR rejected");
    check(((Number) dispatchAndDecode(database, mentorOne, P12FriendMentorService.OP_REPLY_MENTOR, new byte[4]).get("Result")).intValue() != 0,
        "short OP_REPLY_MENTOR rejected");
    check(((Number) dispatchAndDecode(database, mentorOne, P12FriendMentorService.OP_REPLY_MENTOR, new PacketWriter().u64(999999L).u8(1).toByteArray()).get("Result")).intValue() != 0,
        "missing applyId OP_REPLY_MENTOR rejected");
    check(queryCount(database, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=" + char1ApplyId + " AND status='PENDING'") == 1,
        "binding remains PENDING after unauthorized reply");
    check(((Number) dispatchAndDecode(database, mentorOne, P12FriendMentorService.OP_REPLY_MENTOR, replyChar1).get("Result")).intValue() == 0,
        "mentor OP_REPLY_MENTOR accept ok");
    check(((Number) dispatchAndDecode(database, mentorOne, P12FriendMentorService.OP_REPLY_MENTOR, replyChar1).get("Result")).intValue() != 0,
        "duplicate OP_REPLY_MENTOR rejected");

    // 5. Normal cross-account lifecycle
    byte[] applyAlly = new PacketWriter().u64(allyRegistId).u64(7004L).toByteArray();
    Map<String, Object> allyApp = dispatchAndDecode(database, actor, P12FriendMentorService.OP_APPLY_MENTOR, applyAlly);
    check(((Number) allyApp.get("Result")).intValue() == 0, "valid cross-account OP_APPLY_MENTOR ok");
    long allyApplyId = ((Number) allyApp.get("OidApply")).longValue();
    check(((Number) dispatchAndDecode(database, aetherAlly, P12FriendMentorService.OP_REPLY_MENTOR,
        new PacketWriter().u64(allyApplyId).u8(1).toByteArray()).get("Result")).intValue() == 0,
        "mentor reply accept ok");
    List<Packet> applyListFrames = new ArrayList<>();
    check(P12WaveRouter.dispatch(database, actor, new Packet(P12FriendMentorService.OP_MENTOR_APPLY_LIST, new byte[0]), applyListFrames::add)
        && applyListFrames.size() == 1 && new PacketReader(applyListFrames.getFirst().body()).u32() == 0L,
        "OP_MENTOR_APPLY_LIST ok");
    check(((Number) dispatchAndDecode(database, actor, P12FriendMentorService.OP_BREAK_MENTOR, new byte[0]).get("Result")).intValue() != 0,
        "OP_BREAK_MENTOR with empty body rejected");
    check(((Number) dispatchAndDecode(database, actor, P12FriendMentorService.OP_BREAK_MENTOR,
        new PacketWriter().u32(P12FriendMentorService.BREAK_REQUEST_FORCE).u64(allyApplyId).toByteArray()).get("Result")).intValue() == 0,
        "OP_BREAK_MENTOR with targeted bindingId ok");
    check(queryCount(database, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=" + allyApplyId + " AND status='BROKEN'") == 1,
        "binding transitioned to BROKEN");
    check(((Number) dispatchAndDecode(database, aetherAlly, P12FriendMentorService.OP_DELETE_MENTOR,
        new PacketWriter().u64(allyRegistId).u64(0L).toByteArray()).get("Result")).intValue() == 0,
        "OP_DELETE_MENTOR ok");
    check(queryCount(database, "SELECT COUNT(*) FROM p12_mentor_registration WHERE id=" + allyRegistId + " AND active=0") == 1,
        "registration deactivated after OP_DELETE_MENTOR");
  }


  private static boolean isAccepted(Map<String, Object> decoded) {
    Object value = decoded.get("Result");
    return value instanceof Boolean flag ? flag : ((Number) value).intValue() == 0;
  }

  private static void verifyBlocklistEnforcement(Database database, Session unusedActor) {
    Session host = makeSession(7007, 42007, "HostLogin");
    host.accountId(998882L);
    Session blocked = makeSession(7006, 42006, "BlockLogin");
    blocked.accountId(998881L);
    P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));

    check(
        isAccepted(
            dispatchAndDecode(
                database,
                host,
                P12FriendMentorService.OP_ADD_BEST_FRIEND,
                new PacketWriter().bytes(RoleListBuilder.wstr("BlockLogin")).u64(998881L).toByteArray())),
        "host adds BlockLogin as best friend");
    check(
        isAccepted(
            dispatchAndDecode(
                database,
                blocked,
                P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND,
                new PacketWriter().u32(2).u64(998882L).bytes(RoleListBuilder.wstr("HostLogin")).toByteArray())),
        "BlockChar accepts HostLogin as best friend");

    check(
        isAccepted(
            dispatchAndDecode(
                database,
                host,
                P12FriendMentorService.OP_ADD_BLOCKING,
                RoleListBuilder.wstr("BlockChar"))),
        "host blocks BlockChar");
    Map<String, String> hostRelations = stateDao.loadFriendRelations(host.characterId());
    check("BLOCKED".equals(hostRelations.get("BlockChar")), "BlockChar recorded as BLOCKED");
    check(!hasBestFriend(database, host.characterId(), "BlockLogin")
            && !hasBestFriend(database, blocked.characterId(), "HostLogin"),
        "blocking cleared BEST_FRIEND to BlockLogin");

    byte[] addFriendBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("HostChar"))
            .bytes(RoleListBuilder.wstr("BlockChar"))
            .toByteArray();
    byte[] addBestBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("HostLogin")).u64(998882L).toByteArray();
    long hostRegistId =
        P12FriendMentorService.registerMentor(stateDao, 7007, "HostChar", 1, "Host", "Help");
    byte[] applyMentorBody = new PacketWriter().u64(hostRegistId).u64(7007L).toByteArray();

    check(!isAccepted(dispatchAndDecode(database, blocked, P12FriendMentorService.OP_ADD_FRIEND, addFriendBody)),
        "blocked user cannot add friend");
    check(!isAccepted(dispatchAndDecode(database, blocked, P12FriendMentorService.OP_ADD_BEST_FRIEND, addBestBody)),
        "blocked user cannot add best friend");
    check(!isAccepted(dispatchAndDecode(database, blocked, P12FriendMentorService.OP_SEND_BEST_PRESENT, new byte[0])),
        "blocked user cannot send best present");
    check(!isAccepted(dispatchAndDecode(database, blocked, P12FriendMentorService.OP_APPLY_MENTOR, applyMentorBody)),
        "blocked user cannot apply mentor");
    byte[] hostAddFriendBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("BlockChar"))
            .bytes(RoleListBuilder.wstr("HostChar"))
            .toByteArray();
    byte[] hostAddBestBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("BlockLogin")).u64(998881L).toByteArray();
    check(!isAccepted(dispatchAndDecode(database, host, P12FriendMentorService.OP_ADD_FRIEND, hostAddFriendBody)),
        "blocker cannot add blocked user as friend");
    check(!isAccepted(dispatchAndDecode(database, host, P12FriendMentorService.OP_ADD_BEST_FRIEND, hostAddBestBody)),
        "blocker cannot add blocked user as best friend");
    check(P12FriendMentorService.listBindings(stateDao, 7007).isEmpty(),
        "blocked mentor apply created no binding");

    check(
        isAccepted(
            dispatchAndDecode(
                database,
                host,
                P12FriendMentorService.OP_DELETE_BLOCKING,
                RoleListBuilder.wstr("BlockChar"))),
        "host unblocks BlockChar");
    check(isAccepted(dispatchAndDecode(database, blocked, P12FriendMentorService.OP_ADD_FRIEND, addFriendBody)),
        "unblocked user can add friend");
    check(isAccepted(dispatchAndDecode(database, blocked, P12FriendMentorService.OP_ADD_BEST_FRIEND, addBestBody)),
        "unblocked user can add best friend");
    check(isAccepted(dispatchAndDecode(database, blocked, P12FriendMentorService.OP_APPLY_MENTOR, applyMentorBody)),
        "unblocked user can apply mentor");
    check(P12FriendMentorService.listBindings(stateDao, 7007).size() == 1,
        "unblocked mentor apply created binding");
  }

  private static void verifyBidirectionalCleanupAndBlockAccept(Database database) throws Exception {
    P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    Session host = makeSession(7007, 42007, "HostLogin");
    host.accountId(998882L);
    Session peer = makeSession(7006, 42006, "BlockLogin");
    peer.accountId(998881L);

    // Complete pending invites left by verifyBlocklistEnforcement into mutual FRIEND + BEST_FRIEND
    byte[] hostAcceptFriend = new PacketWriter()
        .u32(1)
        .bytes(RoleListBuilder.wstr("BlockChar"))
        .bytes(RoleListBuilder.wstr("HostChar"))
        .toByteArray();
    byte[] hostAcceptBest = new PacketWriter()
        .u32(2)
        .u64(998881L)
        .bytes(RoleListBuilder.wstr("BlockLogin"))
        .toByteArray();
    byte[] peerAddFriend = new PacketWriter()
        .bytes(RoleListBuilder.wstr("HostChar"))
        .bytes(RoleListBuilder.wstr("BlockChar"))
        .toByteArray();
    byte[] hostDeleteFriend = new PacketWriter()
        .bytes(RoleListBuilder.wstr("BlockChar"))
        .bytes(RoleListBuilder.wstr("HostChar"))
        .toByteArray();
    byte[] peerAddBest = new PacketWriter()
        .bytes(RoleListBuilder.wstr("HostLogin"))
        .u64(998882L)
        .toByteArray();

    check(replySucceeded(dispatchAndDecode(database, host, P12SocialService.OP_RESPONSE_ADD_FRIEND, hostAcceptFriend)),
        "host accepts friend from peer");
    check(replySucceeded(dispatchAndDecode(database, host, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, hostAcceptBest)),
        "host accepts best friend from peer");
    check(!replySucceeded(dispatchAndDecode(database, peer, P12FriendMentorService.OP_CANCEL_ADD_FRIEND, peerAddFriend)),
        "cancel_add_friend rejected on established friendship");

    // Host unilaterally deletes friend and cancels best friend; peer's side must have zero orphan rows
    check(replySucceeded(dispatchAndDecode(database, host, P12FriendMentorService.OP_DELETE_FRIEND, hostDeleteFriend)),
        "host deletes friend");
    check(replySucceeded(dispatchAndDecode(database, host, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, new byte[0])),
        "host cancels best friend");
    check(stateDao.loadFriendRelations(7006).isEmpty() && bestFriendCount(database, 7006) == 0,
        "peer has zero orphan rows after host removal");
    check(!replySucceeded(dispatchAndDecode(database, peer, P12FriendMentorService.OP_DELETE_FRIEND, peerAddFriend)),
        "peer repeat delete friend rejected");
    check(!replySucceeded(dispatchAndDecode(database, peer, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, new byte[0])),
        "peer repeat cancel best friend rejected");

    // Re-establish mutual FRIEND + BEST_FRIEND, then peer enables deny and blocks host directly
    check(replySucceeded(dispatchAndDecode(database, peer, P12SocialService.OP_ADD_FRIEND, peerAddFriend)),
        "peer re-adds host");
    check(replySucceeded(dispatchAndDecode(database, host, P12SocialService.OP_RESPONSE_ADD_FRIEND, hostAcceptFriend)),
        "host re-accepts friend");
    check(replySucceeded(dispatchAndDecode(database, peer, P12FriendMentorService.OP_ADD_BEST_FRIEND, peerAddBest)),
        "peer re-adds best friend");
    check(replySucceeded(dispatchAndDecode(database, host, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, hostAcceptBest)),
        "host re-accepts best friend");

    P12WaveRouter.dispatch(
        database, peer, new Packet(P12FriendMentorService.OP_UPDATE_FRIEND_OPTION, new byte[] {1}), p -> {});
    check(replySucceeded(dispatchAndDecode(
            database, peer, P12SocialService.OP_ADD_BLOCKING, RoleListBuilder.wstr("HostChar"))),
        "peer blocks host");
    check(stateDao.loadFriendRelations(7007).isEmpty() && bestFriendCount(database, 7007) == 0
            && bestFriendCount(database, 7006) == 0,
        "host friendly rows cleared on block");
    Map<String, String> peerAfterBlock = stateDao.loadFriendRelations(7006);
    check(peerAfterBlock.size() == 1 && "BLOCKED".equals(peerAfterBlock.get("HostChar")),
        "peer retains only BLOCKED row");
    for (int mode : new int[] {1, 2}) {
      byte[] forgedFriend = new PacketWriter()
          .u32(mode)
          .bytes(RoleListBuilder.wstr("BlockChar"))
          .bytes(RoleListBuilder.wstr("HostChar"))
          .toByteArray();
      byte[] forgedBest = new PacketWriter()
          .u32(mode)
          .u64(998881L)
          .bytes(RoleListBuilder.wstr("BlockLogin"))
          .toByteArray();
      check(!replySucceeded(dispatchAndDecode(database, host, P12SocialService.OP_RESPONSE_ADD_FRIEND, forgedFriend)),
          "blocked host friend accept rejected mode=" + mode);
      check(!replySucceeded(dispatchAndDecode(database, host, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, forgedBest)),
          "blocked host best accept rejected mode=" + mode);
    }
    check(stateDao.loadFriendRelations(7007).isEmpty() && bestFriendCount(database, 7007) == 0,
        "no rows persisted for blocked host");
  }


  private static void verifySocialQuotasAndMentorLimits(Path path) throws Exception {
    try (Database quotaDb = new Database(path.toString())) {
      try {
        seedQuotaDirectory(quotaDb);
        Session actor = makeSession(7001, 42001, "QuotaActor");
        actor.accountId(420001L);
        verifyFriendAndBlockedQuotas(quotaDb, actor);
        verifyMentorQuotasAndDedup(quotaDb);
      } finally {
        P12WaveRouter.shutdownBatchEngine(quotaDb);
      }
    } finally {
      Files.deleteIfExists(path);
      Files.deleteIfExists(Path.of(path + "-wal"));
      Files.deleteIfExists(Path.of(path + "-shm"));
    }
  }

  private static void seedQuotaDirectory(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT NOT NULL UNIQUE, "
          + "level INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 5000, delete_at TEXT)");
      st.execute("INSERT INTO account(id,login) VALUES(420001,'QuotaActor'),(420002,'SameAcctPeer')");
      st.execute("INSERT INTO game_character(id,account_id,name,level,gold,delete_at) VALUES"
          + "(7001,420001,'QuotaActor',65,5000,NULL),(7002,420001,'QuotaAlt',50,5000,NULL)");
      for (int i = 1; i <= 105; i++) {
        long accId = 500000L + i;
        int charId = 8000 + i;
        int level = (i >= 11 && i <= 21) || i == 30 || i == 31 || i == 40 ? 65 : 30;
        st.execute("INSERT INTO account(id,login) VALUES(" + accId + ",'Peer" + i + "')");
        st.execute("INSERT INTO game_character(id,account_id,name,level,gold,delete_at) VALUES("
            + charId + "," + accId + ",'Peer" + i + "'," + level + ",5000,NULL)");
      }
      for (int i = 1; i <= 105; i++) {
        long accId = 600000L + i;
        int charId = 9000 + i;
        st.execute("INSERT INTO account(id,login) VALUES(" + accId + ",'Block" + i + "')");
        st.execute("INSERT INTO game_character(id,account_id,name,level,gold,delete_at) VALUES("
            + charId + "," + accId + ",'Block" + i + "',30,5000,NULL)");
      }
    }
  }

  private static int dispatchResultCode(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
    Object res = decoded.get("Result");
    return res instanceof Boolean b ? (b ? 0 : 1) : ((Number) res).intValue();
  }

  private static String existingFriendReceipt(Database db, int owner, String target) {
    String sql = "SELECT rowid,updated_at FROM p12_friend_relation WHERE character_id=? AND target_name=? AND relation_type='FRIEND'";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setInt(1, owner);
      query.setString(2, target);
      try (var rows = query.executeQuery()) {
        check(rows.next(), "original application persisted");
        return rows.getLong(1) + ":" + rows.getLong(2);
      }
    } catch (java.sql.SQLException failure) {
      throw new AssertionError("read original application", failure);
    }
  }

  private static void verifyFriendAndBlockedQuotas(Database db, Session actor) {
    for (int i = 1; i <= 100; i++) {
      byte[] body = new PacketWriter()
          .bytes(RoleListBuilder.wstr("Peer" + i))
          .bytes(RoleListBuilder.wstr("QuotaActor"))
          .toByteArray();
      check(dispatchResultCode(db, actor, P12SocialService.OP_ADD_FRIEND, body) == 0, "friend #" + i + " added");
    }
    byte[] friend101 = new PacketWriter()
        .bytes(RoleListBuilder.wstr("Peer101"))
        .bytes(RoleListBuilder.wstr("QuotaActor"))
        .toByteArray();
    check(dispatchResultCode(db, actor, P12SocialService.OP_ADD_FRIEND, friend101) != 0, "101st friend rejected");
    byte[] friend1Repeat = new PacketWriter()
        .bytes(RoleListBuilder.wstr("Peer1"))
        .bytes(RoleListBuilder.wstr("QuotaActor"))
        .toByteArray();
    String beforeRetry = existingFriendReceipt(db, actor.characterId(), "Peer1");
    check(dispatchResultCode(db, actor, P12SocialService.OP_ADD_FRIEND, friend1Repeat) == 0, "existing friend idempotent");
    check(beforeRetry.equals(existingFriendReceipt(db, actor.characterId(), "Peer1")),
        "repeating an application at capacity leaves its original row and timestamp untouched");
    check(dispatchResultCode(db, actor, P12FriendMentorService.OP_DELETE_FRIEND, friend1Repeat) == 0, "delete 1 friend");
    check(dispatchResultCode(db, actor, P12SocialService.OP_ADD_FRIEND, friend101) == 0, "101st friend allowed after delete");

    for (int i = 1; i <= 100; i++) {
      check(
          dispatchResultCode(db, actor, P12SocialService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Block" + i)) == 0,
          "blocked #" + i + " added");
    }
    check(
        dispatchResultCode(db, actor, P12SocialService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Block101")) != 0,
        "101st blocked rejected");
    check(
        dispatchResultCode(db, actor, P12SocialService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Peer2")) != 0,
        "friend-to-blocked conversion respects blocked limit");
    check(
        dispatchResultCode(db, actor, P12SocialService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Block1")) == 0,
        "existing blocked idempotent");
    check(
        dispatchResultCode(db, actor, P12FriendMentorService.OP_DELETE_BLOCKING, RoleListBuilder.wstr("Block1")) == 0,
        "delete 1 blocked");
    check(
        dispatchResultCode(db, actor, P12SocialService.OP_ADD_BLOCKING, RoleListBuilder.wstr("Block101")) == 0,
        "101st blocked allowed after delete");
  }

  private static void expectBusinessRejection(Runnable action, String label) {
    try {
      action.run();
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void verifyMentorQuotasAndDedup(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    long r7001 = P12FriendMentorService.registerMentor(dao, 7001L, "QuotaActor", 1, "M7001", "Help");
    expectBusinessRejection(
        () -> P12FriendMentorService.registerMentor(dao, 8001L, "Peer1", 1, "M8001", "Help"),
        "low-level character cannot register as mentor");
    expectBusinessRejection(() -> P12FriendMentorService.applyMentor(dao, r7001, 7001L, 7002L), "same account mentor");

    long b1 = P12FriendMentorService.applyMentor(dao, r7001, 7001L, 8001L);
    expectBusinessRejection(() -> P12FriendMentorService.applyMentor(dao, r7001, 7001L, 8001L), "duplicate pending pair");
    expectBusinessRejection(() -> P12FriendMentorService.applyMentor(dao, 0L, 8001L, 7001L), "reverse pending pair");
    check(P12FriendMentorService.replyMentor(dao, 7001L, b1, true), "accept first mentor binding");
    expectBusinessRejection(() -> P12FriendMentorService.applyMentor(dao, r7001, 7001L, 8001L), "duplicate active pair");
    P12FriendMentorService.recordMilestone(dao, b1, P12FriendMentorService.GRADUATION_POINTS);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET level=60 WHERE id=8001");
    }
    check(P12FriendMentorService.claimGraduation(dao, b1), "graduate pair once");
    expectBusinessRejection(() -> P12FriendMentorService.applyMentor(dao, r7001, 7001L, 8001L), "rebind graduated pair");
    expectBusinessRejection(() -> P12FriendMentorService.applyMentor(dao, 0L, 8001L, 7001L), "reverse graduated pair");

    // Partial unique index enforces pair uniqueness at SQLite level
    boolean indexBlocked = false;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
          + "VALUES(1,7001,8001,'PENDING',0,0,1)");
    } catch (java.sql.SQLException ex) {
      indexBlocked = true;
    }
    check(indexBlocked, "idx_p12_mentor_pair_unique blocks duplicate pair insert");

    // Pending application limit (10)
    for (int i = 1; i <= 10; i++) {
      long rM = P12FriendMentorService.registerMentor(dao, 8010L + i, "Peer" + (10 + i), 1, "M", "Help");
      P12FriendMentorService.applyMentor(dao, rM, 8010L + i, 8002L);
    }
    long r8021 = P12FriendMentorService.registerMentor(dao, 8021L, "Peer21", 1, "M", "Help");
    expectBusinessRejection(() -> P12FriendMentorService.applyMentor(dao, r8021, 8021L, 8002L), "11th pending rejected");

    // Apprentice active mentor limit (1) on concurrent pending replies
    long r8030 = P12FriendMentorService.registerMentor(dao, 8030L, "Peer30", 1, "M", "Help");
    long r8031 = P12FriendMentorService.registerMentor(dao, 8031L, "Peer31", 1, "M", "Help");
    long pA = P12FriendMentorService.applyMentor(dao, r8030, 8030L, 8003L);
    long pB = P12FriendMentorService.applyMentor(dao, r8031, 8031L, 8003L);
    check(P12FriendMentorService.replyMentor(dao, 8030L, pA, true), "first mentor accepted");
    check(!P12FriendMentorService.replyMentor(dao, 8031L, pB, true), "second mentor reply rejected at apprentice limit");

    // Mentor active apprentice limit (3) on concurrent pending replies + slot release after BROKEN
    long r8040 = P12FriendMentorService.registerMentor(dao, 8040L, "Peer40", 1, "M", "Help");
    long m1 = P12FriendMentorService.applyMentor(dao, r8040, 8040L, 8041L);
    long m2 = P12FriendMentorService.applyMentor(dao, r8040, 8040L, 8042L);
    long m3 = P12FriendMentorService.applyMentor(dao, r8040, 8040L, 8043L);
    long m4 = P12FriendMentorService.applyMentor(dao, r8040, 8040L, 8044L);
    check(P12FriendMentorService.replyMentor(dao, 8040L, m1, true), "mentor active slot 1");
    check(P12FriendMentorService.replyMentor(dao, 8040L, m2, true), "mentor active slot 2");
    check(P12FriendMentorService.replyMentor(dao, 8040L, m3, true), "mentor active slot 3");
    check(!P12FriendMentorService.replyMentor(dao, 8040L, m4, true), "mentor 4th active reply rejected");
    expectBusinessRejection(() -> P12FriendMentorService.applyMentor(dao, r8040, 8040L, 8045L), "mentor full on apply");
    P12FriendMentorService.breakMentorBinding(dao, 8041L, m1);
    expectBusinessRejection(
        () -> P12FriendMentorService.replyMentor(dao, 8040L, m4, true),
        "mentor reply blocked during unbind cooldown");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE p12_mentor_cooldown SET cooldown_until=0 WHERE character_id IN (8040,8041)");
    }
    check(P12FriendMentorService.replyMentor(dao, 8040L, m4, true), "mentor 4th reply succeeds after BROKEN frees slot and cooldown expires");
  }

  private static void verifyAll482Routes(Database database, Session clientSession) {
    int replyCount = 0;
    int statefulCount = 0;
    int overlapRejectedCount = 0;
    for (P12BinaryWireCodec.RouteSchema routeSchema : P12BinaryWireCodec.allRoutes().values()) {
      List<Packet> emitted = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(
              database, clientSession, new Packet(routeSchema.c2sOpcode(), new byte[0]), emitted::add);
      if (P12WaveRouter.isDirectOwnedOverlap(routeSchema.c2sOpcode())) {
        overlapRejectedCount++;
        check(!handled && emitted.isEmpty(), "direct-owned overlap rejected op=" + routeSchema.c2sOpcode());
        continue;
      }
      check(handled, "route handled op=" + routeSchema.c2sOpcode());
      if (routeSchema.emitsReply()) {
        replyCount++;
        check(emitted.size() == 1, "single S2C reply for op=" + routeSchema.c2sOpcode());
        Packet replyPacket = emitted.get(0);
        check(
            replyPacket.opcode() == routeSchema.s2cOpcode(),
            "S2C opcode matches schema for " + routeSchema.c2sMessage());
        if (routeSchema.c2sOpcode() == 34343) {
          verifySelectModeReplyWire(routeSchema, replyPacket.body());
        } else if (routeSchema.c2sOpcode() == org.jfzr.pvp.RaidInstanceService.OP_CREATE_RAID) {
          verifyCreateRaidReplyWire(replyPacket.body());
        } else if (routeSchema.c2sOpcode() == org.jfzr.pvp.RaidInstanceService.OP_REQ_RAID_LIST) {
          verifyRequestRaidListReplyWire(replyPacket.body());
        } else {
          Map<String, Object> decoded =
              org.jfzr.pvp.PvpMatchService.supports(routeSchema.c2sOpcode())
                  ? org.jfzr.pvp.PvpMatchService.decodeRoomReply(routeSchema, replyPacket.body())
                  : P12BinaryWireCodec.decodeReply(routeSchema, replyPacket.body());
          check(decoded != null, "round-trip decode succeeded for " + routeSchema.s2cMessage());
        }
      } else {
        statefulCount++;
        check(emitted.isEmpty(), "no reply emitted for stateful op=" + routeSchema.c2sOpcode());
      }
    }
    check(overlapRejectedCount == 20, "expected 20 direct-owned overlap routes rejected, got " + overlapRejectedCount);
    check(replyCount == 372, "expected 372 reply routes, got " + replyCount);
    check(statefulCount == 114, "expected 114 stateful ack routes, got " + statefulCount);
    SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(database);
    check(shared != null, "P12WaveRouter wired live shared SqliteWriteBatchEngine");
    check(shared.commits() >= 1L && shared.errors() == 0L, "shared batch engine 0 errors");
  }

  private static void verifySelectModeReplyWire(
      P12BinaryWireCodec.RouteSchema routeSchema, byte[] body) {
    org.jfzr.protocol.PacketReader reader = new org.jfzr.protocol.PacketReader(body);
    reader.u32(); // Result
    reader.u32(); // ActorSerial
    reader.u32(); // Type
    var listField = routeSchema.fields().get(3);
    check(reader.u16() == listField.tag16(), "SelectMode PlayerSerialList tag16");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "SelectMode PlayerSerialList array tag");
    int count = (int) reader.u32();
    check(count >= 1, "SelectMode PlayerSerialList non-empty after AutoMatching");
    for (int i = 0; i < count; i++) {
      reader.u32();
    }
    check(reader.remaining() == 0, "SelectMode reply has no unread trailing bytes");
  }

  private static void verifyCreateRaidReplyWire(byte[] body) {
    PacketReader r = new PacketReader(body);
    r.u32(); // Result
    r.u32(); // ConditionResult
    check(r.u16() == 23418 && r.u16() == 801, "CreateRaid RaidInfo struct header");
    r.u32(); // Serial
    r.u64(); // LeaderOidAccount
    check(r.u16() == 27739 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "CreateRaid Members header");
    int memberCount = (int) r.u32();
    check(memberCount >= 1, "CreateRaid Members non-empty");
    for (int i = 0; i < memberCount; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i)
          && r.u16() == org.jfzr.pvp.RaidInstanceService.RaidWire.MEMBER_ELEM_TYPE16,
          "CreateRaid Member item header");
      r.u64(); r.u64();
      check(org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe(r) != null, "Member name");
      r.u32(); r.u64(); r.u32(); r.u32(); r.u64(); r.u8(); r.u8(); r.u32(); r.u32(); r.u8();
    }
    check(org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe(r) != null, "CreateRaid Title");
    r.u32(); // RaidState
    check(org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe(r) != null, "CreateRaid RegionId");
    check(org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe(r) != null, "CreateRaid WaitingVillageId");
    r.u8(); // IsRecruit
    r.u32(); // StepNumber
    check(r.u16() == 45820 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "CreateRaid ClearLimitTime");
    r.u64();
    check(r.u16() == 2695 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "CreateRaid StageInfos header");
    int stageCount = (int) r.u32();
    for (int i = 0; i < stageCount; i++) {
      r.u32();
      check(r.u16() == P12BinaryWireCodec.mapValueTag16(i)
          && r.u16() == org.jfzr.pvp.RaidInstanceService.RaidWire.STAGE_INFO_VAL_TYPE16,
          "CreateRaid StageInfo entry header");
      r.u32(); r.u32();
    }
    r.u32(); // ProgressPoint
    check(org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe(r) != null, "CreateRaid AccountId");
    check(org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe(r) != null, "CreateRaid BlockReason");
    check(r.u16() == 38047 && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "CreateRaid BlockExpiration");
    r.u64();
    check(r.remaining() == 0, "CreateRaid reply has no unread trailing bytes");
  }

  private static void verifyRequestRaidListReplyWire(byte[] body) {
    PacketReader r = new PacketReader(body);
    r.u8(); // IsSuccess
    check(r.u16() == 37753 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "RequestRaidList header");
    int count = (int) r.u32();
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i)
          && r.u16() == org.jfzr.pvp.RaidInstanceService.RaidWire.RAID_LIST_ELEM_TYPE16,
          "RequestRaidList item header");
      r.u32();
      check(org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe(r) != null, "RaidList Title");
      check(org.jfzr.pvp.RaidInstanceService.RaidWire.readWideStringSafe(r) != null, "RaidList RegionId");
      r.u64(); r.u32(); r.u32(); r.u32(); r.u32(); r.u8();
    }
    r.u32(); // CurrentPage
    r.u32(); // TotalPage
    check(r.remaining() == 0, "RequestRaidList reply has no unread trailing bytes");
  }

  private static void verifyAll904S2cCatalog() {
    Map<Integer, P12BinaryWireCodec.S2cSchema> catalog = P12BinaryWireCodec.allS2cSchemas();
    check(catalog.size() >= 900, "expected >= 900 binary-verified S2C schemas, got " + catalog.size());
    for (P12BinaryWireCodec.S2cSchema schema : catalog.values()) {
      Packet packet = P12BinaryWireCodec.encodeS2c(schema.s2cOpcode(), Map.of("Result", 0));
      Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(schema.s2cOpcode(), packet.body());
      check(decoded != null, "S2C round-trip decode for " + schema.s2cMessage());
    }
    Packet nonEmptyArr =
        P12BinaryWireCodec.encodeS2c(
            0x421A,
            Map.of(
                "Results",
                P12BinaryWireCodec.ContainerPayload.arrayOf(
                    List.of(new PacketWriter().u32(1).u32(0).toByteArray()),
                    OpcodeHash.hash16("pair"))));
    List<byte[]> arrItems = P12BinaryWireCodec.decodeFixedArrayS2c(0x421A, nonEmptyArr.body(), 8, true);
    check(arrItems.size() == 1, "typed non-empty array decode yields 1 item");
    PacketReader elemReader = new PacketReader(arrItems.get(0));
    check(elemReader.u32() == 1L && elemReader.u32() == 0L, "non-empty array element payload matches");
    verifyNewlyUnlockedBinarySchemas();
  }

  private static void verifyNewlyUnlockedBinarySchemas() {
    int[] unlocked = {
      0x27C8, 0x5244, 0x976E, 0x180A, 0x2F5A, 0x358E, 0x9A3A, 0x5C6E, 0x6C70, 0x5538, 0xA1D7,
      0xAF4D, 0x3D6C
    };
    check(P12BinaryWireCodec.allS2cSchemas().size() >= 905, "expected >= 905 S2C catalog entries");
    for (int s2cOpcode : unlocked) {
      check(
          P12BinaryWireCodec.supportsS2c(s2cOpcode),
          "unlocked S2C present: 0x" + Integer.toHexString(s2cOpcode));
      Packet encoded = P12BinaryWireCodec.encodeS2c(s2cOpcode, Map.of("Result", 0));
      check(P12BinaryWireCodec.decodeS2c(s2cOpcode, encoded.body()) != null, "unlocked S2C decodes");
    }
    P12BinaryWireCodec.S2cSchema customSchema = P12BinaryWireCodec.s2cSchema(0x66AA);
    long customArrCount =
        customSchema.fields().stream().filter(f -> "CustomizingPartDatas".equals(f.name())).count();
    check(customArrCount == 1L, "0x66AA PrivateFlat fix removes duplicate CustomizingPartDatas");
    check(!P12BinaryWireCodec.supportsS2c(0x3EEC), "0x3EEC conditional ActionSync not falsely EMPTY");
  }

  private static void verifyBinaryFixedStructs(Database database, Session clientSession)
      throws Exception {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(
            P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
            new PacketWriter().u32(5000).u32(50).u32(24).toByteArray()),
        sink::add);
    Map<String, Object> regGold =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_REGISTER),
            sink.get(0).body());
    check(((Number) regGold.get("Gold")).longValue() == 5000L, "RegisterGold Gold=5000");
    check(((Number) regGold.get("Cash")).longValue() == 50L, "RegisterGold Cash=50");
    verifyBuyGoldAndCustomPackage(database, clientSession);
  }

  private static void verifyBuyGoldAndCustomPackage(Database database, Session clientSession)
      throws Exception {
    List<Packet> sink = new ArrayList<>();
    byte[] buyBody = new PacketWriter().u64(1L).u32(5000).u32(50).toByteArray();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody),
        sink::add);
    Map<String, Object> buyFirst =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD),
            sink.get(0).body());
    check(sink.get(0).opcode() == 0x5C07, "BuyGold replies 0x5C07");
    check(((Number) buyFirst.get("Result")).intValue() == 0, "BuyGold first claim Result=0");
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyBody),
        sink::add);
    Map<String, Object> buyDup =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD),
            sink.get(0).body());
    check(((Number) buyDup.get("Result")).intValue() == 1, "BuyGold duplicate Result=1");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, new byte[0]),
        sink::add);
    Map<String, Object> customPkg =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM), sink.get(0).body());
    check("PAYMENT_REQUIRED".equals(customPkg.get("Result")), "Unconfigured BuyCustomPackage rejected");
    verifyPaidCustomPackageDeduction();
  }

  private static void verifyPaidCustomPackageDeduction() throws Exception {
    Path paidDir = Files.createTempDirectory("jfzr-p12-paid-");
    Path paidDb = paidDir.resolve("paid.db");
    Database database = new Database(paidDb.toString());
    try {
      try (Connection connection = database.open();
          Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
        statement.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
        statement.execute("CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
            + " price_point INTEGER, discount_price INTEGER DEFAULT 0, on_shelf INTEGER,"
            + " is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0)");
        statement.execute("INSERT INTO account VALUES(42,'PaidBuyer',400,0)");
        statement.execute("INSERT INTO game_character VALUES(7001,42,'PaidBuyer',0,NULL)");
        statement.execute("INSERT INTO cash_product VALUES('entitlement_e0e9',901,250,0,1,1,0)");
      }
      Session buyer = makeSession(7001, 42001, "PaidBuyer");
      buyer.accountId(42L);
      List<Packet> sink = new ArrayList<>();
      P12WaveRouter.dispatch(
          database, buyer, new Packet(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, new byte[0]), sink::add);
      Map<String, Object> first = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM), sink.get(0).body());
      check("OK".equals(first.get("Result")), "Configured BuyCustomPackage Result=OK");
      sink.clear();
      P12WaveRouter.dispatch(
          database, buyer, new Packet(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, new byte[0]), sink::add);
      Map<String, Object> second = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM), sink.get(0).body());
      check("PAYMENT_REQUIRED".equals(second.get("Result")), "Insufficient balance BuyCustomPackage rejected");
      P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
      check(stateDao.countTableRows("p12_cashshop_entitlement", 7001) == 1, "Exact 1 paid entitlement persisted");
    } finally {
      P12WaveRouter.shutdownBatchEngine(database);
      P12EconomyService.clearArbitrageCache(database);
      database.close();
      Files.deleteIfExists(paidDb);
      Files.deleteIfExists(Path.of(paidDb + "-wal"));
      Files.deleteIfExists(Path.of(paidDb + "-shm"));
      Files.deleteIfExists(paidDir);
    }
  }

  private static void verifyContentCatalogAndLiveArbitrage(
      Database database, Session clientSession) throws Exception {
    P12ContentCatalogDao.applyContentSchema(database);
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_item_price "
              + "(item_id, source_xml, grade, item_level, sell_price, buy_price, can_sell) "
              + "VALUES ('Potion_HP', 'Item.xml', 'NORMAL', 10, 250, 1000, 1)");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_shop_item "
              + "(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
              + "VALUES ('shop1:1:Potion_HP', 'Gilbert', 'Potion_HP', 'ITEM', 1000, 1, 'ShopInfo.xml')");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_exp_curve (level, exp_required, source_xml) "
              + "VALUES (1, 1000, 'ExpTable.xml')");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_class_growth "
              + "(class_id, class_type, class_name, base_status_id, source_xml) "
              + "VALUES ('Warrior', 1, 'Warrior', 'Base_W', 'Class.xml')");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_quest_reward "
              + "(quest_id, quest_level, reward_gold, reward_title, source_xml) "
              + "VALUES ('Q_001', 5, 5000, 'Novice', 'Quest.xml')");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_drop_table "
              + "(drop_id, source_xml, probability, drop_count) VALUES ('Drop_1', 'Drop.xml', 0.5, 1)");
    }
    P12ContentCatalogDao catalogDao = new P12ContentCatalogDao(database);
    check(catalogDao.findItemPrice("Potion_HP").orElseThrow().sellPrice() == 250L, "Catalog item lookup");
    check(catalogDao.findExpRequired(1).orElse(0L) == 1000L, "Catalog exp lookup");
    check(catalogDao.findClassGrowth(1).orElseThrow().classId().equals("Warrior"), "Catalog class lookup");
    check(catalogDao.findQuestReward("Q_001").orElseThrow().rewardGold() == 5000L, "Catalog quest lookup");
    check(catalogDao.loadCatalogStats().shopOfferCount() == 1, "Catalog stats non-zero");

    P12EconomyService.clearArbitrageCache(database);
    P12EconomyService.ArbitrageAuditResult fairAudit =
        P12EconomyService.auditRuntimeShopArbitrage(catalogDao);
    check(fairAudit.offersAudited() == 1 && !fairAudit.arbitrageDetected(), "Fair shop passes audit");
    verifyArbitrageExploitBlockedLive(database, clientSession, catalogDao);
  }

  private static void verifyArbitrageExploitBlockedLive(
      Database database, Session clientSession, P12ContentCatalogDao catalogDao) throws Exception {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_item_price "
              + "(item_id, source_xml, grade, item_level, sell_price, buy_price, can_sell) "
              + "VALUES ('Exploit_Gem', 'Item.xml', 'RARE', 50, 500, 100, 1)");
      statement.execute(
          "INSERT OR REPLACE INTO p12_content_shop_item "
              + "(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
              + "VALUES ('shop1:2:Exploit_Gem', 'Gilbert', 'Exploit_Gem', 'ITEM', 100, 1, 'ShopInfo.xml')");
    }
    P12EconomyService.clearArbitrageCache(database);
    P12EconomyService.ArbitrageAuditResult exploitAudit =
        P12EconomyService.auditRuntimeShopArbitrage(catalogDao);
    check(exploitAudit.offersAudited() == 2 && exploitAudit.arbitrageDetected(), "Exploit cycle detected");

    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12InventoryTransformService.OP_SHOP_ADOPT_PET, new byte[0]),
        sink::add);
    Map<String, Object> blockedShop =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_SHOP_ADOPT_PET),
            sink.get(0).body());
    check(((Number) blockedShop.get("Result")).intValue() == 1, "Live shop blocks arbitrage exploit");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, new byte[0]),
        sink::add);
    Map<String, Object> blockedCash =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM), sink.get(0).body());
    check("ARBITRAGE_BLOCKED".equals(blockedCash.get("Result")), "Live CashShop blocks arbitrage");

    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute("DELETE FROM p12_content_shop_item WHERE output_item_id = 'Exploit_Gem'");
    }
    P12EconomyService.clearArbitrageCache(database);
    check(!P12EconomyService.auditRuntimeShopArbitrage(catalogDao).arbitrageDetected(), "Shop clean again");
    verifyStockSdbFallbackAndUidMath();
  }

  private static void verifyStockSdbFallbackAndUidMath() throws Exception {
    check(
        P12EconomyService.verifyUidConservation(
            Set.of(1001L, 1002L), Set.of(2001L), Set.of(1001L), Set.of(1002L, 2001L)),
        "valid UID transfer conserves items");
    check(
        !P12EconomyService.verifyUidConservation(
            Set.of(1001L, 1002L), Set.of(2001L), Set.of(1001L, 1002L), Set.of(1002L, 2001L)),
        "duplicated UID detected");
    check(
        !P12EconomyService.verifyUidConservation(
            Set.of(1001L, 1002L), Set.of(2001L), Set.of(1001L), Set.of(2001L)),
        "lost UID detected");

    Path tempDir = Files.createTempDirectory("jfzr-p12-stock-sdb-");
    Path sdbPath = tempDir.resolve("stock-sdb-sim.db");
    Database sdb = new Database(sdbPath.toString());
    try (Connection connection = sdb.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE ItemInfo (Id TEXT, Grade TEXT, ItemLevel TEXT, SellPrice TEXT, CanSellTotheShop TEXT)");
      statement.execute(
          "CREATE TABLE SellItem (row_id INTEGER, Id TEXT, OutputItemId TEXT, Price_Gold TEXT, OutputItemStackCount TEXT)");
      statement.execute(
          "CREATE TABLE character_exp_curve (level INTEGER PRIMARY KEY, required_exp INTEGER, source TEXT)");
      statement.execute(
          "CREATE TABLE ExpInfo (Level TEXT, ExpRange TEXT)");
      statement.execute(
          "CREATE TABLE Quest (Id TEXT, Level TEXT, CompleteReward_Gold TEXT, CompleteReward_Title TEXT)");
      statement.execute(
          "CREATE TABLE ClassInfo (Id TEXT, ClassType TEXT, ClassName TEXT)");
      statement.execute(
          "INSERT INTO ItemInfo VALUES ('Unique_Sword', 'RARE', '60', '500', 'true')");
      statement.execute(
          "INSERT INTO SellItem VALUES (1, '1', 'Unique_Sword', '25000', '1')");
      statement.execute(
          "INSERT INTO character_exp_curve VALUES (1, 10, 'ExpTable.xml#0')");
      statement.execute(
          "INSERT INTO ExpInfo VALUES ('15', '(504,529)')");
      statement.execute(
          "INSERT INTO Quest VALUES ('Pvp_Medal_001', '1', '100000', 'ArenaChamp')");
      statement.execute(
          "INSERT INTO ClassInfo VALUES ('WARRIOR', '1', 'Class.Warrior')");
      P12ContentCatalogDao stockDao = new P12ContentCatalogDao(sdb);
      P12EconomyService.ArbitrageAuditResult stockAudit =
          P12EconomyService.auditRuntimeShopArbitrage(stockDao);
      check(stockAudit.offersAudited() == 1 && !stockAudit.arbitrageDetected(), "Stock SellItem audit");
      check(stockDao.findItemPrice("Unique_Sword").orElseThrow().sellPrice() == 500L, "Stock ItemInfo");
      check(stockDao.findExpRequired(1).orElse(0L) == 10L, "Stock character_exp_curve.required_exp");
      check(stockDao.findExpRequired(15).orElse(0L) == 504L, "Stock ExpInfo.ExpRange fallback");
      P12ContentCatalogDao.QuestRewardRecord quest =
          stockDao.findQuestReward("Pvp_Medal_001").orElseThrow();
      check(quest.rewardGold() == 100000L && "ArenaChamp".equals(quest.rewardTitle()), "Stock Quest reward");
      check("WARRIOR".equals(stockDao.findClassGrowth(1).orElseThrow().classId()), "Stock ClassInfo");
    } finally {
      sdb.close();
      Files.deleteIfExists(sdbPath);
      Files.deleteIfExists(Path.of(sdbPath + "-wal"));
      Files.deleteIfExists(Path.of(sdbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyLiveTradeUidConservationAndSocial(
      Database database, Session clientSession) throws Exception {
    P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    int characterId = clientSession.characterId();
    List<Packet> sink = new ArrayList<>();

    Session partnerSession = makeSession(8001, 48001, "PartnerB");
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("PartnerB")),
        sink::add);
    P12WaveRouter.dispatch(
        database,
        partnerSession,
        new Packet(P12SocialService.OP_TRADE_ANSWER, new PacketWriter().u32(0).toByteArray()),
        sink::add);
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_PUT_ITEM, new PacketWriter().u64(10001L).toByteArray()),
        sink::add);
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(
            P12SocialService.OP_TRADE_PUT_GOLD,
            new PacketWriter().u32(7777).u32(100).toByteArray()),
        sink::add);
    check(
        !P12SocialService.registerPartnerEscrow(stateDao, characterId, 8001, 2000L, Set.of(10001L)),
        "Duplicate UID across parties rejected live");
    check(
        P12SocialService.registerPartnerEscrow(stateDao, characterId, 8001, 2000L, Set.of(20001L)),
        "Disjoint partner UID accepted");
    String tradeId = P12SocialService.currentTrade(characterId).tradeId();
    int ver = fallbackOfferVersion(tradeId);
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, new PacketWriter().u32(ver).toByteArray()),
        sink::add);
    Map<String, Object> earlyConfirm =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_TRADE_SECOND_CONFIRM), sink.get(0).body());
    check(((Number) earlyConfirm.get("Result")).intValue() == 1, "Unlocked SecondConfirm blocked");

    rewindFallbackOfferUpdatedMs(tradeId, 5000L);
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_FIRST_CONFIRM, new PacketWriter().u32(ver).toByteArray()),
        sink::add);
    int lockedVer = fallbackOfferVersion(tradeId);
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, new PacketWriter().u32(lockedVer).toByteArray()),
        sink::add);
    Map<String, Object> selfSecondReply =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_TRADE_SECOND_CONFIRM), sink.get(0).body());
    check(((Number) selfSecondReply.get("Result")).intValue() == 1, "Same-party SecondConfirm rejected");
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        partnerSession,
        new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, new PacketWriter().u32(lockedVer).toByteArray()),
        sink::add);
    Map<String, Object> commitReply =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_TRADE_SECOND_CONFIRM), sink.get(0).body());
    check(((Number) commitReply.get("Result")).intValue() == 0, "Locked trade commits with UID conservation");
    check(((Number) commitReply.get("DiaToGive")).intValue() == 95, "Trade DiaToGive=95 after 5% fee");
    check("COMMITTED".equals(stateDao.loadTradeEscrowState(tradeId)), "Escrow DB state COMMITTED");
    check(P12SocialService.currentTrade(characterId) == null, "Committed trade removed from active map");
    verifyBilateralLiveTradeAndAtomicProgression(database, stateDao);
  }

  private static void verifyBilateralLiveTradeAndAtomicProgression(
      Database database, P12WaveStateDao stateDao) throws Exception {
    Session peerA = makeSession(7101, 42101, "LiveAlice");
    Session peerB = makeSession(7102, 42102, "LiveBob");
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        peerA,
        new Packet(P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("LiveBob")),
        sink::add);
    P12WaveRouter.dispatch(
        database,
        peerB,
        new Packet(P12SocialService.OP_TRADE_ANSWER, new PacketWriter().u32(0).toByteArray()),
        sink::add);
    byte[] putA1 = new PacketWriter().u32(0).u32(0).u32(5).u32(1).toByteArray();
    byte[] putA2 = new PacketWriter().u32(1).u32(0).u32(7).u32(1).toByteArray();
    byte[] putB1 = new PacketWriter().u32(0).u32(1).u32(3).u32(1).toByteArray();
    P12WaveRouter.dispatch(
        database, peerA, new Packet(P12SocialService.OP_TRADE_PUT_ITEM, putA1), sink::add);
    P12WaveRouter.dispatch(
        database, peerA, new Packet(P12SocialService.OP_TRADE_PUT_ITEM, putA2), sink::add);
    P12WaveRouter.dispatch(
        database, peerB, new Packet(P12SocialService.OP_TRADE_PUT_ITEM, putB1), sink::add);
    byte[] goldA = new PacketWriter().u32(5000).u32(200).toByteArray();
    byte[] goldB = new PacketWriter().u32(2500).u32(0).toByteArray();
    P12WaveRouter.dispatch(
        database, peerA, new Packet(P12SocialService.OP_TRADE_PUT_GOLD, goldA), sink::add);
    P12WaveRouter.dispatch(
        database, peerB, new Packet(P12SocialService.OP_TRADE_PUT_GOLD, goldB), sink::add);
    P12SocialService.TradeEscrowState sharedA = P12SocialService.currentTrade(7101);
    P12SocialService.TradeEscrowState sharedB = P12SocialService.currentTrade(7102);
    check(
        sharedA != null && sharedB != null && sharedA.tradeId().equals(sharedB.tradeId()),
        "Bilateral trade shared");
    check(
        sharedA.itemsA().size() == 2 && sharedA.itemsB().size() == 1,
        "Bilateral 16B PutItem non-colliding UIDs");
    check(sharedA.gold() == 5000L && sharedA.partnerGold() == 2500L, "Bilateral gold escrow tracked");
    String sharedId = sharedA.tradeId();
    int sharedVer = fallbackOfferVersion(sharedId);
    rewindFallbackOfferUpdatedMs(sharedId, 5000L);
    P12WaveRouter.dispatch(
        database,
        peerA,
        new Packet(P12SocialService.OP_TRADE_FIRST_CONFIRM, new PacketWriter().u32(sharedVer).toByteArray()),
        sink::add);
    int sharedLockedVer = fallbackOfferVersion(sharedId);
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        peerB,
        new Packet(P12SocialService.OP_TRADE_SECOND_CONFIRM, new PacketWriter().u32(sharedLockedVer).toByteArray()),
        sink::add);
    Map<String, Object> commit =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12SocialService.OP_TRADE_SECOND_CONFIRM), sink.get(0).body());
    check(((Number) commit.get("Result")).intValue() == 0, "Bilateral trade committed cleanly");
    check("COMMITTED".equals(stateDao.loadTradeEscrowState(sharedId)), "Bilateral DB state COMMITTED");
    check(stateDao.countTableRows("p12_trade_escrow", 7102) >= 1, "Bilateral partner_id persisted in DB");
    check(
        P12SocialService.currentTrade(7101) == null && P12SocialService.currentTrade(7102) == null,
        "Both peers cleared");
    verifyAtomicProgressionIncrements(stateDao);
  }

  @SuppressWarnings("unchecked")
  private static void rewindFallbackOfferUpdatedMs(String tradeId, long ageMs) throws Exception {
    var field = Class.forName("org.jfzr.feature.TradeEscrowBook").getDeclaredField("OFFER_UPDATED_MS");
    field.setAccessible(true);
    ((Map<String, Long>) field.get(null)).put(tradeId, System.currentTimeMillis() - ageMs);
  }

  @SuppressWarnings("unchecked")
  private static int fallbackOfferVersion(String tradeId) throws Exception {
    var field = Class.forName("org.jfzr.feature.TradeEscrowBook").getDeclaredField("OFFER_VERSION");
    field.setAccessible(true);
    return ((Map<String, Integer>) field.get(null)).getOrDefault(tradeId, 0);
  }

  private static void verifyAtomicProgressionIncrements(P12WaveStateDao stateDao) throws Exception {
    ExecutorService racePool = Executors.newFixedThreadPool(8);
    List<Future<?>> tasks = new ArrayList<>();
    for (int worker = 0; worker < 8; worker++) {
      tasks.add(
          racePool.submit(
              () -> {
                for (int step = 0; step < 20; step++) {
                  stateDao.incrementProgressionLevel(7101, "atomic_prog_race", "OK", 1);
                }
              }));
    }
    for (Future<?> task : tasks) {
      task.get();
    }
    racePool.shutdown();
    check(
        stateDao.loadProgressionLevel(7101, "atomic_prog_race", 0) == 160,
        "Atomic incrementProgressionLevel 0 lost updates across 8 threads");
  }

  private static void verifyDeepenedWave1To5Domains(Database database, Session clientSession) {
    P12WaveStateDao stateDao = new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
    int characterId = clientSession.characterId();
    List<Packet> sink = new ArrayList<>();

    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(
            P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(88888L).toByteArray()),
        sink::add);
    check(
        P12CombatStageService.peakVillageDps(characterId) == 0L,
        "Wave 1 VillageDPS ignores spoofed client value when authoritative status unavailable");

    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12SocialService.OP_PARTY_MINIGAME_START, new byte[0]),
        sink::add);
    check(
        stateDao.countTableRows("p12_party_roster", characterId) == 0,
        "Wave 3 direct-owned party overlap must not persist via P12WaveRouter");
    check(
        stateDao.countTableRows("p12_cashshop_entitlement", characterId) == 0,
        "Wave 2 zero free entitlements persisted without payment");
    check(stateDao.countTableRows("p12_progression_state", characterId) >= 1, "Wave 1/4 progression persisted");

    org.jfzr.pvp.PvpMatchService.onDisconnect(stateDao, characterId);
    verifyEnumResult(database, clientSession, P12SocialService.OP_PVP_CREATE_ROOM, "SUCCESS");
    verifyEnumResult(database, clientSession, P12SocialService.OP_PVP_JOIN_ROOM, "FAIL");
    verifyEnumResult(database, clientSession, P12SocialService.OP_PVP_KICK, "FAIL");
    org.jfzr.pvp.PvpMatchService.onDisconnect(stateDao, characterId);
    verifyPvpRoomJoinAndKickFlow(database, clientSession);
    verifyEnumResult(database, clientSession, P12SocialService.OP_GUILD_STAGE_CLEAR_RANK, "SUCCESS");
    verifySecondPwdLifecycle(database, clientSession, stateDao);
    verifyBinaryC2sWireDecoders(database, clientSession, stateDao);
  }

  private static void verifyBinaryC2sWireDecoders(
      Database database, Session clientSession, P12WaveStateDao stateDao) {
    List<Packet> sink = new ArrayList<>();
    byte[] buffBody =
        new PacketWriter()
            .u32(1)
            .u32(2)
            .u32(3)
            .u32(4)
            .u32(555)
            .u16(7)
            .f32(12.5F)
            .u32(999)
            .toByteArray();
    P12WaveRouter.dispatch(
        database, clientSession, new Packet(P12CombatStageService.OP_BUFF_ADD, buffBody), sink::add);
    Map<String, Object> decBuff =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12CombatStageService.OP_BUFF_ADD), sink.get(0).body());
    check(((Number) decBuff.get("RandomSeed")).intValue() == 999, "0xBB4E AddBuff RandomSeed decoded");

    sink.clear();
    byte[] renameBody =
        new PacketWriter()
            .u32(0)
            .u16(2)
            .bytes(RoleListBuilder.wstr("BladeKing"))
            .u8(1)
            .toByteArray();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12InventoryTransformService.OP_REQUEST_RENAME, renameBody),
        sink::add);
    Map<String, Object> decRename =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_REQUEST_RENAME), sink.get(0).body());
    check("BladeKing".equals(decRename.get("AlterationName")), "0x9479 RequestRename offset-6 wstring decoded");
    verifyBinaryC2sWireDecodersInventory(database, clientSession, stateDao);
  }

  private static void verifyBinaryC2sWireDecodersInventory(
      Database database, Session clientSession, P12WaveStateDao stateDao) {
    List<Packet> sink = new ArrayList<>();
    byte[] unlBody = new PacketWriter().u32(1).u16(2).u32(3).u16(7).toByteArray();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, unlBody),
        sink::add);
    Map<String, Object> decUnl =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT), sink.get(0).body());
    check(
        ((Number) decUnl.get("TabIndex")).intValue() == 3 && ((Number) decUnl.get("SlotIndex")).intValue() == 7,
        "0x5722 UnlockEquipSlot offset-6/10 decoded");

    sink.clear();
    byte[] baseBody =
        new PacketWriter().u32(0).u16(1).u32(0).u16(2).bytes(RoleListBuilder.wstr("AGI")).toByteArray();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, baseBody),
        sink::add);
    Map<String, Object> decBase =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_CHANGE_BASE_STATUS), sink.get(0).body());
    check("AGI".equals(decBase.get("ChangedBaseStatusId")), "0xEF6B ChangeBaseStatus offset-12 decoded");
    verifyBinaryC2sWireDecodersWave3To5(database, clientSession, stateDao);
  }

  private static void verifyBinaryC2sWireDecodersWave3To5(
      Database database, Session clientSession, P12WaveStateDao stateDao) {
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(
        stateDao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, true, now - 60_000L, now + 60_000L);
    List<Packet> sink = new ArrayList<>();
    byte[] presentBody = new PacketWriter().u64(556677L).u32(3).toByteArray();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_EVENT_PRESENT_READY, presentBody),
        sink::add);
    Map<String, Object> decPres =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PRESENT_READY), sink.get(0).body());
    check(
        ((Number) decPres.get("TargetOidPlayer")).longValue() == 556677L
            && ((Number) decPres.get("ReceiveCount")).intValue() == 3,
        "0x1E9B EventPresentReady i64+u32 decoded");

    byte[] stageBody = new PacketWriter().u32(101).bytes(RoleListBuilder.wstr("Sector02")).u32(2).toByteArray();
    System.setProperty("jfzr.stage.allowTestCommands", "true");
    try {
      P12WaveRouter.dispatch(
          database, clientSession, new Packet(P12CombatStageService.OP_JOIN_TEST_STAGE, stageBody), p -> {});
    } finally {
      System.clearProperty("jfzr.stage.allowTestCommands");
    }
    check(
        "Sector02".equals(stateDao.loadProgressionValue(clientSession.characterId(), "last_test_stage", "")),
        "0xACDF JoinTestStage offset-4 SectorId decoded");
  }

  private static void verifyMultiLoopBatchEngineLifecycle() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-multiloop-");
    Path dbPath = tempDir.resolve("multiloop.db");
    Database loopDb = new Database(dbPath.toString());
    EventLoopGroup group1 = new NioEventLoopGroup(1);
    EventLoopGroup group2 = new NioEventLoopGroup(1);
    try {
      NioSocketChannel channelOne = new NioSocketChannel();
      NioSocketChannel channelTwo = new NioSocketChannel();
      group1.register(channelOne).sync();
      group2.register(channelTwo).sync();
      Session sessionOne = new Session("loop-1", channelOne, null);
      sessionOne.characterId(8101);
      sessionOne.account("LoopOne");
      Session sessionTwo = new Session("loop-2", channelTwo, null);
      sessionTwo.characterId(8102);
      sessionTwo.account("LoopTwo");
      channelOne
          .eventLoop()
          .submit(() -> P12WaveRouter.dispatch(loopDb, sessionOne, new Packet(0x4214, new byte[0]), p -> {}))
          .sync();
      channelTwo
          .eventLoop()
          .submit(() -> P12WaveRouter.dispatch(loopDb, sessionTwo, new Packet(0x4214, new byte[0]), p -> {}))
          .sync();
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(loopDb);
      check(shared != null, "Multi-loop shared batch engine active");
      group1.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();
      check(
          P12WaveRouter.batchEngineFor(loopDb) == shared,
          "Group1 shutdown preserves engine while group2 active");
      channelTwo
          .eventLoop()
          .submit(() -> P12WaveRouter.dispatch(loopDb, sessionTwo, new Packet(0x4214, new byte[0]), p -> {}))
          .sync();
      check(shared.errors() == 0L, "Group2 dispatches with 0 errors after group1 exit");
      group2.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();
      check(P12WaveRouter.batchEngineFor(loopDb) == null, "Engine closes cleanly once all groups terminate");
    } finally {
      if (!group1.isTerminated()) {
        group1.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();
      }
      if (!group2.isTerminated()) {
        group2.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();
      }
      P12WaveRouter.shutdownBatchEngine(loopDb);
      loopDb.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyEnumResult(
      Database database, Session clientSession, int c2sOp, String expectedResult) {
    verifyEnumResult(database, clientSession, c2sOp, new byte[0], expectedResult);
  }

  private static void verifyEnumResult(
      Database database, Session clientSession, int c2sOp, byte[] body, String expectedResult) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(database, clientSession, new Packet(c2sOp, body), sink::add);
    P12BinaryWireCodec.RouteSchema route = P12BinaryWireCodec.route(c2sOp);
    Map<String, Object> decoded =
        org.jfzr.pvp.PvpMatchService.supports(c2sOp)
            ? org.jfzr.pvp.PvpMatchService.decodeRoomReply(route, sink.get(0).body())
            : P12BinaryWireCodec.decodeReply(route, sink.get(0).body());
    check(expectedResult.equals(decoded.get("Result")), "enum Result=" + expectedResult + " op=" + c2sOp);
  }

  private static void verifyPvpRoomJoinAndKickFlow(Database database, Session host) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        host,
        new Packet(P12SocialService.OP_PVP_CREATE_ROOM, RoleListBuilder.wstr("RealArena")),
        sink::add);
    Map<String, Object> created =
        org.jfzr.pvp.PvpMatchService.decodeRoomReply(
            P12BinaryWireCodec.route(P12SocialService.OP_PVP_CREATE_ROOM), sink.get(0).body());
    check("SUCCESS".equals(created.get("Result")), "PvP room created");
    check("RealArena".equals(created.get("RoomName")), "PvP room name wstr decoded");
    int roomSerial = ((Number) created.get("RoomSerial")).intValue();
    check(roomSerial > 0, "PvP RoomSerial positive");
    Session guest = makeSession(7109, 42109, "PvpGuest");
    verifyEnumResult(
        database,
        guest,
        P12SocialService.OP_PVP_JOIN_ROOM,
        new PacketWriter().u32(roomSerial).toByteArray(),
        "OK");
    verifyEnumResult(
        database,
        host,
        P12SocialService.OP_PVP_KICK,
        RoleListBuilder.wstr("PvpGuest"),
        "SUCCESS");
    verifyEnumResult(
        database,
        host,
        P12SocialService.OP_PVP_KICK,
        RoleListBuilder.wstr("PvpGuest"),
        "FAIL");
  }

  private static void verifySecondPwdLifecycle(
      Database database, Session clientSession, P12WaveStateDao stateDao) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("135790")),
        sink::add);
    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_AUTH_SECOND_PWD, RoleListBuilder.wstr("135790")),
        sink::add);
    Map<String, Object> authOk =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_AUTH_SECOND_PWD), sink.get(0).body());
    check(((Number) authOk.get("Result")).intValue() == 0, "SecondPassword auth returns 0");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_DELETE_SECOND_PWD, RoleListBuilder.wstr("000000")),
        sink::add);
    Map<String, Object> delBad =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_DELETE_SECOND_PWD), sink.get(0).body());
    check(((Number) delBad.get("Result")).intValue() == 1, "DeleteSecondPwd rejects wrong password");

    sink.clear();
    P12WaveRouter.dispatch(
        database,
        clientSession,
        new Packet(P12EventSessionService.OP_DELETE_SECOND_PWD, RoleListBuilder.wstr("135790")),
        sink::add);
    Map<String, Object> delOk =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_DELETE_SECOND_PWD), sink.get(0).body());
    check(((Number) delOk.get("Result")).intValue() == 0, "DeleteSecondPwd accepts valid password");
    check(
        stateDao.getPreference(clientSession.characterId(), "second_pwd_hash", "").isEmpty(),
        "DeleteSecondPwd cleared stored hash");
  }

  private static void verifyConcurrentMalformedFuzzAndPushes(Database database) throws Exception {
    Packet annonce = P12ProgressionMiscService.buildAnnoncePush("AetherHero", 60, "Sword+15");
    check(P12BinaryWireCodec.decodeS2c(annonce.opcode(), annonce.body()) != null, "Annonce push decodes");
    Packet aas = P12ProgressionMiscService.buildAasNoticePush(1, 3600L);
    check(P12BinaryWireCodec.decodeS2c(aas.opcode(), aas.body()) != null, "AAS push decodes");
    Packet custom = P12ProgressionMiscService.buildCustomizingSyncPush("AetherHero");
    check(P12BinaryWireCodec.decodeS2c(custom.opcode(), custom.body()) != null, "Customizing push decodes");
    Packet sub = P12ProgressionMiscService.buildSubMissionCompletePush(250L, "SUB_01");
    check(P12BinaryWireCodec.decodeS2c(sub.opcode(), sub.body()) != null, "SubMission push decodes");

    byte[][] malformed = {
      new byte[] {(byte) 0xFF},
      new byte[] {(byte) 0xFF, (byte) 0xFF},
      new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
      new byte[] {0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
    };
    List<Integer> opcodes = new ArrayList<>(P12BinaryWireCodec.c2sOpcodes());
    ExecutorService pool = Executors.newFixedThreadPool(8);
    List<Future<Integer>> futures = new ArrayList<>();
    for (int worker = 0; worker < 8; worker++) {
      int workerIndex = worker;
      futures.add(pool.submit(() -> runFuzzSlice(database, opcodes, malformed, workerIndex)));
    }
    int totalDispatched = 0;
    for (Future<Integer> future : futures) {
      totalDispatched += future.get();
    }
    pool.shutdown();
    check(totalDispatched == 486 * 4, "all 1944 concurrent fuzz cases passed cleanly");
    SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(database);
    check(shared != null && shared.errors() == 0L, "shared WAL engine 0 errors under 8-thread fuzz");
  }

  private static int runFuzzSlice(
      Database database, List<Integer> opcodes, byte[][] malformed, int workerIndex) {
    Session workerSession = makeSession(6000 + workerIndex, 9000 + workerIndex, "fuzz" + workerIndex);
    int dispatched = 0;
    for (int index = workerIndex; index < opcodes.size(); index += 8) {
      int c2sOpcode = opcodes.get(index);
      for (byte[] badBody : malformed) {
        boolean handled =
            P12WaveRouter.dispatch(database, workerSession, new Packet(c2sOpcode, badBody), p -> {});
        boolean expectedHandled = !P12WaveRouter.isDirectOwnedOverlap(c2sOpcode);
        check(handled == expectedHandled, "fuzz payload handled expectation op=" + c2sOpcode);
        dispatched++;
      }
    }
    return dispatched;
  }

  private static void verifyRollbackAndRedline(Database database, Session clientSession) {
    List<Packet> sink = new ArrayList<>();
    for (int redlineOpcode : REDLINE_OPCODES) {
      check(!P12BinaryWireCodec.supportsC2s(redlineOpcode), "redline absent from TSV");
      check(
          !P12WaveRouter.dispatch(
              database, clientSession, new Packet(redlineOpcode, new byte[0]), sink::add),
          "redline refused by router");
    }
    System.setProperty("jfzr.p12.waves", "false");
    try {
      check(!P12WaveRouter.isEnabled(), "rollback flag disables P12WaveRouter");
      boolean handled =
          P12WaveRouter.dispatch(
              database,
              clientSession,
              new Packet(P12ProgressionMiscService.OP_ROLL_DICE, new byte[0]),
              sink::add);
      check(!handled && sink.isEmpty(), "rollback flag restores legacy unrouted path");
    } finally {
      System.setProperty("jfzr.p12.waves", "true");
    }
    check(P12WaveRouter.isEnabled(), "P12WaveRouter re-enabled cleanly");
    P12WaveRouter.shutdownBatchEngine(database);
    check(P12WaveRouter.batchEngineFor(database) == null, "shutdownBatchEngine cleans registry");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-regression-");
    Path dbPath = tempDir.resolve("p12-isolated.db");
    Database database = new Database(dbPath.toString());
    try {
      Session clientSession = makeSession(7001, 42001, "AetherTester");
      verifyFriendDirectory(tempDir.resolve("friends.db"));
      verifySocialQuotasAndMentorLimits(tempDir.resolve("social-quotas.db"));
      verifyAll482Routes(database, clientSession);
      verifyAll904S2cCatalog();
      verifyBinaryFixedStructs(database, clientSession);
      verifyContentCatalogAndLiveArbitrage(database, clientSession);
      verifyLiveTradeUidConservationAndSocial(database, clientSession);
      verifyDeepenedWave1To5Domains(database, clientSession);
      verifyConcurrentMalformedFuzzAndPushes(database);
      verifyMultiLoopBatchEngineLifecycle();
      verifyRollbackAndRedline(database, clientSession);
      System.out.println("{\"p12AllWavesAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(database);
      P12EconomyService.clearArbitrageCache(database);
      database.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
