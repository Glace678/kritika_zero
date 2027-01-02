/* 【模块职责】隔离临时 SQLite 库回归验证 TutorialProgressSync.evaluateReturnVillage() 回城门禁。
 * 【上游入口与下游输出】独立 main 入口构造最小 GameContext 与 Session，调用 TutorialProgressSync.evaluateReturnVillage()。
 * 【线程模型与不变量】仅操作临时目录与隔离数据库，恢复 jfzr.entryRoute 系统属性并在结束时清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整教程回城门禁或 legacy-non-tutorial 判定后运行本回归与 TutorialReportLimitRegression。
 */

package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TutorialReturnVillageGateRegression {
  private static final String TUTORIAL_STAGE = "Ep01Stage01";
  private static final String NON_TUTORIAL_STAGE = "Ep01Stage02";
  private static final String VILLAGE_STAGE = "Ep01Village01";

  private TutorialReturnVillageGateRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("tutorial-return-gate-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchema(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      prepareRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = new GameContext(config, db, view)) {
        seedStageAccessDefaults(ctx);
        verifyNewCharacterBlockedWithoutEnterCount(ctx);
        verifyMissingProgressRowBlocked(ctx);
        verifyLegacyCharacterAllowedWithEnterCount(ctx);
        verifyClearedInDbAllowed(ctx);
        verifySettledInSessionAllowed(ctx);
        verifyVillageOverrideAllowed(ctx);
        verifyAlreadyDoneAndAlreadyInVillage(ctx);
        verifyEvaluateStageAccessMatrix(ctx);
        verifyDungeonEntryAndCrossStageBlockedForNewbie(ctx);
        verifyDungeonEntryAndCrossStageAllowedForExemptRoles(ctx);
      }
      System.out.println("TutorialReturnVillageGateRegression OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void verifyNewCharacterBlockedWithoutEnterCount(GameContext ctx) throws Exception {
    long charId = 101L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 2);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(!gate.allowed(), "enterCount=0 新角色在非教程关不应放行回城");
      check(!gate.completeTutorial(), "被拦截回城不应置位 completeTutorial");
      check(
          "tutorial-incomplete".equals(gate.reason()),
          "期望 reason=tutorial-incomplete，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMissingProgressRowBlocked(GameContext ctx) {
    long charId = 102L;
    CharacterDao.Character character = sampleCharacter(charId, 2);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(!gate.allowed(), "无 character_progress 记录的新角色不应放行回城");
      check(!gate.completeTutorial(), "无记录拦截不应置位 completeTutorial");
      check(
          "tutorial-incomplete".equals(gate.reason()),
          "期望 reason=tutorial-incomplete，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLegacyCharacterAllowedWithEnterCount(GameContext ctx) throws Exception {
    long charId = 103L;
    seedProgress(ctx, charId, 1, 0, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 2);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(gate.allowed(), "存在历史进城记录的老角色在非教程关应放行回城");
      check(!gate.completeTutorial(), "legacy-non-tutorial 不应由门禁置位 completeTutorial");
      check(
          "legacy-non-tutorial".equals(gate.reason()),
          "期望 reason=legacy-non-tutorial，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyClearedInDbAllowed(GameContext ctx) throws Exception {
    long charId = 104L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE);
    seedStageClear(ctx, charId, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 1);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(gate.allowed(), "数据库已通关教程关的角色应放行回城");
      check(gate.completeTutorial(), "clearedInDb 应置位 completeTutorial");
      check(
          "tutorial-cleared".equals(gate.reason()),
          "期望 reason=tutorial-cleared，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void bindMinimalBossSector(Session session, String stageId, String sectorId)
      throws Exception {
    Path dir = Files.createTempDirectory("tutorial-gate-stage-");
    try {
      Path dbDir = dir.resolve("Common/Database");
      Files.createDirectories(dbDir.resolve("Stage"));
      Files.writeString(
          dbDir.resolve("Stage/" + stageId + ".xml"),
          "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
              + "<Id value=\"" + stageId + "\"/><StageType value=\"Normal\"/>"
              + "<StartingSectorId value=\"" + sectorId + "\"/><StartingPosition value=\"(0,0)\"/>"
              + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
              + "<Id value=\"" + sectorId + "\"/><SectorPath value=\"/Test/SBoss\"/>"
              + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
              + "</item></Sectors></item></Stage></allm>");
      Files.writeString(
          dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
              + stageId + ".xml\"/></StageList></allm>");
      var catalog = org.jfzr.world.stage.UniversalStageCatalog.load(dir);
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifySettledInSessionAllowed(GameContext ctx) throws Exception {
    long charId = 105L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 1);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, TUTORIAL_STAGE, false);
      session.playerSerial(1050);
      session.dungeonRunId("run-tutorial-settled-105");
      session.stageRoom().combat().setCurrentSector(session, "Sector_Boss");
      session.combatBossSector(true);
      bindMinimalBossSector(session, TUTORIAL_STAGE, "Sector_Boss");
      session.stageRoom().combat().setBossSerial(9001);
      session.stageRoom().combat().onMonsterDeath(session, 9001);
      check(
          session.stageRoom().combat().settlementDone(),
          "测试前置：领主死亡后应标记本次会话已完成结算");
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(gate.allowed(), "会话内已结算教程关的角色应放行回城");
      check(gate.completeTutorial(), "settledInSession 应置位 completeTutorial");
      check(
          "tutorial-cleared".equals(gate.reason()),
          "期望 reason=tutorial-cleared，实际=" + gate.reason());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyVillageOverrideAllowed(GameContext ctx) throws Exception {
    long charId = 106L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE);
    CharacterDao.Character character = sampleCharacter(charId, 2);
    String previous = System.getProperty("jfzr.entryRoute");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      System.setProperty("jfzr.entryRoute", "village");
      Session session = buildSession(channel, charId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate gate =
          TutorialProgressSync.evaluateReturnVillage(ctx, session, character);
      check(gate.allowed(), "jfzr.entryRoute=village 应放行回城");
      check(gate.completeTutorial(), "village-override 应置位 completeTutorial");
      check(
          "village-override".equals(gate.reason()),
          "期望 reason=village-override，实际=" + gate.reason());
    } finally {
      restoreProperty("jfzr.entryRoute", previous);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAlreadyDoneAndAlreadyInVillage(GameContext ctx) throws Exception {
    long doneCharId = 107L;
    seedProgress(ctx, doneCharId, 0, 1, TUTORIAL_STAGE);
    long villageCharId = 108L;
    seedProgress(ctx, villageCharId, 0, 0, TUTORIAL_STAGE);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session doneSession = buildSession(channel, doneCharId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate doneGate =
          TutorialProgressSync.evaluateReturnVillage(
              ctx, doneSession, sampleCharacter(doneCharId, 2));
      check(
          doneGate.allowed() && "already-done".equals(doneGate.reason()),
          "tutorial_done=1 应返回 already-done");

      Session villageSession = buildSession(channel, villageCharId, VILLAGE_STAGE, true);
      TutorialProgressSync.ReturnGate villageGate =
          TutorialProgressSync.evaluateReturnVillage(
              ctx, villageSession, sampleCharacter(villageCharId, 1));
      check(
          villageGate.allowed() && "already-in-village".equals(villageGate.reason()),
          "已在主城会话应返回 already-in-village");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyEvaluateStageAccessMatrix(GameContext ctx) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    String previous = System.getProperty("jfzr.entryRoute");
    try {
      Session nullSession = buildSession(channel, 0L, TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate nullGate =
          TutorialProgressSync.evaluateStageAccess(ctx, nullSession, null, NON_TUTORIAL_STAGE, false);
      check(
          !nullGate.allowed() && !nullGate.completeTutorial() && "no-character".equals(nullGate.reason()),
          "character==null 必须 fail-closed 返回 no-character，实际=" + nullGate);

      long newbieId = 201L;
      seedProgress(ctx, newbieId, 0, 0, TUTORIAL_STAGE, 1);
      CharacterDao.Character newbie = sampleCharacter(newbieId, 1);
      Session newbieSession = buildSession(channel, newbieId, TUTORIAL_STAGE, false);

      TutorialProgressSync.ReturnGate selfGate =
          TutorialProgressSync.evaluateStageAccess(ctx, newbieSession, newbie, TUTORIAL_STAGE, false);
      check(
          selfGate.allowed() && !selfGate.completeTutorial() && "tutorial-stage-self".equals(selfGate.reason()),
          "教程内同关重开应返回 tutorial-stage-self，实际=" + selfGate);

      TutorialProgressSync.ReturnGate selfAsVillageGate =
          TutorialProgressSync.evaluateStageAccess(ctx, newbieSession, newbie, TUTORIAL_STAGE, true);
      check(
          !selfAsVillageGate.allowed() && "tutorial-incomplete".equals(selfAsVillageGate.reason()),
          "toVillage=true 时不得命中 tutorial-stage-self，实际=" + selfAsVillageGate);

      TutorialProgressSync.ReturnGate nonTutorialGate =
          TutorialProgressSync.evaluateStageAccess(ctx, newbieSession, newbie, NON_TUTORIAL_STAGE, false);
      check(
          !nonTutorialGate.allowed() && "tutorial-incomplete".equals(nonTutorialGate.reason()),
          "未通关新手进非教程副本应返回 tutorial-incomplete，实际=" + nonTutorialGate);

      TutorialProgressSync.ReturnGate villageGate =
          TutorialProgressSync.evaluateStageAccess(ctx, newbieSession, newbie, VILLAGE_STAGE, true);
      check(
          !villageGate.allowed() && "tutorial-incomplete".equals(villageGate.reason()),
          "未通关新手跨图进城镇应返回 tutorial-incomplete，实际=" + villageGate);

      // village-override
      System.setProperty("jfzr.entryRoute", "village");
      TutorialProgressSync.ReturnGate overrideStageGate =
          TutorialProgressSync.evaluateStageAccess(ctx, newbieSession, newbie, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate overrideVillageGate =
          TutorialProgressSync.evaluateStageAccess(ctx, newbieSession, newbie, VILLAGE_STAGE, true);
      check(
          overrideStageGate.allowed() && "village-override".equals(overrideStageGate.reason()),
          "village 覆盖应放行非教程副本，实际=" + overrideStageGate);
      check(
          overrideVillageGate.allowed() && "village-override".equals(overrideVillageGate.reason()),
          "village 覆盖应放行城镇，实际=" + overrideVillageGate);
      restoreProperty("jfzr.entryRoute", previous);

      // already-done
      long doneId = 202L;
      seedProgress(ctx, doneId, 0, 1, TUTORIAL_STAGE, 1);
      Session doneSession = buildSession(channel, doneId, TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate doneGate =
          TutorialProgressSync.evaluateStageAccess(
              ctx, doneSession, sampleCharacter(doneId, 1), NON_TUTORIAL_STAGE, false);
      check(
          doneGate.allowed() && "already-done".equals(doneGate.reason()),
          "tutorial_done=1 应返回 already-done，实际=" + doneGate);

      // tutorial-cleared (DB)
      long dbClearedId = 203L;
      seedProgress(ctx, dbClearedId, 0, 0, TUTORIAL_STAGE, 1);
      seedStageClear(ctx, dbClearedId, TUTORIAL_STAGE);
      Session dbClearedSession = buildSession(channel, dbClearedId, TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate dbClearedGate =
          TutorialProgressSync.evaluateStageAccess(
              ctx, dbClearedSession, sampleCharacter(dbClearedId, 1), NON_TUTORIAL_STAGE, false);
      check(
          dbClearedGate.allowed() && "tutorial-cleared".equals(dbClearedGate.reason()),
          "DB 已有教程关通关记录应返回 tutorial-cleared，实际=" + dbClearedGate);

      // tutorial-cleared (in-session settlement)
      long settledId = 204L;
      seedProgress(ctx, settledId, 0, 0, TUTORIAL_STAGE, 1);
      Session settledSession = buildSession(channel, settledId, TUTORIAL_STAGE, false);
      settledSession.playerSerial(2040);
      settledSession.dungeonRunId("run-tutorial-settled-204");
      settledSession.stageRoom().combat().setCurrentSector(settledSession, "Sector_Boss");
      settledSession.combatBossSector(true);
      bindMinimalBossSector(settledSession, TUTORIAL_STAGE, "Sector_Boss");
      settledSession.stageRoom().combat().setBossSerial(9002);
      settledSession.stageRoom().combat().onMonsterDeath(settledSession, 9002);
      TutorialProgressSync.ReturnGate settledGate =
          TutorialProgressSync.evaluateStageAccess(
              ctx, settledSession, sampleCharacter(settledId, 1), VILLAGE_STAGE, true);
      check(
          settledGate.allowed() && "tutorial-cleared".equals(settledGate.reason()),
          "本局已结算教程关应返回 tutorial-cleared，实际=" + settledGate);

      // already-in-village
      Session inVillageSession = buildSession(channel, newbieId, VILLAGE_STAGE, true);
      TutorialProgressSync.ReturnGate inVillageGate =
          TutorialProgressSync.evaluateStageAccess(
              ctx, inVillageSession, newbie, NON_TUTORIAL_STAGE, false);
      check(
          inVillageGate.allowed() && "already-in-village".equals(inVillageGate.reason()),
          "城镇会话内进普通副本应返回 already-in-village，实际=" + inVillageGate);

      // legacy-non-tutorial
      long legacyId = 205L;
      seedProgress(ctx, legacyId, 1, 0, TUTORIAL_STAGE, 2);
      Session legacySession = buildSession(channel, legacyId, NON_TUTORIAL_STAGE, false);
      TutorialProgressSync.ReturnGate legacyGate =
          TutorialProgressSync.evaluateStageAccess(
              ctx, legacySession, sampleCharacter(legacyId, 2), NON_TUTORIAL_STAGE, false);
      check(
          legacyGate.allowed() && "legacy-non-tutorial".equals(legacyGate.reason()),
          "存量老角色应返回 legacy-non-tutorial，实际=" + legacyGate);
    } finally {
      restoreProperty("jfzr.entryRoute", previous);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDungeonEntryAndCrossStageBlockedForNewbie(GameContext ctx)
      throws Exception {
    long charId = 210L;
    seedProgress(ctx, charId, 0, 0, TUTORIAL_STAGE, 1);
    ctx.stageLicenses().refresh(charId);
    check(
        ctx.stageLicenses().allowed(charId, NON_TUTORIAL_STAGE, "NORMAL"),
        "测试前置：level_unlock=true 下 1 级角色应已获 Ep01Stage02 许可");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildSession(channel, charId, TUTORIAL_STAGE, false);
      AtomicBoolean beforeDebitCalled = new AtomicBoolean(false);
      AtomicBoolean beforeCommitCalled = new AtomicBoolean(false);
      AtomicBoolean acceptedCalled = new AtomicBoolean(false);

      // 1. 0xD20F -> Ep01Stage02 (restart=false) must be rejected with 1293 flag 15.
      var deniedNormal =
          DungeonEntry.authorize(
              ctx,
              session,
              stageRequest(NON_TUTORIAL_STAGE, false),
              () -> beforeDebitCalled.set(true),
              (conn, entryRecorded) -> beforeCommitCalled.set(true),
              frame -> acceptedCalled.set(true));
      check(deniedNormal == null, "未通关教程新手 0xD20F 进入普通副本必须返回 null");
      check(!beforeDebitCalled.get(), "被教程门控拦截时不得调用 beforeDebit");
      check(!beforeCommitCalled.get(), "被教程门控拦截时不得调用 beforeCommit");
      check(!acceptedCalled.get(), "被教程门控拦截时不得调用 accepted");
      assertRejectedWithBlockStage(channel, "0xD20F(restart=false)");
      check(
          TUTORIAL_STAGE.equals(session.currentStage()) && !session.villageEntry(),
          "被拒绝后会话必须停留在原教程关且 villageEntry=false");

      // 2. 0xD20F -> Ep01Stage02 (restart=true) must still be rejected (anti restart-spoof).
      var deniedSpoofRestart =
          DungeonEntry.authorize(ctx, session, stageRequest(NON_TUTORIAL_STAGE, true));
      check(deniedSpoofRestart == null, "伪造 restart=true 跳非教程关必须返回 null");
      assertRejectedWithBlockStage(channel, "0xD20F(restart=true)");

      // 3. 0xD20F -> Ep01Stage01 (own tutorial stage restart) must be allowed.
      var allowedSelfRestart =
          DungeonEntry.authorize(ctx, session, stageRequest(TUTORIAL_STAGE, true));
      check(
          allowedSelfRestart != null && TUTORIAL_STAGE.equals(allowedSelfRestart.id()),
          "教程关内重开自身教程关必须放行");
      drainFrames(channel);

      // 4. allowCrossStage to VILLAGE and non-tutorial STAGE must both return false.
      check(
          !DungeonEntry.allowCrossStage(ctx, session, VILLAGE_STAGE, 1, "NORMAL", true),
          "未通关新手跨图进入城镇必须返回 false");
      check(
          !DungeonEntry.allowCrossStage(ctx, session, NON_TUTORIAL_STAGE, 1, "NORMAL", false),
          "未通关新手跨图进入非教程副本必须返回 false");

      // 5. CrossStageTransfer.useCrossStageLink must abort without mutating enter_count / warp_transition.
      GameHandler handler = new GameHandler(ctx);
      invokeCrossStageTransfer(
          handler,
          session,
          TUTORIAL_STAGE,
          "Sector01",
          "GateToVillage",
          new StageInfoDao.Destination(VILLAGE_STAGE, "Sector01", "GateFromTutorial"));
      check(
          queryInt(ctx, "SELECT enter_count FROM character_progress WHERE character_id=" + charId) == 0,
          "跨图被教程门控拦截后 enter_count 必须保持 0");
      check(
          !session.villageEntry() && TUTORIAL_STAGE.equals(session.currentStage()),
          "跨图被教程门控拦截后 session.villageEntry() 必须保持 false");
      check(
          queryInt(ctx, "SELECT COUNT(*) FROM character_warp_transition WHERE character_id=" + charId)
              == 0,
          "跨图被教程门控拦截后 character_warp_transition 不得新增行");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDungeonEntryAndCrossStageAllowedForExemptRoles(GameContext ctx)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    String previous = System.getProperty("jfzr.entryRoute");
    try {
      // 1. village-override
      long overrideId = 211L;
      seedProgress(ctx, overrideId, 0, 0, TUTORIAL_STAGE, 1);
      ctx.stageLicenses().refresh(overrideId);
      System.setProperty("jfzr.entryRoute", "village");
      Session overrideSession = buildSession(channel, overrideId, TUTORIAL_STAGE, false);
      check(
          DungeonEntry.authorize(ctx, overrideSession, stageRequest(NON_TUTORIAL_STAGE, false)) != null,
          "village 覆盖模式下 DungeonEntry.authorize 应放行普通副本");
      check(
          DungeonEntry.allowCrossStage(ctx, overrideSession, VILLAGE_STAGE, 1, "NORMAL", true),
          "village 覆盖模式下 allowCrossStage 入村应放行");
      restoreProperty("jfzr.entryRoute", previous);

      // 2. tutorial_done=1
      long doneId = 212L;
      seedProgress(ctx, doneId, 0, 1, TUTORIAL_STAGE, 1);
      ctx.stageLicenses().refresh(doneId);
      Session doneSession = buildSession(channel, doneId, TUTORIAL_STAGE, false);
      check(
          DungeonEntry.authorize(ctx, doneSession, stageRequest(NON_TUTORIAL_STAGE, false)) != null,
          "tutorial_done=1 应放行普通副本");
      check(
          DungeonEntry.allowCrossStage(ctx, doneSession, VILLAGE_STAGE, 1, "NORMAL", true),
          "tutorial_done=1 应放行跨图入村");

      // 3. tutorial-cleared (DB)
      long dbClearedId = 213L;
      seedProgress(ctx, dbClearedId, 0, 0, TUTORIAL_STAGE, 1);
      seedStageClear(ctx, dbClearedId, TUTORIAL_STAGE);
      ctx.stageLicenses().refresh(dbClearedId);
      Session dbClearedSession = buildSession(channel, dbClearedId, TUTORIAL_STAGE, false);
      check(
          DungeonEntry.authorize(ctx, dbClearedSession, stageRequest(NON_TUTORIAL_STAGE, false))
              != null,
          "数据库已通关教程关应放行普通副本");
      check(
          DungeonEntry.allowCrossStage(ctx, dbClearedSession, VILLAGE_STAGE, 1, "NORMAL", true),
          "数据库已通关教程关应放行跨图入村");

      // 4. tutorial-cleared (in-session)
      long settledId = 214L;
      seedProgress(ctx, settledId, 0, 0, TUTORIAL_STAGE, 1);
      ctx.stageLicenses().refresh(settledId);
      Session settledSession = buildSession(channel, settledId, TUTORIAL_STAGE, false);
      settledSession.playerSerial(2140);
      settledSession.dungeonRunId("run-tutorial-settled-214");
      settledSession.stageRoom().combat().setCurrentSector(settledSession, "Sector_Boss");
      settledSession.combatBossSector(true);
      bindMinimalBossSector(settledSession, TUTORIAL_STAGE, "Sector_Boss");
      settledSession.stageRoom().combat().setBossSerial(9003);
      settledSession.stageRoom().combat().onMonsterDeath(settledSession, 9003);
      check(
          DungeonEntry.authorize(ctx, settledSession, stageRequest(NON_TUTORIAL_STAGE, false))
              != null,
          "本局已结算教程关应放行普通副本");
      check(
          DungeonEntry.allowCrossStage(ctx, settledSession, VILLAGE_STAGE, 1, "NORMAL", true),
          "本局已结算教程关应放行跨图入村");

      // 5. already-in-village
      long villageId = 215L;
      seedProgress(ctx, villageId, 0, 0, TUTORIAL_STAGE, 1);
      ctx.stageLicenses().refresh(villageId);
      Session villageSession = buildSession(channel, villageId, VILLAGE_STAGE, true);
      check(
          DungeonEntry.authorize(ctx, villageSession, stageRequest(NON_TUTORIAL_STAGE, false))
              != null,
          "城镇内出发应放行普通副本");
      check(
          DungeonEntry.allowCrossStage(ctx, villageSession, NON_TUTORIAL_STAGE, 1, "NORMAL", false),
          "城镇内出发应放行跨图进副本");

      // 6. legacy-non-tutorial
      long legacyId = 216L;
      seedProgress(ctx, legacyId, 1, 0, TUTORIAL_STAGE, 2);
      ctx.stageLicenses().refresh(legacyId);
      Session legacySession = buildSession(channel, legacyId, NON_TUTORIAL_STAGE, false);
      check(
          DungeonEntry.authorize(ctx, legacySession, stageRequest(NON_TUTORIAL_STAGE, false)) != null,
          "存量老角色应放行普通副本");
      check(
          DungeonEntry.allowCrossStage(ctx, legacySession, VILLAGE_STAGE, 1, "NORMAL", true),
          "存量老角色应放行跨图入村");
    } finally {
      restoreProperty("jfzr.entryRoute", previous);
      channel.finishAndReleaseAll();
    }
  }

  private static StartStagePacket.Result stageRequest(String stageId, boolean restart) {
    return new StartStagePacket.Result(
        ItemHash.of(stageId), true, "", 1, restart, false, true, false, 0, 0);
  }

  private static void assertRejectedWithBlockStage(EmbeddedChannel channel, String label) {
    List<byte[]> frames = drainFrames(channel);
    boolean found = false;
    for (byte[] raw : frames) {
      if (raw.length < 10) {
        continue;
      }
      int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
      if (opcode == StageLicenseCodec.FAILED) {
        int n = raw.length;
        int flag =
            (raw[n - 4] & 0xFF)
                | ((raw[n - 3] & 0xFF) << 8)
                | ((raw[n - 2] & 0xFF) << 16)
                | ((raw[n - 1] & 0xFF) << 24);
        check(
            flag == StageLicenseCodec.BLOCK_STAGE,
            label + " 期望 1293 flag=" + StageLicenseCodec.BLOCK_STAGE + "，实际=" + flag);
        found = true;
      }
    }
    check(found, label + " 必须向客户端下发 1293 拒绝包");
  }

  private static List<byte[]> drainFrames(EmbeddedChannel channel) {
    List<byte[]> frames = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          frames.add(bytes);
        } finally {
          buf.release();
        }
      }
    }
    return frames;
  }

  private static void invokeCrossStageTransfer(
      GameHandler handler,
      Session session,
      String fromStage,
      String fromSector,
      String fromGate,
      StageInfoDao.Destination destination)
      throws Exception {
    Class<?> transferClass = Class.forName("org.jfzr.handler.CrossStageTransfer");
    Method useLink =
        transferClass.getDeclaredMethod(
            "useCrossStageLink",
            GameHandler.class,
            Session.class,
            String.class,
            String.class,
            String.class,
            StageInfoDao.Destination.class);
    useLink.setAccessible(true);
    useLink.invoke(null, handler, session, fromStage, fromSector, fromGate, destination);
  }

  private static int queryInt(GameContext ctx, String sql) throws Exception {
    try (Connection conn = ctx.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getInt(1);
    }
  }

  private static Session buildSession(
      EmbeddedChannel channel, long charId, String currentStage, boolean inVillage) {
    Session session = new Session("reg-" + charId, channel, Stage.GAME);
    session.characterId((int) charId);
    session.currentStage(currentStage);
    session.villageEntry(inVillage);
    return session;
  }

  private static CharacterDao.Character sampleCharacter(long charId, int level) {
    return new CharacterDao.Character(
        charId, 1L, 0, "Hero" + charId, 1, level, 0L, 0L, 0L, new int[7], new int[7]);
  }

  private static void seedProgress(
      GameContext ctx, long charId, int enterCount, int tutorialDone, String tutorialStage)
      throws Exception {
    seedProgress(ctx, charId, enterCount, tutorialDone, tutorialStage, 2);
  }

  private static void seedProgress(
      GameContext ctx,
      long charId,
      int enterCount,
      int tutorialDone,
      String tutorialStage,
      int level)
      throws Exception {
    long accountId = ctx.accounts().findOrCreate("tutorial_gate_test_acc_" + charId, "").id();
    try (Connection conn = ctx.database().open()) {
      try (PreparedStatement insertChar =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level)"
                  + " VALUES(?,?,?,?,?,?)")) {
        insertChar.setLong(1, charId);
        insertChar.setLong(2, accountId);
        insertChar.setInt(3, 0);
        insertChar.setString(4, "Hero" + charId);
        insertChar.setInt(5, 1);
        insertChar.setInt(6, level);
        insertChar.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO character_progress"
                  + "(character_id, enter_count, tutorial_done, tutorial_stage, current_village)"
                  + " VALUES(?,?,?,?,?)")) {
        ps.setLong(1, charId);
        ps.setInt(2, enterCount);
        ps.setInt(3, tutorialDone);
        ps.setString(4, tutorialStage);
        ps.setString(5, VILLAGE_STAGE);
        ps.executeUpdate();
      }
    }
  }

  private static void seedStageClear(GameContext ctx, long charId, String stageId)
      throws Exception {
    try (Connection conn = ctx.database().open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_stage_clear"
                    + "(character_id, run_id, stage_id, difficulty, next_difficulty)"
                    + " VALUES(?,?,?,?,?)")) {
      ps.setLong(1, charId);
      ps.setString(2, "run-" + charId);
      ps.setString(3, stageId);
      ps.setString(4, "NORMAL");
      ps.setString(5, "HARD");
      ps.executeUpdate();
    }
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39038, 39036, 39035,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 1.0 + avgMultikill * 1.0; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT,"
              + " DefaultStage TEXT)");
      st.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
              + " Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT,"
              + " MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT,"
              + " IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute(
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");

      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id, DefaultStage) VALUES(1, 1, 'CLASS_01', '"
          + TUTORIAL_STAGE + "')");
      st.execute(
          "INSERT INTO StageInfo(row_id, Id, StageType, MinimumLevelToGetLicense,"
              + " OpenAllDifficultiesByLevelUp, Level, IsStageLevelByPlayer, EnterLevelRange,"
              + " MaxDailyPlayCount, RandomSector_Enable, src_file) VALUES"
              + " (1,'" + VILLAGE_STAGE + "','VILLAGE','1','true','1','false','(1,70)','0','false','v.xml'),"
              + " (2,'" + TUTORIAL_STAGE + "','STAGE','1','true','1','false','(1,70)','0','false','t.xml'),"
              + " (3,'" + NON_TUTORIAL_STAGE + "','STAGE','1','true','1','false','(1,70)','0','false','n.xml')");
      st.execute(
          "INSERT INTO Sector(row_id, _parent_table, _parent_row_id, _ordinal, Id,"
              + " StartingPosition, SectorPath, IsBossSector) VALUES"
              + " (1,'StageInfo','1','0','Sector01','0,0,0','v.sec','false'),"
              + " (2,'StageInfo','2','0','Sector01','0,0,0','t.sec','false'),"
              + " (3,'StageInfo','3','0','Sector01','0,0,0','n.sec','false')");
      st.execute(
          "INSERT INTO PopInfo(row_id, _parent_table, _parent_row_id, _parent_type, _ordinal,"
              + " NpcId, Position, Direction, LocationId, TeamId) VALUES"
              + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
              + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy')");
      st.execute("INSERT INTO WarpGateLinkInfo(row_id, Id) VALUES(1, 'Link_Tutorial_To_Village')");
      st.execute(
          "INSERT INTO WarpGate(row_id, _parent_table, _parent_row_id, StageId, SectorId, WarpGateId) VALUES"
              + " (1,'WarpGateLinkInfo','1','" + TUTORIAL_STAGE + "','Sector01','GateToVillage'),"
              + " (2,'WarpGateLinkInfo','1','" + VILLAGE_STAGE + "','Sector01','GateFromTutorial')");
    }
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_clear("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL,"
              + " difficulty TEXT NOT NULL, next_difficulty TEXT,"
              + " cleared_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(character_id, run_id))");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum("
              + "name TEXT PRIMARY KEY, wire_value INTEGER UNIQUE)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule("
              + "stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_default_license("
              + "class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward("
              + "quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_license("
              + "character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE,"
              + " license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_warp_transition("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " from_stage TEXT, to_stage TEXT, created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)");
    }
  }

  private static void seedStageAccessDefaults(GameContext ctx) throws Exception {
    try (Connection conn = ctx.database().open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty)"
              + " SELECT Id, 'NORMAL' FROM StageInfo");
      st.execute(
          "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
              + " ('stage_license.level_unlock', 'true')");
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
