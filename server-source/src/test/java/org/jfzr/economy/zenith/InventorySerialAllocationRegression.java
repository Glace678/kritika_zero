/* 【模块职责】验证跨表低位序列分配器防撞、高位防溢出、32 位上界保护与商店拒绝异常分类。
 * 【上游入口与下游输出】构造隔离 SQLite 夹具调用 AuctionEscrow、TownShopSync、RewardInventory 与 BuyBackService。
 * 【线程模型与不变量】单进程独占临时库，验证跨表唯一性与事务回滚，不读写任何真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增托管表或序列分配入口时补充本回归的四类场景并用 javac+java 运行。
 */

package org.jfzr.economy.zenith;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.BuyBackService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class InventorySerialAllocationRegression {
  private static final String VENDOR = "TestShopVendor";
  private static final int VENDOR_SERIAL = ItemHash.of(VENDOR);
  private static final long MAX_LOW = 0xFFFFFFFFL;

  private InventorySerialAllocationRegression() {}

  public static void main(String[] args) throws Exception {
    int checks = 0;
    checks += scenarioAWholeStackEscrowCollision();
    checks += scenarioBHighWordAntiOverflow();
    checks += scenarioCUpperBoundAndNoEscrowTable();
    checks += scenarioDTownShopBusinessRejectionPacket();
    checks += scenarioECrossTableEscrowAndSalvageScan();
    checks += scenarioFSalvageOccupiedAndMerchantSaleFloor();
    checks += scenarioGHighSerialAntiDos();
    checks += scenarioHLegacySchemaWithoutSerialHi();
    checks += scenarioIPermanentVehicleOccupancyAndFloor();
    checks += scenarioJUnsignedLowMaskConsistency();
    System.out.printf("PASS InventorySerialAllocationRegression checks=%d%n", checks);
  }

  private static int scenarioAWholeStackEscrowCollision() throws Exception {
    int checks = 0;
    try (var fx = new ShopFixture(true)) {
      checks += listWholeStackToEscrow(fx, 5000L);
      checks += verifyShopAndRewardAfterEscrow(fx);
      checks += verifyRepurchaseAfterEscrow(fx);
      checks += withdrawEscrowAndVerify(fx, 5000L);
    }
    return checks;
  }

  private static int listWholeStackToEscrow(ShopFixture fx, long serial) throws Exception {
    long matRow = fx.insert(1, 3, 0, serial, 1, 5);
    try (var tx = new WriteTxn(fx.observer)) {
      AuctionEscrow.register(fx.observer, 1, matRow, 5, 100L, 1_900_000_000L);
      tx.commit();
    }
    require(fx.value("SELECT count(*) FROM character_inventory WHERE id=?", matRow) == 0,
        "whole stack listing must delete bag row");
    require(fx.value("SELECT item_uid FROM economy_auction_escrow") == serial,
        "escrow must keep original UID");
    require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, serial),
        "isUidOccupied must detect escrow UID");
    return 3;
  }

  private static int verifyShopAndRewardAfterEscrow(ShopFixture fx) throws Exception {
    var buySession = fx.session(2, "ShopBob");
    require(TownShopSync.handle(fx.game, buySession, buyPacket(VENDOR_SERIAL, 101, 1)),
        "town shop buy must succeed");
    long boughtSerial = fx.value(
        "SELECT item_serial FROM character_inventory WHERE character_id=2 AND item_id='Potion'");
    long boughtHi = fx.value(
        "SELECT item_serial_hi FROM character_inventory WHERE character_id=2 AND item_id='Potion'");
    require(boughtSerial == 5001L && boughtHi == 0L, "shop buy serial must be 5001");
    StockIdentity.verify(fx.observer, 5000L, 1);
    StockIdentity.verify(fx.observer, 5001L, 1);

    try (var tx = new WriteTxn(fx.observer)) {
      var granted = RewardInventory.give(fx.observer, 2, "Material_Accessory_01", 3);
      require(granted.size() == 1, "single stack reward");
      long rewardUid = StockIdentity.owned(fx.observer, 2, granted.getFirst().item().id());
      require(rewardUid == 5002L, "reward serial must be 5002");
      tx.commit();
    }
    StockIdentity.verify(fx.observer, 5002L, 1);
    return 5;
  }

  private static int verifyRepurchaseAfterEscrow(ShopFixture fx) throws Exception {
    int matSlot = (int) fx.value(
        "SELECT slot_index FROM character_inventory WHERE character_id=2 AND item_id='Material_Accessory_01'");
    TownShopSync.sell(fx.db, 2, VENDOR, 3, matSlot, 1);
    long partialTicket = fx.value(
        "SELECT id FROM track2_merchant_sale WHERE owner=2 AND vendor=? AND was_full=0", VENDOR);
    var restoredPartial = new BuyBackService(fx.db).restore(2, VENDOR, partialTicket);
    long partialSerial = fx.value(
        "SELECT item_serial FROM character_inventory WHERE id=?", restoredPartial.instance());
    require(partialSerial == 5003L, "partial repurchase serial must be 5003");
    StockIdentity.verify(fx.observer, 5003L, 1);

    fx.exec("""
        INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,
          original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,durability,
          enhance_level,amount,option_choice,expire_time,created_at,misses)
        VALUES(2,?,100,99999,1,3,5,'Material_Accessory_01',1,5000,0,'MIDDLE',80.25,0,1,NULL,NULL,0,0)
        """, VENDOR);
    long fullTicket = fx.value(
        "SELECT id FROM track2_merchant_sale WHERE owner=2 AND was_full=1 AND serial_lo=5000");
    var restoredFull = new BuyBackService(fx.db).restore(2, VENDOR, fullTicket);
    long fullSerial = fx.value(
        "SELECT item_serial FROM character_inventory WHERE id=?", restoredFull.instance());
    require(fullSerial == 5004L, "full repurchase colliding with escrow must allocate 5004");
    StockIdentity.verify(fx.observer, 5004L, 1);
    return 4;
  }

  private static int withdrawEscrowAndVerify(ShopFixture fx, long serial) throws Exception {
    long orderId = fx.value("SELECT oid FROM economy_auction_escrow WHERE item_uid=?", serial);
    try (var tx = new WriteTxn(fx.observer)) {
      AuctionEscrow.settle(fx.observer, 1, orderId, 5, 1_800_000_000L, true);
      tx.commit();
    }
    StockIdentity.assertStack(fx.observer, 1, serial, "Material_Accessory_01", 5);
    require(fx.value("SELECT count(*) FROM economy_auction_escrow") == 0, "escrow cleared");
    return 2;
  }

  private static int scenarioBHighWordAntiOverflow() throws Exception {
    int checks = 0;
    try (var fx = new ShopFixture(false)) {
      fx.insert(1, 0, 0, (1L << 32) | MAX_LOW, 3, 1);
      fx.insert(2, 3, 0, 10L, 1, 4);
      try (var tx = new WriteTxn(fx.observer)) {
        var added = RewardInventory.give(fx.observer, 2, "Potion", 1);
        long serial = fx.value(
            "SELECT item_serial FROM character_inventory WHERE id=?", added.getFirst().item().id());
        long hi = fx.value(
            "SELECT item_serial_hi FROM character_inventory WHERE id=?", added.getFirst().item().id());
        require(serial == 11L && hi == 0L, "RewardInventory must allocate 11, not overflow to 0");
        tx.commit();
      }
      checks += 1;

      TownShopSync.sell(fx.db, 2, VENDOR, 3, 0, 1);
      long ticket = fx.value("SELECT id FROM track2_merchant_sale WHERE owner=2");
      var restored = new BuyBackService(fx.db).restore(2, VENDOR, ticket);
      long buybackSerial = fx.value(
          "SELECT item_serial FROM character_inventory WHERE id=?", restored.instance());
      long buybackHi = fx.value(
          "SELECT item_serial_hi FROM character_inventory WHERE id=?", restored.instance());
      require(buybackSerial == 12L && buybackHi == 0L, "BuyBackService must allocate 12");
      checks += 1;
    }
    return checks;
  }

  private static int scenarioCUpperBoundAndNoEscrowTable() throws Exception {
    int checks = 0;
    // C1: character_inventory at low 32-bit max 0xFFFFFFFFL -> BusinessRejectionException + rollback.
    try (var fx = new ShopFixture(false)) {
      fx.insert(1, 3, 0, MAX_LOW, 1, 1);
      long beforeRows = fx.value("SELECT count(*) FROM character_inventory");
      try (var tx = new WriteTxn(fx.observer)) {
        try {
          RewardInventory.give(fx.observer, 2, "Potion", 1);
          throw new AssertionError("expected BusinessRejectionException at 0xFFFFFFFFL");
        } catch (IllegalArgumentException | BusinessRejectionException expected) {
          require("Inventory serial limit".equals(expected.getMessage()),
              "unexpected message: " + expected.getMessage());
          tx.rollback();
        }
      }
      require(fx.value("SELECT count(*) FROM character_inventory") == beforeRows,
          "rollback must preserve inventory count");
      checks += 2;
    }

    // C2: economy_auction_escrow at low 32-bit max 0xFFFFFFFFL -> BusinessRejectionException.
    try (var fx = new ShopFixture(false)) {
      long matRow = fx.insert(1, 3, 0, MAX_LOW, 1, 2);
      try (var tx = new WriteTxn(fx.observer)) {
        AuctionEscrow.register(fx.observer, 1, matRow, 2, 100L, 1_900_000_000L);
        tx.commit();
      }
      try (var tx = new WriteTxn(fx.observer)) {
        try {
          InventorySerialAllocator.nextLowSerial(fx.observer);
          throw new AssertionError("expected BusinessRejectionException from escrow max");
        } catch (IllegalArgumentException | BusinessRejectionException expected) {
          require("Inventory serial limit".equals(expected.getMessage()), "escrow limit message");
          tx.rollback();
        }
      }
      checks += 1;
    }

    // C3: No economy_auction_escrow table -> graceful fallback without "no such table".
    try (var fx = new ShopFixture(false)) {
      require(!StockIdentity.table(fx.observer, "economy_auction_escrow"),
          "fixture must start without escrow table");
      try (var tx = new WriteTxn(fx.observer)) {
        var granted = RewardInventory.give(fx.observer, 2, "Potion", 1);
        long serial = fx.value(
            "SELECT item_serial FROM character_inventory WHERE id=?", granted.getFirst().item().id());
        require(serial == 1L, "first serial without escrow table must be 1");
        require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 1L), "uid 1 occupied");
        require(!InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 2L), "uid 2 free");
        tx.commit();
      }
      checks += 4;
    }
    return checks;
  }

  private static int scenarioDTownShopBusinessRejectionPacket() throws Exception {
    int checks = 0;
    try (var fx = new ShopFixture(true)) {
      fx.insert(1, 3, 0, MAX_LOW, 1, 1);
      long goldBefore = fx.value("SELECT gold FROM game_character WHERE id=2");
      long invBefore = fx.value("SELECT count(*) FROM character_inventory");
      var session = fx.session(2, "ShopBob");
      boolean handled = TownShopSync.handle(fx.game, session, buyPacket(VENDOR_SERIAL, 101, 1));
      require(handled, "TownShopSync.handle must return true on BusinessRejectionException");
      require(fx.value("SELECT gold FROM game_character WHERE id=2") == goldBefore,
          "gold must be rolled back");
      require(fx.value("SELECT count(*) FROM character_inventory") == invBefore,
          "inventory must be rolled back");
      int opcode = readOutboundOpcode((EmbeddedChannel) session.channel());
      require(opcode == 3695, "expected business notice packet 3695, got " + opcode);
      checks += 4;
    }
    return checks;
  }

  private static int scenarioECrossTableEscrowAndSalvageScan() throws Exception {
    int checks = 0;
    try (var fx = new ShopFixture(false)) {
      createCrossTableEscrowAndSalvageTables(fx);
      checks += verifyPerTableLiveNextFloor(fx);
      checks += assertCrossTableUidOccupancy(fx);
    }
    checks += verifyMinimalDbWithoutOptionalTables();
    return checks;
  }

  private static int scenarioFSalvageOccupiedAndMerchantSaleFloor() throws Exception {
    int checks = 0;
    try (var fx = new ShopFixture(false)) {
      require(!StockIdentity.table(fx.observer, "economy_auction_escrow"),
          "fixture must start without escrow table");
      fx.exec("""
          CREATE TABLE p14_salvage_recovery(
            ticket INTEGER PRIMARY KEY AUTOINCREMENT,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0
          )
          """);
      fx.exec("INSERT INTO p14_salvage_recovery(item_serial,item_serial_hi) VALUES(7777,0),(8888,1)");
      require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7777L),
          "isUidOccupied must detect low-word UID in p14_salvage_recovery");
      require(InventorySerialAllocator.isUidOccupied(fx.observer, 1L, 8888L),
          "isUidOccupied must detect high-word UID in p14_salvage_recovery");
      require(!InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 8888L),
          "isUidOccupied must distinguish serial_hi in p14_salvage_recovery");
      require(!InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7778L),
          "isUidOccupied must return false for free UID");
      checks += 4;

      fx.exec("""
          INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,
            original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,durability,
            enhance_level,amount,option_choice,expire_time,created_at,misses)
          VALUES
            (2,?,100,90001,1,3,0,'Material_Accessory_01',1,9000,0,'MIDDLE',80.25,0,1,NULL,NULL,0,0),
            (2,?,100,90002,0,3,1,'Material_Accessory_01',1,9500,0,'MIDDLE',80.25,0,1,NULL,NULL,0,0),
            (2,?,100,90003,1,3,2,'Material_Accessory_01',1,9900,1,'MIDDLE',80.25,0,1,NULL,NULL,0,0)
          """, VENDOR, VENDOR, VENDOR);
      try (var tx = new WriteTxn(fx.observer)) {
        long allocated = InventorySerialAllocator.nextLowSerial(fx.observer);
        require(allocated == 9001L,
            "computeLiveNext must return serial_lo + 1 (9001) from track2_merchant_sale, got " + allocated);
        tx.commit();
      }
      checks += 1;
    }
    return checks;
  }

  private static int scenarioGHighSerialAntiDos() throws Exception {
    int checks = 0;
    try (var fx = new ShopFixture(false)) {
      fx.exec("""
          CREATE TABLE p14_salvage_recovery(
            ticket INTEGER PRIMARY KEY AUTOINCREMENT,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0
          )
          """);
      long pollutedSerial = 0x1_0000_0001L;
      fx.exec("""
          INSERT INTO character_inventory(character_id,tab,slot_index,slot_key,item_serial,
            item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped)
          VALUES(1,3,0,?, ?,0,'Material_Accessory_01',1,'MIDDLE',80.25,1,0),
                (1,3,1,?, 120,0,'Material_Accessory_01',1,'MIDDLE',80.25,1,0)
          """, SlotKey.of(0), pollutedSerial, SlotKey.of(1));
      fx.exec("INSERT INTO p14_salvage_recovery(item_serial,item_serial_hi) VALUES(?,0),(240,0)",
          pollutedSerial);
      long first = allocateSerial(fx);
      require(first == 241L, "存在 0x1_0000_0001L 高位污染记录时应跳过并分配 241，实际=" + first);
      long second = allocateSerial(fx);
      require(second == 242L, "后续发号应严格递增至 242，实际=" + second);
      checks += 2;
    }
    return checks;
  }

  private static int scenarioHLegacySchemaWithoutSerialHi() throws Exception {
    int checks = 0;
    Path dir = Files.createTempDirectory("serial-legacy-");
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open();
        var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, item_serial INTEGER NOT NULL)");
      stmt.execute("CREATE TABLE p14_salvage_recovery(ticket INTEGER PRIMARY KEY AUTOINCREMENT, item_serial INTEGER NOT NULL)");
      stmt.execute("INSERT INTO character_inventory(item_serial) VALUES(500),(4294967297)");
      stmt.execute("INSERT INTO p14_salvage_recovery(item_serial) VALUES(650),(4294967298)");
      try (var tx = new WriteTxn(conn)) {
        InventorySerialAllocator.ensureSchema(conn);
        long next = InventorySerialAllocator.nextLowSerial(conn);
        require(next == 651L, "旧库缺 item_serial_hi 列时应跳过超 32 位记录并分配 651，实际=" + next);
        tx.commit();
      }
      require(InventorySerialAllocator.isUidOccupied(conn, 0L, 500L),
          "旧库缺 item_serial_hi 列时应命中背包低位 UID 500");
      require(InventorySerialAllocator.isUidOccupied(conn, 0L, 650L),
          "旧库缺 item_serial_hi 列时应命中回收表低位 UID 650");
      require(!InventorySerialAllocator.isUidOccupied(conn, 0L, 651L),
          "旧库未占用低位 UID 应返回 false");
      require(!InventorySerialAllocator.isUidOccupied(conn, 1L, 500L),
          "旧库缺 item_serial_hi 列时高位 serialHi!=0 应返回 false");
      checks += 5;
    }
    return checks;
  }

  private static int scenarioIPermanentVehicleOccupancyAndFloor() throws Exception {
    int checks = 0;
    try (var fx = new ShopFixture(false)) {
      long voucherSerial = 8400L;
      long bagRow = fx.insert(1, 1, 0, voucherSerial, 2, 1);
      fx.exec("""
          CREATE TABLE p14_permanent_vehicle(
            account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
            vehicle_id TEXT NOT NULL,
            source_uid INTEGER NOT NULL UNIQUE,
            PRIMARY KEY(account_id, vehicle_id)
          )
          """);
      fx.exec("DELETE FROM character_inventory WHERE id=?", bagRow);
      fx.exec("INSERT INTO p14_permanent_vehicle(account_id,vehicle_id,source_uid) VALUES(101,'V_Mount_01',?)",
          voucherSerial);
      long highVehicleUid = (1L << 32) | MAX_LOW;
      fx.exec("INSERT INTO p14_permanent_vehicle(account_id,vehicle_id,source_uid) VALUES(102,'V_Mount_02',?)",
          highVehicleUid);

      require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, voucherSerial),
          "永久坐骑表持有 source_uid 且背包原行已删时 isUidOccupied 必须返回 true");
      require(InventorySerialAllocator.isUidOccupied(fx.observer, 1L, MAX_LOW),
          "永久坐骑表高位 source_uid 必须被 isUidOccupied 检出");
      long next = allocateSerial(fx);
      require(next == voucherSerial + 1L,
          "永久坐骑表 source_uid 不得被 nextLowSerial 复用且高位不应阻塞发号，期望 8401 实际=" + next);
      checks += 3;
    }
    return checks;
  }

  private static int scenarioJUnsignedLowMaskConsistency() throws Exception {
    int checks = 0;
    try (var fx = new ShopFixture(false)) {
      long unsignedLow = 0x80000001L;
      long signExtendedLow = (long) (int) unsignedLow;
      require(signExtendedLow < 0L, "测试前置条件：有符号扩展低位必须为负数");

      fx.insert(1, 3, 0, unsignedLow, 1, 1);
      require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, signExtendedLow),
          "背包存有无符号低位 0x80000001L 时，传入有符号扩展负值必须命中占用");

      fx.exec("""
          CREATE TABLE p14_salvage_recovery(
            ticket INTEGER PRIMARY KEY AUTOINCREMENT,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0
          )
          """);
      long salvageUnsigned = 0x80000002L;
      fx.exec("INSERT INTO p14_salvage_recovery(item_serial,item_serial_hi) VALUES(?,0)", salvageUnsigned);
      require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, (long) (int) salvageUnsigned),
          "回收表存有无符号低位 0x80000002L 时，传入有符号扩展负值必须命中占用");

      long saleUnsigned = 0x80000003L;
      fx.exec("""
          INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,
            original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,durability,
            enhance_level,amount,option_choice,expire_time,created_at,misses)
          VALUES(2,?,100,92001,1,3,0,'Material_Accessory_01',1,?,0,'MIDDLE',80.25,0,1,NULL,NULL,0,0)
          """, VENDOR, saleUnsigned);
      require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, (long) (int) saleUnsigned),
          "商店回售表存有无符号低位 0x80000003L 时，传入有符号扩展负值必须命中占用");
      checks += 4;
    }
    return checks;
  }

  private static void createCrossTableEscrowAndSalvageTables(ShopFixture fx) throws SQLException {
    fx.exec("CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY AUTOINCREMENT, item_uid INTEGER NOT NULL, state TEXT NOT NULL)");
    fx.exec("CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY AUTOINCREMENT, item_uid INTEGER NOT NULL, state TEXT NOT NULL)");
    fx.exec("CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY AUTOINCREMENT, item_uid INTEGER NOT NULL, status TEXT NOT NULL)");
    fx.exec("CREATE TABLE p14_salvage_recovery(ticket INTEGER PRIMARY KEY AUTOINCREMENT, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
  }

  private static int verifyPerTableLiveNextFloor(ShopFixture fx) throws Exception {
    fx.exec("INSERT INTO mail_attachments(item_uid,state) VALUES(7001,'HELD'),(7000,'CLAIMED'),(?, 'HELD')", (1L << 32) | MAX_LOW);
    require(allocateSerial(fx) == 7002L, "mail_attachments must advance floor to 7002 without high-word overflow");
    fx.exec("INSERT INTO trade_escrow_items(item_uid,state) VALUES(7102,'HELD'),(7100,'SETTLED')");
    require(allocateSerial(fx) == 7103L, "trade_escrow_items must advance floor to 7103");
    fx.exec("INSERT INTO auction_listings(item_uid,status) VALUES(7203,'ACTIVE'),(7200,'CANCELLED')");
    require(allocateSerial(fx) == 7204L, "auction_listings must advance floor to 7204");
    fx.exec("INSERT INTO p14_salvage_recovery(item_serial,item_serial_hi) VALUES(7304,0),(?,2)", MAX_LOW);
    require(allocateSerial(fx) == 7305L, "p14_salvage_recovery must advance floor to 7305");
    fx.exec("""
        INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,
          original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,durability,
          enhance_level,amount,option_choice,expire_time,created_at,misses)
        VALUES(2,?,100,91001,1,3,5,'Material_Accessory_01',1,7405,0,'MIDDLE',80.25,0,1,NULL,NULL,0,0),
              (2,?,100,91002,0,3,6,'Material_Accessory_01',1,7999,0,'MIDDLE',80.25,0,1,NULL,NULL,0,0)
        """, VENDOR, VENDOR);
    require(allocateSerial(fx) == 7406L, "track2_merchant_sale was_full=1 must advance floor to 7406 (ignoring was_full=0)");
    return 5;
  }

  private static long allocateSerial(ShopFixture fx) throws Exception {
    try (var tx = new WriteTxn(fx.observer)) {
      long serial = InventorySerialAllocator.nextLowSerial(fx.observer);
      tx.commit();
      return serial;
    }
  }

  private static int assertCrossTableUidOccupancy(ShopFixture fx) throws SQLException {
    require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7001L), "mail_attachments HELD UID must be occupied");
    require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7102L), "trade_escrow_items HELD UID must be occupied");
    require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7203L), "auction_listings ACTIVE UID must be occupied");
    require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7304L), "p14_salvage_recovery UID must be occupied");
    require(InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7405L), "track2_merchant_sale full UID must be occupied");
    require(InventorySerialAllocator.isUidOccupied(fx.observer, 1L, MAX_LOW), "high-word mail HELD UID must be occupied");
    require(InventorySerialAllocator.isUidOccupied(fx.observer, 2L, MAX_LOW), "high-word salvage UID must be occupied");
    require(!InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7000L), "CLAIMED mail UID must not be occupied");
    require(!InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7100L), "SETTLED trade UID must not be occupied");
    require(!InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7200L), "CANCELLED auction UID must not be occupied");
    require(!InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 7999L), "partial merchant sale UID must not be occupied");
    require(!InventorySerialAllocator.isUidOccupied(fx.observer, 0L, 8000L), "unused UID must not be occupied");
    return 12;
  }

  private static int verifyMinimalDbWithoutOptionalTables() throws Exception {
    Path dir = Files.createTempDirectory("serial-minimal-");
    try (Database db = new Database(dir.resolve("minimal.db").toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      require(!StockIdentity.table(conn, "mail_attachments")
          && !StockIdentity.table(conn, "trade_escrow_items")
          && !StockIdentity.table(conn, "auction_listings")
          && !StockIdentity.table(conn, "p14_salvage_recovery")
          && !StockIdentity.table(conn, "track2_merchant_sale"), "minimal db must lack optional tables");
      try (var tx = new WriteTxn(conn)) {
        long first = InventorySerialAllocator.nextLowSerial(conn);
        require(first == 1L, "minimal db first serial must be 1, got " + first);
        require(!InventorySerialAllocator.isUidOccupied(conn, 0L, 1L), "minimal db uid 1 must not be occupied");
        tx.commit();
      }
      return 3;
    }
  }

  private static Packet buyPacket(int npcSerial, int offerId, int qty) {
    byte[] body = new PacketWriter().u32(npcSerial).u16(offerId).u16(qty).u32(0).toByteArray();
    return new Packet(0x2878, body);
  }

  private static int readOutboundOpcode(EmbeddedChannel channel) {
    ByteBuf frame = channel.readOutbound();
    require(frame != null, "expected outbound packet frame");
    try {
      require(frame.readableBytes() >= 6, "frame shorter than header");
      return frame.getUnsignedShortLE(4);
    } finally {
      frame.release();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class ShopFixture implements AutoCloseable {
    final Path dir;
    final Database db;
    final Connection observer;
    final GameContext game;

    ShopFixture(boolean withGameContext) throws Exception {
      dir = Files.createTempDirectory("serial-alloc-");
      Path dbPath = dir.resolve("fixture.db");
      db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
      db.applySchema();
      observer = db.open();
      seed();
      if (withGameContext) {
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        System.setProperty("jfzr.db.path", dbPath.toString());
        System.setProperty("jfzr.resource.root", repoRoot.resolve("resource-minimal").toString());
        System.setProperty("jfzr.frame.mode", "framed");
        var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        game = ctor.newInstance(ServerConfig.load(), db);
      } else {
        game = null;
      }
    }

    private void seed() throws SQLException {
      seedInventoryTables();
      seedShopTables();
      seedCatalogAndActors();
    }

    private void seedInventoryTables() throws SQLException {
      exec("""
          CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER REFERENCES game_character(id),
            slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER,
            grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 80.25,
            stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,
            option_choice TEXT, expire_time TEXT, created_at INTEGER DEFAULT 0)
          """);
      exec("""
          CREATE TABLE IF NOT EXISTS character_inventory_expansion(
            character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)
          """);
      exec("""
          CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(
            ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)
          """);
      exec("INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      exec("""
          CREATE TABLE IF NOT EXISTS inventory_tab_map(
            tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,
            name_cn TEXT NOT NULL, evidence TEXT)
          """);
      exec("""
          INSERT OR REPLACE INTO inventory_tab_map VALUES
            (0,'ROLE','EQUIPMENT_TAB','装备','test'),
            (1,'ROLE','CONSUME_TAB','消耗','test'),
            (3,'ROLE','MATERIAL_TAB','材料','test')
          """);
    }

    private void seedShopTables() throws SQLException {
      exec("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
      exec("INSERT OR REPLACE INTO ClassInfo VALUES(1,'F_WARRIOR',1)");
      exec("""
          CREATE TABLE IF NOT EXISTS FixedNpcInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, Shop_row_id INTEGER, Shop_table TEXT)
          """);
      exec("INSERT OR REPLACE INTO FixedNpcInfo VALUES(1,?,10,'ShopInfo')", VENDOR);
      exec("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
      exec("INSERT OR REPLACE INTO ShopInfo VALUES(10,1)");
      exec("""
          CREATE TABLE IF NOT EXISTS SellItem(
            row_id INTEGER PRIMARY KEY, RowKind TEXT, Shop_row_id INTEGER, Id INTEGER,
            OutputItemId TEXT, Price_Gold INTEGER, OutputItemStackCount INTEGER,
            RequiredLevelRange TEXT, RequiredTierAttackPowerRange TEXT, VisibleClassType TEXT,
            RegisterTime TEXT, UnRegisterTime TEXT, RequiredGuildLevelRange TEXT,
            RequiredKirenosLevel INTEGER, SellItemRef_row_id INTEGER,
            Price_FriendPoint INTEGER, Price_GuildCoin INTEGER, Price_ImprintingCoin INTEGER,
            Price_WarPoint INTEGER, Price_MemberSiegeCoin INTEGER, Price_DestinyPoint INTEGER,
            Price_MentorPoint INTEGER, Price_MenteePoint INTEGER, Price_Mileage INTEGER)
          """);
      exec("""
          INSERT OR REPLACE INTO SellItem(row_id,RowKind,Shop_row_id,Id,OutputItemId,Price_Gold,
            OutputItemStackCount) VALUES(1,'GOODS',10,101,'Potion',200,1)
          """);
    }

    private void seedCatalogAndActors() throws SQLException {
      exec("""
          CREATE TABLE IF NOT EXISTS equipment_instance_status(
            instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL,
            value REAL NOT NULL, source TEXT NOT NULL)
          """);
      exec("""
          CREATE TABLE IF NOT EXISTS solo_enhance_blessing(
            instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,
            character_id INTEGER NOT NULL, misses INTEGER NOT NULL DEFAULT 0)
          """);
      exec("""
          CREATE TABLE IF NOT EXISTS item_detail(
            equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0.0)
          """);
      exec("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,
            BindType TEXT DEFAULT 'NONE', MarketCategory TEXT DEFAULT '050200',
            ItemLevel INTEGER DEFAULT 30, Grade TEXT DEFAULT 'MIDDLE',
            MaxStackCount INTEGER DEFAULT 9999, MaxPossessionLimit INTEGER DEFAULT 29997,
            EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT,
            src_file TEXT DEFAULT 'fixture.xml', EquipInfo_Status_key TEXT,
            EquipInfo_Status_value TEXT,
            SellPrice INTEGER DEFAULT 100, PriceCategory TEXT DEFAULT 'NORMAL',
            CanSellTotheShop TEXT DEFAULT 'true')
          """);
      exec("""
          INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,SellPrice) VALUES
            (1,'Material_Accessory_01','MATERIAL_TAB',50),
            (2,'Potion','CONSUME_TAB',50),
            (3,'Blade','EQUIPMENT_TAB',50)
          """);
      exec("""
          CREATE TABLE IF NOT EXISTS p9_trades(
            oid INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, item TEXT NOT NULL,
            qty INTEGER NOT NULL, price INTEGER NOT NULL, expires INTEGER NOT NULL)
          """);
      exec("""
          INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(101,'acc1','x'),(102,'acc2','x')
          """);
      exec("""
          INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)
          VALUES(1,101,0,'ShopAlice',1,30,100000,1000),(2,102,0,'ShopBob',1,30,100000,1000)
          """);
    }

    Session session(int characterId, String name) {
      var ch = new EmbeddedChannel();
      var s = new Session("serial-test-" + characterId, ch, Stage.GAME);
      s.account(name);
      s.characterId(characterId);
      s.playerSerial(characterId + 100);
      s.villageEntry(true);
      s.combatPlayerHp(100);
      s.questNpc(VENDOR_SERIAL, VENDOR);
      return s;
    }

    long insert(int owner, int tab, int slot, long uid, int catalog, int qty) throws SQLException {
      return value("""
          INSERT INTO character_inventory(character_id,tab,slot_index,slot_key,item_serial,
            item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped)
          SELECT ?,?,?,?,?,?,Id,row_id,Grade,EquipInfo_MaxDurability,?,0
          FROM ItemInfo WHERE row_id=? RETURNING id
          """, owner, tab, slot, SlotKey.of(slot), uid & MAX_LOW, uid >>> 32, qty, catalog);
    }

    void exec(String sql, Object... params) throws SQLException {
      UnifiedGameLedgerRepository.update(observer, sql, params);
    }

    long value(String sql, Object... params) throws SQLException {
      return UnifiedGameLedgerRepository.scalar(observer, sql, params);
    }

    @Override
    public void close() throws Exception {
      if (game != null) {
        game.close();
      }
      observer.close();
      db.close();
    }
  }
}
