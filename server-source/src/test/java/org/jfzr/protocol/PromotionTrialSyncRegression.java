/* 【模块职责】验证转职试炼召唤按语义键去重、导师免伤身份注册与 0x6D54 安全默认值覆盖。
 * 【上游入口与下游输出】构造隔离临时 SQLite 与 EmbeddedChannel，调用 PromotionTrialSync 并回读 0x6D54。
 * 【线程模型与不变量】单线程内嵌通道与私有临时库；不触碰真实玩家数据或网络监听。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 0x3BB9/0x6D54 协议或去重规则后同步复跑本回归。
 */

package org.jfzr.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PromotionTrialSyncRegression {
  private static final String TRIAL_STAGE = "FixtureTrialStage";
  private static final String MENTOR_NPC = "FixtureMentor";
  private static final String TRAINER_NPC = "FixtureTrainer";
  private static final String TRIAL_QUEST = "FixturePromotion";
  private static final String PRIOR_QUEST = "FixturePriorQuest";
  private static final String BASE_CLASS = "FixtureBase";
  private static final int ELIGIBLE_CHARACTER_ID = 101;
  private static final int INELIGIBLE_CHARACTER_ID = 102;
  private static final int PLAYER_SERIAL = 9001;
  private static final int MASTER_SERIAL = 1001;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("promotion-trial-sync-test-");
    Path dbFile = workDir.resolve("trial-fixture.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", resourceRoot.toString());
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());

    Database db = new Database(dbFile.toString());
    db.applySchema();
    try (GameContext context = constructContext(ServerConfig.load(), db)) {
      seedPromotionMentorRule(context);
      verifyReplayDedupMentorAndDefaults(context);
      verifyNonMentorMasterRejected(context);
      verifyIneligibleSessionsRejected(context);
      verifyActionSanitization(context);
    }
    System.out.println("PROMOTION_TRIAL_SYNC_REGRESSION passed=true");
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedPromotionMentorRule(GameContext context) throws Exception {
    try (var connection = context.database().open();
        var sql = connection.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS Npc("
              + "row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,ClassType TEXT,Rank TEXT,"
              + "Ignorable TEXT,DeltaLevel INT,Level INT,AiScript TEXT,HpGaugeLine TEXT,"
              + "_parent_type TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS npc_vital_default("
              + "npc_id TEXT PRIMARY KEY,hit_counter INT,absolute_hp INT,hp_rate REAL,"
              + "little_hp INT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS promotion_trial_mentor("
              + "stage_id TEXT,npc_id TEXT,trainer_id TEXT,source TEXT,"
              + "PRIMARY KEY(stage_id,npc_id,trainer_id))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,"
              + "IsCreateableClass TEXT,DefaultSkills TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_class_change("
              + "character_id INT,quest_id TEXT,old_class TEXT,new_class TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS promotion_local_npc("
              + "quest_id TEXT,stage_id TEXT,npc_id TEXT,source TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition("
              + "quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO promotion_trial_mentor VALUES('"
              + TRIAL_STAGE
              + "','"
              + MENTOR_NPC
              + "','"
              + TRAINER_NPC
              + "','fixture')");
      seedTrialEligibilityFixtures(sql);
    }
  }

  private static void seedTrialEligibilityFixtures(java.sql.Statement sql) throws Exception {
    sql.execute("INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(10,'trial_sync','')");
    sql.execute(
        "INSERT OR REPLACE INTO ClassInfo VALUES(1,'"
            + BASE_CLASS
            + "','1','"
            + BASE_CLASS
            + "','true','')");
    sql.execute(
        "INSERT OR REPLACE INTO promotion_local_npc VALUES('"
            + TRIAL_QUEST
            + "','"
            + TRIAL_STAGE
            + "','"
            + TRAINER_NPC
            + "','fixture')");
    String ruleXml =
        "<item><AcceptNpc value=\""
            + TRAINER_NPC
            + "\"/><CompleteNpc value=\""
            + TRAINER_NPC
            + "\"/><AcceptCondition><Classes><item value=\""
            + BASE_CLASS
            + "\"/></Classes><PrecedingQuests><item value=\""
            + PRIOR_QUEST
            + "\"/></PrecedingQuests></AcceptCondition><StageIds><item value=\""
            + TRIAL_STAGE
            + "\"/></StageIds></item>";
    sql.execute(
        "INSERT OR REPLACE INTO quest_rule_definition VALUES('"
            + TRIAL_QUEST
            + "','CLASS',15,'"
            + ruleXml
            + "')");
    sql.execute(
        "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
            + " VALUES("
            + ELIGIBLE_CHARACTER_ID
            + ",10,0,'EligibleChar',1,15,0),("
            + INELIGIBLE_CHARACTER_ID
            + ",10,1,'IneligibleChar',1,15,0)");
    sql.execute(
        "INSERT OR REPLACE INTO character_quest(character_id,quest_id,state) VALUES("
            + ELIGIBLE_CHARACTER_ID
            + ",'"
            + TRIAL_QUEST
            + "','ACCEPTED')");
  }

  private static void verifyReplayDedupMentorAndDefaults(GameContext context) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = trialSession(channel, true);
      byte[] firstPayload =
          encodeCreateNpcByClient(
              MASTER_SERIAL, 1, TRAINER_NPC, "PLAYER", 1, 1, 1, 1, 0, "Stand_01");
      PromotionTrialSync.createNpc(context, session, firstPayload);
      List<Packet> firstOut = drainPackets(channel);
      require(firstOut.size() == 1 && firstOut.get(0).opcode() == 27988, "first summon sends 0x6D54");

      NpcSpawnCodec.CreateNpc decoded =
          NpcSpawnCodec.decodeCreateNpc(firstOut.get(0).body()).value();
      int spawnedSerial = decoded.serial();
      assertSafeCreateNpc(decoded, MASTER_SERIAL, 1, "Stand_01");
      require(TRAINER_NPC.equals(session.questNpcId(spawnedSerial)), "questNpc registered");
      require(session.isTrialMentor(spawnedSerial), "phase2 trainer registered as trialMentor");

      double damageResult =
          StageTargetDamage.damageTarget(
              session.stageRoom().combat(), session, spawnedSerial, PLAYER_SERIAL, 250.0);
      require(damageResult == -1.0, "phase2 trialMentor is immune to damage");

      for (int req = 2; req <= 3; req++) {
        byte[] replay =
            encodeCreateNpcByClient(
                MASTER_SERIAL, req, TRAINER_NPC, "PLAYER", 1, 1, 1, 1, 0, "Stand_01");
        PromotionTrialSync.createNpc(context, session, replay);
        require(drainPackets(channel).isEmpty(), "replay request=" + req + " must not emit packet");
      }
      int nextSerial = session.stageRoom().combat().nextWaveSerial();
      require(nextSerial == spawnedSerial + 1, "replays must not consume waveSerial");
      require(session.questNpcId(nextSerial) == null, "replays must not add questNpcs");

      session.resetQuestActors();
      session.questNpc(MASTER_SERIAL, MENTOR_NPC);
      session.trialMentor(MASTER_SERIAL);
      PromotionTrialSync.createNpc(context, session, firstPayload);
      require(drainPackets(channel).size() == 1, "resetQuestActors allows fresh summon on re-entry");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNonMentorMasterRejected(GameContext context) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = trialSession(channel, false);
      int beforeSerial = session.stageRoom().combat().nextWaveSerial();
      byte[] payload =
          encodeCreateNpcByClient(MASTER_SERIAL, 1, TRAINER_NPC, "NPC", 0, 0, 0, 0, 1, "");
      PromotionTrialSync.createNpc(context, session, payload);
      require(drainPackets(channel).isEmpty(), "non-mentor master must be rejected");
      int afterSerial = session.stageRoom().combat().nextWaveSerial();
      require(afterSerial == beforeSerial + 1, "rejected non-mentor must not consume waveSerial");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyIneligibleSessionsRejected(GameContext context) {
    assertRejectedSummon(context, -1, "invalid characterId <= 0");
    assertRejectedSummon(context, INELIGIBLE_CHARACTER_ID, "ineligible character");
  }

  private static void assertRejectedSummon(GameContext context, int characterId, String label) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = trialSession(channel, characterId, true);
      int beforeSerial = session.stageRoom().combat().nextWaveSerial();
      byte[] payload =
          encodeCreateNpcByClient(MASTER_SERIAL, 1, TRAINER_NPC, "NPC", 0, 0, 0, 0, 1, "Stand_01");
      PromotionTrialSync.createNpc(context, session, payload);
      require(drainPackets(channel).isEmpty(), label + " must not emit 0x6D54");
      require(!session.hasQuestNpc(TRAINER_NPC), label + " must not register questNpc");
      int afterSerial = session.stageRoom().combat().nextWaveSerial();
      require(afterSerial == beforeSerial + 1, label + " must not consume waveSerial");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyActionSanitization(GameContext context) {
    String exactLimit = "A".repeat(64);
    String tooLong = "A".repeat(65);
    assertDecodedAction(exactLimit, exactLimit);
    assertDecodedAction(tooLong, "");
    assertDecodedAction("Stand;DROP", "");
    assertDecodedAction("Stand 01", "");
    assertDecodedAction("站立动作", "");
    assertDecodedAction("", "");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = trialSession(channel, true);
      byte[] badActionPayload =
          encodeCreateNpcByClient(MASTER_SERIAL, 7, TRAINER_NPC, "PLAYER", 1, 1, 1, 1, 0, tooLong);
      PromotionTrialSync.createNpc(context, session, badActionPayload);
      List<Packet> emitted = drainPackets(channel);
      require(emitted.size() == 1, "oversized action falls back to empty string");
      NpcSpawnCodec.CreateNpc decoded =
          NpcSpawnCodec.decodeCreateNpc(emitted.get(0).body()).value();
      assertSafeCreateNpc(decoded, MASTER_SERIAL, 7, "");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertDecodedAction(String inputAction, String expectedAction) {
    PromotionTrialSync.Request req =
        new PromotionTrialSync.Request(
            MASTER_SERIAL, 5, TRAINER_NPC, 1.0F, 0.0F, 2.0F, 1.0F, 0.0F, 0.0F, "PLAYER", 1, 1, 1,
            1, 0, inputAction, 0L);
    byte[] built = PromotionTrialSync.build(req, 50001, PLAYER_SERIAL);
    NpcSpawnCodec.CreateNpc decoded = NpcSpawnCodec.decodeCreateNpc(built).value();
    require(expectedAction.equals(decoded.defaultActionId()), "action mismatch for: " + inputAction);
    require("NPC".equals(decoded.teamId()), "team must be NPC");
  }

  private static void assertSafeCreateNpc(
      NpcSpawnCodec.CreateNpc decoded, int master, int request, String expectedAction) {
    require(TRAINER_NPC.equals(decoded.npcId()), "npcId");
    require("NPC".equals(decoded.teamId()), "teamId must be NPC");
    require(expectedAction.equals(decoded.defaultActionId()), "defaultActionId");
    require(decoded.masterSerial() == master, "masterSerial preserved");
    require(decoded.requestSerial() == request, "requestSerial preserved");
    NpcSpawnCodec.Flags flags = decoded.flags();
    require(!flags.dropItemWhenDie(), "dropItemWhenDie must be false");
    require(!flags.giveExpWhenDie(), "giveExpWhenDie must be false");
    require(flags.requestFromClient(), "requestFromClient must be true");
    require(!flags.requestFromPlayer(), "requestFromPlayer must be false");
    require(!flags.controllable(), "controllable must be false");
    require(!flags.stageObject(), "stageObject must be false");
    require(flags.uninfluencedByQuest(), "uninfluencedByQuest must be true");
    require(flags.createByClient(), "createByClient must be true");
  }

  private static Session trialSession(EmbeddedChannel channel, boolean markMentor) {
    return trialSession(channel, ELIGIBLE_CHARACTER_ID, markMentor);
  }

  private static Session trialSession(
      EmbeddedChannel channel, int characterId, boolean markMentor) {
    Session session = new Session("promotion-trial-fixture", channel, Stage.GAME);
    if (characterId > 0) {
      session.characterId(characterId);
    }
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.currentStage(TRIAL_STAGE);
    session.questNpc(MASTER_SERIAL, MENTOR_NPC);
    if (markMentor) {
      session.trialMentor(MASTER_SERIAL);
    }
    return session;
  }

  private static byte[] encodeCreateNpcByClient(
      int master,
      int request,
      String npc,
      String team,
      int controllable,
      int drop,
      int exp,
      int object,
      int unaffected,
      String action) {
    return new PacketWriter()
        .u32(master)
        .u32(request)
        .bytes(RoleListBuilder.wstr(npc))
        .u32(Float.floatToRawIntBits(10.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(20.0F))
        .u32(Float.floatToRawIntBits(1.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .bytes(RoleListBuilder.wstr(team))
        .u8(controllable)
        .u8(drop)
        .u8(exp)
        .u8(object)
        .u8(unaffected)
        .bytes(RoleListBuilder.wstr(action))
        .u32(0)
        .bytes(new byte[3])
        .toByteArray();
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    Object item;
    while ((item = channel.readOutbound()) != null) {
      ByteBuf buf = (ByteBuf) item;
      try {
        byte[] raw = new byte[buf.readableBytes()];
        buf.readBytes(raw);
        int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
        byte[] body = java.util.Arrays.copyOfRange(raw, 6, raw.length);
        packets.add(new Packet(opcode, body));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static void require(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }
}
