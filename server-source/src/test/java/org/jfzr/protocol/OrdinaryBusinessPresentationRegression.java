// 【职责】在全新本机隔离投影验证普通任务、库存、成长展示、静态掉落与材料查询的扁平重构。
// 【输入输出】自造角色和道具、内存 SQLite 静态/材料控制；真实原生产入口，固定输出摘要。
// 【不变量】不监听、无账号登录、母本不接触；原身份、顺序、拒绝和字段保持。
// 【复核】两份候选以同一已验证零玩家种子分别运行，测试辅助私有分支不代表原游戏通关。
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.BossDropSourceInspector;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class OrdinaryBusinessPresentationRegression {
  private static final String OWNER = "OwnedPresentation";
  private static final String ACCOUNT = "owned-presentation-fixture";
  private static final String ITEM = "CP351OwnedPotion";
  private static final long ROLE = 73151L;
  private static final long ROW = 987654321L;
  private static final long INSTANCE = 73152L;

  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private static byte[] concat(byte[]... chunks) {
    var output = new ByteArrayOutputStream();
    for (byte[] raw : chunks) {
      output.writeBytes(raw);
    }
    return output.toByteArray();
  }

  private static byte[] le(int... values) {
    var out = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
    for (int value : values) {
      out.putInt(value);
    }
    return out.array();
  }

  private static void bytes(DataOutputStream out, byte[] value) throws Exception {
    out.writeInt(value == null ? -1 : value.length);
    if (value != null) {
      out.write(value);
    }
  }

  private interface FailingCall {
    void run() throws Exception;
  }

  private static void rejected(FailingCall call, String message) throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected rejection: " + message);
    } catch (InvocationTargetException failure) {
      require(failure.getCause() instanceof RuntimeException, "Expected ordinary refusal");
    } catch (IllegalArgumentException | IllegalStateException failure) {
      require(failure.getMessage() != null, "Expected explicit ordinary error");
    }
  }

  private static void equipment(DataOutputStream out) throws Exception {
    String[] inputs = {null, "", "  ", "1, 2,,-7", "x,3, q, 5", "2147483647,-2147483648",
        "2147483648, -2147483649", " 1 , +2, 1, -0 "};
    int[] counts = {0, 0, 0, 3, 2, 2, 0, 4};
    for (int index = 0; index < inputs.length; index++) {
      byte[] raw = EquipmentBuilder.build(new byte[1], ACCOUNT, OWNER, inputs[index]);
      require(raw == null ? counts[index] == 0 : EquipmentBuilder.parseCount(raw) == counts[index],
          "Ordinary equipment location order/count");
      bytes(out, raw);
    }
  }

  private static void quest(DataOutputStream out) throws Exception {
    String[] stages = {null, "", " ", "OwnedStage", "OwnedStage|OtherOwnedStage"};
    for (String stage : stages) {
      var objective = new QuestDao.Objective("ID", "OwnedNpc", 7, 3, stage);
      var active = new QuestDao.Active("OwnedQuest", "ACCEPTED", List.of(objective));
      var condition = QuestBusinessPackets.condition(active);
      var remain = (Map<?, ?>) condition.get("RemainCondition");
      var kills = (List<?>) remain.get("RemainKillNpcInfos");
      var value = (Map<?, ?>) ((Map<?, ?>) kills.getFirst()).get("Value");
      List<?> expected = stage == null || stage.isBlank() ? List.of()
          : Arrays.stream(stage.split("\\|")).map(s -> Map.of("Value", s)).toList();
      require(expected.equals(value.get("Stages")) && Long.valueOf(3).equals(value.get("Value")),
          "Ordinary saved stage restrictions");
      bytes(out, QuestBusinessPackets.active(OWNER, active, true));
      bytes(out, QuestBusinessPackets.active(OWNER, active, false));
    }
    for (String stage : new String[]{"Owned|", "|Owned", "Owned||Other", "Owned\0Other"}) {
      var objective = new QuestDao.Objective("ID", "OwnedNpc", 7, 3, stage);
      rejected(() -> QuestBusinessPackets.condition(new QuestDao.Active("Q", "ACCEPTED",
          List.of(objective))), "invalid saved stage");
    }
    rejected(() -> QuestBusinessPackets.condition(new QuestDao.Active("Q", "ACCEPTED",
        List.of(new QuestDao.Objective("ID", "Owned", 1, 2, null)))), "invalid saved count");
  }

  private static void ordinaryFixture(GameContext context) throws Exception {
    try (Connection connection = context.database().open(); var sql = connection.createStatement()) {
      require(sql.executeUpdate("INSERT INTO account(id,login,password_hash) VALUES("
          + ROLE + ",'" + ACCOUNT + "','')") == 1, "Synthetic account only");
      require(sql.executeUpdate("INSERT INTO game_character(id,account_id,slot_index,name,"
          + "class_id,level,exp,gold) VALUES(" + ROLE + "," + ROLE + ",0,'" + OWNER
          + "',0,35,123456,100)") == 1, "Synthetic role only");
      require(sql.executeUpdate("INSERT INTO character_progression(character_id,skill_points) VALUES("
          + ROLE + ",77)") == 1, "Synthetic saved points");
      sql.executeUpdate("INSERT INTO ItemInfo(row_id,src_file,Id,Grade,ItemLevel,InventoryTab,"
          + "EquipInfo_MaxDurability,EquipInfo_EquipPart,MaxStackCount,MaxPossessionLimit) VALUES("
          + ROW + ",'owned-fixture','" + ITEM + "','LOW','1','CONSUME_TAB','0','NONE','99','99')");
      // Normal catalog invalidators may add changes to SQLite's update count.
      try (var rows = sql.executeQuery("SELECT count(*) FROM ItemInfo WHERE row_id=" + ROW
          + " AND Id='" + ITEM + "' AND Grade='LOW' AND InventoryTab='CONSUME_TAB'")) {
        require(rows.next() && rows.getInt(1) == 1, "Exact synthetic item definition");
      }
      require(sql.executeUpdate("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,"
          + "item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
          + " VALUES(" + INSTANCE + "," + ROLE + ",1,1,87654,0,'" + ITEM + "'," + ROW
          + ",'LOW',0,3,0,1)") == 1, "Synthetic inventory only");
    }
  }

  private static Session actor() {
    var session = new Session("owned-ordinary-display", null, Stage.GAME);
    session.characterId((int) ROLE);
    session.playerSerial(73153);
    return session;
  }

  private static void progression(GameContext context, Session session, DataOutputStream out)
      throws Exception {
    byte[] head = concat(RoleTextFields.wstr(ACCOUNT), RoleTextFields.wstr(OWNER));
    Packet dynamic = new Packet(15724, concat(head, le(1, 2, 3)));
    Packet actual = ProgressionSync.rewrite(context, session, dynamic);
    var decoded = ByteBuffer.wrap(actual.body()).order(ByteOrder.LITTLE_ENDIAN);
    require(decoded.getInt(head.length + 4) == 35 && decoded.getInt(head.length + 8) == 123456,
        "Saved level and XP");
    bytes(out, actual.body());
    byte[] missing = concat(RoleTextFields.wstr("Other"), RoleTextFields.wstr(OWNER));
    var unknown = new Packet(15724, missing);
    require(ProgressionSync.rewrite(context, session, unknown) == unknown, "Unknown display ignored");
    rejected(() -> ProgressionSync.rewrite(context, session, new Packet(15724, head)),
        "Short matching response");
    for (int mode : new int[]{0, 2}) {
      Packet notice = new Packet(9317, ProgressionSync.playerInfo(OWNER, mode, 0, 0, 8));
      int expected = mode == 0 ? 35 : 77;
      bytes(out, ProgressionSync.rewrite(context, session, notice).body());
      require(Arrays.equals(ProgressionSync.playerInfo(OWNER, mode, expected, expected, 8),
          ProgressionSync.rewrite(context, session, notice).body()), "Saved ordinary notice");
    }
    Packet xp = new Packet(9317, ProgressionSync.experience(OWNER, 123, 8, 1));
    require(ProgressionSync.rewrite(context, session, xp) == xp, "Original XP notice unchanged");
  }

  private static FeatureDb.InvRow inventoryItem() {
    return new FeatureDb.InvRow(INSTANCE, 1, 1, ROW, ITEM, 3, false, "");
  }

  private static void inventory(GameContext context, Session session, DataOutputStream out)
      throws Exception {
    var item = inventoryItem();
    byte[] source = BackpackSender.buildDefinition(item, 3);
    var packet = new Packet(60812, source);
    byte[] unchanged = source.clone();
    var updated = InventoryItemMetadataSync.rewrite(context, session, packet);
    require(Arrays.equals(source, unchanged) && updated.opcode() == 60812, "No input mutation");
    bytes(out, updated.body());
    for (int offset : new int[]{4, 6, 10, 14}) {
      byte[] wrong = source.clone();
      Arrays.fill(wrong, offset, offset + (offset < 10 ? 2 : 4), (byte) 0);
      var bad = new Packet(60812, wrong);
      require(InventoryItemMetadataSync.rewrite(context, session, bad) == bad,
          "Unknown or mismatched inventory fields ignored");
    }
    var shortBody = new Packet(60812, new byte[25]);
    require(InventoryItemMetadataSync.rewrite(context, session, shortBody) == shortBody,
        "Short ordinary packet ignored");
    byte[] result = ConsumableUseCodec.reply(context, session,
        new ConsumableUseDao.Outcome("OK", "", item, 3, List.of(), ""));
    bytes(out, result);
    try (Connection connection = context.database().open(); var sql = connection.createStatement()) {
      require(sql.executeUpdate("DELETE FROM character_inventory WHERE id=" + INSTANCE) == 1,
          "Synthetic consumption only");
    }
    byte[] consumed = ConsumableUseCodec.reply(context, session,
        new ConsumableUseDao.Outcome("OK", "", item, 0, List.of(), ""));
    bytes(out, consumed);
  }

  private static String digest(Path path) throws Exception {
    try (var input = Files.newInputStream(path)) {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.readAllBytes()));
    }
  }

  private static void stamp(Connection db, Path root, String name, String xml) throws Exception {
    Path file = root.resolve(name);
    Files.writeString(file, xml);
    try (var query = db.prepareStatement("INSERT INTO sdb_source_import_state VALUES(?,?)")) {
      query.setString(1, name);
      query.setString(2, digest(file));
      query.executeUpdate();
    }
  }

  private static void bosses(Path root, DataOutputStream out) throws Exception {
    Files.createDirectory(root);
    try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:");
         var sql = db.createStatement()) {
      sql.execute("CREATE TABLE sdb_source_import_state(source_file TEXT,sha256 TEXT)");
      sql.execute("CREATE TABLE Npc(Id TEXT,src_file TEXT,Rank TEXT)");
      stamp(db, root, "OwnedRoster.xml", "<allm><NpcList><item value=\"/Database/OwnedBoss.xml\"/>"
          + "</NpcList></allm>");
      stamp(db, root, "OwnedBoss.xml", "<allm><NpcInfos/></allm>");
      sql.execute("INSERT INTO Npc VALUES('A','OwnedBoss.xml','BOSS'),('B','OwnedBoss.xml','BOSS'),"
          + "('C','OwnedBoss.xml','NORMAL'),('D','Other.xml','BOSS'),"
          + "('E','OwnedBoss.xml','BOSS'),('E','OwnedBoss.xml','BOSS')");
      var master = new QuestRulesDao.Value("DatabaseList", "", "", List.of(
          new QuestRulesDao.Value("NpcListFilePath", "", "/Database/OwnedRoster.xml", List.of())));
      Class<?> policy = Class.forName("org.jfzr.data.dao.BossDropSourceInspector$Policy");
      var constructor = policy.getDeclaredConstructor(String.class, QuestRulesDao.Value.class);
      constructor.setAccessible(true);
      var policies = new LinkedHashMap<String, Object>();
      for (String id : List.of("A", "B", "C", "D", "E", "Missing")) {
        policies.put(id, constructor.newInstance("Owned.xml", QuestRulesDao.EMPTY));
      }
      Method method = BossDropSourceInspector.class.getDeclaredMethod("verifiedBosses",
          Connection.class, Path.class, QuestRulesDao.Value.class, Map.class);
      method.setAccessible(true);
      var actual = (Map<?, ?>) method.invoke(null, db, root, master, policies);
      require(actual.keySet().equals(java.util.Set.of("A", "B")), "Ordinary static boss membership");
      out.writeUTF("A,B");
      Files.writeString(root.resolve("OwnedBoss.xml"), "<allm><Changed/></allm>");
      rejected(() -> method.invoke(null, db, root, master, policies), "Changed source SHA refusal");
    }
  }

  private static void materials(DataOutputStream out) throws Exception {
    try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:");
         var sql = db.createStatement()) {
      sql.execute("CREATE TABLE character_inventory(id INTEGER,character_id INTEGER,item_id TEXT,"
          + "equipped INTEGER,slot_index INTEGER,tab INTEGER,stack_count INTEGER,"
          + "item_serial INTEGER,item_serial_hi INTEGER)");
      sql.execute("CREATE TABLE economy_auction_escrow(item_uid INTEGER)");
      sql.execute("INSERT INTO character_inventory VALUES(1,1,'OwnedMat',0,0,3,2,11,0),"
          + "(2,1,'OwnedMat',0,1,3,4,12,0),(3,2,'OwnedMat',0,0,3,99,13,0),"
          + "(4,1,'OwnedMat',1,0,3,99,14,0),(5,1,'OwnedMat',0,2,3,0,15,0)");
      Method method = SalvageRecoveryVault.class.getDeclaredMethod("boundMaterialUids",
          Connection.class, long.class, String.class, int.class);
      method.setAccessible(true);
      for (int qty : new int[]{1, 2, 3, 6}) {
        var actual = (Map<?, ?>) method.invoke(null, db, 1L, "OwnedMat", qty);
        require(actual.equals(qty <= 2 ? Map.of(1L, 11L) : Map.of(1L, 11L, 2L, 12L)),
            "Bound materials in exact stable slot order");
        out.writeInt(actual.size());
      }
      rejected(() -> method.invoke(null, db, 1L, "OwnedMat", 7), "Invalid material stack");
      rejected(() -> method.invoke(null, db, 1L, "Missing", 1), "Missing materials");
      sql.execute("INSERT INTO economy_auction_escrow VALUES(11)");
      rejected(() -> method.invoke(null, db, 1L, "OwnedMat", 1), "Duplicate identity");
    }
  }

  public static void main(String[] args) throws Exception {
    ServerConfig config = ServerConfig.load();
    Path path = Path.of(config.databasePath()).toAbsolutePath().normalize();
    require(path.getFileName().toString().equals("ordinary-presentation-isolated.sqlite")
        && path.getParent().equals(Path.of(".").toRealPath()), "Exclusive fixture path");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path.toUri() + "?mode=ro");
         var query = db.createStatement();
         var row = query.executeQuery("SELECT allow_local FROM ordinary_presentation_fixture")) {
      require(row.next() && row.getInt(1) == 1 && !row.next(), "Synthetic fixture only");
    }
    var hash = MessageDigest.getInstance("SHA-256");
    try (var context = GameContext.create(config);
         var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), hash))) {
      equipment(output);
      quest(output);
      ordinaryFixture(context);
      var session = actor();
      progression(context, session, output);
      inventory(context, session, output);
      bosses(Path.of("owned-boss-fixture").toAbsolutePath().normalize(), output);
      materials(output);
      try (Connection connection = context.database().open(); var sql = connection.createStatement()) {
        require(sql.executeUpdate("DELETE FROM character_progression WHERE character_id=" + ROLE) == 1,
            "Retire synthetic points");
        require(sql.executeUpdate("DELETE FROM game_character WHERE id=" + ROLE
            + " AND name='" + OWNER + "'") == 1, "Retire exact synthetic role");
        require(sql.executeUpdate("DELETE FROM account WHERE id=" + ROLE
            + " AND login='" + ACCOUNT + "'") == 1, "Retire exact synthetic account");
      }
    }
    System.out.println("ORDINARY_BUSINESS_REFACTOR_FULL_SHA " + HexFormat.of().formatHex(hash.digest()));
  }
}
