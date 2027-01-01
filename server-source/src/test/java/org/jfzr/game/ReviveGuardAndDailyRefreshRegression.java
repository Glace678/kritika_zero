/* 【模块职责】验证副本硬失败复活拦截、混沌塔/未达上限豁免、重复重生授权清理及 ReviveDao 事务内保守跨日惰性刷新。
 * 【上游入口与下游输出】直接调用 StageWaveRuntime.hardFailure、ReviveSync.handle 与 ReviveDao.claim，使用隔离临时 SQLite 与合成关卡 XML。
 * 【线程模型与不变量】所有断言在本地 EmbeddedChannel 事件循环与独立临时库上执行；不修改生产库、不依赖真实客户端资源包。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动复活门禁或跨日刷新逻辑后，独立编译并运行本类确认全部 5 组判据通过。
 */

package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.ReviveDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageWaveEngine;

public final class ReviveGuardAndDailyRefreshRegression {
  private ReviveGuardAndDailyRefreshRegression() {}

  public static void main(String[] args) throws Exception {
    verifyStageHardFailureGuardsAndExemptions();
    verifyPublishReviveSuccessSingleAuthorizeCall();
    verifyLazyDailyRefreshAndClockGuards();
    System.out.println("PASS ReviveGuardAndDailyRefreshRegression (all 5 criteria verified)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void verifyStageHardFailureGuardsAndExemptions() throws Exception {
    Path root = Files.createTempDirectory("revive-guard-stage-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("stage.db");
    writeSyntheticStageResources(resources);

    Database db = null;
    GameContext ctx = null;
    try {
      db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      db.applySchema();
      seedStageAndCharacterDb(db);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = newContext(resources, dbPath, db);

      verifyFatalDeathsIntercepted(ctx, db);
      verifyDeadlineAndProtectedActorAndClearedSector(ctx, db, resources);
      verifyExemptPaths(ctx, db);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyFatalDeathsIntercepted(GameContext ctx, Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = prepareDeadSession(channel, "Guild02_St03", "Sector01", "run-fatal-bound");
      session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      session.stageRoom().metrics().hitTaken(true);
      check(
          session.stageRoom().waves().hardFailure(session) == StageWaveEngine.Reason.PLAYER_DEATHS,
          "Guild02_St03 bound wave must report PLAYER_DEATHS at deathCount=1");

      int beforeHistory = countReviveHistory(db, 1);
      int[] beforeStones = readStones(db, 1);
      ReviveSync.handle(ctx, session, reviveRequestBody("ReviveHero"));

      check(session.combatPlayerHp() == 0.0, "fatal death intercept must keep HP at 0");
      check(
          !P12CombatReports.stateOf(session).rebirthAuthorized,
          "fatal death intercept must not authorize rebirth");
      check(countReviveHistory(db, 1) == beforeHistory, "fatal death intercept must not write history");
      int[] afterStones = readStones(db, 1);
      check(
          afterStones[0] == beforeStones[0] && afterStones[1] == beforeStones[1],
          "fatal death intercept must not debit daily or owned stones");
      check(hasSystemNotice(channel, "当前副本已失败，无法复活。"), "must send Packet(3695) failure notice");

      // Unbound wave fallback via StageGraph catalog must also block fatal deaths
      Session unbound = prepareDeadSession(channel, "Guild02_St03", "Sector01", "run-fatal-unbound");
      unbound.stageRoom().metrics().hitTaken(true);
      check(
          unbound.stageRoom().waves().hardFailure(unbound) == StageWaveEngine.Reason.READY,
          "unbound wave hardFailure returns READY and delegates to catalog check");
      ReviveSync.handle(ctx, unbound, reviveRequestBody("ReviveHero"));
      check(unbound.combatPlayerHp() == 0.0, "unbound fatal death fallback must keep HP at 0");
      check(countReviveHistory(db, 1) == beforeHistory, "unbound fatal death must not debit");
      check(hasSystemNotice(channel, "当前副本已失败，无法复活。"), "unbound fatal death must send notice");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDeadlineAndProtectedActorAndClearedSector(
      GameContext ctx, Database db, Path resources) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      int beforeHistory = countReviveHistory(db, 1);
      int[] beforeStones = readStones(db, 1);

      // 1. Deadline hard failure (Wb01_St04: 60s limit, started 5 minutes ago)
      Session timed = prepareDeadSession(channel, "Wb01_St04", "Sector01", "run-deadline");
      timed
          .stageRoom()
          .waves()
          .bind(timed, ctx.stageInfos().catalog(), System.nanoTime() - TimeUnit.MINUTES.toNanos(5));
      timed.stageRoom().metrics().hitTaken(true);
      check(
          timed.stageRoom().waves().hardFailure(timed) == StageWaveEngine.Reason.DEADLINE,
          "expired sector must report DEADLINE");
      ReviveSync.handle(ctx, timed, reviveRequestBody("ReviveHero"));
      check(timed.combatPlayerHp() == 0.0, "DEADLINE intercept must keep HP at 0");
      check(countReviveHistory(db, 1) == beforeHistory, "DEADLINE intercept must not debit");
      check(hasSystemNotice(channel, "当前副本已失败，无法复活。"), "DEADLINE must send notice");

      // 2. Cleared sector exempts DEADLINE, so player can revive when no fatal deaths rule applies
      timed.clearedSectors().add("Wb01_St04/Sector01");
      check(
          timed.stageRoom().waves().hardFailure(timed) == StageWaveEngine.Reason.READY,
          "cleared sector must exempt DEADLINE");
      ReviveSync.handle(ctx, timed, reviveRequestBody("ReviveHero"));
      check(timed.combatPlayerHp() > 0.0, "cleared sector deadline exemption must allow revive");
      check(countReviveHistory(db, 1) == beforeHistory + 1, "cleared sector revive must record history");

      // 3. Cleared sector still blocks fatal deaths (Guild02_St03)
      Session clearedFatal =
          prepareDeadSession(channel, "Guild02_St03", "Sector01", "run-cleared-fatal");
      clearedFatal
          .stageRoom()
          .waves()
          .bind(clearedFatal, ctx.stageInfos().catalog(), System.nanoTime());
      clearedFatal.clearedSectors().add("Guild02_St03/Sector01");
      clearedFatal.stageRoom().metrics().hitTaken(true);
      check(
          clearedFatal.stageRoom().waves().hardFailure(clearedFatal)
              == StageWaveEngine.Reason.PLAYER_DEATHS,
          "cleared sector must still report PLAYER_DEATHS");
      ReviveSync.handle(ctx, clearedFatal, reviveRequestBody("ReviveHero"));
      check(clearedFatal.combatPlayerHp() == 0.0, "cleared sector PLAYER_DEATHS must block revive");
      check(hasSystemNotice(channel, "当前副本已失败，无法复活。"), "cleared fatal must send notice");

      // 4. Protected actor destroyed (Pop_Weekly_St04a_35)
      Session esc = prepareDeadSession(channel, "Pop_Weekly_St04a_35", "Sector01", "run-protected");
      var combat = esc.stageRoom().combat();
      combat.bindCombat(db, resources, esc, 1, 20, "NORMAL");
      esc.stageRoom().waves().bind(esc, ctx.stageInfos().catalog(), System.nanoTime());
      int trapSerial = combat.baseSerial(0);
      esc.questNpc(trapSerial, "Pop_Trap_WyukiaCheck2");
      combat.noteFrame(
          esc,
          0,
          0xF704,
          StageCombatState.buildCreatePopInfoNpc(0, trapSerial, esc.playerSerial(), 100, 100));
      esc.combatMonsterHp(trapSerial, 0);
      combat.onMonsterDeath(esc, trapSerial);
      esc.stageRoom().metrics().hitTaken(true);
      check(
          esc.stageRoom().waves().hardFailure(esc) == StageWaveEngine.Reason.PROTECTED_ACTOR,
          "destroyed defended object must report PROTECTED_ACTOR");
      int histBeforeProt = countReviveHistory(db, 1);
      int[] stonesBeforeProt = readStones(db, 1);
      ReviveSync.handle(ctx, esc, reviveRequestBody("ReviveHero"));
      check(esc.combatPlayerHp() == 0.0, "PROTECTED_ACTOR intercept must keep HP at 0");
      check(countReviveHistory(db, 1) == histBeforeProt, "PROTECTED_ACTOR must not debit");
      int[] stonesAfterProt = readStones(db, 1);
      check(
          stonesAfterProt[0] == stonesBeforeProt[0] && stonesAfterProt[1] == stonesBeforeProt[1],
          "PROTECTED_ACTOR must not consume stones");
      check(hasSystemNotice(channel, "当前副本已失败，无法复活。"), "PROTECTED_ACTOR must send notice");
      check(beforeStones[0] >= stonesAfterProt[0], "sanity stone check");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyExemptPaths(GameContext ctx, Database db) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      // 1. Normal stage (fatalPlayerDeaths == 0)
      Session normal = prepareDeadSession(channel, "NormalStage", "Sector01", "run-normal");
      normal.stageRoom().waves().bind(normal, ctx.stageInfos().catalog(), System.nanoTime());
      normal.stageRoom().metrics().hitTaken(true);
      ReviveSync.handle(ctx, normal, reviveRequestBody("ReviveHero"));
      check(normal.combatPlayerHp() > 0.0, "normal stage must revive");
      check(P12CombatReports.stateOf(normal).rebirthAuthorized, "normal stage authorizes rebirth");

      // 2. Below fatal limit (Guild02_TwoDeaths: fatalPlayerDeaths == 2, deathCount == 1)
      Session below = prepareDeadSession(channel, "Guild02_TwoDeaths", "Sector01", "run-below");
      below.stageRoom().waves().bind(below, ctx.stageInfos().catalog(), System.nanoTime());
      below.stageRoom().metrics().hitTaken(true);
      check(
          below.stageRoom().waves().hardFailure(below) == StageWaveEngine.Reason.READY,
          "deathCount < fatalPlayerDeaths must return READY");
      ReviveSync.handle(ctx, below, reviveRequestBody("ReviveHero"));
      check(below.combatPlayerHp() > 0.0, "below fatal limit must revive");

      // 3. Chaos Tower exemption even if stageId has fatalPlayerDeaths == 1
      Session tower = prepareDeadSession(channel, "Guild02_St03", "Sector01", "run-tower");
      installDummyTower(tower);
      tower.stageRoom().metrics().hitTaken(true);
      check(
          tower.stageRoom().waves().hardFailure(tower) == StageWaveEngine.Reason.READY,
          "Chaos Tower must return READY from hardFailure");
      ReviveSync.handle(ctx, tower, reviveRequestBody("ReviveHero"));
      check(tower.combatPlayerHp() > 0.0, "Chaos Tower must be exempt and revive");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPublishReviveSuccessSingleAuthorizeCall() throws Exception {
    Path source =
        Path.of("server-source/src/main/java/org/jfzr/game/ReviveSync.java");
    String text = Files.readString(source);
    int idx = text.indexOf("private static void publishReviveSuccess(");
    check(idx > 0, "publishReviveSuccess method must exist");
    String body = text.substring(idx);
    int count = 0;
    int from = 0;
    String needle = "P12CombatReports.authorizeRebirth(";
    while ((from = body.indexOf(needle, from)) >= 0) {
      count++;
      from += needle.length();
    }
    check(count == 1, "publishReviveSuccess must call P12CombatReports.authorizeRebirth once, got " + count);
  }

  private static void verifyLazyDailyRefreshAndClockGuards() throws Exception {
    Path dir = Files.createTempDirectory("revive-daily-refresh-");
    try {
      // 1. Stale business day -> refresh to DAILY_REVIVE (3) and consume DAILY, paid untouched
      try (Database db = new Database(dir.resolve("stale.db").toString(), SoloBalance.VANILLA)) {
        seedFullReviveCharacter(db, 1, 0, 5, "2026-12-27", "2026-12-27 10:00:00");
        ReviveDao dao = new ReviveDao(db);
        ReviveDao.Receipt receipt = dao.claim(1, "run-1", 1, LocalDate.of(2026, 12, 28));
        check(
            receipt.equals(new ReviveDao.Receipt(true, 0, DailyGrants.DAILY_REVIVE - 1, 5)),
            "stale day must refresh to 3 and debit 1 daily, got " + receipt);
        check("2026-12-28".equals(readDailyDate(db, 1)), "revive_daily_date must update to 2026-12-28");
        int[] stones = readStones(db, 1);
        check(stones[0] == 2 && stones[1] == 5, "DB stones must be daily=2, owned=5");

        // 2. Same day -> no reset
        ReviveDao.Receipt sameDay = dao.claim(1, "run-1", 2, LocalDate.of(2026, 12, 28));
        check(
            sameDay.equals(new ReviveDao.Receipt(true, 0, 1, 5)),
            "same day must not reset daily quota, got " + sameDay);

        // 3. Clock rollback -> no reset
        ReviveDao.Receipt rollback = dao.claim(1, "run-1", 3, LocalDate.of(2026, 12, 27));
        check(
            rollback.equals(new ReviveDao.Receipt(true, 0, 0, 5)),
            "clock rollback must not reset daily quota, got " + rollback);
        check(
            "2026-12-28".equals(readDailyDate(db, 1)),
            "clock rollback must preserve newer revive_daily_date");

        // 4. Duplicate death_ordinal on stale day -> ROLLBACK must revert lazy refresh
        seedFullReviveCharacter(db, 2, 0, 5, "2026-12-27", "2026-12-27 10:00:00");
        insertHistory(db, 2, "run-dup", 1, "DAILY");
        ReviveDao.Receipt dup = dao.claim(2, "run-dup", 1, LocalDate.of(2026, 12, 28));
        check(!dup.allowed(), "duplicate death_ordinal must be rejected");
        check(
            "2026-12-27".equals(readDailyDate(db, 2)),
            "duplicate ROLLBACK must revert revive_daily_date");
        int[] dupStones = readStones(db, 2);
        check(
            dupStones[0] == 0 && dupStones[1] == 5,
            "duplicate ROLLBACK must revert revive_stone_daily to 0");

        // 5. Newer daily_time prevents double refresh when revive_daily_date lags
        seedFullReviveCharacter(db, 3, 1, 5, "2026-12-27", "2026-12-28 06:00:00");
        ReviveDao.Receipt newerLegacy = dao.claim(3, "run-3", 1, LocalDate.of(2026, 12, 28));
        check(
            newerLegacy.equals(new ReviveDao.Receipt(true, 0, 0, 5)),
            "newer daily_time must prevent double refresh, got " + newerLegacy);

        // 6. Uninitialized NULL markers -> conservative skip (no refresh)
        seedFullReviveCharacter(db, 4, 0, 5, null, null);
        ReviveDao.Receipt uninit = dao.claim(4, "run-4", 1, LocalDate.of(2026, 12, 28));
        check(
            uninit.equals(new ReviveDao.Receipt(true, 0, 0, 4)),
            "NULL markers must not auto-refresh, got " + uninit);
        check(readDailyDate(db, 4) == null, "NULL revive_daily_date must remain NULL");
      }

      // 7. Solo mode RUN_ALLOWANCE also commits lazy daily refresh to 3
      SoloBalance soloEnabled = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
      try (Database soloDb = new Database(dir.resolve("solo.db").toString(), soloEnabled)) {
        seedFullReviveCharacter(soloDb, 1, 0, 5, "2026-12-27", "2026-12-27 10:00:00");
        ReviveDao.Receipt soloReceipt =
            new ReviveDao(soloDb).claim(1, "run-solo", 1, LocalDate.of(2026, 12, 28));
        check(
            soloReceipt.equals(new ReviveDao.Receipt(true, 1, DailyGrants.DAILY_REVIVE, 5)),
            "RUN_ALLOWANCE must commit lazy daily refresh to 3, got " + soloReceipt);
        check("2026-12-28".equals(readDailyDate(soloDb, 1)), "RUN_ALLOWANCE must update revive_daily_date");
        int[] soloStones = readStones(soloDb, 1);
        check(
            soloStones[0] == DailyGrants.DAILY_REVIVE && soloStones[1] == 5,
            "RUN_ALLOWANCE DB must persist daily=3, owned=5");
      }

      // 8. Minimal-schema fixture without revive_daily_date column must not fail
      try (Database minDb = new Database(dir.resolve("minimal.db").toString(), SoloBalance.VANILLA)) {
        try (Connection c = minDb.open(); Statement s = c.createStatement()) {
          s.execute(
              "CREATE TABLE game_character(id INTEGER PRIMARY KEY, revive_stone INTEGER, revive_stone_daily INTEGER)");
          s.execute(
              "CREATE TABLE solo_revive_history(character_id INTEGER, run_id TEXT, death_ordinal INTEGER, source TEXT, PRIMARY KEY(character_id, run_id, death_ordinal))");
          s.execute("INSERT INTO game_character VALUES(1, 5, 1)");
        }
        ReviveDao.Receipt minimal =
            new ReviveDao(minDb).claim(1, "run-min", 1, LocalDate.of(2026, 12, 28));
        check(
            minimal.equals(new ReviveDao.Receipt(true, 0, 0, 5)),
            "minimal schema fixture must work without revive_daily_date, got " + minimal);
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static Session prepareDeadSession(
      EmbeddedChannel channel, String stageId, String sectorId, String runId) {
    Session session = new Session("revive-guard", channel, Stage.GAME);
    session.characterId(1);
    session.account("revive_acc");
    session.villageEntry(false);
    session.currentStage(stageId);
    session.combatSector(sectorId);
    session.dungeonRunId(runId);
    session.dungeonDifficulty(0);
    session.playerSerial(711);
    byte[] actor = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(711).array();
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, actor);
    session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "revive-guard-test"));
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(0.0);
    return session;
  }

  private static boolean hasSystemNotice(EmbeddedChannel channel, String expectedMessage) {
    byte[] expected = RoleListBuilder.wstr(expectedMessage);
    boolean found = false;
    Object obj;
    while ((obj = channel.readOutbound()) != null) {
      if (obj instanceof Packet p
          && p.opcode() == 3695
          && java.util.Arrays.equals(p.body(), expected)) {
        found = true;
      } else if (obj instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() == 6 + expected.length && buf.getUnsignedShortLE(4) == 3695) {
            byte[] body = new byte[expected.length];
            buf.getBytes(6, body);
            if (java.util.Arrays.equals(body, expected)) {
              found = true;
            }
          }
        } finally {
          buf.release();
        }
      }
    }
    return found;
  }

  private static void installDummyTower(Session session) throws Exception {
    var ctor = ChaosTower.class.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    var plan = new ChaosTower.Plan(1, List.of(), Map.of(), null, Map.of());
    ChaosTower tower = (ChaosTower) ctor.newInstance(List.of(), List.of(), 1, plan);
    session.stageRoom().combat().tower(tower);
  }

  private static byte[] reviveRequestBody(String targetName) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(targetName))
        .u8(1)
        .u8(0)
        .u8(0)
        .toByteArray();
  }

  private static GameContext newContext(Path resources, Path dbPath, Database db) throws Exception {
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331,
            dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
            "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
            SoloBalance.VANILLA);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void writeSyntheticStageResources(Path resources) throws Exception {
    copyDirectory(Path.of("resource-minimal/Common/Script"), resources.resolve("Common/Script"));
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(
        dbDir.resolve("Stage/Guild02_St03.xml"),
        stageXml("Guild02_St03", "<FailConditions><item><Type value=\"PLAYER_DIE\"/><Count value=\"1\"/></item></FailConditions>"));
    Files.writeString(
        dbDir.resolve("Stage/Guild02_TwoDeaths.xml"),
        stageXml("Guild02_TwoDeaths", "<FailConditions><item><Type value=\"PLAYER_DIE\"/><Count value=\"2\"/></item></FailConditions>"));
    Files.writeString(
        dbDir.resolve("Stage/Wb01_St04.xml"),
        stageXml(
            "Wb01_St04",
            "<FailConditions><item><Type value=\"SECTOR_TIME\"/><SectorFailDateTime>"
                + "<item><key value=\"Sector01\"/><value><Minute value=\"1\"/><Second value=\"0\"/></value></item>"
                + "</SectorFailDateTime></item></FailConditions>"));
    Files.writeString(
        dbDir.resolve("Stage/Pop_Weekly_St04a_35.xml"),
        stageXml(
            "Pop_Weekly_St04a_35",
            "<FailConditions><item><Type value=\"NPC_DIE\"/><Count value=\"1\"/><Params>"
                + "<item><key value=\"Npc\"/><value value=\"Pop_Trap_WyukiaCheck2\"/></item>"
                + "</Params></item></FailConditions>"));
    Files.writeString(dbDir.resolve("Stage/NormalStage.xml"), stageXml("NormalStage", ""));
    Files.writeString(
        dbDir.resolve("Stage/StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item></StageDifficultySettings></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList>"
            + "<item type=\"resource\" value=\"/Database/Stage/Guild02_St03.xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Stage/Guild02_TwoDeaths.xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Stage/Wb01_St04.xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Stage/Pop_Weekly_St04a_35.xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Stage/NormalStage.xml\"/>"
            + "</StageList></allm>");
    Files.writeString(
        dbDir.resolve("NpcList/TestNpcs.xml"),
        "<allm><Npc>"
            + "<item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "<item><Id value=\"Pop_Trap_WyukiaCheck2\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "</Npc></allm>");
  }

  private static String stageXml(String id, String failConditions) {
    return "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
        + "<Id value=\"" + id + "\"/><StageType value=\"STAGE\"/><StartingSectorId value=\"Sector01\"/>"
        + "<StartingPosition value=\"(0,0)\"/><Level value=\"1\"/>"
        + failConditions
        + "<Sectors><item type=\"Apple::Sdb::Sector\">"
        + "<Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/><SectorCenterPosition value=\"(0,0,0)\"/>"
        + "<PopInfos><item type=\"Apple::Sdb::SectorInfo::PopInfo\">"
        + "<NpcId value=\"TestMob\"/><Position value=\"(2,0)\"/><Direction value=\"(0,0,1)\"/>"
        + "</item></PopInfos>"
        + "</item></Sectors></item></Stage></allm>";
  }

  private static void seedStageAndCharacterDb(Database db) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseStatusId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      s.execute(
          "INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES"
              + " ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
              + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      s.execute("INSERT OR REPLACE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(20, 500.0)");
      s.execute("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, 1, 'WARRIOR', 'Strength')");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_daily_date TEXT");
      s.execute("INSERT INTO account(id,login,password_hash,publisher) VALUES(1,'revive_acc','h','t')");
      s.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,revive_stone_daily,revive_stone,revive_daily_date)"
              + " VALUES(1,1,0,'ReviveHero',1,20,10,10,'2026-12-28')");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
      s.execute("INSERT INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT INTO Npc VALUES(2,'','Pop_Trap_WyukiaCheck2','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0),('Pop_Trap_WyukiaCheck2',0,100,1.0,0.0)");
    }
  }

  private static void seedFullReviveCharacter(
      Database db, long id, int daily, int owned, String dailyDate, String dailyTime)
      throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, revive_stone INTEGER NOT NULL DEFAULT 0,"
              + " revive_stone_daily INTEGER NOT NULL DEFAULT 0,"
              + " revive_daily_date TEXT, daily_time TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS solo_revive_history("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL,"
              + " death_ordinal INTEGER NOT NULL, source TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, run_id, death_ordinal))");
    }
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT OR REPLACE INTO game_character(id,revive_stone_daily,revive_stone,revive_daily_date,daily_time)"
                    + " VALUES(?,?,?,?,?)")) {
      ps.setLong(1, id);
      ps.setInt(2, daily);
      ps.setInt(3, owned);
      ps.setString(4, dailyDate);
      ps.setString(5, dailyTime);
      ps.executeUpdate();
    }
  }

  private static void insertHistory(
      Database db, long id, String run, long death, String source) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO solo_revive_history(character_id,run_id,death_ordinal,source) VALUES(?,?,?,?)")) {
      ps.setLong(1, id);
      ps.setString(2, run);
      ps.setLong(3, death);
      ps.setString(4, source);
      ps.executeUpdate();
    }
  }

  private static int countReviveHistory(Database db, long id) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT count(*) FROM solo_revive_history WHERE character_id=?")) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int[] readStones(Database db, long id) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT revive_stone_daily, revive_stone FROM game_character WHERE id=?")) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character missing id=" + id);
        return new int[] {rs.getInt(1), rs.getInt(2)};
      }
    }
  }

  private static String readDailyDate(Database db, long id) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT revive_daily_date FROM game_character WHERE id=?")) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character missing id=" + id);
        return rs.getString(1);
      }
    }
  }

  private static void copyDirectory(Path src, Path dst) throws Exception {
    try (var walk = Files.walk(src)) {
      for (Path p : walk.toList()) {
        Path target = dst.resolve(src.relativize(p));
        if (Files.isDirectory(p)) {
          Files.createDirectories(target);
        } else {
          Files.createDirectories(target.getParent());
          Files.copy(p, target);
        }
      }
    }
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      List<Path> paths = new ArrayList<>();
      walk.sorted(Comparator.reverseOrder()).forEach(paths::add);
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    } catch (Exception ignored) {
    }
  }
}
