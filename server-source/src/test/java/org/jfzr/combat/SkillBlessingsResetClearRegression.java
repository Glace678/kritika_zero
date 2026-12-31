// 【模块职责】验证 SkillBlessings 的延迟生效前技能复核、clearForCharacter 立即失效清理与静态注册表无泄漏。
// 【上游入口与下游输出】直接驱动 SkillBlessings.paid/tick/panel/clearForCharacter，核验 0xBB4E/0x77F7/0x221A 协议包。
// 【线程模型与不变量】在隔离 SQLite 与 EmbeddedChannel 上运行；clear/过期/异常后 ACTIVE 计数必须归零。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成数据库与合成祝福规则，验证入口为本类 main(dbPath)。
package org.jfzr.combat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SkillBlessingsResetClearRegression {
  private static final int CHAR_ID = 88;
  private static final String SKILL = "TestBlessing";
  private static final String STAGE_ID = "TestStage01";
  private static final String STAT_KEY = "ElementalEnchantFireLevel";
  private static final double STAT_DELTA = 25.0;

  private static void require(boolean ok, String why) {
    if (!ok) {
      throw new AssertionError(why);
    }
  }

  private static Database openSoloDatabase(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    try (Connection c = db.open(); Statement sql = c.createStatement()) {
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT)");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, class_id INTEGER, level INTEGER, delete_at TEXT)");
      sql.execute("CREATE TABLE character_skill(character_id INTEGER, skill_id TEXT, level INTEGER, PRIMARY KEY(character_id, skill_id))");
      sql.execute("CREATE TABLE StageInfo(Id TEXT, StageType TEXT, IsPractice TEXT, Practice_Enable TEXT)");
      sql.execute("INSERT INTO account VALUES(10,'blessing_tester')");
      sql.execute("INSERT INTO game_character VALUES(" + CHAR_ID + ",10,4,70,NULL)");
      sql.execute("INSERT INTO StageInfo VALUES('" + STAGE_ID + "','STAGE','false','false')");
    }
    return db;
  }

  private static void setSkillLearned(Database db, boolean learned) throws Exception {
    try (Connection c = db.open(); Statement sql = c.createStatement()) {
      sql.execute("DELETE FROM character_skill WHERE character_id=" + CHAR_ID);
      if (learned) {
        sql.execute("INSERT INTO character_skill VALUES(" + CHAR_ID + ",'" + SKILL + "',1)");
      }
    }
  }

  private static SkillBlessingBook buildBook(Database db, Path root, double delaySec, double durationSec)
      throws Exception {
    var row = new SkillBlessingBook.Row(
        SKILL, "Skill.xml", "GIGONGSA", "Act1", 1, 1, 10, 4, "Hero", "Act1",
        delaySec, durationSec, "BuffTest", "Buff.xml", "icon.dds", "Test", "DeltaTest",
        STAT_KEY, STAT_DELTA);
    var entry = new SkillBlessingBook.Entry(row, Map.of(STAT_KEY, STAT_DELTA));
    Constructor<SkillBlessingBook> ctor = SkillBlessingBook.class.getDeclaredConstructor(
        Database.class, Path.class, Map.class);
    ctor.setAccessible(true);
    return ctor.newInstance(db, root.toAbsolutePath().normalize(), Map.of(SKILL, entry));
  }

  private static Session makeDungeonActor(EmbeddedChannel channel) {
    Session actor = new Session("blessing-clear-test", channel, Stage.GAME);
    actor.account("blessing_tester");
    actor.accountId(10L);
    actor.characterId(CHAR_ID);
    actor.playerSerial(31088);
    actor.currentStage(STAGE_ID);
    actor.dungeonRunId(UUID.randomUUID().toString());
    actor.dungeonDifficulty(0);
    actor.villageEntry(false);
    actor.actorStatusValues(Map.of(STAT_KEY, 10.0, "MaxHp", 1000.0));
    actor.combatPlayerHp(1000.0);
    return actor;
  }

  private static void pumpUntil(EmbeddedChannel channel, long waitMillis) throws Exception {
    long deadline = System.nanoTime() + waitMillis * 1_000_000L;
    while (System.nanoTime() < deadline) {
      channel.runPendingTasks();
      channel.runScheduledPendingTasks();
      Thread.sleep(10L);
    }
    channel.runPendingTasks();
    channel.runScheduledPendingTasks();
  }

  private static void verifyDelayedTickRechecksLearnedSkill(Database db, Path root) throws Exception {
    setSkillLearned(db, true);
    var channel = new EmbeddedChannel();
    try {
      Session actor = makeDungeonActor(channel);
      StageCombatState room = actor.stageRoom().combat();
      var blessings = new SkillBlessings(room, actor);
      var book = buildBook(db, root, 0.06, 2.0);
      var sent = new ArrayList<Packet>();
      var contact = new SkillCast.Contact(1.0, "NONE", "STRIKE", SKILL, 1L, 0);

      blessings.paid(db, root, actor, contact, book, System.nanoTime(), sent::add);
      require(SkillBlessings.activeCount(CHAR_ID) == 1, "active blessing must register on paid()");

      setSkillLearned(db, false);
      pumpUntil(channel, 120L);

      require(sent.isEmpty(), "unlearned skill must not emit badge or panel on delayed tick");
      require(blessings.panel(actor, System.nanoTime()).get(STAT_KEY) == 10.0,
          "panel must remain base after unlearned skill tick");
      require(SkillBlessings.activeCount(CHAR_ID) == 0,
          "ACTIVE registry must clear after failed delayed recheck");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyClearForCharacterDetachesActiveBlessing(Database db, Path root) throws Exception {
    setSkillLearned(db, true);
    var channel = new EmbeddedChannel();
    try {
      Session actor = makeDungeonActor(channel);
      StageCombatState room = actor.stageRoom().combat();
      var blessings = new SkillBlessings(room, actor);
      var book = buildBook(db, root, 0.04, 5.0);
      var sent = new ArrayList<Packet>();
      var contact = new SkillCast.Contact(1.0, "NONE", "STRIKE", SKILL, 2L, 0);

      blessings.paid(db, root, actor, contact, book, System.nanoTime(), sent::add);
      pumpUntil(channel, 100L);

      require(sent.size() == 2 && sent.get(0).opcode() == 0xBB4E && sent.get(1).opcode() == 8730,
          "expected attach badge (0xBB4E) and buffed panel (0x221A)");
      require(blessings.panel(actor, System.nanoTime()).get(STAT_KEY) == 35.0,
          "active blessing must boost panel value");
      require(SkillBlessings.activeCount(CHAR_ID) == 1, "active blessing must stay registered while active");

      sent.clear();
      SkillBlessings.clearForCharacter(CHAR_ID);

      require(blessings.panel(actor, System.nanoTime()).get(STAT_KEY) == 10.0,
          "panel must immediately revert to base after clearForCharacter");
      require(sent.size() == 2 && sent.get(0).opcode() == 0x77F7 && sent.get(1).opcode() == 8730,
          "clearForCharacter must emit detach badge (0x77F7) and base panel (0x221A)");
      var bundle = StatusBundleCodec.parse(sent.get(1).body());
      require(bundle.values().get(StatusBundleCodec.statusKey(STAT_KEY)) == 10.0,
          "published panel after clearForCharacter must equal base stat");
      require(SkillBlessings.activeCount(CHAR_ID) == 0,
          "ACTIVE registry must be empty after clearForCharacter");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNaturalExpiryUnregisters(Database db, Path root) throws Exception {
    setSkillLearned(db, true);
    var channel = new EmbeddedChannel();
    try {
      Session actor = makeDungeonActor(channel);
      StageCombatState room = actor.stageRoom().combat();
      var blessings = new SkillBlessings(room, actor);
      var book = buildBook(db, root, 0.03, 0.08);
      var sent = new ArrayList<Packet>();
      var contact = new SkillCast.Contact(1.0, "NONE", "STRIKE", SKILL, 3L, 0);

      blessings.paid(db, root, actor, contact, book, System.nanoTime(), sent::add);
      pumpUntil(channel, 200L);

      require(blessings.panel(actor, System.nanoTime()).get(STAT_KEY) == 10.0,
          "expired blessing must revert to base");
      require(SkillBlessings.activeCount(CHAR_ID) == 0,
          "ACTIVE registry must be empty after natural expiration");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dbPath = Path.of(args[0]).toAbsolutePath();
    require(!Files.exists(dbPath), "new disposable DB required");
    Path root = dbPath.getParent();
    Database db = openSoloDatabase(dbPath);
    try {
      verifyDelayedTickRechecksLearnedSkill(db, root);
      verifyClearForCharacterDetachesActiveBlessing(db, root);
      verifyNaturalExpiryUnregisters(db, root);
    } finally {
      db.close();
    }
    System.out.println("PASS SkillBlessings delayed recheck, clearForCharacter detach/panel revert, and zero registry leaks");
  }
}
