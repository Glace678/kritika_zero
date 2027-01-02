/* 【模块职责】用真实接取服务检查超出成长上限的两个任务，另用不发奖的可接任务作对照。
 * 【上游入口与下游输出】从 QuestXmlCorpus、等级配置和空种子创建隔离实验，输出逐模板拒绝及重开计数。
 * 【线程模型与不变量】单 JVM 串行；角色取数据库默认等级，不改门槛、不提交任务、不写原件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】由 zenith_quest_level_cap.py 驱动；拒绝码或奖励结构变化须重新核实。
 */

package org.jfzr.world.quest;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import org.jfzr.balance.SoloProgressionPolicy;
import org.jfzr.data.Database;
import org.jfzr.data.QuestRulesMigration;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.protocol.SdbSectorReader;

public final class QuestLevelCapRegression {
  private static final List<String> HIGH = List.of("Event_RuneBox_2013_003", "Pvp_Medal_001");
  private static final String CONTROL = "Information_Mentor_001";
  private static final List<String> CLEAN = List.of("character_quest_history", "character_inventory",
      "character_quest_objective", "character_quest_counter", "character_exp_event", "character_stage_license",
      "character_class_change", "character_quest_permanent_stat", "character_quest_title",
      "character_quest_equip_unlock");

  private QuestLevelCapRegression() {}

  public static void main(String[] args) throws Exception {
    require(args.length == 2, "Expected Resource and static-only.db");
    Path root = Path.of(args[0]).toRealPath();
    Path seed = Path.of(args[1]).toRealPath();
    Path work = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
    require(seed.getFileName().toString().equals("static-only.db"), "A static-only seed is required");
    require(!work.startsWith(root) && !seed.startsWith(work), "Separate work and inputs");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + seed.toUri().toASCIIString()
        + "?mode=ro&immutable=1")) {
      validate(db, 0, 0);
    }
    Path scratch = Files.createTempDirectory(work, "ceiling-private-");
    Path file = scratch.resolve("fixture.db");
    try {
      try (var input = Files.newInputStream(seed)) {
        Files.copy(input, file);
      }
      run(file, root);
    } finally {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(scratch.resolve("fixture.db" + suffix));
      }
      Files.deleteIfExists(scratch);
    }
  }

  private static void run(Path file, Path root) throws Exception {
    SortedSet<Integer> templates;
    int cap;
    try (var db = new Database(file.toString()); var view = db.open()) {
      validate(view, 0, 0);
      QuestRulesMigration.apply(db, root.toString());
      cap = verifyCatalog(view, root.resolve("Common/Database"));
      templates = create(view);
      var service = new QuestRuntimeDao(db, true);
      require(service.hasStageIndex(), "No availability index");
      probe(service, view, templates, false);
      validate(view, templates.size(), 0);
      control(service, view, templates, true);
    }
    try (var db = new Database(file.toString()); var view = db.open()) {
      validate(view, templates.size(), templates.size());
      require(cap == SoloProgressionPolicy.maxLevel(view), "Level cap drift after reopen");
      var fallback = new QuestRuntimeDao(db, false);
      require(!fallback.hasStageIndex(), "Fallback not tested");
      probe(fallback, view, templates, true);
      control(fallback, view, templates, false);
    }
    System.out.printf("levelCap=%d templates=%d denied=%d controls=%d committedAwards=0%n",
        cap, templates.size(), 2 * templates.size() * HIGH.size(), templates.size());
  }

  private static int verifyCatalog(Connection view, Path root) throws Exception {
    int cap = SoloProgressionPolicy.maxLevel(view);
    var config = QuestRulesDao.document(root.resolve("GeneralInfo_CN.xml"));
    var limits = config.getElementsByTagName("MaxLevel");
    require(limits.getLength() == 1, "Ambiguous level configuration");
    var value = limits.item(0).getAttributes().getNamedItem("value");
    require(cap == Integer.parseInt(value.getNodeValue()), "Configured level cap mismatch");
    var xml = QuestXmlCorpus.read(root);
    var names = new TreeSet<>(HIGH);
    names.add(CONTROL);
    for (String id : names) {
      var rule = QuestRulesDao.find(view, id);
      require(xml.enabled().get(id).rule().equals(rule), "Rule differs from active XML");
      var reward = rule.reward("ACCEPT");
      require(reward.name().equals("AcceptReward") && reward.children().stream().allMatch(
          QuestRulesDao.Value::empty), "Test requires truly empty acceptance awards");
      var range = SdbSectorReader.parseVec(rule.accept().value("Level"));
      require(range != null && range.length == 2 && range[0] <= range[1], "Malformed range");
      require(HIGH.contains(id) ? range[0] > cap : range[0] <= 1 && range[1] >= 1, "Unexpected gate");
      System.out.printf("levelRule=%s min=%d max=%d%n", id, (int) range[0], (int) range[1]);
    }
    return cap;
  }

  private static SortedSet<Integer> create(Connection view) throws Exception {
    var types = new TreeSet<Integer>();
    String sql = """
        SELECT t.class_type FROM class_template t JOIN ClassInfo ci ON ci.Id=t.class_code
        AND CAST(ci.ClassType AS INTEGER)=t.class_type WHERE lower(ci.IsCreateableClass)='true'
        """;
    try (var statement = view.createStatement(); var result = statement.executeQuery(sql)) {
      while (result.next()) {
        int type = result.getInt(1);
        require(type > 0 && types.add(type), "Invalid template type");
      }
    }
    require(types.size() == 12, "Review class template inventory");
    try (var statement = view.createStatement()) {
      String accounts = "INSERT INTO account(id,login) SELECT class_type,'cap_a_'||class_type FROM class_template";
      String characters = """
          INSERT INTO game_character(id,account_id,slot_index,name,class_id)
          SELECT class_type,class_type,0,'cap_c_'||class_type,class_type FROM class_template
          """;
      require(statement.executeUpdate(accounts) == types.size(), "Account count");
      require(statement.executeUpdate(characters) == types.size(), "Character count");
    }
    validate(view, types.size(), 0);
    return types;
  }

  private static void probe(QuestRuntimeDao service, Connection view, SortedSet<Integer> types, boolean reopen)
      throws Exception {
    long version = scalar(view, "PRAGMA data_version");
    for (int type : types) {
      require(service.registerStageAvailable(type, HIGH, false) == 0, "Over-level quest registered");
      for (String id : HIGH) {
        var outcome = service.accept(type, id);
        String range = QuestRulesDao.find(view, id).accept().value("Level");
        require(outcome.code().equals("ACCEPT_LEVEL_REQUIRED|1|" + range), "Unexpected rejection cause");
        require(!outcome.ok() && !outcome.changed(), "Over-level quest accepted");
        unchanged(outcome);
        System.out.printf("levelDenied=%s template=%d reopen=%s code=ACCEPT_LEVEL_REQUIRED%n",
            id, type, reopen);
      }
      require(service.refresh(type).isEmpty(), "Unexpected refresh");
    }
    require(scalar(view, "PRAGMA data_version") == version, "Rejected request committed a write");
  }

  private static void control(QuestRuntimeDao service, Connection view, SortedSet<Integer> types, boolean first)
      throws Exception {
    long version = scalar(view, "PRAGMA data_version");
    for (int type : types) {
      int registered = service.registerStageAvailable(type, List.of(CONTROL), false);
      require(registered == (first ? 1 : 0), "Control registration drift");
      var outcome = service.accept(type, CONTROL);
      require(outcome.ok() && outcome.changed() == first, "Control not idempotent");
      unchanged(outcome);
      require(service.refresh(type).isEmpty(), "Unexpected control refresh");
      System.out.printf("levelControl=%d changed=%s registered=%d%n", type, first, registered);
    }
    if (!first) {
      require(scalar(view, "PRAGMA data_version") == version, "Replay committed writes");
    }
    validate(view, types.size(), types.size());
  }

  private static void unchanged(QuestRuntimeDao.Outcome outcome) {
    require(outcome.items().isEmpty() && outcome.removed().isEmpty(), "Unexpected inventory update");
    require(outcome.promotion() == null && outcome.progression() == null, "Unexpected progression");
    require(outcome.gold() == 0 && outcome.oldGold() == 0, "Unexpected wallet change");
  }

  private static void validate(Connection view, int roles, int accepted) throws Exception {
    require(scalar(view, "SELECT COUNT(*) FROM account") == roles, "Unexpected accounts");
    require(scalar(view, "SELECT COUNT(*) FROM game_character") == roles, "Unexpected roles");
    for (String table : CLEAN) {
      require(scalar(view, "SELECT COUNT(*) FROM " + table) == 0, "Unexpected change in " + table);
    }
    String defaults = """
        SELECT COUNT(*) FROM game_character WHERE level=1 AND exp=0 AND gold=0 AND dia=0
        AND id=account_id AND class_id=id
        """;
    require(scalar(view, defaults) == roles, "Character defaults changed");
    require(scalar(view, "SELECT COUNT(*) FROM character_quest") == accepted, "Quest count");
    require(scalar(view, "SELECT COUNT(*) FROM character_quest_reward_event") == accepted, "Event count");
    String ready = """
        SELECT COUNT(DISTINCT q.character_id) FROM character_quest q JOIN character_quest_reward_event e
        ON q.character_id=e.character_id AND q.quest_id=e.quest_id JOIN game_character c ON q.character_id=c.id
        WHERE q.quest_id='Information_Mentor_001' AND q.state='COMPLETABLE' AND q.state_num=1
        AND q.source='quest-runtime' AND q.accepted_at IS NOT NULL AND q.completed_at IS NULL
        AND e.event='ACCEPT' AND e.selected_item=''
        """;
    require(scalar(view, ready) == accepted, "Control state or event changed");
  }

  private static long scalar(Connection connection, String sql) throws Exception {
    try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
      require(result.next(), "Expected number");
      return result.getLong(1);
    }
  }

}
