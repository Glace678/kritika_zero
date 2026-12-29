// 【模块职责】验证退回选角、重拉列表、直接切角、删角驱逐与断线五条路径的统一角色解绑契约。
// 【上游入口与下游输出】使用隔离临时 SQLite 库与 EmbeddedChannel 构造真实 GameContext 与 GameHandler。
// 【线程模型与不变量】所有测试在临时目录执行，绝不读取或修改真实存档，结束后清理临时文件与静态缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增角色生命周期退出点时在此补充离队、战斗缓存与跨角污染断言。

package org.jfzr.handler;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CharacterUnbindAndDeleteRegression {
  private static final String LOGIN = "unbind_tester";
  private static int checks;

  private CharacterUnbindAndDeleteRegression() {}

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("CharacterUnbindAndDeleteRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("character-unbind-regression-");
    Path dbPath = tempDir.resolve("unbind.db");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    System.setProperty("jfzr.resourceRoot", Path.of("resource-minimal").toAbsolutePath().toString());
    System.setProperty("jfzr.frame.mode", "framed");

    try (GameContext ctx = openIsolatedContext(dbPath)) {
      ctx.accounts().findOrCreate(LOGIN, "hash");
      CharacterDao.Character charA =
          ctx.characters().create(LOGIN, 0, "AlphaHero", 1, 10, null, null);
      CharacterDao.Character charB =
          ctx.characters().create(LOGIN, 1, "BetaHero", 1, 12, null, null);
      check(charA != null && charB != null, "seed characters created");
      ctx.progress().recordVillageEnter(charA.id(), "Village_Initial");
      ctx.progress().recordVillageEnter(charB.id(), "Village_Initial");

      GameHandler game = new GameHandler(ctx);
      testReturnToSelectCleanup(ctx, game, charA);
      testListPlayersCleanup(ctx, game, charA);
      testDirectCharacterSwitch(ctx, game, charA, charB);
      testDeleteCleanupAndConcurrentEviction(ctx, game, charA);
      testDisconnectCleanupAndIdempotence(ctx, game, charB);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("CHARACTER_UNBIND_DELETE_OK checks=" + checks);
  }

  private static GameContext openIsolatedContext(Path dbPath) throws Exception {
    ServerConfig config = ServerConfig.load();
    org.jfzr.data.Database db = new org.jfzr.data.Database(dbPath.toString(), config.soloBalance());
    db.applySchema();
    org.jfzr.data.EquipmentMigration.apply(db, config.resourceRoot());
    try (java.sql.Connection conn = db.open();
        java.sql.Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
      st.execute("INSERT OR IGNORE INTO StageInfo(row_id, Id) VALUES(1, 'S1')");
      st.execute(
          "INSERT OR IGNORE INTO Sector(row_id, Id, _parent_table, _parent_row_id, _ordinal)"
              + " VALUES(1, 'Sec1', 'StageInfo', '1', 0)");
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
    }
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, org.jfzr.data.Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session newBoundSession(GameContext ctx, String id, EmbeddedChannel channel) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(LOGIN);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void testReturnToSelectCleanup(
      GameContext ctx, GameHandler game, CharacterDao.Character charA) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "s-return", ch);
    try {
      session.selectCharacter(charA);
      session.currentStage("Village_ReturnTest");
      session.combatSector("Sec1");
      session.villageEntry(true);
      StageWarpPresence.store(
          ctx.database(),
          session,
          new StageSectorRouter.WarpGateState(
              charA.id(), "Village_ReturnTest", "Sec1", "WarpGate1", true, "eff", 1L));
      check(
          StageWarpPresence.active(charA.id(), "Village_ReturnTest", "Sec1") != null,
          "warp presence active before 53506");
      game.partyService.createParty(session, "P1", "R1", 1, "S1", 1, 4, "", true);
      P12CombatReports.ActorReportState report = P12CombatReports.stateOf(session);
      report.dead = true;
      report.deadlyGauge = 77;

      boolean threw = false;
      try {
        org.jfzr.game.SessionSelectionSync.onPacket(
            ctx, session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[] {1, 2}));
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "malformed 53506 throws IllegalArgumentException");
      game.onPacket(session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[] {1, 2}));
      check(session.characterId() == charA.id(), "malformed 53506 does not unbind character");
      check(!game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "malformed 53506 keeps party");

      game.onPacket(session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]));
      check(game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "53506 leaves party");
      check(
          StageWarpPresence.active(charA.id(), "Village_ReturnTest", "Sec1") == null,
          "53506 forgets StageWarpPresence");
      check(session.characterId() == -1, "53506 resets characterId");
      check(session.currentStage() == null, "53506 resets currentStage");
      check(!session.villageEntry(), "53506 resets villageEntry");

      CharacterProgressDao.Progress saved = ctx.progress().find(charA.id());
      check(saved != null && "Village_ReturnTest".equals(saved.currentVillage()),
          "53506 persists village exit");

      P12CombatReports.ActorReportState fresh = P12CombatReports.stateOf(session);
      check(fresh != report && !fresh.dead && fresh.deadlyGauge == 0,
          "53506 clears P12CombatReports state");
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testListPlayersCleanup(
      GameContext ctx, GameHandler game, CharacterDao.Character charA) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "s-list", ch);
    try {
      session.selectCharacter(charA);
      session.currentStage("Stage_ListTest");
      session.combatSector("Sector_ListTest");
      session.combatPlayerHp(42.0);
      game.partyService.createParty(session, "P2", "R1", 1, "S1", 1, 4, "", true);
      P12CombatReports.stateOf(session).dead = true;

      game.onPacket(session, new Packet(OpcodeCatalog.OP_LIST_PLAYERS, new byte[0]));
      check(game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "58300 leaves party");
      check(session.characterId() == -1, "58300 resets characterId");
      check(session.currentStage() == null, "58300 resets currentStage");
      check(session.combatSector() == null, "58300 resets combatSector");
      check(session.combatPlayerHp() == -1.0, "58300 resets combatPlayerHp");
      check(!P12CombatReports.stateOf(session).dead, "58300 clears P12CombatReports state");
      check(!ch.outboundMessages().isEmpty(), "58300 emits role list frames");
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testDirectCharacterSwitch(
      GameContext ctx, GameHandler game, CharacterDao.Character charA, CharacterDao.Character charB) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "s-switch", ch);
    ctx.sessions().claimAccountOwnership(session);
    try {
      session.selectCharacter(charA);
      session.combatPlayerMp(13.5);
      session.currentStage("stage_a");
      session.combatSector("sec_a");
      session.villageEntry(true);
      session.combatPlayerHp(50.0);
      session.playerSerial(77);
      session.identityFrameSent(true);
      session.clearedSectors().add("sec_a");
      game.partyService.createParty(session, "P3", "R1", 1, "S1", 1, 4, "", true);
      P12CombatReports.stateOf(session).deadlyGauge = 88;

      game.onPacket(
          session, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr(charB.name())));
      check(game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "direct switch leaves party");
      check(session.characterId() == charB.id(), "direct switch binds charB");
      check(session.currentStage() == null, "direct switch clears currentStage");
      check(session.combatSector() == null, "direct switch clears combatSector");
      check(!session.villageEntry(), "direct switch clears villageEntry");
      check(session.combatPlayerHp() == -1.0, "direct switch clears combatPlayerHp");
      check(session.playerSerial() == 0, "direct switch clears playerSerial");
      check(!session.identityFrameSent(), "direct switch clears identityFrameSent");
      check(session.clearedSectors().isEmpty(), "direct switch clears clearedSectors");
      check(P12CombatReports.stateOf(session).deadlyGauge == 0, "direct switch clears combat state");

      session.combatPlayerMp(4.0);
      game.onPacket(
          session, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr(charA.name())));
      check(session.characterId() == charA.id(), "switch back binds charA");
      check(session.combatPlayerMp() == 13.5, "A->B->A preserves roleMana memory");
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testDeleteCleanupAndConcurrentEviction(
      GameContext ctx, GameHandler game, CharacterDao.Character charA) {
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    Session session1 = newBoundSession(ctx, "s-del-1", ch1);
    Session session2 = newBoundSession(ctx, "s-del-2", ch2);
    ctx.sessions().claimAccountOwnership(session1);
    try {
      session1.selectCharacter(charA);
      session2.selectCharacter(charA);
      game.partyService.createParty(session2, "P4", "R1", 1, "S1", 1, 4, "", true);
      P12CombatReports.stateOf(session1).dead = true;
      P12CombatReports.stateOf(session2).dead = true;

      game.onPacket(
          session1, new Packet(OpcodeCatalog.OP_DELETE_PLAYER, RoleListBuilder.wstr(charA.name())));
      check(ctx.characters().isDeletePending(LOGIN, charA.name()), "delete marks 72h pending");
      check(session1.characterId() == -1, "delete unbinds same session");
      check(session1.equipmentSnapshot() == null, "delete clears same session equipmentSnapshot");
      check(!P12CombatReports.stateOf(session1).dead, "delete clears same session combat state");
      check(session2.characterId() == -1, "delete unbinds concurrent session");
      check(session2.isRevoked(), "delete revokes concurrent session");
      check(!ch2.isOpen(), "delete closes concurrent channel");
      check(game.partyService.memberIdsOf((int) charA.id()).isEmpty(), "delete removes party member");
      check(!P12CombatReports.stateOf(session2).dead, "delete clears concurrent combat state");
      ch1.outboundMessages().clear();
      SessionGatewayRouter.finishRoleList(game, session1);
      check(session1.equipmentSnapshot() == null, "finishRoleList keeps null equipmentSnapshot");
      check(!ch1.outboundMessages().isEmpty(), "finishRoleList emits dynamic login tail");
      P12CombatReports.clearState(session1);
      P12CombatReports.clearState(session2);
    } finally {
      ctx.sessions().remove(session1);
      ctx.sessions().remove(session2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testDisconnectCleanupAndIdempotence(
      GameContext ctx, GameHandler game, CharacterDao.Character charB) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = newBoundSession(ctx, "s-dc", ch);
    ctx.sessions().claimAccountOwnership(session);
    try {
      session.selectCharacter(charB);
      session.currentStage("Village_Disconnect");
      session.villageEntry(true);
      game.partyService.createParty(session, "P5", "R1", 1, "S1", 1, 4, "", true);
      P12CombatReports.ActorReportState report = P12CombatReports.stateOf(session);
      report.dead = true;

      game.onDisconnect(session);
      check(game.partyService.memberIdsOf((int) charB.id()).isEmpty(), "disconnect leaves party");
      P12CombatReports.ActorReportState fresh = P12CombatReports.stateOf(session);
      check(fresh != report && !fresh.dead, "disconnect clears P12CombatReports state");
      CharacterProgressDao.Progress saved = ctx.progress().find(charB.id());
      check(saved != null && "Village_Disconnect".equals(saved.currentVillage()),
          "disconnect persists village exit");

      game.onDisconnect(session);
      game.onDisconnect(null);
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
