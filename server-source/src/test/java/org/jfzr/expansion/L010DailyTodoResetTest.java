// 【模块职责】确定性回归验证 L010ExpansionRouter 统一路由 0x4719 扣费重抽、0xD3DA 双向通道过滤与同号方向隔离。
// 【上游入口与下游输出】在隔离临时 SQLite 与合成 DailyTodo XML 上驱动 L010ExpansionRouter -> L010DailyTodoResetService。
// 【线程模型与不变量】固定注入 UTC 时钟单线程顺序执行；S2C DpsStageInfosChange (0x4719) 与 C2S 路由器零串台。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java org.jfzr.expansion.L010DailyTodoResetTest。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l010.L010DailyTodoResetHandler;
import org.jfzr.expansion.l010.L010DailyTodoWireCodec;
import org.jfzr.expansion.l010.L010ExpansionRouter;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.RequestGroup;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L010DailyTodoResetTest {
  private static final int OP_DPS_STAGE_INFOS_CHANGE = 0x4719;
  private static final Instant DAY1_BEFORE_CUT = Instant.parse("2026-12-24T21:59:59Z");
  private static final Instant DAY2_AT_CUT = Instant.parse("2026-12-24T22:00:00Z");

  private L010DailyTodoResetTest() {}

  public static void main(String[] args) throws Exception {
    verifyMetadataAndDirectionGuards();
    Path home = Files.createTempDirectory("l010-daily-reset-");
    try {
      Path resourceDir = home.resolve("resources");
      writeDailyTodoFixture(resourceDir, 1, 100);
      Path dbPath = home.resolve("fixture.db");
      ServerConfig config = buildConfig(dbPath, resourceDir, true);
      Database database = new Database(config.databasePath(), config.soloBalance());
      GameContext context = null;
      try {
        seedSchema(database);
        context = constructContext(config, database);
        verifyUnselectedAndDisabledGuards(context, resourceDir, home);
        verifyValidResetAndBusinessDayBoundary(context, resourceDir, home);
        verifyMalformedPayloadRejection(context);
        verifyBidirectional0xD3DALaneViaRouter(context, resourceDir);
        verifySameOpcodeS2cAndC2sIsolation(context);
      } finally {
        closeContext(context, database);
      }
      System.out.println(
          "PASS L010DailyTodoResetTest: unified 0x4719/0xD3DA router, paid reset, 06:00 CST, S2C/C2S isolation");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyMetadataAndDirectionGuards() {
    expect(L010ExpansionRouter.OP_REQUEST_RESET_DAILY_TODO == 0x4719, "C2S reset opcode must be 0x4719");
    expect(L010ExpansionRouter.OP_REQUEST_DAILY_TODO_COMPLETE == 0xD3DA, "C2S claim opcode must be 0xD3DA");
    int[] codes = L010ExpansionRouter.p4Opcodes();
    expect(
        codes.length == 2 && codes[0] == 0x4719 && codes[1] == 0xD3DA,
        "p4Opcodes must contain {0x4719, 0xD3DA}");
    codes[0] = 0;
    expect(L010ExpansionRouter.p4Opcodes()[0] == 0x4719, "p4Opcodes must return defensive copy");
    expect(L010ExpansionRouter.supports(0x4719), "supports(0x4719) must be true");
    expect(L010ExpansionRouter.supports(0xD3DA), "supports(0xD3DA) must be true");
    expect(!L010ExpansionRouter.supports(0xFF4C), "supports(0xFF4C) must be false");
    expect(!L010ExpansionRouter.supports(0x27E2), "supports(0x27E2) must be false");
    expect(!NativeScalarCodec.supports(0x4719), "0x4719 must not be registered in S2C scalar codec");
    expect(
        L010DailyTodoResetHandler.businessDay(DAY1_BEFORE_CUT).equals(LocalDate.of(2026, 12, 24)),
        "05:59:59 CST belongs to previous business day");
    expect(
        L010DailyTodoResetHandler.businessDay(DAY2_AT_CUT).equals(LocalDate.of(2026, 12, 25)),
        "06:00:00 CST starts new business day");
  }

  private static void verifyUnselectedAndDisabledGuards(
      GameContext context, Path resourceDir, Path home) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session unselected = new Session(context.sessions().nextId(), channel, Stage.GAME);
      Packet validEmpty = nativePacket(0x4719, new byte[0], 1);
      expect(L010ExpansionRouter.tryHandle(context, unselected, validEmpty), "unselected 0x4719 returns true");
      expect(drainPackets(channel).isEmpty(), "unselected character emits no packets");
      Packet claimPkt = buildClaimPacket(2, List.of("Daily_Stage_A"));
      expect(L010ExpansionRouter.tryHandle(context, unselected, claimPkt), "unselected 0xD3DA returns true");
      expect(drainPackets(channel).isEmpty(), "unselected 0xD3DA emits no packets");
      Packet otherOp = nativePacket(0xFF4C, new byte[0], 1);
      expect(!L010ExpansionRouter.tryHandle(context, unselected, otherOp), "non-L010 opcode returns false");
    } finally {
      channel.finishAndReleaseAll();
    }
    verifySoloDisabled(resourceDir, home);
  }

  private static void verifySoloDisabled(Path resourceDir, Path home) throws Exception {
    ServerConfig disabledCfg = buildConfig(home.resolve("disabled.db"), resourceDir, false);
    Database disabledDb = new Database(disabledCfg.databasePath(), disabledCfg.soloBalance());
    GameContext disabledCtx = null;
    var channel = new EmbeddedChannel();
    try {
      seedSchema(disabledDb);
      disabledCtx = constructContext(disabledCfg, disabledDb);
      Session session = registerSession(disabledCtx, channel, "l010-disabled", "禁用角色", 500L);
      Packet validEmpty = nativePacket(0x4719, new byte[0], 1);
      expect(!L010ExpansionRouter.tryHandle(disabledCtx, session, validEmpty), "solo disabled 0x4719 returns false");
      Packet claimPkt = buildClaimPacket(2, List.of("Daily_Stage_A"));
      expect(!L010ExpansionRouter.tryHandle(disabledCtx, session, claimPkt), "solo disabled 0xD3DA returns false");
    } finally {
      channel.finishAndReleaseAll();
      closeContext(disabledCtx, disabledDb);
    }
  }

  private static void verifyValidResetAndBusinessDayBoundary(
      GameContext context, Path resourceDir, Path home) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = registerSession(context, channel, "l010-valid", "重置角色", 250L);
      long owner = session.characterId();
      Clock day1Clock = Clock.fixed(DAY1_BEFORE_CUT, ZoneOffset.UTC);
      Clock day2Clock = Clock.fixed(DAY2_AT_CUT, ZoneOffset.UTC);
      var rules = DailyMissionRules.load(resourceDir);
      var day1Svc = new DailyMissionService(context.database(), rules, day1Clock);
      expect(day1Svc.accept(owner, "Daily_Stage_A"), "seed unclaimed Daily_Stage_A");
      expect(day1Svc.accept(owner, "Daily_Stage_B"), "seed unclaimed Daily_Stage_B");
      drainPackets(channel);

      // 1) First 0x4719 on Day 1: deducts 100 gold, deterministically redraws unclaimed pool, pushes 0x8671 -> 0x0069 -> 0x0E58
      Packet req1 = nativePacket(0x4719, new byte[0], 1);
      expect(L010ExpansionRouter.tryHandle(context, session, req1, day1Clock), "first 0x4719 handled");
      assertResetSuccessResponse(drainPackets(channel), 1, "重置角色");
      expect(countResetReceipts(context.database(), owner, "2026-12-24") == 1, "day1 receipt persisted");
      expect(readGold(context.database(), owner) == 150L, "day1 gold deducted 250 -> 150");
      Set<String> redrawnDay1 = unclaimedMissions(context.database(), owner, "2026-12-24");
      expect(
          redrawnDay1.size() == 2 && !redrawnDay1.equals(Set.of("Daily_Stage_A", "Daily_Stage_B")),
          "day1 pool deterministically redrawn: " + redrawnDay1);

      // 2) Second 0x4719 on Day 1: limit reached -> 0x8671(1) + 0x0069(1), no 0x0E58, zero mutation
      Packet req2 = nativePacket(0x4719, new byte[0], 2);
      expect(L010ExpansionRouter.tryHandle(context, session, req2, day1Clock), "second 0x4719 handled");
      assertResetRejectedResponse(drainPackets(channel), 1);
      expect(readGold(context.database(), owner) == 150L, "gold untouched when limit reached");
      expect(unclaimedMissions(context.database(), owner, "2026-12-24").equals(redrawnDay1), "pool untouched on limit");

      // 3) Day 2 (06:00 CST) with reset ticket: ticket priority consumes ticket, leaves gold intact
      try (Connection conn = context.database().open()) {
        RewardInventory.give(conn, owner, "Daily_Reset_Ticket", 1);
      }
      Packet reqDay2 = nativePacket(0x4719, new byte[0], 3);
      expect(L010ExpansionRouter.tryHandle(context, session, reqDay2, day2Clock), "day2 0x4719 handled");
      assertResetSuccessResponse(drainPackets(channel), 1, "重置角色");
      expect(countResetReceipts(context.database(), owner, "2026-12-25") == 1, "day2 receipt persisted");
      expect(readGold(context.database(), owner) == 150L, "ticket reset does not deduct gold");
      expect(itemCount(context.database(), owner, "Daily_Reset_Ticket") == 0L, "reset ticket consumed");

      // 4) Insufficient funds rejected atomically with zero asset/pool mutation
      Session poorSession = registerSession(context, channel, "l010-poor", "余额不足角色", 50L);
      long poorOwner = poorSession.characterId();
      expect(day1Svc.accept(poorOwner, "Daily_Stage_A"), "seed poor unclaimed A");
      expect(day1Svc.accept(poorOwner, "Daily_Stage_B"), "seed poor unclaimed B");
      drainPackets(channel);
      Packet poorReq = nativePacket(0x4719, new byte[0], 4);
      expect(L010ExpansionRouter.tryHandle(context, poorSession, poorReq, day1Clock), "poor 0x4719 handled");
      assertResetRejectedResponse(drainPackets(channel), 0);
      expect(readGold(context.database(), poorOwner) == 50L, "poor gold untouched");
      expect(
          unclaimedMissions(context.database(), poorOwner, "2026-12-24")
              .equals(Set.of("Daily_Stage_A", "Daily_Stage_B")),
          "poor pool untouched");
      expect(countResetReceipts(context.database(), poorOwner, "2026-12-24") == 0, "no receipt on poor reject");
    } finally {
      channel.finishAndReleaseAll();
    }
    verifyUnconfiguredResetFailClosed(home);
  }

  private static void verifyUnconfiguredResetFailClosed(Path home) throws Exception {
    Path uncfgRes = home.resolve("resources-unconfigured");
    writeDailyTodoFixture(uncfgRes, 0, 0);
    ServerConfig cfg = buildConfig(home.resolve("unconfigured.db"), uncfgRes, true);
    Database db = new Database(cfg.databasePath(), cfg.soloBalance());
    GameContext ctx = null;
    var channel = new EmbeddedChannel();
    try {
      seedSchema(db);
      ctx = constructContext(cfg, db);
      Session session = registerSession(ctx, channel, "l010-uncfg", "未配置角色", 500L);
      drainPackets(channel);
      Clock day1Clock = Clock.fixed(DAY1_BEFORE_CUT, ZoneOffset.UTC);
      Packet req = nativePacket(0x4719, new byte[0], 1);
      expect(L010ExpansionRouter.tryHandle(ctx, session, req, day1Clock), "unconfigured 0x4719 handled");
      assertResetRejectedResponse(drainPackets(channel), 0);
      expect(readGold(db, session.characterId()) == 500L, "unconfigured reset must not deduct gold");
      expect(countResetReceipts(db, session.characterId(), "2026-12-24") == 0, "no receipt when unconfigured");
    } finally {
      channel.finishAndReleaseAll();
      closeContext(ctx, db);
    }
  }

  private static void verifyMalformedPayloadRejection(GameContext context) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = registerSession(context, channel, "l010-malformed", "畸形包角色", 500L);
      long owner = session.characterId();
      Clock day1Clock = Clock.fixed(DAY1_BEFORE_CUT, ZoneOffset.UTC);
      drainPackets(channel);

      Packet oversized = nativePacket(0x4719, new byte[] {0x01, 0x02, 0x03, 0x04}, 5);
      expect(L010ExpansionRouter.tryHandle(context, session, oversized, day1Clock), "oversized consumed");
      assertFailureOnly(drainPackets(channel));

      Packet badChecksum = new Packet(0x4719, new byte[] {0x01, 0x00, 0x00});
      expect(L010ExpansionRouter.tryHandle(context, session, badChecksum, day1Clock), "bad crc consumed");
      assertFailureOnly(drainPackets(channel));

      Packet rawEmpty = new Packet(0x4719, new byte[0]);
      expect(L010ExpansionRouter.tryHandle(context, session, rawEmpty, day1Clock), "raw empty consumed");
      assertFailureOnly(drainPackets(channel));

      Packet invalidLane = buildClaimPacket(99, List.of("Daily_Stage_A"));
      expect(L010ExpansionRouter.tryHandle(context, session, invalidLane, day1Clock), "invalid 0xD3DA lane consumed");
      expect(drainPackets(channel).isEmpty(), "invalid 0xD3DA lane emits no packets");

      Packet badClaim = new Packet(0xD3DA, new byte[] {0x01, 0x02});
      expect(L010ExpansionRouter.tryHandle(context, session, badClaim, day1Clock), "malformed 0xD3DA consumed");
      expect(drainPackets(channel).isEmpty(), "malformed 0xD3DA emits no packets");

      expect(countResetReceipts(context.database(), owner, "2026-12-24") == 0, "no db mutation on bad pkt");
      expect(readGold(context.database(), owner) == 500L, "gold untouched on bad pkt");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyBidirectional0xD3DALaneViaRouter(
      GameContext context, Path resourceDir) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = registerSession(context, channel, "l010-lane", "通道校验角色", 100L);
      long owner = session.characterId();
      Clock day1Clock = Clock.fixed(DAY1_BEFORE_CUT, ZoneOffset.UTC);
      var rules = DailyMissionRules.load(resourceDir);
      var legacy = new DailyMissionService(context.database(), rules, day1Clock);
      expect(!legacy.acceptOnce(owner, List.of("Once_Level_1")).isEmpty(), "accept Once_Level_1");

      var svc = L010ExpansionRouter.serviceFor(context, day1Clock);
      expect(svc != null, "serviceFor must return valid L010DailyTodoResetService");
      expect(
          svc.recordProgressAndPush(
                  context, session, owner, "ev-lane-stage-a", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A")
              .recorded(),
          "stage A progress recorded");
      drainPackets(channel);

      // Lane 2 (GROUP/periodic) MUST reject Once_Level_1 and accept Daily_Stage_A
      Packet lane2Req = buildClaimPacket(2, List.of("Once_Level_1", "Daily_Stage_A"));
      expect(L010ExpansionRouter.tryHandle(context, session, lane2Req, day1Clock), "0xD3DA lane 2 handled");
      List<Packet> lane2Out = drainPackets(channel);
      expect(
          decodeCompleteIds(findPacket(lane2Out, 0x5584)).equals(List.of("Daily_Stage_A")),
          "lane 2 must grant only Daily_Stage_A and reject Once_Level_1");
      expect(findPacket(lane2Out, 0x0069) != null, "lane 2 must push 0x0069");
      expect(findPacket(lane2Out, 0x0E58) != null, "lane 2 must push 0x0E58");

      // Lane 1 (ONCE) MUST reject periodic/DailyBox and accept Once_Level_1
      Packet lane1Req = buildClaimPacket(1, List.of("Daily_Stage_B", "DailyBox_1", "Once_Level_1"));
      expect(L010ExpansionRouter.tryHandle(context, session, lane1Req, day1Clock), "0xD3DA lane 1 handled");
      List<Packet> lane1Out = drainPackets(channel);
      expect(
          decodeCompleteIds(findPacket(lane1Out, 0x5584)).equals(List.of("Once_Level_1")),
          "lane 1 must grant only Once_Level_1 and reject GROUP/DailyBox");
      expect(findPacket(lane1Out, 0x0069) != null, "lane 1 must push 0x0069");
      expect(findPacket(lane1Out, 0x0E58) != null, "lane 1 must push 0x0E58");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifySameOpcodeS2cAndC2sIsolation(GameContext context) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = registerSession(context, channel, "l010-iso", "方向隔离角色", 200L);
      long owner = session.characterId();
      drainPackets(channel);

      Packet s2cDps = buildS2cDpsStageInfosChange("Stage_Raid_01", 9876543210L);
      context.sendPacket(session, s2cDps);

      var compat = new RequestGroup.Compatibility();
      compat.bind("progression.daily", Scope.SOLO, (ctx, ses, pkt) -> true, 0xFF4C, 0x1537);
      compat.bind(
          "progression.daily",
          Scope.SOLO,
          L010ExpansionRouter::tryHandle,
          L010ExpansionRouter.p4Opcodes());

      Packet c2sReset = nativePacket(0x4719, new byte[0], 9);
      expect(compat.run(context, session, c2sReset), "compat router dispatches C2S 0x4719");

      List<Packet> outbound = drainPackets(channel);
      expect(outbound.size() == 4, "expected S2C 0x4719 + 0x8671 + 0x0069 + 0x0E58, got " + outbound.size());
      expect(outbound.get(0).opcode() == OP_DPS_STAGE_INFOS_CHANGE, "first outbound must be S2C 0x4719");
      assertDpsStageInfosChange(outbound.get(0), "Stage_Raid_01", 9876543210L);
      assertResetSuccessResponse(outbound.subList(1, 4), 1, "方向隔离角色");
      expect(readGold(context.database(), owner) == 100L, "compat 0x4719 deducted 100 gold");

      expect(compat.run(context, session, s2cDps), "S2C 0x4719 fed to C2S router rejected safely");
      assertFailureOnly(drainPackets(channel));
      String today = L010DailyTodoResetHandler.businessDay(Instant.now()).toString();
      expect(countResetReceipts(context.database(), owner, today) == 1, "S2C payload did not mutate DB");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Packet buildS2cDpsStageInfosChange(String stageId, long dpsPoint) {
    byte[] payload =
        new PacketWriter().bytes(RoleListBuilder.wstr(stageId)).u64(dpsPoint).toByteArray();
    return new Packet(OP_DPS_STAGE_INFOS_CHANGE, payload);
  }

  private static void assertDpsStageInfosChange(
      Packet packet, String expectedStage, long expectedDps) {
    var reader = new PacketReader(packet.body());
    int charCount = reader.u16();
    byte[] utf16 = reader.bytes(charCount * 2);
    String rawStage = new String(utf16, StandardCharsets.UTF_16LE);
    expect(rawStage.endsWith("\0"), "S2C 0x4719 wstring must be NUL-terminated");
    String decodedStage = rawStage.substring(0, rawStage.length() - 1);
    long decodedDps = reader.u64();
    expect(expectedStage.equals(decodedStage), "S2C 0x4719 StageId mismatch: " + decodedStage);
    expect(decodedDps == expectedDps, "S2C 0x4719 DpsPoint mismatch: " + decodedDps);
    expect(reader.remaining() == 0, "S2C 0x4719 must have no trailing bytes");
  }

  private static void assertResetSuccessResponse(
      List<Packet> packets, int expectedResetCount, String expectedPlayerName) {
    expect(packets.size() == 3, "expected 0x8671 + 0x0069 + 0x0E58, got " + packets.size());
    assertResetHeaderAndAchievement(packets.get(0), packets.get(1), 0, expectedResetCount);
    Packet changedPkt = packets.get(2);
    expect(changedPkt.opcode() == 0x0E58, "third reply must be 0x0E58");
    var decoded = L010DailyTodoWireCodec.decodeActiveDailyTodoChanged(changedPkt);
    expect(expectedPlayerName.equals(decoded.playerId()), "0x0E58 PlayerId mismatch: " + decoded.playerId());
    expect(!decoded.changeConditions().isEmpty(), "0x0E58 must contain redrawn active conditions");
  }

  private static void assertResetRejectedResponse(List<Packet> packets, int expectedResetCount) {
    expect(packets.size() == 2, "expected 0x8671 + 0x0069 on reject, got " + packets.size());
    assertResetHeaderAndAchievement(packets.get(0), packets.get(1), 1, expectedResetCount);
  }

  private static void assertResetHeaderAndAchievement(
      Packet resultPkt, Packet achPkt, int expectedResult, int expectedResetCount) {
    expect(resultPkt.opcode() == 0x8671, "first reply must be 0x8671");
    var resultReader = new PacketReader(resultPkt.body());
    expect(resultReader.u32() == expectedResult, "0x8671 resultCode mismatch");
    expect(resultReader.remaining() == 0, "0x8671 trailing bytes");

    expect(achPkt.opcode() == 0x0069, "second reply must be 0x0069");
    var achReader = new PacketReader(achPkt.body());
    achReader.u16();
    expect(achReader.u16() == 30598, "0x0069 type tag mismatch");
    achReader.u32();
    achReader.u32();
    achReader.u32();
    expect(achReader.u32() == expectedResetCount, "0x0069 userResetCount mismatch");
    achReader.u8();
    expect(achReader.remaining() == 0, "0x0069 trailing bytes");
  }

  private static void assertFailureOnly(List<Packet> packets) {
    expect(packets.size() == 1, "malformed 0x4719 must emit only 0x8671 failure");
    Packet resultPkt = packets.get(0);
    expect(resultPkt.opcode() == 0x8671, "failure reply must be 0x8671");
    var reader = new PacketReader(resultPkt.body());
    expect(reader.u32() == 1L, "failure reply must have resultCode=1");
    expect(reader.remaining() == 0, "failure reply trailing bytes");
  }

  private static Packet buildClaimPacket(int missionType, List<String> ids) {
    var writer = new PacketWriter().u32(missionType).fieldTag("CompleteIds").u16(14652).u32(ids.size());
    for (String id : ids) {
      writer.bytes(RoleListBuilder.wstr(id));
    }
    return nativePacket(0xD3DA, writer.toByteArray(), 11);
  }

  private static List<String> decodeCompleteIds(Packet pkt) {
    expect(pkt != null && pkt.opcode() == 0x5584, "0x5584 present");
    var reader = new PacketReader(pkt.body());
    reader.u16();
    reader.u16();
    int size = (int) reader.u32();
    var ids = new ArrayList<String>(size);
    for (int i = 0; i < size; i++) {
      ids.add(QuestCodec.readString(reader));
    }
    return ids;
  }

  private static Packet findPacket(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElse(null);
  }

  private static Packet nativePacket(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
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
    return new Packet(opcode, body);
  }

  private static int countResetReceipts(Database database, long owner, String period)
      throws Exception {
    String sql =
        "SELECT count(*) FROM p4_daily_mission"
            + " WHERE owner=? AND period=? AND claimed_at IS NOT NULL AND mission LIKE 'USER_RESET:%'";
    try (Connection conn = database.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, period);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Set<String> unclaimedMissions(Database database, long owner, String period)
      throws Exception {
    var set = new TreeSet<String>();
    String sql =
        "SELECT mission FROM p4_daily_mission WHERE owner=? AND period=? AND claimed_at IS NULL";
    try (Connection conn = database.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, period);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          set.add(rows.getString(1));
        }
      }
    }
    return set;
  }

  private static long readGold(Database database, long owner) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement stmt = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        expect(rows.next(), "character gold row exists");
        return rows.getLong(1);
      }
    }
  }

  private static long itemCount(Database database, long owner, String itemId) throws Exception {
    try (Connection conn = database.open()) {
      return RewardInventory.count(conn, owner, itemId);
    }
  }

  private static Session registerSession(
      GameContext context, EmbeddedChannel channel, String accountName, String charName, long gold)
      throws Exception {
    Session session = new Session(context.sessions().nextId(), channel, Stage.GAME);
    long accountId = context.accounts().findOrCreate(accountName, "").id();
    session.account(accountName);
    session.accountId(accountId);
    var role = context.characters().create(accountId, 0, charName, 1);
    expect(role != null, "failed to create test character " + charName);
    try (Connection conn = context.database().open();
        PreparedStatement stmt =
            conn.prepareStatement("UPDATE game_character SET level=70, gold=? WHERE id=?")) {
      stmt.setLong(1, gold);
      stmt.setLong(2, role.id());
      stmt.executeUpdate();
    }
    session.selectCharacter(role);
    context.sessions().add(session);
    return session;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resourceDir, boolean soloEnabled) {
    return new ServerConfig(
        "127.0.0.1",
        39038,
        39036,
        39035,
        dbPath.toString(),
        resourceDir.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "test",
        "COMFORTABLE",
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        new SoloBalance(soloEnabled, 0, 0, 0, 1, 150, 0));
  }

  private static GameContext constructContext(ServerConfig config, Database database)
      throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, database);
  }

  private static void closeContext(GameContext context, Database database) {
    if (context != null) {
      context.close();
    } else {
      database.close();
    }
  }

  private static void seedSchema(Database database) throws Exception {
    database.applySchema();
    try (Connection conn = database.open(); Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES('CONSUME',1,'SHARED')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
              + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,"
              + "ItemLevel INTEGER DEFAULT 1,EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
              + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value REAL DEFAULT 0)");
      sql.execute(
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability)"
              + " VALUES(1,'Daily_Reset_Ticket','CONSUME',99,0,'NORMAL',0),(2,'Reward_Potion','CONSUME',99,0,'NORMAL',0)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
              + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute(
          """
          CREATE TABLE IF NOT EXISTS p4_daily_mission(
            owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            mission TEXT NOT NULL, period TEXT NOT NULL, accepted_at INTEGER NOT NULL,
            claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0 CHECK(points>=0),
            PRIMARY KEY(owner, mission, period))
          """);
      sql.execute(
          """
          CREATE TABLE IF NOT EXISTS p4_daily_counter(
            owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL,
            target TEXT NOT NULL, count INTEGER NOT NULL CHECK(count>=1),
            PRIMARY KEY(owner, mission, period, target),
            FOREIGN KEY(owner, mission, period)
              REFERENCES p4_daily_mission(owner, mission, period) ON DELETE CASCADE)
          """);
      sql.execute(
          """
          CREATE TABLE IF NOT EXISTS p4_daily_evidence(
            owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            event_id TEXT NOT NULL, PRIMARY KEY(owner, event_id))
          """);
    }
  }

  private static void writeDailyTodoFixture(Path resourceDir, int maxResetCount, int goldCost)
      throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path dir = dbDir.resolve("DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "tr \"l010_test\" = \"测试词条\"\n");
    Files.writeString(
        dir.resolve("DailyTodoInfo.xml"),
        """
        <allm><DailyTodoInfo>
          <item><Id value="Once_Level_1"/><MissionType value="ONCE"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><Level value="(1,150)"/></CompleteCondition>
            <CompleteReward><Gold value="20"/></CompleteReward>
          </item>
          <item><Id value="Daily_Stage_A"/><MissionType value="GROUP"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_A"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
          <item><Id value="Daily_Stage_B"/><MissionType value="GROUP"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_B"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="1"/></CompleteReward>
          </item>
          <item><Id value="Daily_Stage_C"/><MissionType value="GROUP"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_C"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="1"/></CompleteReward>
          </item>
          <item><Id value="Daily_Stage_D"/><MissionType value="GROUP"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_D"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="1"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    String feeXml =
        goldCost > 0
            ? "<UserResetGold value=\""
                + goldCost
                + "\"/><UserResetItemId value=\"Daily_Reset_Ticket\"/><UserResetItemCount value=\"1\"/><DailyActiveSlotCount value=\"2\"/>"
            : "";
    Files.writeString(
        dir.resolve("DailyTodoSupportInfo.xml"),
        "<allm><DailyTodoSupportInfo><MaxUserResetCount value=\""
            + maxResetCount
            + "\"/>"
            + feeXml
            + "<DailyRewards><item><Id value=\"DailyBox_1\"/><RequiredPoint value=\"2\"/>"
            + "<CompleteReward><Gold value=\"25\"/><ItemsToGive><item><key value=\"Reward_Potion\"/><value value=\"1\"/></item></ItemsToGive></CompleteReward>"
            + "</item></DailyRewards></DailyTodoSupportInfo></allm>");
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    var packets = new ArrayList<Packet>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        appendFrames(bytes, packets);
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static void appendFrames(byte[] bytes, List<Packet> packets) {
    for (int offset = 0; offset + 6 <= bytes.length; ) {
      int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
      if (length < 6 || length > bytes.length - offset) {
        break;
      }
      int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
      byte[] body = Arrays.copyOfRange(bytes, offset + 6, offset + length);
      packets.add(new Packet(opcode, body));
      offset += length;
    }
  }

  private static void expect(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void removeDir(Path home) throws Exception {
    if (!Files.exists(home)) {
      return;
    }
    try (var paths = Files.walk(home)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
