// 【模块职责】验证 RaidInstanceService 活跃会话表、跨 EventLoop 加密广播、断线摘除与冷会话降级。
// 【上游入口与下游输出】使用临时 SQLite、EmbeddedChannel 与 LocalChannel 多线程事件循环；绝不触碰线上库。
// 【线程模型与不变量】所有跨会话写帧在目标 EventLoop 线程完成组帧与流加密；数据库提交与网络广播严格解耦。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更团本广播协议或会话清理策略后必须运行本测试。
package org.jfzr.pvp;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RaidAsyncBroadcastRegression {
  private RaidAsyncBroadcastRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("raid-async-broadcast-");
    Path dbPath = dir.resolve("raid_broadcast.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testMultiSessionLifecycleBroadcasts(dao);
      testCrossEventLoopEncryptedBroadcast(dao);
      testInviteOnlineAndColdSession(dao);
      testDisconnectAndLazyEviction(dao);
      testSessionlessAndFaultIsolation(dao);
      testKickVoteAndInviteBroadcasts(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: RaidAsyncBroadcastRegression (all 6 suites passed)");
  }

  private static void testMultiSessionLifecycleBroadcasts(P12WaveStateDao dao) {
    EmbeddedChannel chLead = new EmbeddedChannel();
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    Session sLead = boundSession("lead-1001", chLead, 1001, 10010L, "Lead1001");
    Session sA = boundSession("mate-1002", chA, 1002, 10020L, "Mate1002");
    Session sB = boundSession("mate-1003", chB, 1003, 10030L, "Mate1003");
    try {
      Map<String, Object> ov = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(
          dao, 1001, sLead, new Packet(RaidInstanceService.OP_CREATE_RAID, new byte[0]), ov);
      int raid = ((Number) ov.get("Serial")).intValue();
      check(raid > 0 && RaidInstanceService.hasActiveSession(1001), "leader created & registered");

      // Member A requests join via OP_REQ_JOIN_RAID and leader approves via OP_ANSWER_JOIN
      byte[] joinBody = new PacketWriter().u32(raid).toByteArray();
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1002, sA, new Packet(RaidInstanceService.OP_REQ_JOIN_RAID, joinBody), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "member A packet join request succeeded");
      byte[] approveA = new PacketWriter().u64(1002L).u32(1).toByteArray();
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1001, sLead, new Packet(RaidInstanceService.OP_ANSWER_JOIN, approveA), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "leader approved member A join");
      List<Packet> leadPkts = drainFrames(chLead, null);
      check(leadPkts.size() == 1 && leadPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "leader received SetRaidInfo on A join");
      Map<String, Object> infoA = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_SET_RAID_INFO, leadPkts.get(0).body());
      check(Long.valueOf(raid).equals(infoA.get("Serial"))
          && Long.valueOf(0L).equals(infoA.get("RaidState")), "SetRaidInfo serial & recruiting state");
      List<Packet> aJoinPkts = drainFrames(chA, null);
      check(aJoinPkts.size() == 1 && aJoinPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "newly approved member A also received SetRaidInfo broadcast");

      // Member B registers via list query then joins via service call
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1003, sB, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), ov);
      check(RaidInstanceService.hasActiveSession(1003), "member B registered via raid list");
      String wk = RaidInstanceService.weekKey(Instant.now());
      check(RaidInstanceService.joinRaid(dao, raid, 1003, 10030L, "Mate1003", 2, wk), "B joined");
      check(drainFrames(chLead, null).size() == 1, "leader notified on B join");
      check(drainFrames(chA, null).size() == 1, "member A notified on B join");
      check(drainFrames(chB, null).isEmpty(), "member B excluded on B join");

      // Member A toggles ready
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1002, sA, new Packet(RaidInstanceService.OP_CHANGE_READY, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "ready toggle succeeded");
      List<Packet> leadReady = drainFrames(chLead, null);
      List<Packet> bReady = drainFrames(chB, null);
      check(leadReady.size() == 1 && bReady.size() == 1
          && leadReady.get(0).opcode() == RaidInstanceService.S2C_CHANGE_RAID_READY_STATE,
          "leader and B received ChangeRaidReadyState");
      Map<String, Object> readyFields = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_CHANGE_RAID_READY_STATE, leadReady.get(0).body());
      check(Long.valueOf(1002L).equals(readyFields.get("OidPlayer"))
          && Long.valueOf(1L).equals(readyFields.get("MemberState")), "ready payload fields");
      check(drainFrames(chA, null).isEmpty(), "actor A excluded from ready broadcast");

      // Member A updates waiting village -> SetRaidInfo
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1002, sA, new Packet(RaidInstanceService.OP_JOIN_WAITING, new byte[0]), ov);
      check(drainFrames(chLead, null).size() == 1 && drainFrames(chB, null).size() == 1,
          "waiting village broadcasts SetRaidInfo");

      // Member B also readies up and joins waiting village so StartRaidPolicy.STRICT succeeds
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1003, sB, new Packet(RaidInstanceService.OP_CHANGE_READY, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "member B ready toggle succeeded");
      check(drainFrames(chLead, null).size() == 1 && drainFrames(chA, null).size() == 1,
          "leader and A received B ChangeRaidReadyState");
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1003, sB, new Packet(RaidInstanceService.OP_JOIN_WAITING, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "member B join waiting succeeded");
      check(drainFrames(chLead, null).size() == 1 && drainFrames(chA, null).size() == 1,
          "leader and A received B SetRaidInfo");

      // Leader starts raid -> StartRaid + SetRaidInfo to A and B
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1001, sLead, new Packet(RaidInstanceService.OP_START_RAID, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "start raid succeeded");
      List<Packet> aStart = drainFrames(chA, null);
      List<Packet> bStart = drainFrames(chB, null);
      check(aStart.size() == 2 && bStart.size() == 2
          && aStart.get(0).opcode() == RaidInstanceService.S2C_START_RAID
          && aStart.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "A and B received StartRaid + SetRaidInfo");
      Map<String, Object> startInfo = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_SET_RAID_INFO, aStart.get(1).body());
      check(Long.valueOf(1L).equals(startInfo.get("RaidState"))
          && Long.valueOf(1L).equals(startInfo.get("StepNumber")), "IN_PROGRESS phase 1");
      check(drainFrames(chLead, null).isEmpty(), "leader excluded from start broadcast");

      // Server advances phase -> all 3 members receive UpdateAllRaidStageState
      check(RaidInstanceService.advancePhase(dao, raid, 50) == 2, "advanced to phase 2");
      for (EmbeddedChannel ch : List.of(chLead, chA, chB)) {
        List<Packet> phasePkts = drainFrames(ch, null);
        check(phasePkts.size() == 1
            && phasePkts.get(0).opcode() == RaidInstanceService.S2C_UPDATE_ALL_RAID_STAGE_STATE,
            "all members received UpdateAllRaidStageState");
        Map<String, Object> st = P12BinaryWireCodec.decodeS2c(
            RaidInstanceService.S2C_UPDATE_ALL_RAID_STAGE_STATE, phasePkts.get(0).body());
        check(((Number) st.get("StageStateStartTime")).longValue() > 0L, "valid stage start time");
      }

      // Leader voluntarily leaves -> A and B receive LeaveRaid (with new leader 10020) + SetRaidInfo
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1001, sLead, new Packet(RaidInstanceService.OP_LEAVE_RAID, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "leader leave succeeded");
      List<Packet> aLeave = drainFrames(chA, null);
      List<Packet> bLeave = drainFrames(chB, null);
      check(aLeave.size() == 2 && bLeave.size() == 2
          && aLeave.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID
          && aLeave.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "A and B received LeaveRaid + SetRaidInfo on leader leave");
      Map<String, Object> leaveFields = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_LEAVE_RAID, aLeave.get(0).body());
      check(Long.valueOf(1001L).equals(leaveFields.get("OidPlayer"))
          && Long.valueOf(10020L).equals(leaveFields.get("ChangeLeaderOidAccount"))
          && Boolean.FALSE.equals(leaveFields.get("IsDelay")), "voluntary leave + leader transfer");
      Map<String, Object> postLeaveInfo = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_SET_RAID_INFO, aLeave.get(1).body());
      check(Long.valueOf(10020L).equals(postLeaveInfo.get("LeaderOidAccount")), "SetRaidInfo new leader");
      check(drainFrames(chLead, null).isEmpty(), "leaving leader excluded");

      // New leader A triggers OP_RAID_FAIL -> B receives RaidFail
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1002, sA, new Packet(RaidInstanceService.OP_RAID_FAIL, new byte[0]), ov);
      check(Boolean.TRUE.equals(ov.get("IsSuccess")), "new leader raid fail succeeded");
      List<Packet> bFail = drainFrames(chB, null);
      check(bFail.size() == 1 && bFail.get(0).opcode() == RaidInstanceService.S2C_RAID_FAIL,
          "B received RaidFail");
      Map<String, Object> failFields = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_RAID_FAIL, bFail.get(0).body());
      check(Boolean.TRUE.equals(failFields.get("IsSuccess")), "RaidFail IsSuccess=true");
      check(drainFrames(chA, null).isEmpty(), "actor A excluded from RaidFail broadcast");
    } finally {
      RaidInstanceService.onDisconnect(dao, 1001);
      RaidInstanceService.onDisconnect(dao, 1002);
      RaidInstanceService.onDisconnect(dao, 1003);
      chLead.finishAndReleaseAll();
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void testCrossEventLoopEncryptedBroadcast(P12WaveStateDao dao) throws Exception {
    var group = new MultiThreadIoEventLoopGroup(2, LocalIoHandler.newFactory());
    LocalAddress addr = new LocalAddress("raid-broadcast-test-" + System.nanoTime());
    Channel serverChannel = new ServerBootstrap()
        .group(group)
        .channel(LocalServerChannel.class)
        .childHandler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel ch) {}
        })
        .bind(addr)
        .syncUninterruptibly()
        .channel();

    List<byte[]> capturedRawFrames = new CopyOnWriteArrayList<>();
    List<Boolean> writeOnOwnLoop = new CopyOnWriteArrayList<>();
    CountDownLatch latch = new CountDownLatch(4); // SetRaidInfo + StartRaid + SetRaidInfo + RaidFail

    Channel chLead = new Bootstrap()
        .group(group)
        .channel(LocalChannel.class)
        .handler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel ch) {}
        })
        .connect(addr)
        .syncUninterruptibly()
        .channel();

    Channel chMate = new Bootstrap()
        .group(group)
        .channel(LocalChannel.class)
        .handler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel ch) {
            ch.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
              @Override
              public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                writeOnOwnLoop.add(ctx.channel().eventLoop().inEventLoop());
                if (msg instanceof ByteBuf buf) {
                  byte[] bytes = new byte[buf.readableBytes()];
                  buf.getBytes(buf.readerIndex(), bytes);
                  capturedRawFrames.add(bytes);
                  buf.release();
                }
                promise.setSuccess();
                latch.countDown();
              }
            });
          }
        })
        .connect(addr)
        .syncUninterruptibly()
        .channel();

    check(chLead.isActive() && chMate.isActive(), "local channels must be active");

    int encKey = 0x13572468;
    int decKey = 0x24681357;
    Session sLead = boundSession("el-lead", chLead, 1501, 15010L, "ElLead");
    Session sMate = boundSession("el-mate", chMate, 1502, 15020L, "ElMate");
    sMate.enableCrypt(encKey, decKey);
    ICryptor clientDecryptor = CryptorFactory.clientUplink(decKey);

    try {
      String wk = RaidInstanceService.weekKey(Instant.now());
      int raid = RaidInstanceService.createRaid(dao, 1501, 15010L, "ElLead", "CryptRaid", "CRYPT_R", 2);
      check(raid > 0, "crypt raid created");
      // Register both sessions via handlePacket (called from main thread -> off-loop!)
      RaidInstanceService.handlePacket(
          dao, 1501, sLead, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]),
          new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 1502, sMate, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]),
          new LinkedHashMap<>());
      check(RaidInstanceService.hasActiveSession(1502), "1502 registered on active LocalChannel");
      check(RaidInstanceService.joinRaid(dao, raid, 1502, 15020L, "ElMate", 1, wk), "1502 joined");
      check(RaidInstanceService.joinRaid(dao, raid, 1503, 15030L, "ElThird", 2, wk), "1503 joined");
      check(RaidInstanceService.startRaid(dao, raid, 1501, wk), "crypt raid started");
      check(RaidInstanceService.failRaid(dao, raid, 1501), "crypt raid failed");

      check(latch.await(5, TimeUnit.SECONDS), "all 4 cross-EventLoop encrypted frames delivered");
      check(capturedRawFrames.size() == 4, "exact 4 encrypted frames captured");
      for (Boolean onLoop : writeOnOwnLoop) {
        check(Boolean.TRUE.equals(onLoop), "write executed strictly on target EventLoop thread");
      }
      check(sMate.sentBytes() > 0L, "session tx byte counter updated");

      int[] expectedOps = {
        RaidInstanceService.S2C_SET_RAID_INFO,
        RaidInstanceService.S2C_START_RAID,
        RaidInstanceService.S2C_SET_RAID_INFO,
        RaidInstanceService.S2C_RAID_FAIL
      };
      for (int i = 0; i < expectedOps.length; i++) {
        Packet decoded = decodeFrame(capturedRawFrames.get(i), clientDecryptor);
        check(decoded.opcode() == expectedOps[i],
            "decrypted frame " + i + " opcode mismatch: " + decoded.opcode());
        P12BinaryWireCodec.decodeS2c(decoded.opcode(), decoded.body());
      }
    } finally {
      RaidInstanceService.onDisconnect(dao, 1501);
      RaidInstanceService.onDisconnect(dao, 1502);
      RaidInstanceService.onDisconnect(dao, 1503);
      chLead.close().syncUninterruptibly();
      chMate.close().syncUninterruptibly();
      serverChannel.close().syncUninterruptibly();
      group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testInviteOnlineAndColdSession(P12WaveStateDao dao) {
    EmbeddedChannel chLead = new EmbeddedChannel();
    EmbeddedChannel chTarget = new EmbeddedChannel();
    Session sLead = boundSession("inv-lead", chLead, 2001, 20010L, "InvLead");
    Session sTarget = boundSession("inv-target", chTarget, 2002, 20020L, "InvTarget");
    try {
      Map<String, Object> ov = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(
          dao, 2001, sLead, new Packet(RaidInstanceService.OP_CREATE_RAID, new byte[0]), ov);
      int raid = ((Number) ov.get("Serial")).intValue();
      check(raid > 0, "invite raid created");

      // Target touches raid routing once -> registered in ACTIVE_SESSIONS
      RaidInstanceService.handlePacket(
          dao, 2002, sTarget, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]),
          new LinkedHashMap<>());

      // Invite registered online target 2002
      ov.clear();
      byte[] targetPayload = new PacketWriter().u64(2002L).toByteArray();
      RaidInstanceService.handlePacket(
          dao, 2001, sLead, new Packet(RaidInstanceService.OP_INVITE_REQUESTER, targetPayload), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "invite to online target succeeded");
      List<Packet> targetPkts = drainFrames(chTarget, null);
      check(targetPkts.size() == 1
          && targetPkts.get(0).opcode() == RaidInstanceService.S2C_INVITE_JOIN_RAID_REQUESTER,
          "target received InviteJoinRaidRequester");
      Map<String, Object> inv = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_INVITE_JOIN_RAID_REQUESTER, targetPkts.get(0).body());
      check(Long.valueOf(raid).equals(inv.get("RaidSerial"))
          && Long.valueOf(2001L).equals(inv.get("OidPlayer"))
          && "InvLead".equals(inv.get("PlayerId")), "invite payload fields match");

      // Invite unregistered cold target 2099 -> graceful degradation, Result=0, no exception
      ov.clear();
      byte[] coldPayload = new PacketWriter().u64(2099L).toByteArray();
      RaidInstanceService.handlePacket(
          dao, 2001, sLead, new Packet(RaidInstanceService.OP_INVITE_REQUESTER, coldPayload), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "cold target invite degrades gracefully");
    } finally {
      RaidInstanceService.onDisconnect(dao, 2001);
      RaidInstanceService.onDisconnect(dao, 2002);
      chLead.finishAndReleaseAll();
      chTarget.finishAndReleaseAll();
    }
  }

  private static void testDisconnectAndLazyEviction(P12WaveStateDao dao) {
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    EmbeddedChannel ch3 = new EmbeddedChannel();
    EmbeddedChannel ch4Old = new EmbeddedChannel();
    EmbeddedChannel ch4New = new EmbeddedChannel();
    Session s1 = boundSession("d-3001", ch1, 3001, 30010L, "D3001");
    Session s2 = boundSession("d-3002", ch2, 3002, 30020L, "D3002");
    Session s3 = boundSession("d-3003", ch3, 3003, 30030L, "D3003");
    Session s4Old = boundSession("d-3004-old", ch4Old, 3004, 30040L, "D3004");
    Session s4New = boundSession("d-3004-new", ch4New, 3004, 30040L, "D3004");
    try {
      String wk = RaidInstanceService.weekKey(Instant.now());
      int raid = RaidInstanceService.createRaid(dao, 3001, 30010L, "D3001", "DiscRaid", "DISC_R", 2);
      RaidInstanceService.handlePacket(
          dao, 3001, s1, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 3002, s2, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 3003, s3, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 3004, s4Old, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());

      check(RaidInstanceService.joinRaid(dao, raid, 3002, 30020L, "D3002", 1, wk), "3002 joined");
      check(RaidInstanceService.joinRaid(dao, raid, 3003, 30030L, "D3003", 1, wk), "3003 joined");
      check(RaidInstanceService.joinRaid(dao, raid, 3004, 30040L, "D3004", 1, wk), "3004 joined");
      drainFrames(ch1, null);
      drainFrames(ch2, null);
      drainFrames(ch3, null);
      drainFrames(ch4Old, null);

      // Disconnect leader 3001 -> immediate eviction + LeaveRaid + SetRaidInfo to 3002, 3003, 3004
      RaidInstanceService.onDisconnect(dao, 3001);
      check(!RaidInstanceService.hasActiveSession(3001), "3001 immediately evicted on disconnect");
      List<Packet> p2 = drainFrames(ch2, null);
      check(p2.size() == 2
          && p2.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID
          && p2.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "3002 received LeaveRaid + SetRaidInfo on leader disconnect");
      Map<String, Object> lv = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_LEAVE_RAID, p2.get(0).body());
      check(Long.valueOf(3001L).equals(lv.get("OidPlayer"))
          && Boolean.TRUE.equals(lv.get("IsDelay"))
          && Long.valueOf(30020L).equals(lv.get("ChangeLeaderOidAccount")),
          "disconnect LeaveRaid has IsDelay=true and new leader 30020");
      check(drainFrames(ch1, null).isEmpty(), "disconnected 3001 receives nothing");
      drainFrames(ch3, null);
      drainFrames(ch4Old, null);

      // Close ch3 -> lazy eviction on next broadcast without error
      ch3.close();
      // Reconnect 3004 with s4New and close ch4Old -> s4New must remain registered and receive broadcast
      RaidInstanceService.handlePacket(
          dao, 3004, s4New, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      ch4Old.close();

      RaidInstanceService.handlePacket(
          dao, 3002, s2, new Packet(RaidInstanceService.OP_CHANGE_READY, new byte[0]), new LinkedHashMap<>());
      check(!RaidInstanceService.hasActiveSession(3003), "closed ch3 lazily evicted");
      check(RaidInstanceService.hasActiveSession(3004), "reconnected s4New preserved");
      List<Packet> p4New = drainFrames(ch4New, null);
      check(p4New.size() == 1
          && p4New.get(0).opcode() == RaidInstanceService.S2C_CHANGE_RAID_READY_STATE,
          "reconnected s4New received broadcast");

      // Character switch mismatch on s4New -> lazy eviction without delivering wrong-character packet
      s4New.characterId(9999);
      RaidInstanceService.handlePacket(
          dao, 3002, s2, new Packet(RaidInstanceService.OP_JOIN_WAITING, new byte[0]), new LinkedHashMap<>());
      check(!RaidInstanceService.hasActiveSession(3004), "rebound session lazily evicted");
      check(drainFrames(ch4New, null).isEmpty(), "rebound session did not receive old character packet");
    } finally {
      RaidInstanceService.onDisconnect(dao, 3001);
      RaidInstanceService.onDisconnect(dao, 3002);
      RaidInstanceService.onDisconnect(dao, 3003);
      RaidInstanceService.onDisconnect(dao, 3004);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      ch3.finishAndReleaseAll();
      ch4Old.finishAndReleaseAll();
      ch4New.finishAndReleaseAll();
    }
  }

  private static void testSessionlessAndFaultIsolation(P12WaveStateDao dao) {
    EmbeddedChannel chHealthy = new EmbeddedChannel();
    EmbeddedChannel chRevoked = new EmbeddedChannel();
    Session sHealthy = boundSession("f-4001", chHealthy, 4001, 40010L, "F4001");
    Session sRevoked = boundSession("f-4002", chRevoked, 4002, 40020L, "F4002");
    Session sNullChannel = new Session("f-null-ch", null, Stage.GAME);
    sNullChannel.characterId(4003);
    try {
      String wk = RaidInstanceService.weekKey(Instant.now());
      int raid = RaidInstanceService.createRaid(dao, 4001, 40010L, "F4001", "FaultRaid", "FAULT_R", 2);
      RaidInstanceService.handlePacket(
          dao, 4001, sHealthy, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]),
          new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 4002, sRevoked, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]),
          new LinkedHashMap<>());
      // Null session and null channel must silently degrade
      RaidInstanceService.handlePacket(
          dao, 4003, null, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]),
          new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 4003, sNullChannel, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]),
          new LinkedHashMap<>());
      check(!RaidInstanceService.hasActiveSession(4003), "null channel session not registered");

      check(RaidInstanceService.joinRaid(dao, raid, 4002, 40020L, "F4002", 1, wk), "4002 joined");
      drainFrames(chHealthy, null);
      sRevoked.revoke();
      check(RaidInstanceService.joinRaid(dao, raid, 4003, 40030L, "F4003", 1, wk), "4003 joined");
      check(!RaidInstanceService.hasActiveSession(4002), "revoked session lazily evicted");
      check(drainFrames(chRevoked, null).isEmpty(), "revoked session received no frame");
      List<Packet> healthyPkts = drainFrames(chHealthy, null);
      check(healthyPkts.size() == 1
          && healthyPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "healthy member still received broadcast despite peer revocation");
    } finally {
      RaidInstanceService.onDisconnect(dao, 4001);
      RaidInstanceService.onDisconnect(dao, 4002);
      RaidInstanceService.onDisconnect(dao, 4003);
      chHealthy.finishAndReleaseAll();
      chRevoked.finishAndReleaseAll();
    }
  }

  private static void testKickVoteAndInviteBroadcasts(P12WaveStateDao dao) {
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    EmbeddedChannel ch3 = new EmbeddedChannel();
    EmbeddedChannel ch4 = new EmbeddedChannel();
    EmbeddedChannel ch5 = new EmbeddedChannel();
    Session s1 = boundSession("k-5001", ch1, 5001, 50010L, "K5001");
    Session s2 = boundSession("k-5002", ch2, 5002, 50020L, "K5002");
    Session s3 = boundSession("k-5003", ch3, 5003, 50030L, "K5003");
    Session s4 = boundSession("k-5004", ch4, 5004, 50040L, "K5004");
    Session s5 = boundSession("k-5005", ch5, 5005, 50050L, "K5005");
    try {
      Map<String, Object> ov = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(
          dao, 5001, s1, new Packet(RaidInstanceService.OP_CREATE_RAID, new byte[0]), ov);
      int raid = ((Number) ov.get("Serial")).intValue();
      check(raid > 0, "kick broadcast raid created");

      // Register sessions for 5002..5005
      for (Object[] pair : new Object[][] {{5002, s2}, {5003, s3}, {5004, s4}, {5005, s5}}) {
        RaidInstanceService.handlePacket(
            dao, (int) pair[0], (Session) pair[1],
            new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      }

      // Invite 5002 and accept via OP_ANSWER_REQUESTER -> SetRaidInfo broadcast to leader and 5002
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 5001, s1,
          new Packet(RaidInstanceService.OP_INVITE_REQUESTER, new PacketWriter().u64(5002L).toByteArray()),
          ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "invited 5002");
      drainFrames(ch2, null);
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 5002, s2,
          new Packet(RaidInstanceService.OP_ANSWER_REQUESTER, new PacketWriter().u32(raid).u32(1).toByteArray()),
          ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "5002 accepted invite");
      List<Packet> leadInvPkts = drainFrames(ch1, null);
      List<Packet> mateInvPkts = drainFrames(ch2, null);
      check(leadInvPkts.size() == 1 && leadInvPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "leader received SetRaidInfo on AnswerJoinRaidRequester");
      check(mateInvPkts.size() == 1 && mateInvPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "accepted player received SetRaidInfo on AnswerJoinRaidRequester");

      String wk = RaidInstanceService.weekKey(Instant.now());
      check(RaidInstanceService.joinRaid(dao, raid, 5003, 50030L, "K5003", 2, wk), "5003 joined");
      check(RaidInstanceService.joinRaid(dao, raid, 5004, 50040L, "K5004", 3, wk), "5004 joined");
      check(RaidInstanceService.joinRaid(dao, raid, 5005, 50050L, "K5005", 4, wk), "5005 joined");
      drainFrames(ch1, null);
      drainFrames(ch2, null);
      drainFrames(ch3, null);
      drainFrames(ch4, null);
      drainFrames(ch5, null);

      // Direct kick 5005 in RECRUITING -> LeaveRaid + SetRaidInfo to remaining members AND kicked target 5005
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 5001, s1,
          new Packet(RaidInstanceService.OP_KICK_MEMBER, new PacketWriter().u64(5005L).toByteArray()),
          ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "direct kick 5005 succeeded");
      for (EmbeddedChannel ch : List.of(ch2, ch3, ch4, ch5)) {
        List<Packet> pkts = drainFrames(ch, null);
        check(pkts.size() == 2
            && pkts.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID
            && pkts.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "direct kick broadcast LeaveRaid + SetRaidInfo");
      }
      check(drainFrames(ch1, null).isEmpty(), "kicking leader excluded from direct kick broadcast");

      // Start 4-member raid -> initiate kick vote against 5004 -> broadcast KickMember + SetRaidInfo
      check(RaidInstanceService.startRaid(dao, raid, 5001, wk), "started 4-member raid");
      drainFrames(ch1, null);
      drainFrames(ch2, null);
      drainFrames(ch3, null);
      drainFrames(ch4, null);

      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 5002, s2,
          new Packet(RaidInstanceService.OP_KICK_MEMBER, new PacketWriter().u64(5004L).toByteArray()),
          ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "5002 started kick vote against 5004");
      for (EmbeddedChannel ch : List.of(ch1, ch3, ch4)) {
        List<Packet> pkts = drainFrames(ch, null);
        check(pkts.size() == 2
            && pkts.get(0).opcode() == RaidInstanceService.S2C_KICK_MEMBER
            && pkts.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "kick vote start broadcast KickMember + SetRaidInfo");
      }

      // Cancel kick vote -> broadcast CancelKickMember
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 5002, s2, new Packet(RaidInstanceService.OP_CANCEL_KICK, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "5002 cancelled kick vote");
      for (EmbeddedChannel ch : List.of(ch1, ch3, ch4)) {
        List<Packet> pkts = drainFrames(ch, null);
        check(pkts.size() == 1
            && pkts.get(0).opcode() == RaidInstanceService.S2C_CANCEL_KICK_MEMBER,
            "cancel kick broadcast CancelKickMember");
      }

      // Re-initiate kick vote -> 5001 votes yes (2/3 majority passes) -> broadcast AnswerKick + LeaveRaid + SetRaidInfo
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 5002, s2,
          new Packet(RaidInstanceService.OP_KICK_MEMBER, new PacketWriter().u64(5004L).toByteArray()),
          ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "re-started kick vote");
      drainFrames(ch1, null);
      drainFrames(ch2, null);
      drainFrames(ch3, null);
      drainFrames(ch4, null);

      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 5001, s1, new Packet(RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")) && Integer.valueOf(1).equals(ov.get("VoteResult")),
          "kick vote passed");
      for (EmbeddedChannel ch : List.of(ch2, ch3, ch4)) {
        List<Packet> pkts = drainFrames(ch, null);
        check(pkts.size() == 3
            && pkts.get(0).opcode() == RaidInstanceService.S2C_ANSWER_KICK_MEMBER
            && pkts.get(1).opcode() == RaidInstanceService.S2C_LEAVE_RAID
            && pkts.get(2).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "kick vote pass broadcast AnswerKick + LeaveRaid + SetRaidInfo");
      }
      check(drainFrames(ch1, null).isEmpty(), "deciding voter excluded from own broadcast");
    } finally {
      RaidInstanceService.onDisconnect(dao, 5001);
      RaidInstanceService.onDisconnect(dao, 5002);
      RaidInstanceService.onDisconnect(dao, 5003);
      RaidInstanceService.onDisconnect(dao, 5004);
      RaidInstanceService.onDisconnect(dao, 5005);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      ch3.finishAndReleaseAll();
      ch4.finishAndReleaseAll();
      ch5.finishAndReleaseAll();
    }
  }

  private static Session boundSession(
      String id, io.netty.channel.Channel channel, int charId, long accountId, String account) {
    Session s = new Session(id, channel, Stage.GAME);
    s.account(account);
    s.accountId(accountId);
    s.characterId(charId);
    return s;
  }

  private static List<Packet> drainFrames(EmbeddedChannel channel, ICryptor decryptor) {
    List<Packet> out = new ArrayList<>();
    for (;;) {
      Object msg = channel.readOutbound();
      if (msg == null) {
        break;
      }
      if (msg instanceof ByteBuf buf) {
        byte[] raw = new byte[buf.readableBytes()];
        buf.getBytes(buf.readerIndex(), raw);
        buf.release();
        out.add(decodeFrame(raw, decryptor));
      }
    }
    return out;
  }

  private static Packet decodeFrame(byte[] raw, ICryptor decryptor) {
    byte[] frame = raw.clone();
    check(frame.length >= FrameCodec.HEADER_LEN, "frame shorter than header");
    int totalLen = FrameCodec.peekTotalLength(frame);
    int streamHash = FrameCodec.peekStreamHash(frame);
    check(totalLen == frame.length, "frame length header mismatch");
    check(streamHash == FrameCodec.HASH_NETSTREAM, "unexpected stream hash: " + streamHash);
    if (decryptor != null) {
      decryptor.decodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
    }
    int opcode = FrameCodec.peekOpcode(frame);
    byte[] body = frame.length == FrameCodec.HEADER_LEN
        ? new byte[0]
        : Arrays.copyOfRange(frame, FrameCodec.HEADER_LEN, frame.length);
    return new Packet(opcode, body);
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
