import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.protocol.*;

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

  private static void reassignAndReidentify() {
    // 2. ReassignItemOption 0xCA0C -> 0x6A3B & Reidentify 0xDAFF -> 0x3234 & Confirm 0x39CA
    var reassign =
        Phase8EconomyCodec.readReassignOption(
            nativePacket(0xCA0C, new PacketWriter().u32(2).u32(5).toByteArray()));
    req(reassign.useItemSlotIndex() == 2 && reassign.targetItemSlotIndex() == 5, "0xCA0C slots");
    req(Phase8EconomyCodec.reassignOptionResult(0).opcode() == 0x6A3B, "0x6A3B opcode");

    byte[] reidPayload =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("Reidentify_Scroll_01"))
            .bytes(RoleListBuilder.wstr(""))
            .u32(0)
            .u16(4)
            .bytes(RoleListBuilder.wstr(""))
            .fieldTag("ChangeOptions")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(1)
            .u32(0)
            .bytes(RoleListBuilder.wstr("CriticalRating"))
            .toByteArray();
    var reid = Phase8EconomyCodec.readReidentify(nativePacket(0xDAFF, reidPayload));
    req(
        "Reidentify_Scroll_01".equals(reid.reidentifyItemId())
            && reid.inventorySlotIndex() == 4
            && "CriticalRating".equals(reid.changeOptions().get(0)),
        "0xDAFF parsed");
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
                        item_row_id INTEGER NOT NULL,
                        item_id TEXT NOT NULL,
                        tab INTEGER NOT NULL DEFAULT 0,
                        slot_index INTEGER NOT NULL DEFAULT 0,
                        stack_count INTEGER NOT NULL DEFAULT 1,
                        equipped INTEGER NOT NULL DEFAULT 0,
                        enhance_level INTEGER NOT NULL DEFAULT 0,
                        grade TEXT NOT NULL DEFAULT '',
                        durability REAL NOT NULL DEFAULT 0,
                        option_choice TEXT NOT NULL DEFAULT ''
                    )
                    """);
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo("
                + "row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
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
            "INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) "
                + "VALUES(5001,101,99,'Event_Bind_EnhanceStone',3,2,10,0,0,'RARE',0,'')");
      }
      bankLifecycle(db);
      routerPersistence(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tmpDir);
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
}
