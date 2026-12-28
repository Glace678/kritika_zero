// 【模块职责】在全新隔离库验证真实鉴定、分解、赎回和缺料回滚。
// 【上游入口与下游输出】输入固定摘要的零玩家静态投影和原版资源，输出一条包含原生摘要的回执。
// 【线程模型与不变量】临时库由单进程独占；不共享玩家数据；赎回后原物品序列号和编码必须不变。
// 【安全修改指南】四条属性是面板状态，不是原生鉴定数组；保持宝石为空，不以它签署完整 GV-107。
package org.jfzr.economy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;

public final class SalvageVaultRestoreTrial {
  private static final String SEED = "dcbe5c999e54ba86cfef8091515fcb9981f1c4c09e56d18fb8cae78ad2a57208";
  // New exact projection from registered WinCloud ItemInfo and disassembly rows. The old fixture
  // stays independently pinned; neither mode accepts an arbitrary database or existing player save.
  private static final String CURRENT_SEED =
      "24f8052abe1e564404eccbe90ebcb6792a0f66fdfc71f685c6334d0941360c6c";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String CRYSTAL = "material_GreenLapis_Crystal";
  private static final String TICKET = "Ticket_Rg09_Entrance_LEGENDARY_Bind";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final long OWNER = 1L;
  private static final long STOCK_UID = (1L << 32) | 1255L;
  private static final String STOCK_QUERY =
      "SELECT (item_serial_hi << 32) | (item_serial & 4294967295) FROM character_inventory WHERE id=1";
  private static final String LEDGER_QUERY = "SELECT count(*) FROM economy_ledger_tx";
  private record Snapshot(byte[] wire, List<String> attributes) {}
  private record Trial(Snapshot before, String restored, long refusedTicket) {}

  private SalvageVaultRestoreTrial() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 5 && args[0].equals("--identify-write-fault")) {
      Path resource = Path.of(args[3]).toRealPath();
      Path file = copyPinnedSeed(Path.of(args[1]), Path.of(args[2]), resource,
          "68b1c82fc3d8b9b399b1f3a2e9faec334c6c65b83caf979b5b814758010c1808", 36864);
      identifyWriteFault(file, resource, args[4]);
      return;
    }
    boolean comparePrior = args.length == 4 && args[0].equals("--compare-prior-equipment");
    if (args.length == 4 && (args[0].equals("--current-equipment") || comparePrior)) {
      Path resource = Path.of(args[3]).toRealPath();
      Path file = copyPinnedSeed(Path.of(args[1]), Path.of(args[2]), resource, CURRENT_SEED, 618496);
      currentEquipment(file, resource, comparePrior);
      return;
    }
    require(args.length == 3, "expected seed, fresh output directory, original Resource");
    Path resource = Path.of(args[2]).toRealPath();
    Path database = copyPinnedSeed(Path.of(args[0]), Path.of(args[1]), resource, SEED, 937984);
    SoloBalance solo = SoloBalance.from(new Properties());
    require(solo.enabled() && Boolean.getBoolean("jfzr.p14.salvageRecoveryVault"), "explicit opt-in");
    Trial evidence = exercise(database, resource, solo);
    Snapshot before = evidence.before();
    System.out.printf(
        "pid=%d uid=%d bytes=%d before=%s reopened=%s raw=%s duplicateRejected=true "
            + "missingMaterialRollback=true retainedTicket=%d%n",
        ProcessHandle.current().pid(), STOCK_UID, before.wire().length, hex(before.wire()),
        evidence.restored(), String.join(",", before.attributes()), evidence.refusedTicket());
  }

  private static Path copyPinnedSeed(
      Path seedInput, Path outputInput, Path resource, String expected, long length) throws Exception {
    Path seed = seedInput.toAbsolutePath().normalize();
    Path output = outputInput.toAbsolutePath().normalize();
    require(seed.equals(seed.toRealPath()) && Files.isRegularFile(seed, LinkOption.NOFOLLOW_LINKS),
        "expected direct compact seed");
    require(output.equals(output.toRealPath()) && Files.isDirectory(output)
        && !output.startsWith(resource) && !resource.startsWith(output) && !seed.startsWith(output),
        "isolate output from input paths");
    try (var files = Files.list(output)) {
      require(files.findAny().isEmpty(), "output must be empty");
    }
    require(Files.size(seed) == length && expected.equals(hex(Files.readAllBytes(seed))), "wrong compact seed");
    Path database = output.resolve("test-only.db");
    Files.copy(seed, database);
    require(expected.equals(hex(Files.readAllBytes(database))), "copy differs from seed");
    return database;
  }

  private static void currentEquipment(Path file, Path resource, boolean comparePrior)
      throws Exception {
    var solo = SoloBalance.from(new Properties());
    try (var database = new Database(file.toString(), solo);
        var connection = database.open();
        var statement = connection.createStatement()) {
      EquipmentMigration.apply(database, resource.toString());
      setup(statement);
      var service = new RepairAndOptionService(database, resource);
      String malformed = checkMissingValue(service, connection, statement);
      String expectedFailure = comparePrior ? "NullPointerException" : "IllegalArgumentException";
      require(expectedFailure.equals(malformed), "source metadata rejection: " + malformed);
      var identified = service.identifyBag(OWNER, 0, 5, 2L);
      require(identified.rolls().size() == 4 && identified.wallet() == 44900, "exact identify outputs");
      require(quantity(connection, SHARD) == 0 && quantity(connection, CRYSTAL) == 0, "identify costs");
      List<String> originalStats = attributes(statement);
      require(originalStats.size() == 4, "persisted identified attributes");
      try {
        service.identifyBag(OWNER, 0, 5, 2L);
        throw new AssertionError("duplicate identify accepted");
      } catch (IllegalArgumentException expected) {
        require("Wrong identify state".equals(expected.getMessage()), "specific duplicate exclusion");
      }
      require(originalStats.equals(attributes(statement)) && gold(statement) == 44900,
          "ordinary replay changed inventory");
      statement.executeUpdate("UPDATE game_character SET gold=1000000 WHERE id=1");
      var repaired = service.repair(OWNER, 1L);
      var full = service.repair(OWNER, 1L);
      require(repaired.repaired().size() == 1 && repaired.fee() > 0, "repair charged once");
      require(full.fee() == 0 && full.repaired().isEmpty() && full.wallet() == repaired.wallet(),
          "second repair free");
      require(repaired.wallet() == 1000000L - repaired.fee(), "repair wallet");
      require(number(statement, "SELECT durability FROM character_inventory WHERE id=1") == 100, "durability restored");
      System.out.println("CURRENT_EQUIPMENT " + org.jfzr.admin.AdminSupport.json(java.util.Map.of(
          "malformed", malformed, "identify_wallet", identified.wallet(), "rolls", identified.rolls(),
          "persisted_attributes", originalStats, "repair_fee", repaired.fee(), "closed_wallet", full.wallet())));
    }
    try (var reopened = new Database(file.toString(), solo);
        var connection = reopened.open();
        var statement = connection.createStatement()) {
      require(attributes(statement).size() == 4, "identified attributes lost across reopen");
      require(number(statement, "SELECT durability FROM character_inventory WHERE id=1") == 100, "repair not persisted");
    }
  }

  private static void identifyWriteFault(Path file, Path resource, String fault) throws Exception {
    try (var database = new Database(file.toString(), SoloBalance.from(new Properties()));
        var connection = database.open(); var statement = connection.createStatement()) {
      EquipmentMigration.apply(database, resource.toString());
      setup(statement);
      var service = new RepairAndOptionService(database, resource);
      if (fault.equals("wear")) {
        wearWriteFault(service, statement);
        return;
      }
      String trigger = switch (fault) {
        case "insert" -> "BEFORE INSERT ON equipment_instance_status WHEN NEW.instance_id=1";
        case "flag" -> "BEFORE UPDATE OF option_choice ON character_inventory WHEN OLD.id=1";
        case "delete" -> identifyDeleteFault(statement);
        default -> throw new IllegalArgumentException(fault);
      };
      var oldStats = attributes(statement);
      statement.execute("CREATE TRIGGER ignored_identification " + trigger + " BEGIN SELECT RAISE(IGNORE); END");
      try {
        service.identifyBag(OWNER, 0, 5, 2L);
        throw new AssertionError("false successful identification fault=" + fault
            + " gold=" + gold(statement) + " status=" + attributes(statement).size());
      } catch (java.sql.SQLException expected) {
        require(expected.getMessage().contains("identification")
            || expected.getMessage().contains("Identification"), expected.toString());
      }
      require(gold(statement) == 50000 && oldStats.equals(attributes(statement)), "fault lost prior state");
      require(quantity(connection, SHARD) == 61 && quantity(connection, CRYSTAL) == 51, "fault lost materials");
      long marked = number(statement,
          "SELECT count(*) FROM character_inventory WHERE id=1 AND option_choice='p3:SDB-identify'");
      require(marked == 0, "fault persisted flag");
      statement.execute("DROP TRIGGER ignored_identification");
      var result = service.identifyBag(OWNER, 0, 5, 2L);
      require(result.wallet() == 44900 && result.rolls().size() == 4 && attributes(statement).size() == 4,
          "retry did not write original values exactly once");
      require(quantity(connection, SHARD) == 0 && quantity(connection, CRYSTAL) == 0, "retry costs");
      System.out.println("PASS identification write failure rolled back and retry persisted exactly four values: "
          + fault);
    }
  }

  private static void wearWriteFault(RepairAndOptionService service, Statement statement) throws Exception {
    statement.executeUpdate("UPDATE character_inventory SET equipped=1 WHERE id=1");
    statement.executeUpdate("INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) "
        + "SELECT 1,'MAIN_WEAPON',item_row_id,1 FROM character_inventory WHERE id=1");
    statement.execute("CREATE TRIGGER ignored_wear BEFORE UPDATE OF durability ON character_inventory "
        + "WHEN OLD.id=1 BEGIN SELECT RAISE(IGNORE); END");
    try {
      service.wear(OWNER, 1L, RepairAndOptionService.Wear.WEAPON_HIT);
      throw new AssertionError("false successful wear fault durability=" + durability(statement));
    } catch (java.sql.SQLException expected) {
      require(expected.getMessage().equals("Wear durability not persisted"), expected.toString());
    }
    require(durability(statement) == 63.5, "fault changed wear");
    statement.execute("DROP TRIGGER ignored_wear");
    double next = service.wear(OWNER, 1L, RepairAndOptionService.Wear.WEAPON_HIT);
    require(next <= 63.5 && next == durability(statement), "wear retry not persisted");
    require(gold(statement) == 50000, "wear affected wallet");
    statement.executeUpdate("UPDATE game_character SET gold=1000000 WHERE id=1");
    var repaired = service.repair(OWNER, 1L);
    var full = service.repair(OWNER, 1L);
    require(repaired.fee() > 0 && repaired.wallet() == 1000000 - repaired.fee(), "repair price");
    require(full.fee() == 0 && full.wallet() == repaired.wallet() && durability(statement) == 100,
        "normal repair and repeat");
    System.out.println("PASS normal weapon wear write failure rollback and retry, normal repair once");
  }

  private static double durability(Statement statement) throws Exception {
    try (var row = statement.executeQuery("SELECT durability FROM character_inventory WHERE id=1")) {
      require(row.next(), "missing fixture gear");
      return row.getDouble(1);
    }
  }

  private static String identifyDeleteFault(Statement statement) throws Exception {
    statement.executeUpdate("""
        INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)
        VALUES(1,'STATUS','RetiredProofOnly',2,'p3:SDB-identify')
        """);
    return "BEFORE DELETE ON equipment_instance_status WHEN OLD.status_key='RetiredProofOnly'";
  }

  private static String checkMissingValue(
      RepairAndOptionService service, Connection connection, Statement statement) throws Exception {
    String keys, values;
    try (var read = connection.prepareStatement(
        "SELECT EquipInfo_Status_key,EquipInfo_Status_value FROM ItemInfo WHERE Id=?")) {
      read.setString(1, GEAR);
      try (var row = read.executeQuery()) {
        require(row.next(), "original seed gear missing");
        keys = row.getString(1);
        values = row.getString(2);
      }
    }
    String change = "UPDATE ItemInfo SET EquipInfo_Status_key=?,EquipInfo_Status_value=? WHERE Id=?";
    try (var update = connection.prepareStatement(change)) {
      update.setString(1, "AttackPower");
      update.setString(2, null);
      update.setString(3, GEAR);
      require(update.executeUpdate() == 1, "isolated malformed projection");
      try {
        service.identifyBag(OWNER, 0, 5, 2L);
        throw new AssertionError("unpaired status value accepted");
      } catch (IllegalArgumentException | NullPointerException rejected) {
        require(gold(statement) == 50000 && attributes(statement).isEmpty(), "malformed write changed data");
        require(quantity(connection, SHARD) == 61 && quantity(connection, CRYSTAL) == 51, "materials lost");
        return rejected.getClass().getSimpleName();
      } finally {
        update.setString(1, keys);
        update.setString(2, values);
        require(update.executeUpdate() == 1, "restore isolated good original");
      }
    }
  }

  private static Trial exercise(Path file, Path resource, SoloBalance solo) throws Exception {
    Snapshot before;
    try (var database = new Database(file.toString(), solo);
        var connection = database.open();
        var statement = connection.createStatement()) {
      EquipmentMigration.apply(database, resource.toString());
      bind(database, resource);
      setup(statement);
      before = identify(database, resource, connection, statement);
      var vault = new SalvageRecoveryVault(database);
      require(vault.offers(OWNER).isEmpty(), "vault initially empty");
      disassemble(database, resource, connection, statement);
      redeem(vault, connection, statement, before);
    }
    try (var database = new Database(file.toString(), solo);
        var connection = database.open();
        var statement = connection.createStatement()) {
      bind(database, resource);
      verifyRestored(connection, statement, before);
      String reopened = hex(item(connection));
      disassemble(database, resource, connection, statement);
      var vault = new SalvageRecoveryVault(database);
      long retained = refuseShortage(vault, connection, statement);
      return new Trial(before, reopened, retained);
    }
  }

  private static void bind(Database database, Path resource) {
    InventoryItemBusiness.bind(database, new EquipmentDao(database, resource.toString()));
  }

  private static void setup(Statement statement) throws Exception {
    statement.executeUpdate("INSERT INTO account(id,login,password_hash) VALUES(1,'isolated-proof','')");
    statement.executeUpdate("""
        INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)
        VALUES(1,1,0,'ProofOnly',0,75,50000)
        """);
    statement.execute("SELECT tab,option_choice,expire_time FROM character_inventory LIMIT 0");
    statement.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    statement.execute("""
        INSERT INTO inventory_tab_map(code,tab_value,scope)
        VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')
        """);
    statement.execute("""
        CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)
        """);
    seedItem(statement, GEAR, 0, 5, 1, 13);
    seedItem(statement, SHARD, 3, 6, 61, 0);
    seedItem(statement, CRYSTAL, 3, 7, 51, 0);
  }

  private static void seedItem(Statement statement, String item, int tab, int slot, int count, int enhancement)
      throws Exception {
    String insert = """
        INSERT INTO character_inventory(character_id,item_row_id,item_id,tab,slot_key,slot_index,
          item_serial,item_serial_hi,stack_count,grade,durability,enhance_level)
        SELECT 1,row_id,Id,%d,%d,%d,%d,1,%d,COALESCE(Grade,'LOW'),63.5,%d FROM ItemInfo WHERE Id='%s'
        """.formatted(tab, slot, slot, 1250 + slot, count, enhancement, item);
    require(statement.executeUpdate(insert) == 1, "unique original test definition: " + item);
  }

  private static Snapshot identify(Database database, Path resource, Connection connection, Statement statement)
      throws Exception {
    var result = new RepairAndOptionService(database, resource).identifyBag(OWNER, 0, 5, 2L);
    require(result.rolls().size() == 4 && result.wallet() == 44900, "actual identify result");
    require(quantity(connection, SHARD) == 0 && quantity(connection, CRYSTAL) == 0, "actual identify costs");
    List<String> rows = attributes(statement);
    byte[] wire = item(connection);
    require(rows.size() == 4 && wire.length == 529, "original rich fixture shape");
    require(number(statement, STOCK_QUERY) == STOCK_UID, "physical UID before salvage");
    var fields = NativeItemCodec.decode(wire).values();
    require(List.of().equals(fields.get("IdentifiedOptions")),
        "do not promote flat rows to native identified list");
    require("".equals(fields.get("PrimaryJewelId")) && "".equals(fields.get("SecondaryJewelId")),
        "no attached jewels");
    return new Snapshot(wire, rows);
  }

  private static void disassemble(Database database, Path resource, Connection connection, Statement statement)
      throws Exception {
    var service = new DisassembleService(database, new SalvageFormulas(resource), new SplittableRandom(0));
    var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
    require(result.wallet() == 43832 && result.fee() == 1068, "actual 1068 disassembly cost");
    require(quantity(connection, TICKET) == 30 && quantity(connection, STONE) == 1, "actual grant amounts");
    require(attributes(statement).isEmpty(), "gear rows gone during salvage");
  }

  private static void redeem(
      SalvageRecoveryVault vault, Connection connection, Statement statement, Snapshot before) throws Exception {
    List<SalvageRecoveryVault.Offer> offers = vault.offers(OWNER);
    require(offers.size() == 1, "one genuine salvage offer");
    var offer = offers.getFirst();
    require(offer.item().equals(GEAR) && offer.plus() == 13 && offer.originalFee() == 1068, "offer identity");
    var recovered = vault.restore(OWNER, offer.ticket());
    require(recovered.item().id() == 1 && recovered.returnedMaterials().size() == 2, "compensation source");
    verifyRestored(connection, statement, before);
    require(number(statement, LEDGER_QUERY) == 2, "committed disassembly and restore");
    requireRefusal(vault, offer.ticket(), "No active recovery for this character");
    require(number(statement, LEDGER_QUERY) == 2, "duplicate creates no ledger transaction");
    verifyRestored(connection, statement, before);
  }

  private static long refuseShortage(SalvageRecoveryVault vault, Connection connection, Statement statement)
      throws Exception {
    long ticket = vault.offers(OWNER).getFirst().ticket();
    try (var transaction = new WriteTxn(connection)) {
      RewardInventory.remove(connection, OWNER, TICKET, 1);
      transaction.commit();
    }
    require(quantity(connection, TICKET) == 29, "known material shortage");
    requireRefusal(vault, ticket, "Missing granted materials to return");
    require(quantity(connection, TICKET) == 29 && quantity(connection, STONE) == 1,
        "earlier stone debit rolled back");
    require(gold(statement) == 43832 && number(statement, LEDGER_QUERY) == 3, "wallet and ledger unchanged");
    require(number(statement, "SELECT count(*) FROM character_inventory WHERE id=1") == 0, "no partial gear restore");
    var offers = vault.offers(OWNER);
    require(offers.size() == 1 && offers.getFirst().ticket() == ticket, "ticket still available");
    return ticket;
  }

  private static void requireRefusal(SalvageRecoveryVault vault, long ticket, String expected) throws Exception {
    try {
      vault.restore(OWNER, ticket);
    } catch (IllegalArgumentException rejection) {
      require(expected.equals(rejection.getMessage()), "wrong refusal: " + rejection);
      return;
    }
    throw new AssertionError("recovery should refuse: " + expected);
  }

  private static void verifyRestored(
      Connection connection, Statement statement, Snapshot before) throws Exception {
    require(number(statement, STOCK_QUERY) == STOCK_UID, "original physical UID restored");
    require(Arrays.equals(before.wire(), item(connection)), "all original native bytes restored");
    require(before.attributes().equals(attributes(statement)), "all raw authority rows restored");
    require(gold(statement) == 44900, "exact refund");
    require(quantity(connection, TICKET) == 0 && quantity(connection, STONE) == 0,
        "exact compensation");
    require(number(statement, "SELECT count(*) FROM p14_salvage_recovery") == 0, "offer consumed");
  }

  private static byte[] item(Connection connection) throws Exception {
    var query = "SELECT id,item_row_id,option_choice FROM character_inventory WHERE id=1 AND item_id=?";
    try (var find = connection.prepareStatement(query)) {
      find.setString(1, GEAR);
      try (var row = find.executeQuery()) {
        require(row.next(), "expected genuine equipment row");
        var actual = new FeatureDb.InvRow(row.getLong(1), 5, 0, row.getLong(2), GEAR, 1, false, row.getString(3));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(connection, actual, 1));
      }
    }
  }

  private static List<String> attributes(Statement statement) throws Exception {
    var records = new ArrayList<String>();
    try (var items = statement.executeQuery("""
        SELECT kind,status_key,value,source FROM equipment_instance_status
        WHERE instance_id=1 ORDER BY kind,status_key
        """)) {
      while (items.next()) {
        long bits = Double.doubleToLongBits(items.getDouble(3));
        records.add(items.getString(1) + ":" + items.getString(2) + ":" + Long.toHexString(bits)
            + ":" + items.getString(4));
      }
    }
    return List.copyOf(records);
  }

  private static long quantity(Connection connection, String item) throws Exception {
    return RewardInventory.count(connection, OWNER, item);
  }

  private static long gold(Statement statement) throws Exception {
    return number(statement, "SELECT gold FROM game_character WHERE id=1");
  }

  private static long number(Statement statement, String query) throws Exception {
    try (var row = statement.executeQuery(query)) {
      require(row.next(), "missing numeric row");
      return row.getLong(1);
    }
  }

  private static String hex(byte[] value) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
  }

  private static void require(boolean condition, String message) throws IOException {
    if (!condition) {
      throw new IOException(message);
    }
  }
}
