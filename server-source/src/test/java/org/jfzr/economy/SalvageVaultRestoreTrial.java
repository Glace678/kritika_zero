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
    if (args.length == 0 || (args.length <= 2 && args[0].equals("--enchant-jewel-regression"))) {
      Path resource = args.length == 2
          ? Path.of(args[1]).toAbsolutePath().normalize()
          : Path.of("resource-minimal").toAbsolutePath().normalize();
      runEnchantAndJewelRegression(resource);
      return;
    }
    if ((args.length == 1 || args.length == 2) && args[0].equals("--expired-material-regression")) {
      Path resource = (args.length == 2 ? Path.of(args[1]) : Path.of("resource-minimal"))
          .toAbsolutePath().normalize();
      expiredMaterialRegression(resource);
      return;
    }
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

  private static void runEnchantAndJewelRegression(Path resource) throws Exception {
    String prevVault = System.getProperty("jfzr.p14.salvageRecoveryVault");
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    Path tempDir = Files.createTempDirectory("jfzr-salvage-enchant-jewel-");
    try {
      verifyEnchantedGearRestore(tempDir.resolve("enchant.db"), resource);
      verifyJewelSocketedGearRestore(tempDir.resolve("jewel.db"), resource);
      verifyMinimalDbWithoutExtTables(tempDir.resolve("minimal.db"), resource);
      verifyLegacyStuckEnchantTicketFailClosed(tempDir.resolve("legacy-stuck.db"), resource);
      System.out.println("PASS SalvageVaultRestoreTrial enchantRestore=true jewelRestore=true "
          + "minimalSchema=true legacyFailClosed=true");
    } finally {
      if (prevVault == null) {
        System.clearProperty("jfzr.p14.salvageRecoveryVault");
      } else {
        System.setProperty("jfzr.p14.salvageRecoveryVault", prevVault);
      }
      deleteTree(tempDir);
    }
  }

  private static void verifyEnchantedGearRestore(Path dbFile, Path resource) throws Exception {
    try (var database = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        var connection = database.open();
        var statement = connection.createStatement()) {
      seedStandaloneDb(database, connection, statement, resource, true, false);
      statement.executeUpdate("""
          INSERT INTO character_item_enchants(
            character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
            increase_type,stat_value,relative_rate,market_product_id,applied_at)
          VALUES
            (1,1,0,'Enchant_Attack_01','Scroll_Attack_01','RARE','AttackPower','PLUS',145.5,0.025,0,1700000001),
            (1,1,1,'Enchant_Crit_02','Scroll_Crit_02','LEGENDARY','CriticalRate','RATE',12.25,0.075,0,1700000002)
          """);
      List<String> enchantsBefore = readEnchants(statement, 1L);
      require(enchantsBefore.size() == 2, "expected 2 seeded enchants");
      byte[] wireBefore = item(connection);

      var disassembler = new DisassembleService(database, new SalvageFormulas(resource), new SplittableRandom(0));
      disassembler.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      require(readEnchants(statement, 1L).isEmpty(), "live enchants should be deleted on disassemble");
      require(number(statement, "SELECT count(*) FROM p14_salvage_recovery_enchant") == 2,
          "expected 2 archived enchant rows in snapshot table");

      var vault = new SalvageRecoveryVault(database);
      var offers = vault.offers(OWNER);
      require(offers.size() == 1, "expected 1 enchant recovery offer");
      var recovered = vault.restore(OWNER, offers.getFirst().ticket());
      require(recovered.item().id() == 1L, "expected original inventory id restored");
      require(Arrays.equals(wireBefore, item(connection)), "native wire bytes changed after enchant restore");
      require(enchantsBefore.equals(readEnchants(statement, 1L)),
          "enchant columns not identically restored: " + readEnchants(statement, 1L));
      require(number(statement, "SELECT count(*) FROM p14_salvage_recovery") == 0, "ticket not cleaned up");
      require(number(statement, "SELECT count(*) FROM p14_salvage_recovery_enchant") == 0,
          "enchant snapshot rows leaked after ticket cleanup");
    }
  }

  private static void verifyJewelSocketedGearRestore(Path dbFile, Path resource) throws Exception {
    try (var database = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        var connection = database.open();
        var statement = connection.createStatement()) {
      seedStandaloneDb(database, connection, statement, resource, false, true);
      statement.executeUpdate("""
          INSERT INTO p12_item_jewel_sockets(
            character_id,item_row_id,socket_count,primary_socket_shape_id,secondary_socket_shape_id,
            primary_jewel_id,secondary_jewel_id,updated_at)
          VALUES(1,1,2,'SHAPE_CIRCLE','SHAPE_SQUARE','Jewel_Ruby_05','Jewel_Sapphire_03',1700001234567)
          """);
      List<String> jewelsBefore = readJewelSockets(statement, OWNER, 1L);
      require(jewelsBefore.size() == 1, "expected 1 seeded jewel socket row");
      byte[] wireBefore = item(connection);

      var disassembler = new DisassembleService(database, new SalvageFormulas(resource), new SplittableRandom(0));
      disassembler.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      require(readJewelSockets(statement, OWNER, 1L).isEmpty(),
          "live jewel socket row should be deleted on disassemble");
      require(number(statement, "SELECT count(*) FROM p14_salvage_recovery_socket") == 1,
          "expected 1 archived jewel socket row in snapshot table");

      var vault = new SalvageRecoveryVault(database);
      var offers = vault.offers(OWNER);
      require(offers.size() == 1, "expected 1 jewel recovery offer");
      var recovered = vault.restore(OWNER, offers.getFirst().ticket());
      require(recovered.item().id() == 1L, "expected original inventory id restored");
      require(Arrays.equals(wireBefore, item(connection)), "native wire bytes changed after jewel restore");
      require(jewelsBefore.equals(readJewelSockets(statement, OWNER, 1L)),
          "jewel socket columns not identically restored: " + readJewelSockets(statement, OWNER, 1L));
      require(number(statement, "SELECT count(*) FROM p14_salvage_recovery") == 0, "ticket not cleaned up");
      require(number(statement, "SELECT count(*) FROM p14_salvage_recovery_socket") == 0,
          "jewel snapshot rows leaked after ticket cleanup");
    }
  }

  private static void verifyMinimalDbWithoutExtTables(Path dbFile, Path resource) throws Exception {
    try (var database = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        var connection = database.open();
        var statement = connection.createStatement()) {
      seedStandaloneDb(database, connection, statement, resource, false, false);
      byte[] wireBefore = item(connection);

      var disassembler = new DisassembleService(database, new SalvageFormulas(resource), new SplittableRandom(0));
      disassembler.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));

      var vault = new SalvageRecoveryVault(database);
      var offers = vault.offers(OWNER);
      require(offers.size() == 1, "expected 1 minimal-schema offer");
      vault.restore(OWNER, offers.getFirst().ticket());
      require(Arrays.equals(wireBefore, item(connection)), "minimal-schema restore bytes mismatch");
      require(number(statement, "SELECT count(*) FROM p14_salvage_recovery") == 0, "minimal ticket not cleaned");
    }
  }

  private static void verifyLegacyStuckEnchantTicketFailClosed(Path dbFile, Path resource) throws Exception {
    try (var database = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
        var connection = database.open();
        var statement = connection.createStatement()) {
      seedStandaloneDb(database, connection, statement, resource, true, false);
      statement.executeUpdate("""
          INSERT INTO character_item_enchants(
            character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
            increase_type,stat_value,relative_rate,market_product_id,applied_at)
          VALUES(1,1,0,'Enchant_Attack_01','Scroll_Attack_01','RARE','AttackPower','PLUS',99.0,0.0,0,1700000010)
          """);
      var disassembler = new DisassembleService(database, new SalvageFormulas(resource), new SplittableRandom(0));
      disassembler.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));

      // Simulate a pre-fix ticket that captured enchants in native_bytes without snapshot table rows.
      statement.executeUpdate("DELETE FROM p14_salvage_recovery_enchant");
      var vault = new SalvageRecoveryVault(database);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      requireRefusal(vault, ticket, "Native inventory encoding changed; restore rolled back");
      require(number(statement, "SELECT count(*) FROM character_inventory WHERE id=1") == 0,
          "legacy stuck ticket must not restore item without enchants");
      require(number(statement, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=" + ticket) == 1,
          "legacy stuck ticket must remain retained on rollback");
    }
  }

  private static void seedStandaloneDb(
      Database database, Connection connection, Statement statement, Path resource,
      boolean withEnchants, boolean withJewels) throws Exception {
    database.applySchema();
    EquipmentMigration.apply(database, resource.toString());
    bind(database, resource);
    statement.executeUpdate("INSERT INTO account(id,login,password_hash) VALUES(1,'isolated-proof','')");
    statement.executeUpdate("""
        INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)
        VALUES(1,1,0,'ProofOnly',0,75,50000)
        """);
    statement.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    statement.execute("""
        INSERT INTO inventory_tab_map(code,tab_value,scope)
        VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')
        """);
    statement.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    statement.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    statement.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    statement.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    statement.execute("INSERT INTO ItemInfo VALUES (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'), (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml',NULL,NULL), (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',999,0,100.0,'Item/Consume.xml',NULL,NULL)");
    statement.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
    statement.execute("CREATE TABLE IF NOT EXISTS DisassemblyOutput(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, ItemId TEXT, QuantityRange TEXT)");
    var quote = new SalvageFormulas(resource).quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
    try (var ps = connection.prepareStatement("INSERT INTO ItemDisassemblyInfo VALUES(1,?,?)")) { ps.setString(1, quote.outputKey()); ps.setString(2, "ItemDisassemblyInfo.xml"); ps.executeUpdate(); }
    statement.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + SHARD + "','(2,2)')");
    statement.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL DEFAULT 0)");
    if (withEnchants) { EnchantService.ensureSchema(connection); }
    if (withJewels) { statement.execute("CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2), primary_socket_shape_id TEXT NOT NULL DEFAULT '', secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '', secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))"); }
    seedItem(statement, GEAR, 0, 5, 1, 13);
  }

  private static void expiredMaterialRegression(Path resource) throws Exception {
    SoloBalance solo = SoloBalance.from(new Properties());
    require(solo.enabled() && Boolean.getBoolean("jfzr.p14.salvageRecoveryVault"), "explicit opt-in");
    Path tempDir = Files.createTempDirectory("jfzr-salvage-expire-regression-");
    verifyExpiredStackSkippedOnRestore(tempDir.resolve("expired-preceding.db"), resource, solo);
    verifyExpiredOnlyRejectedAndRolledBack(tempDir.resolve("expired-only.db"), resource, solo);
    verifyUnexpiredTimeLimitedMaterialRestored(tempDir.resolve("unexpired-timed.db"), resource, solo);
    verifyLegacySchemaWithoutExpireTimeRestored(tempDir.resolve("legacy-no-expire.db"), resource, solo);
    System.out.println(
        "PASS SalvageVaultRestoreTrial expiredSkipped=true expiredOnlyRejected=true "
            + "unexpiredTimedRestored=true legacyNoExpireRestored=true");
  }

  private static void verifyExpiredStackSkippedOnRestore(
      Path dbFile, Path resource, SoloBalance solo) throws Exception {
    try (var database = openOfflineDb(dbFile, resource, solo, true);
        var connection = database.open();
        var statement = connection.createStatement()) {
      seedTimedStone(statement, 0, 5, 200050, "2000-01-01 00:00:00");
      var before = new Snapshot(item(connection), attributes(statement));
      long goldBefore = gold(statement);
      disassembleOffline(database, resource);
      var vault = new SalvageRecoveryVault(database);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == 1, "restored gear id mismatch");
      verifyOfflineRestored(connection, statement, before, goldBefore);
      long expiredCount = number(statement,
          "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0"
              + " AND item_id='" + STONE + "' AND expire_time='2000-01-01 00:00:00'");
      require(expiredCount == 5, "expired material stack must remain untouched");
    }
  }

  private static void verifyExpiredOnlyRejectedAndRolledBack(
      Path dbFile, Path resource, SoloBalance solo) throws Exception {
    try (var database = openOfflineDb(dbFile, resource, solo, true);
        var connection = database.open();
        var statement = connection.createStatement()) {
      seedTimedStone(statement, 0, 5, 200051, "2000-01-01 00:00:00");
      disassembleOffline(database, resource);
      try (var tx = new WriteTxn(connection)) {
        RewardInventory.remove(connection, OWNER, STONE, 1);
        tx.commit();
      }
      require(quantity(connection, STONE) == 0 && quantity(connection, SHARD) == 2, "only expired stone remains");
      var vault = new SalvageRecoveryVault(database);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      long goldAfterDisassemble = gold(statement);
      long ledgerBefore = number(statement, LEDGER_QUERY);
      requireRefusal(vault, ticket, "Missing granted materials to return");
      require(quantity(connection, SHARD) == 2, "shard debit must roll back");
      require(number(statement,
          "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0"
              + " AND item_id='" + STONE + "'") == 5, "expired stone must not be deducted");
      require(gold(statement) == goldAfterDisassemble && number(statement, LEDGER_QUERY) == ledgerBefore,
          "wallet and ledger must roll back");
      require(number(statement, "SELECT count(*) FROM character_inventory WHERE id=1") == 0,
          "gear must not be restored on shortage");
      var offers = vault.offers(OWNER);
      require(offers.size() == 1 && offers.getFirst().ticket() == ticket, "ticket must remain active");
    }
  }

  private static void verifyUnexpiredTimeLimitedMaterialRestored(
      Path dbFile, Path resource, SoloBalance solo) throws Exception {
    try (var database = openOfflineDb(dbFile, resource, solo, true);
        var connection = database.open();
        var statement = connection.createStatement()) {
      seedTimedStone(statement, 0, 1, 200052, "2099-12-31 23:59:59");
      var before = new Snapshot(item(connection), attributes(statement));
      long goldBefore = gold(statement);
      disassembleOffline(database, resource);
      int removedPermanent = statement.executeUpdate(
          "DELETE FROM character_inventory WHERE character_id=1 AND item_id='" + STONE
              + "' AND coalesce(expire_time,'')=''");
      require(removedPermanent == 1 && quantity(connection, STONE) == 1, "only unexpired timed stone remains");
      var vault = new SalvageRecoveryVault(database);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == 1, "unexpired timed material restore failed");
      verifyOfflineRestored(connection, statement, before, goldBefore);
      require(number(statement,
          "SELECT count(*) FROM character_inventory WHERE item_id='" + STONE + "'") == 0,
          "unexpired timed stone should be consumed");
    }
  }

  private static void verifyLegacySchemaWithoutExpireTimeRestored(
      Path dbFile, Path resource, SoloBalance solo) throws Exception {
    try (var database = openOfflineDb(dbFile, resource, solo, false);
        var connection = database.open();
        var statement = connection.createStatement()) {
      require(!TradeModels.columnExists(connection, "character_inventory", "expire_time"),
          "legacy schema must omit expire_time");
      List<String> attributesBefore = attributes(statement);
      long goldBefore = gold(statement);
      disassembleOffline(database, resource);
      var vault = new SalvageRecoveryVault(database);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == 1, "legacy restore gear id mismatch");
      require(number(statement,
          "SELECT count(*) FROM character_inventory WHERE id=1 AND item_id='" + GEAR
              + "' AND slot_index=5 AND tab=0 AND enhance_level=13") == 1,
          "legacy restored gear row mismatch");
      verifyOfflineRestoredState(connection, statement, attributesBefore, goldBefore);
    }
  }

  private static Database openOfflineDb(
      Path dbFile, Path resource, SoloBalance solo, boolean withExpireTime) throws Exception {
    var database = new Database(dbFile.toString(), solo);
    if (withExpireTime) {
      database.applySchema();
      EquipmentMigration.apply(database, resource.toString());
    }
    bind(database, resource);
    try (var connection = database.open(); var statement = connection.createStatement()) {
      createOfflineTables(statement, withExpireTime);
      seedOfflineFixture(connection, statement, resource);
    }
    return database;
  }

  private static void createOfflineTables(Statement statement, boolean withExpireTime) throws Exception {
    String expireDef = withExpireTime ? "expire_time TEXT," : "";
    statement.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY,login TEXT,password_hash TEXT)");
    statement.execute("""
        CREATE TABLE IF NOT EXISTS game_character(
          id INTEGER PRIMARY KEY,account_id INTEGER,slot_index INTEGER,
          name TEXT,class_id INTEGER,level INTEGER,gold INTEGER)
        """);
    statement.execute("CREATE TABLE IF NOT EXISTS character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
        + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
        + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
        + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
        + "enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
        + expireDef + "tab INTEGER NOT NULL DEFAULT 0)");
    statement.execute("CREATE TABLE IF NOT EXISTS character_equipment("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)");
    statement.execute("CREATE TABLE IF NOT EXISTS p3_worn(instance INTEGER PRIMARY KEY REFERENCES character_inventory(id))");
    statement.execute("""
        CREATE TABLE IF NOT EXISTS equipment_instance_status(
          instance_id INTEGER NOT NULL,kind TEXT NOT NULL,status_key TEXT NOT NULL,
          value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))
        """);
    statement.execute("""
        CREATE TABLE IF NOT EXISTS solo_enhance_blessing(
          instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,
          character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)
        """);
    statement.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    statement.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    statement.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
    statement.execute("""
        CREATE TABLE IF NOT EXISTS ItemInfo(
          row_id INTEGER PRIMARY KEY,Id TEXT,ItemLevel INTEGER,Grade TEXT,InventoryTab TEXT,
          EquipInfo_EquipPart TEXT,Disassemblable TEXT,MaxStackCount INTEGER,
          MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,src_file TEXT,
          EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)
        """);
    statement.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
    statement.execute("""
        CREATE TABLE IF NOT EXISTS DisassemblyOutput(
          row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,
          _ordinal TEXT,ItemId TEXT,QuantityRange TEXT)
        """);
  }

  private static void seedOfflineFixture(Connection connection, Statement statement, Path resource)
      throws Exception {
    statement.executeUpdate("INSERT INTO account(id,login,password_hash) VALUES(1,'offline-regression','')");
    statement.executeUpdate("""
        INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)
        VALUES(1,1,0,'OfflineHero',0,75,500000)
        """);
    statement.execute("""
        INSERT INTO inventory_tab_map(code,tab_value,scope)
        VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')
        """);
    statement.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    statement.execute("""
        INSERT INTO ItemInfo VALUES
          (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'),
          (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml',NULL,NULL),
          (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',999,0,100.0,'Item/Consume.xml',NULL,NULL)
        """);
    var quote = new SalvageFormulas(resource)
        .quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
    try (var insert = connection.prepareStatement("INSERT INTO ItemDisassemblyInfo VALUES(1,?,?)")) {
      insert.setString(1, quote.outputKey());
      insert.setString(2, "ItemDisassemblyInfo.xml");
      insert.executeUpdate();
    }
    statement.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + SHARD + "','(2,2)')");
    seedItem(statement, GEAR, 0, 5, 1, 13);
    statement.executeUpdate("""
        INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)
        VALUES(1,'STATUS','AttackPower',120.0,'p3:SDB-identify')
        """);
    if (TradeModels.tableExists(connection, "item_serial_seq")) {
      statement.executeUpdate("UPDATE item_serial_seq SET next_serial=200100 WHERE id=1");
    }
  }

  private static void seedTimedStone(
      Statement statement, int slot, int count, long serial, String expireTime) throws Exception {
    String sql = """
        INSERT INTO character_inventory(character_id,item_row_id,item_id,tab,slot_key,slot_index,
          item_serial,item_serial_hi,stack_count,grade,durability,enhance_level,expire_time)
        SELECT 1,row_id,Id,1,%d,%d,%d,0,%d,COALESCE(Grade,'LOW'),100.0,0,'%s'
        FROM ItemInfo WHERE Id='%s'
        """.formatted(slot, slot, serial, count, expireTime, STONE);
    require(statement.executeUpdate(sql) == 1, "failed to seed timed stone");
  }

  private static void disassembleOffline(Database database, Path resource) throws Exception {
    var service = new DisassembleService(database, new SalvageFormulas(resource), new SplittableRandom(0));
    var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
    require(result.fee() > 0, "expected positive disassembly fee");
  }

  private static void verifyOfflineRestored(
      Connection connection, Statement statement, Snapshot before, long goldBefore) throws Exception {
    require(Arrays.equals(before.wire(), item(connection)), "all original native bytes restored");
    verifyOfflineRestoredState(connection, statement, before.attributes(), goldBefore);
  }

  private static void verifyOfflineRestoredState(
      Connection connection, Statement statement, List<String> attributesBefore, long goldBefore)
      throws Exception {
    require(number(statement, STOCK_QUERY) == STOCK_UID, "original physical UID restored");
    require(attributesBefore.equals(attributes(statement)), "all raw authority rows restored");
    require(gold(statement) == goldBefore, "exact gold refund");
    require(quantity(connection, SHARD) == 0 && quantity(connection, STONE) == 0, "valid materials returned");
    require(number(statement, "SELECT count(*) FROM p14_salvage_recovery") == 0, "offer consumed");
    require(number(statement, LEDGER_QUERY) == 2, "committed disassembly and restore ledger tx");
    require(number(statement,
        "SELECT COALESCE(SUM(delta_amount),0) FROM economy_double_entry_journal") == 0,
        "double-entry journal must sum to zero");
    require(number(statement,
        "SELECT count(*) FROM economy_system_account WHERE account='system:salvage' AND balance<>0") == 0,
        "salvage system account must balance to zero");

  }

  private static List<String> readEnchants(Statement statement, long inventoryId) throws Exception {
    var records = new ArrayList<String>();
    try (var rows = statement.executeQuery("""
        SELECT character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at
        FROM character_item_enchants WHERE inventory_id=""" + inventoryId + " ORDER BY slot_index")) {
      while (rows.next()) {
        records.add(rows.getLong(1) + "|" + rows.getLong(2) + "|" + rows.getInt(3) + "|"
            + rows.getString(4) + "|" + rows.getString(5) + "|" + rows.getString(6) + "|"
            + rows.getString(7) + "|" + rows.getString(8) + "|"
            + Double.doubleToLongBits(rows.getDouble(9)) + "|"
            + Double.doubleToLongBits(rows.getDouble(10)) + "|"
            + rows.getLong(11) + "|" + rows.getLong(12));
      }
    }
    return List.copyOf(records);
  }

  private static List<String> readJewelSockets(Statement statement, long owner, long itemRowId) throws Exception {
    var records = new ArrayList<String>();
    try (var rows = statement.executeQuery("""
        SELECT character_id,item_row_id,socket_count,primary_socket_shape_id,secondary_socket_shape_id,
          primary_jewel_id,secondary_jewel_id,updated_at
        FROM p12_item_jewel_sockets WHERE character_id=""" + owner + " AND item_row_id=" + itemRowId)) {
      while (rows.next()) {
        records.add(rows.getLong(1) + "|" + rows.getLong(2) + "|" + rows.getInt(3) + "|"
            + rows.getString(4) + "|" + rows.getString(5) + "|" + rows.getString(6) + "|"
            + rows.getString(7) + "|" + rows.getLong(8));
      }
    }
    return List.copyOf(records);
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
