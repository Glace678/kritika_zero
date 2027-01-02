/* 【模块职责】端到端验收 L009 好友限流冷却、入站配额与 TTL 清理、转义备注字节预算及三类读包单帧 65535B 安全边界。
 * 【上游入口与下游输出】创建临时 SQLite，通过 P12WaveRouter、P12FriendMentorService、P12BinaryWireCodec 与 FrameCodec.assemble 全链路校验。
 * 【线程模型与不变量】单测独立临时库并在 finally 中重置静态回调、关闭批引擎与系统属性；不修改仓库持久化数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整好友申请防护、备注预算或读包裁剪后编译运行本类 main。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l009.L009FriendQuotaAndFrameGuard;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendPushBridge;
import org.jfzr.social.community.SocialBody;

public final class L009FriendGuardEndToEndTest {
  private static final byte[] EMPTY = new byte[0];

  private record PushedFrame(int characterId, int opcode, byte[] payload) {}

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final List<PushedFrame> pushed = new CopyOnWriteArrayList<>();

  private L009FriendGuardEndToEndTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    dao = new P12WaveStateDao(db);
    P12SocialService.setSocialPacketPusher(new SocialPacketPusher() {
      @Override
      public void pushToCharacter(int characterId, int opcode, byte[] payload) {
        pushed.add(new PushedFrame(characterId, opcode, payload));
      }

      @Override
      public void pushToAccount(long accountId, int opcode, byte[] payload) {}
    });
  }

  private void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
    checks.incrementAndGet();
  }

  private static Session actor(int charId, long accountId, String login) {
    Session s = new Session("l009-e2e-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.account(login);
    s.playerSerial(charId + 10_000);
    return s;
  }

  private static byte[] wide(String s) {
    return RoleListBuilder.wstr(s);
  }

  private static byte[] pair(String a, String b) {
    return new PacketWriter().bytes(wide(a)).bytes(wide(b)).toByteArray();
  }

  private int dispatchResult(Session session, int opcode, byte[] body) {
    List<Packet> frames = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), frames::add);
    check(handled && frames.size() == 1, "dispatch failed op=0x" + Integer.toHexString(opcode));
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), frames.getFirst().body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private void insertActor(Connection conn, int charId, long accountId, String login, String name)
      throws Exception {
    try (PreparedStatement psAcct =
            conn.prepareStatement("INSERT OR IGNORE INTO account(id,login) VALUES(?,?)");
        PreparedStatement psChar =
            conn.prepareStatement(
                "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) "
                    + "VALUES(?,?,0,?,10,50)")) {
      psAcct.setLong(1, accountId);
      psAcct.setString(2, login);
      psAcct.executeUpdate();
      psChar.setInt(1, charId);
      psChar.setLong(2, accountId);
      psChar.setString(3, name);
      psChar.executeUpdate();
    }
  }

  private void insertRelation(
      Connection conn, int charId, String targetName, String kind, String memo, long updatedAt)
      throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
                + "VALUES(?,?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, targetName);
      ps.setString(3, kind);
      ps.setString(4, memo);
      ps.setLong(5, updatedAt);
      ps.executeUpdate();
    }
  }

  private static byte[] assembleS2cFrame(int s2cOpcode, Map<String, Object> overrides) {
    Packet wire = P12BinaryWireCodec.encodeS2c(s2cOpcode, overrides);
    byte[] tail = new PacketWriter().u16(s2cOpcode).bytes(wire.body()).toByteArray();
    return FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, s2cOpcode, tail);
  }

  private void testPushFloodBlocking() throws Exception {
    try (Connection conn = db.open()) {
      insertActor(conn, 1001, 10001L, "FloodAtk", "AtkChar");
      insertActor(conn, 1002, 10002L, "FloodVic", "VicChar");
    }
    Session attacker = actor(1001, 10001L, "FloodAtk");
    pushed.clear();

    for (int round = 1; round <= 20; round++) {
      int addResult = dispatchResult(attacker, P12FriendMentorService.OP_ADD_FRIEND,
          pair("VicChar", "AtkChar"));
      if (round == 1) {
        check(addResult == 0, "第 1 轮好友申请应成功");
        int cancelResult = dispatchResult(attacker, P12FriendMentorService.OP_CANCEL_ADD_FRIEND,
            pair("VicChar", "AtkChar"));
        check(cancelResult == 0, "第 1 轮取消申请应成功");
      } else {
        check(addResult == 1, "第 " + round + " 轮冷却期内重发申请应返回 Result=1");
      }
    }
    long push28430Count = pushed.stream()
        .filter(p -> p.characterId() == 1002
            && p.opcode() == FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO)
        .count();
    check(push28430Count == 1L, "20 轮申请取消循环仅应推送 1 次 28430，实际=" + push28430Count);

    // 验证旁路开关 -Djfzr.l009.friendGuard.enabled=false 可临时回滚
    System.setProperty(L009FriendQuotaAndFrameGuard.FEATURE_SWITCH_PROP, "false");
    try {
      int bypassResult = dispatchResult(attacker, P12FriendMentorService.OP_ADD_FRIEND,
          pair("VicChar", "AtkChar"));
      check(bypassResult == 0, "关闭守护开关后应允许旁路申请");
    } finally {
      System.clearProperty(L009FriendQuotaAndFrameGuard.FEATURE_SWITCH_PROP);
    }
  }

  private void testIncomingQuotaSoftDeleteAndTtlPurge() throws Exception {
    long now = System.currentTimeMillis();
    long stale = now - L009FriendQuotaAndFrameGuard.DEFAULT_PENDING_TTL_MILLIS - 60_000L;
    try (Connection conn = db.open()) {
      insertActor(conn, 2000, 20000L, "QuotaVic", "QuotaVicChar");
      // 3 个已软删发件人不占配额
      for (int i = 1; i <= 3; i++) {
        int ghostId = 2100 + i;
        insertActor(conn, ghostId, 21000L + i, "GhostL" + i, "GhostC" + i);
        try (Statement st = conn.createStatement()) {
          st.execute("UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=" + ghostId);
        }
        insertRelation(conn, ghostId, "QuotaVicChar", "FRIEND", "", now);
      }
      // 1 个超过 7 天的互为好友（不得被 TTL 清理）
      insertActor(conn, 2199, 21990L, "MutualL", "MutualC");
      insertRelation(conn, 2199, "QuotaVicChar", "FRIEND", "", stale);
      insertRelation(conn, 2000, "MutualC", "FRIEND", "", stale);

      // 49 个活跃新鲜待审 + 1 个新鲜第 50 条
      for (int i = 1; i <= 50; i++) {
        int sid = 2200 + i;
        insertActor(conn, sid, 22000L + i, "ActiveL" + i, "ActiveC" + i);
        insertRelation(conn, sid, "QuotaVicChar", "FRIEND", "", now);
      }
      insertActor(conn, 2301, 23010L, "Extra51", "Extra51C");
      insertActor(conn, 2302, 23020L, "Extra52", "Extra52C");
    }

    // 第 51 条申请被拦截
    Session s51 = actor(2301, 23010L, "Extra51");
    int res51 = dispatchResult(s51, P12FriendMentorService.OP_ADD_FRIEND,
        pair("QuotaVicChar", "Extra51C"));
    check(res51 == 1, "满 50 条活跃入站申请后第 51 条应返回 Result=1");

    // 将其中 1 条待审改为超过 7 天过期，再发新申请应触发惰性清理并放行，同时保留互为好友
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE p12_friend_relation SET updated_at=? WHERE character_id=2201 AND target_name='QuotaVicChar'")) {
      ps.setLong(1, stale);
      ps.executeUpdate();
    }
    Session s52 = actor(2302, 23020L, "Extra52");
    int res52 = dispatchResult(s52, P12FriendMentorService.OP_ADD_FRIEND,
        pair("QuotaVicChar", "Extra52C"));
    check(res52 == 0, "超过 7 天过期待审清理后应放行新申请");

    try (Connection conn = db.open()) {
      check(L009FriendQuotaAndFrameGuard.countActiveByKind(conn, 2000, "FRIEND") == 1,
          "超过 7 天的互为好友关系不得被 TTL 误删");
    }
  }

  private void testThousandLegacyAppliesFrameSafe() throws Exception {
    long now = System.currentTimeMillis();
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      insertActor(conn, 3000, 30000L, "InboxOwner", "InboxOwnerC");
      for (int i = 1; i <= 1000; i++) {
        int sid = 3000 + i;
        insertActor(conn, sid, 30000L + i, "BulkL" + i, "BulkSender_" + i);
        insertRelation(conn, sid, "InboxOwnerC", "FRIEND", "", now + i);
      }
      conn.commit();
      conn.setAutoCommit(true);
    }

    Session owner = actor(3000, 30000L, "InboxOwner");
    Map<String, Object> out = new LinkedHashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, 3000, owner, new Packet(P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS, EMPTY), out);
    ContainerPayload received = (ContainerPayload) out.get("ReceivedRequests");
    check(received != null && received.arrayItems().size() <= 50,
        "1000 条历史入站申请查询返回条数必须 <= 50，实际="
            + (received == null ? -1 : received.arrayItems().size()));

    byte[] frame = assembleS2cFrame(21743, out);
    check(frame.length <= FrameCodec.MAX_FRAME_U16,
        "1000 条历史入站申请组帧总长必须 <= 65535，实际=" + frame.length);
  }

  private void testEscapedMemoBudgetAndLegacyReadFrames() throws Exception {
    long now = System.currentTimeMillis();
    String malicious120 = "<".repeat(120);
    String normal120 = "a".repeat(120);
    String legacy480 = "&lt;".repeat(120);
    // 构造第 239 码元落入高代理对的历史脏备注：239 个 'x' + 1 个 2 码元表情 + 后缀
    String surrogateBoundaryMemo = "x".repeat(239) + "🌙" + "tail";

    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      insertActor(conn, 5000, 50000L, "MemoOwner", "MemoOwnerC");
      insertActor(conn, 5001, 50001L, "MemoFriend1", "MemoFriend1C");
      insertRelation(conn, 5000, "MemoFriend1C", "FRIEND", "", now);
      insertRelation(conn, 5001, "MemoOwnerC", "FRIEND", "", now);
      insertActor(conn, 5002, 50002L, "MemoBlock1", "MemoBlock1C");
      insertRelation(conn, 5000, "MemoBlock1C", "BLOCKED", "", now);
      conn.commit();
      conn.setAutoCommit(true);
    }

    Session owner = actor(5000, 50000L, "MemoOwner");
    // 1) OP_CHANGE_MEMO 拒绝 120 个 '<'（转义后 480 码元），放行正常 120 字符
    check(dispatchResult(owner, P12FriendMentorService.OP_CHANGE_MEMO,
            pair("MemoFriend1C", malicious120)) == 1,
        "OP_CHANGE_MEMO 应拒绝 120 个 '<' 转义放大备注");
    check(dispatchResult(owner, P12FriendMentorService.OP_CHANGE_MEMO,
            pair("MemoFriend1C", normal120)) == 0,
        "OP_CHANGE_MEMO 应放行正常 120 字符备注");

    // 2) OP_CHANGE_BLOCKING 拒绝 120 个 '<'，放行正常 120 字符
    byte[] badBlock = new PacketWriter()
        .bytes(wide("MemoBlock1C")).bytes(wide("Memo")).bytes(wide(malicious120)).toByteArray();
    byte[] okBlock = new PacketWriter()
        .bytes(wide("MemoBlock1C")).bytes(wide("Memo")).bytes(wide(normal120)).toByteArray();
    check(dispatchResult(owner, P12FriendMentorService.OP_CHANGE_BLOCKING, badBlock) == 1,
        "OP_CHANGE_BLOCKING 应拒绝 120 个 '<' 转义放大备注");
    check(dispatchResult(owner, P12FriendMentorService.OP_CHANGE_BLOCKING, okBlock) == 0,
        "OP_CHANGE_BLOCKING 应放行正常 120 字符备注");

    // 3) 预置 100 名好友 + 100 名黑名单各含 480 字符历史脏备注（首条含代理对边界）
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      insertActor(conn, 6000, 60000L, "HeavyOwner", "HeavyOwnerC");
      for (int i = 1; i <= 100; i++) {
        String memo = (i == 1) ? surrogateBoundaryMemo : legacy480;
        int fid = 6100 + i;
        insertActor(conn, fid, 61000L + i, "HFL" + i, "HeavyFriend_" + i);
        insertRelation(conn, 6000, "HeavyFriend_" + i, "FRIEND", memo, now + i);
        insertRelation(conn, fid, "HeavyOwnerC", "FRIEND", "", now + i);

        int bid = 6300 + i;
        insertActor(conn, bid, 63000L + i, "HBL" + i, "HeavyBlock_" + i);
        insertRelation(conn, 6000, "HeavyBlock_" + i, "BLOCKED", memo, now + i);
      }
      conn.commit();
      conn.setAutoCommit(true);
    }

    Session heavy = actor(6000, 60000L, "HeavyOwner");
    Map<String, Object> friendOut = new LinkedHashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, 6000, heavy, new Packet(P12FriendMentorService.OP_REQ_FRIEND_INFOS, EMPTY), friendOut);
    byte[] friendFrame = assembleS2cFrame(2038, friendOut);
    check(friendFrame.length <= FrameCodec.MAX_FRAME_U16,
        "100 好友 480 字符历史备注组帧总长必须 <= 65535，实际=" + friendFrame.length);
    ContainerPayload friends = (ContainerPayload) friendOut.get("Friends");
    check(friends != null && !friends.arrayItems().isEmpty(), "好友列表不应为空");
    // 验证首条好友代理对边界安全截断：239 个 'x'，无孤立高代理
    PacketReader firstFriend = new PacketReader(friends.arrayItems().getFirst());
    firstFriend.u64(); // oid
    readWstr(firstFriend); // name
    readWstr(firstFriend); // channelId
    readWstr(firstFriend); // channelName
    readWstr(firstFriend); // stageId
    readWstr(firstFriend); // className
    String truncatedMemo = readWstr(firstFriend);
    check(truncatedMemo.length() == 239 && !Character.isHighSurrogate(truncatedMemo.charAt(238)),
        "历史备注代理对边界应安全退位截断为 239 码元，实际=" + truncatedMemo.length());

    Map<String, Object> blockOut = new LinkedHashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, 6000, heavy, new Packet(P12FriendMentorService.OP_REQ_BLOCKING_LIST, EMPTY), blockOut);
    byte[] blockFrame = assembleS2cFrame(23943, blockOut);
    check(blockFrame.length <= FrameCodec.MAX_FRAME_U16,
        "100 黑名单 480 字符历史备注组帧总长必须 <= 65535，实际=" + blockFrame.length);
    ContainerPayload blocks = (ContainerPayload) blockOut.get("BlockingLists");
    check(blocks != null && !blocks.arrayItems().isEmpty(), "黑名单列表不应为空");
    check(SocialBody.MAX_ESCAPED_MEMO_UTF16_BYTES == 484, "转义后备注预算常量应为 484B");
  }

  private static String readWstr(PacketReader r) {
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

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l009-friend-e2e-");
    Path dbPath = dir.resolve("synthetic.db");
    Database db = new Database(dbPath.toString());
    try {
      L009FriendGuardEndToEndTest suite = new L009FriendGuardEndToEndTest(db);
      suite.testPushFloodBlocking();
      suite.testIncomingQuotaSoftDeleteAndTtlPurge();
      suite.testThousandLegacyAppliesFrameSafe();
      suite.testEscapedMemoBudgetAndLegacyReadFrames();
      System.out.println("L009FriendGuardEndToEndTest PASS (" + suite.checks.get() + " checks)");
    } finally {
      System.clearProperty(L009FriendQuotaAndFrameGuard.FEATURE_SWITCH_PROP);
      P12SocialService.setSocialPacketPusher(null);
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      for (Path p : Set.of(dbPath, dir.resolve("synthetic.db-wal"), dir.resolve("synthetic.db-shm"))) {
        Files.deleteIfExists(p);
      }
      Files.deleteIfExists(dir);
    }
  }
}
