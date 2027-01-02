// 【模块职责】回归验证 RepairAndOptionService 与 EquipmentIdentificationValues 单事务托管隔离守卫。
// 【上游入口与下游输出】覆盖 4 张托管表（p12_trade_escrow/trade_sessions/trade_escrow_items/character_item_enchants）× 修理/损耗/鉴定/重鉴定/暂存确认全路径。
// 【线程模型与不变量】所有用例使用独立临时 SQLite 与临时 XML，验证命中即抛 IllegalArgumentException 且事务零变更回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整托管守卫或写事务入口后通过 javac/java 全量运行本回归。
package org.jfzr.economy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RepairAndOptionEscrowGuardRegression {
  private static final long CHAR_A = 1L;
  private static final long CHAR_B = 2L;
  private static final long WORN_WEP_A = 101L;
  private static final long UNID_WEP_A = 102L;
  private static final long IDED_WEP_A = 103L;
  private static final long PENDING_WEP_A = 104L;
  private static final long CAT_A = 201L;
  private static final long LOCK_A = 202L;
  private static final long PROT_A = 203L;
  private static final long WORN_WEP_B = 301L;

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("repair-option-escrow-reg-");
    Path res = seedResources(tmp.resolve("res"));
    testP12TradeEscrow(tmp.resolve("p12-escrow.db"), res);
    testTradeSessions(tmp.resolve("trade-sessions.db"), res);
    testTradeEscrowItems(tmp.resolve("trade-escrow-items.db"), res);
    testMarketProductEnchants(tmp.resolve("market-enchants.db"), res);
    testMinimalSchemaWithoutEscrowTables(tmp.resolve("minimal.db"), res);
    testRouterFailureFramesUnderEscrow(tmp.resolve("router-escrow.db"), res);
    System.out.println("ALL REPAIR & OPTION ESCROW GUARD REGRESSION CHECKS PASSED!");
  }

  private static void testP12TradeEscrow(Path dbPath, Path res) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createBaseSchema(db);
      createEscrowTables(db);
      seedBaseRows(db);
      var svc = new RepairAndOptionService(db, res);
      stagePendingBaseline(svc, db);

      for (String state : List.of("OPEN", "LOCKED", "ESCROW")) {
        exec(db, "DELETE FROM p12_trade_escrow");
        exec(db, "INSERT INTO p12_trade_escrow VALUES('p12-1',1,2,0,0,0,0,'','','" + state + "',1000)");
        assertAllPathsBlockedAndRolledBack(db, svc, "p12_trade_escrow(" + state + ", initiator)");
        // 参与方同样被拦截
        long goldB = queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_B);
        expectReject(() -> svc.repairAll(CHAR_B), "p12_trade_escrow(" + state + ", partner) repairAll");
        req(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_B) == goldB,
            "partner gold unchanged");
      }

      // 终态放行
      exec(db, "UPDATE p12_trade_escrow SET state='COMMITTED' WHERE trade_id='p12-1'");
      assertNormalOperationsSucceed(db, svc, "p12_trade_escrow(COMMITTED)");
    }
    System.out.println("PASS [1/6]: p12_trade_escrow(OPEN/LOCKED/ESCROW) 拦截发起方与参与方，终态放行");
  }

  private static void testTradeSessions(Path dbPath, Path res) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createBaseSchema(db);
      createEscrowTables(db);
      seedBaseRows(db);
      var svc = new RepairAndOptionService(db, res);
      stagePendingBaseline(svc, db);

      for (String status : List.of("OPEN", "FIRST_CONFIRMED")) {
        exec(db, "DELETE FROM trade_sessions");
        exec(db, "INSERT INTO trade_sessions VALUES('ts-1',1,2,'Partner','" + status + "',0,1,100,100,100)");
        assertAllPathsBlockedAndRolledBack(db, svc, "trade_sessions(" + status + ", initiator)");
        expectReject(() -> svc.repairAll(CHAR_B), "trade_sessions(" + status + ", partner) repairAll");
      }

      // 非活跃/终态放行（PENDING/ROLLED_BACK/COMMITTED）
      exec(db, "UPDATE trade_sessions SET status='PENDING' WHERE trade_id='ts-1'");
      svc.wear(CHAR_A, WORN_WEP_A, RepairAndOptionService.Wear.WEAPON_HIT);
      exec(db, "UPDATE trade_sessions SET status='ROLLED_BACK' WHERE trade_id='ts-1'");
      assertNormalOperationsSucceed(db, svc, "trade_sessions(ROLLED_BACK)");
    }
    System.out.println("PASS [2/6]: trade_sessions(OPEN/FIRST_CONFIRMED) 拦截全路径，终态放行");
  }

  private static void testTradeEscrowItems(Path dbPath, Path res) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createBaseSchema(db);
      createEscrowTables(db);
      seedBaseRows(db);
      var svc = new RepairAndOptionService(db, res);
      stagePendingBaseline(svc, db);

      // 角色级 HELD 道具拦截全路径
      exec(db, "INSERT INTO trade_sessions VALUES('ts-held',1,2,'Partner','ROLLED_BACK',0,1,100,100,100)");
      exec(db, "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
          + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state) VALUES"
          + "('ts-held',1,99999,99999,'Wep_Rare_60',1,'RARE',100.0,1,0,'',0,9,'HELD')");
      assertAllPathsBlockedAndRolledBack(db, svc, "trade_escrow_items(owner HELD)");

      // 目标实例 canonicalUid 命中 HELD（即使 owner_id 为其他角色）
      exec(db, "DELETE FROM trade_escrow_items");
      long canonicalIded = TradeModels.canonicalUid(IDED_WEP_A, 1003L, 1L);
      exec(db, "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
          + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state) VALUES"
          + "('ts-held',99," + canonicalIded + "," + canonicalIded + ",'Wep_Rare_60',1,'RARE',100.0,1,0,'',0,2,'HELD')");
      Snapshot snap = Snapshot.capture(db);
      expectReject(() -> svc.reidentifyBag(CHAR_A, 0, 2, "Cat_Good", 71L),
          "canonicalUid HELD blocks reidentifyBag");
      expectReject(() -> svc.repairAll(CHAR_A), "canonicalUid HELD blocks repairAll");
      expectReject(() -> svc.repair(CHAR_A, IDED_WEP_A), "canonicalUid HELD blocks repairOne");
      snap.assertUnchanged(db, "canonicalUid HELD rollback");

      // RETURNED 终态放行
      exec(db, "UPDATE trade_escrow_items SET state='RETURNED'");
      assertNormalOperationsSucceed(db, svc, "trade_escrow_items(RETURNED)");
    }
    System.out.println("PASS [3/6]: trade_escrow_items(HELD 角色级与 canonicalUid 实例级) 拦截，终态放行");
  }

  private static void testMarketProductEnchants(Path dbPath, Path res) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createBaseSchema(db);
      createEscrowTables(db);
      seedBaseRows(db);
      var svc = new RepairAndOptionService(db, res);
      stagePendingBaseline(svc, db);

      // 1) 目标装备上架拍卖行（market_product_id != 0）
      insertMarketEnchant(db, CHAR_A, WORN_WEP_A, 8001L);
      insertMarketEnchant(db, CHAR_A, UNID_WEP_A, 8002L);
      insertMarketEnchant(db, CHAR_A, IDED_WEP_A, 8003L);
      insertMarketEnchant(db, CHAR_A, PENDING_WEP_A, 8004L);

      Snapshot snap = Snapshot.capture(db);
      expectReject(() -> svc.wear(CHAR_A, WORN_WEP_A, RepairAndOptionService.Wear.WEAPON_HIT),
          "market_product_id blocks wear");
      expectReject(() -> svc.repair(CHAR_A, WORN_WEP_A), "market_product_id blocks repairOne");
      expectReject(() -> svc.repairAll(CHAR_A), "market_product_id blocks repairAll");
      expectReject(() -> svc.identifyBag(CHAR_A, 0, 1, 81L), "market_product_id blocks identifyBag");
      expectReject(() -> svc.reidentifyBag(CHAR_A, 0, 2, "Cat_Good", 82L),
          "market_product_id blocks reidentifyBag");
      expectReject(
          () -> svc.reidentifyWithModifiers(
              CHAR_A, 0, 2, "Cat_Good",
              new RepairAndOptionService.ReidentifyModifiers("Prot_1", "", Map.of(0, "Lock_1")), 83L),
          "market_product_id blocks stageReidentifyTx");
      expectReject(() -> svc.confirmPendingReidentify(CHAR_A, PENDING_WEP_A, true),
          "market_product_id blocks confirmPendingReidentify(true)");
      expectReject(() -> svc.confirmPendingReidentify(CHAR_A, PENDING_WEP_A, false),
          "market_product_id blocks confirmPendingReidentify(false)");
      snap.assertUnchanged(db, "market_product_id on equipment rollback");

      // 2) 仅消耗品（保护券）存在 market_product_id != 0 时，stageReidentifyTx 必须整笔回滚（催化剂也不扣）
      exec(db, "UPDATE character_item_enchants SET market_product_id=0");
      insertMarketEnchant(db, CHAR_A, PROT_A, 8005L);
      Snapshot consSnap = Snapshot.capture(db);
      expectReject(
          () -> svc.reidentifyWithModifiers(
              CHAR_A, 0, 2, "Cat_Good",
              new RepairAndOptionService.ReidentifyModifiers("Prot_1", "", Map.of()), 84L),
          "market_product_id on protector must roll back catalyst + protector");
      consSnap.assertUnchanged(db, "market_product_id on protector atomic rollback");

      // 3) 无关装备上架（CHAR_B）不影响 CHAR_A，且撤下上架（market_product_id=0）后放行
      exec(db, "UPDATE character_item_enchants SET market_product_id=0");
      insertMarketEnchant(db, CHAR_B, WORN_WEP_B, 8006L);
      assertNormalOperationsSucceed(db, svc, "market_product_id=0");
    }
    System.out.println("PASS [4/6]: character_item_enchants(market_product_id!=0) 拦截装备与消耗品并整笔回滚");
  }

  private static void testMinimalSchemaWithoutEscrowTables(Path dbPath, Path res) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createBaseSchema(db);
      seedBaseRows(db);
      var svc = new RepairAndOptionService(db, res);
      stagePendingBaseline(svc, db);
      assertNormalOperationsSucceed(db, svc, "minimal schema without escrow tables");
    }
    System.out.println("PASS [5/6]: 缺失全部托管表的精简单测库安全降级并通过全流程");
  }

  private static void testRouterFailureFramesUnderEscrow(Path dbPath, Path res) throws Exception {
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", res.toString());
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      seedRouterDb(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
        var channel = new EmbeddedChannel();
        try {
          var session = new Session("escrow-router", channel, Stage.GAME);
          session.account("tester");
          session.accountId(10L);
          session.selectCharacter(ctx.characters().findById(101));
          session.playerSerial(101);
          session.villageEntry(true);
          session.combatPlayerHp(1000);

          // 活跃 p12_trade_escrow 期间 0xD1E1(修理) 与 0xDAFF(重鉴定) 均返回标准失败帧且零变化
          exec(db, "INSERT INTO p12_trade_escrow VALUES('r-tr-1',101,102,0,0,0,0,'','','LOCKED',1000)");
          var repairFail = dispatchAndDrain(ctx, session, channel, buildRepairAllPacket());
          req(findU32Result(repairFail, 0x176E) == 1, "0xD1E1 under LOCKED escrow must return Result=1");
          req(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 10000L
              && queryDouble(db, "SELECT durability FROM character_inventory WHERE id=6001") == 50.0,
              "0xD1E1 under LOCKED escrow must not mutate gold or durability");

          var reidFail = dispatchAndDrain(ctx, session, channel, buildReidentifyPacket("Cat_Good", 0, 0));
          req(findU32Result(reidFail, 0x3234) == 1, "0xDAFF under LOCKED escrow must return Result=1");
          req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6101") == 2L
              && queryStats(db, 6001L).equals("NormalOpt=12.0;"),
              "0xDAFF under LOCKED escrow must not consume catalyst or mutate stats");

          // 终态 COMMITTED 后 0xD1E1 与 0xDAFF 均正常放行
          exec(db, "UPDATE p12_trade_escrow SET state='COMMITTED' WHERE trade_id='r-tr-1'");
          var repairOk = dispatchAndDrain(ctx, session, channel, buildRepairAllPacket());
          req(findU32Result(repairOk, 0x176E) == 0
              && queryDouble(db, "SELECT durability FROM character_inventory WHERE id=6001") == 100.0,
              "0xD1E1 after COMMITTED must succeed");
          var reidOk = dispatchAndDrain(ctx, session, channel, buildReidentifyPacket("Cat_Good", 0, 0));
          req(findU32Result(reidOk, 0x3234) == 0
              && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=6101") == 1L
              && queryStats(db, 6001L).contains("GoodOpt=50.0"),
              "0xDAFF after COMMITTED must succeed");
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
    }
    System.out.println("PASS [6/6]: EconomyPacketRouter 0xD1E1/0xDAFF 托管期返回标准失败帧且零变更，终态放行");
  }

  private static void seedRouterDb(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'tester','')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(101,10,0,'Hero',1,65,10000)");
      if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT DEFAULT '', ItemLevel TEXT, "
          + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
          + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
          + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
          + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
          + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
          + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, instance_id INTEGER, slot TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_trade_escrow("
          + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,"
          + " gold_a INTEGER NOT NULL, gold_b INTEGER NOT NULL, dia_a INTEGER NOT NULL DEFAULT 0,"
          + " dia_b INTEGER NOT NULL DEFAULT 0, items_a TEXT NOT NULL DEFAULT '',"
          + " items_b TEXT NOT NULL DEFAULT '', state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      st.execute("INSERT INTO ItemInfo VALUES"
          + "(501,'Weapon_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
          + "(502,'Cat_Good','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','')");
      st.execute("INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_serial_hi,item_row_id,"
          + "item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES"
          + "(6001,101,0,96001,1,501,'Weapon_60',0,0,1,0,0,'RARE',50.0,'p3:SDB-identify',NULL),"
          + "(6101,101,0,96101,1,502,'Cat_Good',1,0,2,0,0,'RARE',0,'','2099-01-01 00:00:00')");
      st.execute("INSERT INTO equipment_instance_status VALUES(6001,'STATUS','NormalOpt',12.0,'p3:SDB-identify')");
    }
  }

  private static Packet buildRepairAllPacket() {
    return wrapNativePacket(0xD1E1, new byte[] {0});
  }

  private static Packet buildReidentifyPacket(String catalystId, int tab, int slot) {
    byte[] payload =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(catalystId))
            .bytes(RoleListBuilder.wstr(""))
            .u32(tab)
            .u16(slot)
            .bytes(RoleListBuilder.wstr(""))
            .fieldTag("ChangeOptions")
            .u16(org.jfzr.protocol.Phase8EconomyCodec.MAP_TAG)
            .u32(0)
            .toByteArray();
    return wrapNativePacket(0xDAFF, payload);
  }

  private static Packet wrapNativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8),
        stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int b) {
    int c = crc ^ ((b & 0xFF) << 8);
    for (int i = 0; i < 8; i++) {
      c = (c & 0x8000) != 0 ? ((c << 1) ^ 0x8005) & 0xFFFF : (c << 1) & 0xFFFF;
    }
    return c;
  }

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    req(EconomyPacketRouter.tryHandle(ctx, session, uplink), "EconomyPacketRouter handled 0x"
        + Integer.toHexString(uplink.opcode()));
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static int findU32Result(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static void stagePendingBaseline(RepairAndOptionService svc, Database db)
      throws Exception {
    var staged = svc.reidentifyWithModifiers(
        CHAR_A, 0, 3, "Cat_Good",
        new RepairAndOptionService.ReidentifyModifiers("Prot_1", "", Map.of()), 11L);
    req(staged.pending(), "baseline pending record must be staged");
    req(queryLong(db, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=1 AND instance_id="
        + PENDING_WEP_A) == 1, "pending row exists");
  }

  private static void assertAllPathsBlockedAndRolledBack(
      Database db, RepairAndOptionService svc, String label) throws Exception {
    Snapshot snap = Snapshot.capture(db);
    expectReject(() -> svc.wear(CHAR_A, WORN_WEP_A, RepairAndOptionService.Wear.WEAPON_HIT),
        label + " wear");
    expectReject(() -> svc.repair(CHAR_A, WORN_WEP_A), label + " repairOne");
    expectReject(() -> svc.repairAll(CHAR_A), label + " repairAll");
    expectReject(() -> svc.identify(CHAR_A, UNID_WEP_A, (Long) null, 51L), label + " identify");
    expectReject(() -> svc.identifyBag(CHAR_A, 0, 1, 52L), label + " identifyBag");
    expectReject(() -> svc.reidentifyBag(CHAR_A, 0, 2, "Cat_Good", 53L), label + " reidentifyBag");
    expectReject(
        () -> svc.reidentifyWithModifiers(
            CHAR_A, 0, 2, "Cat_Good",
            new RepairAndOptionService.ReidentifyModifiers("Prot_1", "", Map.of(0, "Lock_1")), 54L),
        label + " stageReidentifyTx");
    expectReject(() -> svc.confirmPendingReidentify(CHAR_A, PENDING_WEP_A, true),
        label + " confirmPendingReidentify(true)");
    expectReject(() -> svc.confirmPendingReidentify(CHAR_A, PENDING_WEP_A, false),
        label + " confirmPendingReidentify(false)");
    // 直接校验 EquipmentIdentificationValues 消耗品扣减入口
    try (Connection conn = db.open()) {
      var catRow = new FeatureDb.InvRow(CAT_A, 0, 1, 10L, "Cat_Good", 5, false, null);
      expectReject(
          () -> EquipmentIdentificationValues.decrementRow(conn, CHAR_A, catRow, false, 0xDAFF),
          label + " decrementRow");
      expectReject(
          () -> EquipmentIdentificationValues.consumeEligibleItem(
              conn, CHAR_A, null, null, "Prot_1", "('REIDENTIFY_PROTECT')", false, 0, "missing"),
          label + " consumeEligibleItem");
    }
    snap.assertUnchanged(db, label);
  }

  private static void assertNormalOperationsSucceed(
      Database db, RepairAndOptionService svc, String label) throws Exception {
    double afterWear = svc.wear(CHAR_A, WORN_WEP_A, RepairAndOptionService.Wear.WEAPON_HIT);
    req(afterWear < 50.0, label + ": wear decreases durability");
    var rep = svc.repairAll(CHAR_A);
    req(rep.fee() > 0 && queryDouble(db, "SELECT durability FROM character_inventory WHERE id=" + WORN_WEP_A) == 100.0,
        label + ": repairAll restores durability");
    var idRes = svc.identifyBag(CHAR_A, 0, 1, 91L);
    req(!idRes.rolls().isEmpty(), label + ": identifyBag rolls options");
    var reidRes = svc.reidentifyBag(CHAR_A, 0, 2, "Cat_Good", 92L);
    req(reidRes.rolls().containsKey("GoodOpt"), label + ": reidentifyBag rolls GoodOpt");
    var confirm = svc.confirmPendingReidentify(CHAR_A, PENDING_WEP_A, true);
    req(confirm != null && confirm.status() == RepairAndOptionService.PendingConfirmStatus.APPLIED,
        label + ": confirmPendingReidentify applies pending options");
    var restaged = svc.reidentifyWithModifiers(
        CHAR_A, 0, 3, "Cat_Good",
        new RepairAndOptionService.ReidentifyModifiers("Prot_1", "", Map.of(0, "Lock_1")), 93L);
    req(restaged.pending() && restaged.lockedIndices().equals(List.of(0)),
        label + ": lock-stone + protector stageReidentifyTx succeeds");
    var cancelled = svc.confirmPendingReidentify(CHAR_A, PENDING_WEP_A, false);
    req(cancelled != null && cancelled.status() == RepairAndOptionService.PendingConfirmStatus.CANCELLED,
        label + ": cancel pending succeeds");
  }

  private record Snapshot(
      long gold,
      double wornDurability,
      long catStack,
      long lockStack,
      long protStack,
      String unidStats,
      String idedStats,
      String pendingStats,
      long pendingCount) {
    static Snapshot capture(Database db) throws Exception {
      return new Snapshot(
          queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_A),
          queryDouble(db, "SELECT durability FROM character_inventory WHERE id=" + WORN_WEP_A),
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + CAT_A),
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + LOCK_A),
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + PROT_A),
          queryStats(db, UNID_WEP_A),
          queryStats(db, IDED_WEP_A),
          queryStats(db, PENDING_WEP_A),
          queryLong(db, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=" + CHAR_A));
    }

    void assertUnchanged(Database db, String label) throws Exception {
      Snapshot now = capture(db);
      req(this.equals(now), label + " mutated state: before=" + this + " after=" + now);
    }
  }

  private static void createBaseSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT, level INT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT, ItemLevel TEXT, "
        + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
        + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
        + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
        + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
        + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
        + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
        + "option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
    exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
    exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
  }

  private static void createEscrowTables(Database db) throws Exception {
    exec(db, "CREATE TABLE p12_trade_escrow("
        + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,"
        + " gold_a INTEGER NOT NULL, gold_b INTEGER NOT NULL, dia_a INTEGER NOT NULL DEFAULT 0,"
        + " dia_b INTEGER NOT NULL DEFAULT 0, items_a TEXT NOT NULL DEFAULT '',"
        + " items_b TEXT NOT NULL DEFAULT '', state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
    exec(db, "CREATE TABLE trade_sessions("
        + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL DEFAULT 0,"
        + " target_name TEXT NOT NULL, status TEXT NOT NULL, first_confirmer_id INTEGER NOT NULL DEFAULT 0,"
        + " version INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
        + " offer_updated_ms INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE trade_escrow_items("
        + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT, trade_id TEXT NOT NULL, owner_id INTEGER NOT NULL,"
        + " item_uid INTEGER NOT NULL, origin_uid INTEGER NOT NULL, item_id TEXT NOT NULL,"
        + " item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL,"
        + " stack_count INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
        + " option_choice TEXT, tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL, state TEXT NOT NULL)");
    exec(db, "CREATE TABLE character_item_enchants("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, inventory_id INTEGER NOT NULL,"
        + " slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL,"
        + " grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '',"
        + " increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0,"
        + " relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0,"
        + " applied_at INTEGER NOT NULL)");
  }

  private static void seedBaseRows(Database db) throws Exception {
    exec(db, "INSERT INTO game_character VALUES(1, 50000, 65),(2, 50000, 65)");
    exec(db, "INSERT INTO equipment_level_status VALUES(60,'NormalOpt',1.0),(60,'GoodOpt',1.0),(60,'GoodOpt2',1.0)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Wep_Rare_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'false',NULL,NULL,'','','','','','',''),"
        + "(10,'Cat_Good','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)'),"
        + "(11,'Lock_1','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_LOCK','TargetItemType','ALL','(0,0)','(0,0)','(0,0)'),"
        + "(12,'Prot_1','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','TargetItemType','ALL','(0,0)','(0,0)','(0,0)')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
        + "(101,1,0,-1,1001,1,'Wep_Rare_60',1,'RARE',50.0,1,1,0,'p3:SDB-identify',NULL),"
        + "(102,1,1,1,1002,1,'Wep_Rare_60',1,'RARE',80.0,1,0,0,NULL,NULL),"
        + "(103,1,2,2,1003,1,'Wep_Rare_60',1,'RARE',90.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(104,1,3,3,1004,1,'Wep_Rare_60',1,'RARE',95.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(201,1,0,0,2001,1,'Cat_Good',10,'RARE',0.0,5,0,1,NULL,'2099-01-01 00:00:00'),"
        + "(202,1,1,1,2002,1,'Lock_1',11,'RARE',0.0,5,0,1,NULL,'2099-01-01 00:00:00'),"
        + "(203,1,2,2,2003,1,'Prot_1',12,'RARE',0.0,5,0,1,NULL,'2099-01-01 00:00:00'),"
        + "(301,2,0,-1,3001,1,'Wep_Rare_60',1,'RARE',40.0,1,1,0,'p3:SDB-identify',NULL)");
    exec(db, "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',101),(2,'MAIN_WEAPON',301)");
    exec(db, "INSERT INTO equipment_instance_status VALUES"
        + "(103,'STATUS','NormalOpt',12.0,'p3:SDB-identify'),"
        + "(104,'STATUS','NormalOpt',12.0,'p3:SDB-identify')");
  }

  private static void insertMarketEnchant(
      Database db, long charId, long inventoryId, long marketProductId) throws Exception {
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at)"
        + " VALUES(" + charId + "," + inventoryId + ",0,'Enc_1','Scroll_1','RARE','AttackPower','PLUS',10.0,0.0,"
        + marketProductId + ",1000)");
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"1.0\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"1.0\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"1.0\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyPools.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyPools.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/>"
            + "<ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/>"
            + "<ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt2\"/>"
            + "<ValueRange value=\"(30, 30)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails>"
            + "</item></item></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 1000 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var c = db.open(); var st = c.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var c = db.open(); var st = c.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static double queryDouble(Database db, String sql) throws Exception {
    try (var c = db.open(); var st = c.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getDouble(1) : -1.0;
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (var c = db.open();
        var ps = c.prepareStatement(
            "SELECT status_key,value FROM equipment_instance_status "
                + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingRun action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError(label + " threw unexpected " + other, other);
    }
    throw new AssertionError(label + " should have thrown IllegalArgumentException");
  }

  private static void req(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
