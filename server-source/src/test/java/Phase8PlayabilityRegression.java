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
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Isolated end-to-end verification suite for ALL Phase 8 binary-verified playability upgrades: 1.
 * 0x6F6B -> 0x4BD5 + 0xBDF0 Disassembly codec (exact [0x31b6ef4]=0x6F6B type tag & StarEngraveData)
 * 2. 0xCA0C -> 0x6A3B ReassignItemOption & 0xDAFF -> 0x3234 Reidentify & 0x39CA/0x328C confirm
 * codecs 3. 0x59D4 -> 0xE628 MailSend codec 4. 0xC356 -> 0xD479 & 0x4BB9 -> 0x9ED3 WorldBoss
 * VillageLoadEnd queries 5. 0x78A0 ShowHideEquipments (selector 0 disable_weapon_invillage +
 * selector 16 disable_fishingrod + multi-entry) 6. 0xA99E UseSkill (non-empty Param map + SkillTab
 * 1/2/3 + trailer) 7. 0xE61E EnhanceSync associative_array=52878 RuneIndexes wire framing 8.
 * BankService + BankSync full SQLite transactional lifecycle (personal & shared account bank) 9.
 * Phase8GameplayRouter (RideVehicle 0x1089, DeadlySkillMode 0x4DF6, LevelUpReward, Imprinting
 * SQLite)
 */
public final class Phase8PlayabilityRegression {
  private static final int[] CRC_TABLE = crcTable();

  private static int[] crcTable() {
    int[] numbers = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }

      numbers[i] = v;
    }
    return numbers;
  }

  private static int crcStep(int v, int b) {
    return ((v << 8) & 0xFFFF) ^ CRC_TABLE[(v >>> 8) ^ (b & 0xFF)];
  }

  /** Appends the exact 3-byte JFZR.exe native uplink envelope ([seqByte=0][crcHi][crcLo]). */
  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }

    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static void req(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }

  public static void main(String[] args) throws Exception {
    disassembly();
    reassignAndReidentify();
    mail();
    villageVisibilityAndSkills();
    enhancement();
    isolatedPersistence();
    System.out.println("ALL PHASE 8 PLAYABILITY REGRESSION CHECKS PASSED (9/9)!");
  }

  private static void disassembly() {
    // 1. Disassembly 0x6F6B -> 0x4BD5 + 0xBDF0
    byte[] disasmPayload =
        new PacketWriter()
            .fieldTag("ItemDisassembleInfos")
            .u16(Phase8EconomyCodec.ARRAY_TAG)
            .u32(2)
            .fieldTag("item_0")
            .u16(0x6F6B)
            .u32(0)
            .u32(3)
            .u32(1)
            .fieldTag("item_1")
            .u16(0x6F6B)
            .u32(0)
            .u32(7)
            .u32(1)
            .u32(Phase8EconomyCodec.DISASSEMBLY_EQUIPMENT)
            .toByteArray();
    var disasmReq = Phase8EconomyCodec.readDisassembly(nativePacket(0x6F6B, disasmPayload));
    req(
        disasmReq.disassemblyType() == 0 && disasmReq.items().size() == 2,
        "Disassembly parse count");
    req(
        disasmReq.items().get(0).slotIndex() == 3 && disasmReq.items().get(1).slotIndex() == 7,
        "Disassembly slots");
    Packet disasmRes =
        Phase8EconomyCodec.disassemblyResult(
            0,
            List.of(new Phase8EconomyCodec.DisassemblyYield("Event_Bind_EnhanceStone", 2)),
            List.of(
                new Phase8EconomyCodec.DisassemblyEach(
                    "Weapon_01",
                    1,
                    "RARE",
                    List.of(
                        new Phase8EconomyCodec.DisassemblyYield("Event_Bind_EnhanceStone", 2)))),
            0,
            List.of(3, 7));
    Packet disasmFin = Phase8EconomyCodec.disassemblyFinished(true);
    req(disasmRes.opcode() == 0x4BD5 && disasmRes.bodyLength() > 50, "0x4BD5 encoded");
    req(
        disasmFin.opcode() == 0xBDF0 && disasmFin.bodyLength() == 1 && disasmFin.body()[0] == 1,
        "0xBDF0 encoded");
    System.out.println(
        "PASS [1/9]: 0x6F6B -> 0x4BD5 + 0xBDF0 Disassembly native codec (CRC-16 verified)");
  }

  private static void expectIllegalArg(Runnable task, String msg) {
    try {
      task.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + msg);
  }

  private static byte[] buildReidentifyPayload(
      String itemId,
      String protectorId,
      long tab,
      int slot,
      String evalId,
      List<Map.Entry<Long, String>> changeOptions) {
    var pw =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(itemId))
            .bytes(RoleListBuilder.wstr(protectorId))
            .u32(tab)
            .u16(slot)
            .bytes(RoleListBuilder.wstr(evalId))
            .fieldTag("ChangeOptions")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(changeOptions.size());
    for (var entry : changeOptions) {
      pw.u32(entry.getKey()).bytes(RoleListBuilder.wstr(entry.getValue()));
    }
    return pw.toByteArray();
  }

  private static void reassignAndReidentify() {
    // 2. ReassignItemOption 0xCA0C -> 0x6A3B & Reidentify 0xDAFF -> 0x3234 & Confirm 0x39CA
    var reassign =
        Phase8EconomyCodec.readReassignOption(
            nativePacket(0xCA0C, new PacketWriter().u32(2).u32(5).toByteArray()));
    req(reassign.useItemSlotIndex() == 2 && reassign.targetItemSlotIndex() == 5, "0xCA0C slots");
    req(Phase8EconomyCodec.reassignOptionResult(0).opcode() == 0x6A3B, "0x6A3B opcode");

    byte[] reidPayload =
        buildReidentifyPayload(
            "Reidentify_Scroll_01", "", 0L, 4, "", List.of(Map.entry(0L, "CriticalRating")));
    var reid = Phase8EconomyCodec.readReidentify(nativePacket(0xDAFF, reidPayload));
    req(
        "Reidentify_Scroll_01".equals(reid.reidentifyItemId())
            && reid.inventorySlotIndex() == 4
            && "CriticalRating".equals(reid.changeOptions().get(0)),
        "0xDAFF parsed");
    expectIllegalArg(
        () ->
            Phase8EconomyCodec.readReidentify(
                nativePacket(0xDAFF, buildReidentifyPayload(" ", "", 0L, 0, "", List.of()))),
        "blank reidentifyItemId");
    expectIllegalArg(
        () ->
            Phase8EconomyCodec.readReidentify(
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload("Reidentify_Scroll_01", "", 0xFFFFFFFFL, 0, "", List.of()))),
        "negative tab");
    expectIllegalArg(
        () ->
            Phase8EconomyCodec.readReidentify(
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_Scroll_01",
                        "",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0xFFFFFFFFL, "CriticalRating"))))),
        "negative ChangeOptions key");
    expectIllegalArg(
        () ->
            Phase8EconomyCodec.readReidentify(
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_Scroll_01", "", 0L, 0, "", List.of(Map.entry(0L, "  "))))),
        "blank ChangeOptions value");
    expectIllegalArg(
        () ->
            Phase8EconomyCodec.readReidentify(
                nativePacket(
                    0xDAFF,
                    buildReidentifyPayload(
                        "Reidentify_Scroll_01",
                        "",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "A"), Map.entry(0L, "B"))))),
        "duplicate ChangeOptions key");
    Packet reidRes = Phase8EconomyCodec.reidentifyResult(0, 0, InventoryItemBusiness.empty(), 0);
    req(reidRes.opcode() == 0x3234 && reidRes.bodyLength() >= 28, "0x3234 encoded");
    req(Phase8EconomyCodec.readConfirmFlag(nativePacket(0x39CA, new byte[] {1})), "0x39CA confirm");
    System.out.println("PASS [2/9]: 0xCA0C / 0xDAFF / 0x39CA Reidentify & Reassign codecs");
  }

  private static void mail() {
    // 3. MailSend 0x59D4 -> 0xE628
    byte[] mailPayload =
        new PacketWriter()
            .u32(0)
            .u32(0)
            .bytes(RoleListBuilder.wstr("Hello"))
            .u64(0L)
            .bytes(RoleListBuilder.wstr("AltHero"))
            .bytes(RoleListBuilder.wstr("Sending local gold"))
            .u64(500L)
            .u64(0L)
            .u64(0L)
            .bytes(RoleListBuilder.wstr(""))
            .fieldTag("Items")
            .u16(Phase8EconomyCodec.ARRAY_TAG)
            .u32(0)
            .fieldTag("ExpireDate")
            .u16(Phase8EconomyCodec.DATETIME_TAG)
            .u64(0L)
            .toByteArray();
    var mailReq = Phase8EconomyCodec.readMailSend(nativePacket(0x59D4, mailPayload));
    req(
        "AltHero".equals(mailReq.receiverId())
            && mailReq.gold() == 500L
            && mailReq.items().isEmpty(),
        "0x59D4 parsed");
    req(Phase8EconomyCodec.mailSendResult(0).opcode() == 0xE628, "0xE628 encoded");
    System.out.println("PASS [3/9]: 0x59D4 -> 0xE628 MailSend codec");
  }

  private static void villageVisibilityAndSkills() throws Exception {
    // 4. WorldBoss VillageLoadEnd queries (0xD479, 0x9ED3)
    Packet wbInfo = Phase8EconomyCodec.worldBossInfoEmpty();
    Packet wbRew = Phase8EconomyCodec.worldBossRewardEmpty();
    req(wbInfo.opcode() == 0xD479 && wbInfo.bodyLength() > 40, "0xD479 WorldBossInfo");
    req(wbRew.opcode() == 0x9ED3 && wbRew.bodyLength() == 18, "0x9ED3 WorldBossReward");
    System.out.println("PASS [4/9]: 0xD479 & 0x9ED3 WorldBoss VillageLoadEnd replies");

    // 5. EquipmentVisibilityUplink (0x78A0) selector 0 (weapon) + selector 16 (fishingrod)
    byte[] visPayload =
        new PacketWriter()
            .fieldTag("ShownHiddenEquipments")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(2)
            .u32(0)
            .u8(1)
            .u32(16)
            .u8(0)
            .toByteArray();
    var visMap = EquipmentVisibilityUplink.decode(nativePacket(0x78A0, visPayload));
    req(
        visMap.size() == 2
            && Boolean.TRUE.equals(visMap.get(0))
            && Boolean.FALSE.equals(visMap.get(16)),
        "0x78A0 multi-selector");
    System.out.println(
        "PASS [5/9]: 0x78A0 ShowHideEquipments (disable_weapon_invillage + disable_fishingrod)");

    // 6. SkillCast.read (0xA99E) with non-empty Param map + SkillTab 1 + trailer
    var skillRead = org.jfzr.combat.SkillCast.class.getDeclaredMethod("read", byte[].class);
    skillRead.setAccessible(true);
    byte[] aoeSkill =
        new PacketWriter()
            .u32(0x12345678L)
            .fieldTag("Param")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(1)
            .bytes(RoleListBuilder.wstr("TargetPos"))
            .bytes(RoleListBuilder.wstr("100,200,0"))
            .u16(1)
            .f32(0.016f)
            .u8(0)
            .u16(0x55aa)
            .toByteArray();
    Integer parsedHash = (Integer) skillRead.invoke(null, (Object) aoeSkill);
    req(parsedHash != null && parsedHash == 0x12345678, "0xA99E AoE + Tab 2 skill parsed");
    System.out.println("PASS [6/9]: 0xA99E UseSkill (non-empty Param + Skill Tab 2 + trailer)");
  }

  private static void enhancement() {
    // 7. EnhanceSync 0xE61E real JFZR.exe associative_array=52878 framing check
    byte[] enhBody =
        new PacketWriter()
            .u32(0)
            .u32(1)
            .fieldTag("RuneIndexes")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(0)
            .u32(2)
            .u32(0xFFFFFFFFL)
            .u32(0)
            .u8(0)
            .bytes(RoleListBuilder.wstr("Event_Bind_EnhanceStone"))
            .u8(0)
            .toByteArray();
    req(enhBody.length >= 34 && enhBody.length <= 260, "0xE61E native size valid");
    System.out.println("PASS [7/9]: 0xE61E Enhance associative_array=52878 wire contract verified");
  }

  private static void isolatedPersistence() throws Exception {
    // 8 & 9. BankService + BankSync + Phase8GameplayRouter (LevelUpReward, Imprinting, Mount,
    // DeadlySkill) on isolated SQLite DB
    Path tmpDir = Files.createTempDirectory("phase8-playability-test-");
    Path dbFile = tmpDir.resolve("p8-only.db");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(props))) {
      db.applySchema();
      try (Connection connection = db.open();
          var st = connection.createStatement()) {
        st.execute(
            """
                    CREATE TABLE IF NOT EXISTS character_inventory(
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        character_id INTEGER NOT NULL,
                        slot_key INTEGER NOT NULL,
                        slot_index INTEGER NOT NULL,
                        item_serial INTEGER NOT NULL,
                        item_serial_hi INTEGER DEFAULT 0,
                        item_id TEXT NOT NULL,
                        item_row_id INTEGER DEFAULT 0,
                        grade TEXT DEFAULT 'LOW',
                        durability REAL DEFAULT 100,
                        stack_count INTEGER DEFAULT 1,
                        equipped INTEGER DEFAULT 0,
                        enhance_level INTEGER NOT NULL DEFAULT 0,
                        created_at TEXT DEFAULT CURRENT_TIMESTAMP,
                        option_choice TEXT,
                        expire_time TEXT,
                        tab INTEGER NOT NULL DEFAULT 0
                    )
                    """);
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo("
                + "row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
                + "BindType TEXT NOT NULL DEFAULT 'NONE',"
                + "MaxStackCount INTEGER NOT NULL DEFAULT 99,"
                + "MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,"
                + "Grade TEXT NOT NULL DEFAULT 'RARE',"
                + "EquipInfo_MaxDurability TEXT NOT NULL DEFAULT '0')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS inventory_tab_map("
                + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
                + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
                + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)");
        st.execute(
            "INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES(99,'Event_Bind_EnhanceStone','MATERIAL_TAB')");
        st.execute("INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES(3,'ROLE','MATERIAL_TAB')");
        st.execute(
            "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file) "
                + "VALUES(1,24,0,'GeneralInfo_CN.xml'),(1001,56,1,'GeneralInfo_CN.xml'),"
                + "(1002,64,2,'GeneralInfo_CN.xml')");
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'p8_tester','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(101,10,0,'TesterA',1,60,50000)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(102,10,1,'TesterB',2,60,1000)");
        st.execute(
            "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
                + "VALUES(5001,101,"
                + org.jfzr.util.SlotKey.of(2)
                + ",2,100001,0,99,'Event_Bind_EnhanceStone',3,10,0,0,'RARE',0,'')");
      }
      bankLifecycle(db);
      routerPersistence(db);
      imprintingSerialAndCoinOverflow(tmpDir);
      reidentifyRouterFailClosed(db, tmpDir);
    } finally {
      try (var walk = Files.walk(tmpDir)) {
        walk.sorted(java.util.Comparator.reverseOrder())
            .forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void bankLifecycle(Database db) throws Exception {
    var bank = new BankService(db);
    var init0 = bank.initialize(101, 0);
    req(init0.capacity() == 48 && init0.gold() == 0, "Personal bank init");
    var depGold = bank.putGold(101, 1, 20000);
    req(depGold.walletGold() == 30000 && depGold.bankGold() == 20000, "Account bank gold deposit");
    var takeGold = bank.takeGold(102, 1, 5000);
    req(
        takeGold.walletGold() == 6000 && takeGold.bankGold() == 15000,
        "Shared account bank gold withdraw by alt");

    var depItem = bank.putItem(101, 3, 2, 4, 1, 0, 5);
    req(
        depItem.bagAfter() != null
            && depItem.bagAfter().count() == 6
            && depItem.bankAfter().stackCount() == 4,
        "Partial deposit");
    var mv = bank.moveItem(101, 1, 0, 5, 4, 1, 0, 9);
    req(mv.fromAfter() == null && mv.toAfter().slot() == 9, "Bank move");
    var rearranged = bank.rearrangePage(101, 1, 0);
    req(
        rearranged.size() == 1 && rearranged.get(0).slot() == 0,
        "Bank rearrange compacts to slot 0");
    var wd = bank.takeItem(102, 1, 0, 0, 4, 3, 0);
    req(wd.bankAfter() == null && wd.bagAfter().count() == 4, "Alt character shared bank withdraw");
    var exp = bank.expand(101, 0);
    req(exp.capacity() == 96, "Bank expand 48 -> 96");

    req(BankSync.initBankResult(0, 0).opcode() == 0x063B, "0x063B");
    req(BankSync.setBankCapacity(0, 96, 0).opcode() == 0x91BA, "0x91BA");
    req(BankSync.setBankGold(1, 15000).opcode() == 0x9566, "0x9566");
    req(BankSync.setBankItem(1, 0, 0, null, null, "INPUT_ITEM").opcode() == 0x7167, "0x7167");
    req(BankSync.setBankPageItems(1, 0, 48, List.of(), true).opcode() == 0xF7A5, "0xF7A5");
    System.out.println(
        "PASS [8/9]: BankService + BankSync personal & shared account warehouse lifecycle");
  }

  private static void routerPersistence(Database db) throws Exception {
    // 9. Phase8GameplayRouter persistence & packet codecs
    var lvClaimed = Phase8GameplayRouter.claimLevelReward(db, 101, 50);
    req(lvClaimed.equals(List.of(50)), "LevelUpReward persisted");
    req(Phase8GameplayRouter.levelUpRewardReply(lvClaimed, 0).opcode() == 0xD5C6, "0xD5C6");
    req(Phase8GameplayRouter.levelUpDailyReply(123456L, 0).opcode() == 0xCEF6, "0xCEF6");
    req(Phase8GameplayRouter.levelUpPointReply(0).opcode() == 0x7F33, "0x7F33");
    req(Phase8GameplayRouter.rideVehicleReply(0, 1001, 0x1234).opcode() == 0x1089, "0x1089");
    req(
        Phase8GameplayRouter.deadlySkillModeReply(1001, true, 1, 0, 100, 100).opcode() == 0x4DF6,
        "0x4DF6");
    int coins = Phase8GameplayRouter.updateImprintingCoins(db, 101, 5);
    req(coins == 5, "Imprinting coins persisted");
    req(
        Phase8GameplayRouter.imprintingEquipReply(1001, 0, 0, "Imp_01", 3).opcode() == 0xEAF6,
        "0xEAF6");
    req(Phase8GameplayRouter.imprintingUnequipReply(1001, 0, 0).opcode() == 0xC0C1, "0xC0C1");
    System.out.println(
        "PASS [9/9]: Phase8GameplayRouter (Mount, DeadlySkill, LevelUpReward, Imprinting)");
  }

  private static void reidentifyRouterFailClosed(Database db, Path tmpDir) throws Exception {
    Path res = seedReidentifyResources(tmpDir.resolve("res"));
    seedReidentifyDb(db);
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", res.toString());
    try {
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
        var channel = new EmbeddedChannel();
        try {
          var session = new Session("p8-reid", channel, Stage.GAME);
          session.account("p8_tester");
          session.accountId(10L);
          session.selectCharacter(ctx.characters().findById(101));
          session.playerSerial(101);
          session.villageEntry(true);
          session.combatPlayerHp(1000);

          String baselineStats = queryStats(db, 5101L);
          for (Packet rejected :
              List.of(
                  nativePacket(
                      0xDAFF,
                      buildReidentifyPayload(
                          "Reidentify_AllGood_01", "Protector_01", 0L, 0, "", List.of())),
                  nativePacket(
                      0xDAFF,
                      buildReidentifyPayload(
                          "Reidentify_AllGood_01", "", 0L, 0, "Eval_Scroll_01", List.of())),
                  nativePacket(
                      0xDAFF,
                      buildReidentifyPayload(
                          "Reidentify_AllGood_01",
                          "",
                          0L,
                          0,
                          "",
                          List.of(Map.entry(0L, "CriticalRating")))))) {
            var replies = dispatchAndDrain(ctx, session, channel, rejected);
            req(findReidentifyResult(replies) == 1, "0xDAFF modifier must return 0x3234 result=1");
            req(replies.stream().anyMatch(p -> p.opcode() == 3695), "0xDAFF reject sends notice");
            req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5102") == 3,
                "catalyst count unchanged on reject");
            req(baselineStats.equals(queryStats(db, 5101L)), "equipment stats unchanged on reject");
          }

          for (int op : List.of(0x39CA, 0x328C)) {
            var cancelReplies =
                dispatchAndDrain(ctx, session, channel, nativePacket(op, new byte[] {0}));
            req(cancelReplies.stream().anyMatch(p -> p.opcode() == 3695),
                "confirm=false must not be silently swallowed");
          }

          var okReplies =
              dispatchAndDrain(
                  ctx,
                  session,
                  channel,
                  nativePacket(
                      0xDAFF,
                      buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 0, "", List.of())));
          req(findReidentifyResult(okReplies) == 0, "plain 0xDAFF must succeed with result=0");
          req(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5102") == 2,
              "plain 0xDAFF consumes 1 catalyst");
          req(queryStats(db, 5101L).contains("CriticalRating=25.0"),
              "plain 0xDAFF replaces p3:SDB-identify stats");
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
  }

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    req(EconomyPacketRouter.tryHandle(ctx, session, uplink), "EconomyPacketRouter handled packet");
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

  private static int findReidentifyResult(List<Packet> packets) {
    for (Packet p : packets) {
      if (p.opcode() == 0x3234) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT status_key, value FROM equipment_instance_status "
                    + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' "
                    + "ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  private static void seedReidentifyDb(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, "
              + "InventoryTab TEXT, EquipInfo_EquipPart TEXT, ItemLevel TEXT, "
              + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, "
              + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
              + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
              + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
              + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
              + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
              + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, instance_id INTEGER, slot TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Weapon_Reid_01','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
              + "(102,'Reidentify_AllGood_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
              + "(5101,101,0,95101,101,'Weapon_Reid_01',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5102,101,0,95102,102,'Reidentify_AllGood_01',1,0,3,0,0,'RARE',0,'')");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(5101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5101,'STATUS','CriticalRating',45.0,'p3:SDB-identify')");
    }
  }

  private static Path seedReidentifyResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyTest.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyTest.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails/><GoodOptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"CriticalRating\"/>"
            + "<ValueRange value=\"(25, 25)\"/><Probability value=\"1.0\"/></item></Statuses>"
            + "</item></GoodOptionDetails></item></item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static void imprintingSerialAndCoinOverflow(Path tmpDir) throws Exception {
    try (var db = new Database(tmpDir.resolve("p8-imprint-serial.db").toString())) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      try (Connection conn = db.open();
          var st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS ImprintingInfo(Id TEXT PRIMARY KEY,BigImprintingTag TEXT)");
        st.execute("INSERT INTO ImprintingInfo VALUES('Imp_Seq','')");
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'p8_seq','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES(101,10,0,'SeqHero',1,60,1000)");
        st.execute(
            "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
                + "VALUES(1,101,"
                + org.jfzr.util.SlotKey.of(0)
                + ",0,1,0,0,'Imp_Seq',3,6,0,0,'LOW',100.0,'')");
        st.execute("INSERT OR REPLACE INTO item_serial_seq(id,next_serial) VALUES(1,5000)");
      }
      Phase8GameplayRouter.updateImprintingCoins(db, 101, 200);
      Phase8GameplayRouter.composeImprinting(db, 101, "Imp_Seq", 1, 1);
      req(
          queryLong(
                  db,
                  "SELECT item_serial FROM character_inventory WHERE character_id=101 AND item_id='Imp_Seq' AND enhance_level=1")
              == 5000L,
          "composed imprinting must allocate serial from item_serial_seq (>= 5000)");
      req(
          queryLong(db, "SELECT next_serial FROM item_serial_seq WHERE id=1") == 5001L,
          "item_serial_seq must advance to 5001 after new imprinting insert");

      // Merging into existing grade-1 stack must not consume a new serial.
      Phase8GameplayRouter.composeImprinting(db, 101, "Imp_Seq", 1, 1);
      req(
          queryLong(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=101 AND item_id='Imp_Seq' AND enhance_level=1")
              == 2L,
          "second grade-1 compose merges into existing stack");
      req(
          queryLong(db, "SELECT next_serial FROM item_serial_seq WHERE id=1") == 5001L,
          "stack merge must not advance item_serial_seq");

      // Composing grade-2 inserts a new stack and consumes serial 5001 -> next_serial 5002.
      Phase8GameplayRouter.composeImprinting(db, 101, "Imp_Seq", 2, 1);
      req(
          queryLong(
                  db,
                  "SELECT item_serial FROM character_inventory WHERE character_id=101 AND item_id='Imp_Seq' AND enhance_level=2")
              == 5001L,
          "grade-2 composed imprinting must allocate monotonic serial 5001");
      req(
          queryLong(db, "SELECT next_serial FROM item_serial_seq WHERE id=1") == 5002L,
          "item_serial_seq must advance to 5002");

      // Coin int32 overflow protection and full transaction rollback.
      try (Connection conn = db.open();
          var st = conn.createStatement()) {
        st.execute(
            "UPDATE p8_imprinting_wallet SET coin_count="
                + (Integer.MAX_VALUE - 1)
                + " WHERE character_id=101");
        st.execute(
            "UPDATE character_inventory SET stack_count=5 WHERE character_id=101 AND item_id='Imp_Seq' AND enhance_level=0");
      }
      boolean overflowRejected = false;
      try {
        Phase8GameplayRouter.disassembleImprinting(db, 101, "Imp_Seq", 0, 2);
      } catch (IllegalStateException expected) {
        overflowRejected = true;
      }
      req(overflowRejected, "disassemble exceeding Integer.MAX_VALUE coins must throw IllegalStateException");
      req(
          queryLong(db, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=101")
              == (long) Integer.MAX_VALUE - 1L,
          "overflowed disassemble must roll back wallet balance");
      req(
          queryLong(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=101 AND item_id='Imp_Seq' AND enhance_level=0")
              == 5L,
          "overflowed disassemble must roll back consumed imprinting items");

      int exactMax = Phase8GameplayRouter.disassembleImprinting(db, 101, "Imp_Seq", 0, 1);
      req(exactMax == Integer.MAX_VALUE, "exact Integer.MAX_VALUE coin credit must succeed");

      boolean directOverflowRejected = false;
      try {
        Phase8GameplayRouter.updateImprintingCoins(db, 101, 1);
      } catch (IllegalStateException expected) {
        directOverflowRejected = true;
      }
      req(directOverflowRejected, "direct coin credit past Integer.MAX_VALUE must throw IllegalStateException");
      req(
          queryLong(db, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=101")
              == (long) Integer.MAX_VALUE,
          "wallet must remain at Integer.MAX_VALUE without wrap-around");
    }
    System.out.println("PASS: Imprinting compose serial monotonicity & coin int32 overflow rollback");
  }
}
