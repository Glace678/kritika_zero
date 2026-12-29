// 【模块职责】验证 DailyTimer 单会话异常隔离、06:00 日切/周四 06:00 周切推送 0xBB7E/0x0069 与登录补推真实 0x0069。
// 【上游入口与下游输出】在隔离临时 SQLite 与合成 DailyTodo XML 上驱动真实 GameContext、DailyTimer、DailyGrants 与 DailyMissionSync。
// 【线程模型与不变量】固定注入 Instant 单线程验证；单会话发包故障不得阻断后续在线会话，周切仅在周四 06:00 触发。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java org.jfzr.feature.DailyTimerResetPushRegression，并联动既有日常回归。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class DailyTimerResetPushRegression {
  private static final Instant THU_MORNING = Instant.parse("2026-12-24T01:00:00Z");
  private static final Instant FRI_AT_CUT = Instant.parse("2026-12-24T22:00:00Z");
  private static final Instant NEXT_THU_AT_CUT = Instant.parse("2026-12-30T22:00:00Z");

  private DailyTimerResetPushRegression() {}

  private static final class FaultyChannel extends EmbeddedChannel {
    @Override
    public ChannelFuture writeAndFlush(Object msg) {
      if (msg instanceof ByteBuf buf && buf.refCnt() > 0) {
        buf.release();
      }
      throw new IllegalStateException("simulated session send failure");
    }
  }

  public static void main(String[] args) throws Exception {
    Path home = Files.createTempDirectory("daily-timer-reset-push-");
    try {
      Path resourceDir = home.resolve("resources");
      writeDailyTodoFixture(resourceDir);
      Path dbPath = home.resolve("fixture.db");
      ServerConfig config = buildConfig(dbPath, resourceDir);
      Database db = new Database(config.databasePath(), config.soloBalance());
      GameContext ctx = null;
      try {
        seedSchema(db);
        ctx = constructContext(config, db);
        verifySessionIsolationAndBoundaryPushes(ctx, resourceDir);
        verifyLoginAchievementPush(ctx, resourceDir);
      } finally {
        if (ctx != null) {
          ctx.close();
        } else {
          db.close();
        }
      }
      System.out.println(
          "PASS DailyTimerResetPushRegression: isolation, weekday/thursday 0xBB7E+0x0069, login 0x0069");
    } finally {
      removeDir(home);
    }
  }

  private static void verifySessionIsolationAndBoundaryPushes(GameContext ctx, Path resourceDir)
      throws Exception {
    var brokenChannel = new FaultyChannel();
    var healthyChannel = new EmbeddedChannel();
    try {
      Session broken = registerSession(ctx, brokenChannel, "timer-broken", "故障角色");
      Session healthy = registerSession(ctx, healthyChannel, "timer-healthy", "正常角色");
      long healthyCharId = healthy.characterId();

      // Seed 2 daily/weekly points on Thursday 2026-12-24 before Friday 06:00 rollover.
      var rules = DailyMissionRules.load(resourceDir);
      var thuService =
          new DailyMissionService(ctx.database(), rules, Clock.fixed(THU_MORNING, ZoneOffset.UTC));
      expect(thuService.accept(healthyCharId, "Daily_Stage_A"), "accept Daily_Stage_A on Thu");
      thuService.record(healthyCharId, "ev_thu_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      expect(thuService.claim(healthyCharId, "Daily_Stage_A").granted(), "claim Daily_Stage_A on Thu");
      expect(
          thuService.points(healthyCharId).equals(Map.of("DayPoint", 2, "WeekPoint", 2)),
          "seeded Thu points");

      // 1) Weekday 06:00 (Friday): broken session fails, healthy session still gets daily reset.
      drainPackets(healthyChannel);
      int weekdayOk = DailyTimer.fire(ctx, ctx.features(), FRI_AT_CUT);
      expect(weekdayOk == 1, "expected exactly 1 healthy session refreshed on weekday cut, got " + weekdayOk);

      List<Packet> friPackets = drainPackets(healthyChannel);
      Packet friReset = findLastByOpcode(friPackets, 0xBB7E);
      expect(friReset != null, "healthy session missing 0xBB7E on weekday cut");
      Map<String, Object> friResetFields = NativeScalarCodec.decode(friReset);
      expect(Boolean.FALSE.equals(friResetFields.get("ResetAccountMissionList")), "weekday ResetAccountMissionList=false");
      expect(Long.valueOf(1L).equals(friResetFields.get("AccountResetType")), "weekday AccountResetType=1");

      Packet friAch = findAfterOpcode(friPackets, 0xBB7E, 0x0069);
      expect(friAch != null, "healthy session missing 0x0069 after 0xBB7E on weekday cut");
      int[] friPoints = decodeAchievementPoints(friAch);
      expect(friPoints[0] == 0 && friPoints[1] == 2,
          "weekday 0x0069 should have dayPoint=0 weekPoint=2, got " + Arrays.toString(friPoints));

      // 2) Thursday 06:00 (weekly reset): ResetAccountMissionList=true, AccountResetType=2, both points=0.
      int thuOk = DailyTimer.fire(ctx, ctx.features(), NEXT_THU_AT_CUT);
      expect(thuOk == 1, "expected exactly 1 healthy session refreshed on Thursday cut, got " + thuOk);

      List<Packet> thuPackets = drainPackets(healthyChannel);
      Packet thuReset = findLastByOpcode(thuPackets, 0xBB7E);
      expect(thuReset != null, "healthy session missing 0xBB7E on Thursday cut");
      Map<String, Object> thuResetFields = NativeScalarCodec.decode(thuReset);
      expect(Boolean.TRUE.equals(thuResetFields.get("ResetAccountMissionList")), "Thursday ResetAccountMissionList=true");
      expect(Long.valueOf(2L).equals(thuResetFields.get("AccountResetType")), "Thursday AccountResetType=2");

      Packet thuAch = findAfterOpcode(thuPackets, 0xBB7E, 0x0069);
      expect(thuAch != null, "healthy session missing 0x0069 after 0xBB7E on Thursday cut");
      int[] thuPoints = decodeAchievementPoints(thuAch);
      expect(thuPoints[0] == 0 && thuPoints[1] == 0,
          "Thursday 0x0069 should have dayPoint=0 weekPoint=0, got " + Arrays.toString(thuPoints));

      ctx.sessions().remove(broken);
      ctx.sessions().remove(healthy);
    } finally {
      healthyChannel.finishAndReleaseAll();
      brokenChannel.finishAndReleaseAll();
    }
  }

  private static void verifyLoginAchievementPush(GameContext ctx, Path resourceDir)
      throws Exception {
    var loginChannel = new EmbeddedChannel();
    var faultyLoginChannel = new FaultyChannel();
    try {
      Session session = registerSession(ctx, loginChannel, "login-push", "登录角色");
      long roleId = session.characterId();

      var rules = DailyMissionRules.load(resourceDir);
      var todayService = new DailyMissionService(ctx.database(), rules, Clock.systemUTC());
      expect(todayService.accept(roleId, "Daily_Stage_A"), "accept Daily_Stage_A for today");
      todayService.record(roleId, "ev_today_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      expect(todayService.claim(roleId, "Daily_Stage_A").granted(), "claim Daily_Stage_A for today");

      drainPackets(loginChannel);
      long revived =
          DailyGrants.onLogin(
              ctx, session, ctx.features().service(), ctx.features().db(), session.accountId(), roleId);
      expect(revived >= 0L, "DailyGrants.onLogin returned negative revival");

      List<Packet> loginPackets = drainPackets(loginChannel);
      Packet loginAch = findLastByOpcode(loginPackets, 0x0069);
      expect(loginAch != null, "DailyGrants.onLogin did not push 0x0069");
      int[] pts = decodeAchievementPoints(loginAch);
      expect(pts[0] == 2 && pts[1] == 2,
          "DailyGrants.onLogin 0x0069 should push non-zero dayPoint=2 weekPoint=2, got "
              + Arrays.toString(pts));

      // Verify push failure during onLogin is isolated and does not block login.
      Session faulty = registerSession(ctx, faultyLoginChannel, "login-faulty", "异常登录");
      long faultyRevived =
          DailyGrants.onLogin(
              ctx,
              faulty,
              ctx.features().service(),
              ctx.features().db(),
              faulty.accountId(),
              faulty.characterId());
      expect(faultyRevived >= 0L, "DailyGrants.onLogin should survive push failure");

      ctx.sessions().remove(session);
      ctx.sessions().remove(faulty);
    } finally {
      faultyLoginChannel.finishAndReleaseAll();
      loginChannel.finishAndReleaseAll();
    }
  }

  private static Session registerSession(
      GameContext ctx, EmbeddedChannel channel, String accountName, String charName) {
    Session session = new Session(ctx.sessions().nextId(), channel, Stage.GAME);
    long accountId = ctx.accounts().findOrCreate(accountName, "").id();
    session.account(accountName);
    session.accountId(accountId);
    var role = ctx.characters().create(accountId, 0, charName, 1);
    expect(role != null, "failed to create test character " + charName);
    session.selectCharacter(role);
    ctx.sessions().add(session);
    return session;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resourceDir) {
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
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("ALTER TABLE account ADD COLUMN daily_time TEXT");
      for (String col : List.of(
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT")) {
        sql.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      sql.execute(
          """
          CREATE TABLE IF NOT EXISTS account_vip(
            account_id INTEGER PRIMARY KEY,
            vip_point INTEGER,
            vip_step INTEGER,
            last_daily_grant TEXT,
            noble_ticket_expire TEXT,
            membership_expire TEXT,
            updated_at TEXT)
          """);
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_vip_reward("
              + "character_id INTEGER, step INTEGER, PRIMARY KEY(character_id, step))");
      Phase4FeatureSchema.apply(conn);
    }
  }

  private static void writeDailyTodoFixture(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path dir = dbDir.resolve("DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "tr \"daily_timer_test\" = \"测试词条\"\n");
    Files.writeString(
        dir.resolve("DailyTodoInfo.xml"),
        """
        <allm><DailyTodoInfo>
          <item><Id value="Daily_Stage_A"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_A"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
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
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static Packet findLastByOpcode(List<Packet> packets, int opcode) {
    Packet match = null;
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        match = packet;
      }
    }
    return match;
  }

  private static Packet findAfterOpcode(List<Packet> packets, int anchorOpcode, int targetOpcode) {
    boolean seenAnchor = false;
    for (Packet packet : packets) {
      if (packet.opcode() == anchorOpcode) {
        seenAnchor = true;
        continue;
      }
      if (seenAnchor && packet.opcode() == targetOpcode) {
        return packet;
      }
    }
    return null;
  }

  private static int[] decodeAchievementPoints(Packet packet) {
    var reader = new PacketReader(packet.body());
    reader.u16(); // fieldTag("Achievement")
    expect(reader.u16() == 30598, "0x0069 type tag mismatch");
    int dayPoint = Math.toIntExact(reader.u32());
    int weekPoint = Math.toIntExact(reader.u32());
    reader.u32(); // weekReward
    reader.u32(); // userResetCount
    reader.u8(); // weeklyRewardReceived
    expect(reader.remaining() == 0, "0x0069 trailing bytes");
    return new int[] {dayPoint, weekPoint};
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
