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
import java.nio.charset.StandardCharsets;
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
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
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
      testInProgressDisconnectDelayRejoinAndTimeoutBroadcasts(dao);
      testSessionlessAndFaultIsolation(dao);
      testKickVoteAndInviteBroadcasts(dao);
      testDelayedLeaveLogoutTicksContract(dao);
      testManagementRoutesBroadcasts(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: RaidAsyncBroadcastRegression (all 9 suites passed)");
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

      // Member A requests join via OP_REQ_JOIN_RAID -> leader receives S2C RequestJoinRaid (39482)
      byte[] joinBody = new PacketWriter().u32(raid).toByteArray();
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1002, sA, new Packet(RaidInstanceService.OP_REQ_JOIN_RAID, joinBody), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "member A packet join request succeeded");
      List<Packet> leadReqPkts = drainFrames(chLead, null);
      check(leadReqPkts.size() == 1
          && leadReqPkts.get(0).opcode() == RaidInstanceService.S2C_REQUEST_JOIN_RAID,
          "leader received RequestJoinRaid (39482) on A join request");
      Map<String, Object> reqFields = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_REQUEST_JOIN_RAID, leadReqPkts.get(0).body());
      check(Long.valueOf(raid).equals(reqFields.get("RaidSerial"))
          && Long.valueOf(1002L).equals(reqFields.get("OidPlayer"))
          && "Mate1002".equals(reqFields.get("PlayerId")),
          "RequestJoinRaid notification carries applicant profile and raid serial");
      byte[] approveA = new PacketWriter().u64(1002L).u32(1).toByteArray();
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1001, sLead, new Packet(RaidInstanceService.OP_ANSWER_JOIN, approveA), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "leader approved member A join");
      List<Packet> leadPkts = drainFrames(chLead, null);
      check(leadPkts.size() == 1 && leadPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "leader received SetRaidInfo on A join");
      DecodedSetRaidInfo infoA = decodeSetRaidInfo(leadPkts.get(0).body());
      check(infoA.serial() == raid && infoA.raidState() == 0
          && infoA.memberCount() == 2 && infoA.stageCount() > 0
          && infoA.clearLimitTimeTicks() > 600_000_000_000_000_000L,
          "SetRaidInfo serial, recruiting state, non-empty Members/StageInfos & .NET Ticks ClearLimitTime");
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

      // Member A toggles ready ON -> MemberState == 2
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
          && Long.valueOf(2L).equals(readyFields.get("MemberState")),
          "ready ON broadcast uses MemberState=2");
      check(drainFrames(chA, null).isEmpty(), "actor A excluded from ready broadcast");

      // Member A toggles ready OFF -> MemberState == 1 (not 0/offline), then back ON -> MemberState == 2
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1002, sA, new Packet(RaidInstanceService.OP_CHANGE_READY, new byte[] {0}), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "ready cancel succeeded");
      Map<String, Object> cancelFields = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_CHANGE_RAID_READY_STATE, drainFrames(chLead, null).get(0).body());
      check(Long.valueOf(1002L).equals(cancelFields.get("OidPlayer"))
          && Long.valueOf(1L).equals(cancelFields.get("MemberState")),
          "ready OFF broadcast uses MemberState=1");
      drainFrames(chB, null);
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1002, sA, new Packet(RaidInstanceService.OP_CHANGE_READY, new byte[] {1}), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "ready re-enable succeeded");
      drainFrames(chLead, null);
      drainFrames(chB, null);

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

      // Leader starts raid -> StartRaid + SetRaidInfo to ALL members including leader
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 1001, sLead, new Packet(RaidInstanceService.OP_START_RAID, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "start raid succeeded");
      for (EmbeddedChannel ch : List.of(chLead, chA, chB)) {
        List<Packet> startPkts = drainFrames(ch, null);
        check(startPkts.size() == 2
            && startPkts.get(0).opcode() == RaidInstanceService.S2C_START_RAID
            && startPkts.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "all members including leader received StartRaid + SetRaidInfo");
        DecodedStartRaid startPayload = decodeStartRaid(startPkts.get(0).body());
        check(startPayload.result() == 0
            && startPayload.failPlayerCount() == 0
            && isValidDotNetTicks(startPayload.clearLimitTimeTicks())
            && startPayload.stageCount() > 0,
            "StartRaid (27799) carries Result=0, valid ClearLimitTime ticks and non-empty RaidStageInfos");
        DecodedSetRaidInfo startInfo = decodeSetRaidInfo(startPkts.get(1).body());
        check(startInfo.raidState() == 1 && startInfo.stepNumber() == 1L
            && startInfo.memberCount() == 3 && startInfo.stageCount() > 0
            && startInfo.clearLimitTimeTicks() == startPayload.clearLimitTimeTicks(),
            "IN_PROGRESS phase 1 with full Members, StageInfos and consistent ClearLimitTime");
      }

      // Server advances phase -> all 3 members receive UpdateAllRaidStageState with ChangeStateStageList & .NET Ticks
      check(RaidInstanceService.advancePhase(dao, raid, 50) == 2, "advanced to phase 2");
      for (EmbeddedChannel ch : List.of(chLead, chA, chB)) {
        List<Packet> phasePkts = drainFrames(ch, null);
        check(phasePkts.size() == 1
            && phasePkts.get(0).opcode() == RaidInstanceService.S2C_UPDATE_ALL_RAID_STAGE_STATE,
            "all members received UpdateAllRaidStageState");
        DecodedStageUpdate st = decodeUpdateAllRaidStageState(phasePkts.get(0).body());
        check(st.startTimeTicks() > 600_000_000_000_000_000L
            && st.stages().size() >= 2
            && st.stages().get(0)[2] == 2 && st.stages().get(1)[2] == 1,
            "0xFB9B broadcast carries non-empty ChangeStateStageList (stage1=2, stage2=1) and .NET Ticks");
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
      DecodedSetRaidInfo postLeaveInfo = decodeSetRaidInfo(aLeave.get(1).body());
      check(postLeaveInfo.leaderAccountId() == 10020L && postLeaveInfo.memberCount() == 2,
          "SetRaidInfo new leader and remaining 2 members");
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

      // New leader A retries FAILED raid via OP_START_RAID -> all members (leader A + B) receive ONLY SetRaidInfo (no StartRaid, no STARTED event)
      List<RaidInstanceService.RaidEvent> retryEvents = new ArrayList<>();
      RaidInstanceService.setEventListener(retryEvents::add);
      try {
        ov.clear();
        RaidInstanceService.handlePacket(
            dao, 1002, sA, new Packet(RaidInstanceService.OP_START_RAID, new byte[0]), ov);
        check(Integer.valueOf(0).equals(ov.get("Result")), "new leader retry via OP_START_RAID succeeded");
        for (EmbeddedChannel ch : List.of(chA, chB)) {
          List<Packet> retryPkts = drainFrames(ch, null);
          check(retryPkts.size() == 1
              && retryPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
              "FAILED retry broadcast contains only SetRaidInfo without StartRaid");
          DecodedSetRaidInfo retryInfo = decodeSetRaidInfo(retryPkts.get(0).body());
          check(retryInfo.raidState() == 0 && retryInfo.memberCount() == 2,
              "retry SetRaidInfo reports RECRUITING state (0)");
        }
        check(retryEvents.stream().noneMatch(e -> e.type() == RaidInstanceService.RaidEventType.STARTED),
            "FAILED retry did not emit RaidEventType.STARTED");
      } finally {
        RaidInstanceService.setEventListener(null);
      }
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
        if (decoded.opcode() == RaidInstanceService.S2C_SET_RAID_INFO) {
          DecodedSetRaidInfo setInfo = decodeSetRaidInfo(decoded.body());
          check(setInfo.memberCount() > 0 && setInfo.stageCount() > 0,
              "encrypted SetRaidInfo carries non-empty Members and StageInfos");
        } else if (decoded.opcode() == RaidInstanceService.S2C_START_RAID) {
          DecodedStartRaid startInfo = decodeStartRaid(decoded.body());
          check(startInfo.result() == 0
              && isValidDotNetTicks(startInfo.clearLimitTimeTicks())
              && startInfo.stageCount() > 0,
              "encrypted StartRaid carries valid ClearLimitTime and non-empty RaidStageInfos");
        } else {
          P12BinaryWireCodec.decodeS2c(decoded.opcode(), decoded.body());
        }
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
          && Boolean.FALSE.equals(lv.get("IsDelay"))
          && Long.valueOf(0L).equals(lv.get("LogoutTime"))
          && Long.valueOf(30020L).equals(lv.get("ChangeLeaderOidAccount")),
          "RECRUITING disconnect LeaveRaid has IsDelay=false and new leader 30020");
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

  private static void testInProgressDisconnectDelayRejoinAndTimeoutBroadcasts(P12WaveStateDao dao) {
    EmbeddedChannel chLead = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chC = new EmbeddedChannel();
    Session sLead = boundSession("g-5001", chLead, 5001, 50010L, "G5001");
    Session sB = boundSession("g-5002", chB, 5002, 50020L, "G5002");
    Session sC = boundSession("g-5003", chC, 5003, 50030L, "G5003");
    try {
      String wk = RaidInstanceService.weekKey(Instant.now());
      int raid = RaidInstanceService.createRaid(dao, 5001, 50010L, "G5001", "GraceBroadcast", "GRACE_R", 2);
      RaidInstanceService.handlePacket(
          dao, 5001, sLead, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 5002, sB, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 5003, sC, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      check(RaidInstanceService.joinRaid(dao, raid, 5002, 50020L, "G5002", 2, wk), "5002 joined");
      check(RaidInstanceService.joinRaid(dao, raid, 5003, 50030L, "G5003", 3, wk), "5003 joined");
      check(RaidInstanceService.startRaid(dao, raid, 5001, wk), "grace broadcast raid started");
      drainFrames(chLead, null);
      drainFrames(chB, null);
      drainFrames(chC, null);

      // 1) IN_PROGRESS disconnect -> LeaveRaid(IsDelay=true, LogoutTime > 0) + SetRaidInfo
      RaidInstanceService.onDisconnect(dao, 5002);
      List<Packet> leadDisc = drainFrames(chLead, null);
      check(leadDisc.size() == 2
          && leadDisc.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID
          && leadDisc.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "leader received LeaveRaid + SetRaidInfo on IN_PROGRESS disconnect");
      Map<String, Object> discFields = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_LEAVE_RAID, leadDisc.get(0).body());
      long discLogoutTicks = ((Number) discFields.get("LogoutTime")).longValue();
      check(Long.valueOf(5002L).equals(discFields.get("OidPlayer"))
          && Boolean.TRUE.equals(discFields.get("IsDelay"))
          && isValidDotNetTicks(discLogoutTicks)
          && Long.valueOf(0L).equals(discFields.get("ChangeLeaderOidAccount")),
          "IN_PROGRESS disconnect LeaveRaid has IsDelay=true and valid single-converted .NET Ticks LogoutTime");
      drainFrames(chC, null);

      // 2) AutoJoinDelayMember (0x555D) -> teammates receive SetRaidInfo
      Map<String, Object> rejoinOv = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(
          dao, 5002, sB,
          new Packet(RaidInstanceService.OP_AUTO_JOIN_DELAY, new PacketWriter().u32(raid).toByteArray()),
          rejoinOv);
      check(Integer.valueOf(0).equals(rejoinOv.get("Result")), "5002 auto rejoined");
      List<Packet> leadRejoin = drainFrames(chLead, null);
      List<Packet> cRejoin = drainFrames(chC, null);
      check(leadRejoin.size() == 1
          && leadRejoin.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO
          && cRejoin.size() == 1
          && cRejoin.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "teammates received SetRaidInfo on 0x555D rejoin");
      check(drainFrames(chB, null).isEmpty(), "rejoining 5002 excluded from self-broadcast");

      // 3) Timeout removal by leader -> online members receive LeaveRaid + SetRaidInfo
      long now = System.currentTimeMillis();
      RaidInstanceService.onDisconnect(dao, 5003);
      drainFrames(chLead, null);
      drainFrames(chB, null);
      check(RaidInstanceService.markMemberDelayed(dao, raid, 5003, now - 181_000L), "5003 timed out");
      Map<String, Object> rmOv = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(
          dao, 5001, sLead,
          new Packet(RaidInstanceService.OP_REMOVE_TIMEOUT, new PacketWriter().u64(180_000L).toByteArray()),
          rmOv);
      check(Integer.valueOf(0).equals(rmOv.get("Result"))
          && Integer.valueOf(1).equals(rmOv.get("RemovedCount")), "leader removed timed-out 5003");
      List<Packet> bRm = drainFrames(chB, null);
      List<Packet> leadRm = drainFrames(chLead, null);
      check(bRm.size() == 2
          && bRm.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID
          && bRm.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO
          && leadRm.size() == 2
          && leadRm.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID
          && leadRm.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "online members received LeaveRaid + SetRaidInfo on timeout removal");
      Map<String, Object> rmLeave = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_LEAVE_RAID, bRm.get(0).body());
      check(Long.valueOf(5003L).equals(rmLeave.get("OidPlayer"))
          && Boolean.FALSE.equals(rmLeave.get("IsDelay")),
          "timeout removal LeaveRaid has IsDelay=false");

      // 4) Leader times out (>180s) -> online member 5002 removes leader and receives leader transfer broadcast
      RaidInstanceService.onDisconnect(dao, 5001);
      drainFrames(chB, null);
      check(RaidInstanceService.markMemberDelayed(dao, raid, 5001, now - 181_000L), "leader 5001 timed out");
      Map<String, Object> leadRmOv = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(
          dao, 5002, sB,
          new Packet(RaidInstanceService.OP_REMOVE_TIMEOUT, new PacketWriter().u64(180_000L).toByteArray()),
          leadRmOv);
      check(Integer.valueOf(0).equals(leadRmOv.get("Result"))
          && Integer.valueOf(1).equals(leadRmOv.get("RemovedCount")), "5002 removed timed-out leader 5001");
      List<Packet> bLeadRm = drainFrames(chB, null);
      check(bLeadRm.size() == 2
          && bLeadRm.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID
          && bLeadRm.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "5002 received LeaveRaid + SetRaidInfo on leader timeout removal");
      Map<String, Object> leadLeaveFields = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_LEAVE_RAID, bLeadRm.get(0).body());
      check(Long.valueOf(5001L).equals(leadLeaveFields.get("OidPlayer"))
          && Long.valueOf(50020L).equals(leadLeaveFields.get("ChangeLeaderOidAccount")),
          "leader timeout LeaveRaid announces new leader 50020");
    } finally {
      RaidInstanceService.handlePacket(
          dao, 5002, sB, new Packet(RaidInstanceService.OP_LEAVE_RAID, new byte[0]), new LinkedHashMap<>());
      RaidInstanceService.onDisconnect(dao, 5001);
      RaidInstanceService.onDisconnect(dao, 5002);
      RaidInstanceService.onDisconnect(dao, 5003);
      chLead.finishAndReleaseAll();
      chB.finishAndReleaseAll();
      chC.finishAndReleaseAll();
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

  private static void testDelayedLeaveLogoutTicksContract(P12WaveStateDao dao) {
    EmbeddedChannel chLead = new EmbeddedChannel();
    EmbeddedChannel chMate = new EmbeddedChannel();
    Session sLead = boundSession("dl-7001", chLead, 7001, 70010L, "Dl7001");
    Session sMate = boundSession("dl-7002", chMate, 7002, 70020L, "Dl7002");
    try {
      String wk = RaidInstanceService.weekKey(Instant.now());
      int raid = RaidInstanceService.createRaid(dao, 7001, 70010L, "Dl7001", "DelayTicksRaid", "DL_R", 2);
      RaidInstanceService.handlePacket(
          dao, 7001, sLead, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      RaidInstanceService.handlePacket(
          dao, 7002, sMate, new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      check(RaidInstanceService.joinRaid(dao, raid, 7002, 70020L, "Dl7002", 2, wk), "7002 joined");
      check(RaidInstanceService.startRaid(dao, raid, 7001, wk), "delay ticks raid started");
      drainFrames(chLead, null);
      drainFrames(chMate, null);

      // 1) Delayed leave (OP_LEAVE_RAID with IsDelay=true) -> direct reply and broadcast LogoutTime match valid .NET Ticks
      Map<String, Object> ov = new LinkedHashMap<>();
      byte[] delayBody = new PacketWriter().u32(raid).u8(1).toByteArray();
      RaidInstanceService.handlePacket(
          dao, 7002, sMate, new Packet(RaidInstanceService.OP_LEAVE_RAID, delayBody), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")) && Boolean.TRUE.equals(ov.get("IsDelay")),
          "delayed leave succeeded");
      long replyLogoutTicks = ((Number) ov.get("LogoutTime")).longValue();
      check(isValidDotNetTicks(replyLogoutTicks),
          "delayed leave direct reply LogoutTime is valid .NET Ticks: " + replyLogoutTicks);
      List<Packet> leadPkts = drainFrames(chLead, null);
      check(leadPkts.size() == 2
          && leadPkts.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID
          && leadPkts.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
          "leader received LeaveRaid + SetRaidInfo on delayed leave");
      Map<String, Object> bcastLeave = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_LEAVE_RAID, leadPkts.get(0).body());
      long bcastLogoutTicks = ((Number) bcastLeave.get("LogoutTime")).longValue();
      check(Boolean.TRUE.equals(bcastLeave.get("IsDelay"))
          && isValidDotNetTicks(bcastLogoutTicks)
          && bcastLogoutTicks == replyLogoutTicks,
          "delayed leave broadcast LogoutTime equals direct reply without 64-bit overflow");

      // 2) Rejoin then non-delayed leave -> LogoutTime == 0L
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 7002, sMate,
          new Packet(RaidInstanceService.OP_AUTO_JOIN_DELAY, new PacketWriter().u32(raid).toByteArray()),
          ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "7002 rejoined before voluntary leave");
      drainFrames(chLead, null);
      ov.clear();
      byte[] normalLeaveBody = new PacketWriter().u32(raid).u8(0).toByteArray();
      RaidInstanceService.handlePacket(
          dao, 7002, sMate, new Packet(RaidInstanceService.OP_LEAVE_RAID, normalLeaveBody), ov);
      check(Integer.valueOf(0).equals(ov.get("Result"))
          && Boolean.FALSE.equals(ov.get("IsDelay"))
          && Long.valueOf(0L).equals(ov.get("LogoutTime")),
          "non-delayed leave direct reply has LogoutTime=0");
      List<Packet> normalPkts = drainFrames(chLead, null);
      check(normalPkts.size() == 2
          && normalPkts.get(0).opcode() == RaidInstanceService.S2C_LEAVE_RAID,
          "leader received LeaveRaid on non-delayed leave");
      Map<String, Object> normalLeave = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_LEAVE_RAID, normalPkts.get(0).body());
      check(Boolean.FALSE.equals(normalLeave.get("IsDelay"))
          && Long.valueOf(0L).equals(normalLeave.get("LogoutTime")),
          "non-delayed leave broadcast has LogoutTime=0");
    } finally {
      RaidInstanceService.onDisconnect(dao, 7001);
      RaidInstanceService.onDisconnect(dao, 7002);
      chLead.finishAndReleaseAll();
      chMate.finishAndReleaseAll();
    }
  }

  private static void testManagementRoutesBroadcasts(P12WaveStateDao dao) {
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    EmbeddedChannel ch3 = new EmbeddedChannel();
    EmbeddedChannel ch4 = new EmbeddedChannel();
    Session s1 = boundSession("m-6001", ch1, 6001, 60010L, "M6001");
    Session s2 = boundSession("m-6002", ch2, 6002, 60020L, "M6002");
    Session s3 = boundSession("m-6003", ch3, 6003, 60030L, "M6003");
    Session s4 = boundSession("m-6004", ch4, 6004, 60040L, "M6004");
    try {
      Map<String, Object> ov = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(
          dao, 6001, s1, new Packet(RaidInstanceService.OP_CREATE_RAID, new byte[0]), ov);
      int raid = ((Number) ov.get("Serial")).intValue();
      check(raid > 0, "mgmt broadcast raid created");

      for (Object[] pair : new Object[][] {{6002, s2}, {6003, s3}, {6004, s4}}) {
        RaidInstanceService.handlePacket(
            dao, (int) pair[0], (Session) pair[1],
            new Packet(RaidInstanceService.OP_REQ_RAID_LIST, new byte[0]), new LinkedHashMap<>());
      }
      String wk = RaidInstanceService.weekKey(Instant.now());
      check(RaidInstanceService.joinRaid(dao, raid, 6002, 60020L, "M6002", 2, wk), "6002 joined");
      check(RaidInstanceService.joinRaid(dao, raid, 6003, 60030L, "M6003", 3, wk), "6003 joined");
      drainFrames(ch1, null);
      drainFrames(ch2, null);
      drainFrames(ch3, null);

      // 1) RequestJoinRaid (39482) -> online leader 6001 receives applicant notification
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 6004, s4,
          new Packet(RaidInstanceService.OP_REQ_JOIN_RAID, new PacketWriter().u32(raid).u32(4).toByteArray()),
          ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "6004 request join succeeded");
      List<Packet> leadReq = drainFrames(ch1, null);
      check(leadReq.size() == 1 && leadReq.get(0).opcode() == RaidInstanceService.S2C_REQUEST_JOIN_RAID,
          "leader received S2C RequestJoinRaid (39482)");
      Map<String, Object> reqBody = P12BinaryWireCodec.decodeS2c(
          RaidInstanceService.S2C_REQUEST_JOIN_RAID, leadReq.get(0).body());
      check(Long.valueOf(raid).equals(reqBody.get("RaidSerial"))
          && Long.valueOf(6004L).equals(reqBody.get("OidPlayer"))
          && Long.valueOf(60040L).equals(reqBody.get("OidAccount"))
          && "M6004".equals(reqBody.get("PlayerId")),
          "RequestJoinRaid notification fields match applicant");
      check(drainFrames(ch2, null).isEmpty() && drainFrames(ch3, null).isEmpty(),
          "non-leader teammates do not receive RequestJoinRaid");

      // 2) EditRaid -> teammates receive SetRaidInfo with updated title & recruit flag
      ov.clear();
      byte[] editBody = new PacketWriter().bytes(RoleListBuilder.wstr("UpdatedTitle")).u8(0).toByteArray();
      RaidInstanceService.handlePacket(
          dao, 6001, s1, new Packet(RaidInstanceService.OP_EDIT_RAID, editBody), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")) && "UpdatedTitle".equals(ov.get("Title")),
          "EditRaid succeeded");
      for (EmbeddedChannel ch : List.of(ch2, ch3)) {
        List<Packet> editPkts = drainFrames(ch, null);
        check(editPkts.size() == 1 && editPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "teammate received SetRaidInfo on EditRaid");
        DecodedSetRaidInfo edited = decodeSetRaidInfo(editPkts.get(0).body());
        check("UpdatedTitle".equals(edited.title()) && !edited.isRecruit(),
            "EditRaid SetRaidInfo reflects updated title and isRecruit=false");
      }
      check(drainFrames(ch1, null).isEmpty(), "editing leader excluded from EditRaid broadcast");

      // 3) SetRaidParty -> teammates receive SetRaidParty (22158) + SetRaidInfo (1074)
      ov.clear();
      byte[] partyBody = new PacketWriter().u64(6002L).u32(2).toByteArray();
      RaidInstanceService.handlePacket(
          dao, 6001, s1, new Packet(RaidInstanceService.OP_SET_RAID_PARTY, partyBody), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")) && Long.valueOf(2L).equals(ov.get("NewPartyType")),
          "SetRaidParty succeeded");
      for (EmbeddedChannel ch : List.of(ch2, ch3)) {
        List<Packet> partyPkts = drainFrames(ch, null);
        check(partyPkts.size() == 2
            && partyPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_PARTY
            && partyPkts.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "teammate received SetRaidParty + SetRaidInfo");
        Map<String, Object> partyFields = P12BinaryWireCodec.decodeS2c(
            RaidInstanceService.S2C_SET_RAID_PARTY, partyPkts.get(0).body());
        check(Long.valueOf(0L).equals(partyFields.get("Result"))
            && Long.valueOf(2L).equals(partyFields.get("NewPartyType"))
            && Long.valueOf(6002L).equals(partyFields.get("OidPlayer")),
            "SetRaidParty (22158) payload matches target and party index");
        decodeSetRaidInfo(partyPkts.get(1).body());
      }
      check(drainFrames(ch1, null).isEmpty(), "leader excluded from SetRaidParty broadcast");

      // 4) UpdateRaidMemberInfo: read-only query (empty body) -> ZERO broadcast; valid 16-byte update -> SetRaidInfo
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 6002, s2, new Packet(RaidInstanceService.OP_UPDATE_MEMBER_INFO, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "no-op UpdateRaidMemberInfo succeeded");
      check(drainFrames(ch1, null).isEmpty() && drainFrames(ch2, null).isEmpty()
          && drainFrames(ch3, null).isEmpty(),
          "no-op UpdateRaidMemberInfo emits zero broadcasts");

      ov.clear();
      byte[] updateBody = new PacketWriter().u32(70).u64(123456L).u32(9999).toByteArray();
      RaidInstanceService.handlePacket(
          dao, 6002, s2, new Packet(RaidInstanceService.OP_UPDATE_MEMBER_INFO, updateBody), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "valid UpdateRaidMemberInfo succeeded");
      for (EmbeddedChannel ch : List.of(ch1, ch3)) {
        List<Packet> updPkts = drainFrames(ch, null);
        check(updPkts.size() == 1 && updPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "teammate received SetRaidInfo on UpdateRaidMemberInfo");
        decodeSetRaidInfo(updPkts.get(0).body());
      }
      check(drainFrames(ch2, null).isEmpty(), "actor excluded from UpdateRaidMemberInfo broadcast");

      // 5) ChangeLeader -> teammates receive ChangeLeader (61217) + SetRaidInfo (1074)
      ov.clear();
      byte[] leaderBody = new PacketWriter().u64(6002L).toByteArray();
      RaidInstanceService.handlePacket(
          dao, 6001, s1, new Packet(RaidInstanceService.OP_CHANGE_LEADER, leaderBody), ov);
      check(Integer.valueOf(0).equals(ov.get("Result"))
          && Long.valueOf(60020L).equals(ov.get("ChangeLeaderOidAccount")),
          "ChangeLeader succeeded");
      for (EmbeddedChannel ch : List.of(ch2, ch3)) {
        List<Packet> clPkts = drainFrames(ch, null);
        check(clPkts.size() == 2
            && clPkts.get(0).opcode() == RaidInstanceService.S2C_CHANGE_LEADER
            && clPkts.get(1).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "teammate received ChangeLeader + SetRaidInfo");
        Map<String, Object> clFields = P12BinaryWireCodec.decodeS2c(
            RaidInstanceService.S2C_CHANGE_LEADER, clPkts.get(0).body());
        check(Long.valueOf(0L).equals(clFields.get("Result"))
            && Long.valueOf(raid).equals(clFields.get("RaidSerial"))
            && Long.valueOf(60020L).equals(clFields.get("ChangeLeaderOidAccount")),
            "ChangeLeader (61217) payload matches new leader account");
        DecodedSetRaidInfo clInfo = decodeSetRaidInfo(clPkts.get(1).body());
        check(clInfo.leaderAccountId() == 60020L, "SetRaidInfo reflects new leader 60020");
      }
      check(drainFrames(ch1, null).isEmpty(), "previous leader excluded from ChangeLeader broadcast");

      // 6) EditRaid FAILED retry path (empty body) -> teammates receive SetRaidInfo with RaidState=0
      check(RaidInstanceService.startRaid(dao, raid, 6002, wk), "mgmt raid started by new leader 6002");
      check(RaidInstanceService.failRaid(dao, raid, 6002), "mgmt raid failed");
      drainFrames(ch1, null);
      drainFrames(ch2, null);
      drainFrames(ch3, null);
      ov.clear();
      RaidInstanceService.handlePacket(
          dao, 6002, s2, new Packet(RaidInstanceService.OP_EDIT_RAID, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")), "EditRaid FAILED retry succeeded");
      for (EmbeddedChannel ch : List.of(ch1, ch3)) {
        List<Packet> retryEditPkts = drainFrames(ch, null);
        check(retryEditPkts.size() == 1
            && retryEditPkts.get(0).opcode() == RaidInstanceService.S2C_SET_RAID_INFO,
            "teammate received SetRaidInfo on EditRaid FAILED retry");
        DecodedSetRaidInfo retryEditInfo = decodeSetRaidInfo(retryEditPkts.get(0).body());
        check(retryEditInfo.raidState() == 0, "EditRaid FAILED retry restores RECRUITING state (0)");
      }
    } finally {
      RaidInstanceService.onDisconnect(dao, 6001);
      RaidInstanceService.onDisconnect(dao, 6002);
      RaidInstanceService.onDisconnect(dao, 6003);
      RaidInstanceService.onDisconnect(dao, 6004);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      ch3.finishAndReleaseAll();
      ch4.finishAndReleaseAll();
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

  private record DecodedSetRaidInfo(
      int serial, long leaderAccountId, int memberCount, String title, int raidState,
      boolean isRecruit, long stepNumber, long clearLimitTimeTicks, int stageCount) {}

  private record DecodedStartRaid(
      int result, int failPlayerCount, long clearLimitTimeTicks, int stageCount) {}

  private record DecodedStageUpdate(List<int[]> stages, long startTimeTicks) {}

  private static boolean isValidDotNetTicks(long ticks) {
    return ticks > 621_355_968_000_000_000L && ticks < 700_000_000_000_000_000L;
  }

  private static DecodedStartRaid decodeStartRaid(byte[] body) {
    PacketReader r = new PacketReader(body);
    int result = (int) r.u32();
    check(r.u16() == 64249 && r.u16() == 14652, "FailPlayerIds array header mismatch");
    int failCount = (int) r.u32();
    for (int i = 0; i < failCount; i++) {
      r.u64();
    }
    check(r.u16() == 45820 && r.u16() == 30425, "StartRaid ClearLimitTime date_time header mismatch");
    long clearLimitTicks = r.u64();
    check(r.u16() == 30898 && r.u16() == 52878, "RaidStageInfos map header mismatch");
    int stageCount = (int) r.u32();
    for (int i = 0; i < stageCount; i++) {
      r.u32(); // key: stage
      r.u16(); // val tag
      check(r.u16() == RaidInstanceService.RaidWire.STAGE_INFO_VAL_TYPE16,
          "StartRaid StageInfo val type16 mismatch");
      r.u32(); // state
      r.u32(); // progress
    }
    check(r.remaining() == 0, "unread bytes in StartRaid: " + r.remaining());
    return new DecodedStartRaid(result, failCount, clearLimitTicks, stageCount);
  }

  private static DecodedSetRaidInfo decodeSetRaidInfo(byte[] body) {
    PacketReader r = new PacketReader(body);
    check(r.u16() == 23418 && r.u16() == 801, "RaidInfo struct_hdr mismatch");
    int serial = (int) r.u32();
    long leaderAcc = r.u64();
    check(r.u16() == 27739 && r.u16() == 14652, "Members array header mismatch");
    int memberCount = (int) r.u32();
    for (int i = 0; i < memberCount; i++) {
      r.u16(); // item tag
      check(r.u16() == RaidInstanceService.RaidWire.MEMBER_ELEM_TYPE16, "Member elem type16 mismatch");
      r.u64(); // OidAccount
      r.u64(); // OidPlayer
      readWideStr(r); // PlayerId
      r.u32(); // MemberState
      check(r.u16() == 9145 && r.u16() == 30425, "Member LogoutTime date_time header mismatch");
      r.u64(); // LogoutTime ticks
      r.u32(); // ClassType
      r.u32(); // Level
      r.u64(); // VillageDps
      r.u8(); // IsJoinWaitingVillage
      r.u8(); // IsOvercome
      r.u32(); // PartyType
      r.u32(); // OverPower
      r.u8(); // IsPayment
    }
    String title = readWideStr(r); // Title
    int raidState = (int) r.u32();
    readWideStr(r); // RegionId
    readWideStr(r); // WaitingVillageId
    boolean isRecruit = r.u8() != 0; // IsRecruit
    long stepNumber = r.u32();
    check(r.u16() == 45820 && r.u16() == 30425, "ClearLimitTime date_time header mismatch");
    long clearLimitTicks = r.u64();
    check(r.u16() == 2695 && r.u16() == 52878, "StageInfos map header mismatch");
    int stageCount = (int) r.u32();
    for (int i = 0; i < stageCount; i++) {
      r.u32(); // key: stage
      r.u16(); // val tag
      check(r.u16() == RaidInstanceService.RaidWire.STAGE_INFO_VAL_TYPE16, "StageInfo val type16 mismatch");
      r.u32(); // state
      r.u32(); // progress
    }
    r.u32(); // ProgressPoint
    check(r.remaining() == 0, "unread bytes in SetRaidInfo: " + r.remaining());
    return new DecodedSetRaidInfo(
        serial, leaderAcc, memberCount, title, raidState, isRecruit, stepNumber, clearLimitTicks, stageCount);
  }

  private static DecodedStageUpdate decodeUpdateAllRaidStageState(byte[] body) {
    PacketReader r = new PacketReader(body);
    check(r.u16() == 9021 && r.u16() == 14652, "ChangeStateStageList array header mismatch");
    int count = (int) r.u32();
    List<int[]> stages = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      r.u16(); // item tag
      check(r.u16() == RaidInstanceService.RaidWire.STAGE_STATE_ELEM_TYPE16, "StageState elem type16 mismatch");
      stages.add(new int[] {(int) r.u32(), (int) r.u32(), (int) r.u32(), (int) r.u32()});
    }
    check(r.u16() == 22719 && r.u16() == 30425, "StageStateStartTime date_time header mismatch");
    long startTicks = r.u64();
    check(r.remaining() == 0, "unread bytes in UpdateAllRaidStageState: " + r.remaining());
    return new DecodedStageUpdate(stages, startTicks);
  }

  private static String readWideStr(PacketReader r) {
    int codeUnits = r.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= r.remaining(), "invalid wstring length: " + codeUnits);
    byte[] raw = r.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
