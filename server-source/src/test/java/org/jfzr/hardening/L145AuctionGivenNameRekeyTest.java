// 【职责】验证 Phase9Auction 邮件 UID 碰撞重分配覆盖 economy_escrow_given_name 的占用检查与主键迁移。
// 【输入输出】使用隔离临时 SQLite 库调用 Phase9Auction 与 MailService，读写 p12_equipment_given_name 与 economy_escrow_given_name。
// 【不变量】流拍/满包撤单触发 resolveAuctionUidForMail 后，自定义名随新 UID 无损迁移且旧 UID 0 残留；仅被该表占用的候选 UID 必须跳过。
// 【验证】编译后运行 org.jfzr.hardening.L145AuctionGivenNameRekeyTest，全部断言通过即 PASS。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;

public final class L145AuctionGivenNameRekeyTest {
  private static final long BASE_SEC = 1_800_000_000L;
  private static final long SELLER_ID = 101L;
  private static final long BYSTANDER_ID = 502L;

  private L145AuctionGivenNameRekeyTest() {}

  public static void main(String[] args) throws Exception {
    scenarioExpiredUnbidCollisionRekeysGivenName();
    scenarioFullBagCancelCollisionRekeysGivenName();
    scenarioCandidateUidOccupiedOnlyByGivenNameIsSkipped();
    scenarioLegacyDbWithoutGivenNameTableSkippedSafely();
    System.out.println("PASS L145AuctionGivenNameRekeyTest");
  }

  private static void scenarioExpiredUnbidCollisionRekeysGivenName() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-given-name-expire-");
    try (Database db = openFixture(dir, "expire.db")) {
      long initialUid = 30_001L;
      seedNamedEquipment(db, SELLER_ID, 0, initialUid, "Starbreaker");

      Phase9Auction.Listing listed =
          Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 5000L, 100L, 1, BASE_SEC);
      require(listed.itemUid() == initialUid, "expected initial UID on listing");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + initialUid) == 1L,
          "expected given_name snapshotted on listItem");
      require(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE item_serial=" + initialUid) == 0L,
          "expected source given_name removed on listItem");

      try (Connection conn = db.open()) {
        seedHeldMailAttachment(conn, BYSTANDER_ID, initialUid, 900_001L);
      }

      Phase9Auction.ExpiryReport report =
          Phase9Auction.settleExpiredListings(db, BASE_SEC + 86_400L + 10L);
      require(report.expiredReturned() == 1, "expected 1 expired returned listing");

      long newUid = scalar(db, "SELECT item_uid FROM auction_listings WHERE listing_id=" + listed.listingId());
      require(newUid != initialUid, "colliding expired listing UID must be reallocated");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + initialUid) == 0L,
          "old UID must have 0 orphan rows in economy_escrow_given_name");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + newUid
          + " AND given_name='Starbreaker'") == 1L,
          "economy_escrow_given_name must rekey to new UID");

      long mailId = scalar(db, "SELECT mail_id FROM p4_mail_delivery WHERE owner=" + SELLER_ID
          + " AND source_key='auction:expire:" + listed.listingId() + "'");
      MailService mailService = new MailService(db);
      var claim = mailService.claimDetailed(SELLER_ID, mailId);
      require(claim.grants().size() == 1, "expected 1 restored item on mail claim");
      require(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=" + SELLER_ID
          + " AND item_serial=" + newUid + " AND given_name='Starbreaker'") == 1L,
          "p12_equipment_given_name must be restored under reallocated UID");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + newUid) == 0L,
          "economy_escrow_given_name must be cleared after claim");
      System.out.println("PASS scenarioExpiredUnbidCollisionRekeysGivenName");
    }
  }

  private static void scenarioFullBagCancelCollisionRekeysGivenName() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-given-name-cancel-");
    try (Database db = openFixture(dir, "cancel.db")) {
      long initialUid = 30_002L;
      seedNamedEquipment(db, SELLER_ID, 0, initialUid, "Moonblade");

      Phase9Auction.Listing listed =
          Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 5000L, 100L, 1, BASE_SEC);
      fillSellerEquipmentBag(db, SELLER_ID, 900_000_000L);
      try (Connection conn = db.open()) {
        seedHeldMailAttachment(conn, BYSTANDER_ID, initialUid, 900_002L);
      }

      Phase9Auction.Listing cancelled =
          Phase9Auction.cancelListing(db, SELLER_ID, listed.listingId(), BASE_SEC + 100L);
      require("CANCELLED".equals(cancelled.status()), "expected CANCELLED status");

      long newUid = cancelled.itemUid();
      require(newUid != initialUid, "colliding full-bag cancel UID must be reallocated");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + initialUid) == 0L,
          "old UID must have 0 orphan rows after full-bag cancel");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + newUid
          + " AND given_name='Moonblade'") == 1L,
          "economy_escrow_given_name must rekey to new UID on full-bag cancel");

      clearFirstSlot(db, SELLER_ID);
      long mailId = scalar(db, "SELECT mail_id FROM p4_mail_delivery WHERE owner=" + SELLER_ID
          + " AND source_key='auction:cancel:" + listed.listingId() + "'");
      MailService mailService = new MailService(db);
      var claim = mailService.claimDetailed(SELLER_ID, mailId);
      require(claim.grants().size() == 1, "expected 1 restored item on cancel mail claim");
      require(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=" + SELLER_ID
          + " AND item_serial=" + newUid + " AND given_name='Moonblade'") == 1L,
          "p12_equipment_given_name must be restored after full-bag cancel claim");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + newUid) == 0L,
          "economy_escrow_given_name must be cleared after cancel claim");
      System.out.println("PASS scenarioFullBagCancelCollisionRekeysGivenName");
    }
  }

  private static void scenarioCandidateUidOccupiedOnlyByGivenNameIsSkipped() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-given-name-occupied-");
    try (Database db = openFixture(dir, "occupied.db")) {
      long initialUid = 30_003L;
      long occupiedCandidateUid = 0x6000000000001000L;
      seedNamedEquipment(db, SELLER_ID, 0, initialUid, "Sunpiercer");

      Phase9Auction.Listing listed =
          Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 5000L, 100L, 1, BASE_SEC);
      try (Connection conn = db.open()) {
        seedHeldMailAttachment(conn, BYSTANDER_ID, initialUid, 900_003L);
        seedUidSequence(conn, occupiedCandidateUid);
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO economy_escrow_given_name(item_uid,given_name,updated_at) VALUES(?,?,?)")) {
          ps.setLong(1, occupiedCandidateUid);
          ps.setString(2, "PreExistingEscrowName");
          ps.setLong(3, BASE_SEC);
          ps.executeUpdate();
        }
      }

      Phase9Auction.ExpiryReport report =
          Phase9Auction.settleExpiredListings(db, BASE_SEC + 86_400L + 10L);
      require(report.expiredReturned() == 1, "expected 1 expired returned listing");

      long newUid = scalar(db, "SELECT item_uid FROM auction_listings WHERE listing_id=" + listed.listingId());
      require(newUid == occupiedCandidateUid + 1L,
          "expected candidate UID occupied solely by economy_escrow_given_name to be skipped; got " + newUid);
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid="
          + occupiedCandidateUid + " AND given_name='PreExistingEscrowName'") == 1L,
          "pre-existing economy_escrow_given_name row must remain untouched");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + newUid
          + " AND given_name='Sunpiercer'") == 1L,
          "rekeyed given_name must land on next free UID");
      require(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + initialUid) == 0L,
          "old UID must have 0 rows left");
      System.out.println("PASS scenarioCandidateUidOccupiedOnlyByGivenNameIsSkipped");
    }
  }

  private static void scenarioLegacyDbWithoutGivenNameTableSkippedSafely() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-given-name-legacy-");
    try (Database db = openFixture(dir, "legacy.db")) {
      long initialUid = 30_004L;
      try (Connection conn = db.open()) {
        insertInventoryItem(conn, SELLER_ID, 0, initialUid, "Equip_Blade_01", 10L);
      }
      Phase9Auction.Listing listed =
          Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 5000L, 100L, 1, BASE_SEC);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TABLE IF EXISTS economy_escrow_given_name");
        seedHeldMailAttachment(conn, BYSTANDER_ID, initialUid, 900_004L);
      }

      Phase9Auction.ExpiryReport report =
          Phase9Auction.settleExpiredListings(db, BASE_SEC + 86_400L + 10L);
      require(report.expiredReturned() == 1, "legacy DB without economy_escrow_given_name must succeed");
      long newUid = scalar(db, "SELECT item_uid FROM auction_listings WHERE listing_id=" + listed.listingId());
      require(newUid != initialUid, "legacy DB colliding UID must still be reallocated");
      System.out.println("PASS scenarioLegacyDbWithoutGivenNameTableSkippedSafely");
    }
  }

  private static void seedNamedEquipment(
      Database db, long ownerId, int slot, long uid, String givenName) throws SQLException {
    try (Connection conn = db.open()) {
      insertInventoryItem(conn, ownerId, slot, uid, "Equip_Blade_01", 10L);
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
              + "VALUES(?,?,?,?)")) {
        ps.setLong(1, ownerId);
        ps.setLong(2, uid);
        ps.setString(3, givenName);
        ps.setLong(4, BASE_SEC);
        ps.executeUpdate();
      }
    }
  }

  private static void seedUidSequence(Connection conn, long nextUid) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS economy_uid_seq ("
          + "id INTEGER PRIMARY KEY CHECK(id=1), next_uid INTEGER NOT NULL)");
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO economy_uid_seq(id,next_uid) VALUES(1,?) "
            + "ON CONFLICT(id) DO UPDATE SET next_uid=excluded.next_uid")) {
      ps.setLong(1, nextUid);
      ps.executeUpdate();
    }
  }

  private static void fillSellerEquipmentBag(Database db, long sellerId, long baseSerial)
      throws SQLException {
    try (Connection conn = db.open()) {
      Set<Integer> used = new HashSet<>();
      try (PreparedStatement q = conn.prepareStatement(
          "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=0 AND equipped=0")) {
        q.setLong(1, sellerId);
        try (ResultSet rs = q.executeQuery()) {
          while (rs.next()) {
            used.add(rs.getInt(1));
          }
        }
      }
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        if (!used.contains(slot)) {
          insertInventoryItem(conn, sellerId, slot, baseSerial + slot, "Equip_Blade_01", 10L);
        }
      }
    }
  }

  private static void clearFirstSlot(Database db, long ownerId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement del = conn.prepareStatement(
            "DELETE FROM character_inventory WHERE id IN ("
                + "SELECT id FROM character_inventory WHERE character_id=? AND tab=0 AND equipped=0 LIMIT 1)")) {
      del.setLong(1, ownerId);
      del.executeUpdate();
    }
  }

  private static Database openFixture(Path dir, String fileName) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    Database db = new Database(dir.resolve(fileName).toString(), SoloBalance.from(props));
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
          + "dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, "
          + "scope TEXT DEFAULT 'SHARED')");
      st.execute("INSERT INTO inventory_tab_map(tab_value,code) VALUES "
          + "(0,'EQUIPMENT_TAB'),(3,'MATERIAL_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
          + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
          + "Grade TEXT DEFAULT 'LOW', MaxStackCount INTEGER DEFAULT 99, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
          + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, "
          + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, "
          + "quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, "
          + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, "
          + "UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, "
          + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("CREATE TABLE p12_equipment_given_name ("
          + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
          + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, item_serial))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES "
          + "(" + SELLER_ID + ",'Seller',50000,0,60),(" + BYSTANDER_ID + ",'Bystander',10000,0,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES "
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010100',60,'RARE',1)");
      MailService.ensureSchema(conn);
    }
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    return db;
  }

  private static long insertInventoryItem(
      Connection conn, long ownerId, int slot, long uid, String itemId, long itemRowId)
      throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
        + "enhance_level) VALUES(?,?,?,?,?,?,?,'RARE',100.0,1,0,0,7) RETURNING id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, InventoryDao.SLOT_KEY_BASE + slot);
      stmt.setInt(3, slot);
      stmt.setLong(4, uid & 0xFFFFFFFFL);
      stmt.setLong(5, (uid >>> 32) & 0xFFFFFFFFL);
      stmt.setString(6, itemId);
      stmt.setLong(7, itemRowId);
      try (ResultSet rs = stmt.executeQuery()) {
        require(rs.next(), "failed to insert inventory item");
        return rs.getLong(1);
      }
    }
  }

  private static void seedHeldMailAttachment(
      Connection conn, long ownerId, long uid, long milestone) throws SQLException {
    long mailId;
    try (PreparedStatement mail = conn.prepareStatement(
        "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity) "
            + "VALUES(?,?,'PreExisting','PreExisting',?,0,'Equip_Blade_01',1) RETURNING id")) {
      mail.setLong(1, ownerId);
      mail.setLong(2, milestone);
      mail.setLong(3, BASE_SEC);
      try (ResultSet rs = mail.executeQuery()) {
        require(rs.next(), "failed to insert mail");
        mailId = rs.getLong(1);
      }
    }
    try (PreparedStatement att = conn.prepareStatement(
        "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,"
            + "durability,stack_count,enhance_level,tab,origin_slot,state) "
            + "VALUES(?,?,?,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'HELD')")) {
      att.setLong(1, mailId);
      att.setLong(2, uid);
      att.setLong(3, uid);
      att.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      require(rs.next(), "scalar query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
