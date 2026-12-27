/* 【模块职责】核对真实村庄对话任务的领报、交付、奖励与重开回执。
 * 【上游入口与下游输出】从 GameHandler 处理普通任务包，观察隔离库状态和实际输出。
 * 【线程模型与不变量】只从空玩家静态库复制；原始资源只读、不覆盖。
 * 【安全修改指南】只用真实原版场景、任务和奖励规则，不注入目标完成或领奖状态。
 */

package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestNormalPrerequisiteRegression.configure;
import static org.jfzr.world.quest.QuestNormalPrerequisiteRegression.drain;
import static org.jfzr.world.quest.QuestNormalPrerequisiteRegression.need;
import static org.jfzr.world.quest.QuestNormalPrerequisiteRegression.openContext;
import static org.jfzr.world.quest.QuestNormalPrerequisiteRegression.openInitial;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.launcher.ExperiencePolicy;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class QuestVillageHandoffRegression {
  private static final String QUEST = "Information_023_Uh";
  private static final String FROM = "Ep02Village_Yaboka";
  private static final String TO = "Ep02Village_Cliff";
  private static final String OWNER = "normal-quest-test";
  private static final String ROLE = "QuestHandoffProof";

  private QuestVillageHandoffRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && args[0].equals("--visit-ledger")) {
      verifyVillageWrite(args[1], java.nio.file.Path.of(args[2]));
      return;
    }
    if (args.length == 2 && args[0].equals("--travel-after-commit")) {
      verifyTravelAfterCommit(args[1]);
      return;
    }
    configure(args);

    Reward receipt;
    try (var game = openInitial()) {
      assureRules(game);
      long id = installRole(game);
      var channel = new EmbeddedChannel();
      try {
        Session actor = bind(game, channel);
        receipt = deliver(game, actor, channel, id);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    try (var game = openContext()) {
      reconnect(game, receipt);
    }
    System.out.println("PASS original town handoff reward and persistent NPC quest frames");
  }

  private static void verifyVillageWrite(String mode, java.nio.file.Path target) throws Exception {
    need(!java.nio.file.Files.exists(target), "use a new private SQLite database");
    try (var db = new org.jfzr.data.Database(target.toString());
        var conn = db.open();
        var sql = conn.createStatement()) {
      sql.execute("""
          CREATE TABLE character_progress(character_id INTEGER PRIMARY KEY, enter_count INTEGER DEFAULT 0,
            current_village TEXT, tutorial_done INTEGER DEFAULT 0, tutorial_end_at TEXT, last_enter_at TEXT,
            first_enter_at TEXT DEFAULT CURRENT_TIMESTAMP, tutorial_stage TEXT, pending_guides TEXT)
          """);
      var progress = new org.jfzr.data.dao.CharacterProgressDao(db);
      if (mode.equals("history")) {
        verifyExistingVillageRecords(progress, sql);
        return;
      }
      progress.upsert(1, "StartingTown", "Tutorial", false);
      sql.execute("UPDATE character_progress SET enter_count=3 WHERE character_id=1");
      String stop = switch (mode) {
        case "abort" -> "RAISE(ABORT,'test write unavailable')";
        case "ignore" -> "RAISE(IGNORE)";
        default -> throw new IllegalArgumentException(mode);
      };
      sql.execute("CREATE TRIGGER paused BEFORE UPDATE OF tutorial_done ON character_progress "
          + "WHEN NEW.character_id=1 AND NEW.tutorial_done=1 BEGIN SELECT " + stop + "; END");
      boolean refused = false;
      try {
        progress.recordVillageEnter(1, "RequestedTown");
      } catch (IllegalStateException expected) {
        refused = true;
      }
      var before = progress.find(1);
      System.out.printf("VILLAGE_FAILED_WRITE %s refused=%s count=%d village=%s tutorial=%s%n",
          mode, refused, before.enterCount(), before.currentVillage(), before.tutorialDone());
      need(refused && before.enterCount() == 3 && before.currentVillage().equals("StartingTown")
          && !before.tutorialDone(), "partial or silently acknowledged village visit");
      sql.execute("DROP TRIGGER paused");
      progress.recordVillageEnter(1, "RequestedTown");
      var after = progress.find(1);
      need(after.enterCount() == 4 && after.tutorialDone() && after.tutorialEndAt() != null
          && after.currentVillage().equals("RequestedTown"), "retry must commit exactly one visit");
      System.out.println("VILLAGE_RETRY count=4 tutorial=true");
    }
  }

  private static void verifyExistingVillageRecords(org.jfzr.data.dao.CharacterProgressDao progress,
      java.sql.Statement sql) throws Exception {
    progress.recordVillageEnter(1, " ");
    var first = progress.find(1);
    need(first.enterCount() == 1 && first.tutorialDone() && first.tutorialEndAt() != null
        && first.currentVillage().equals("Ep01Village01"), "first default village");
    progress.recordVillageEnter(1, "NextTown");
    var next = progress.find(1);
    need(next.enterCount() == 2 && next.tutorialEndAt().equals(first.tutorialEndAt()), "ordinary second visit");
    for (int state = 0; state < 4; state++) {
      int id = state + 2;
      boolean done = (state & 1) != 0;
      String end = (state & 2) != 0 ? "'2001-01-01'" : "NULL";
      sql.execute("INSERT INTO character_progress(character_id,enter_count,tutorial_done,tutorial_end_at) "
          + "VALUES (" + id + ",7," + (done ? 1 : 0) + "," + end + ")");
      progress.recordVillageEnter(id, "NextTown");
      var saved = progress.find(id);
      need(saved.enterCount() == 8 && saved.tutorialDone() == (done || state == 0),
          "keep tutorial state " + state);
      need(switch (state) {
        case 0 -> saved.tutorialEndAt() != null;
        case 1 -> saved.tutorialEndAt() == null;
        default -> "2001-01-01".equals(saved.tutorialEndAt());
      }, "keep historical end time " + state);
    }
    System.out.println("VILLAGE_HISTORY normal=2 preexisting_states=4");
  }

  private static void verifyTravelAfterCommit(String databasePath) throws Exception {
    var path = java.nio.file.Path.of(databasePath).toRealPath();
    need(path.equals(java.nio.file.Path.of("").toRealPath().resolve("empty-static-travel.db")),
        "only the prepared private static projection");
    System.setProperty("jfzr.db.path", path.toString());
    try (var game = openInitial();
        var conn = game.database().open();
        var sql = conn.createStatement()) {
      try (var counts = sql.executeQuery("SELECT COUNT(*) FROM game_character")) {
        need(counts.next() && counts.getInt(1) == 0, "new projection must contain no roles");
      }
      long id = installRole(game);
      var channel = new EmbeddedChannel();
      try {
        var actor = bind(game, channel);
        var village = game.stageLicenses().refresh(id).stream().map(license -> license.stageId())
            .filter(key -> !key.equals(actor.currentStage()))
            .filter(key -> "VILLAGE".equals(game.stageLicenses().stageByHash(
                org.jfzr.protocol.ItemHash.of(key)).type())).findFirst().orElseThrow();
        var oldStage = actor.currentStage();
        game.progress().upsert(id, oldStage, "Tutorial", false);
        sql.execute("UPDATE character_progress SET enter_count=3,tutorial_done=0,tutorial_end_at=NULL WHERE character_id=" + id);
        actor.questNpc(73001, "HobGoblinWorker");
        var oldRoom = actor.stageRoom();
        var request = new Packet(59232, RoleListBuilder.wstr(village));
        sql.execute("CREATE TRIGGER unavailable_visit BEFORE UPDATE OF tutorial_done ON character_progress "
            + "WHEN NEW.character_id=" + id + " BEGIN SELECT RAISE(ABORT,'owned test write unavailable'); END");
        boolean failed = false;
        try {
          org.jfzr.game.TownTravelSync.onPacket(game, actor, request);
        } catch (IllegalStateException expected) {
          failed = true;
        }
        var still = game.progress().find(id);
        System.out.printf("VILLAGE_ROUTE failure=%s sameRoom=%s from=%s actual=%s count=%d%n",
            failed, oldRoom == actor.stageRoom(), oldStage, actor.currentStage(), still.enterCount());
        need(failed && oldRoom == actor.stageRoom() && oldStage.equals(actor.currentStage())
            && actor.hasQuestNpc("HobGoblinWorker") && still.enterCount() == 3 && drain(channel).isEmpty(),
            "uncommitted travel detached the room or acknowledged");
        sql.execute("DROP TRIGGER unavailable_visit");
        need(org.jfzr.game.TownTravelSync.onPacket(game, actor, request), "normal town operation");
        var saved = game.progress().find(id);
        var output = drain(channel).stream().map(Packet::opcode).toList();
        need(saved.enterCount() == 4 && saved.tutorialDone() && saved.currentVillage().equals(village)
            && village.equals(actor.currentStage()) && actor.stageRoom() != oldRoom
            && !actor.hasQuestNpc("HobGoblinWorker") && output.equals(List.of(58399, 18557)),
            "retry not coherent");
        System.out.println("VILLAGE_ROUTE retry=true count=4 response=58399,18557");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void assureRules(GameContext game) {
    var definition = game.quests().definition(QUEST);
    var rule = new QuestRulesDao(game.database()).find(QUEST);
    need(rule.level() == 5 && rule.accept().child("PrecedingQuests").strings().isEmpty(),
        "source changed prerequisites");
    need(definition.acceptNpc().equals(FROM) && definition.completeNpc().equals(TO), "source changed actors");
    need(rule.accept().child("Classes").strings().isEmpty(), "source changed profession");
    need(rule.complete().child("NpcConditions").children().isEmpty()
        && rule.complete().child("StageConditions").children().isEmpty()
        && rule.complete().child("Items").pairs().isEmpty(), "source changed village handoff");
    var reward = rule.reward("COMPLETE");
    need(reward.child("ItemsToGive").pairs().isEmpty() && reward.child("SelectableItems").pairs().isEmpty()
        && reward.value("ExpRate").isBlank() && reward.number("BonusExp", 0) == 0
        && reward.number("Gold", 0) == 0, "source changed reward");
  }

  private static long installRole(GameContext game) throws Exception {
    int classType;
    try (var connection = game.database().open();
        var sql = connection.createStatement();
        var row = sql.executeQuery("SELECT ClassType FROM ClassInfo WHERE Id='F_WARRIOR' LIMIT 1")) {
      need(row.next(), "missing original female warrior class");
      classType = row.getInt(1);
    }
    var owner = game.accounts().findOrCreate(OWNER, "");
    var role = game.characters().create(owner.id(), 0, ROLE, classType);
    try (var connection = game.database().open();
        var sql = connection.prepareStatement("UPDATE game_character SET level=5 WHERE id=?")) {
      sql.setLong(1, role.id());
      need(sql.executeUpdate() == 1, "isolated role");
    }
    return role.id();
  }

  private static Session bind(GameContext game, EmbeddedChannel channel) {
    var role = game.characters().findByLoginAndName(OWNER, ROLE);
    Session session = new Session("quest-handoff-proof", channel, Stage.GAME);
    session.account(OWNER);
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage("Ep02Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    return session;
  }

  private record Reward(long xp, long gold) {}

  private static Reward expectedReward(GameContext game) throws Exception {
    try (var connection = game.database().open();
        var sql = connection.createStatement();
        var reward = sql.executeQuery("SELECT exp,gold FROM quest_reward_by_level WHERE level=5")) {
      need(reward.next(), "missing original level-five reward bracket");
      long xp = Math.multiplyExact(reward.getLong(1), ExperiencePolicy.get(connection));
      long gold = reward.getLong(2);
      need(xp > 0 && gold > 0, "expected ordinary positive reward");
      return new Reward(xp, gold);
    }
  }

  private static Reward deliver(GameContext game, Session actor, EmbeddedChannel channel, long id)
      throws Exception {
    var handler = new GameHandler(game);
    need(!actor.hasQuestNpc(FROM) && !actor.hasQuestNpc(TO), "no preinstalled NPC IDs");
    complete(handler, actor);
    refusal(drain(channel), 20);
    for (var packet : new StageBusinessFrames(game).fixedNpcs(actor)) {
      game.sendPacket(actor, packet);
    }
    need(actor.hasQuestNpc(FROM) && actor.hasQuestNpc(TO), "actual village fixed-spawn registration");
    need(!drain(channel).isEmpty(), "no fixed scenery frames");
    complete(handler, actor);
    refusal(drain(channel), 3);
    wallet(game, id, 0, 0);

    handler.onPacket(actor, new Packet(1202, RoleListBuilder.wstr(QUEST)));
    need(drain(channel).stream().noneMatch(packet -> packet.opcode() == 3695), "normal pickup refused");
    need("COMPLETABLE".equals(game.quests().stateOf(id, QUEST)), "open handoff should be ready after acceptance");

    var expected = expectedReward(game);
    complete(handler, actor);
    var packets = drain(channel);
    need(packets.stream().noneMatch(packet -> packet.opcode() == 46427), "normal handoff rejected");
    completedHistory(packets);
    committed(game, id, expected);

    complete(handler, actor);
    refusal(drain(channel), 3);
    committed(game, id, expected);
    System.out.printf("courierSettle=%s xp=%d gold=%d duplicationRefused=true%n",
        QUEST, expected.xp(), expected.gold());
    return expected;
  }

  private static void complete(GameHandler handler, Session actor) {
    handler.onPacket(actor, new Packet(312, RoleListBuilder.wstr(QUEST)));
  }

  private static void refusal(List<Packet> frames, int code) {
    var failures = frames.stream().filter(packet -> packet.opcode() == 46427).toList();
    need(failures.size() == 1, "expected one handoff refusal");
    var reader = new PacketReader(failures.getFirst().body());
    need(reader.u32() == code && QuestCodec.readString(reader).equals(QUEST), "wrong handoff refusal");
  }

  private static void wallet(GameContext game, long id, long xp, long gold) throws Exception {
    try (var db = game.database().open();
        var select = db.prepareStatement("SELECT level,exp,gold FROM game_character WHERE id=?")) {
      select.setLong(1, id);
      try (var row = select.executeQuery()) {
        need(row.next() && row.getInt(1) == 5 && row.getLong(2) == xp && row.getLong(3) == gold,
            "stored balance differs from original reward");
      }
    }
  }

  private static void committed(GameContext game, long id, Reward reward) throws Exception {
    wallet(game, id, reward.xp(), reward.gold());
    try (var connection = game.database().open();
        var sql = connection.createStatement()) {
      try (var row = sql.executeQuery("SELECT quest_id,state FROM character_quest_history ORDER BY quest_id")) {
        need(row.next() && row.getString(1).equals(QUEST) && row.getString(2).equals("COMPLETED"), "lost handoff");
        need(!row.next(), "unexpected supplemental history");
      }
      try (var row = sql.executeQuery("SELECT amount FROM character_exp_event")) {
        need(row.next() && row.getLong(1) == reward.xp() && !row.next(), "expected one actual XP event");
      }
      try (var row = sql.executeQuery("SELECT quest_id FROM character_quest_reward_event WHERE event='COMPLETE'")) {
        need(row.next() && row.getString(1).equals(QUEST) && !row.next(), "expected one official completion");
      }
      try (var row = sql.executeQuery("SELECT 1 FROM character_inventory LIMIT 1")) {
        need(!row.next(), "wrong item award");
      }
    }
  }

  private static void completedHistory(List<Packet> output) {
    for (var packet : output) {
      if (packet.opcode() == 5389 && containsQuest(packet.body())) {
        return;
      }
    }
    throw new AssertionError("task not shown in native completed list");
  }

  private static boolean containsQuest(byte[] body) {
    byte[] encoded = RoleListBuilder.wstr(QUEST);
    for (int start = 0; start <= body.length - encoded.length; start++) {
      if (java.util.Arrays.equals(body, start, start + encoded.length, encoded, 0, encoded.length)) {
        return true;
      }
    }
    return false;
  }

  private static void reconnect(GameContext game, Reward expected) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      var actor = bind(game, channel);
      new QuestSync(game).restore(actor);
      completedHistory(drain(channel));
      committed(game, actor.characterId(), expected);
      System.out.println("courierReopened=true confirmedHistoryFrame=0x150D");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

}
