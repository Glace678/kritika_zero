// 【模块职责】验证 0x943F 回城的新手教程完成态门控与 recordVillageEnter 写前提。
// 【上游入口与下游输出】直接调用 TownServiceRouter.onReturnVillage 与 CharacterProgressDao；隔离临时 SQLite。
// 【线程模型与不变量】单 JVM 嵌入式通道顺序执行；未通关教程角色不得置位 tutorial_done 或收到 0x2B67/0xF5F6。
// 【安全修改指南（供人类与轻量 AI 阅读）】同时覆盖未完成拒绝、通关放行、已跳过、存量非教程角色与 DAO 写前提。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.VillageReturnCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ReturnVillageTutorialGateRegression {
  private static final int OP_RETURN_VILLAGE = 0x943F;
  private static final int OP_POPUP_NOTICE = 3695;
  private static final int OP_TUTORIAL_COMPLETE = 62966;
  private static final String TUTORIAL_STAGE = "TutorialStage01";
  private static final String NORMAL_STAGE = "Ep01Stage02";
  private static final String DEFAULT_VILLAGE = "Ep01Village01";

  private ReturnVillageTutorialGateRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("return-village-tutorial-gate-");
    Path dbPath = workDir.resolve("test.db");
    Path resourceDir = Path.of("resource-minimal").toAbsolutePath();
    if (!Files.isDirectory(resourceDir)) {
      resourceDir = Path.of("../resource-minimal").toAbsolutePath();
    }
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resourceDir.toString());
    System.setProperty("jfzr.resourceRoot", resourceDir.toString());
    System.setProperty("jfzr.entryRoute", "tutorial");
    System.setProperty("jfzr.frame.mode", "framed");

    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openFixtureContext(config)) {
      GameHandler handler = new GameHandler(ctx);
      verifyDaoWritePrecondition(ctx);
      verifyNewbieRejectedUntilCleared(ctx, handler);
      verifyAlreadyCompletedAllowed(ctx, handler);
      verifyLegacyNonTutorialAllowed(ctx, handler);
      verifyGateStaysClosedOnCodecFailure(ctx, handler);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
    System.out.println("PASS ReturnVillageTutorialGateRegression all scenarios verified");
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
              + " VALUES(1, 'WARRIOR', '1', '" + TUTORIAL_STAGE + "')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id, Id, StageType, StartingSectorId)"
              + " VALUES(1, '" + DEFAULT_VILLAGE + "', 'VILLAGE', 'Sector01')");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id, Id, StageType, StartingSectorId)"
              + " VALUES(2, '" + TUTORIAL_STAGE + "', 'STAGE', 'Sector01')");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id, Id, StageType, StartingSectorId)"
              + " VALUES(3, '" + NORMAL_STAGE + "', 'STAGE', 'Sector01')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO gameplay_setting(key, value)"
              + " VALUES('default_village', '" + DEFAULT_VILLAGE + "')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
      sql.execute(
          "INSERT OR REPLACE INTO tutorial_progress_marker(tutorial_id, enabled)"
              + " VALUES('TutorialStage', 1)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state("
              + "character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, tutorial_id))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_clear("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL,"
              + " difficulty TEXT NOT NULL, next_difficulty TEXT,"
              + " PRIMARY KEY(character_id, run_id))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL,"
              + " origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL,"
              + " entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      try {
        sql.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      } catch (Exception ignored) {
        // column already exists
      }
    }
  }

  private static void verifyDaoWritePrecondition(GameContext ctx) {
    var account = ctx.accounts().findOrCreate("gate_dao_acc", "");
    CharacterDao.Character role = ctx.characters().create(account.id(), 0, "GateDaoRole", 1);
    CharacterProgressDao progress = ctx.progress();
    progress.upsert(role.id(), DEFAULT_VILLAGE, TUTORIAL_STAGE, false);
    progress.recordVillageEnter(role.id(), DEFAULT_VILLAGE, false);
    CharacterProgressDao.Progress kept = progress.find(role.id());
    need(kept != null && kept.enterCount() == 1 && !kept.tutorialDone() && kept.tutorialEndAt() == null,
        "recordVillageEnter(completeTutorial=false) must not flip tutorial_done to 1");
    progress.recordVillageEnter(role.id(), DEFAULT_VILLAGE, true);
    CharacterProgressDao.Progress done = progress.find(role.id());
    need(done != null && done.enterCount() == 2 && done.tutorialDone() && done.tutorialEndAt() != null,
        "recordVillageEnter(completeTutorial=true) must mark tutorial_done=1");
  }

  private static void verifyNewbieRejectedUntilCleared(GameContext ctx, GameHandler handler)
      throws Exception {
    var account = ctx.accounts().findOrCreate("gate_newbie_acc", "");
    CharacterDao.Character newbie = ctx.characters().create(account.id(), 0, "GateNewbie", 1);
    ctx.progress().upsert(newbie.id(), DEFAULT_VILLAGE, TUTORIAL_STAGE, false);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindSession(newbie, channel, TUTORIAL_STAGE, false);
      TownServiceRouter.onReturnVillage(handler, session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      List<Packet> rejected = drain(channel);
      need(hasOpcode(rejected, OP_POPUP_NOTICE), "expected popup rejection notice");
      need(!hasOpcode(rejected, VillageReturnCodec.RESULT), "must not send 0x2B67 when tutorial incomplete");
      need(!hasOpcode(rejected, OP_TUTORIAL_COMPLETE), "must not publish tutorial completion on rejection");
      CharacterProgressDao.Progress stillZero = ctx.progress().find(newbie.id());
      need(!stillZero.tutorialDone() && stillZero.tutorialEndAt() == null,
          "tutorial_done must stay 0 after rejected 0x943F");
      need(!session.villageEntry() && TUTORIAL_STAGE.equals(session.currentStage()),
          "session must stay in tutorial stage after rejection");

      // Even if newbie leveled up to 2 inside tutorial stage without clearing boss, still reject.
      setLevel(ctx, newbie.id(), 2);
      TownServiceRouter.onReturnVillage(handler, session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      List<Packet> rejectedLv2 = drain(channel);
      need(hasOpcode(rejectedLv2, OP_POPUP_NOTICE) && !hasOpcode(rejectedLv2, VillageReturnCodec.RESULT),
          "level 2 character still inside uncleared tutorial stage must be rejected");
      need(!ctx.progress().find(newbie.id()).tutorialDone(),
          "tutorial_done must stay 0 for uncleared level 2 inside tutorial stage");

      // Record authoritative tutorial stage clear in DB, then 0x943F must succeed and set tutorial_done=1.
      recordClear(ctx, newbie.id(), "run-tutorial-1", TUTORIAL_STAGE);
      long beforeSec = System.currentTimeMillis() / 1000L;
      TownServiceRouter.onReturnVillage(handler, session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      long afterSec = System.currentTimeMillis() / 1000L;
      List<Packet> accepted = drain(channel);
      need(hasOpcode(accepted, VillageReturnCodec.RESULT), "cleared tutorial must allow 0x2B67 return");
      verifyReturnVillagePacket(accepted, DEFAULT_VILLAGE, "Sector01", beforeSec, afterSec);
      need(hasOpcode(accepted, OP_TUTORIAL_COMPLETE), "cleared tutorial must publish completion marker");
      CharacterProgressDao.Progress completed = ctx.progress().find(newbie.id());
      need(completed.tutorialDone() && completed.tutorialEndAt() != null,
          "cleared tutorial return must persist tutorial_done=1");
      need(session.villageEntry() && DEFAULT_VILLAGE.equals(session.currentStage()),
          "session must transition to village after cleared tutorial");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAlreadyCompletedAllowed(GameContext ctx, GameHandler handler) {
    var account = ctx.accounts().findOrCreate("gate_skipped_acc", "");
    CharacterDao.Character skipped = ctx.characters().create(account.id(), 0, "GateSkipped", 1);
    ctx.progress().upsert(skipped.id(), DEFAULT_VILLAGE, TUTORIAL_STAGE, true);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindSession(skipped, channel, NORMAL_STAGE, false);
      long beforeSec = System.currentTimeMillis() / 1000L;
      TownServiceRouter.onReturnVillage(handler, session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      long afterSec = System.currentTimeMillis() / 1000L;
      List<Packet> packets = drain(channel);
      need(hasOpcode(packets, VillageReturnCodec.RESULT), "tutorial_done=1 must allow 0x2B67");
      verifyReturnVillagePacket(packets, DEFAULT_VILLAGE, "Sector01", beforeSec, afterSec);
      need(!hasOpcode(packets, OP_TUTORIAL_COMPLETE), "already completed role must not re-broadcast 0xF5F6");
      need(ctx.progress().find(skipped.id()).tutorialDone(), "tutorial_done must remain 1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLegacyNonTutorialAllowed(GameContext ctx, GameHandler handler)
      throws Exception {
    var account = ctx.accounts().findOrCreate("gate_legacy_acc", "");
    CharacterDao.Character legacy = ctx.characters().create(account.id(), 0, "GateLegacy", 1);
    setLevel(ctx, legacy.id(), 5);
    ctx.progress().upsert(legacy.id(), DEFAULT_VILLAGE, TUTORIAL_STAGE, false);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindSession(legacy, channel, NORMAL_STAGE, false);
      // PR #656 strict gate: level>1 character with enter_count=0 must still be blocked.
      TownServiceRouter.onReturnVillage(handler, session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      List<Packet> blockedWithoutEnter = drain(channel);
      need(hasOpcode(blockedWithoutEnter, OP_POPUP_NOTICE)
              && !hasOpcode(blockedWithoutEnter, VillageReturnCodec.RESULT),
          "character without historical village enter_count must be blocked");

      // Legacy character with historical village entry (enter_count=1, tutorial_done=0) is allowed.
      ctx.progress().recordVillageEnter(legacy.id(), DEFAULT_VILLAGE, false);
      long beforeSec = System.currentTimeMillis() / 1000L;
      TownServiceRouter.onReturnVillage(handler, session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      long afterSec = System.currentTimeMillis() / 1000L;
      List<Packet> packets = drain(channel);
      need(hasOpcode(packets, VillageReturnCodec.RESULT),
          "legacy level>1 character outside tutorial stage must not be blocked");
      verifyReturnVillagePacket(packets, DEFAULT_VILLAGE, "Sector01", beforeSec, afterSec);
      need(!hasOpcode(packets, OP_TUTORIAL_COMPLETE),
          "legacy non-tutorial return must not broadcast tutorial completion");
      need(!ctx.progress().find(legacy.id()).tutorialDone(),
          "legacy non-tutorial return must not prematurely flip tutorial_done=1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyGateStaysClosedOnCodecFailure(GameContext ctx, GameHandler handler) {
    var account = ctx.accounts().findOrCreate("gate_codec_fail_acc", "");
    CharacterDao.Character role = ctx.characters().create(account.id(), 0, "GateCodecFail", 1);
    ctx.progress().upsert(role.id(), "Bad\nVillage", TUTORIAL_STAGE, true);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = bindSession(role, channel, NORMAL_STAGE, false);
      boolean threw = false;
      try {
        TownServiceRouter.onReturnVillage(handler, session, new Packet(OP_RETURN_VILLAGE, new byte[0]));
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      need(threw, "invalid destination village must trigger IllegalArgumentException from VillageReturnCodec");
      need(!session.gate().isOpen(), "LoadingGate must remain closed when 0x2B67 encoding fails");
      need(drain(channel).isEmpty(), "must not emit 0x2B67 when encoding fails");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session bindSession(
      CharacterDao.Character role, EmbeddedChannel channel, String stage, boolean inVillage) {
    Session session = new Session("return-village-gate-test", channel, Stage.GAME);
    session.account("test");
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage(stage);
    session.combatSector("Sector01");
    session.villageEntry(inVillage);
    return session;
  }

  private static void setLevel(GameContext ctx, long characterId, int level) throws Exception {
    try (Connection conn = ctx.database().open(); Statement sql = conn.createStatement()) {
      sql.execute("UPDATE game_character SET level=" + level + " WHERE id=" + characterId);
    }
  }

  private static void recordClear(GameContext ctx, long characterId, String runId, String stageId)
      throws Exception {
    try (Connection conn = ctx.database().open(); Statement sql = conn.createStatement()) {
      sql.execute(
          "INSERT INTO character_stage_clear(character_id, run_id, stage_id, difficulty)"
              + " VALUES(" + characterId + ", '" + runId + "', '" + stageId + "', 'NORMAL')");
    }
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    return packets.stream().anyMatch(packet -> packet.opcode() == opcode);
  }

  private static void verifyReturnVillagePacket(
      List<Packet> packets,
      String expectedVillage,
      String expectedSector,
      long beforeEpochSec,
      long afterEpochSec) {
    Packet response =
        packets.stream()
            .filter(packet -> packet.opcode() == VillageReturnCodec.RESULT)
            .findFirst()
            .orElseThrow(() -> new AssertionError("missing 0x2B67 ReturnVillage packet"));
    PacketReader reader = new PacketReader(response.body());
    String village = QuestCodec.readString(reader);
    String sector = QuestCodec.readString(reader);
    long timestamp = reader.u32();
    need(expectedVillage.equals(village), "0x2B67 village mismatch: " + village);
    need(expectedSector.equals(sector), "0x2B67 sector mismatch: " + sector);
    need(
        timestamp > 0L
            && timestamp <= VillageReturnCodec.MAX_TIMESTAMP_U32
            && timestamp >= beforeEpochSec
            && timestamp <= afterEpochSec,
        "0x2B67 trailing u32 timestamp must be valid epoch seconds: " + timestamp);
    need(reader.remaining() == 0, "0x2B67 unexpected trailing bytes: " + reader.remaining());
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
