// 【模块职责】用真实数据配方验证分解保险箱容量、双击幂等和原子归还。
// 【上游入口与下游输出】在新建隔离库调用普通 DisassembleService；比较金钱、道具、双录与快照。
// 【线程模型与不变量】同一授权角色的两个正常赎回请求竞争，只有一个可以提交。
// 【安全修改指南】不得使用真实玩家存档，测试创建装备不代表养成路径或原生三珠验收。
package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.world.quest.QuestXmlCorpus;

public final class SalvageVaultCapacityTrial {
  private static final long OWNER = 1;
  private static final String WEAPON = "EQ_BlueSpring_75_01_Sword_00";
  private static final String TICKET = "Ticket_Rg09_Entrance_LEGENDARY_Bind";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final int ORIGINAL_FEE = 1068;
  private static final long START_GOLD = 200000;
  private static final int BATCH = 32;
  private static final String PROJECTED = "dcbe5c999e54ba86cfef8091515fcb9981f1c4c09e56d18fb8cae78ad2a57208";

  private SalvageVaultCapacityTrial() {}

  public static void main(String[] args) throws Exception {
    Path seed = Path.of(args[0]).toRealPath();
    Path output = Path.of(args[1]).toRealPath();
    Path resource = Path.of(args[2]).toRealPath();
    need(PROJECTED.equals(QuestXmlCorpus.digest(seed)), "Unexpected read-only seed");
    need(output.getFileName().toString().startsWith("owned-vault-") && !output.startsWith(resource),
        "Use private temporary output");
    try (var entries = Files.list(output)) {
      need(entries.findAny().isEmpty(), "Require an empty test directory");
    }
    Path runtime = Files.copy(seed, output.resolve("test-only.db"));
    SoloBalance rules = SoloBalance.from(new Properties());
    need(rules.enabled(), "Need enabled solo in test process");
    try (Database db = new Database(runtime.toString(), rules)) {
      db.applySchema();
      EquipmentMigration.apply(db, resource.toString());
      InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
      initialize(db);
      run(db, resource);
    }
  }

  private static void initialize(Database db) throws Exception {
    EconomyTransaction.write(db, connection -> {
      try (var sql = connection.createStatement()) {
        sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'vault-capacity-fixture','')");
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(1,1,0,'VaultCapacity',0,75,200000)");
        addColumn(connection, "option_choice", "option_choice TEXT");
        addColumn(connection, "expire_time", "expire_time TEXT");
        addColumn(connection, "tab", "tab INTEGER NOT NULL DEFAULT 0");
        sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
        sql.execute("""
            INSERT INTO inventory_tab_map(code,tab_value,scope)
            SELECT code,tab,scope FROM (
              SELECT 'EQUIPMENT_TAB' AS code,0 AS tab,'ROLE' AS scope
              UNION ALL SELECT 'CONSUME_TAB',1,'ROLE' UNION ALL SELECT 'MATERIAL_TAB',3,'ROLE')
            WHERE NOT EXISTS(SELECT 1 FROM inventory_tab_map t WHERE t.tab_value=tab)
            """);
        sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion "
            + "(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      }
      return null;
    });
  }

  private static void addColumn(Connection connection, String field, String declaration) throws SQLException {
    if (SalvageVaultSnapshot.count(connection,
        "SELECT count(*) FROM pragma_table_info('character_inventory') WHERE name=?", field) == 0) {
      try (var sql = connection.createStatement()) {
        sql.execute("ALTER TABLE character_inventory ADD COLUMN " + declaration);
      }
    }
  }

  private static void run(Database db, Path resource) throws Exception {
    var dice = new CountingRandom();
    var service = new DisassembleService(db, new SalvageFormulas(resource), dice);
    var vault = new SalvageRecoveryVault(db);
    var expected = new java.util.TreeMap<String, Integer>();
    for (int index = 0; index < 2; index++) {
      add(expected, service.execute(OWNER, placeBatch(db, index, BATCH)));
    }
    need(expected.equals(java.util.Map.of(TICKET, 1980, STONE, 64, "EnhanceStone_Expand_75_ACBind", 13)),
        "The authoritative fixed-seed recipe distribution changed");
    need(vault.offers(OWNER).size() == 64, "64 entries were not actually captured");
    var pending = placeBatch(db, 2, 1);
    long charged = START_GOLD - 64L * ORIGINAL_FEE;
    checkWalletAndStock(db, charged, expected, 1);
    int draws = dice.draws;
    expectRejected(() -> service.execute(OWNER, pending), "65th operation must fail without loss");
    need(vault.offers(OWNER).size() == 64 && dice.draws == draws, "capacity refusal changed vault or RNG");
    checkWalletAndStock(db, charged, expected, 1);
    long ticket = vault.offers(OWNER).getFirst().ticket();
    var toReturn = recordedCompensation(db, ticket);
    need(parallelRestore(vault, ticket) == 1, "the same receipt was restored more than once");
    toReturn.forEach((item, qty) -> expected.compute(item, (key, current) -> current - qty));
    expected.values().removeIf(qty -> qty == 0);
    checkWalletAndStock(db, charged + ORIGINAL_FEE, expected, 2);
    need(vault.offers(OWNER).size() == 63, "one receipt did not retire");
    add(expected, service.execute(OWNER, pending));
    checkWalletAndStock(db, charged, expected, 1);
    need(vault.offers(OWNER).size() == 64, "cleared slot was not usable");
    requireBalancedJournal(db);
    System.out.printf("pid=%d captures=65 maxActive=64 refusedAtCap=true sameRng=true duplicateWinners=1 "
        + "grants=%s wallet=%d exactActualRecipe=true%n", ProcessHandle.current().pid(), expected, charged);
  }

  private static void add(java.util.Map<String, Integer> planned, DisassembleService.Result result) {
    for (var grant : result.grants()) {
      planned.merge(grant.item().itemId(), grant.added(), Math::addExact);
    }
  }

  private static java.util.Map<String, Integer> recordedCompensation(Database db, long ticket)
      throws SQLException {
    var output = new java.util.TreeMap<String, Integer>();
    try (var connection = db.open(); var read = connection.prepareStatement("""
        SELECT item_id,qty FROM p14_salvage_recovery_return WHERE ticket=? ORDER BY item_id
        """)) {
      read.setLong(1, ticket);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          output.put(rows.getString(1), rows.getInt(2));
        }
      }
    }
    need(!output.isEmpty(), "Expected occupied ticket");
    return output;
  }

  private static final class CountingRandom implements java.util.random.RandomGenerator {
    private final SplittableRandom standard = new SplittableRandom(0);
    private int draws;

    @Override
    public long nextLong() {
      draws++;
      return standard.nextLong();
    }

    @Override
    public double nextDouble() {
      draws++;
      return standard.nextDouble();
    }

    @Override
    public int nextInt(int origin, int bound) {
      draws++;
      return standard.nextInt(origin, bound);
    }
  }

  private static List<DisassembleService.Slot> placeBatch(Database db, int batch, int count) throws Exception {
    return EconomyTransaction.write(db, connection -> {
      var slots = new ArrayList<DisassembleService.Slot>();
      try (PreparedStatement seed = connection.prepareStatement("""
          INSERT INTO character_inventory(character_id,item_row_id,item_id,tab,slot_key,slot_index,
                 item_serial,item_serial_hi,stack_count,grade,durability,enhance_level)
          SELECT ?,row_id,Id,0,?,?,?,1,1,Grade,63.5,13 FROM ItemInfo WHERE Id=?
          """)) {
        for (int slot = 0; slot < count; slot++) {
          seed.setLong(1, OWNER);
          seed.setInt(2, slot);
          seed.setInt(3, slot);
          seed.setInt(4, 5000 + batch * BATCH + slot);
          seed.setString(5, WEAPON);
          need(seed.executeUpdate() == 1, "Original weapon catalogue definition must be unique");
          slots.add(new DisassembleService.Slot(0, slot));
        }
      }
      return List.copyOf(slots);
    });
  }

  private static int parallelRestore(SalvageRecoveryVault vault, long ticket) throws Exception {
    var ready = new CountDownLatch(2);
    try (var work = Executors.newFixedThreadPool(2)) {
      var first = work.submit(() -> restoreOnce(vault, ticket, ready));
      var second = work.submit(() -> restoreOnce(vault, ticket, ready));
      return first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS);
    }
  }

  private static int restoreOnce(SalvageRecoveryVault vault, long ticket, CountDownLatch ready) throws Exception {
    ready.countDown();
    need(ready.await(5, TimeUnit.SECONDS), "parallel workers not ready");
    try {
      return vault.restore(OWNER, ticket).item().count();
    } catch (IllegalArgumentException retired) {
      if (!"No active recovery for this character".equals(retired.getMessage())) {
        throw retired;
      }
      return 0;
    }
  }

  private static void checkWalletAndStock(
      Database db, long gold, java.util.Map<String, Integer> materials, int weapons) throws SQLException {
    try (var connection = db.open()) {
      need(gold == EconomyTransaction.wallet(connection, OWNER), "Wallet changed outside actual fees");
      for (var item : materials.entrySet()) {
        checkCount(connection, item.getKey(), item.getValue());
      }
      checkCount(connection, WEAPON, weapons);
      String total = "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?";
      long expected = weapons + materials.values().stream().mapToInt(Integer::intValue).sum();
      need(SalvageVaultSnapshot.count(connection, total, OWNER) == expected, "Unexpected extra assets");
    }
  }

  private static void checkCount(Connection connection, String item, int expected) throws SQLException {
    String sql = "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?";
    need(SalvageVaultSnapshot.count(connection, sql, OWNER, item) == expected, "Wrong stock quantity " + item);
  }

  private static void requireBalancedJournal(Database db) throws SQLException {
    try (var connection = db.open()) {
      String sql = """
          SELECT count(*) FROM (
            SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
            HAVING SUM(delta_amount)<>0 OR count(*)<>2
          )
          """;
      need(SalvageVaultSnapshot.count(connection, sql) == 0, "Unbalanced recovery change");
    }
  }

  private interface Attempt {
    void run() throws Exception;
  }

  private static void expectRejected(Attempt work, String message) throws Exception {
    try {
      work.run();
    } catch (IllegalArgumentException expected) {
      need("Full salvage recovery vault".equals(expected.getMessage()), expected.getMessage());
      return;
    }
    throw new AssertionError(message);
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
