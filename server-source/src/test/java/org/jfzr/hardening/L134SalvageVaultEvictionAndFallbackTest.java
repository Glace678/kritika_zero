/* 【模块职责】离线回归验证分解恢复金库满 64 槽 FIFO 淘汰、级联清理、不可恢复装备平滑降级及商人恢复票据保护。
 * 【上游入口与下游输出】创建隔离 SQLite 临时库并驱动 DisassembleService、SalvageRecoveryVault 与 MerchantRecoveryVault。
 * 【线程模型与不变量】单进程独占临时库；金库永不超 64 槽、不挤占商人恢复票据、不回滚不可恢复装备、账本双录 100% 平衡。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 DisassembleService、SalvageRecoveryVault 或 SalvageVaultSnapshot 后须重跑本回归。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;

public final class L134SalvageVaultEvictionAndFallbackTest {
  private static final String SALVAGE_FLAG = "jfzr.p14.salvageRecoveryVault";
  private static final String MERCHANT_FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final String FUTURE_EXPIRE = "2099-12-31 23:59:59";
  private static final long START_GOLD = 2_000_000L;
  private static final long SELL_PRICE = 1_250L;

  private L134SalvageVaultEvictionAndFallbackTest() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-l134-salvage-evict-fallback-");
    String prevSalvage = System.getProperty(SALVAGE_FLAG);
    String prevMerchant = System.getProperty(MERCHANT_FLAG);
    try {
      verifyFifoEvictionAndCascadeDelete(tempDir.resolve("fifo-eviction.db"), resource);
      verifyNonRecoverableFallbackAndMixedBatch(tempDir.resolve("fallback-mixed.db"), resource);
      verifyMerchantVaultProtectionAndFallback(tempDir.resolve("merchant-full.db"), resource);
      verifyPartialMerchantAndSalvageEviction(tempDir.resolve("merchant-partial.db"), resource);
    } finally {
      restoreProperty(SALVAGE_FLAG, prevSalvage);
      restoreProperty(MERCHANT_FLAG, prevMerchant);
    }
    System.out.println(
        "PASS L134SalvageVaultEvictionAndFallbackTest fifoEviction=true cascadeClean=true "
            + "fallbackParity=true mixedBatch=true merchantProtected=true");
  }

  private static void verifyFifoEvictionAndCascadeDelete(Path dbFile, Path resource)
      throws Exception {
    System.setProperty(SALVAGE_FLAG, "true");
    System.setProperty(MERCHANT_FLAG, "false");
    try (Database db = openSeededDb(dbFile, resource)) {
      var formulas = new SalvageFormulas(resource);
      var service = new DisassembleService(db, formulas, new SplittableRandom(0));
      var vault = new SalvageRecoveryVault(db);
      int unitFee = expectedUnitFee(formulas);
      long nextSerial = 300_000L;

      // 写入 64 件可恢复装备并分 2 批（各 32 件）分解入库
      List<DisassembleService.Slot> batch1 = seedGearBatch(db, 0, 32, nextSerial, "");
      nextSerial += 32;
      long firstItemId = itemIdAt(db, 0, 0);
      seedRichAttributes(db, firstItemId, 300_000L);
      service.execute(OWNER, batch1);

      List<DisassembleService.Slot> batch2 = seedGearBatch(db, 0, 32, nextSerial, "");
      nextSerial += 32;
      service.execute(OWNER, batch2);

      List<SalvageRecoveryVault.Offer> offersAt64 = vault.offers(OWNER);
      require(offersAt64.size() == 64, "应正好写入 64 条分解恢复票据");
      long oldestTicket = scalar(db,
          "SELECT MIN(ticket) FROM p14_salvage_recovery WHERE character_id=?", OWNER);
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_status WHERE ticket=?", oldestTicket) == 1,
          "最旧票据淘汰前应含属性快照");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_pity WHERE ticket=?", oldestTicket) == 1,
          "最旧票据淘汰前应含保底快照");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_return WHERE ticket=?", oldestTicket) == 2,
          "最旧票据淘汰前应含退料快照");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_enchant WHERE ticket=?", oldestTicket) == 1,
          "最旧票据淘汰前应含附魔快照");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_socket WHERE ticket=?", oldestTicket) == 1,
          "最旧票据淘汰前应含宝石孔快照");

      // 第 65 件分解：应自动淘汰最旧票据 oldestTicket 并成功写入第 65 条票据
      List<DisassembleService.Slot> slot65 = seedGearBatch(db, 0, 1, nextSerial, "");
      long item65Id = itemIdAt(db, 0, 0);
      seedRichAttributes(db, item65Id, nextSerial);
      nextSerial++;
      byte[] wire65Before = encodeGearAt(db, 0, 0);

      var res65 = service.execute(OWNER, slot65);
      require(res65.fee() == unitFee, "第 65 件分解扣费须与原版一致");
      require(vault.offers(OWNER).size() == 64, "第 65 件分解后金库应维持 64 条");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", oldestTicket) == 0,
          "第 1 条最旧票据必须已被 FIFO 淘汰");
      assertCascadeDeleted(db, oldestTicket);
      expectRejected(() -> vault.restore(OWNER, oldestTicket), "No active recovery for this character");

      long ticket65 = vault.offers(OWNER).getFirst().ticket();
      // 继续连续分解第 66–70 件，验证连续超过 64 件零死锁
      List<DisassembleService.Slot> batch66To70 = seedGearBatch(db, 1, 5, nextSerial, "");
      service.execute(OWNER, batch66To70);
      require(vault.offers(OWNER).size() == 64, "连续分解 70 件后金库仍应维持最新 64 条");
      long minRemaining = scalar(db,
          "SELECT MIN(ticket) FROM p14_salvage_recovery WHERE character_id=?", OWNER);
      require(minRemaining == oldestTicket + 6, "应精确淘汰最旧的 6 条票据");

      // 赎回第 65 件票据，确认字节级与附属属性完整还原
      var recovered65 = vault.restore(OWNER, ticket65);
      require(recovered65.item().id() == item65Id, "第 65 件赎回行 ID 不一致");
      require(Arrays.equals(wire65Before, encodeGearAt(db, 0, 0)), "第 65 件赎回后原生字节须 100% 一致");
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", item65Id) == 1,
          "第 65 件附魔应完整还原");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", item65Id) == 1,
          "第 65 件宝石孔应完整还原");
      requireBalancedJournal(db);
    }
  }

  private static void verifyNonRecoverableFallbackAndMixedBatch(Path dbFile, Path resource)
      throws Exception {
    System.setProperty(SALVAGE_FLAG, "true");
    System.setProperty(MERCHANT_FLAG, "false");
    try (Database db = openSeededDb(dbFile, resource)) {
      var formulas = new SalvageFormulas(resource);
      var service = new DisassembleService(db, formulas, new SplittableRandom(0));
      var vault = new SalvageRecoveryVault(db);
      int unitFee = expectedUnitFee(formulas);
      long serial = 400_000L;

      // 1) 单独分解：限时装备、染色装备、5 张暂不支持恢复扩展表装备、已镶嵌宝石装备
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);
      long shardsBefore = materialCount(db, SHARD);
      long stonesBefore = materialCount(db, STONE);

      // 限时装备
      seedGearBatch(db, 0, 1, serial++, FUTURE_EXPIRE);
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));

      // 染色装备 (p3_dye)
      seedGearBatch(db, 0, 1, serial++, "");
      long dyedId = itemIdAt(db, 0, 0);
      exec(db, "INSERT INTO p3_dye(instance,color) VALUES(" + dyedId + ",16711680)");
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
      require(scalar(db, "SELECT count(*) FROM p3_dye WHERE instance=?", dyedId) == 0,
          "染色装备普通分解后 p3_dye 应级联清理");

      // 5 张暂不支持恢复的扩展表装备
      String[] extInserts = {
        "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) VALUES(1,%d,3,1000)",
        "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,attempt_count,updated_at) VALUES(1,%d,0,1,2,1000)",
        "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,current_value,increase_steps,override_count,block_expiration_ms,updated_at) VALUES(1,%d,'ATK',50.0,1,0,0,1000)",
        "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,event_option_id,reforge_count,updated_at) VALUES(1,%d,0,'OPT_CRIT',1,1000)",
        "INSERT INTO pending_reidentify_options(character_id,instance_id,options_json,updated_at) VALUES(1,%d,'[]',1000)"
      };
      for (String extSql : extInserts) {
        seedGearBatch(db, 0, 1, serial++, "");
        long extId = itemIdAt(db, 0, 0);
        exec(db, extSql.formatted(extId));
        service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
      }

      // 镶嵌宝石装备 (PrimaryJewelId 非空)
      seedGearBatch(db, 0, 1, serial++, "");
      long jeweledId = itemIdAt(db, 0, 0);
      exec(db, """
          INSERT INTO p12_item_jewel_sockets(
            character_id,item_row_id,socket_count,primary_socket_shape_id,
            secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
          VALUES(1,%d,1,'SHAPE_RED','','Jewel_Red_01','',1000)
          """.formatted(jeweledId));
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", jeweledId) == 0,
          "镶嵌宝石装备普通分解后孔位行应清理");

      int singleCount = 2 + extInserts.length + 1;
      require(vault.offers(OWNER).isEmpty(), "不可恢复装备不得污染 p14_salvage_recovery");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER)
          == goldBefore - (long) singleCount * unitFee, "单独降级分解扣费须与原版 0 偏差");
      require(materialCount(db, SHARD) == shardsBefore + singleCount * 2L,
          "单独降级分解碎片发放须与原版 0 偏差");
      require(materialCount(db, STONE) == stonesBefore + singleCount,
          "单独降级分解单机强化石发放须与原版 0 偏差");
      require(scalar(db, "SELECT count(*) FROM p12_item_star_engrave") == 0
          && scalar(db, "SELECT count(*) FROM p12_item_star_engrave_pieces") == 0
          && scalar(db, "SELECT count(*) FROM p12_base_status_state") == 0
          && scalar(db, "SELECT count(*) FROM p12_dice_reforge_state") == 0
          && scalar(db, "SELECT count(*) FROM pending_reidentify_options") == 0,
          "不可恢复装备降级分解后扩展表应零残留");

      // 2) 满 64 槽状态下的混合批量分解：1 件可恢复 + 3 件不可恢复（限时/染色/星刻）
      service.execute(OWNER, seedGearBatch(db, 0, 32, serial, ""));
      serial += 32;
      service.execute(OWNER, seedGearBatch(db, 0, 32, serial, ""));
      serial += 32;
      require(vault.offers(OWNER).size() == 64, "应先填满 64 槽纯分解票据");
      long oldestBeforeMixed = scalar(db,
          "SELECT MIN(ticket) FROM p14_salvage_recovery WHERE character_id=?", OWNER);

      seedGearBatch(db, 0, 1, serial++, "");               // slot 0: 可恢复
      seedGearBatch(db, 1, 1, serial++, FUTURE_EXPIRE);    // slot 1: 限时
      seedGearBatch(db, 2, 1, serial++, "");               // slot 2: 染色
      seedGearBatch(db, 3, 1, serial++, "");               // slot 3: 星刻
      long recoverableId = itemIdAt(db, 0, 0);
      exec(db, "INSERT INTO p3_dye(instance,color) VALUES(" + itemIdAt(db, 0, 2) + ",255)");
      exec(db, "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) VALUES(1,"
          + itemIdAt(db, 0, 3) + ",5,2000)");
      byte[] recoverableWire = encodeGearAt(db, 0, 0);

      long goldBeforeMixed = scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);
      long shardsBeforeMixed = materialCount(db, SHARD);
      long stonesBeforeMixed = materialCount(db, STONE);

      var mixedResult = service.execute(OWNER, List.of(
          new DisassembleService.Slot(0, 0),
          new DisassembleService.Slot(0, 1),
          new DisassembleService.Slot(0, 2),
          new DisassembleService.Slot(0, 3)));
      require(mixedResult.fee() == 4 * unitFee, "混合批量扣费须与原版 0 偏差");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER)
          == goldBeforeMixed - 4L * unitFee, "混合批量钱包扣减须与原版 0 偏差");
      require(materialCount(db, SHARD) == shardsBeforeMixed + 8, "混合批量碎片发放须与原版 0 偏差");
      require(materialCount(db, STONE) == stonesBeforeMixed + 4, "混合批量强化石发放须与原版 0 偏差");

      // 关键断言：仅 1 件可恢复入库 -> 只淘汰 1 条旧票据，而非 4 条
      require(vault.offers(OWNER).size() == 64, "混合批量后金库仍应维持 64 条");
      long oldestAfterMixed = scalar(db,
          "SELECT MIN(ticket) FROM p14_salvage_recovery WHERE character_id=?", OWNER);
      require(oldestAfterMixed == oldestBeforeMixed + 1,
          "混合批量中仅 1 件可恢复装备时，只能淘汰 1 条旧票据");
      long latestTicket = vault.offers(OWNER).getFirst().ticket();
      var recovered = vault.restore(OWNER, latestTicket);
      require(recovered.item().id() == recoverableId, "混合批量中可恢复装备应可正常赎回");
      require(Arrays.equals(recoverableWire, encodeGearAt(db, 0, 0)), "赎回装备原生字节须一致");
      requireBalancedJournal(db);
    }
  }

  private static void verifyMerchantVaultProtectionAndFallback(Path dbFile, Path resource)
      throws Exception {
    System.setProperty(SALVAGE_FLAG, "true");
    System.setProperty(MERCHANT_FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource)) {
      var formulas = new SalvageFormulas(resource);
      var service = new DisassembleService(db, formulas, new SplittableRandom(0));
      var salvageVault = new SalvageRecoveryVault(db);
      var merchantVault = new MerchantRecoveryVault(db);
      int unitFee = expectedUnitFee(formulas);
      long serial = 500_000L;

      // 用 64 条商人恢复票据占满全部 64 槽
      seedMerchantRecoveryTickets(db, 64, serial);
      serial += 64;
      require(merchantVault.offers(OWNER).size() == 64, "应先填满 64 条商人恢复票据");
      require(salvageVault.offers(OWNER).isEmpty(), "此时不应存在纯分解票据");

      // 在 64 槽全为商人票据时发起普通装备分解：必须降级普通分解而不覆盖商人票据、不回滚事务
      seedGearBatch(db, 0, 1, serial++, "");
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);
      long shardsBefore = materialCount(db, SHARD);
      long stonesBefore = materialCount(db, STONE);

      var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
      require(result.fee() == unitFee, "商人满槽降级分解扣费须与原版一致");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == goldBefore - unitFee,
          "商人满槽降级分解钱包扣减须与原版一致");
      require(materialCount(db, SHARD) == shardsBefore + 2, "商人满槽降级分解碎片须与原版一致");
      require(materialCount(db, STONE) == stonesBefore + 1, "商人满槽降级分解强化石须与原版一致");
      require(merchantVault.offers(OWNER).size() == 64, "64 条商人恢复票据必须 100% 保留不受影响");
      require(salvageVault.offers(OWNER).isEmpty(), "无可用空槽时不应新增纯分解票据");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=? AND tab=0 AND slot_index=0",
          OWNER) == 0, "降级分解的装备应已从背包删除");
      requireBalancedJournal(db);
    }
  }

  private static void verifyPartialMerchantAndSalvageEviction(Path dbFile, Path resource)
      throws Exception {
    System.setProperty(SALVAGE_FLAG, "true");
    System.setProperty(MERCHANT_FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource)) {
      var formulas = new SalvageFormulas(resource);
      var service = new DisassembleService(db, formulas, new SplittableRandom(0));
      var salvageVault = new SalvageRecoveryVault(db);
      var merchantVault = new MerchantRecoveryVault(db);
      int unitFee = expectedUnitFee(formulas);
      long serial = 600_000L;

      // 62 条商人恢复票据 + 2 条纯分解票据 = 64 满槽
      seedMerchantRecoveryTickets(db, 62, serial);
      serial += 62;
      service.execute(OWNER, seedGearBatch(db, 0, 2, serial, ""));
      serial += 2;
      require(merchantVault.offers(OWNER).size() == 62 && salvageVault.offers(OWNER).size() == 2,
          "前置状态应为 62 条商人票据 + 2 条分解票据");

      // 批量分解 4 件可恢复装备：仅淘汰 2 条旧分解票据，保留全部 62 条商人票据，仅将最后 2 件入库
      List<DisassembleService.Slot> batch4 = seedGearBatch(db, 0, 4, serial, "");
      long item3Id = itemIdAt(db, 0, 2);
      long item4Id = itemIdAt(db, 0, 3);
      var res = service.execute(OWNER, batch4);
      require(res.fee() == 4 * unitFee, "部分降级批量分解扣费须与原版一致");
      require(merchantVault.offers(OWNER).size() == 62, "62 条商人恢复票据必须全部保留");
      List<SalvageRecoveryVault.Offer> offers = salvageVault.offers(OWNER);
      require(offers.size() == 2, "仅有 2 个可复用槽位，应保留批次中最后 2 件可恢复装备");

      long latestId = scalar(db, "SELECT id FROM p14_salvage_recovery WHERE ticket=?", offers.get(0).ticket());
      long secondLatestId = scalar(db, "SELECT id FROM p14_salvage_recovery WHERE ticket=?", offers.get(1).ticket());
      require(latestId == item4Id && secondLatestId == item3Id,
          "超出可用槽位时应保留批次中最后 2 件可恢复装备");
      requireBalancedJournal(db);
    }
  }

  private static void seedMerchantRecoveryTickets(Database db, int count, long startSerial)
      throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p14_salvage_recovery (
            ticket INTEGER PRIMARY KEY AUTOINCREMENT, uid INTEGER NOT NULL UNIQUE,
            fee INTEGER NOT NULL CHECK(fee>=0), native_bytes BLOB NOT NULL
              CHECK(length(native_bytes) BETWEEN 1 AND 16384),
            id INTEGER NOT NULL UNIQUE, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER,
            item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT, durability REAL,
            stack_count INTEGER NOT NULL CHECK(stack_count=1), equipped INTEGER NOT NULL CHECK(equipped=0),
            enhance_level INTEGER NOT NULL, created_at TEXT, option_choice TEXT, expire_time TEXT,
            tab INTEGER NOT NULL
          ) STRICT
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p14_merchant_recovery (
            ticket INTEGER PRIMARY KEY REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            legacy_sale INTEGER NOT NULL UNIQUE CHECK(legacy_sale>0),
            vendor TEXT NOT NULL CHECK(length(vendor)>0),
            price INTEGER NOT NULL CHECK(price BETWEEN 1 AND 2147483647)
          ) STRICT
          """);
      try (PreparedStatement insVault = conn.prepareStatement("""
              INSERT INTO p14_salvage_recovery(
                uid,fee,native_bytes,id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
                item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
              VALUES(?,0,?,?,?,?,?,?,0,?,1,'RARE',100.0,1,0,9,'',0)
              """);
          PreparedStatement insMerchant = conn.prepareStatement(
              "INSERT INTO p14_merchant_recovery(ticket,legacy_sale,vendor,price) VALUES(?,?,?,?)")) {
        byte[] dummyWire = new byte[] {1, 2, 3, 4};
        for (int i = 0; i < count; i++) {
          long uid = startSerial + i;
          long rowId = 700_000L + i;
          insVault.setLong(1, uid);
          insVault.setBytes(2, dummyWire);
          insVault.setLong(3, rowId);
          insVault.setLong(4, OWNER);
          insVault.setInt(5, i);
          insVault.setInt(6, i);
          insVault.setLong(7, uid);
          insVault.setString(8, GEAR);
          insVault.executeUpdate();
          long ticket;
          try (ResultSet rs = sql.executeQuery("SELECT last_insert_rowid()")) {
            require(rs.next(), "缺少新插入的商人票据主键");
            ticket = rs.getLong(1);
          }
          insMerchant.setLong(1, ticket);
          insMerchant.setLong(2, 10_000L + i);
          insMerchant.setString(3, VENDOR);
          insMerchant.setLong(4, SELL_PRICE);
          insMerchant.executeUpdate();
        }
      }
    }
  }

  private static void assertCascadeDeleted(Database db, long ticket) throws SQLException {
    String[] childTables = {
      "p14_salvage_recovery_status",
      "p14_salvage_recovery_pity",
      "p14_salvage_recovery_return",
      "p14_salvage_recovery_enchant",
      "p14_salvage_recovery_socket"
    };
    for (String table : childTables) {
      require(scalar(db, "SELECT count(*) FROM " + table + " WHERE ticket=?", ticket) == 0,
          "淘汰票据后附属表 " + table + " 必须同步级联清空");
    }
  }

  private static int expectedUnitFee(SalvageFormulas formulas) {
    return formulas.quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0)).fee();
  }

  private static Database openSeededDb(Path dbFile, Path resource) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCoreAndExtensionTables(db, resource);
    return db;
  }

  private static void seedCoreAndExtensionTables(Database db, Path resource) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l134-evict','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'EvictHero',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,64,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
            InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
            MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
            SellPrice INTEGER, PriceCategory TEXT, CanSellTotheShop TEXT,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',
             1,0,100.0,%d,'WEAPON','true','Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',
             999,0,100.0,10,'MATERIAL','true','Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',
             999,0,100.0,10,'CONSUME','true','Item/Consume.xml',NULL,NULL)
          """.formatted(SELL_PRICE));
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType TEXT,Id TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'0','WARRIOR')");
      sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY,IsCanonical INTEGER)");
      sql.execute("INSERT INTO ShopInfo VALUES(1,1)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Shop_row_id INTEGER,Shop_table TEXT)");
      sql.execute("INSERT INTO FixedNpcInfo VALUES(1,'" + VENDOR + "',1,'ShopInfo')");
      sql.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS DisassemblyOutput(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,ItemId TEXT,QuantityRange TEXT)");
      var formulas = new SalvageFormulas(resource);
      var outputKeys = new java.util.LinkedHashSet<String>();
      var probeRng = new SplittableRandom(0);
      for (int i = 0; i < 200; i++) {
        outputKeys.add(
            formulas.quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", probeRng).outputKey());
      }
      int recipeRow = 1;
      try (var psInfo = conn.prepareStatement("INSERT INTO ItemDisassemblyInfo VALUES(?,?,?)");
          var psOut = conn.prepareStatement(
              "INSERT INTO DisassemblyOutput VALUES(?,'ItemDisassemblyInfo',?,'0',?,'(2,2)')")) {
        for (String key : outputKeys) {
          psInfo.setInt(1, recipeRow);
          psInfo.setString(2, key);
          psInfo.setString(3, "ItemDisassemblyInfo.xml");
          psInfo.executeUpdate();
          psOut.setInt(1, recipeRow);
          psOut.setString(2, Integer.toString(recipeRow));
          psOut.setString(3, SHARD);
          psOut.executeUpdate();
          recipeRow++;
        }
      }
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
          + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
          + "character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity("
          + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
          + "item_uid INTEGER NOT NULL,level INTEGER NOT NULL,misses INTEGER NOT NULL)");
      sql.execute("CREATE TABLE IF NOT EXISTS p3_dye("
          + "instance INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
          + "color INTEGER NOT NULL)");
      EnchantService.ensureSchema(conn);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2),
            primary_socket_shape_id TEXT NOT NULL DEFAULT '',
            secondary_socket_shape_id TEXT NOT NULL DEFAULT '',
            primary_jewel_id TEXT NOT NULL DEFAULT '',
            secondary_jewel_id TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_row_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0,
            attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_row_id, piece_slot))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_base_status_state (
            character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,
            base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0,
            increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0,
            block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, instance_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_dice_reforge_state (
            character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,
            option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL,
            reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, instance_id, option_slot))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS pending_reidentify_options (
            character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,
            options_json TEXT NOT NULL, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, instance_id))
          """);
      sql.execute("UPDATE item_serial_seq SET next_serial=900000 WHERE id=1");
    }
  }

  private static List<DisassembleService.Slot> seedGearBatch(
      Database db, int startSlot, int count, long startSerial, String expireTime) throws SQLException {
    var slots = new ArrayList<DisassembleService.Slot>(count);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO character_inventory(
              character_id,slot_key,slot_index,item_serial,item_serial_hi,
              item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
            VALUES(1,?,?,?,0,?,1,'RARE',100.0,1,0,9,?,0)
            """)) {
      for (int i = 0; i < count; i++) {
        int slot = startSlot + i;
        ps.setInt(1, slot);
        ps.setInt(2, slot);
        ps.setLong(3, startSerial + i);
        ps.setString(4, GEAR);
        ps.setString(5, expireTime);
        ps.executeUpdate();
        slots.add(new DisassembleService.Slot(0, slot));
      }
    }
    return List.copyOf(slots);
  }

  private static void seedRichAttributes(Database db, long itemId, long uid) throws SQLException {
    exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
        + "VALUES(" + itemId + ",'STATUS','AttackPower',188.0,'ROLL')");
    exec(db, "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) "
        + "VALUES(" + itemId + ",1,4)");
    exec(db, "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) "
        + "VALUES(" + itemId + "," + uid + ",9,4)");
    exec(db, """
        INSERT INTO character_item_enchants(
          character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        VALUES(1,%d,0,'ENC_ATK_01','Scroll_Atk_01','RARE','AttackPower','PLUS',42.5,0.0,0,1700000001)
        """.formatted(itemId));
    exec(db, """
        INSERT INTO p12_item_jewel_sockets(
          character_id,item_row_id,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
        VALUES(1,%d,2,'SHAPE_RED','SHAPE_BLUE','','',1700000100)
        """.formatted(itemId));
  }

  private static byte[] encodeGearAt(Database db, int tab, int slot) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT id,item_row_id,option_choice FROM character_inventory "
                + "WHERE character_id=1 AND tab=? AND slot_index=?")) {
      ps.setInt(1, tab);
      ps.setInt(2, slot);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "缺少装备槽位 tab=" + tab + " slot=" + slot);
        var row = new FeatureDb.InvRow(
            rs.getLong(1), slot, tab, rs.getLong(2), GEAR, 1, false, rs.getString(3));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(conn, row, 1));
      }
    }
  }

  private static long materialCount(Database db, String itemId) throws SQLException {
    return scalar(db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?",
        OWNER, itemId);
  }

  private static void requireBalancedJournal(Database db) throws SQLException {
    long unbalanced = scalar(db, """
        SELECT count(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING SUM(delta_amount)<>0 OR count(*)<>2
        )
        """);
    require(unbalanced == 0, "双录账本存在不平衡分录");
  }

  private static long itemIdAt(Database db, int tab, int slot) throws SQLException {
    return scalar(db,
        "SELECT id FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?", tab, slot);
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "标量查询无返回行: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "拒绝消息不符: " + expected.getMessage());
      return;
    }
    throw new AssertionError("预期应抛出包含如下文本的 IllegalArgumentException: " + expectedSubstring);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
