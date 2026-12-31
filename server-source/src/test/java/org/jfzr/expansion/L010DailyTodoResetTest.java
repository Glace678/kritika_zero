// 【模块职责】确定性回归验证 L010 的 0x4719 路由闭环、空载荷校验与 C2S/S2C 同号方向隔离。
// 【上游入口与下游输出】在隔离临时 SQLite 与合成 DailyTodo XML 上驱动 L010ExpansionRouter 与 L010DailyTodoResetHandler。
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.expansion.l010.L010DailyTodoResetHandler;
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
    verifyP12FacadeGuards();
    Path home = Files.createTempDirectory("l010-daily-reset-");
    try {
      Path resourceDir = home.resolve("resources");
      writeDailyTodoFixture(resourceDir);
      Path dbPath = home.resolve("fixture.db");
      ServerConfig config = buildConfig(dbPath, resourceDir, true);
      Database database = new Database(config.databasePath(), config.soloBalance());
      GameContext context = null;
      try {
        seedSchema(database);
        context = constructContext(config, database);
        verifyUnselectedAndDisabledGuards(context, resourceDir, home);
        verifyValidResetAndBusinessDayBoundary(context, resourceDir);
        verifyMalformedPayloadRejection(context);
        verifySameOpcodeS2cAndC2sIsolation(context);
      } finally {
        closeContext(context, database);
      }
      System.out.println(
          "PASS L010DailyTodoResetTest: 0x4719 valid reset, malformed guard, 06:00 CST, S2C/C2S isolation");
    } finally {
      removeDir(home);
    }
  }

  private static void verifyMetadataAndDirectionGuards() {
    expect(L010ExpansionRouter.OP_REQUEST_RESET_DAILY_TODO == 0x4719, "C2S opcode must be 0x4719");
    int[] codes = L010ExpansionRouter.p4Opcodes();
    expect(codes.length == 1 && codes[0] == 0x4719, "p4Opcodes must contain only 0x4719");
    codes[0] = 0;
    expect(L010ExpansionRouter.p4Opcodes()[0] == 0x4719, "p4Opcodes must return defensive copy");
    expect(!NativeScalarCodec.supports(0x4719), "0x4719 must not be registered in S2C scalar codec");
    expect(
        L010DailyTodoResetHandler.businessDay(DAY1_BEFORE_CUT).equals(LocalDate.of(2026, 12, 24)),
        "05:59:59 CST belongs to previous business day");
    expect(
        L010DailyTodoResetHandler.businessDay(DAY2_AT_CUT).equals(LocalDate.of(2026, 12, 25)),
        "06:00:00 CST starts new business day");
  }

  private static void verifyP12FacadeGuards() {
    Map<String, Object> nonP12Overrides = new LinkedHashMap<>();
    expect(
        !L010ExpansionRouter.tryHandleP12(
            null, (Session) null, 0x4719, nativePacket(0x4719, new byte[0], 1), nonP12Overrides),
        "tryHandleP12 must ignore C2S 0x4719");
    expect(nonP12Overrides.isEmpty(), "ignored 0x4719 must not mutate P12 overrides");

    Map<String, Object> nullSessionOverrides = new LinkedHashMap<>();
    expect(
        L010ExpansionRouter.tryHandleP12(
            null, (Session) null, 0x486D, new Packet(0x486D, new byte[0]), nullSessionOverrides),
        "tryHandleP12 must fail-closed on null session");
    expect(
        Integer.valueOf(1).equals(nullSessionOverrides.get("Result")),
        "null session P12 facade call must reject with Result=1");

    var channel = new EmbeddedChannel();
    try {
      Session unselected = new Session("l010-p12-unselected", channel, Stage.GAME);
      Map<String, Object> unselectedOverrides = new LinkedHashMap<>();
      expect(
          L010ExpansionRouter.tryHandleP12(
              null, unselected, 0x486D, new Packet(0x486D, new byte[0]), unselectedOverrides),
          "tryHandleP12 must fail-closed on unselected session");
      expect(
          Integer.valueOf(1).equals(unselectedOverrides.get("Result")),
          "unselected session P12 facade call must reject with Result=1");
    } finally {
      channel.finishAndReleaseAll();
    }

    Map<String, Object> invalidActorOverrides = new LinkedHashMap<>();
    expect(
        L010ExpansionRouter.tryHandleP12(
            null, 0, "", 0x486D, new Packet(0x486D, new byte[0]), invalidActorOverrides),
        "tryHandleP12(characterId, sessionToken) must fail-closed on invalid actor");
    expect(
        Integer.valueOf(1).equals(invalidActorOverrides.get("Result")),
        "invalid actor P12 facade call must reject with Result=1");
  }

  private static void verifyUnselectedAndDisabledGuards(
      GameContext context, Path resourceDir, Path home) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session unselected = new Session(context.sessions().nextId(), channel, Stage.GAME);
      Packet validEmpty = nativePacket(0x4719, new byte[0], 1);
      expect(L010ExpansionRouter.tryHandle(context, unselected, validEmpty), "unselected returns true");
      expect(drainPackets(channel).isEmpty(), "unselected character emits no packets");
      Packet otherOp = nativePacket(0xFF4C, new byte[0], 1);
      expect(!L010ExpansionRouter.tryHandle(context, unselected, otherOp), "non-0x4719 returns false");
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
      Session session = registerSession(disabledCtx, channel, "l010-disabled", "禁用角色");
      Packet validEmpty = nativePacket(0x4719, new byte[0], 1);
      expect(!L010ExpansionRouter.tryHandle(disabledCtx, session, validEmpty), "solo disabled returns false");
    } finally {
      channel.finishAndReleaseAll();
      closeContext(disabledCtx, disabledDb);
    }
  }

  private static void verifyValidResetAndBusinessDayBoundary(
      GameContext context, Path resourceDir) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = registerSession(context, channel, "l010-valid", "重置角色");
      long owner = session.characterId();
      Clock day1Clock = Clock.fixed(DAY1_BEFORE_CUT, ZoneOffset.UTC);
      Clock day2Clock = Clock.fixed(DAY2_AT_CUT, ZoneOffset.UTC);
      var rules = DailyMissionRules.load(resourceDir);
      var day1Svc = new DailyMissionService(context.database(), rules, day1Clock);
      expect(day1Svc.accept(owner, "Daily_Stage_A"), "seed unclaimed daily mission");
      drainPackets(channel);

      Packet req1 = nativePacket(0x4719, new byte[0], 1);
      expect(L010ExpansionRouter.tryHandle(context, session, req1, day1Clock), "first 0x4719 handled");
      assertResetResponse(drainPackets(channel), 0, 1);
      expect(countResetReceipts(context.database(), owner, "2026-12-24") == 1, "day1 receipt persisted");

      Packet req2 = nativePacket(0x4719, new byte[0], 2);
      expect(L010ExpansionRouter.tryHandle(context, session, req2, day1Clock), "second 0x4719 handled");
      assertResetResponse(drainPackets(channel), 1, 1);

      Packet reqDay2 = nativePacket(0x4719, new byte[0], 3);
      expect(L010ExpansionRouter.tryHandle(context, session, reqDay2, day2Clock), "day2 0x4719 handled");
      assertResetResponse(drainPackets(channel), 0, 1);
      expect(countResetReceipts(context.database(), owner, "2026-12-25") == 1, "day2 receipt persisted");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMalformedPayloadRejection(GameContext context) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = registerSession(context, channel, "l010-malformed", "畸形包角色");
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

      expect(countResetReceipts(context.database(), owner, "2026-12-24") == 0, "no db mutation on bad pkt");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifySameOpcodeS2cAndC2sIsolation(GameContext context) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = registerSession(context, channel, "l010-iso", "方向隔离角色");
      long owner = session.characterId();
      drainPackets(channel);

      Packet s2cDps = buildS2cDpsStageInfosChange("Stage_Raid_01", 9876543210L);
      context.sendPacket(session, s2cDps);

      var compat = new RequestGroup.Compatibility();
      AtomicBoolean existingDailyInvoked = new AtomicBoolean(false);
      compat.bind(
          "progression.daily",
          Scope.SOLO,
          (ctx, ses, pkt) -> {
            existingDailyInvoked.set(true);
            return true;
          },
          0xFF4C,
          0xD3DA,
          0x1537);
      compat.bind(
          "progression.daily",
          Scope.SOLO,
          L010ExpansionRouter::tryHandle,
          L010ExpansionRouter.p4Opcodes());

      expect(
          "progression.daily".equals(compat.domainOf(0xFF4C, true))
              && compat.policyOf(0xFF4C, true) == RequestGroup.ScenePolicy.ANY,
          "existing progression.daily binding must keep domain and ANY policy");
      expect(
          "progression.daily".equals(compat.domainOf(0x4719, true))
              && compat.policyOf(0x4719, true) == RequestGroup.ScenePolicy.ANY,
          "L010 0x4719 binding must share registered progression.daily domain and ANY policy");
      expect(
          compat.run(context, session, nativePacket(0xFF4C, new byte[0], 8))
              && existingDailyInvoked.get(),
          "existing progression.daily handler must not be overwritten by L010 bind");

      Packet c2sReset = nativePacket(0x4719, new byte[0], 9);
      expect(compat.run(context, session, c2sReset), "compat router dispatches C2S 0x4719");

      List<Packet> outbound = drainPackets(channel);
      expect(outbound.size() == 3, "expected S2C 0x4719 + 0x8671 + 0x0069, got " + outbound.size());
      expect(outbound.get(0).opcode() == OP_DPS_STAGE_INFOS_CHANGE, "first outbound must be S2C 0x4719");
      assertDpsStageInfosChange(outbound.get(0), "Stage_Raid_01", 9876543210L);
      assertResetResponse(outbound.subList(1, 3), 0, 1);

      expect(compat.run(context, session, s2cDps), "S2C 0x4719 fed to C2S router rejected safely");
      assertFailureOnly(drainPackets(channel));
      String today = L010DailyTodoResetHandler.businessDay(Instant.now()).toString();
      expect(countResetReceipts(context.database(), owner, today) == 1, "S2C payload did not mutate DB");

      var unregisteredCompat = new RequestGroup.Compatibility();
      unregisteredCompat.bind(
          "progression.daily.l010",
          Scope.SOLO,
          L010ExpansionRouter::tryHandle,
          L010ExpansionRouter.p4Opcodes());
      expect(
          unregisteredCompat.policyOf(0x4719, true) == RequestGroup.ScenePolicy.DENY_ALL,
          "unregistered domain must resolve to ScenePolicy.DENY_ALL");
      expect(
          !unregisteredCompat.run(context, session, nativePacket(0x4719, new byte[0], 10)),
          "unregistered domain must deny C2S 0x4719");
      expect(unregisteredCompat.deniedHits() == 1, "unregistered domain denial must be audited");
      expect(drainPackets(channel).isEmpty(), "denied unregistered domain must emit no packets");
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

  private static void assertResetResponse(
      List<Packet> packets, int expectedResult, int expectedResetCount) {
    expect(packets.size() == 2, "expected 0x8671 + 0x0069, got " + packets.size());
    Packet resultPkt = packets.get(0);
    expect(resultPkt.opcode() == 0x8671, "first reply must be 0x8671");
    var resultReader = new PacketReader(resultPkt.body());
    expect(resultReader.u32() == expectedResult, "0x8671 resultCode mismatch");
    expect(resultReader.remaining() == 0, "0x8671 trailing bytes");

    Packet achPkt = packets.get(1);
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

  private static Session registerSession(
      GameContext context, EmbeddedChannel channel, String accountName, String charName) {
    Session session = new Session(context.sessions().nextId(), channel, Stage.GAME);
    long accountId = context.accounts().findOrCreate(accountName, "").id();
    session.account(accountName);
    session.accountId(accountId);
    var role = context.characters().create(accountId, 0, charName, 1);
    expect(role != null, "failed to create test character " + charName);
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

  private static void writeDailyTodoFixture(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path dir = dbDir.resolve("DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "tr \"l010_test\" = \"测试词条\"\n");
    Files.writeString(
        dir.resolve("DailyTodoInfo.xml"),
        """
        <allm><DailyTodoInfo>
          <item><Id value="Daily_Stage_A"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions>
                <item><key value="Stage_A"/><value><ClearCount value="1"/></value></item>
              </StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(
        dir.resolve("DailyTodoSupportInfo.xml"),
        "<allm><DailyTodoSupportInfo><MaxUserResetCount value=\"1\"/></DailyTodoSupportInfo></allm>");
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
