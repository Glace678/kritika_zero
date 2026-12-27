// 【模块职责】用本人角色和现有仓库服务核对翻页时的装备强化、耐久及库状态。
// 【上游入口与下游输出】核对正式路由注册，真实存取后读取 BankService 和 BankSync 回包。
// 【线程模型与不变量】每次使用新私有库；连续只读翻页不得改变钱包、库存或进度。
// 【安全修改指南】仅接受已核对的零玩家静态库，不代替完整 GameContext 和真机客户端验收。

package org.jfzr.handler;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class BankPagePresentationRegression {
  private static final int CATEGORY = 0;
  private static final int CAPACITY = BankService.SLOTS_PER_PAGE;
  private static final int SLOT = 5;
  private static final int FIRST_ROW = 7560;
  private static final int SECOND_ROW = 7577;
  private static final String FIRST = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SECOND = "EQ_BlueSpring_75_01_Sword_01";
  private static final String SEED_SHA =
      "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e";

  private BankPagePresentationRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--bank-slots".equals(args[0])) {
      verifyBankSlots(Path.of(args[1]), args[2]);
      return;
    }
    if (args.length == 3 && "--bank-balances".equals(args[0])) {
      verifyBankJournal(Path.of(args[1]), args[2]);
      return;
    }
    require(args.length == 2, "Supply the reviewed static seed and new private work directory");
    Path seed = Path.of(args[0]).toRealPath();
    Path work = Path.of(args[1]).toAbsolutePath().normalize();
    require(work.getParent().equals(work.getParent().toRealPath()) && !Files.exists(work), "Need private work");
    require(seed.getFileName().toString().equals("reviewed-catalog.db") && approvedSeed(seed), "Unsafe seed");
    Files.createDirectory(work);
    Path path = Files.copy(seed, work.resolve("fixture.sqlite"));
    try (var database = new Database(path.toString())) {
      database.applySchema();
      String resources = seed.getParent().resolve("Resource").toString();
      initialize(database, resources);
      InventoryItemBusiness.bind(database, new EquipmentDao(database, resources));
      exercise(database);
    }
  }

  private static void initialize(Database database, String resources) throws Exception {
    try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
        var connection = database.open();
        var schema = connection.createStatement()) {
      require(input != null, "missing standard schema prerequisites");
      schema.executeUpdate(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }
    EquipmentMigration.apply(database, resources);
    org.jfzr.data.SessionValuesMigration.apply(database, resources);
    org.jfzr.data.QuestAuxiliaryMigration.apply(database, resources);
    org.jfzr.data.GuildMigration.apply(database, resources);
    org.jfzr.feature.FeatureSchema.apply(database, resources);
  }

  private static boolean approvedSeed(Path seed) throws Exception {
    var sha = MessageDigest.getInstance("SHA-256");
    try (var stream = new DigestInputStream(Files.newInputStream(seed), sha)) {
      stream.transferTo(OutputStream.nullOutputStream());
    }
    return HexFormat.of().formatHex(sha.digest()).equals(SEED_SHA);
  }

  private static void exercise(Database database) throws Exception {
    require(GameHandler.buildRoutes().resolve(0xC9D5, true, false).name().equals("character.bank"),
        "bank refresh registration changed");
    long account = new AccountDao(database).findOrCreate("p14_bank_presentation", "").id();
    var role = new CharacterDao(database).create(account, 0, "BankPageFixture", 1);
    require(role != null && role.id() > 0, "failed to create fixture owner");
    long player = role.id();
    prepare(database, player);
    verifyBackpack(database, player);
    var bank = new BankService(database);
    bank.initialize(player, CATEGORY);
    require(bank.expand(player, CATEGORY).capacity() == 96, "second page locked");
    require(bank.expand(player, CATEGORY).capacity() == 144, "empty page locked");
    var gold = bank.putGold(player, CATEGORY, 1234);
    require(gold.bankGold() == 1234 && gold.walletGold() == 28766, "fixture wallet");
    var a = bank.putItem(player, 3, 1, 1, CATEGORY, 0, SLOT);
    var b = bank.putItem(player, 3, 2, 1, CATEGORY, 1, SLOT);
    require(a.bankAfter().durability() == 63.5 && a.bankAfter().enhanceLevel() == 7, "first loss at deposit");
    require(b.bankAfter().durability() == 12.25 && b.bankAfter().enhanceLevel() == 11, "second loss at deposit");
    comparePages(database, bank, player, a.bankAfter(), b.bankAfter());
    compareAfterCompaction(bank, player, a.bankAfter(), b.bankAfter());
    System.out.println("BANK_PRESENTATION PASS owner=1 pages=3 repeats=4 backpack_max=100");
  }

  private static void compareAfterCompaction(BankService bank, long player,
      BankService.BankItem first, BankService.BankItem otherPage) throws Exception {
    require(GameHandler.buildRoutes().resolve(0xE2A8, true, false).name().equals("character.bank"),
        "bank rearrange registration changed");
    var third = bank.putItem(player, 3, 3, 1, CATEGORY, 0, 29).bankAfter();
    var before = bank.pageItems(player, CATEGORY, 0);
    require(before.equals(List.of(first, third)), "warehouse ordering before compaction");
    inspectCompactedFrame(before);
    var after = bank.rearrangePage(player, CATEGORY, 0);
    var expected = List.of(atSlot(first, 0), atSlot(third, 1));
    require(after.equals(expected), "compact page must preserve warehouse serials, order and equipment fields");
    require(bank.pageItems(player, CATEGORY, 0).equals(after), "compaction not persisted");
    inspectCompactedFrame(after);
    require(bank.rearrangePage(player, CATEGORY, 0).equals(after), "second compaction changed objects");
    require(bank.rearrangePage(player, CATEGORY, 2).isEmpty(), "empty page gained items");
    require(bank.pageItems(player, CATEGORY, 1).equals(List.of(otherPage)), "unrelated page changed");
    System.out.printf("BANK_COMPACT PASS before=%d,%d after=%d,%d page1=%d unchanged=true%n",
        first.id(), third.id(), after.get(0).id(), after.get(1).id(), otherPage.id());
  }

  private static BankService.BankItem atSlot(BankService.BankItem row, int slot) {
    return new BankService.BankItem(row.id(), row.page(), slot, row.itemRowId(), row.itemId(),
        row.stackCount(), row.enhanceLevel(), row.grade(), row.durability(), row.optionChoice());
  }

  private static void inspectCompactedFrame(List<BankService.BankItem> expected) {
    byte[] body = BankSync.setBankPageItems(CATEGORY, 0, CAPACITY, expected, true).body();
    var read = new PacketReader(body);
    require(read.u32() == CATEGORY && read.u32() == 0 && read.u32() == CAPACITY, "warehouse page header");
    require(read.u16() == 38690 && read.u16() == 14652 && read.u32() == CAPACITY, "native array header");
    var occupied = new java.util.HashMap<Integer, BankService.BankItem>();
    for (var entry : expected) {
      occupied.put(entry.slot(), entry);
    }
    for (int slot = 0; slot < CAPACITY; slot++) {
      require(read.u16() == OpcodeHash.hash16("item_" + slot), "bank slot tag");
      var value = NativeItemCodec.decodePrefix(body, read.position());
      var row = occupied.get(slot);
      if (row == null) {
        require(number(value.values(), "ItemHash").longValue() == 0, "empty slot");
      } else {
        require(number(value.values(), "Serial").longValue() == row.id(), "native warehouse serial");
        expectGear(value.values(), row.enhanceLevel(), (float) row.durability());
      }
      read = new PacketReader(body, value.end());
    }
    require(read.u8() == 1 && read.position() == body.length, "unexpected trailing data");
  }

  private static void verifyBackpack(Database database, long player) {
    var bag = new FeatureDb(database).inventory(player);
    var first = bag.stream().filter(item -> item.tab() == 3 && item.slot() == 1).findFirst().orElseThrow();
    var item = InventoryItemBusiness.inventory(first, 1);
    expectGear(NativeItemCodec.decode(NativeItemCodec.encode(item)).values(), 7, 63.5f);
    require(number(item, "MaxDurability").floatValue() == 100.0f, "catalog-backed backpack limit");
  }

  private static void prepare(Database database, long player) throws Exception {
    try (var connection = database.open();
        var wallet = connection.prepareStatement("UPDATE game_character SET gold=50000 WHERE id=?");
        var progress = connection.prepareStatement(
            "INSERT OR REPLACE INTO character_progress(character_id,enter_count,tutorial_done) VALUES(?,3,1)");
        var bag = connection.prepareStatement("""
            INSERT INTO character_inventory(character_id,item_row_id,item_id,slot_key,slot_index,item_serial,
                tab,stack_count,grade,durability,enhance_level)
            VALUES(?,?,?,?,?,?,3,1,'RARE',?,?)
            """)) {
      wallet.setLong(1, player);
      progress.setLong(1, player);
      require(wallet.executeUpdate() == 1 && progress.executeUpdate() == 1, "bank owner setup");
      bagRow(bag, player, FIRST_ROW, FIRST, 1, 63.5, 7);
      bagRow(bag, player, SECOND_ROW, SECOND, 2, 12.25, 11);
      bagRow(bag, player, FIRST_ROW, FIRST, 3, 49.75, 3);
    }
  }

  private static void bagRow(java.sql.PreparedStatement bag, long player, int row, String item,
      int slot, double current, int enhance) throws Exception {
    bag.setLong(1, player);
    bag.setInt(2, row);
    bag.setString(3, item);
    bag.setInt(4, 300 + slot);
    bag.setInt(5, slot);
    bag.setLong(6, 1200 + slot);
    bag.setDouble(7, current);
    bag.setInt(8, enhance);
    require(bag.executeUpdate() == 1, "fixture bag item missing");
  }

  private static void comparePages(Database db, BankService bank, long player,
      BankService.BankItem first, BankService.BankItem second) throws Exception {
    List<String> before = state(db);
    for (int repeat = 0; repeat < 4; repeat++) {
      expectPage(bank, player, 1, second);
      expectPage(bank, player, 0, first);
      expectPage(bank, player, 2, null);
    }
    require(state(db).equals(before), "normal page refresh changed persistent values");
  }

  private static void expectPage(BankService bank, long player, int page, BankService.BankItem expected)
      throws Exception {
    var items = bank.pageItems(player, CATEGORY, page);
    require(items.equals(expected == null ? List.of() : List.of(expected)), "incorrect database page " + page);
    Packet frame = BankSync.setBankPageItems(CATEGORY, page, CAPACITY, items, true);
    require(frame.opcode() == 0xF7A5, "wrong native page opcode");
    var sha = MessageDigest.getInstance("SHA-256");
    System.out.printf("bank_page=%d entries=%d bytes=%d sha=%s%n", page, items.size(), frame.bodyLength(),
        HexFormat.of().formatHex(sha.digest(frame.body())));
    assertFrame(frame.body(), page, expected);
  }

  private static void assertFrame(byte[] body, int page, BankService.BankItem expected) {
    var read = new PacketReader(body);
    require(read.u32() == CATEGORY && read.u32() == page && read.u32() == CAPACITY, "page header");
    require(read.u16() == 38690 && read.u16() == 14652 && read.u32() == CAPACITY, "native array header");
    for (int slot = 0; slot < CAPACITY; slot++) {
      require(read.u16() == OpcodeHash.hash16("item_" + slot), "item tag");
      var parsed = NativeItemCodec.decodePrefix(body, read.position());
      if (slot == SLOT && expected != null) {
        require(number(parsed.values(), "Serial").longValue() == expected.id(), "wrong page item serial");
        long itemHash = Integer.toUnsignedLong(ItemHash.of(expected.itemId()));
        require(number(parsed.values(), "ItemHash").longValue() == itemHash,
            "wrong page item kind");
        require(number(parsed.values(), "StackCount").intValue() == 1, "wrong stack");
        expectGear(parsed.values(), expected.enhanceLevel(), (float) expected.durability());
        require(number(parsed.values(), "MaxDurability").floatValue() == (float) expected.durability(),
            "the existing bank preview has no authoritative max field");
      } else {
        require(number(parsed.values(), "ItemHash").longValue() == 0, "unexpected populated slot");
      }
      read = new PacketReader(body, parsed.end());
    }
    require(read.u8() == 1 && read.position() == body.length, "native frame trailing data");
  }

  private static void expectGear(Map<String, Object> fields, int enhance, float current) {
    int gotEnhance = number(fields, "EnhanceLevel").intValue();
    float gotCurrent = number(fields, "Durability").floatValue();
    require(gotEnhance == enhance && Float.floatToRawIntBits(gotCurrent) == Float.floatToRawIntBits(current),
        "native gear actual +%d / %.2f, expected +%d / %.2f".formatted(gotEnhance, gotCurrent, enhance, current));
  }

  private static Number number(Map<String, Object> fields, String key) {
    Object value = fields.get(key);
    require(value instanceof Number, "missing numeric field " + key);
    return (Number) value;
  }

  private static List<String> state(Database database) throws Exception {
    var out = new ArrayList<String>();
    try (var connection = database.open(); var sql = connection.createStatement()) {
      for (String table : List.of("game_character", "character_progress", "character_inventory",
          "p8_bank_account", "p8_bank_item")) {
        appendRows(sql, table, out);
      }
    }
    return out;
  }

  private static void appendRows(java.sql.Statement sql, String table, List<String> out) throws Exception {
    try (var rows = sql.executeQuery("SELECT * FROM " + table + " ORDER BY rowid")) {
      while (rows.next()) {
        int columns = rows.getMetaData().getColumnCount();
        for (int column = 1; column <= columns; column++) {
          out.add(rows.getString(column));
        }
      }
    }
  }

  private static void verifyBankJournal(Path folder, String operation) throws Exception {
    Path fresh = folder.resolve("authored-bank-balances.sqlite");
    require(Files.notExists(fresh), "a new isolated bank database is required");
    try (var database = new Database(fresh.toString())) {
      try (var connection = database.open();
          var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, gold INTEGER, delete_at)");
        sql.execute("INSERT INTO game_character VALUES(71,9,20000,NULL),(72,9,500,NULL)");
      }
      var bank = new BankService(database);
      bank.initialize(71, 0);
      require(bank.putGold(71, 0, 1000).equals(new BankService.GoldTransfer(19000, 1000)), "deposit");
      if ("ordinary".equals(operation)) {
        require(bank.takeGold(71, 0, 300).equals(new BankService.GoldTransfer(19300, 700)), "withdraw");
        require(bank.expand(71, 0).capacity() == 96, "capacity");
        require(bank.putGold(72, 1, 200).equals(new BankService.GoldTransfer(300, 200)), "shared deposit");
        require(bank.initialize(71, 1).gold() == 200, "shared scope");
        require(bank.initialize(72, 0).gold() == 0, "personal scope");
        require(testWallet(database) == 9300, "ordinary wallet after capacity expansion");
        System.out.println("BANK ordinary wallet 9300 bank 700 capacity 96 shared 200");
      } else {
        verifyStorageFailure(database, bank, operation);
      }
    }
  }

  private static void verifyStorageFailure(Database database, BankService bank, String operation)
      throws Exception {
    String write = switch (operation) {
      case "initialize" -> "BEFORE INSERT ON p8_bank_account WHEN NEW.owner_id=72";
      case "deposit", "withdraw" -> "BEFORE UPDATE OF gold ON p8_bank_account";
      case "expand" -> "BEFORE UPDATE OF capacity ON p8_bank_account";
      default -> throw new IllegalArgumentException("Unknown internal storage test");
    };
    executeBankSql(database, "CREATE TRIGGER skip_internal_write " + write + " BEGIN SELECT RAISE(IGNORE); END");
    String refused = null;
    try {
      runSelectedBankWrite(bank, operation);
    } catch (java.sql.SQLException failure) {
      refused = failure.getMessage();
    }
    long wallet = testWallet(database);
    var state = bank.initialize(71, 0);
    System.out.printf("BANK %s refused=%s wallet=%d bank=%d capacity=%d%n",
        operation, refused, wallet, state.gold(), state.capacity());
    require(refused != null && wallet == 19000 && state.gold() == 1000 && state.capacity() == 48,
        "a missing store must roll back and report the complete original balance");
    executeBankSql(database, "DROP TRIGGER skip_internal_write");
    runSelectedBankWrite(bank, operation);
    verifyRetriedBalance(database, bank, operation);
  }

  private static void runSelectedBankWrite(BankService bank, String operation) throws Exception {
    switch (operation) {
      case "initialize" -> bank.initialize(72, 0);
      case "deposit" -> bank.putGold(71, 0, 250);
      case "withdraw" -> bank.takeGold(71, 0, 250);
      case "expand" -> bank.expand(71, 0);
      default -> throw new IllegalArgumentException("Unknown internal storage test");
    }
  }

  private static void verifyRetriedBalance(Database database, BankService bank, String operation)
      throws Exception {
    long sum = testWallet(database);
    var state = bank.initialize(71, 0);
    boolean expected = switch (operation) {
      case "initialize" -> bank.initialize(72, 0).capacity() == 48 && sum == 19000 && state.gold() == 1000;
      case "deposit" -> sum == 18750 && state.gold() == 1250;
      case "withdraw" -> sum == 19250 && state.gold() == 750;
      case "expand" -> sum == 9000 && state.gold() == 1000 && state.capacity() == 96;
      default -> false;
    };
    require(expected, "ordinary retry must update both sides exactly once");
  }

  private static long testWallet(Database database) throws Exception {
    try (var connection = database.open();
        var query = connection.createStatement();
        var row = query.executeQuery("SELECT gold FROM game_character WHERE id=71")) {
      require(row.next(), "missing isolated test character");
      return row.getLong(1);
    }
  }

  private static void executeBankSql(Database database, String command) throws Exception {
    try (var connection = database.open();
        var sql = connection.createStatement()) {
      sql.execute(command);
    }
  }

  private static void verifyBankSlots(Path directory, String operation) throws Exception {
    Path file = directory.resolve("isolated-warehouse.sqlite");
    require(Files.notExists(file), "new isolated warehouse required");
    try (var database = new Database(file.toString())) {
      var bank = new BankService(database);
      bank.initialize(71, 0);
      String insert = "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
          + "stack_count,enhance_level,grade,durability,option_choice) VALUES"
          + "(71,0,0,0,11,'Potion',4,3,'Rare',0.75,'alpha'),(71,0,0,1,12,'Stone',2,8,'Hero',0.25,'beta')";
      executeBankSql(database, insert);
      var before = bank.pageItems(71, 0, 0);
      if ("ordinary".equals(operation)) {
        require(bank.moveItem(71, 0, 0, 0, 4, 0, 0, 0).fromAfter().equals(before.getFirst()), "same slot");
      } else {
        String target = switch (operation) {
          case "split" -> "BEFORE INSERT ON p8_bank_item WHEN NEW.slot=2";
          case "move" -> "BEFORE UPDATE OF slot ON p8_bank_item";
          case "swap" -> "BEFORE INSERT ON p8_bank_item WHEN NEW.slot=0";
          default -> throw new IllegalArgumentException("unknown internal slot test");
        };
        executeBankSql(database, "CREATE TRIGGER skip_item_write " + target + " BEGIN SELECT RAISE(IGNORE); END");
        requireRefusedMove(database, bank, operation, before);
      }
      var split = bank.moveItem(71, 0, 0, 0, 1, 0, 0, 2);
      require(split.fromAfter().stackCount() == 3 && split.toAfter().stackCount() == 1, "split counts");
      require(split.toAfter().enhanceLevel() == 3 && "alpha".equals(split.toAfter().optionChoice()), "split gear");
      var moved = bank.moveItem(71, 0, 0, 2, 1, 0, 0, 3);
      require(moved.fromAfter() == null && moved.toAfter().id() == split.toAfter().id(),
          "move must keep row identity");
      var swapped = bank.moveItem(71, 0, 0, 0, 3, 0, 0, 1);
      require(swapped.fromAfter().stackCount() == 2 && swapped.fromAfter().grade().equals("Hero"), "other side");
      require(swapped.toAfter().stackCount() == 3 && swapped.toAfter().grade().equals("Rare"), "source side");
      require(bank.pageItems(71, 0, 0).size() == 3, "final real slots");
      System.out.println("BANK_SLOTS split 3+1, same-id move, swapped both original grades, total six units");
    }
  }

  private static void requireRefusedMove(Database database, BankService bank, String operation,
      List<BankService.BankItem> before) throws Exception {
    String error = null;
    try {
      switch (operation) {
        case "split" -> bank.moveItem(71, 0, 0, 0, 1, 0, 0, 2);
        case "move" -> bank.moveItem(71, 0, 0, 0, 4, 0, 0, 2);
        case "swap" -> bank.moveItem(71, 0, 0, 0, 4, 0, 0, 1);
        default -> throw new IllegalArgumentException("unknown move");
      }
    } catch (java.sql.SQLException failure) {
      error = failure.getMessage();
    }
    var stored = bank.pageItems(71, 0, 0);
    System.out.printf("BANK_SLOT_FAILURE %s refused=%s retained=%s%n", operation, error, before.equals(stored));
    require(error != null && before.equals(stored), "partial warehouse write escaped the transaction");
    executeBankSql(database, "DROP TRIGGER skip_item_write");
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
