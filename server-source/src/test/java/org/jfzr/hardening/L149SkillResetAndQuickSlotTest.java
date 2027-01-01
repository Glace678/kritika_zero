// 【职责】回归验证自动成长技能洗点放行、非自动成长/越界篡改拒绝与快捷栏参数异常收敛。
// 【上下游】在隔离临时 SQLite 库中通过 SkillResetSync、SkillGrowthDao 与 SkillActions.onPacket 验证全链路。
// 【不变量】仅放行同时匹配规则目标与成长事件的自动成长等级；真实 SQLite 故障不得被 quickSlot 静默吞掉。
// 【复核】自动成长洗点退款、非自动/超目标/无事件篡改拒绝、未学技能与未持有道具静默拒绝及库故障上抛。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.feature.SkillActions;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L149SkillResetAndQuickSlotTest {
  private static final ConsumableUseCodec.Request RESET_SLOT = new ConsumableUseCodec.Request(1, 3);
  private static final int OPCODE_SET_QUICK_SLOT = 65242;
  private static final int[] CRC_TABLE = crcTable();

  private L149SkillResetAndQuickSlotTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l149-skill-reset-quickslot-");
    try {
      verifyAutoGrowthPaidSkillReset(work.resolve("auto-growth-reset.sqlite"));
      verifyNonAutoGrowthTamperRejected(work.resolve("tamper-non-auto.sqlite"));
      verifyAutoGrowthAboveTargetTamperRejected(work.resolve("tamper-above-target.sqlite"));
      verifyAutoGrowthWithoutEventTamperRejected(work.resolve("tamper-no-event.sqlite"));
      verifyQuickSlotExceptionHandling(work.resolve("quick-slot.sqlite"));
    } finally {
      deleteTree(work);
    }
    System.out.println("PASS L149SkillResetAndQuickSlotTest");
  }

  private static void verifyAutoGrowthPaidSkillReset(Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedResetSchema(db);
      try (var sql = db.createStatement()) {
        sql.execute("UPDATE game_character SET level=7 WHERE id=71");
      }
      db.setAutoCommit(false);
      SkillGrowthDao.synchronize(db, 71);
      db.commit();
      db.setAutoCommit(true);

      require(
          queryInt(db, "SELECT level FROM character_skill WHERE character_id=71 AND skill_id='AutoMastery'") == 4,
          "AutoMastery should be raised to 4 by SkillGrowthDao.synchronize");
      require(
          queryInt(db, "SELECT count(*) FROM character_skill_growth_event WHERE character_id=71 AND skill_id='AutoMastery' AND old_level=2 AND new_level=4") == 1,
          "Expected growth event from 2 to 4");

      Session role = resetSession(channel);
      Object result = invokeApplyIfReset(db, role, RESET_SLOT);
      require(result != null, "Reset stone must be applied");
      require((int) invokeAccessor(result, "oldSp") == 20, "Unexpected oldSp");
      require((int) invokeAccessor(result, "newSp") == 27, "Expected refund 3+4=7 SP");
      @SuppressWarnings("unchecked")
      Map<String, Integer> levels = (Map<String, Integer>) invokeAccessor(result, "levels");
      require(
          Map.of("AutoMastery", 4, "PaidSlash", 1).equals(levels),
          "Expected AutoMastery kept at 4 and PaidSlash reset to 1, got " + levels);
      require(
          queryInt(db, "SELECT level FROM character_skill WHERE character_id=71 AND skill_id='AutoMastery'") == 4,
          "DB AutoMastery should remain at auto-growth level 4");
      require(
          queryInt(db, "SELECT level FROM character_skill WHERE character_id=71 AND skill_id='PaidSlash'") == 1,
          "DB PaidSlash should be reset to base level 1");
      require(
          queryInt(db, "SELECT skill_points FROM character_progression WHERE character_id=71") == 27,
          "DB SP should reflect 7 SP refund");
      require(
          queryInt(db, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "Reset stone should be decremented");
      require(
          queryInt(db, "SELECT last_id FROM character_skill_reset_mark WHERE character_id=71") == 2,
          "Reset cursor should advance to last spending id");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNonAutoGrowthTamperRejected(Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedResetSchema(db);
      try (var sql = db.createStatement()) {
        sql.execute("UPDATE character_skill SET level=3 WHERE character_id=71 AND skill_id='PaidSlash'");
      }
      assertResetRejected(db, resetSession(channel), "Skill changed outside paid history");
      require(
          queryInt(db, "SELECT skill_points FROM character_progression WHERE character_id=71") == 20,
          "SP must remain unchanged on tampered skill rejection");
      require(
          queryInt(db, "SELECT stack_count FROM character_inventory WHERE id=501") == 2,
          "Reset stone must remain unchanged on rejection");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAutoGrowthAboveTargetTamperRejected(Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedResetSchema(db);
      try (var sql = db.createStatement()) {
        sql.execute("UPDATE game_character SET level=7 WHERE id=71");
      }
      db.setAutoCommit(false);
      SkillGrowthDao.synchronize(db, 71);
      db.commit();
      db.setAutoCommit(true);
      try (var sql = db.createStatement()) {
        sql.execute("UPDATE character_skill SET level=5 WHERE character_id=71 AND skill_id='AutoMastery'");
      }
      assertResetRejected(db, resetSession(channel), "Skill changed outside paid history");
      require(
          queryInt(db, "SELECT skill_points FROM character_progression WHERE character_id=71") == 20,
          "SP must remain unchanged when auto-growth skill exceeds target");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAutoGrowthWithoutEventTamperRejected(Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedResetSchema(db);
      try (var sql = db.createStatement()) {
        sql.execute("UPDATE game_character SET level=7 WHERE id=71");
        sql.execute("UPDATE character_skill SET level=4 WHERE character_id=71 AND skill_id='AutoMastery'");
      }
      assertResetRejected(db, resetSession(channel), "Skill changed outside paid history");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyQuickSlotExceptionHandling(Path dbPath) throws Exception {
    Path resourceRoot = resolveResourceRoot();
    SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 100, 0);
    var channel = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString(), solo)) {
      seedQuickSlotSchema(db);
      ServerConfig config =
          new ServerConfig(
              "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resourceRoot.toString(),
              ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
              false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
      try (var ctx = newGameContext(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()))) {
        SkillActions actions = new SkillActions(ctx);
        Session session = new Session("l149-quickslot", channel, Stage.GAME);
        session.account("qs-tester");
        session.characterId(71);
        session.playerSerial(9001);

        boolean skillHandled =
            actions.onPacket(session, quickSlotPacket(1, "UnlearnedSkill", 0, 1));
        require(skillHandled, "SetQuickSlot for unlearned skill should be handled");
        require(channel.outboundMessages().isEmpty(), "Rejected skill quick-slot must emit no packets");

        boolean itemHandled =
            actions.onPacket(session, quickSlotPacket(2, "MissingPotion", 0, 0));
        require(itemHandled, "SetQuickSlot for missing item should be handled");
        require(channel.outboundMessages().isEmpty(), "Rejected item quick-slot must emit no packets");

        try (var conn = db.open(); var sql = conn.createStatement()) {
          require(
              queryInt(conn, "SELECT count(*) FROM character_item_quick_slot") == 0,
              "No item quick slot should be persisted on rejection");
          sql.execute(
              "CREATE TRIGGER fail_quick_slot_io BEFORE INSERT ON character_item_quick_slot"
                  + " BEGIN SELECT RAISE(ABORT,'simulated sqlite io error'); END");
        }

        boolean dbErrorPropagated = false;
        try {
          actions.onPacket(session, quickSlotPacket(3, "OwnedPotion", 0, 0));
        } catch (IllegalStateException expected) {
          dbErrorPropagated = expected.getCause() instanceof SQLException;
        }
        require(dbErrorPropagated, "Real SQLite failure must propagate IllegalStateException(SQLException)");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void seedResetSchema(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,exp INTEGER,class_id INTEGER)");
      sql.execute("CREATE TABLE ClassInfo(Id TEXT, ClassType INTEGER)");
      sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER)");
      sql.execute("""
          CREATE TABLE Skill(Id TEXT PRIMARY KEY,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,
            SkillDetailInfo_SpToLearn INTEGER,SkillDetailInfo_MinLevelToLearn INTEGER,
            SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,
            SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)
          """);
      sql.execute("""
          CREATE TABLE character_skill(character_id INTEGER,skill_id TEXT,level INTEGER,slot_order INTEGER,
            source TEXT,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id))
          """);
      sql.execute("""
          CREATE TABLE character_skill_growth_event(character_id INTEGER,skill_id TEXT,old_level INTEGER,new_level INTEGER)
          """);
      sql.execute("CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER)");
      sql.execute("CREATE TABLE character_skill_reset_mark(character_id INTEGER PRIMARY KEY,last_id INTEGER)");
      sql.execute("""
          CREATE TABLE character_skill_spending(id INTEGER PRIMARY KEY,character_id INTEGER,skill_id TEXT,
            old_level INTEGER,new_level INTEGER,sp_cost INTEGER)
          """);
      sql.execute("""
          CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,
            item_id TEXT,stack_count INTEGER,option_choice TEXT,expire_time TEXT,tab INTEGER,
            slot_index INTEGER,equipped INTEGER)
          """);
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER,Id TEXT,InventoryTab TEXT,UsableInfo_UseEffect TEXT)");
      sql.execute("CREATE TABLE inventory_tab_map(tab_value INTEGER,code TEXT,scope TEXT)");
      sql.execute("CREATE TABLE consumable_item_definition(item_id TEXT,definition_xml TEXT)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)");
      sql.execute("""
          CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)
          """);

      sql.execute("INSERT INTO game_character VALUES(71,1,0,3)");
      sql.execute("INSERT INTO ClassInfo VALUES('Warrior',3)");
      sql.execute("INSERT INTO character_progression VALUES(71,20)");
      sql.execute("INSERT INTO inventory_tab_map VALUES(1,'OWNED_CONSUMABLES','ROLE')");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0)");
      sql.execute("INSERT INTO ItemInfo VALUES(101,'own-reset','OWNED_CONSUMABLES','RESET_SKILLS')");
      sql.execute("INSERT INTO character_inventory VALUES(501,71,101,'own-reset',2,'','0',1,3,0)");
      sql.execute("""
          INSERT INTO consumable_item_definition VALUES('own-reset',
            '<item><UsableInfo><UseEffect value="RESET_SKILLS"/></UsableInfo></item>')
          """);
      sql.execute("""
          INSERT INTO Skill VALUES
            ('AutoMastery','Warrior','','PASSIVE',0,1,2,20,8,4),
            ('PaidSlash','Warrior','','ACTIVE',2,1,2,20,0,0)
          """);
      sql.execute("INSERT INTO skill_level_growth_rule VALUES('AutoMastery',1)");
      sql.execute("""
          INSERT INTO character_skill(character_id,skill_id,level,slot_order,source) VALUES
            (71,'AutoMastery',2,NULL,'paid'),
            (71,'PaidSlash',2,1,'paid')
          """);
      sql.execute("""
          INSERT INTO character_skill_spending VALUES
            (1,71,'AutoMastery',1,2,3),
            (2,71,'PaidSlash',1,2,4)
          """);
    }
  }

  private static void seedQuickSlotSchema(Database db) throws SQLException {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY,character_id INTEGER,item_id TEXT,
            stack_count INTEGER,equipped INTEGER DEFAULT 0)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_item_quick_slot(
            character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,
            slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot))
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS character_quick_slot_state(character_id INTEGER PRIMARY KEY,manually_changed INTEGER NOT NULL DEFAULT 0)");
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'qs-tester','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp) VALUES(71,1,0,'QuickHero',3,10,0)");
      sql.execute("INSERT INTO character_inventory(id,character_id,item_id,stack_count,equipped) VALUES(1,71,'OwnedPotion',5,0)");
    }
  }

  private static Packet quickSlotPacket(int slot, String command, int tab, int kind) {
    byte[] utf16 = command.getBytes(StandardCharsets.UTF_16LE);
    PacketWriter writer = new PacketWriter();
    writer.u32(slot);
    writer.u16(command.length() + 1);
    writer.bytes(utf16);
    writer.u16(0);
    writer.u16(tab);
    writer.u32(kind);
    byte[] payload = writer.toByteArray();

    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int checksum = checksum(OPCODE_SET_QUICK_SLOT, body);
    body[body.length - 2] = (byte) ((checksum >>> 8) & 255);
    body[body.length - 1] = (byte) (checksum & 255);
    return new Packet(OPCODE_SET_QUICK_SLOT, body);
  }

  private static int checksum(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value =
        step(
            step(step(step(step(step(0, total), total >>> 8), stream), stream >>> 8), opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = step(value, body[i]);
    }
    return value;
  }

  private static int step(int value, int input) {
    return (value << 8 & 65535) ^ CRC_TABLE[(value >>> 8) ^ (input & 255)];
  }

  private static int[] crcTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 65535;
      }
      table[i] = value;
    }
    return table;
  }

  private static GameContext newGameContext(
      ServerConfig config, Database db, WaveSpawner.View view) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, view);
  }

  private static Session resetSession(EmbeddedChannel channel) {
    Session role = new Session("l149-reset", channel, Stage.GAME);
    role.characterId(71);
    role.combatPlayerHp(100);
    role.villageEntry(true);
    return role;
  }

  private static Object invokeApplyIfReset(
      Connection db, Session role, ConsumableUseCodec.Request req) throws Exception {
    Class<?> syncClass = Class.forName("org.jfzr.feature.SkillResetSync");
    Method method =
        syncClass.getDeclaredMethod(
            "applyIfReset", Connection.class, Session.class, ConsumableUseCodec.Request.class);
    method.setAccessible(true);
    try {
      return method.invoke(null, db, role, req);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw wrapped;
    }
  }

  private static Object invokeAccessor(Object target, String name) throws Exception {
    Method method = target.getClass().getDeclaredMethod(name);
    method.setAccessible(true);
    return method.invoke(target);
  }

  private static void assertResetRejected(Connection db, Session role, String expectedMessage)
      throws Exception {
    try {
      invokeApplyIfReset(db, role, RESET_SLOT);
      throw new AssertionError("Expected IllegalArgumentException: " + expectedMessage);
    } catch (IllegalArgumentException actual) {
      require(
          expectedMessage.equals(actual.getMessage()),
          "Expected message '" + expectedMessage + "', got '" + actual.getMessage() + "'");
    }
  }

  private static Path resolveResourceRoot() {
    Path candidate = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(candidate)) {
      return candidate;
    }
    return Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static int queryInt(Connection db, String sql) throws SQLException {
    try (var st = db.createStatement(); var rs = st.executeQuery(sql)) {
      require(rs.next(), "Query returned no rows: " + sql);
      return rs.getInt(1);
    }
  }

  private static void require(boolean ok, String why) {
    if (!ok) {
      throw new AssertionError(why);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      paths.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    }
  }
}
