// 【职责】从现有角色染色入口核对颜色、点数与回执；公会目录必须在所有规则写入后才可见。
// 【输入输出】PhaseB 的全新 SQLite、已选角色与真实本地 XML；读取己方测试频道的结算结果。
// 【不变量】忽略某一个 SQL 行不能扣钱、公布半套规则或给成功回执；随后重试只付一次。
// 【修改指南】同时保留忽略 INSERT / UPDATE 与正常重试；这里不是原版客户端或 TCP 验收。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class WardrobeCommitRegression {
  private WardrobeCommitRegression() {}

  public static void main(String[] args) throws Exception {
    if (args[1].startsWith("guild-attendance-")) {
      attendanceWrites(Path.of(args[0]), Path.of(args[2]), args[1].endsWith("update"));
      return;
    }
    if ("dye-expired".equals(args[1])) {
      expiredDyeRegression(Path.of(args[0]));
      return;
    }
    boolean swap = "swap".equals(args[1]);
    var folder = java.nio.file.Files.createDirectory(Path.of(args[0]));
    try (var db = new Database(folder.resolve("ordinary-gear.db").toString())) {
      seedOrdinaryGear(db, swap);
      String kind = swap ? "UPDATE OF instance_id" : "INSERT";
      sql(db, "CREATE TRIGGER ignore_native_slot BEFORE " + kind
          + " ON character_equipment WHEN NEW.instance_id=101 BEGIN SELECT RAISE(IGNORE); END");
      verifyNativeGear(db, swap);
    }
  }

  private static void attendanceWrites(Path output, Path resource, boolean existing) throws Exception {
    java.nio.file.Files.createDirectory(output);
    var solo = new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 1, 0);
    try (var db = new Database(output.resolve("guild-attendance.db").toString(), solo)) {
      var rules = AppearanceCatalog.load(resource);
      seedAttendance(db, rules, existing);
      String op = existing ? "UPDATE OF xp" : "INSERT";
      sql(db, "CREATE TRIGGER no_guild_xp BEFORE " + op
          + " ON p3_guild_xp WHEN NEW.gid=1 BEGIN SELECT RAISE(IGNORE); END");
      boolean refused = false;
      try {
        SoloGuildProgress.attend(db, 1);
      } catch (IllegalStateException failure) {
        refused = failure.getCause() != null
            && failure.getCause().getMessage().contains("attendance XP was not saved");
      }
      long count = scalar(db, "SELECT COUNT(*) FROM p3_guild_attendance WHERE cid=1");
      long xp = scalar(db, "SELECT coalesce(sum(xp),0) FROM p3_guild_xp WHERE gid=1");
      long initial = existing ? 5 : 0;
      System.out.printf("guild attendance existing=%s refused=%s count=%d xp=%d%n", existing, refused, count, xp);
      require(refused && count == 0 && xp == initial, "ordinary attendance receipt committed without XP");
      sql(db, "DROP TRIGGER no_guild_xp");
      SoloGuildProgress.attend(db, 1);
      SoloGuildProgress.attend(db, 1);
      require(scalar(db, "SELECT COUNT(*) FROM p3_guild_attendance WHERE cid=1") == 1
          && scalar(db, "SELECT xp FROM p3_guild_xp WHERE gid=1") == initial + rules.loginXp,
          "daily guild retry did not grant exactly once");
      require(scalar(db, "SELECT xp FROM p3_guild_xp WHERE gid=2") == 7, "other guild changed");
      System.out.println("PASS daily guild attendance and original configured XP atomic retry");
    }
  }

  private static void seedAttendance(Database db, AppearanceCatalog rules, boolean existing) throws Exception {
    sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY)",
        "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,novice INTEGER,level INTEGER)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
        "CREATE TABLE character_fatigue(character_id INTEGER,business_day TEXT,base_spent INTEGER,membership_spent INTEGER)",
        "INSERT INTO game_character VALUES(1),(2)", "INSERT INTO game_guild VALUES(1,0,1),(2,0,1)",
        "INSERT INTO guild_member VALUES(1,1),(2,2)");
    try (var connection = db.open()) {
      SoloGuildProgress.schema(connection);
    }
    SoloGuildProgress.configure(db, rules);
    sql(db, "INSERT INTO p3_guild_xp VALUES(2,7)");
    if (existing) {
      sql(db, "INSERT INTO p3_guild_xp VALUES(1,5)");
    }
  }

  private static void seedOrdinaryGear(Database db, boolean swap) throws Exception {
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,class_id INTEGER)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)",
        "CREATE TABLE inventory_tab_map(code,scope,tab_value)",
        "CREATE TABLE equipment_slot_map(slot,required_unlock,inventory_tab,equip_tab,slot_index,tab_index,enabled)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id,EquipInfo_EquipPart,EquipInfo_EquipCategory,"
            + "EquipInfo_LimitLevel,StatusCondition_key)",
        "CREATE TABLE ClassInfo(ClassType,EquipCategories)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id,item_row_id,item_id,tab,"
            + "slot_index,slot_key,stack_count,equipped,option_choice,expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id,slot,equip_id,instance_id,source,updated_at,"
            + "PRIMARY KEY(character_id,slot))",
        "INSERT INTO game_character VALUES(1,10,1),(2,10,1)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,10,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO equipment_slot_map VALUES('HEAD','','EQUIPMENT_TAB','BASIC',0,0,1)",
        "INSERT INTO ItemInfo VALUES(1,'Hat','HEAD','ARMOR','(1,99)','')",
        "INSERT INTO ClassInfo VALUES(1,'ARMOR')",
        "INSERT INTO character_inventory VALUES(101,1,1,'Hat',4,2,2,1,0,'',''),"
            + "(102,2,1,'Hat',4,2,2,1,0,'','')");
    if (swap) {
      sql(db, "INSERT INTO character_inventory VALUES(103,1,1,'Hat',4,-1,0,1,1,'','')",
          "INSERT INTO character_equipment VALUES(1,'HEAD',1,103,'before',0)");
    }
  }

  private static long ordinaryLink(Database db) throws Exception {
    return scalar(db, "SELECT coalesce(max(instance_id),0) FROM character_equipment WHERE character_id=1");
  }

  private static void verifyNativeGear(Database db, boolean swap) throws Exception {
    var store = new org.jfzr.data.dao.EquipmentActionDao(db);
    var equip = new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 2);
    boolean refused = false;
    try {
      store.change(1, equip, true);
    } catch (IllegalStateException failure) {
      refused = failure.getCause() != null && failure.getCause().getMessage().contains("slot was not saved");
    }
    long newState = scalar(db, "SELECT equipped*100+slot_index FROM character_inventory WHERE id=101");
    long oldLink = ordinaryLink(db);
    System.out.printf("ordinary gear swap=%s refused=%s newState=%d link=%d%n", swap, refused, newState, oldLink);
    require(refused && newState == 2 && oldLink == (swap ? 103 : 0),
        "ordinary slot write committed only one side");
    if (swap) {
      require(scalar(db, "SELECT equipped*100+slot_index FROM character_inventory WHERE id=103") == 99,
          "old equipment was unequipped by failed swap");
    }
    sql(db, "DROP TRIGGER ignore_native_slot");
    require(store.change(1, equip, true).equippedInstance() == 101 && ordinaryLink(db) == 101,
        "normal equip retry");
    var unequip = new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 3);
    store.change(1, unequip, false);
    require(ordinaryLink(db) == 0 && scalar(db,
        "SELECT equipped*100+slot_index FROM character_inventory WHERE id=101") == 3, "normal removal");
    require(scalar(db, "SELECT equipped*100+slot_index FROM character_inventory WHERE id=102") == 2,
        "other owner changed");
    System.out.println("PASS ordinary gear slot/instance atomic rollback, retry and removal");
  }

  public static void run(String mode, GameContext context, Session session,
      EmbeddedChannel channel, Database db) throws Exception {
    if (mode.endsWith("gear-empty") || mode.endsWith("gear-swap")) {
      checkGearCommit(context, session, channel, db, mode.endsWith("swap"));
      return;
    }
    var catalog = AppearanceCatalog.load(Path.of(System.getProperty("jfzr.test.resources")));
    if (mode.endsWith("config-rule") || mode.endsWith("config-level")) {
      checkConfigure(db, catalog, mode.endsWith("level"));
      return;
    }
    if (!mode.endsWith("dye-insert") && !mode.endsWith("dye-update")) {
      throw new IllegalArgumentException("Unknown wardrobe regression: " + mode);
    }
    sql(db, "DELETE FROM p3_guild_rule", "DELETE FROM p3_guild_level");
    SoloGuildProgress.configure(db, catalog);
    var colors = catalog.colors.keySet().stream().filter(n -> n > 0).sorted().limit(3).toList();
    require(colors.size() == 3, "Three known palette colors expected");
    seedDye(db, colors);
    checkDye(context, session, channel, db, colors, mode.endsWith("update"));
  }

  private static void seedGear(Database db, boolean swap) throws Exception {
    sql(db, "INSERT OR IGNORE INTO inventory_tab_map(tab_value,scope,code,name_cn,evidence)"
            + " VALUES(4,'AVATAR','AVATAR_TAB','Owned','test')",
        "UPDATE ClassInfo SET EquipCategories='OWNED_WARDROBE' WHERE CAST(ClassType AS INTEGER)=1",
        "INSERT INTO ClassInfo(row_id,Id,ClassType,EquipCategories)"
            + " SELECT 5842,'OwnedWardrobeClass',1,'OWNED_WARDROBE' WHERE NOT EXISTS"
            + " (SELECT 1 FROM ClassInfo WHERE CAST(ClassType AS INTEGER)=1)",
        "INSERT INTO ItemInfo(row_id,Id,Grade,InventoryTab,EquipInfo_EquipPart,EquipInfo_EquipCategory,"
            + " EquipInfo_LimitLevel) VALUES(5842,'OwnedHead','OWNED_GRADE','AVATAR_TAB','HEAD',"
            + "'OWNED_WARDROBE','(1,99)')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,"
            + " item_id,tab,equipped,stack_count) VALUES(5842,1,2,2,5842,5842,'OwnedHead',4,0,1)");
    if (swap) {
      sql(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,"
              + " item_id,tab,equipped,stack_count) VALUES(5843,1,0,-1,5843,5842,'OwnedHead',4,1,1)",
          "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(1,1,1,5843)");
    }
  }

  private static List<Integer> wearRequest(EquipmentActions actions, Session session,
      EmbeddedChannel channel, boolean equip, int bagSlot) {
    var body = new PacketWriter().u16(7).fixedUtf16("AVATAR", 7).u16(1)
        .u16(11).fixedUtf16("AVATAR_TAB", 11).u16(bagSlot).toByteArray();
    int opcode = equip ? EquipmentActionCodec.EQUIP : EquipmentActionCodec.UNEQUIP;
    require(actions.onPacket(session, new Packet(opcode, body)), "ordinary equipment request was not handled");
    return drainResults(channel, equip ? EquipmentActionCodec.EQUIP_RESULT : EquipmentActionCodec.UNEQUIP_RESULT);
  }

  private static long headInstance(Database db) throws Exception {
    return scalar(db, "SELECT coalesce(max(instance),0) FROM p3_worn WHERE character_id=1 AND tab=1 AND slot=1");
  }

  private static void checkGearCommit(GameContext context, Session session, EmbeddedChannel channel,
      Database db, boolean swap) throws Exception {
    seedGear(db, swap);
    var actions = new EquipmentActions(context);
    sql(db, "CREATE TRIGGER ignore_head BEFORE INSERT ON p3_worn WHEN NEW.instance=5842 "
        + "BEGIN SELECT RAISE(IGNORE); END");
    var result = wearRequest(actions, session, channel, true, 2);
    long head = headInstance(db);
    long bag = scalar(db, "SELECT slot_index FROM character_inventory WHERE id=5842");
    System.out.printf("ignored equipment link swap=%s response=%s head=%d bag=%d%n", swap, result, head, bag);
    require(result.equals(List.of(7)) && bag == 2 && head == (swap ? 5843 : 0),
        "an ignored worn-slot write hid a bag item or lost the old equipped item");
    require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=5842") == 0, "item marked equipped");
    sql(db, "DROP TRIGGER ignore_head");
    require(wearRequest(actions, session, channel, true, 2).equals(List.of(0)), "ordinary retry failed");
    require(headInstance(db) == 5842, "successful retry has no worn instance");
    require(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=5842") == -1, "new head in bag");
    if (swap) {
      require(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=5843 AND equipped=0") == 2,
          "swap lost the old head");
    }
    require(wearRequest(actions, session, channel, false, 3).equals(List.of(0)), "ordinary removal failed");
    require(headInstance(db) == 0 && scalar(db,
        "SELECT slot_index FROM character_inventory WHERE id=5842 AND equipped=0") == 3,
        "unequipped head not visible in the selected role's free slot");
    System.out.println("PASS ordinary equip, ignored link rolls back, retry and unequip preserve both instances");
  }

  private static void checkConfigure(Database db, AppearanceCatalog rules, boolean level) throws Exception {
    sql(db, "DELETE FROM p3_guild_rule", "DELETE FROM p3_guild_level");
    var before = SoloGuildProgress.catalog(db);
    String target = level ? "p3_guild_level WHEN NEW.level=2" : "p3_guild_rule";
    sql(db, "CREATE TRIGGER ignore_rule BEFORE INSERT ON " + target + " BEGIN SELECT RAISE(IGNORE); END");
    boolean rejected = false;
    try {
      SoloGuildProgress.configure(db, rules);
    } catch (SQLException failure) {
      String expected = level ? "Guild level threshold was not saved" : "Guild rule was not saved";
      require(expected.equals(failure.getMessage()),
          "Unexpected configure error: " + failure);
      rejected = true;
    }
    long savedRules = scalar(db, "SELECT count(*) FROM p3_guild_rule");
    long savedLevels = scalar(db, "SELECT count(*) FROM p3_guild_level");
    boolean published = SoloGuildProgress.catalog(db) != before;
    System.out.printf("ignored guild row: rejected=%s rule=%d levels=%d published=%s%n",
        rejected, savedRules, savedLevels, published);
    require(rejected && savedRules == 0 && savedLevels == 0 && !published,
        "ignored guild configuration was published");
    sql(db, "DROP TRIGGER ignore_rule");
    SoloGuildProgress.configure(db, rules);
    SoloGuildProgress.configure(db, rules);
    require(SoloGuildProgress.catalog(db) == rules && scalar(db, "SELECT count(*) FROM p3_guild_rule") == 1
        && scalar(db, "SELECT count(*) FROM p3_guild_level") == rules.thresholds.size(),
        "catalog retry did not install all thresholds");
    System.out.println("PASS guild configuration rollback and replay " + rules.thresholds.size());
  }

  private static void seedDye(Database db, List<Integer> colors) throws Exception {
    sql(db, "INSERT INTO ItemInfo(row_id,Id,Grade,Dyeable,EquipInfo_EquipPart)"
            + " VALUES(5841,'OwnedColorFixture','OWNED_GRADE','true','OWNED_PART')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped)"
            + " VALUES(5841,1,1,1,5841,5841,'OwnedColorFixture',4,1)",
        "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(1,1,1,5841)",
        "INSERT OR REPLACE INTO account_dye_point(account_id,points) VALUES(1,100)",
        "INSERT INTO AvatarDyePaletteInfo(IsNormal,PaletteColorTable,RequiredDyePoint)"
            + " VALUES('true','" + colors.get(0) + "','7'),('true','" + colors.get(1) + "','11')");
  }

  private static void checkDye(GameContext context, Session session, EmbeddedChannel channel,
      Database db, List<Integer> colors, boolean update) throws Exception {
    if (update) {
      sql(db, "INSERT INTO p3_dye(instance,channel,color) VALUES(5841,2," + colors.get(2) + ")");
    }
    var previous = AvatarDyes.palette(db, 5841);
    String operation = update ? "UPDATE OF color" : "INSERT";
    sql(db, "CREATE TRIGGER ignore_color BEFORE " + operation + " ON p3_dye WHEN NEW.channel=2 "
        + "BEGIN SELECT RAISE(IGNORE); END");
    var action = wrapRealCrc16(0xB566, (byte) 1, dyeBody(colors.get(0), colors.get(1)));
    var rejected = submit(context, session, channel, action);
    long points = scalar(db, "SELECT points FROM account_dye_point WHERE account_id=1");
    var actual = AvatarDyes.palette(db, 5841);
    System.out.printf("ignored %s: reply=%s points=%d before=%s actual=%s%n",
        operation, rejected, points, previous, actual);
    require(rejected.equals(List.of(1)) && points == 100 && previous.equals(actual),
        "ignored dye write charged or returned success");
    sql(db, "DROP TRIGGER ignore_color");
    require(submit(context, session, channel, action).equals(List.of(0)), "retry response");
    require(submit(context, session, channel, action).equals(List.of(0)), "repeat response");
    require(AvatarDyes.palette(db, 5841).equals(Map.of(1, colors.get(0), 2, colors.get(1)))
        && scalar(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82,
        "retry/replay must set both channels and charge exactly 18");
    boolean hasExpireTime;
    try (var connection = db.open()) {
      hasExpireTime = StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time");
    }
    if (hasExpireTime) {
      sql(db, "UPDATE character_inventory SET expire_time='2020-01-01 00:00:00' WHERE id=5841");
      var expiredAction = wrapRealCrc16(0xB566, (byte) 2, dyeBody(colors.get(2), colors.get(1)));
      require(submit(context, session, channel, expiredAction).equals(List.of(1)),
          "expired worn item must return 0xE237 Result=1");
      require(AvatarDyes.palette(db, 5841).equals(Map.of(1, colors.get(0), 2, colors.get(1)))
          && scalar(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 82,
          "expired worn item dye must not mutate p3_dye or deduct dye points");
    }
    System.out.println("PASS original owned dye entry rollback and one charge 100->82");
  }

  private static byte[] dyeBody(int first, int second) {
    return new PacketWriter().fieldTag("DyeAvatarInfos").u16(14652).u32(1)
        .fieldTag("item_0").fieldTag("7ce804c3ad055c82c36ff80e34bab0c5").u32(1).u32(1)
        .fieldTag("DyeChannelInfos").u16(52878).u32(2).u32(1).u32(first).u32(2).u32(second)
        .toByteArray();
  }

  private static Packet wrapRealCrc16(int opcode, byte seq, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = seq;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF,
      stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
      value = ((value << 1) ^ poly) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private static List<Integer> submit(GameContext context, Session session, EmbeddedChannel channel,
      Packet action) {
    DyePointService.apply(context, session, action);
    return drainResults(channel, 0xE237);
  }

  private static List<Integer> drainResults(EmbeddedChannel channel, int resultOpcode) {
    channel.runPendingTasks();
    var results = new ArrayList<Integer>();
    ByteBuf buffer;
    while ((buffer = channel.readOutbound()) != null) {
      try {
        readResults(buffer, results, resultOpcode);
      } finally {
        buffer.release();
      }
    }
    return results;
  }

  private static void readResults(ByteBuf buffer, List<Integer> results, int resultOpcode) {
    while (buffer.isReadable()) {
      int at = buffer.readerIndex();
      int size = buffer.getUnsignedShortLE(at);
      require(size >= 6 && size <= buffer.readableBytes(), "incomplete owned frame");
      if (buffer.getUnsignedShortLE(at + 4) == resultOpcode) {
        require(size >= 10, "short wardrobe response");
        results.add(buffer.getIntLE(at + 6));
      }
      buffer.skipBytes(size);
    }
  }

  private static long scalar(Database db, String query) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      require(rows.next(), "missing expected row");
      return rows.getLong(1);
    }
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
    }
  }

  private static void expiredDyeRegression(Path output) throws Exception {
    java.nio.file.Files.createDirectory(output);
    var rules = seedMinimalCatalog(output.resolve("res"));
    try (var db = new Database(output.resolve("dye-expired.db").toString())) {
      seedExpiredDyeDb(db, rules, true);
      var expired = new AvatarDyes.Change(1, 1, Map.of(1, 1));
      var permNull = new AvatarDyes.Change(1, 2, Map.of(1, 1));
      assertDyeRejected(db, List.of(expired));
      assertDyeRejected(db, List.of(permNull, expired));
      var wallet = AvatarDyes.dye(db, 1L, List.of(
          permNull, new AvatarDyes.Change(1, 3, Map.of(1, 1)), new AvatarDyes.Change(1, 4, Map.of(1, 1))));
      require(wallet.oldPoints() == 100 && wallet.newPoints() == 55
          && scalar(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 55
          && scalar(db, "SELECT COUNT(*) FROM p3_dye") == 3 && AvatarDyes.palette(db, 6001).isEmpty(),
          "unexpired and permanent avatars must dye cleanly without touching expired item");
    }
    try (var legacyDb = new Database(output.resolve("dye-legacy.db").toString())) {
      seedExpiredDyeDb(legacyDb, rules, false);
      var wallet = AvatarDyes.dye(legacyDb, 1L, List.of(new AvatarDyes.Change(1, 2, Map.of(1, 1))));
      require(wallet.oldPoints() == 100 && wallet.newPoints() == 85
          && scalar(legacyDb, "SELECT COUNT(*) FROM p3_dye WHERE instance=6002") == 1,
          "legacy schema without expire_time must still allow dyeing");
    }
    System.out.println("PASS expired worn avatar dye rejection, atomic rollback and legacy schema");
  }

  private static void assertDyeRejected(Database db, List<AvatarDyes.Change> changes) throws Exception {
    boolean rejected = false;
    try {
      AvatarDyes.dye(db, 1L, changes);
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    require(rejected && scalar(db, "SELECT points FROM account_dye_point WHERE account_id=1") == 100
        && scalar(db, "SELECT COUNT(*) FROM p3_dye") == 0,
        "expired worn avatar dye must fail atomically without charging or writing p3_dye");
  }

  private static AppearanceCatalog seedMinimalCatalog(Path root) throws Exception {
    var itemDir = root.resolve("Common/Database/Item");
    java.nio.file.Files.createDirectories(itemDir);
    java.nio.file.Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"),
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + "<item><key value=\"0\"/><value value=\"(1,1,1,1)\"/></item>"
            + "<item><key value=\"1\"/><value value=\"(1,0,0,1)\"/></item>"
            + "</ColorInfoList></AvatarDyeColorInfo></Root>");
    java.nio.file.Files.writeString(root.resolve("Common/Database/GuildInfo.xml"),
        "<Root><GuildInfo><MaxLevel value=\"1\"/><XpTable><item value=\"0\"/></XpTable>"
            + "<ConnectionGainGuildXp value=\"0\"/><SpentFatigueGainGuildXp value=\"0\"/>"
            + "<SpGainPerLevelUp value=\"0\"/><Skills><item><Id value=\"Solo\"/></item></Skills></GuildInfo></Root>");
    return AppearanceCatalog.load(root);
  }

  private static void seedExpiredDyeDb(Database db, AppearanceCatalog rules, boolean withExpire) throws Exception {
    String expireCol = withExpire ? ",expire_time TEXT" : "";
    sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER)",
        "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,novice INTEGER,level INTEGER)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
        "CREATE TABLE character_fatigue(character_id INTEGER,business_day TEXT,base_spent INTEGER,membership_spent INTEGER)",
        "CREATE TABLE account_dye_point(account_id INTEGER PRIMARY KEY,points INTEGER)",
        "CREATE TABLE AvatarDyePaletteInfo(IsNormal TEXT,PaletteColorTable TEXT,RequiredDyePoint INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,Dyeable TEXT,EquipInfo_EquipPart TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,item_id TEXT,equipped INTEGER" + expireCol + ")",
        "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p3_dye(instance INTEGER,channel INTEGER,color INTEGER,PRIMARY KEY(instance,channel))",
        "INSERT INTO game_character VALUES(1,1)", "INSERT INTO account_dye_point VALUES(1,100)",
        "INSERT INTO AvatarDyePaletteInfo VALUES('true','1',15)",
        "INSERT INTO ItemInfo VALUES(6000,'TimedAvatar','NORMAL','true','HEAD')");
    if (withExpire) {
      sql(db, "INSERT INTO character_inventory VALUES(6001,1,6000,'TimedAvatar',1,'2000-01-01 00:00:00'),"
              + "(6002,1,6000,'TimedAvatar',1,NULL),(6003,1,6000,'TimedAvatar',1,''),"
              + "(6004,1,6000,'TimedAvatar',1,'2099-12-31 23:59:59')",
          "INSERT INTO p3_worn VALUES(1,1,1,6001),(1,1,2,6002),(1,1,3,6003),(1,1,4,6004)");
    } else {
      sql(db, "INSERT INTO character_inventory VALUES(6002,1,6000,'TimedAvatar',1)",
          "INSERT INTO p3_worn VALUES(1,1,2,6002)");
    }
    try (var connection = db.open()) {
      SoloGuildProgress.schema(connection);
    }
    SoloGuildProgress.configure(db, rules);
  }

  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }
}
