// 【模块职责】用两份只读官方礼包规则在独立库验证使用、选择、奖励与失败回滚。
// 【上游入口与下游输出】载入四个经哈希记录的 XML 子树；调用冻结 JAR 的 DAO、库存服务和编解码结果。
// 【线程模型与不变量】测试单线程，事务连接和断言连接分离；每次失败比对库存、事件、冷却全快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】不读真实存档；不把 DAO/codec 回归称为真实 TCP 或原版客户端。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.ConsumableUseDao.SelectionIssue;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.PackageUseCodec;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ConsumableSelectionReceipt {
  private static final String DIRECT = "BindSelectBox_Bg";
  private static final String CHOICE = "CN_Box_GuildSiege1_Shoulder_S_Bind";
  private static final String CHOICE_A = "CN_Box_GuildSiege1_Shoulder_01_Bind";
  private static final String CHOICE_B = "CN_Box_GuildSiege1_Shoulder_02_Bind";
  private static final String DIRECT_A = "Material_Bg01_01_Bind";
  private static final String DIRECT_B = "BindSelectBox_BgFragments";
  private static final String EXPIRY = "Box_DailyMission_ExtraEntrance";
  private final ConsumableUseDao dao;
  private final Connection observer;

  private ConsumableSelectionReceipt(Database database, Path assets) throws Exception {
    dao = new ConsumableUseDao(database);
    observer = database.open();
    setup(assets);
  }

  private static void assertThat(boolean pass, String description) {
    if (!pass) {
      throw new AssertionError(description);
    }
  }

  private void exec(String sql, Object... params) throws Exception {
    try (var statement = observer.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        statement.setObject(i + 1, params[i]);
      }
      statement.execute();
    }
  }

  private void setup(Path assets) throws Exception {
    for (String schema : List.of(
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INT, level INT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)",
        "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)",
        """
        CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,
          MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)
        """,
        """
        CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INT,slot_key INT,slot_index INT,
          item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,durability REAL,
          stack_count INT,equipped INT,tab INT,option_choice TEXT,expire_time TEXT,UNIQUE(character_id,tab,slot_index))
        """,
        "CREATE TABLE gameplay_setting(key TEXT,value TEXT)",
        "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE character_item_cooldown(character_id INT,category TEXT,expires_ms INT)",
        """
        CREATE TABLE character_item_use_event(event_id TEXT, character_id INT,item_id TEXT,inventory_id INT,
          effect TEXT,result_detail TEXT)
        """)) {
      exec(schema);
    }
    exec("INSERT INTO game_character VALUES(1,1,15),(2,1,15)");
    exec("INSERT INTO ClassInfo VALUES(1,'WARRIOR',1)");
    exec("INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
    exec("INSERT INTO gameplay_setting VALUES('consumable.max_package_open','10')");
    exec("INSERT INTO inventory_tab_map VALUES('SOURCE',1,'ROLE'),('REWARDS',2,'ROLE')");
    addCatalog();
    importRule(assets, "direct", DIRECT);
    importRule(assets, "choice", CHOICE);
    importRule(assets, "expiry", EXPIRY);
  }

  private void addCatalog() throws Exception {
    var items = List.of(DIRECT, CHOICE, DIRECT_A, DIRECT_B, CHOICE_A, CHOICE_B);
    for (int i = 0; i < items.size(); i++) {
      exec("INSERT INTO ItemInfo VALUES(?,?,?,?,0,'MIDDLE',10)", i + 1, items.get(i), i < 2 ? "SOURCE" : "REWARDS", 20);
    }
    exec("INSERT INTO ItemInfo VALUES(7,?,'SOURCE',20,0,'MIDDLE',0)", EXPIRY);
    exec("""
        INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,tab)
        VALUES(1,2,2,2000,0,?,7,'MIDDLE',0,1,0,1)
        """, EXPIRY);
    for (int owner = 1; owner <= 2; owner++) {
      exec("""
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab)
          VALUES(?,0,0,?,0,?,1,'MIDDLE',0,3,0,1),(?,1,1,?,0,?,2,'MIDDLE',0,4,0,1)
          """, owner, owner * 100, DIRECT, owner, owner * 100 + 1, CHOICE);
    }
  }

  private void importRule(Path folder, String label, String key) throws Exception {
    exec("INSERT INTO consumable_item_definition VALUES(?,?)",
        key, Files.readString(folder.resolve(label + "-item.xml")));
    exec("INSERT INTO consumable_package_definition VALUES(?,?)",
        key, Files.readString(folder.resolve(label + "-rule.xml")));
  }

  private List<List<String>> query(String sql) throws Exception {
    var results = new ArrayList<List<String>>();
    try (var statement = observer.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        var row = new ArrayList<String>();
        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
          row.add(rows.getString(i));
        }
        results.add(row);
      }
    }
    return results;
  }

  private List<List<String>> snapshot() throws Exception {
    var rows = new ArrayList<>(query("SELECT * FROM character_inventory ORDER BY id"));
    rows.addAll(query("SELECT * FROM character_item_use_event ORDER BY event_id"));
    rows.addAll(query("SELECT * FROM character_item_cooldown ORDER BY 1,2"));
    return rows;
  }

  private void reject(ConsumableUseDao.Outcome outcome, SelectionIssue issue, List<List<String>> before)
      throws Exception {
    assertThat(!outcome.ok() && outcome.code().equals("INVALID_PACKAGE_SELECTION"),
        "invalid selection code: " + outcome.code() + " " + outcome.detail());
    assertThat(outcome.selectionIssue() == issue, "wrong reason " + outcome.selectionIssue());
    assertThat(outcome.rewards().isEmpty() && outcome.before() == null, "no mutation frames");
    assertThat(snapshot().equals(before), "failed request changed a row");
    assertThat(PackageUseCodec.result(outcome.code()) == 24, "existing package wire code");
    assertThat(ConsumableUseCodec.result(outcome.code()) == 47, "existing ordinary-use wire code");
    var session = new Session("synthetic", null, Stage.GAME);
    session.playerSerial(700);
    var pack = new PacketReader(PackageUseCodec.reply(null, session, null, outcome));
    var normal = new PacketReader(ConsumableUseCodec.reply(null, session, outcome));
    assertThat(pack.u32() == 24 && pack.u32() == 700, "package wire header must stay compatible");
    assertThat(normal.u32() == 47 && normal.u32() == 700, "ordinary wire header must stay compatible");
    System.out.println("PASS " + issue);
  }

  private ConsumableUseDao.Outcome choose(Map<String, Integer> picks, int count) {
    return dao.open(1, 1, 1, false, false, CHOICE, count, picks);
  }

  private void witnessLegacy() throws Exception {
    var before = snapshot();
    var bad = List.of(
        dao.use(1, 1, 1, false, false),
        dao.open(1, 1, 0, false, false, DIRECT, 1, Map.of(CHOICE_A, 1)),
        choose(Map.of(DIRECT_A, 1), 1),
        choose(Map.of(), 1));
    for (var outcome : bad) {
      assertThat(outcome.code().equals("UNSUPPORTED_PACKAGE"), "legacy must coalesce the four causes");
      assertThat(snapshot().equals(before), "legacy already rolled back these input errors");
      System.out.println("LEGACY " + outcome.code() + " " + outcome.detail());
    }
    assertThat(choose(Map.of(CHOICE_A, 1), 1).ok(), "legacy valid selection must already succeed");
    exerciseDirect();
  }

  private void exerciseSelection() throws Exception {
    var before = snapshot();
    var expiry = dao.use(1, 1, 2, false, false);
    assertThat(expiry.code().equals("UNSUPPORTED_PACKAGE") && expiry.selectionIssue() == SelectionIssue.NONE,
        "unverified daily-reset modifier must not become selectable or granted");
    assertThat(snapshot().equals(before), "unverified modifier changed a row");
    System.out.println("PASS unverified original expiry remains closed");
    reject(dao.use(1, 1, 1, false, false), SelectionIssue.PACKAGE_ROUTE_REQUIRED, before);
    reject(dao.open(1, 1, 0, false, false, DIRECT, 1, Map.of(CHOICE_A, 1)),
        SelectionIssue.UNEXPECTED_FOR_DIRECT, before);
    reject(choose(Map.of(CHOICE_A, 1, DIRECT_A, 1), 2), SelectionIssue.INVALID_ITEM_OR_QUANTITY, before);
    reject(choose(Map.of(CHOICE_A, 0), 1), SelectionIssue.INVALID_ITEM_OR_QUANTITY, before);
    reject(choose(Map.of(), 1), SelectionIssue.COUNT_MISMATCH, before);
    reject(choose(Map.of(CHOICE_A, 1, CHOICE_B, 1), 1), SelectionIssue.COUNT_MISMATCH, before);
    var outcome = choose(Map.of(CHOICE_A, 1, CHOICE_B, 1), 2);
    assertThat(outcome.ok() && outcome.remaining() == 2 && outcome.rewards().size() == 2, "valid selection");
    assertThat(outcome.selectionIssue() == SelectionIssue.NONE, "positive issue must be NONE");
    assertReward(CHOICE_A, 1);
    assertReward(CHOICE_B, 1);
    System.out.println("PASS valid authoritative selection and grant");
  }

  private void assertReward(String item, int quantity) throws Exception {
    var data = query("SELECT item_id,stack_count FROM character_inventory WHERE character_id=1 AND tab=2");
    assertThat(data.contains(List.of(item, Integer.toString(quantity))), "missing reward " + item);
  }

  private void exerciseDirect() throws Exception {
    var outcome = dao.use(1, 1, 0, false, false);
    assertThat(outcome.ok() && outcome.remaining() == 2 && outcome.rewards().size() == 2, "direct use");
    assertReward(DIRECT_A, 1);
    assertReward(DIRECT_B, 1);
    var other = query("SELECT stack_count FROM character_inventory WHERE character_id=2 ORDER BY slot_index");
    assertThat(other.equals(List.of(List.of("3"), List.of("4"))), "other owner remained unchanged");
    exec("""
      CREATE TRIGGER forced_debit_abort BEFORE INSERT ON character_item_use_event
      BEGIN SELECT RAISE(ABORT,'forced post-grant audit fault'); END
      """);
    var before = snapshot();
    try {
      dao.use(1, 1, 0, false, false);
      throw new AssertionError("fault did not trigger");
    } catch (IllegalStateException failure) {
      assertThat(failure.getCause().getMessage().contains("forced post-grant"), "unexpected SQL error");
    }
    assertThat(snapshot().equals(before), "must roll back the grant and debit before a late failure");
    System.out.println("PASS valid direct use and durable rollback after fault");
  }

  private static void canonicalImport(Path database, Path directory) throws Exception {
    // This entry receives only a new isolated static catalog projection, not the live database.
    var method = org.jfzr.data.ConsumableMigration.class.getDeclaredMethod(
        "importCanonicalConsumables", Connection.class, java.sql.Statement.class, Path.class);
    method.setAccessible(true);
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + database);
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      method.invoke(null, connection, statement, directory);
      connection.commit();
    }
    System.out.println("Existing canonical consumable importer completed");
  }

  private static void verifyRecoveredTitleFixture() throws Exception {
    var method = org.jfzr.data.ConsumableMigration.class.getDeclaredMethod(
        "applyRecoveredTitle", Connection.class, java.sql.ResultSet.class, long.class,
        String.class, String.class);
    method.setAccessible(true);
    try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE consumable_item_definition(item_id TEXT,definition_xml TEXT)");
      statement.execute("CREATE TABLE quest_title_definition(title_id TEXT)");
      statement.execute("CREATE TABLE character_quest_title(character_id INT,title_id TEXT,"
          + "source_quest TEXT,PRIMARY KEY(character_id,title_id))");
      statement.execute("CREATE TABLE consumable_repair_event(repair_id TEXT PRIMARY KEY,"
          + "character_id INT,title_id TEXT,evidence_sha256 TEXT)");
      String xml = "<item><UsableInfo><UseEffect value='ACTIVE_TITLE'/><Params>"
          + "<item type='pair'><key value='TitleId'/><value value='PracticeTitle'/></item>"
          + "</Params></UsableInfo></item>";
      try (var insert = connection.prepareStatement("INSERT INTO consumable_item_definition VALUES(?,?)")) {
        insert.setString(1, "wrong");
        insert.setString(2, xml.replace("ACTIVE_TITLE", "OTHER"));
        insert.executeUpdate();
        insert.setString(1, "right");
        insert.setString(2, xml);
        insert.executeUpdate();
      }
      for (String item : List.of("missing", "wrong", "right")) {
        exerciseTitleFixture(method, connection, item);
      }
      assertThat(countRows(statement, "character_quest_title") == 0, "unverified title written");
      assertThat(countRows(statement, "consumable_repair_event") == 0, "unverified receipt written");
      statement.execute("INSERT INTO quest_title_definition VALUES('PracticeTitle')");
      exerciseTitleFixture(method, connection, "right");
      assertThat(countRows(statement, "character_quest_title") == 1, "confirmed title missing");
      try (var rows = statement.executeQuery("SELECT repair_id,character_id,title_id,evidence_sha256"
          + " FROM consumable_repair_event")) {
        String expected = java.util.HexFormat.of().formatHex(java.security.MessageDigest
            .getInstance("SHA-256").digest("first\nnext".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(rows.next() && rows.getString(1).equals("synthetic") && rows.getLong(2) == 1
            && rows.getString(3).equals("PracticeTitle") && rows.getString(4).equals(expected)
            && !rows.next(), "confirmed receipt changed");
      }
      System.out.println("Synthetic recovered title effect and receipt parity: PASS");
    }
  }

  private static void exerciseTitleFixture(java.lang.reflect.Method method, Connection connection,
      String item) throws Exception {
    try (var query = connection.prepareStatement("SELECT ? AS item_id,'synthetic' AS repair_id")) {
      query.setString(1, item);
      try (var rows = query.executeQuery()) {
        assertThat(rows.next(), "synthetic input");
        method.invoke(null, connection, rows, 1L, "first", "next");
      }
    }
  }

  private static long countRows(java.sql.Statement statement, String table) throws Exception {
    try (var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rows.next() ? rows.getLong(1) : -1;
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && "--synthetic-title-repair".equals(args[0])) {
      verifyRecoveredTitleFixture();
      return;
    }
    if (args.length == 3 && "--canonical-import".equals(args[0])) {
      canonicalImport(Path.of(args[1]), Path.of(args[2]));
      return;
    }
    Path dbPath = Path.of(args[0]);
    assertThat(!Files.exists(dbPath), "must create a new synthetic database");
    Database database = new Database(dbPath.toString());
    try {
      var test = new ConsumableSelectionReceipt(database, Path.of(args[1]));
      try (var observer = test.observer) {
        if (args.length == 3 && args[2].equals("legacy")) {
          test.witnessLegacy();
        } else {
          test.exerciseSelection();
          test.exerciseDirect();
        }
      }
    } finally {
      database.close();
    }
  }
}
