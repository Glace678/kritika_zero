/*
 * 【模块职责】核对真实村庄对话任务的领报、交付、奖励与重开回执。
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
