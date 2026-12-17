// 【模块职责】真实 0x5B01 注册与 0x7B99 应答、账号组合、单一账本、回滚和面板复算回归。
// 【上游入口与下游输出】由 zenith_crest_panel.py 在全新静态投影运行，传出匿名键指纹、数量和面板数值。
// 【线程模型与不变量】只在独立进程的临时测试库操作；同一账本与角色同时更新，回滚不消费。
// 【安全修改指南（供人类与轻量 AI 阅读）】不接受已有玩家、未知测试目录、真实存档或替代数据；不生成游戏资产。
import java.io.BufferedWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.CollectionPassiveService.Entry;
import org.jfzr.feature.CrestSlotWitness;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.PacketWriter;

public final class ZenithCrestRegression {
  private static final String OPENED = """
      SELECT count(*) FROM p4_account_collection WHERE account_id=10 AND category='CREST'
      """;
  private static final String LEDGER = "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=23297";
  private final Database db;
  private final String root;
  private final PlayerStatusCalculator panel;
  private final List<Entry> sets;
  private long serial = 100;

  private ZenithCrestRegression(Database database, String root) {
    this.db = database;
    this.root = root;
    this.panel = new PlayerStatusCalculator(db, root);
    this.sets = new TreeMap<>(CollectionPassiveService.catalog(root)).values().stream()
        .filter(group -> !group.registrations().isEmpty()).toList();
    InventoryItemBusiness.bind(db, new EquipmentDao(db, root));
  }

  private static void check(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private void execute(String sql, Object... args) throws Exception {
    try (var c = db.open(); var stmt = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      stmt.execute();
    }
  }

  private long value(String sql) throws Exception {
    try (var c = db.open();
        var stmt = c.createStatement();
        var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing assertion row");
      return rows.getLong(1);
    }
  }

  private void initialize() throws Exception {
    check(value("SELECT count(*) FROM account") == 0, "empty fixture");
    check(value("SELECT count(*) FROM game_character") == 0, "empty roles");
    check(value("SELECT count(*) FROM character_inventory") == 0, "empty inventory");
    execute("INSERT INTO account(id,login) VALUES (10,'unit-a'),(20,'unit-b'),(30,'history')");
    execute("""
        INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)
        VALUES (1,10,0,'one',1,12,0),(2,10,1,'two',1,12,0),(3,20,0,'three',1,12,0),(4,30,0,'old',1,12,0)
        """);
    check(value("SELECT count(*) FROM ClassInfo WHERE ClassType=1 AND Id='WARRIOR'") == 1, "class");
    check(sets.size() == 11 && sets.stream().allMatch(group -> group.targetItems().isEmpty()), "groups");
    check(sets.stream().flatMap(group -> group.registrations().stream()).distinct().count() == 31, "members");
  }

  private double power(int owner) {
    var snap = new EquipmentSnapshot(owner, List.of(), "test-unarmed", Map.of());
    return panel.calculate("WARRIOR", 12, snap).values().get("AttackPower");
  }

  private Map<String, Double> attributes(int owner) {
    return CollectionPassiveService.bonuses(db, root, owner);
  }

  private void put(int owner, String crest, int slot, int n, boolean material) throws Exception {
    String effect = "REGISTER_CREST";
    if (material) {
      effect = "MAKE_SPECIFIC_CREST";
    }
    serial++;
    execute("""
        INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped)
        SELECT ?,m.tab_value,?,?,?,22,i.Id,i.row_id,i.Grade,100,?,0 FROM ItemInfo i
        JOIN inventory_tab_map m ON m.code=i.InventoryTab
        WHERE i.UsableInfo_Params_key='CrestId' AND i.UsableInfo_Params_value=? AND i.UsableInfo_UseEffect=?
        ORDER BY i.row_id LIMIT 1
        """, owner, OpcodeHash.hash16("item_" + slot), slot, serial, n, crest, effect);
    check(value("SELECT COUNT(*) FROM character_inventory WHERE item_serial=" + serial) == 1, "static lookup");
  }

  private boolean register(int owner, int slot, String expected) throws Exception {
    var request = Phase9EndgameAndWaterRegression.request(0x5B01, new PacketWriter().u32(slot).toByteArray());
    var game = new Phase9Endgame(db, owner, root, Clock.systemUTC());
    var response = Phase9GameplayRouter.dispatch(game, request, null, owner, System.nanoTime());
    check(response.opcode() == 0x7B99, "opcode");
    var input = ByteBuffer.wrap(response.body()).order(ByteOrder.LITTLE_ENDIAN);
    int status = input.getInt();
    int count = Short.toUnsignedInt(input.getShort());
    check((status == 0 || status == 1) && count > 0 && input.remaining() == 2 * count, "header");
    byte[] text = new byte[(count - 1) * 2];
    input.get(text);
    check(input.getShort() == 0, "string terminator");
    if (status == 0) {
      check(Phase9BinaryVerifier.verify(0x5B01, response.body()), "original decoder");
      check(expected.equals(new String(text, StandardCharsets.UTF_16LE)), "wrong crest");
    } else {
      check(text.length == 0, "refusal contents");
    }
    return status == 0;
  }

  private void race(String crest) throws Exception {
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var jobs = new ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int index = 0; index < 2; index++) {
        jobs.add(pool.submit(() -> {
          barrier.await(10, TimeUnit.SECONDS);
          return register(1, 0, crest);
        }));
      }
      boolean first = jobs.getFirst().get(20, TimeUnit.SECONDS);
      boolean second = jobs.getLast().get(20, TimeUnit.SECONDS);
      check(first != second, "exactly one registration");
    }
    check(value(OPENED) == 1 && value(LEDGER) == 2, "single receipt");
    CrestSlotWitness.verify(db, 1, 0, 1);
    check(value("SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3") == 1, "maker");
  }


  private void denyFreeUnlock(Entry pair) throws Exception {
    var cat = CollectionPassiveService.Category.CREST;
    check(!CollectionPassiveService.unlock(db, root, 10, cat, pair.id()), "unearned collection");
    var game = new Phase9Endgame(db, 1, root, Clock.systemUTC());
    game.bookmark(pair.id(), true);
    try {
      game.collect(pair.id());
      throw new AssertionError("free bookmark");
    } catch (IllegalArgumentException expected) {
      check(value(OPENED) == 0 && attributes(1).isEmpty(), "no free reward");
    }
    execute("INSERT INTO p4_account_collection(account_id,category,collection_id) VALUES(30,'CREST',?)",
        pair.id());
    check(attributes(4).isEmpty(), "an old group row cannot replace registration");
  }

  private void failedLastMember(String member, String group) throws Exception {
    execute("CREATE TABLE fail_crest(collection_id TEXT NOT NULL, enabled INTEGER NOT NULL)");
    execute("INSERT INTO fail_crest VALUES(?,1)", group);
    execute("""
        CREATE TRIGGER refuse_bonus BEFORE INSERT ON p4_account_collection
          WHEN NEW.account_id=10 AND EXISTS(SELECT 1 FROM fail_crest
            WHERE enabled=1 AND collection_id=NEW.collection_id)
          BEGIN SELECT RAISE(IGNORE); END
        """);
    check(!register(2, 1, member), "failure after consumption");
    check(value(OPENED) == 1 && value(LEDGER) == 4, "registration and both journal sides rolled back");
    check(value("SELECT count(*) FROM p9_traits WHERE owner=2") == 0, "trait was not granted");
    check(attributes(1).isEmpty() && attributes(2).isEmpty(), "unearned attributes");
    CrestSlotWitness.verify(db, 2, 1, 1);
    execute("UPDATE fail_crest SET enabled=0");
  }

  private void invalidItems(String member) throws Exception {
    put(4, member, 0, 1, true);
    for (int slot = 1; slot <= 10; slot++) {
      put(4, member, slot, 1, false);
    }
    put(4, member, 8, 1, false);
    String base = "UPDATE character_inventory SET ";
    String on = " WHERE character_id=4 AND slot_index=?";
    execute(base + "item_id='mismatch'" + on, 1);
    execute(base + "expire_time='1999-12-31'" + on, 2);
    execute(base + "equipped=1" + on, 3);
    execute(base + "tab=3" + on, 4);
    execute(base + "stack_count=10000" + on, 5);
    execute(base + "stack_count=0" + on, 6);
    execute(base + "stack_count=1.5" + on, 7);
    execute(base + "item_serial=?" + on, serial - 1, 9);
    for (int slot = 0; slot <= 11; slot++) {
      check(!register(4, slot, member), "invalid item slot " + slot);
    }
    check(!register(4, 4096, member), "out of range");
    check(value("SELECT count(*) FROM character_inventory WHERE character_id=4") == 12, "unchanged");
    check(value("SELECT count(*) FROM p9_traits WHERE owner=4") == 0, "no implicit grant");
    check(value(OPENED) == 3 && value(LEDGER) == 6, "invalid item side effects");
    check(attributes(4).isEmpty(), "invalid collection");
  }

  private void pairTest(Entry pair, BufferedWriter report) throws Exception {
    var ids = pair.registrations().stream().sorted().toList();
    String first = ids.getFirst();
    String last = ids.getLast();
    double before = power(1);
    check(before > 0 && before == power(2) && before == power(3), "unarmed control");
    denyFreeUnlock(pair);
    put(1, first, 0, 1, true);
    put(1, first, 0, 2, false);
    race(first);
    check(!register(1, 0, first), "repeat on stack");
    put(3, last, 1, 1, false);
    check(register(3, 1, last), "different account");
    put(2, last, 1, 1, false);
    check(attributes(1).isEmpty() && attributes(3).isEmpty(), "cross-account isolation");
    failedLastMember(last, pair.id());
    double partial = power(1);
    check(before == partial && before == power(2), "partial set and rollback");
    check(register(2, 1, last), "unlock from second role");
    CrestSlotWitness.verify(db, 2, 1, 0);
    check(!register(2, 1, last), "repeat after emptying");
    check(value(OPENED) == 3 && value(LEDGER) == 6, "second member and group");
    double complete = power(1);
    check(complete == before + pair.rewardStatus().get("AttackPower"), "attack delta");
    check(complete == power(2) && before == power(3) && before == power(4), "passive scope");
    check(attributes(1).equals(pair.rewardStatus()) && attributes(2).equals(attributes(1)), "all stats");
    put(2, first, 2, 1, false);
    check(!register(2, 2, first), "same account duplicate");
    CrestSlotWitness.verify(db, 2, 2, 1);
    invalidItems(first);
    report.write("attack\t" + before + "\t" + partial + "\t" + complete + "\n");
  }

  private void remaining(Entry pair, long seed) throws Exception {
    var ids = new ArrayList<String>();
    for (var group : sets) {
      if (!group.id().equals(pair.id())) {
        ids.addAll(group.registrations());
      }
    }
    Collections.shuffle(ids, new Random(seed));
    var claimed = new java.util.HashSet<>(pair.registrations());
    int slot = 1;
    for (String id : ids) {
      put(1, id, ++slot, 1, false);
      check(register(1, slot, id), "consume set member");
      CrestSlotWitness.verify(db, 1, slot, 0);
      check(claimed.add(id), "catalogue collision");
      var expected = new TreeMap<String, Double>();
      long completed = 0;
      for (var group : sets) {
        if (claimed.containsAll(group.registrations())) {
          completed++;
          group.rewardStatus().forEach((name, value) -> expected.merge(name, value, Double::sum));
        }
      }
      check(value(OPENED) == claimed.size() + completed, "not too early and not too late");
      check(expected.equals(attributes(1)) && expected.equals(attributes(2)), "account panel");
      check(attributes(3).isEmpty() && attributes(4).isEmpty(), "other accounts");
    }
  }

  private void durableChecks() throws Exception {
    check(value(OPENED) == 42 && value(LEDGER) == 64, "member, group and journal totals");
    check(value("SELECT count(*) FROM p9_traits WHERE k LIKE 'crest:%' AND v=1") == 32, "roles");
    check(value("SELECT count(DISTINCT item_uid) FROM economy_double_entry_journal") == 32, "UID count");
    check(value("""
        SELECT count(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal
          GROUP BY tx_id,pair_no HAVING count(*)!=2 OR sum(delta_amount)!=0 OR sum(side)!=0
          OR count(DISTINCT item_uid)!=1 OR min(delta_amount)!=-1 OR max(delta_amount)!=1)
        """) == 0, "two balanced rows for every UID");
    check(value("""
        SELECT count(*) FROM economy_double_entry_journal
          WHERE sink_account!='system:crest' OR reason_opcode!=23297 OR balance_after<0
        """) == 0, "single sink");
    check(value("SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign keys");
    check(value("SELECT count(*) FROM pragma_integrity_check WHERE integrity_check!='ok'") == 0, "database");
    check(!attributes(1).isEmpty() && attributes(1).equals(attributes(2)), "account passives");
    check(attributes(3).isEmpty() && attributes(4).isEmpty(), "no effects for incomplete sets");
    check(power(1) == power(2) && power(1) > power(3) && power(3) == power(4), "panel");
    CrestSlotWitness.verify(db, 1, 0, 1);
    CrestSlotWitness.verify(db, 2, 1, 0);
    CrestSlotWitness.verify(db, 2, 2, 1);
  }

  private static String fingerprint(String text) throws Exception {
    byte[] value = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(value);
  }

  private void exportItems(BufferedWriter out) throws Exception {
    String query = """
        SELECT Id,UsableInfo_Params_value,UsableInfo_UseEffect,InventoryTab FROM ItemInfo
        WHERE UsableInfo_Params_key='CrestId' ORDER BY Id
        """;
    try (var c = db.open();
        var stmt = c.createStatement();
        var r = stmt.executeQuery(query)) {
      while (r.next()) {
        String effect = r.getString(3);
        String tab = r.getString(4);
        check(effect.matches("REGISTER_CREST|MAKE_SPECIFIC_CREST"), "effect");
        check(tab.matches("CONSUME_TAB|MATERIAL_TAB"), "tab");
        out.write(effect + "\t" + fingerprint(r.getString(1)) + "\t" + fingerprint(r.getString(2)));
        out.write("\t" + tab + "\n");
      }
    }
  }

  private void exportSignals(BufferedWriter out) throws Exception {
    for (var group : sets) {
      String key = fingerprint(group.id());
      for (String id : group.registrations().stream().sorted().toList()) {
        out.write("member\t" + key + "\t" + fingerprint(id) + "\t1\n");
      }
      for (var stat : new TreeMap<>(group.rewardStatus()).entrySet()) {
        out.write("effect\t" + key + "\t" + fingerprint(stat.getKey()) + "\t" + stat.getValue() + "\n");
      }
    }
    for (int owner : List.of(1, 2)) {
      for (var e : new TreeMap<>(attributes(owner)).entrySet()) {
        out.write("total\t" + owner + "\t" + fingerprint(e.getKey()) + "\t" + e.getValue() + "\n");
      }
    }
    exportItems(out);
  }

  private void trial(long seed) throws Exception {
    initialize();
    CrestSlotWitness.invalidDefinitions();
    var pair = sets.stream().filter(set -> set.id().equals("CrestGruop_Raid")).findFirst().orElseThrow();
    check(pair.registrations().size() == 2, "raid pair");
    try (var out = fresh("first.tsv")) {
      pairTest(pair, out);
      remaining(pair, seed);
      durableChecks();
      exportSignals(out);
    }
  }

  private static BufferedWriter fresh(String name) throws Exception {
    return Files.newBufferedWriter(Path.of(name), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
  }

  private static void verifyIsolated(Path file, String marker, boolean first) throws Exception {
    var root = Path.of("").toRealPath();
    check(root.getFileName().toString().startsWith("crest-test-"), "test workspace");
    check(file.toRealPath().equals(root.resolve("test-only.db")) && !Files.isSymbolicLink(file), "fixture");
    check(marker.matches("[a-f0-9]{32}"), "test nonce");
    var url = "jdbc:sqlite:" + file.toUri() + "?mode=ro&immutable=1";
    try (var c = DriverManager.getConnection(url); var stmt = c.createStatement()) {
      try (var r = stmt.executeQuery("SELECT nonce FROM crest_test_boundary")) {
        check(r.next() && marker.equals(r.getString(1)) && !r.next(), "isolation marker");
      }
      String test = "SELECT count(*) FROM account";
      if (!first) {
        test += " WHERE login NOT IN ('unit-a','unit-b','history')";
      }
      try (var r = stmt.executeQuery(test)) {
        check(r.next() && r.getInt(1) == 0, "not a clean test profile");
      }
    }
  }

  public static void main(String[] args) throws Exception {
    check(args.length == 4 && args[0].matches("play|reload"), "mode, root, nonce, seed");
    boolean play = args[0].equals("play");
    var file = Path.of("test-only.db").toAbsolutePath();
    verifyIsolated(file, args[2], play);
    var settings = new Properties();
    settings.setProperty("singleplayer.rebalance.enabled", "true");
    try (var db = new Database(file.toString(), SoloBalance.from(settings))) {
      db.applySchema();
      FeatureSchema.apply(db, args[1]);
      Phase9Endgame.install(db);
      var test = new ZenithCrestRegression(db, args[1]);
      if (play) {
        test.trial(Long.parseLong(args[3]));
      } else {
        test.durableChecks();
        try (var out = fresh("reloaded.tsv")) {
          test.exportSignals(out);
        }
      }
    }
    System.out.println("CREST " + args[0] + " PASS pid=" + ProcessHandle.current().pid());
  }
}
