// 【模块职责】验证 TownTravelSync 的输入消毒、同镇拦截、在途态守卫、跨镇冷却与未解锁拒绝。
// 【上游入口与下游输出】直接调用 TownTravelSync.onPacket，使用隔离临时 SQLite 与单调时钟注入校验回包和落盘计数。
// 【线程模型与不变量】单 JVM 嵌入式通道顺序执行；拒绝请求不得写入 character_progress 或破坏当前会话态。
// 【安全修改指南（供人类与轻量 AI 阅读）】覆盖未解锁、同镇、identityFrameSent/LoadingGate 在途态、冷却、控制字符与超长输入。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TownTravelSyncHardeningTest {
  private static final int OP_TOWN_TRAVEL_DIRECT = 59232; // 0xE760
  private static final int OP_TOWN_TRAVEL_WARP = 60968;   // 0xEE28
  private static final int OP_POPUP_NOTICE = 3695;
  private static final int OP_TOWN_DIRECT_RESULT = 58399;
  private static final int OP_TOWN_REPLY = 18557;
  private static final String VILLAGE_A = "Ep01Village01";
  private static final String VILLAGE_B = "Ep02Village01";
  private static final String VILLAGE_LOCKED = "Ep03Village01";

  private TownTravelSyncHardeningTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("town-travel-hardening-");
    Path dbPath = workDir.resolve("test.db");
    Path resourceDir = Path.of("resource-minimal").toAbsolutePath();
    if (!Files.isDirectory(resourceDir)) {
      resourceDir = Path.of("../resource-minimal").toAbsolutePath();
    }
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resourceDir.toString());
    System.setProperty("jfzr.resourceRoot", resourceDir.toString());
    System.setProperty("jfzr.frame.mode", "framed");

    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openFixtureContext(config)) {
      verifyInvalidInputAndRateLimitedWarn(ctx);
      verifyInTransitGuards(ctx);
      verifySameTownAndUnlicensedRejection(ctx);
      verifyCooldownAndMonotonicClock(ctx);
      verifyFailedDbWriteDoesNotStartCooldown(ctx);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
    System.out.println("PASS TownTravelSyncHardeningTest all scenarios verified");
  }

  private static void verifyInvalidInputAndRateLimitedWarn(GameContext ctx) {
    CharacterDao.Character role = createRole(ctx, "invalid_acc", "InvalidRole", 10);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindReadyVillageSession(role, channel, VILLAGE_A);
      AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(10L));
      List<String> invalidInputs = List.of(
          "",
          "   ",
          "V".repeat(TownTravelSync.MAX_REQUESTED_VILLAGE_LENGTH + 1),
          "Ep01\0Village",
          "Ep01\nVillage",
          "Ep01\rVillage",
          "Ep01\u001BVillage",
          "Ep01\u007FVillage");
      for (String bad : invalidInputs) {
        Packet direct = new Packet(OP_TOWN_TRAVEL_DIRECT, RoleListBuilder.wstr(bad));
        need(
            TownTravelSync.onPacket(
                ctx, session, direct, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
            "handled direct invalid request");
        assertDirectFailure(drain(channel), "invalid direct input: " + bad.length());
      }
      Packet warpBad = new Packet(OP_TOWN_TRAVEL_WARP, RoleListBuilder.wstr("Warp\nInjected"));
      need(
          TownTravelSync.onPacket(
              ctx, session, warpBad, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "handled warp invalid request");
      List<Packet> warpFrames = drain(channel);
      need(hasOpcode(warpFrames, OP_POPUP_NOTICE), "warp invalid must notify");
      need(hasOpcode(warpFrames, OP_TOWN_REPLY), "warp invalid must send fail reply");
      need(ctx.progress().find(role.id()) == null, "invalid input must not write DB");

      // Rate-limited WARN window check
      long base = TimeUnit.SECONDS.toNanos(100L);
      need(
          session.shouldLogInvalidTownTravel(base, TownTravelSync.INVALID_REQUEST_WARN_INTERVAL_NS),
          "first WARN after window should emit");
      need(
          !session.shouldLogInvalidTownTravel(
              base + TimeUnit.SECONDS.toNanos(2L), TownTravelSync.INVALID_REQUEST_WARN_INTERVAL_NS),
          "WARN within interval must be suppressed");
      need(
          session.shouldLogInvalidTownTravel(
              base + TimeUnit.SECONDS.toNanos(5L), TownTravelSync.INVALID_REQUEST_WARN_INTERVAL_NS),
          "WARN after interval must resume");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyInTransitGuards(GameContext ctx) {
    CharacterDao.Character role = createRole(ctx, "transit_acc", "TransitRole", 10);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(20L));
      Session session = bindReadyVillageSession(role, channel, VILLAGE_A);
      Packet req = new Packet(OP_TOWN_TRAVEL_DIRECT, RoleListBuilder.wstr(VILLAGE_B));

      // 1) identityFrameSent == false -> reject
      session.identityFrameSent(false);
      need(
          TownTravelSync.onPacket(
              ctx, session, req, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "handled unready identity");
      assertDirectFailure(drain(channel), "identityFrameSent=false must reject");
      need(ctx.progress().find(role.id()) == null, "unready identity must not write DB");

      // 2) LoadingGate open -> reject and do not discard gate
      session.identityFrameSent(true);
      need(session.gate().open("test-loading"), "loading gate should open");
      need(
          TownTravelSync.onPacket(
              ctx, session, req, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "handled open gate");
      assertDirectFailure(drain(channel), "open loading gate must reject");
      need(session.gate().isOpen(), "rejected travel must not discard open loading gate");
      need(ctx.progress().find(role.id()) == null, "open gate must not write DB");
      session.gate().discard("test cleanup");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifySameTownAndUnlicensedRejection(GameContext ctx) {
    CharacterDao.Character role = createRole(ctx, "same_acc", "SameTownRole", 5);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(30L));
      Session session = bindReadyVillageSession(role, channel, VILLAGE_A);

      // Same-town teleport must be rejected without DB write
      Packet sameTown = new Packet(OP_TOWN_TRAVEL_DIRECT, RoleListBuilder.wstr(VILLAGE_A));
      need(
          TownTravelSync.onPacket(
              ctx, session, sameTown, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "handled same-town");
      assertDirectFailure(drain(channel), "same-town must reject");
      need(session.identityFrameSent(), "same-town rejection must keep identityFrameSent=true");
      need(ctx.progress().find(role.id()) == null, "same-town must not write DB");

      // Unlicensed town (requires lv 20, role is lv 5) must be rejected without DB write
      Packet lockedTown = new Packet(OP_TOWN_TRAVEL_DIRECT, RoleListBuilder.wstr(VILLAGE_LOCKED));
      need(
          TownTravelSync.onPacket(
              ctx, session, lockedTown, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "handled locked town");
      assertDirectFailure(drain(channel), "unlicensed town must reject");
      need(ctx.progress().find(role.id()) == null, "unlicensed town must not write DB");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyCooldownAndMonotonicClock(GameContext ctx) {
    CharacterDao.Character role = createRole(ctx, "cd_acc", "CooldownRole", 10);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      AtomicLong clock = new AtomicLong(TimeUnit.MILLISECONDS.toNanos(10_000L));
      Session session = bindReadyVillageSession(role, channel, VILLAGE_A);

      // First travel A -> B succeeds at t=10_000ms
      Packet toB = new Packet(OP_TOWN_TRAVEL_DIRECT, RoleListBuilder.wstr(VILLAGE_B));
      need(
          TownTravelSync.onPacket(
              ctx, session, toB, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "first travel handled");
      assertDirectSuccess(drain(channel), "first travel should succeed");
      CharacterProgressDao.Progress afterFirst = ctx.progress().find(role.id());
      need(
          afterFirst != null
              && afterFirst.enterCount() == 1
              && VILLAGE_B.equals(afterFirst.currentVillage()),
          "first travel must commit enter_count=1");
      need(VILLAGE_B.equals(session.currentStage()), "session stage updated to B");

      // Simulate client completing load into B, then immediately spam back to A at +500ms & +1499ms
      session.identityFrameSent(true);
      Packet toA = new Packet(OP_TOWN_TRAVEL_DIRECT, RoleListBuilder.wstr(VILLAGE_A));
      clock.set(TimeUnit.MILLISECONDS.toNanos(10_500L));
      need(
          TownTravelSync.onPacket(
              ctx, session, toA, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "cooldown spam +500ms handled");
      assertDirectFailure(drain(channel), "travel at +500ms must be blocked by 1500ms cooldown");
      need(ctx.progress().find(role.id()).enterCount() == 1, "cooldown reject must not write DB");

      clock.set(TimeUnit.MILLISECONDS.toNanos(11_499L));
      need(
          TownTravelSync.onPacket(
              ctx, session, toA, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "cooldown spam +1499ms handled");
      assertDirectFailure(drain(channel), "travel at +1499ms must still be blocked");
      need(ctx.progress().find(role.id()).enterCount() == 1, "still no DB write before 1500ms");

      // At +1500ms cooldown expires and travel B -> A succeeds
      clock.set(TimeUnit.MILLISECONDS.toNanos(11_500L));
      need(
          TownTravelSync.onPacket(
              ctx, session, toA, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "post-cooldown travel handled");
      assertDirectSuccess(drain(channel), "travel at +1500ms should succeed");
      CharacterProgressDao.Progress afterSecond = ctx.progress().find(role.id());
      need(
          afterSecond != null
              && afterSecond.enterCount() == 2
              && VILLAGE_A.equals(afterSecond.currentVillage()),
          "second travel must commit enter_count=2");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyFailedDbWriteDoesNotStartCooldown(GameContext ctx) throws Exception {
    CharacterDao.Character role = createRole(ctx, "retry_acc", "RetryRole", 10);
    ctx.progress().upsert(role.id(), VILLAGE_A, "TutorialStage01", false);
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Connection conn = ctx.database().open(); Statement sql = conn.createStatement()) {
      AtomicLong clock = new AtomicLong(TimeUnit.MILLISECONDS.toNanos(50_000L));
      Session session = bindReadyVillageSession(role, channel, VILLAGE_A);
      Packet toB = new Packet(OP_TOWN_TRAVEL_DIRECT, RoleListBuilder.wstr(VILLAGE_B));

      sql.execute(
          "CREATE TRIGGER block_visit BEFORE UPDATE OF tutorial_done ON character_progress"
              + " WHEN NEW.character_id=" + role.id()
              + " BEGIN SELECT RAISE(ABORT,'simulated db failure'); END");
      boolean threw = false;
      try {
        TownTravelSync.onPacket(
            ctx, session, toB, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS);
      } catch (IllegalStateException expected) {
        threw = true;
      }
      need(threw, "DB trigger failure should propagate");
      need(!session.hasTownTravelStamp(), "failed DB write must not arm cooldown");

      sql.execute("DROP TRIGGER block_visit");
      need(
          TownTravelSync.onPacket(
              ctx, session, toB, clock::get, TownTravelSync.DEFAULT_TRAVEL_COOLDOWN_MS),
          "immediate retry at same timestamp should succeed");
      assertDirectSuccess(drain(channel), "retry after DB failure must succeed without cooldown");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static CharacterDao.Character createRole(
      GameContext ctx, String login, String name, int level) {
    var acc = ctx.accounts().findOrCreate(login, "");
    CharacterDao.Character role = ctx.characters().create(acc.id(), 0, name, 1);
    try (Connection conn = ctx.database().open(); Statement sql = conn.createStatement()) {
      sql.execute("UPDATE game_character SET level=" + level + " WHERE id=" + role.id());
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
    return ctx.characters().findById(role.id());
  }

  private static Session bindReadyVillageSession(
      CharacterDao.Character role, EmbeddedChannel channel, String village) {
    Session session = new Session("town-travel-test-" + role.id(), channel, Stage.GAME);
    session.account("test");
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage(village);
    session.combatSector("Sector01");
    session.villageEntry(true);
    session.identityFrameSent(true);
    return session;
  }

  private static GameContext openFixtureContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      seedMinimalTables(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception ex) {
      db.close();
      throw ex;
    }
  }

  private static void seedMinimalTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultStage TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO ClassInfo(row_id, Id, ClassType, DefaultStage)"
              + " VALUES(1, 'WARRIOR', '1', 'TutorialStage01')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT,"
              + " MinimumLevelToGetLicense TEXT, EnterLevelRange TEXT,"
              + " OpenAllDifficultiesByLevelUp TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo VALUES(1, '" + VILLAGE_A
              + "', 'VILLAGE', 'Sector01', '1', '1~70', 'false')");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo VALUES(2, '" + VILLAGE_B
              + "', 'VILLAGE', 'Sector01', '1', '1~70', 'false')");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo VALUES(3, '" + VILLAGE_LOCKED
              + "', 'VILLAGE', 'Sector01', '20', '20~70', 'false')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO gameplay_setting VALUES('stage_license.level_unlock', 'false')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS stage_default_license("
              + "class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum("
              + "name TEXT PRIMARY KEY, wire_value INTEGER)");
      sql.execute("INSERT OR REPLACE INTO stage_difficulty_enum VALUES('NORMAL', 0)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward("
              + "stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_history("
              + "character_id INTEGER, quest_id TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest("
              + "character_id INTEGER, quest_id TEXT, state TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_license("
              + "character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER,"
              + " license_type INTEGER, source TEXT,"
              + " PRIMARY KEY(character_id, stage_id, difficulty))");
      try {
        sql.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      } catch (Exception ignored) {
        // column already exists
      }
    }
  }

  private static void assertDirectFailure(List<Packet> frames, String label) {
    need(hasOpcode(frames, OP_POPUP_NOTICE), label + ": expected popup notice");
    Packet result = findOpcode(frames, OP_TOWN_DIRECT_RESULT);
    need(result != null, label + ": expected 0xE41F result");
    long code = new PacketReader(result.body()).u32();
    need(code == 5L, label + ": expected failure status 5, got " + code);
    need(!hasOpcode(frames, OP_TOWN_REPLY), label + ": must not emit success 0x487D");
  }

  private static void assertDirectSuccess(List<Packet> frames, String label) {
    Packet result = findOpcode(frames, OP_TOWN_DIRECT_RESULT);
    need(result != null, label + ": expected 0xE41F result");
    long code = new PacketReader(result.body()).u32();
    need(code == 0L, label + ": expected success status 0, got " + code);
    need(hasOpcode(frames, OP_TOWN_REPLY), label + ": expected 0x487D reply");
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    return findOpcode(packets, opcode) != null;
  }

  private static Packet findOpcode(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return packet;
      }
    }
    return null;
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    List<Packet> result = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        need(length == data.readableBytes() + FrameCodec.HEADER_LEN, "exact frame body length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
