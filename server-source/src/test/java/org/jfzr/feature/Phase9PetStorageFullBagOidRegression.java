// 【模块职责】验证 p9_pet_storage 自增主键迁移与 0xDF8A 满包邮件兜底幂等键防历史碰撞回归。
// 【上下游】调用 Phase9Endgame.install、Phase9GameplayRouter(0xDF8A/0x911E) 与 MailService。
// 【不变量】仅使用临时目录与隔离 SQLite 库；不依赖外部资源或全局状态。
// 【修改指南】变更 p9_pet_storage 建表、迁移或 claimPetStorage 邮件兜底逻辑后运行本用例。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9PetStorageFullBagOidRegression {
  private record DeleteReply(int status, int mode, long oid) {}

  private static int assertions;

  private Phase9PetStorageFullBagOidRegression() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Pet storage regression assertion failed: " + label);
    }
    assertions++;
  }

  private static Packet envelope(int op, byte[] payload) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte b : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(op, framed);
  }

  private static DeleteReply sendDeletePetStorage(Phase9Endgame game, long oid, int mode)
      throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(candidate -> candidate.opcode() == 0xDF8A)
            .findFirst()
            .orElseThrow();
    byte[] body = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(oid, mode)));
    Packet reply = Phase9GameplayRouter.dispatch(game, envelope(0xDF8A, body), null, 1, 1L);
    check(reply.opcode() == 0x911E, "0xDF8A replies with 0x911E");
    var reader = new PacketReader(reply.body());
    int status = (int) reader.u32();
    int replyMode = reader.u8();
    long replyOid = reader.u64();
    check(reader.remaining() == 0, "0x911E reply fully decoded");
    return new DeleteReply(status, replyMode, replyOid);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      check(rows.next(), "scalar row exists: " + sql);
      return rows.getLong(1);
    }
  }

  private static String textScalar(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      check(rows.next(), "text scalar row exists: " + sql);
      return rows.getString(1);
    }
  }

  private static long insertStorageItem(Database db, long owner, String itemId, int count)
      throws Exception {
    try (var connection = db.open();
        PreparedStatement ps =
            connection.prepareStatement(
                "INSERT INTO p9_pet_storage(owner,kind,n) VALUES(?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      ps.setInt(3, count);
      check(ps.executeUpdate() == 1, "insert into p9_pet_storage");
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "generated oid returned");
        return keys.getLong(1);
      }
    }
  }

  private static void seedFullSchema(Database db, int roleSlotCap, boolean installPhase9)
      throws Exception {
    db.applySchema();
    if (installPhase9) {
      Phase9Endgame.install(db);
    }
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'hero','')");
      statement.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'Hero1',1,60,1000)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      statement.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES"
              + "(1,'ROLE','CONSUME_TAB','消耗','test'),"
              + "(3,'ROLE','MATERIAL_TAB','材料','test')");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
              + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)");
      statement.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,"
              + roleSlotCap
              + ",0)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INTEGER,"
              + "MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,"
              + "UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT)");
      statement.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'PetReward_Alpha','MATERIAL_TAB',10,0,'HIGH',100.0,NULL,NULL),"
              + "(102,'PetReward_Beta','MATERIAL_TAB',10,0,'HIGH',100.0,NULL,NULL),"
              + "(103,'Filler_Mat','MATERIAL_TAB',1,0,'LOW',100.0,NULL,NULL)");
    }
  }

  private static void fillMaterialBag(Database db, int slotCount) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      for (int i = 0; i < slotCount; i++) {
        statement.execute(
            "INSERT INTO character_inventory"
                + "(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,"
                + "item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
                + "(1,"
                + (i + 1)
                + ","
                + i
                + ","
                + (8001 + i)
                + ",0,'Filler_Mat',103,'LOW',100.0,1,0,3)");
      }
    }
  }

  private static void testTwoRoundFullBagEmptyAndReclaim() throws Exception {
    Path dir = Files.createTempDirectory("p9-pet-storage-oid-fresh-");
    var solo = SoloBalance.from(new Properties());
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_730_000_000L), ZoneOffset.UTC);
    try (var db = new Database(dir.resolve("fresh.sqlite").toString(), solo)) {
      seedFullSchema(db, 2, true);
      fillMaterialBag(db, 2);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);

      String ddl =
          textScalar(
              db, "SELECT sql FROM sqlite_master WHERE type='table' AND name='p9_pet_storage'");
      check(
          ddl.toUpperCase(Locale.ROOT).contains("AUTOINCREMENT"),
          "fresh p9_pet_storage DDL uses AUTOINCREMENT");

      // Round 1: full bag -> insert Alpha -> 0xDF8A(mode=1) -> storage becomes empty
      long oid1 = insertStorageItem(db, 1L, "PetReward_Alpha", 2);
      check(oid1 == 1L, "first inserted oid is 1");
      DeleteReply r1 = sendDeletePetStorage(game, oid1, 1);
      check(r1.status == 0 && r1.mode == 1 && r1.oid == oid1, "round 1 0xDF8A succeeds");
      check(
          scalar(db, "SELECT count(*) FROM p9_pet_storage WHERE owner=1") == 0L,
          "storage empty after round 1");
      check(
          scalar(db, "SELECT count(*) FROM p4_mail_delivery WHERE owner=1") == 1L,
          "round 1 creates 1 mail delivery");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM mail_attachments"
                      + " WHERE item_id='PetReward_Alpha' AND state='HELD'")
              == 2L,
          "round 1 mail holds PetReward_Alpha x2");

      // Round 2: storage was empty -> insert Beta -> oid must strictly increase -> 0xDF8A(mode=1)
      long oid2 = insertStorageItem(db, 1L, "PetReward_Beta", 3);
      check(oid2 > oid1, "second inserted oid strictly increases after storage emptied");
      DeleteReply r2 = sendDeletePetStorage(game, oid2, 1);
      check(r2.status == 0 && r2.mode == 1 && r2.oid == oid2, "round 2 0xDF8A succeeds");
      check(
          scalar(db, "SELECT count(*) FROM p9_pet_storage WHERE owner=1") == 0L,
          "storage empty after round 2");
      check(
          scalar(db, "SELECT count(*) FROM p4_mail_delivery WHERE owner=1") == 2L,
          "round 2 creates a second independent mail delivery");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM mail_attachments"
                      + " WHERE item_id='PetReward_Beta' AND state='HELD'")
              == 3L,
          "round 2 mail holds PetReward_Beta x3 (not silently lost)");

      // Free both slots and claim both mails -> both items enter character_inventory
      long mail1 =
          scalar(
              db,
              "SELECT mail_id FROM p4_mail_delivery WHERE owner=1 AND source_key='pet_storage:1:"
                  + oid1
                  + "'");
      long mail2 =
          scalar(
              db,
              "SELECT mail_id FROM p4_mail_delivery WHERE owner=1 AND source_key='pet_storage:1:"
                  + oid2
                  + "'");
      check(mail1 != mail2, "two distinct mail IDs created");
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute("DELETE FROM character_inventory WHERE character_id=1 AND tab=3");
      }
      var mailService = new MailService(db);
      mailService.claim(1L, mail1);
      mailService.claim(1L, mail2);
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='PetReward_Alpha'")
              == 2L,
          "claiming mail 1 grants PetReward_Alpha x2");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='PetReward_Beta'")
              == 3L,
          "claiming mail 2 grants PetReward_Beta x3");
    }
  }

  private static void testLegacyMigrationAndCollisionGuard() throws Exception {
    Path dir = Files.createTempDirectory("p9-pet-storage-oid-legacy-");
    var solo = SoloBalance.from(new Properties());
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_730_000_100L), ZoneOffset.UTC);
    try (var db = new Database(dir.resolve("legacy.sqlite").toString(), solo)) {
      seedFullSchema(db, 2, false);
      fillMaterialBag(db, 2);

      // Simulate legacy DB: p9_pet_storage WITHOUT AUTOINCREMENT + historical p4_mail_delivery
      // receipts for oid=1 and oid=5, plus a pre-existing unclaimed row with colliding oid=1.
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE p9_pet_storage(oid INTEGER PRIMARY KEY,owner INTEGER,kind TEXT,n"
                + " INTEGER)");
        statement.execute(
            "INSERT INTO p9_pet_storage(oid,owner,kind,n) VALUES(1,1,'PetReward_Alpha',2)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
                + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
                + "source_key TEXT NOT NULL,"
                + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
                + "PRIMARY KEY(owner,source_key))");
        statement.execute(
            "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity)"
                + " VALUES(501,1,'legacy_501','old1','old1',1730000000,0,'PetReward_Alpha',1),"
                + "(502,1,'legacy_502','old5','old5',1730000000,0,'PetReward_Beta',1)");
        statement.execute(
            "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES"
                + "(1,'pet_storage:1:1',501),(1,'pet_storage:1:5',502)");
      }

      // Run Phase9Endgame.install -> must migrate p9_pet_storage to AUTOINCREMENT and advance seq.
      Phase9Endgame.install(db);
      String ddl =
          textScalar(
              db, "SELECT sql FROM sqlite_master WHERE type='table' AND name='p9_pet_storage'");
      check(
          ddl.toUpperCase(Locale.ROOT).contains("AUTOINCREMENT"),
          "legacy p9_pet_storage migrated to AUTOINCREMENT");
      check(
          scalar(db, "SELECT count(*) FROM p9_pet_storage WHERE oid=1 AND owner=1") == 1L,
          "migration preserves existing unclaimed oid=1 row");

      // New insert must allocate oid=6 (> max(existing=1, historical mail=5)).
      long oidNew = insertStorageItem(db, 1L, "PetReward_Beta", 4);
      check(oidNew == 6L, "post-migration insert allocates oid=6 above historical mail oid=5");

      // Claiming preserved colliding oid=1 under full bag must NOT collide with old receipt 501.
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);
      DeleteReply rColliding = sendDeletePetStorage(game, 1L, 1);
      check(rColliding.status == 0, "claiming pre-existing colliding oid=1 succeeds");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_mail_delivery"
                      + " WHERE owner=1 AND source_key='pet_storage:1:1:c1'")
              == 1L,
          "colliding oid=1 allocates collision-safe source_key pet_storage:1:1:c1");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM mail_attachments"
                      + " WHERE item_id='PetReward_Alpha' AND state='HELD'")
              == 2L,
          "colliding oid=1 delivers PetReward_Alpha x2 as new mail attachment");

      // Claiming newly inserted oid=6 uses standard key pet_storage:1:6.
      DeleteReply rNew = sendDeletePetStorage(game, oidNew, 1);
      check(rNew.status == 0, "claiming post-migration oid=6 succeeds");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_mail_delivery"
                      + " WHERE owner=1 AND source_key='pet_storage:1:6'")
              == 1L,
          "post-migration oid=6 uses pet_storage:1:6");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM mail_attachments"
                      + " WHERE item_id='PetReward_Beta' AND state='HELD'")
              == 4L,
          "post-migration oid=6 delivers PetReward_Beta x4 as new mail attachment");
    }

    // Also verify migrating an EMPTY legacy p9_pet_storage with historical mail oid=12.
    try (var db = new Database(dir.resolve("legacy-empty.sqlite").toString(), solo)) {
      seedFullSchema(db, 2, false);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE p9_pet_storage(oid INTEGER PRIMARY KEY,owner INTEGER,kind TEXT,n"
                + " INTEGER)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
                + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
                + "source_key TEXT NOT NULL,"
                + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
                + "PRIMARY KEY(owner,source_key))");
        statement.execute(
            "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity)"
                + " VALUES(601,1,'legacy_601','old12','old12',1730000000,0,'PetReward_Alpha',1)");
        statement.execute(
            "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES"
                + "(1,'pet_storage:1:12',601)");
      }
      Phase9Endgame.install(db);
      long nextOid = insertStorageItem(db, 1L, "PetReward_Alpha", 1);
      check(nextOid == 13L, "empty legacy table migration advances sqlite_sequence to 12 -> oid=13");
    }
  }

  private static void testDestroyModeAndDirectInventoryGrant() throws Exception {
    Path dir = Files.createTempDirectory("p9-pet-storage-oid-modes-");
    var solo = SoloBalance.from(new Properties());
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_730_000_200L), ZoneOffset.UTC);
    try (var db = new Database(dir.resolve("modes.sqlite").toString(), solo)) {
      seedFullSchema(db, 4, true);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);

      // 1) mode=0 destroys storage row without granting inventory or mail.
      long oidDestroy = insertStorageItem(db, 1L, "PetReward_Alpha", 2);
      DeleteReply rDestroy = sendDeletePetStorage(game, oidDestroy, 0);
      check(rDestroy.status == 0 && rDestroy.mode == 0 && rDestroy.oid == oidDestroy, "mode=0 ok");
      check(
          scalar(db, "SELECT count(*) FROM p9_pet_storage WHERE owner=1") == 0L,
          "mode=0 deletes storage row");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='PetReward_Alpha'")
              == 0L,
          "mode=0 does not grant to inventory");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM sqlite_master WHERE type='table' AND"
                      + " name='p4_mail_delivery'")
              == 0L,
          "mode=0 does not trigger mail fallback");

      // 2) mode=1 with free bag space grants directly into character_inventory without mail.
      long oidDirect = insertStorageItem(db, 1L, "PetReward_Beta", 5);
      check(oidDirect > oidDestroy, "oid strictly increases after mode=0 destroy");
      DeleteReply rDirect = sendDeletePetStorage(game, oidDirect, 1);
      check(rDirect.status == 0 && rDirect.mode == 1 && rDirect.oid == oidDirect, "mode=1 ok");
      check(
          scalar(db, "SELECT count(*) FROM p9_pet_storage WHERE owner=1") == 0L,
          "mode=1 deletes storage row");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='PetReward_Beta'")
              == 5L,
          "mode=1 with free bag grants PetReward_Beta x5 directly into character_inventory");
      check(
          scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 0L,
          "mode=1 with free bag creates 0 mails");
    }
  }

  public static void main(String[] args) throws Exception {
    testTwoRoundFullBagEmptyAndReclaim();
    testLegacyMigrationAndCollisionGuard();
    testDestroyModeAndDirectInventoryGrant();
    System.out.println(
        "Phase9PetStorageFullBagOidRegression PASS (" + assertions + " assertions)");
  }
}
