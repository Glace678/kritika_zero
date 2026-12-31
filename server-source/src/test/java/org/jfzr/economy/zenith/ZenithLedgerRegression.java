/* 【模块职责】验证真实交易、拍卖、点券和出售入口能提交且能在末端失败时完整还原。
 * 【上游入口与下游输出】从 LedgerFixture 新库发 P12/P9 二进制请求，独立读取主角色、库存、托管与复式账。
 * 【线程模型与不变量】并发买家只有一人获胜；负对照故意拒绝最后一条写入，不以回包成功代替业务核对。
 * 【安全修改指南（供人类与轻量 AI 阅读）】使用 tools/zenith_ledger_verify.py；只允许临时合成库存。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.LedgerFixture.ints;
import static org.jfzr.economy.zenith.LedgerFixture.sale;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.AttachmentSpec;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.concurrent.Future;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12InventoryTransformService;

public final class ZenithLedgerRegression {
  private static final String JOURNAL = "SELECT count(*) FROM economy_double_entry_journal";

  private ZenithLedgerRegression() {}

  public static void main(String[] args) throws Exception {
    try (var fx = new LedgerFixture()) {
      if (args.length == 2 && "--ordinary-stock-grants".equals(args[0])) {
        inventoryGrant(fx, args[1]);
        System.out.println("PASS stock-grant " + args[1] + " checks=" + fx.checks());
        return;
      }
      if (args.length == 1 && "--ordinary-auction".equals(args[0])) {
        ordinarySingleListing(fx);
        System.out.println("PASS ordinary market router and SQLite checks=" + fx.checks());
        return;
      }
      fx.check(P12StockSaveBridge.isEnabled(), "stock bridge disabled by default");
      firstRollback(fx);
      trade(fx);
      fallbackTradabilityAndDiaLedger(fx);
      cash(fx);
      cashOrphanSellerExpiry(fx);
      concurrentBuy(fx);
      saleAndFood(fx);
      auctions(fx);
      enhancement(fx);
      ordinaryMail(fx);
      stageClear(fx);
      batchQuestCompletionAndRollbacks(fx);
      tradeWireConfirmVersion(fx);
      immutable(fx);
      bettingAndJewelLedger(fx);
      fx.audit();
      int metadataChecks = fallbackMetadataMigration();
      int exchangeChecks = cashExchangePartialExpiryAndAtomicity();
      int hardeningChecks = P12ShopHardeningRegression.verifyAll();
      int cashStorageChecks = cashShopAndStorageLedger();
      int nonSoloChecks = nonSoloFourModulesAndLedgerGaps();
      System.out.printf("{\"assertions\":%d,\"journalRows\":%d,\"source\":\"isolated_p9_p12\"}%n",
          fx.checks() + metadataChecks + exchangeChecks + hardeningChecks + cashStorageChecks + nonSoloChecks,

      int nonSoloGuildChecks = nonSoloGuildCreationLedger();
      System.out.printf("{\"assertions\":%d,\"journalRows\":%d,\"source\":\"isolated_p9_p12\"}%n",
          fx.checks() + metadataChecks + exchangeChecks + hardeningChecks + cashStorageChecks + nonSoloGuildChecks,

      int liveTradeChecks = liveTradeZenithLedger();
      System.out.printf("{\"assertions\":%d,\"journalRows\":%d,\"source\":\"isolated_p9_p12\"}%n",
          fx.checks() + metadataChecks + exchangeChecks + hardeningChecks
              + cashStorageChecks + liveTradeChecks,
          fx.value(JOURNAL));
    }
  }

  private static void inventoryGrant(LedgerFixture fx, String scenario) throws Exception {
    var owner = new P12WaveStateDao(fx.db);
    if ("default-router".equals(scenario)) {
      fx.dispatch(fx.alice, org.jfzr.feature.P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0]);
      fx.wallet(1, 999_750, 10_000);
      fx.dispatch(fx.alice, org.jfzr.feature.P12InventoryTransformService.OP_SHOP_ADOPT_PET, ints(47));
      fx.wallet(1, 999_250, 10_000);
      fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1 AND equipped=0 AND tab=0 "
          + "AND item_id IN ('Jewel_Tier_1','P12_Pet_47')") == 2, "response did not match real inventory");
      fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6") == 4, "adopt pet double-entry ledger missing");
      fx.audit();
    } else if ("literal-separators".equals(scenario)) {
      long unrelated = fx.insert(1, 0, 9, 6041, 3, 1);
      fx.exec("UPDATE character_inventory SET item_id='JewelXTierYBadge' WHERE id=?", unrelated);
      var first = P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1);
      fx.check(first.applied() && first.primaryId() != 6041, "non-jewel was overwritten by LIKE wildcards");
      var next = P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1);
      fx.check(next.applied() && first.primaryId() == next.primaryId() && next.secondaryValue() == 2,
        "wrong real UID");
      fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE id=? AND item_id='JewelXTierYBadge' "
          + "AND enhance_level=0", unrelated) == 1, "unrelated record changed");
      fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE item_id='Jewel_Tier_2' AND tab=0 "
          + "AND enhance_level=1") == 1, "original grade progression changed");
      fx.wallet(1, 999_500, 10_000);
    } else if ("required-tab".equals(scenario)) {
      var item = P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1);
      fx.check(item.applied() && fx.value("SELECT tab FROM character_inventory WHERE item_id='Jewel_Tier_1'") == 0,
          "primary tab without a schema default was not written");
      fx.wallet(1, 999_750, 10_000);
    } else if ("ignored-writes".equals(scenario)) {
      ignoredInventoryWrites(fx, owner);
    } else if ("disabled".equals(scenario)) {
      var item = P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1);
      fx.check(item.outcome() == P12StockSaveBridge.Outcome.NOT_APPLICABLE, "explicit opt-out ignored");
      fx.wallet(1, 1_000_000, 10_000);
    } else {
      throw new IllegalArgumentException("Unknown stock-grant scenario " + scenario);
    }
    fx.wallet(2, 1_000_000, 10_000);
  }

  private static void ignoredInventoryWrites(LedgerFixture fx, P12WaveStateDao owner) throws Exception {
    long jewel = fx.insert(1, 0, 9, 6041, 3, 1);
    fx.exec("UPDATE character_inventory SET item_id='Jewel_Tier_1' WHERE id=?", jewel);
    fx.exec("CREATE TRIGGER hold_item BEFORE UPDATE OF enhance_level ON character_inventory "
        + "BEGIN SELECT RAISE(IGNORE); END");
    fx.check(P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1).rejected(), "unapplied upgrade reported success");
    fx.wallet(1, 1_000_000, 10_000);
    fx.exec("DROP TRIGGER hold_item");
    fx.exec("CREATE TRIGGER hold_pet BEFORE INSERT ON character_inventory BEGIN SELECT RAISE(IGNORE); END");
    fx.check(P12StockSaveBridge.adoptPetFromShopAtomic(owner, 1, 47).rejected(),
        "unapplied grant reported success");
    fx.wallet(1, 1_000_000, 10_000);
    fx.exec("DROP TRIGGER hold_pet");
    fx.exec("CREATE TRIGGER hold_progress BEFORE INSERT ON p12_progression_state BEGIN SELECT RAISE(IGNORE); END");
    fx.check(P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1).rejected(),
        "unapplied progression reported success");
    fx.wallet(1, 1_000_000, 10_000);
    fx.exec("DROP TRIGGER hold_progress");
    fx.check(P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1).primaryId() == 6041,
        "retry did not preserve UID");
    fx.check(fx.value("SELECT level_value FROM p12_progression_state WHERE state_key='jewel_upgrade_count'") == 1,
        "rejected action changed the upgrade counter");
    fx.wallet(1, 999_750, 10_000);
  }

  private static void ordinarySingleListing(LedgerFixture fx) throws Exception {
    fx.insert(1, 0, 9, 6041, 3, 1);
    fx.check(fx.market(fx.marketA, 0x7373, "item", 0, 9, 1000L, 0, 1) == 0, "gear listed");
    long id = fx.value("SELECT listing_id FROM auction_listings WHERE item_uid=6041 AND status='ACTIVE'");
    long visible = -1_000_000_000L - id;
    fx.check(fx.market(fx.marketB, 0x3356, visible, 1) == 0, "visible single item bought");
    fx.wallet(1, 1_000_950, 10_000);
    fx.wallet(2, 999_000, 10_000);
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=6041") == 2,
        "original gear moved exactly once");
    fx.check(fx.value("SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=?", id) == 50,
        "normal shop price and fee preserved");

    fx.check(fx.market(fx.marketB, 0x3356, visible, 1) != 0, "ordinary duplicate buy stays sold");
    fx.wallet(1, 1_000_950, 10_000);
    fx.wallet(2, 999_000, 10_000);

    fx.insert(1, 0, 10, 6042, 3, 1);
    fx.check(fx.market(fx.marketA, 0x7373, "item", 0, 10, 800L, 0, 1) == 0, "second gear listed");
    long second = fx.value("SELECT listing_id FROM auction_listings WHERE item_uid=6042");
    fx.check(fx.market(fx.marketA, 0x9E6C, -1_000_000_000L - second) == 0, "visible gear withdrawn");
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=6042") == 1,
        "withdrawn gear restored");
    fx.insert(1, 3, 8, 6043, 1, 4);
    fx.check(fx.market(fx.marketA, 0x7373, "material", 3, 8, 75L, 0, 3) == 0,
        "old material listing remains active");
    long legacy = fx.value("SELECT oid FROM p9_trades WHERE qty=3");
    fx.check(fx.market(fx.marketB, 0x3356, -legacy, 2) == 0, "old partial material purchase");
    fx.check(fx.value("SELECT qty FROM p9_trades WHERE oid=?", legacy) == 1, "one unit stays listed");
    fx.check(fx.market(fx.marketA, 0x9E6C, -legacy) == 0, "final material unit withdrawn");
    fx.check(fx.value("SELECT count(*) FROM pragma_foreign_key_check") == 0, "clean foreign keys");
  }

  private static void firstRollback(LedgerFixture fx) throws Exception {
    try (var tx = new WriteTxn(fx.observer)) {
      var ledger = new UnifiedGameLedgerRepository(fx.observer, 0xFA1F, "rollback");
      ledger.grant(1, "shop", "GOLD", 0L, 100, 100);
      tx.rollback();
    }
    fx.check(!StockIdentity.table(fx.observer, "economy_double_entry_journal"), "first DDL rollback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      fx.check(!P12StockSaveBridge.isEnabled(), "legacy switch");
      fx.check(!UnifiedGameLedgerRepository.enabled(), "ledger switch");
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
  }

  private static void trade(LedgerFixture fx) throws Exception {
    for (int slot = 0; slot < 32; slot++) {
      fx.insert(1, 0, slot, (1L << 32) + slot + 1, 3, 1);
      fx.insert(2, 0, slot, (2L << 32) + slot + 1, 3, 1);
    }
    fx.insert(1, 1, 0, 901, 2, 5);
    fx.insert(2, 1, 0, 902, 2, 2);
    fx.dispatch(fx.alice, 0xFDC8, RoleListBuilder.wstr("LedgerBob"));
    fx.dispatch(fx.bob, 0xA631, ints(0));
    fx.dispatch(fx.alice, 0x7FAB, ints(0, 0, 31, 1));
    fx.dispatch(fx.bob, 0x7FAB, ints(0, 0, 31, 1));
    fx.dispatch(fx.alice, 0x7FAB, ints(1, 1, 0, 5));
    fx.dispatch(fx.bob, 0x7FAB, ints(1, 1, 0, 2));
    fx.dispatch(fx.alice, 0x410E, ints(90, 100));
    fx.dispatch(fx.bob, 0x410E, ints(40, 20));
    String tradeId = P12SocialService.currentTrade(1).tradeId();
    int ver = fallbackOfferVersion(tradeId);
    rewindFallbackOfferUpdatedMs(tradeId, 5000L);
    fx.dispatch(fx.alice, 0xD57C, ints(ver));
    var before = P12SocialService.currentTrade(1);
    int lockedVer = fallbackOfferVersion(before.tradeId());
    fx.check(fx.value("SELECT count(*) FROM p12_trade_escrow WHERE trade_id=? AND state='LOCKED' "
        + "AND dia_a=100 AND dia_b=20", before.tradeId()) == 1, "locked dia persisted");
    fx.check(fx.result(fx.alice, 0x5005, ints(lockedVer)) != 0, "same-party approval");
    fx.check(fx.result(fx.bob, 0x5005, ints(lockedVer)) == 0, "valid second approval");
    fx.check(fx.value("SELECT count(*) FROM p12_trade_escrow WHERE trade_id=? AND state='COMMITTED' "
        + "AND dia_a=20 AND dia_b=100", before.tradeId()) == 1, "committed dia persisted");
    fx.wallet(1, 999950, 9919);
    fx.wallet(2, 1000050, 10075);
    fx.check(fx.value("SELECT count(*) FROM character_inventory") == 66, "full inventories preserved");
    fx.check(fx.value("""
        SELECT count(*) FROM character_inventory
        WHERE tab=0 AND slot_index=31 AND character_id+item_serial_hi=3 AND item_serial=32
        """) == 2, "slot swap retained both high words");
    StockIdentity.assertStack(fx.observer, 2, 901, "Potion", 5);
    StockIdentity.assertStack(fx.observer, 1, 902, "Potion", 2);
    fx.check(fx.value("SELECT balance FROM economy_system_account WHERE account='system:trade_fee'") == 6,
        "both fee legs");
    fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0x5005") == 26, "two wallets and four stacks");
    replay(fx, before);
  }

  private static void replay(LedgerFixture fx, P12SocialService.TradeEscrowState before) throws Exception {
    var dao = new P12WaveStateDao(fx.db, P12WaveRouter.batchEngineFor(fx.db));
    var after = new P12SocialService.TradeEscrowState(
        before.tradeId(), 1, 2, before.targetName(), 40, 20, 90, 100,
        before.itemsB(), before.itemsA(), "COMMITTED");
    var outcome = P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after,
        TradeJournal.ids(after.itemsA()), TradeJournal.ids(after.itemsB()));
    fx.check(outcome == P12StockSaveBridge.Outcome.REJECTED, "replay must reject");
    fx.wallet(1, 999950, 9919);
    fx.wallet(2, 1000050, 10075);
    fx.check(fx.value(JOURNAL) == 26, "no ledger drift");
  }

  private static int fallbackMetadataMigration() throws Exception {
    try (var fx = new LedgerFixture()) {
      fx.exec("""
          CREATE TABLE IF NOT EXISTS character_item_enchants (
            id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
            inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,
            enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL,
            applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            socket_count INTEGER NOT NULL DEFAULT 0, primary_socket_shape_id TEXT NOT NULL DEFAULT '',
            secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '',
            secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_row_id))
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_row_id))
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0,
            attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_row_id, piece_slot))
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS p12_base_status_state (
            character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,
            base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0,
            increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0,
            block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, instance_id))
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS p12_dice_reforge_state (
            character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,
            option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL,
            reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, instance_id, option_slot))
          """);
      fx.exec("""
          CREATE TABLE IF NOT EXISTS p12_equipment_given_name (
            character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL,
            given_name TEXT NOT NULL, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_serial))
          """);
      long gearRow = fx.insert(1, 5, 2, 9201L, 3, 1);
      fx.check(gearRow != 9201L, "fallback metadata test requires gearRow != item_serial");
      fx.exec("INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES (?,1,4)", gearRow);
      fx.exec("INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,scroll_item_id,applied_at) "
          + "VALUES (1,?,0,'ENCH_ATK_1','SCROLL_1',1000)", gearRow);
      fx.exec("INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,primary_socket_shape_id,"
          + "secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at) "
          + "VALUES (1,?,2,'CIRCLE','STAR','J_RED','J_BLUE',1000)", gearRow);
      fx.exec("INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) VALUES (1,?,5,1000)",
          gearRow);
      fx.exec("INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,attempt_count,updated_at) "
          + "VALUES (1,?,0,1,3,1000),(1,?,1,1,2,1000)", gearRow, gearRow);
      fx.exec("INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,current_value,"
          + "increase_steps,override_count,block_expiration_ms,updated_at) VALUES (1,?,'ATK_BASE',125.5,3,1,0,1000)",
          gearRow);
      fx.exec("INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,event_option_id,"
          + "reforge_count,updated_at) VALUES (1,?,0,'EVT_OPT_CRIT_DMG',3,1001),(1,?,1,'EVT_OPT_ATK_SPEED',5,1002)",
          gearRow, gearRow);
      fx.exec("INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
          + "VALUES (1,9201,'Excalibur',1003)");
      long goldA0 = fx.value("SELECT gold FROM game_character WHERE id=1");
      long goldB0 = fx.value("SELECT gold FROM game_character WHERE id=2");
      long invCount0 = fx.value("SELECT count(*) FROM character_inventory");
      fx.dispatch(fx.alice, 0xFDC8, RoleListBuilder.wstr("LedgerBob"));
      fx.dispatch(fx.bob, 0xA631, ints(0));
      fx.dispatch(fx.alice, 0x7FAB, ints(0, 5, 2, 1));
      fx.dispatch(fx.bob, 0x410E, ints(250, 0));
      String metaTid = P12SocialService.currentTrade(1).tradeId();
      int metaVer = fallbackOfferVersion(metaTid);
      rewindFallbackOfferUpdatedMs(metaTid, 5000L);
      fx.dispatch(fx.alice, 0xD57C, ints(metaVer));
      int metaLockedVer = fallbackOfferVersion(metaTid);
      fx.check(fx.result(fx.bob, 0x5005, ints(metaLockedVer)) == 0, "fallback metadata trade committed");
      fx.check(fx.value("SELECT character_id FROM character_inventory WHERE id=?", gearRow) == 2L,
          "gear row moved to buyer");
      fx.check(fx.value("SELECT count(*) FROM character_inventory") == invCount0, "inventory count conserved");
      fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == goldA0 + 250L
          && fx.value("SELECT gold FROM game_character WHERE id=2") == goldB0 - 250L, "gold conserved");
      String[][] checks = {
          {"solo_enhance_blessing", "instance_id", "1"},
          {"character_item_enchants", "inventory_id", "1"},
          {"p12_item_jewel_sockets", "item_row_id", "1"},
          {"p12_item_star_engrave", "item_row_id", "1"},
          {"p12_item_star_engrave_pieces", "item_row_id", "2"},
          {"p12_base_status_state", "instance_id", "1"},
          {"p12_dice_reforge_state", "instance_id", "2"},
      };
      for (String[] c : checks) {
        long buyerRows = fx.value("SELECT count(*) FROM " + c[0] + " WHERE " + c[1] + "=? AND character_id=2", gearRow);
        long sellerRows = fx.value("SELECT count(*) FROM " + c[0] + " WHERE " + c[1] + "=? AND character_id=1", gearRow);
        fx.check(buyerRows == Long.parseLong(c[2]) && sellerRows == 0L,
            "metadata migrated for " + c[0] + " buyer=" + buyerRows + " seller=" + sellerRows);
      }
      fx.check(fx.value("SELECT count(*) FROM p12_dice_reforge_state WHERE instance_id=? AND character_id=2 "
          + "AND ((option_slot=0 AND event_option_id='EVT_OPT_CRIT_DMG' AND reforge_count=3 AND updated_at=1001) "
          + "OR (option_slot=1 AND event_option_id='EVT_OPT_ATK_SPEED' AND reforge_count=5 AND updated_at=1002))",
          gearRow) == 2L, "p12_dice_reforge_state exact values preserved on fallback transfer");
      fx.check(fx.value("SELECT count(*) FROM p12_equipment_given_name WHERE character_id=2 "
          + "AND item_serial=9201 AND given_name='Excalibur' AND updated_at=1003") == 1L
          && fx.value("SELECT count(*) FROM p12_equipment_given_name WHERE character_id=1 "
          + "AND item_serial=9201") == 0L,
          "p12_equipment_given_name migrated by item_serial with zero seller orphan");
      fx.audit();
      return fx.checks();
    }
  }

  private static void fallbackTradabilityAndDiaLedger(LedgerFixture fx) throws Exception {
    fx.exec("""
        INSERT INTO ItemInfo(row_id,Id,InventoryTab,BindType) VALUES
          (14,'Bound_Sword_01','EQUIPMENT_TAB','BIND_ON_PICKUP'),
          (16,'Quest_Key_01','QUEST_TAB','NONE')
        """);
    fx.insert(1, 5, 0, 9101, 14, 1);
    fx.insert(1, 2, 0, 9102, 16, 1);
    long timedRow = fx.insert(1, 5, 1, 9103, 3, 1);
    fx.exec("UPDATE character_inventory SET expire_time='2027-01-01 00:00:00' WHERE id=?", timedRow);

    long goldA0 = fx.value("SELECT gold FROM game_character WHERE id=1");
    long goldB0 = fx.value("SELECT gold FROM game_character WHERE id=2");
    long diaA0 = fx.value("SELECT dia FROM game_character WHERE id=1");
    long diaB0 = fx.value("SELECT dia FROM game_character WHERE id=2");
    var dao = new P12WaveStateDao(fx.db, P12WaveRouter.batchEngineFor(fx.db));
    int[][] blocked = {{5, 0, 9101}, {2, 0, 9102}, {5, 1, 9103}};
    for (int[] spec : blocked) {
      fx.check(P12StockSaveBridge.resolveStockItemUidBySlot(dao, 1, spec[0], spec[1]) == -1L,
          "findSlotUid rejects prohibited uid=" + spec[2]);
      fx.dispatch(fx.alice, 0xFDC8, RoleListBuilder.wstr("LedgerBob"));
      fx.dispatch(fx.bob, 0xA631, ints(0));
      fx.dispatch(fx.alice, 0x7FAB, ints(0, spec[0], spec[1], 1));
      fx.check(P12SocialService.currentTrade(1).itemsA().isEmpty(),
          "fallback putItem did not escrow prohibited uid=" + spec[2]);
      String blockedTid = P12SocialService.currentTrade(1).tradeId();
      int blockedVer = fallbackOfferVersion(blockedTid);
      fx.dispatch(fx.alice, 0xD57C, ints(blockedVer));
      int blockedLockedVer = fallbackOfferVersion(blockedTid);
      fx.check(fx.result(fx.bob, 0x5005, ints(blockedLockedVer)) != 0,
          "fallback commit rejected empty trade after blocked uid=" + spec[2]);
      String directId = "direct-blocked-" + spec[2];
      var before = new P12SocialService.TradeEscrowState(directId, 1, 2, "LedgerBob",
          50, 20, 10, 0, Set.of((long) spec[2]), Set.of(), "LOCKED");
      var after = new P12SocialService.TradeEscrowState(directId, 1, 2, "LedgerBob",
          10, 0, 50, 20, Set.of(), Set.of((long) spec[2]), "COMMITTED");
      dao.upsertTradeEscrow(directId, 1, 2, 50, 10, 20, 0, "" + spec[2], "", "LOCKED");
      fx.check(P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after, "", "" + spec[2])
          == P12StockSaveBridge.Outcome.REJECTED, "direct commit rejects prohibited uid=" + spec[2]);
    }
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=9101") == 1, "bound stays with 1");
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=9102") == 1, "quest stays with 1");
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=9103") == 1, "timed stays with 1");
    fx.wallet(1, goldA0, diaA0);
    fx.wallet(2, goldB0, diaB0);

    String tamperId = "tamper-dia-check";
    var lockedBefore = new P12SocialService.TradeEscrowState(tamperId, 1, 2, "LedgerBob",
        100, 80, 40, 20, Set.of(), Set.of(), "LOCKED");
    var lockedAfter = new P12SocialService.TradeEscrowState(tamperId, 1, 2, "LedgerBob",
        40, 20, 100, 80, Set.of(), Set.of(), "COMMITTED");
    dao.upsertTradeEscrow(tamperId, 1, 2, 100, 40, 80, 20, "", "", "LOCKED");
    fx.exec("UPDATE p12_trade_escrow SET dia_a=999 WHERE trade_id=?", tamperId);
    try {
      new TradeJournal(fx.observer, lockedBefore, lockedAfter, null);
      throw new AssertionError("TradeJournal must reject tampered dia_a");
    } catch (BusinessRejectionException expected) {
      fx.check("Offer not locked or changed".equals(expected.getMessage()), "tampered dia message");
    }
    fx.check(P12StockSaveBridge.commitBilateralTradeAtomic(dao, lockedBefore, lockedAfter, "", "")
        == P12StockSaveBridge.Outcome.REJECTED, "tampered dia commit rejected");
    fx.wallet(1, goldA0, diaA0);
    fx.wallet(2, goldB0, diaB0);
    verifyLegacyEscrowMigration(fx);
  }

  @SuppressWarnings("unchecked")
  private static void rewindFallbackOfferUpdatedMs(String tradeId, long ageMs) throws Exception {
    var field = Class.forName("org.jfzr.feature.TradeEscrowBook").getDeclaredField("OFFER_UPDATED_MS");
    field.setAccessible(true);
    ((java.util.Map<String, Long>) field.get(null)).put(tradeId, System.currentTimeMillis() - ageMs);
  }

  @SuppressWarnings("unchecked")
  private static int fallbackOfferVersion(String tradeId) throws Exception {
    var field = Class.forName("org.jfzr.feature.TradeEscrowBook").getDeclaredField("OFFER_VERSION");
    field.setAccessible(true);
    return ((java.util.Map<String, Integer>) field.get(null)).getOrDefault(tradeId, 0);
  }

  private static void verifyLegacyEscrowMigration(LedgerFixture fx) throws Exception {
    var legacyPath = Files.createTempDirectory("zenith-legacy-escrow-").resolve("legacy.db");
    try (var legacyDb = new Database(legacyPath.toString(), SoloBalance.VANILLA)) {
      try (var conn = legacyDb.open(); var st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE p12_trade_escrow (
              trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,
              gold_a INTEGER NOT NULL CHECK(gold_a >= 0), gold_b INTEGER NOT NULL CHECK(gold_b >= 0),
              items_a TEXT NOT NULL DEFAULT '', items_b TEXT NOT NULL DEFAULT '',
              state TEXT NOT NULL, updated_at INTEGER NOT NULL)
            """);
        st.execute("INSERT INTO p12_trade_escrow VALUES ('old-1',1,2,10,20,'','','LOCKED',1)");
      }
      var legacyDao = new P12WaveStateDao(legacyDb);
      fx.check("LOCKED".equals(legacyDao.loadTradeEscrowState("old-1")), "legacy row readable");
      legacyDao.upsertTradeEscrow("new-1", 1, 2, 30, 40, 50, 60, "", "", "LOCKED");
      try (var conn = legacyDb.open()) {
        legacyDao.ensureSchema(conn);
        fx.check(TradeModels.columnExists(conn, "p12_trade_escrow", "dia_a"), "dia_a migrated");
        fx.check(TradeModels.columnExists(conn, "p12_trade_escrow", "dia_b"), "dia_b migrated");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM p12_trade_escrow WHERE trade_id='old-1' AND dia_a=0 AND dia_b=0") == 1,
            "legacy row defaults to zero dia");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM p12_trade_escrow WHERE trade_id='new-1' AND dia_a=50 AND dia_b=60") == 1,
            "new row stores dia");
      }
    }
  }

  private static long register(LedgerFixture fx, int gold, int dia) {
    var reply = fx.dispatch(fx.alice, 0xBB33, ints(gold, dia, 24));
    return ((Number) reply.get("CashExchangeSerial")).longValue();
  }

  private static byte[] bid(long order, int gold, int dia) {
    return new PacketWriter().u64(order).u32(gold).u32(dia).toByteArray();
  }

  private static void cash(LedgerFixture fx) throws Exception {
    long order = register(fx, 10, 3);
    fx.check(order > 0, "integer order");
    fx.wallet(1, 999940, 9919);
    fx.check(fx.value("SELECT dia FROM economy_cash_escrow WHERE order_id=?", order) == 3,
        "float rounding must not raise 3 to 4");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 9, 3)) == 1, "wrong gold amount");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 10, 2)) == 1, "underpayment");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 10, 4)) == 1, "overpayment");
    fx.check(fx.result(fx.alice, 0xCB21, bid(order, 10, 3)) == 1, "self-buy");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 10, 3)) == 0, "matched quote");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 10, 3)) == 1, "replay");
    fx.wallet(1, 999940, 9922);
    fx.wallet(2, 1000060, 10072);
    long other = register(fx, 500, 7);
    byte[] withdraw = new PacketWriter().u64(other).toByteArray();
    fx.check(fx.result(fx.bob, 0x057A, withdraw) == 1, "wrong seller");
    fx.check(fx.result(fx.alice, 0x057A, withdraw) == 0, "refund");
    fx.check(fx.result(fx.alice, 0x057A, withdraw) == 1, "no duplicate refund");
    fx.check(fx.result(fx.alice, 0x057A, new byte[0]) == 1, "cannot default to order one");
    fx.check(fx.result(fx.alice, 0xBB33, ints(-3, 5, 24)) == 1, "negative registration");
    fx.check(fx.result(fx.alice, 0xBB33, ints(3, 0, 24)) == 1, "invalid zero quote");
    fx.wallet(1, 999940, 9922);
  }

  private static void cashOrphanSellerExpiry(LedgerFixture fx) throws Exception {
    fx.exec("INSERT INTO game_character(id,name,account_id,gold,dia) VALUES(4,'OrphanSeller',104,50000,1000)");
    var seller = new org.jfzr.session.Session("ledger-4", null, null);
    seller.account("OrphanSeller");
    seller.characterId(4);
    seller.playerSerial(504);
    var reply = fx.dispatch(seller, 0xBB33, ints(1200, 12, 24));
    long orderId = ((Number) reply.get("CashExchangeSerial")).longValue();
    fx.check(orderId > 0L, "orphan seller order created");
    fx.check(fx.value("SELECT count(*) FROM economy_cash_escrow WHERE order_id=? AND seller=4 AND gold=1200", orderId)
        == 1L, "cash escrow row created");
    long orphanBefore = fx.value(
        "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'");
    fx.exec("DELETE FROM game_character WHERE id=4");
    fx.exec("UPDATE p12_cash_exchange_meta SET expires_at=1 WHERE order_id=?", orderId);
    fx.dispatch(fx.alice, org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]);
    fx.check(fx.value("SELECT count(*) FROM p12_cash_exchange_order WHERE order_id=? AND status='EXPIRED'", orderId)
        == 1L, "orphan cash exchange order marked EXPIRED");
    fx.check(fx.value("SELECT count(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
        "economy_cash_escrow orphan row removed");
    String escrowAcct = "exchange:" + orderId;
    long escrowNet = fx.value("""
        SELECT coalesce(sum(CASE WHEN sink_account=? AND side=1 THEN delta_amount
          WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END),0)
        FROM economy_double_entry_journal
        """, escrowAcct, escrowAcct);
    fx.check(escrowNet == 0L, "exchange:<orderId> ledger position netted to zero");
    long orphanAfter = fx.value(
        "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'");
    fx.check(orphanAfter - orphanBefore == 1200L, "system:orphan_escrow credited with 1200 gold");
  }

  private static void concurrentBuy(LedgerFixture fx) throws Exception {
    long order = register(fx, 75, 5);
    var dao = new P12WaveStateDao(fx.db);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(4)) {
      var requests = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int i = 0; i < 4; i++) {
        String key = "buyer:" + i;
        requests.add(pool.submit(() -> {
          start.await();
          return P12StockSaveBridge.buyCashExchangeGoldAtomic(dao, 2, order, key, 5).applied();
        }));
      }
      start.countDown();
      int completed = 0;
      for (var request : requests) {
        if (request.get()) {
          completed++;
        }
      }
      fx.check(completed == 1, "concurrent buyers");
    }
    fx.wallet(1, 999865, 9927);
    fx.wallet(2, 1000135, 10067);
  }

  private static void saleAndFood(LedgerFixture fx) throws Exception {
    long entries = fx.value(JOURNAL);
    byte[] valid = sale(1, 0, 2, 1);
    fx.dispatch(fx.bob, 0xFA1F, Arrays.copyOf(valid, valid.length + 1));
    fx.dispatch(fx.bob, 0xFA1F, Arrays.copyOf(valid, 9));
    fx.dispatch(fx.bob, 0xFA1F, sale(1, 0, 1, 2));
    fx.dispatch(fx.bob, 0xFA1F, ints(0));
    fx.dispatch(fx.bob, 0xFA1F, sale(1, 0, -1, 1));
    fx.check(fx.value(JOURNAL) == entries, "malformed and ambiguous sales");
    fx.dispatch(fx.bob, 0xFA1F, valid);
    fx.wallet(2, 1000635, 10067);
    StockIdentity.assertStack(fx.observer, 2, 901, "Potion", 3);
    fx.check(fx.value(JOURNAL) == entries + 4, "sale legs");
    fx.insert(3, 0, 0, 901, 3, 1);
    fx.dispatch(fx.bob, 0xFA1F, valid);
    fx.check(fx.value(JOURNAL) == entries + 4, "conflicting uid owned by third character");
    fx.exec("DELETE FROM character_inventory WHERE character_id=3");
    fx.insert(1, 9, 2, 903, 5, 1);
    fx.check(fx.result(fx.alice, 0xC452, ints()) == 1, "absent food");
    fx.check(fx.result(fx.bob, 0xC452, RoleListBuilder.wstr(LedgerFixture.FOOD)) == 1, "wrong owner");
    long bobExpiredFood = fx.insert(2, 9, 2, 904, 5, 1);
    fx.exec("UPDATE character_inventory SET expire_time='2020-01-01 00:00:00' WHERE id=?", bobExpiredFood);
    fx.check(fx.result(fx.bob, 0xC452, RoleListBuilder.wstr(LedgerFixture.FOOD)) == 1, "expired food rejected");
    fx.check(fx.value("SELECT count(*) FROM p12_progression_state WHERE state_key='auto_pet_food' AND character_id=2") == 0,
        "expired food not persisted");
    fx.exec("UPDATE character_inventory SET expire_time='' WHERE id=?", bobExpiredFood);
    fx.check(fx.result(fx.bob, 0xC452, RoleListBuilder.wstr(LedgerFixture.FOOD)) == 0, "empty expire_time food allowed");
    fx.exec("DELETE FROM p12_progression_state WHERE state_key='auto_pet_food' AND character_id=2");
    fx.exec("UPDATE character_inventory SET expire_time='2099-12-31 23:59:59' WHERE id=?", bobExpiredFood);
    fx.check(fx.result(fx.bob, 0xC452, RoleListBuilder.wstr(LedgerFixture.FOOD)) == 0, "future expire_time food allowed");
    fx.exec("DELETE FROM p12_progression_state WHERE state_key='auto_pet_food' AND character_id=2");
    fx.exec("DELETE FROM character_inventory WHERE id=?", bobExpiredFood);
    fx.check(fx.result(fx.alice, 0xC452, RoleListBuilder.wstr("Blade")) == 1, "wrong class");
    fx.check(fx.result(fx.alice, 0xC452, RoleListBuilder.wstr(LedgerFixture.FOOD)) == 0, "owned food");
    fx.check(fx.value("""
        SELECT count(*) FROM p12_progression_state
        WHERE state_key='auto_pet_food' AND character_id=1 AND state_value=?
        """, LedgerFixture.FOOD) == 1, "food identity");
  }

  private static void auctions(LedgerFixture fx) throws Exception {
    fx.insert(1, 3, 8, 1042, 1, 8);
    fx.check(fx.market(fx.marketA, 0x7373, "ignore", 3, 8, 90L, 0, 5) == 0, "register stack slice");
    long order = fx.value("SELECT oid FROM p9_trades");
    long escrow = fx.value("SELECT item_uid FROM economy_auction_escrow WHERE oid=?", order);
    fx.check(escrow != 1042, "split has own identity");
    fx.check(fx.market(fx.marketA, 0x3356, -order, 1) == 1, "self purchase");
    fx.check(fx.market(fx.marketB, 0x9E6C, -order) == 1, "wrong owner cancellation");
    fx.check(fx.market(fx.marketB, 0x3356, -order, 2) == 0, "material purchase");
    fx.wallet(1, 1000036, 9927);
    fx.wallet(2, 1000455, 10067);
    fx.check(fx.value("SELECT balance FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'") == 9,
        "material auction 5% fee booked");
    fx.check(fx.value("SELECT qty FROM p9_trades WHERE oid=?", order) == 3, "remaining order");
    fx.check(fx.value("SELECT sum(stack_count) FROM character_inventory WHERE character_id=2 AND tab=3") == 2,
        "buyer receives stock");
    fx.check(fx.value("SELECT count(*) FROM p9_goods") == 0, "no shadow credits");
    fx.check(fx.market(fx.marketA, 0x9E6C, -order) == 0, "return remainder");
    fx.check(fx.market(fx.marketA, 0x9E6C, -order) == 1, "repeat withdrawal");
    StockIdentity.assertStack(fx.observer, 1, escrow, LedgerFixture.MATERIAL, 3);
    fx.check(fx.value("SELECT count(*) FROM economy_uid_split") == 2, "lineage for both splits");
    fx.check(fx.market(fx.marketA, 0x7373, "ignored", 3, 8, 75L, 0, 3) == 0, "whole listing");
    long entire = fx.value("SELECT oid FROM p9_trades");
    fx.check(fx.market(fx.marketB, 0x3356, -entire, 3) == 0, "whole sale");
    fx.check(fx.value("SELECT balance FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'") == 20,
        "cumulative material auction 5% fee booked");
    StockIdentity.assertStack(fx.observer, 2, 1042, LedgerFixture.MATERIAL, 3);
    fx.check(fx.value("SELECT sum(stack_count) FROM character_inventory WHERE item_row_id=1") == 8,
        "conserved units");
    fx.check(fx.value("SELECT count(*) FROM economy_auction_escrow") == 0, "no escrow after sale");
    fx.check(fx.value("SELECT count(*) FROM economy_uid_split") == 2, "whole UID unchanged");
  }

  private static void enhancement(LedgerFixture fx) throws Exception {
    long row = fx.value("SELECT id FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=0");
    fx.exec("UPDATE character_inventory SET enhance_level=14 WHERE id=?", row);
    fx.insert(1, 1, 20, 8005, 4, 19);
    var alwaysMiss = new java.util.Random(0) {
      @Override
      public double nextDouble() {
        return Math.nextDown(1.0);
      }
    };
    long prior = fx.value("SELECT gold FROM game_character WHERE id=1");
    var service = new EnhanceService(fx.db, alwaysMiss);
    for (int i = 1; i <= 18; i++) {
      var result = service.apply(1, 0, 0, 20, EnhanceService.MATERIAL);
      fx.check(result.level() == (i == 18 ? 15 : 14), "bounded level");
      fx.check(result.losses() == (i == 18 ? 0 : i), "full pity count");
      fx.check(result.item() == row && result.improved() == (i == 18), "same equipment");
      prior -= result.fee();
      fx.check(result.gold() == prior, "fee applied");
    }
    fx.check(fx.value("SELECT misses FROM economy_enhance_pity WHERE instance_id=?", row) == 0, "reset pity");
    fx.exec("INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES (6,'Event_Bind_ProtectScroll','CONSUME_TAB')");
    fx.exec("UPDATE character_inventory SET enhance_level=11 WHERE id=?", row);
    fx.exec("UPDATE solo_enhance_blessing SET misses=0 WHERE instance_id=?", row);
    fx.exec("UPDATE economy_enhance_pity SET level=11, misses=0 WHERE instance_id=?", row);
    fx.insert(1, 1, 40, 8006, 6, 2);
    fx.exec("UPDATE character_inventory SET stack_count=4 WHERE id=(SELECT id FROM character_inventory WHERE item_serial=8005)");
    var normalMiss = service.apply(1, 0, 0, 20, EnhanceService.MATERIAL);
    prior -= normalMiss.fee();
    var runeMiss = org.jfzr.game.EnhanceSync.applyWithRunes(
        fx.db, 1, 0, 0, 20, EnhanceService.MATERIAL, java.util.Map.of(40, 1), true, alwaysMiss, java.util.List.of());
    prior -= runeMiss.attempt().fee();
    fx.check(!runeMiss.attempt().improved() && runeMiss.attempt().losses() == 2
        && runeMiss.attempt().forecast() != null, "alternating rune protected fail keeps pity in sync");
    var followNormal = service.apply(1, 0, 0, 20, EnhanceService.MATERIAL);
    prior -= followNormal.fee();
    fx.check(!followNormal.improved() && followNormal.losses() == 3, "normal enhance continues without lock");
    StockIdentity.assertStack(fx.observer, 1, 8006, "Event_Bind_ProtectScroll", 2);
    fx.exec("""
        CREATE TRIGGER late_failure BEFORE INSERT ON economy_double_entry_journal
        WHEN NEW.reason_opcode=0xE61E AND NEW.pair_no=2 AND NEW.side=1
        BEGIN SELECT RAISE(ABORT,'expected late failure'); END
        """);
    long rows = fx.value(JOURNAL);
    try {
      service.apply(1, 0, 0, 20, EnhanceService.MATERIAL);
      throw new AssertionError("late failure did not abort");
    } catch (SQLException expected) {
      fx.check(expected.getMessage().contains("expected late failure"), "expected trigger");
    }
    fx.exec("DROP TRIGGER late_failure");
    fx.check(fx.value(JOURNAL) == rows && fx.value("SELECT gold FROM game_character WHERE id=1") == prior,
        "failed enhancement restored funds and journal");
    StockIdentity.assertStack(fx.observer, 1, 8005, EnhanceService.MATERIAL, 1);
  }

  private static void ordinaryMail(LedgerFixture fx) throws Exception {
    fx.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
    fx.exec("""
        CREATE TABLE IF NOT EXISTS track2_mail (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
          sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
          item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
          is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
          deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone)
        )
        """);
    var mail = new MailService(fx.db);
    mail.creditQuartz(1L, 100L);
    fx.insert(1, 1, 10, 7101, 2, 1);
    fx.insert(1, 1, 11, 7102, 2, 1);
    long totalGold0 = fx.value("SELECT sum(gold) FROM game_character WHERE id IN (1,2)");
    long totalDia0 = fx.value("SELECT sum(dia) FROM game_character WHERE id IN (1,2)");
    long totalQuartz0 = mail.getQuartz(1L) + mail.getQuartz(2L);
    long totalItems0 = fx.value("SELECT count(*) FROM character_inventory WHERE item_serial IN (7101,7102)");
    long pureGold = mail.sendMail(1L, "LedgerBob", "PureGold", "400g", 400L, 0L, 0L, List.of()).mailId();
    long goldItem = mail.sendMail(1L, "LedgerBob", "GoldItem", "400g+1i", 400L, 0L, 0L,
        List.of(new AttachmentSpec(1, 10, 1))).mailId();
    long goldCurr = mail.sendMail(1L, "LedgerBob", "GoldCurr", "400g+50d+30q", 400L, 50L, 30L, List.of()).mailId();
    long pureItem = mail.sendMail(1L, "LedgerBob", "PureItem", "0g+1i", 0L, 0L, 0L,
        List.of(new AttachmentSpec(1, 11, 1))).mailId();
    mail.claimDetailed(2L, pureGold);
    assertMailLedger(fx, 2L, pureGold, 2L, 4L, 0L);
    mail.claimDetailed(2L, goldItem);
    assertMailLedger(fx, 2L, goldItem, 2L, 8L, 0L);
    mail.claimDetailed(2L, goldCurr);
    assertMailLedger(fx, 2L, goldCurr, 2L, 8L, 0L);
    mail.claimDetailed(2L, pureItem);
    assertMailLedger(fx, 2L, pureItem, 2L, 4L, 0L);
    ordinaryMailLegacyEdgeCases(fx, mail);
    fx.check(fx.value("SELECT sum(gold) FROM game_character WHERE id IN (1,2)") == totalGold0, "mail gold conserved");
    fx.check(fx.value("SELECT sum(dia) FROM game_character WHERE id IN (1,2)") == totalDia0, "mail dia conserved");
    fx.check(mail.getQuartz(1L) + mail.getQuartz(2L) == totalQuartz0, "mail quartz conserved");
    fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE item_serial IN (7101,7102)")
        == totalItems0, "mail items conserved");
  }

  private static void ordinaryMailLegacyEdgeCases(LedgerFixture fx, MailService mail) throws Exception {
    fx.insert(1, 1, 12, 7103, 2, 1);
    fx.insert(1, 1, 13, 7104, 2, 1);
    long unbooked;
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      unbooked = mail.sendMail(1L, "LedgerBob", "LegacyMixed", "unbooked", 120L, 10L, 0L,
          List.of(new AttachmentSpec(1, 12, 1))).mailId();
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
    mail.claimDetailed(2L, unbooked);
    assertMailLedger(fx, 2L, unbooked, 0L, 0L, 0L);
    long booked = mail.sendMail(1L, "LedgerBob", "FallbackMixed", "booked", 120L, 10L, 0L,
        List.of(new AttachmentSpec(1, 13, 1))).mailId();
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      mail.claimDetailed(2L, booked);
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
    assertMailLedger(fx, 2L, booked, 2L, 12L, 0L);
  }

  private static void assertMailLedger(
      LedgerFixture fx, long recipient, long mailId, long txCount, long journalRows, long escrowNet)
      throws SQLException {
    String sendKey = "ordinary-mail:send:" + recipient + ":" + mailId;
    String claimKey = "ordinary-mail:claim:" + recipient + ":" + mailId;
    String escrow = "escrow:mail:" + recipient + ":" + mailId;
    fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE request_key IN (?,?)", sendKey, claimKey)
        == txCount, "mail tx count for " + mailId);
    fx.check(fx.value("""
        SELECT count(*) FROM economy_double_entry_journal j
        JOIN economy_ledger_tx t ON t.tx_id=j.tx_id WHERE t.request_key IN (?,?)
        """, sendKey, claimKey) == journalRows, "mail journal rows for " + mailId);
    fx.check(fx.value("""
        SELECT coalesce(sum(CASE WHEN sink_account=? AND side=1 THEN delta_amount
          WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END),0)
        FROM economy_double_entry_journal
        """, escrow, escrow) == escrowNet, "mail escrow balance for " + mailId);
  }

  private static void stageClear(LedgerFixture fx) throws Exception {
    long before = fx.value("SELECT gold FROM game_character WHERE id=1");
    long after = before + 250L;
    try (var tx = new WriteTxn(fx.observer)) {
      fx.exec("UPDATE game_character SET gold=? WHERE id=1", after);
      StageGoldJournal.recordClear(fx.observer, 1L, "zenith-stage-clear-1", before, after, 250L);
      tx.commit();
    }
    fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == after, "stage clear gold persisted");
    fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE request_key=? AND reason_opcode=0x3BBF",
        "stage:clear-gold:1:zenith-stage-clear-1") == 1, "stage clear ledger tx recorded");
    fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0x3BBF AND source_account='system:stage_clear'"
        + " AND sink_account='character:1' AND asset_type='GOLD'") == 2, "stage clear double-entry pair");
    try (var tx = new WriteTxn(fx.observer)) {
      StageGoldJournal.recordClear(fx.observer, 1L, "zenith-stage-clear-1", after, after + 250L, 250L);
      tx.commit();
      throw new AssertionError("duplicate stage clear request_key must reject");
    } catch (BusinessRejectionException expected) {
      fx.check("Duplicate settlement".equals(expected.getMessage()), "duplicate stage clear rejected");
    }
  }

  private static void batchQuestCompletionAndRollbacks(LedgerFixture fx) throws Exception {
    verifyBatchQuestMode(fx, SoloBalance.from(new Properties()), "solo");
    verifyBatchQuestMode(fx, SoloBalance.VANILLA, "non-solo");
  }

  private static void verifyBatchQuestMode(LedgerFixture fx, SoloBalance balance, String label)
      throws Exception {
    Path dir = Files.createTempDirectory("zenith-quest-batch-" + label + "-");
    Path dbPath = dir.resolve("quest.db");
    try (var db = new Database(dbPath.toString(), balance)) {
      seedQuestFixture(db);
      var runtime = new QuestRuntimeDao(db);

      // 1. 0xC752 batch completion records gold + fixed item with reason_opcode=0xC752
      var outcome = runtime.complete(101L, "Q_BATCH_LEDGER", "", true);
      fx.check(outcome.ok() && outcome.changed() && outcome.freshCompletionReceipt(),
          label + " batch quest must succeed");
      try (var conn = db.open()) {
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT gold FROM game_character WHERE id=101") == 800L,
            label + " batch quest gold mismatch");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101 AND item_id='quest_fixed_potion'")
            == 2L, label + " batch quest fixed item mismatch");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xC752") == 4L,
            label + " batch quest must write 4 balanced journal rows (gold + fixed item)");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xC752 AND asset_type='GOLD' AND side=1 AND delta_amount=300")
            == 1L, label + " batch quest gold leg mismatch");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xC752 AND asset_type='ITEM:quest_fixed_potion' AND side=1 AND delta_amount=2")
            == 1L, label + " batch quest fixed item leg mismatch");
        assertQuestJournalBalanced(fx, conn, label);
      }

      // 2. Replay does not re-grant or re-journal
      var replay = runtime.complete(101L, "Q_BATCH_LEDGER", "", true);
      fx.check(!replay.ok(), label + " batch quest replay must not succeed again");
      try (var conn = db.open()) {
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT gold FROM game_character WHERE id=101") == 800L,
            label + " batch quest replay mutated gold");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xC752") == 4L,
            label + " batch quest replay duplicated journal");
      }

      // 3. Negative control: gold > Integer.MAX_VALUE rolls back entire quest transaction
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 100L) + " WHERE id=101");
      }
      boolean overflowThrew = false;
      try {
        runtime.complete(101L, "Q_OVERFLOW_GOLD", "", true);
      } catch (IllegalStateException expected) {
        overflowThrew = expected.getCause() != null
            && String.valueOf(expected.getCause().getMessage()).contains("Quest gold exceeds native range");
      }
      fx.check(overflowThrew, label + " quest gold > Integer.MAX_VALUE must throw");
      try (var conn = db.open()) {
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT gold FROM game_character WHERE id=101") == Integer.MAX_VALUE - 100L,
            label + " overflow quest mutated gold");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM character_quest_history WHERE character_id=101 AND quest_id='Q_OVERFLOW_GOLD'")
            == 0L, label + " overflow quest leaked history");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xC752") == 4L,
            label + " overflow quest leaked journal");
      }

      // 4. Negative control: UPDATE game_character affects 0 rows (BEFORE UPDATE RAISE(IGNORE)) rolls back
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("UPDATE game_character SET gold=500 WHERE id=101");
        sql.execute("CREATE TRIGGER ignore_quest_gold_update BEFORE UPDATE OF gold ON game_character "
            + "BEGIN SELECT RAISE(IGNORE); END");
      }
      boolean disappearedThrew = false;
      try {
        runtime.complete(101L, "Q_DISAPPEARED_GOLD", "", true);
      } catch (IllegalStateException expected) {
        disappearedThrew = expected.getCause() != null
            && String.valueOf(expected.getCause().getMessage()).contains("Quest character disappeared");
      } finally {
        try (var conn = db.open(); var sql = conn.createStatement()) {
          sql.execute("DROP TRIGGER IF EXISTS ignore_quest_gold_update");
        }
      }
      fx.check(disappearedThrew, label + " 0-row gold update must throw Quest character disappeared");
      try (var conn = db.open()) {
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT gold FROM game_character WHERE id=101") == 500L,
            label + " 0-row gold update mutated gold");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM character_quest_history WHERE character_id=101 AND quest_id='Q_DISAPPEARED_GOLD'")
            == 0L, label + " 0-row gold update leaked history");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xC752") == 4L,
            label + " 0-row gold update leaked journal");
        assertQuestJournalBalanced(fx, conn, label);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("quest.db-wal"));
      Files.deleteIfExists(dir.resolve("quest.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void assertQuestJournalBalanced(
      LedgerFixture fx, java.sql.Connection conn, String label) throws SQLException {
    fx.check(UnifiedGameLedgerRepository.scalar(conn, """
        SELECT count(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no
          HAVING count(*)<>2 OR sum(delta_amount)<>0 OR sum(side)<>0
            OR count(DISTINCT asset_type)<>1 OR count(DISTINCT item_uid)<>1
            OR count(DISTINCT source_account)<>1 OR count(DISTINCT sink_account)<>1
        )
        """) == 0L, label + " quest journal unbalanced");
  }

  private static void seedQuestFixture(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, "
          + "EquipCategories TEXT)");
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, "
          + "EquipInfo_MaxDurability REAL, EquipInfo_EquipCategory TEXT)");
      sql.execute("CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      sql.execute("CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
          + "_parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INTEGER)");
      sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, "
          + "scope TEXT NOT NULL, code TEXT NOT NULL, name_cn TEXT NOT NULL, evidence TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
          + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
          + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
          + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,"
          + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
          + "tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
          + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT DEFAULT ''");
      sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT DEFAULT ''");
      sql.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, "
          + "category TEXT, level INTEGER, definition_xml TEXT, source TEXT DEFAULT 'test')");
      sql.execute("CREATE TABLE IF NOT EXISTS quest_reward_by_level(level INTEGER PRIMARY KEY, "
          + "exp INTEGER, gold INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_quest_reward_event(character_id INTEGER, "
          + "quest_id TEXT, event TEXT, cycle TEXT, selected_item TEXT DEFAULT '', "
          + "PRIMARY KEY(character_id, quest_id, event, cycle))");
      sql.execute("CREATE TABLE IF NOT EXISTS character_quest_counter(character_id INTEGER, "
          + "quest_id TEXT, kind TEXT, target TEXT, required_count INTEGER, remaining_count INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, "
          + "required_exp INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, "
          + "skill_points INTEGER, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER, event_key TEXT, "
          + "amount INTEGER, source TEXT, old_level INTEGER, new_level INTEGER, old_exp INTEGER, "
          + "new_exp INTEGER, old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier INTEGER, "
          + "PRIMARY KEY(character_id, event_key))");
      sql.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, "
          + "CashInventoryNumber INTEGER, src_file TEXT)");
      sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
      sql.execute("CREATE TABLE Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, "
          + "SkillType TEXT, SkillDetailInfo_SpToLearn TEXT, SkillDetailInfo_MinLevelToLearn INTEGER, "
          + "SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_MaxLevel INTEGER, "
          + "SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillDetailInfo_LimitedLevel INTEGER)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','1','HEAVYARMOR|GREATSWORD')");
      sql.execute("INSERT INTO ItemInfo VALUES"
          + "(1,'quest_fixed_potion','CONSUME',99,0,'COMMON',0.0,NULL)");
      sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
          + "(0,'ROLE','EQUIP','装备',''),(1,'ROLE','CONSUME','消耗','')");
      sql.execute("INSERT OR IGNORE INTO quest_reward_by_level VALUES(1,10,100),(5,20,100)");
      sql.execute("INSERT OR IGNORE INTO quest_category_zh VALUES('MAIN','主线'),('SIDE','支线')");
      sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(1,1000),(10,5000)");
      sql.execute("INSERT OR REPLACE INTO gameplay_setting(key,value) VALUES"
          + "('progression.max_level','70'),('quest.batch_main_level_gap','3')");
      sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR')");
      sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(1, 70)',1)");
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'quest-tester','x')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) "
          + "VALUES(101,1,0,'QuestHero',1,10,0,500)");
      sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(101,0)");

      String batchXml = """
          <Quest><CompleteReward>
            <Gold value="200"/>
            <ItemsToGive>
              <item type="pair"><key value="quest_fixed_potion"/><value value="2"/></item>
            </ItemsToGive>
          </CompleteReward></Quest>""";
      String goldOnlyXml = "<Quest><CompleteReward><Gold value=\"200\"/></CompleteReward></Quest>";
      for (String[] spec : new String[][] {
          {"Q_BATCH_LEDGER", batchXml},
          {"Q_OVERFLOW_GOLD", goldOnlyXml},
          {"Q_DISAPPEARED_GOLD", goldOnlyXml}
      }) {
        try (var insertRule = conn.prepareStatement(
            "INSERT INTO quest_rule_definition(quest_id,category,level,definition_xml) VALUES(?,'MAIN',5,?)")) {
          insertRule.setString(1, spec[0]);
          insertRule.setString(2, spec[1]);
          insertRule.executeUpdate();
        }
        try (var insertQuest = conn.prepareStatement(
            "INSERT INTO character_quest(character_id,quest_id,state,state_num,quest_type) "
                + "VALUES(101,?,'COMPLETABLE',1,'主线')")) {
          insertQuest.setString(1, spec[0]);
          insertQuest.executeUpdate();
        }
      }
    }
  }

  private static void tradeWireConfirmVersion(LedgerFixture fx) throws Exception {
    var chA = new EmbeddedChannel();
    var chB = new EmbeddedChannel();
    try {
      Session onlineAlice = new Session("wire-a", chA, null);
      onlineAlice.account("LedgerAlice");
      onlineAlice.characterId(1);
      Session onlineBob = new Session("wire-b", chB, null);
      onlineBob.account("LedgerBob");
      onlineBob.characterId(2);
      // 1. Default strict mode: 0-byte confirm rejected, 4-byte valid version allowed.
      for (int op : new int[] {0xD57C, 0x5005}) {
        fx.check(TradeWire.decode(fx.alice, new Packet(op, new byte[0])) == null,
            "local 0-byte confirm rejected by default");
        fx.check(TradeWire.decode(onlineAlice, LedgerFixture.signed(op, new byte[0])) == null,
            "online 0-byte confirm rejected by default");
        for (int ver : new int[] {0, 1, Integer.MAX_VALUE}) {
          byte[] payload = new PacketWriter().u32(ver).toByteArray();
          Packet okLocal = TradeWire.decode(fx.alice, new Packet(op, payload));
          fx.check(okLocal != null && okLocal.bodyLength() == 4, "local 4-byte confirm allowed ver=" + ver);
          Packet okOnline = TradeWire.decode(onlineAlice, LedgerFixture.signed(op, payload));
          fx.check(okOnline != null && okOnline.bodyLength() == 4, "online 4-byte confirm allowed ver=" + ver);
        }
        for (int badLen : new int[] {1, 2, 3, 5}) {
          fx.check(TradeWire.decode(fx.alice, new Packet(op, new byte[badLen])) == null,
              "local malformed confirm len=" + badLen + " rejected");
          fx.check(TradeWire.decode(onlineAlice, LedgerFixture.signed(op, new byte[badLen])) == null,
              "online malformed confirm len=" + badLen + " rejected");
        }
        for (long badVer : new long[] {0x8000_0000L, 0xFFFF_FFFFL}) {
          byte[] overflow = new PacketWriter().u32(badVer).toByteArray();
          fx.check(TradeWire.decode(fx.alice, new Packet(op, overflow)) == null,
              "local overflow version rejected");
          fx.check(TradeWire.decode(onlineAlice, LedgerFixture.signed(op, overflow)) == null,
              "online overflow version rejected");
        }
      }
      fx.check(TradeWire.decode(onlineAlice, LedgerFixture.signed(0x91E0, new byte[0])) != null,
          "0-byte cancel allowed");
      fx.check(TradeWire.decode(onlineAlice, LedgerFixture.signed(0x91E0, new byte[1])) == null,
          "1-byte cancel rejected");
      fx.check(TradeWire.decode(onlineAlice, LedgerFixture.signed(0x91E0, ints(1))) == null,
          "4-byte cancel rejected");

      var dao = new P12WaveStateDao(fx.db);
      var svc = new TradeTransactionService(fx.db);
      long goldA0 = fx.value("SELECT gold FROM game_character WHERE id=1");
      long goldB0 = fx.value("SELECT gold FROM game_character WHERE id=2");
      System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "0");
      try {
        var openRes = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
            LedgerFixture.signed(0xFDC8, RoleListBuilder.wstr("LedgerBob")), openRes);
        fx.check("LedgerBob".equals(openRes.get("Target")), "online beginTrade opened");
        var ansRes = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
            LedgerFixture.signed(0xA631, ints(0)), ansRes);
        fx.check(!Integer.valueOf(1).equals(ansRes.get("Result")), "online answerTrade accepted");
        var putRes = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
            LedgerFixture.signed(0x410E, ints(100, 0)), putRes);
        fx.check(Integer.valueOf(100).equals(putRes.get("Gold")), "online putGold escrowed");
        var active = svc.getActiveTradeForCharacter(1L);
        int ver = active.version();
        var zeroFirst = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
            LedgerFixture.signed(0xD57C, new byte[0]), zeroFirst);
        fx.check(Integer.valueOf(1).equals(zeroFirst.get("Result")),
            "online 0-byte firstConfirm rejected in default strict mode");
        fx.exec("UPDATE trade_sessions SET offer_updated_ms = offer_updated_ms - 1500 WHERE trade_id=?",
            active.tradeId());
        var staleFirst = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
            LedgerFixture.signed(0xD57C, ints(ver - 1)), staleFirst);
        fx.check(Integer.valueOf(1).equals(staleFirst.get("Result")), "online 4-byte stale firstConfirm rejected");
        fx.check("OPEN".equals(svc.getSession(active.tradeId()).status()), "session stays OPEN on stale version");
        var okFirst = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
            LedgerFixture.signed(0xD57C, ints(ver)), okFirst);
        fx.check("LedgerAlice".equals(okFirst.get("Confirmer")), "online 4-byte matching firstConfirm accepted");
        var staleSecond = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
            LedgerFixture.signed(0x5005, ints(ver)), staleSecond);
        fx.check(Integer.valueOf(1).equals(staleSecond.get("Result")), "online 4-byte stale secondConfirm rejected");
        var okSecond = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
            LedgerFixture.signed(0x5005, ints(ver + 1)), okSecond);
        fx.check(Integer.valueOf(0).equals(okSecond.get("Result")), "online 4-byte matching secondConfirm settled");
        fx.check("COMMITTED".equals(svc.getSession(active.tradeId()).status()), "online versioned trade committed");
        fx.check(fx.value("SELECT gold FROM game_character WHERE id=1") == goldA0 - 100L
            && fx.value("SELECT gold FROM game_character WHERE id=2") == goldB0 + 100L,
            "online versioned trade gold conserved");

        // 2. Controlled legacy compat mode: 0-byte allowed with non-zeroable 3000ms cooldown.
        System.setProperty(TradeTransactionService.ALLOW_LEGACY_ZERO_BYTE_CONFIRM_PROP, "true");
        for (int op : new int[] {0xD57C, 0x5005}) {
          Packet emptyLocal = TradeWire.decode(fx.alice, new Packet(op, new byte[0]));
          fx.check(emptyLocal != null && emptyLocal.bodyLength() == 0,
              "local 0-byte confirm allowed in compat mode");
          Packet emptyOnline = TradeWire.decode(onlineAlice, LedgerFixture.signed(op, new byte[0]));
          fx.check(emptyOnline != null && emptyOnline.bodyLength() == 0,
              "online 0-byte confirm allowed in compat mode");
          byte[] payload = new PacketWriter().u32(1).toByteArray();
          Packet okOnline = TradeWire.decode(onlineAlice, LedgerFixture.signed(op, payload));
          fx.check(okOnline != null && okOnline.bodyLength() == 4,
              "online 4-byte confirm still allowed in compat mode");
        }
        var openLegacy = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
            LedgerFixture.signed(0xFDC8, RoleListBuilder.wstr("LedgerBob")), openLegacy);
        var ansLegacy = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
            LedgerFixture.signed(0xA631, ints(0)), ansLegacy);
        var putLegacy = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
            LedgerFixture.signed(0x410E, ints(50, 0)), putLegacy);
        var legacyActive = svc.getActiveTradeForCharacter(1L);
        int legacyVer = legacyActive.version();
        fx.exec("UPDATE trade_sessions SET offer_updated_ms = ? WHERE trade_id=?",
            System.currentTimeMillis() - 1500L, legacyActive.tradeId());
        var cooledLegacy = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
            LedgerFixture.signed(0xD57C, new byte[0]), cooledLegacy);
        fx.check(Integer.valueOf(1).equals(cooledLegacy.get("Result")),
            "compat 0-byte confirm blocked during 3000ms non-zeroable cooldown");
        fx.check("OPEN".equals(svc.getSession(legacyActive.tradeId()).status()),
            "compat session stays OPEN during cooldown");
        fx.exec("UPDATE trade_sessions SET offer_updated_ms = ? WHERE trade_id=?",
            System.currentTimeMillis() - 3500L, legacyActive.tradeId());
        var staleCompat = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
            LedgerFixture.signed(0xD57C, ints(legacyVer - 1)), staleCompat);
        fx.check(Integer.valueOf(1).equals(staleCompat.get("Result")),
            "compat 4-byte stale version still rejected");
        var okLegacyFirst = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
            LedgerFixture.signed(0xD57C, new byte[0]), okLegacyFirst);
        fx.check("LedgerBob".equals(okLegacyFirst.get("Confirmer")),
            "compat 0-byte firstConfirm succeeds after 3000ms");
        var okLegacySecond = new HashMap<String, Object>();
        P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
            LedgerFixture.signed(0x5005, new byte[0]), okLegacySecond);
        fx.check(Integer.valueOf(0).equals(okLegacySecond.get("Result")),
            "compat 0-byte secondConfirm settles after 3000ms");
        fx.check("COMMITTED".equals(svc.getSession(legacyActive.tradeId()).status()),
            "compat trade committed");
      } finally {
        System.clearProperty(TradeTransactionService.ALLOW_LEGACY_ZERO_BYTE_CONFIRM_PROP);
        System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
      }
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void immutable(LedgerFixture fx) throws Exception {
    String[] rejected = {
        "DELETE FROM economy_double_entry_journal",
        "UPDATE economy_double_entry_journal SET balance_after=0",
        """
        INSERT OR REPLACE INTO economy_double_entry_journal
        SELECT tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,delta_amount,
               reason_opcode,balance_after+1,pair_no,side FROM economy_double_entry_journal LIMIT 1
        """,
        "UPDATE economy_ledger_tx SET timestamp_ms=0",
        "DELETE FROM economy_uid_split"
    };
    for (String sql : rejected) {
      try {
        fx.exec(sql);
        throw new AssertionError("mutable system records");
      } catch (SQLException expected) {
        fx.check(expected.getMessage().contains("Immutable economy record"),
            "immutability trigger: " + expected.getMessage());
      }
    }
    try (var tx = new WriteTxn(fx.observer)) {
      fx.exec("""
          INSERT INTO economy_double_entry_journal
          SELECT tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,delta_amount,
                 reason_opcode,balance_after,9999,side
          FROM economy_double_entry_journal WHERE side=-1 LIMIT 1
          """);
      tx.commit();
      throw new AssertionError("orphan entry committed");
    } catch (SQLException expected) {
      fx.check(expected.getMessage().contains("FOREIGN KEY"), "deferred credit/debit constraint");
    }
  }

  private static void bettingAndJewelLedger(LedgerFixture fx) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    try {
      bettingLedgerAndJewelAudit(fx);
      bettingLegacyNoRoundLedger(fx);
      bettingQuotaSerialAndConcurrent(fx);
      bettingCloseAndSettleRace(fx);
      bettingBigIntegerPayoutBoundaries(fx);
      bettingPartialFailureRollback(fx);
      bettingCrossPathOverdraftFallbackAndIdempotency(fx);
    } finally {
      if (prevStockSync == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      }
    }
  }

  private static void bettingLedgerAndJewelAudit(LedgerFixture parent) throws Exception {
    try (var fx = new LedgerFixture()) {
      var dao = new P12WaveStateDao(fx.db, P12WaveRouter.batchEngineFor(fx.db));
      long aliceGold0 = fx.value("SELECT gold FROM game_character WHERE id=1");
      long bobGold0 = fx.value("SELECT gold FROM game_character WHERE id=2");

      P12EconomyService.openBettingRound(dao, 301, System.currentTimeMillis() + 60_000L, 500);
      parent.check(fx.result(fx.alice, P12EconomyService.OP_BETTING_REQUEST, ints(1, 1000)) == 0, "alice bet");
      parent.check(fx.result(fx.bob, P12EconomyService.OP_BETTING_REQUEST, ints(2, 3000)) == 0, "bob bet");
      P12EconomyService.settleBettingRound(dao, 301, 1, "LedgerAlice");
      var rewardReply = fx.dispatch(fx.alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
      parent.check(Boolean.TRUE.equals(rewardReply.get("IsSucceeded")), "alice settled reward succeeded");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=1") == aliceGold0 - 1000L + 3800L,
          "alice betting payout exact");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=2") == bobGold0 - 3000L,
          "bob losing bet deducted");
      var jewel = P12StockSaveBridge.upgradeJewelItemAtomic(dao, 1);
      parent.check(jewel.applied(), "jewel upgrade committed");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=1") == aliceGold0 - 1000L + 3800L - 250L,
          "jewel upgrade deducted 250G");

      parent.check(fx.value(JOURNAL + " WHERE reason_opcode=?", P12EconomyService.OP_BETTING_REQUEST) == 4,
          "0x30A2 betting request double-entry pairs");
      parent.check(fx.value(JOURNAL + " WHERE reason_opcode=?", P12EconomyService.OP_BETTING_REWARD) == 2,
          "0xAB57 betting reward double-entry pair");
      parent.check(fx.value(JOURNAL + " WHERE reason_opcode=?", P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM)
          == 2, "0xCC18 jewel upgrade double-entry pair");
      fx.audit();
    }
  }

  private static void bettingLegacyNoRoundLedger(LedgerFixture parent) throws Exception {
    try (var fx = new LedgerFixture()) {
      var dao = new P12WaveStateDao(fx.db);
      var placed = P12StockSaveBridge.placeBettingStakeAtomic(dao, 1, 1, 1, 500L);
      parent.check(placed.applied(), "legacy no-round bet applied");
      var claimed = P12StockSaveBridge.claimBettingRewardAtomic(dao, 1);
      parent.check(claimed.applied(), "legacy no-round claim applied");
      fx.wallet(1, 1_000_000L, 10_000L);
      parent.check(fx.value(JOURNAL + " WHERE reason_opcode=?", P12EconomyService.OP_BETTING_REQUEST) == 2,
          "legacy bet ledger pair");
      parent.check(fx.value(JOURNAL + " WHERE reason_opcode=?", P12EconomyService.OP_BETTING_REWARD) == 2,
          "legacy claim ledger pair");
      parent.check(fx.value(JOURNAL + " WHERE sink_account='betting:round:1' AND side=1") == 1,
          "bridge stake credited betting:round:1");
      parent.check(fx.value(JOURNAL + " WHERE source_account='betting:round:1' AND side=-1") == 1,
          "bridge claim debited betting:round:1");
      parent.check(fx.value(JOURNAL + " WHERE source_account='system:betting' OR sink_account='system:betting'") == 0,
          "bridge betting no longer writes system:betting");
      parent.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE request_key=?",
          "bet:stake:1:" + placed.primaryId()) == 1,
          "bridge stake recorded deterministic request_key");
      parent.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE request_key=?",
          "bet:payout:ticket:" + claimed.primaryId()) == 1,
          "bridge claim recorded deterministic request_key");
      fx.audit();
    }
  }

  private static void bettingCrossPathOverdraftFallbackAndIdempotency(LedgerFixture parent) throws Exception {
    try (var fx = new LedgerFixture()) {
      var dao = new P12WaveStateDao(fx.db);
      long aliceGold0 = fx.value("SELECT gold FROM game_character WHERE id=1");
      long bobGold0 = fx.value("SELECT gold FROM game_character WHERE id=2");

      // 1. Bridge stake + Service payout cross-path double-entry conservation on betting:round:751
      P12EconomyService.openBettingRound(dao, 751, System.currentTimeMillis() + 60_000L, 0);
      var aliceBridge = P12StockSaveBridge.placeBettingStakeAtomic(dao, 1, 751, 1, 1000L);
      var bobBridge = P12StockSaveBridge.placeBettingStakeAtomic(dao, 2, 751, 2, 2000L);
      parent.check(aliceBridge.applied() && bobBridge.applied(), "bridge stakes committed for round 751");
      P12EconomyService.settleBettingRound(dao, 751, 1, "CrossPathAlice");
      var reward = fx.dispatch(fx.alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
      parent.check(Boolean.TRUE.equals(reward.get("IsSucceeded")), "service payout succeeded after bridge stakes");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=1") == aliceGold0 - 1000L + 3000L,
          "cross-path winner received full 3000 payout");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=2") == bobGold0 - 2000L,
          "cross-path loser reflects 2000 stake");
      parent.check(fx.value(JOURNAL + " WHERE source_account='system:betting' OR sink_account='system:betting'") == 0,
          "cross-path settlement wrote 0 system:betting rows");
      long round751Net = fx.value(
          "SELECT coalesce(sum(case when sink_account='betting:round:751' and side=1 then delta_amount"
              + " when source_account='betting:round:751' and side=-1 then delta_amount else 0 end),0)"
              + " FROM economy_double_entry_journal");
      parent.check(round751Net == 0L, "betting:round:751 net balance conserved at 0");

      // 2. Bridge claim overdraft hard-rejected with full wallet and ticket rollback
      long aliceBeforeOverdraft = fx.value("SELECT gold FROM game_character WHERE id=1");
      long journalBeforeOverdraft = fx.value(JOURNAL);
      fx.exec("INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
          + " VALUES(1, 752, 1, 900, 'PLACED', 1)");
      var overdraftClaim = P12StockSaveBridge.claimBettingRewardAtomic(dao, 1);
      parent.check(overdraftClaim.rejected(), "bridge claim rejected when round pool balance is insufficient");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=1") == aliceBeforeOverdraft,
          "overdraft rejection rolled back wallet");
      parent.check(fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=752 AND status='PLACED'") == 1,
          "overdraft rejection rolled back ticket status to PLACED");
      parent.check(fx.value(JOURNAL) == journalBeforeOverdraft,
          "overdraft rejection wrote 0 ledger rows (no clamped 0 balance_after)");
      fx.exec("DELETE FROM p12_betting_ticket WHERE round_id=752");

      // 3. Duplicate request_key triggers idempotency rejection
      boolean duplicateStakeRejected = false;
      try {
        dao.runAtomic(true, conn -> {
          new UnifiedGameLedgerRepository(
              conn, P12EconomyService.OP_BETTING_REQUEST, "bet:stake:751:" + aliceBridge.primaryId());
          return null;
        });
      } catch (P12WaveStateDao.BusinessRejectionException expected) {
        duplicateStakeRejected = true;
      }
      parent.check(duplicateStakeRejected, "duplicate betting stake request_key rejected idempotently");

      // 4. -Djfzr.ledger.legacyFallback=true writes 0 ledger rows
      String prevFallback = System.getProperty("jfzr.ledger.legacyFallback");
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      try {
        long journalBeforeFallback = fx.value(JOURNAL);
        P12EconomyService.openBettingRound(dao, 753, System.currentTimeMillis() + 60_000L, 0);
        parent.check(fx.result(fx.alice, P12EconomyService.OP_BETTING_REQUEST, ints(1, 100)) == 1,
            "legacyFallback=true blocks service betting request");
        parent.check(P12StockSaveBridge.placeBettingStakeAtomic(dao, 1, 753, 1, 100L).outcome()
            == P12StockSaveBridge.Outcome.NOT_APPLICABLE,
            "legacyFallback=true disables bridge betting stake");
        parent.check(fx.value(JOURNAL) == journalBeforeFallback,
            "legacyFallback=true writes 0 ledger rows");
      } finally {
        if (prevFallback == null) {
          System.clearProperty("jfzr.ledger.legacyFallback");
        } else {
          System.setProperty("jfzr.ledger.legacyFallback", prevFallback);
        }
      }
      fx.audit();
    }
  }

  private static void bettingQuotaSerialAndConcurrent(LedgerFixture parent) throws Exception {
    try (var fx = new LedgerFixture()) {
      var dao = new P12WaveStateDao(fx.db);
      P12EconomyService.openBettingRound(dao, 401, System.currentTimeMillis() + 60_000L, 500);
      long aliceGold0 = fx.value("SELECT gold FROM game_character WHERE id=1");
      int serialSuccess = 0;
      for (int i = 0; i < 11; i++) {
        if (fx.result(fx.alice, P12EconomyService.OP_BETTING_REQUEST, ints(1, 100)) == 0) {
          serialSuccess++;
        }
      }
      parent.check(serialSuccess == 10, "serial betting capped strictly at 10 tickets");
      parent.check(fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=401 AND character_id=1") == 10,
          "serial ticket rows strictly 10");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=1") == aliceGold0 - 1000L,
          "serial 11th bet left wallet unchanged");

      long bobGold0 = fx.value("SELECT gold FROM game_character WHERE id=2");
      var start = new CountDownLatch(1);
      int threads = 16;
      try (var pool = Executors.newFixedThreadPool(threads)) {
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          futures.add(pool.submit(() -> {
            start.await();
            return fx.result(fx.bob, P12EconomyService.OP_BETTING_REQUEST, ints(2, 200));
          }));
        }
        start.countDown();
        int ok = 0;
        int rejected = 0;
        for (var f : futures) {
          if (f.get() == 0) {
            ok++;
          } else {
            rejected++;
          }
        }
        parent.check(ok == 10 && rejected == 6, "concurrent 16-thread bets capped strictly at 10");
      }
      parent.check(fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=401 AND character_id=2") == 10,
          "concurrent ticket rows strictly 10");
      long bobTotalStake = fx.value("SELECT coalesce(sum(stake),0) FROM p12_betting_ticket WHERE round_id=401 AND character_id=2");
      parent.check(bobTotalStake == 2000L && fx.value("SELECT gold FROM game_character WHERE id=2") == bobGold0 - bobTotalStake,
          "concurrent wallet deduction equals ticket stake sum");
      parent.check(P12StockSaveBridge.placeBettingStakeAtomic(dao, 1, 401, 1, (long) Integer.MAX_VALUE + 1L).rejected(),
          "stake above Integer.MAX_VALUE rejected");
      fx.audit();
    }
  }

  private static void bettingCloseAndSettleRace(LedgerFixture parent) throws Exception {
    try (var fx = new LedgerFixture()) {
      var dao = new P12WaveStateDao(fx.db);
      // Expired close_at rejected inside write tx
      P12EconomyService.openBettingRound(dao, 500, System.currentTimeMillis() - 1L, 500);
      parent.check(fx.result(fx.alice, P12EconomyService.OP_BETTING_REQUEST, ints(1, 100)) == 1,
          "expired close_at rejected");
      parent.check(fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=500") == 0,
          "no ticket inserted after close_at");

      // Race OP_BETTING_REQUEST against closeBettingRound and settleBettingRound
      for (int round : new int[] {501, 502}) {
        P12EconomyService.openBettingRound(dao, round, System.currentTimeMillis() + 60_000L, 500);
        long aliceGold0 = fx.value("SELECT gold FROM game_character WHERE id=1");
        long bobGold0 = fx.value("SELECT gold FROM game_character WHERE id=2");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(9)) {
          List<Future<Integer>> betFutures = new ArrayList<>();
          for (int i = 0; i < 4; i++) {
            betFutures.add(pool.submit(() -> {
              start.await();
              return fx.result(fx.alice, P12EconomyService.OP_BETTING_REQUEST, ints(1, 100));
            }));
            betFutures.add(pool.submit(() -> {
              start.await();
              return fx.result(fx.bob, P12EconomyService.OP_BETTING_REQUEST, ints(2, 100));
            }));
          }
          Future<?> closer = pool.submit(() -> {
            start.await();
            if (round == 501) {
              P12EconomyService.closeBettingRound(dao, round);
            } else {
              P12EconomyService.settleBettingRound(dao, round, 1, "Winner");
            }
            return null;
          });
          start.countDown();
          closer.get();
          int okCount = 0;
          for (var f : betFutures) {
            if (f.get() == 0) {
              okCount++;
            }
          }
          long tickets = fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=?", round);
          long spent = (aliceGold0 - fx.value("SELECT gold FROM game_character WHERE id=1"))
              + (bobGold0 - fx.value("SELECT gold FROM game_character WHERE id=2"));
          parent.check(tickets == okCount && spent == tickets * 100L,
              "race round " + round + " committed tickets match deductions");
        }
        // After close/settle, any further bet must be rejected
        parent.check(fx.result(fx.alice, P12EconomyService.OP_BETTING_REQUEST, ints(1, 100)) == 1,
            "post-close/settle bet rejected for round " + round);
      }
      fx.audit();
    }
  }

  private static void bettingBigIntegerPayoutBoundaries(LedgerFixture parent) throws Exception {
    long hugePool = Long.MAX_VALUE / 100L;
    BigInteger expectedDist = BigInteger.valueOf(hugePool)
        .subtract(BigInteger.valueOf(hugePool).multiply(BigInteger.valueOf(500)).divide(BigInteger.valueOf(10000L)));
    parent.check(P12EconomyService.computeDistributablePool(hugePool, 500) == expectedDist.longValueExact(),
        "BigInteger computeDistributablePool matches exact math without 64-bit wrap");

    try (var fx = new LedgerFixture()) {
      var dao = new P12WaveStateDao(fx.db);
      // Case A: totalPool near Long.MAX_VALUE/100, stake * distributable >> Long.MAX_VALUE, payout fits in int
      P12EconomyService.openBettingRound(dao, 601, System.currentTimeMillis() + 60_000L, 500);
      long chunk = Long.MAX_VALUE / 1000L; // ~9.22e15, 10 chunks ~= Long.MAX_VALUE / 100
      for (int i = 0; i < 10; i++) {
        fx.exec("INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
            + " VALUES(3, 601, 1, ?, 'PLACED', 1)", chunk);
      }
      long aliceStake = 1_000_000_000L;
      fx.exec("INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
          + " VALUES(1, 601, 1, ?, 'PLACED', 1)", aliceStake);
      dao.runAtomic(true, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, P12EconomyService.OP_BETTING_REQUEST, "test:bet:stake:601:1");
        ledger.transfer(UnifiedGameLedgerRepository.player(1), "betting:round:601", "GOLD", 0L, aliceStake, 0L, aliceStake);
        return null;
      });
      P12EconomyService.settleBettingRound(dao, 601, 1, "BigPoolWinner");
      long totalPool = chunk * 10L + aliceStake;
      long expectedPayout = BigInteger.valueOf(aliceStake)
          .multiply(BigInteger.valueOf(P12EconomyService.computeDistributablePool(totalPool, 500)))
          .divide(BigInteger.valueOf(totalPool))
          .longValueExact();
      long aliceGold0 = fx.value("SELECT gold FROM game_character WHERE id=1");
      var rewardA = fx.dispatch(fx.alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
      parent.check(Boolean.TRUE.equals(rewardA.get("IsSucceeded")), "huge pool BigInteger payout succeeded");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=1") == aliceGold0 + expectedPayout,
          "huge pool payout equals exact BigInteger floor");
      parent.check(fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=601 AND character_id=1 AND status='CLAIMED'") == 1,
          "alice ticket marked CLAIMED");

      // Case B: single payout > Integer.MAX_VALUE must cleanly reject and roll back ticket to PLACED
      P12EconomyService.openBettingRound(dao, 602, System.currentTimeMillis() + 60_000L, 500);
      fx.exec("INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
          + " VALUES(3, 602, 2, ?, 'PLACED', 1)", 3_000_000_000L);
      fx.exec("INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
          + " VALUES(2, 602, 1, ?, 'PLACED', 1)", 1000L);
      P12EconomyService.settleBettingRound(dao, 602, 1, "OverflowReject");
      long bobGold0 = fx.value("SELECT gold FROM game_character WHERE id=2");
      var rewardB = fx.dispatch(fx.bob, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
      parent.check(Boolean.FALSE.equals(rewardB.get("IsSucceeded")),
          "payout exceeding Integer.MAX_VALUE cleanly rejected");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=2") == bobGold0,
          "rejected overflow payout left wallet untouched");
      parent.check(fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=602 AND character_id=2 AND status='PLACED'") == 1,
          "rejected overflow payout rolled back ticket status to PLACED");
      fx.audit();
    }
  }

  private static void bettingPartialFailureRollback(LedgerFixture parent) throws Exception {
    try (var fx = new LedgerFixture()) {
      var dao = new P12WaveStateDao(fx.db);
      P12EconomyService.openBettingRound(dao, 701, System.currentTimeMillis() + 60_000L, 500);
      long aliceGold0 = fx.value("SELECT gold FROM game_character WHERE id=1");
      fx.exec("CREATE TRIGGER hold_bet_insert BEFORE INSERT ON p12_betting_ticket BEGIN SELECT RAISE(IGNORE); END");
      parent.check(fx.result(fx.alice, P12EconomyService.OP_BETTING_REQUEST, ints(1, 500)) == 1,
          "RAISE(IGNORE) on bet insert rejected");
      fx.exec("DROP TRIGGER hold_bet_insert");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=1") == aliceGold0,
          "ignored bet insert rolled back wallet");
      parent.check(fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=701") == 0,
          "ignored bet insert left zero tickets");

      // Place valid bet and settle, then inject RAISE(IGNORE) on ticket status update
      parent.check(fx.result(fx.alice, P12EconomyService.OP_BETTING_REQUEST, ints(1, 500)) == 0,
          "valid bet after trigger drop");
      long aliceAfterBet = fx.value("SELECT gold FROM game_character WHERE id=1");
      long journalAfterBet = fx.value(JOURNAL);
      P12EconomyService.settleBettingRound(dao, 701, 1, "LedgerAlice");
      fx.exec("CREATE TRIGGER hold_bet_update BEFORE UPDATE ON p12_betting_ticket BEGIN SELECT RAISE(IGNORE); END");
      var blockedReward = fx.dispatch(fx.alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
      fx.exec("DROP TRIGGER hold_bet_update");
      parent.check(Boolean.FALSE.equals(blockedReward.get("IsSucceeded")),
          "RAISE(IGNORE) on bet update rejected");
      parent.check(fx.value("SELECT gold FROM game_character WHERE id=1") == aliceAfterBet,
          "ignored bet update rolled back wallet");
      parent.check(fx.value(JOURNAL) == journalAfterBet,
          "ignored bet update rolled back ledger");
      parent.check(fx.value("SELECT count(*) FROM p12_betting_ticket WHERE round_id=701 AND status='PLACED'") == 1,
          "ignored bet update preserved PLACED status");
      fx.audit();
    }
  }

  private static int cashExchangePartialExpiryAndAtomicity() throws Exception {
    try (var iso = new LedgerFixture()) {
      var dao = new P12WaveStateDao(iso.db);
      verifySequentialPartialBuys(iso);
      verifyFullWalletExpiryAndExpiredBuyGuard(iso, dao);
      verifySingleTxRegisterAtomicity(iso, dao);
      iso.audit();
      return iso.checks();
    }
  }

  private static void verifySequentialPartialBuys(LedgerFixture iso) throws Exception {
    iso.exec("UPDATE game_character SET gold=5000, dia=1000 WHERE id=3");
    iso.exec("INSERT INTO game_character(id,name,account_id,gold,dia) VALUES(4,'BuyerFour',104,5000,1000)");
    var buyer2 = new org.jfzr.session.Session("ledger-3", null, null);
    buyer2.account("Other");
    buyer2.characterId(3);
    buyer2.playerSerial(503);
    var buyer3 = new org.jfzr.session.Session("ledger-4", null, null);
    buyer3.account("BuyerFour");
    buyer3.characterId(4);
    buyer3.playerSerial(504);

    long initGold = iso.value("SELECT sum(gold) FROM game_character");
    long initDia = iso.value("SELECT sum(dia) FROM game_character");

    long order = register(iso, 1000, 100);
    iso.check(order > 0L, "partial sequence order registered");
    assertExchangeConservation(iso, initGold, initDia, 1000L);

    iso.check(iso.result(iso.bob, 0xCB21, bid(order, 200, 20)) == 0, "first partial buy committed");
    assertExchangeConservation(iso, initGold, initDia, 800L);
    iso.check(iso.value("SELECT dia FROM economy_cash_escrow WHERE order_id=?", order) == 80L,
        "escrow dia after first partial");

    iso.check(iso.result(buyer2, 0xCB21, bid(order, 300, 30)) == 0, "second partial buy committed");
    assertExchangeConservation(iso, initGold, initDia, 500L);
    iso.check(iso.value("SELECT dia FROM economy_cash_escrow WHERE order_id=?", order) == 50L,
        "escrow dia after second partial");

    iso.check(iso.result(buyer3, 0xCB21, bid(order, 500, 50)) == 0, "final buyout committed");
    assertExchangeConservation(iso, initGold, initDia, 0L);
    iso.check(iso.value("SELECT count(*) FROM economy_cash_escrow WHERE order_id=?", order) == 0L,
        "escrow cleared after final buyout");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_order WHERE order_id=? AND status='MATCHED'", order) == 1L,
        "order marked MATCHED");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_meta WHERE order_id=? AND status='MATCHED'", order) == 1L,
        "meta marked MATCHED");
    iso.check(iso.value("SELECT coalesce(sum(delta_amount), 0) FROM economy_double_entry_journal") == 0L,
        "double-entry journal net zero");
  }

  private static void assertExchangeConservation(
      LedgerFixture iso, long expectedGold, long expectedDia, long expectedEscrowGold) throws SQLException {
    long walletGold = iso.value("SELECT sum(gold) FROM game_character");
    long escrowGold = iso.value("SELECT coalesce(sum(gold), 0) FROM economy_cash_escrow");
    long walletDia = iso.value("SELECT sum(dia) FROM game_character");
    iso.check(escrowGold == expectedEscrowGold, "escrow gold expected=" + expectedEscrowGold + " got=" + escrowGold);
    iso.check(walletGold + escrowGold == expectedGold, "global gold conservation");
    iso.check(walletDia == expectedDia, "global dia conservation");
  }

  private static void verifyFullWalletExpiryAndExpiredBuyGuard(
      LedgerFixture iso, P12WaveStateDao dao) throws Exception {
    iso.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
    iso.exec("""
        CREATE TABLE IF NOT EXISTS track2_mail (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
          sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
          item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
          is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
          deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone)
        )
        """);
    iso.exec("""
        CREATE TABLE IF NOT EXISTS p4_mail_delivery (
          owner INTEGER NOT NULL, source_key TEXT NOT NULL,
          mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key)
        )
        """);
    long nearCap = 2_147_483_147L;
    iso.exec("UPDATE game_character SET gold=? WHERE id=1", nearCap);
    long expiresAt = System.currentTimeMillis() + 60_000L;
    var listed = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 1, 1000L, 100L, expiresAt);
    iso.check(listed.applied(), "near-cap seller registered order");
    long orderId = listed.primaryId();
    // Refill seller wallet to near-cap so 1000 Gold refund exceeds Integer.MAX_VALUE.
    iso.exec("UPDATE game_character SET gold=? WHERE id=1", nearCap);

    int expired = P12EconomyService.expireCashExchangeOrders(dao, expiresAt + 1L);
    iso.check(expired == 1, "expireStaleOrders expired 1 full-wallet order");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_order WHERE order_id=? AND status='EXPIRED'", orderId) == 1L,
        "full-wallet order marked EXPIRED");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_meta WHERE order_id=? AND status='EXPIRED'", orderId) == 1L,
        "full-wallet meta marked EXPIRED");
    iso.check(iso.value("SELECT count(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
        "full-wallet escrow cleared");
    iso.check(iso.value("SELECT gold FROM game_character WHERE id=1") == nearCap,
        "seller wallet remained capped");
    iso.check(iso.value("SELECT count(*) FROM track2_mail WHERE owner=1 AND gold=1000 AND claimed=0") == 1L,
        "seller received unclaimed 1000 Gold system mail");
    iso.check(iso.value("SELECT coalesce(sum(delta_amount), 0) FROM economy_double_entry_journal") == 0L,
        "journal net zero after mail fallback");

    // Unswept expired order must reject both full buyout and partial buy.
    iso.exec("UPDATE game_character SET gold=100000 WHERE id=1");
    long pastExpiry = System.currentTimeMillis() - 10_000L;
    var stale = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 1, 1000L, 100L, pastExpiry);
    iso.check(stale.applied(), "stale order created for guard test");
    long staleId = stale.primaryId();
    long buyerGoldBefore = iso.value("SELECT gold FROM game_character WHERE id=2");
    long buyerDiaBefore = iso.value("SELECT dia FROM game_character WHERE id=2");

    var fullBuy = P12StockSaveBridge.buyCashExchangeGoldAtomic(dao, 2, staleId, "expired-full:" + staleId, 100L);
    iso.check(fullBuy.rejected(), "full buyout rejected for expired unswept order");

    var partialMethod = Class.forName("org.jfzr.feature.P12CashExchange")
        .getDeclaredMethod("tryPartialBuyAtomic", P12WaveStateDao.class, int.class, long.class, long.class, long.class, long.class);
    partialMethod.setAccessible(true);
    var partialOutcome = partialMethod.invoke(null, dao, 2, staleId, 200L, 20L, System.currentTimeMillis());
    iso.check(partialOutcome == P12StockSaveBridge.Outcome.REJECTED, "partial buy rejected for expired unswept order");

    iso.check(iso.value("SELECT gold FROM game_character WHERE id=2") == buyerGoldBefore, "buyer gold unchanged");
    iso.check(iso.value("SELECT dia FROM game_character WHERE id=2") == buyerDiaBefore, "buyer dia unchanged");
    iso.check(iso.value("SELECT gold FROM economy_cash_escrow WHERE order_id=?", staleId) == 1000L,
        "stale escrow untouched");
    iso.check(P12EconomyService.expireCashExchangeOrders(dao, System.currentTimeMillis()) == 1,
        "stale order cleaned up via expiry");
  }

  private static void verifySingleTxRegisterAtomicity(
      LedgerFixture iso, P12WaveStateDao dao) throws Exception {
    long goldBefore = iso.value("SELECT gold FROM game_character WHERE id=1");
    long ordersBefore = iso.value("SELECT count(*) FROM p12_cash_exchange_order");
    long escrowBefore = iso.value("SELECT count(*) FROM economy_cash_escrow");
    long metaBefore = iso.value("SELECT count(*) FROM p12_cash_exchange_meta");

    iso.exec("""
        CREATE TRIGGER fail_cash_meta_insert BEFORE INSERT ON p12_cash_exchange_meta
        BEGIN SELECT RAISE(ABORT, 'simulated meta insert failure'); END
        """);
    boolean failed = false;
    try {
      P12StockSaveBridge.registerQuotedGoldAtomic(dao, 1, 500L, 50L, System.currentTimeMillis() + 60_000L);
    } catch (RuntimeException expected) {
      failed = true;
    } finally {
      iso.exec("DROP TRIGGER IF EXISTS fail_cash_meta_insert");
    }
    iso.check(failed, "simulated meta failure aborted registration");
    iso.check(iso.value("SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "seller gold rolled back on meta failure");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_order") == ordersBefore,
        "exchange order rolled back on meta failure");
    iso.check(iso.value("SELECT count(*) FROM economy_cash_escrow") == escrowBefore,
        "cash escrow rolled back on meta failure");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_meta") == metaBefore,
        "exchange meta rolled back on meta failure");
  }

  private static int cashShopAndStorageLedger() throws Exception {
    int[] checks = {0};
    verifySoloCashShopAndStorageLedger(checks);
    verifyVanillaCashShopDirectPurchasesAndImmutability(checks);
    verifyCashCreditCapAndShortWindowIdempotency(checks);
    return checks[0];
  }

  private static void assertCashCheck(int[] checks, boolean condition, String label) {
    checks[0]++;
    if (!condition) {
      throw new AssertionError("ZenithLedgerRegression cash/storage failed: " + label);
    }
  }

  private static void seedCashAndStorageSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("""
          CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0
          )""");
      var layout = Class.forName("org.jfzr.feature.FeatureStorageLayout");
      var createTables = layout.getDeclaredMethod("createTables", java.sql.Connection.class);
      createTables.setAccessible(true);
      createTables.invoke(null, conn);
      var addColumns = layout.getDeclaredMethod("addColumns", java.sql.Connection.class);
      addColumns.setAccessible(true);
      addColumns.invoke(null, conn);
      st.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo (
            row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Name_cn TEXT DEFAULT '',
            IconPath TEXT DEFAULT '', IconPathByGrade_value TEXT DEFAULT '',
            EquipInfo_EquipPart TEXT DEFAULT '',
            InventoryTab TEXT NOT NULL, MaxStackCount INTEGER NOT NULL DEFAULT 1,
            Grade TEXT DEFAULT 'NORMAL', EquipInfo_MaxDurability REAL DEFAULT 100
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo (
            ExpandLevel INTEGER NOT NULL, SlotSize INTEGER NOT NULL,
            CashInventoryNumber INTEGER NOT NULL, src_file TEXT NOT NULL
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS character_inventory_expansion (
            character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0,
            updated_at TEXT DEFAULT CURRENT_TIMESTAMP
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS direct_purchase_product (
            oid_product INTEGER PRIMARY KEY, price INTEGER NOT NULL,
            discount_price INTEGER NOT NULL DEFAULT 0, product_type INTEGER NOT NULL DEFAULT 5,
            enabled INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1,
            sold_count INTEGER NOT NULL DEFAULT 0, limit_product_count INTEGER NOT NULL DEFAULT 0
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS inventory_expansion_product (
            expand_level INTEGER PRIMARY KEY, oid_product INTEGER NOT NULL
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS inventory_expansion_purchase (
            id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
            expand_level INTEGER NOT NULL, oid_product INTEGER NOT NULL, cash_price INTEGER NOT NULL
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS inventory_expansion_request (
            character_id INTEGER NOT NULL, request_key TEXT NOT NULL, expand_level INTEGER NOT NULL,
            PRIMARY KEY(character_id, request_key)
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS dye_point_product (
            oid_product INTEGER PRIMARY KEY, points INTEGER NOT NULL
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS account_dye_point (
            account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS dye_point_purchase (
            id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL,
            oid_product INTEGER NOT NULL, cash_cost INTEGER NOT NULL,
            points_added INTEGER NOT NULL, old_points INTEGER NOT NULL, new_points INTEGER NOT NULL
          )""");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES"
          + " (1, 40, 0, 'GeneralInfo_CN.xml'),"
          + " (1001, 48, 1, 'GeneralInfo_CN.xml'),"
          + " (1002, 56, 2, 'GeneralInfo_CN.xml'),"
          + " (1003, 64, 3, 'GeneralInfo_CN.xml')");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES (10, 'Cash_Potion', 'CashPotion', 'icon/potion', '', '', 'CONSUME_TAB', 5, 'RARE', 100)");
      st.execute("INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES (1, 'ShopAlice', 'h', 1000, 40)");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES (101, 1, 0, 'ShopAlice', 1, 60, 0, 0)");
      st.execute("""
          INSERT OR REPLACE INTO cash_product(product_id,oid_product,product_name,category,price_point,on_shelf,
            product_type,is_cash_usable,is_kpoint_usable,item_row_id,item_id,item_count)
          VALUES ('prod_solo_mix', 2001, 'CashPotionPack', 'PACKAGE', 300, 0, 1, 1, 1, 10, 'Cash_Potion', 3),
                 ('prod_vanilla_300', 2002, 'CashPotionPackVanilla', 'PACKAGE', 300, 1, 1, 1, 0, 10, 'Cash_Potion', 3)
          """);
      st.execute("INSERT OR REPLACE INTO direct_purchase_product(oid_product,price,discount_price,product_type,enabled,is_cash_usable) VALUES (3001, 150, 0, 5, 1, 1)");
      st.execute("INSERT OR REPLACE INTO inventory_expansion_product(expand_level,oid_product) VALUES (1003, 3001)");
      st.execute("INSERT OR REPLACE INTO direct_purchase_product(oid_product,price,discount_price,product_type,enabled,is_cash_usable) VALUES (5001, 80, 0, 7, 1, 1)");
      st.execute("INSERT OR REPLACE INTO dye_point_product(oid_product,points) VALUES (5001, 10)");
    }
  }

  private static void verifySoloCashShopAndStorageLedger(int[] checks) throws Exception {
    Path dir = Files.createTempDirectory("zenith-cash-solo-");
    Path dbPath = dir.resolve("solo.db");
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedCashAndStorageSchema(db);
      var featureDb = new org.jfzr.feature.FeatureDb(db);
      var service = new org.jfzr.feature.FeatureService(featureDb);

      // Scenario A: mixed bound_cash_point (40) + cash_point (68) solo PACKAGE purchase = 108
      var mixed = service.purchase(1L, 101L, "prod_solo_mix");
      assertCashCheck(checks, mixed.ok() && mixed.cashAfter() == 932, "mixed 108 purchase ok");
      try (var conn = db.open()) {
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT cash_point FROM account WHERE id=1") == 932L, "account cash_point=932");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT bound_cash_point FROM account WHERE id=1") == 0L, "account bound_cash_point=0");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM cash_purchase_log WHERE account_id=1 AND result='OK'") == 1L,
            "cash_purchase_log preserved");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_cash_double_entry_journal") == 4L,
            "mixed purchase wrote 4 rows (CASH + BOUND_CASH pairs)");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_cash_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:cash_shop'
              AND asset_type='CASH' AND side=-1 AND delta_amount=-68 AND balance_after=932
            """) == 1L, "CASH debit leg exact");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_cash_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:cash_shop'
              AND asset_type='BOUND_CASH' AND side=-1 AND delta_amount=-40 AND balance_after=0
            """) == 1L, "BOUND_CASH debit leg exact");

        // Claim 1: new slot (3 units of Cash_Potion)
        long order1 = UnifiedGameLedgerRepository.scalar(conn,
            "SELECT id FROM character_cash_storage WHERE character_id=101 AND status='STORED'");
        var claim1 = featureDb.claimToInventory(101L, order1, 1);
        assertCashCheck(checks, "OK".equals(claim1.code()) && claim1.changes().size() == 1,
            "claim1 into new slot ok");
        long serial1 = UnifiedGameLedgerRepository.scalar(conn,
            "SELECT item_serial FROM character_inventory WHERE id=?", claim1.changes().get(0).item().id());
        assertCashCheck(checks, serial1 > 0L, "claim1 allocated non-zero item_serial");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key=? AND j.source_account='system:cash_storage'
              AND j.sink_account='character:101' AND j.asset_type='ITEM:Cash_Potion'
              AND j.item_uid=? AND j.side=1 AND j.delta_amount=3 AND j.balance_after=3
            """, "cash-storage:claim:101:" + order1, serial1) == 1L,
            "claim1 recorded ITEM:Cash_Potion grant in main ledger");

        // Second purchase (pure CASH 108) + Claim 2 (merges 2 into slot 0 -> 5, inserts 1 into slot 1)
        var second = service.purchase(1L, 101L, "prod_solo_mix");
        assertCashCheck(checks, second.ok() && second.cashAfter() == 824, "second 108 CASH purchase ok");
        long order2 = UnifiedGameLedgerRepository.scalar(conn,
            "SELECT id FROM character_cash_storage WHERE character_id=101 AND status='STORED'");
        var claim2 = featureDb.claimToInventory(101L, order2, 1);
        assertCashCheck(checks, "OK".equals(claim2.code()) && claim2.changes().size() == 2,
            "claim2 merged into existing stack and overflowed to new slot");
        long serial2 = UnifiedGameLedgerRepository.scalar(conn,
            "SELECT item_serial FROM character_inventory WHERE id=?", claim2.changes().get(1).item().id());
        assertCashCheck(checks, serial2 > 0L && serial2 != serial1, "claim2 new stack has distinct serial");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key=? AND j.source_account='system:cash_storage'
              AND j.sink_account='character:101' AND j.asset_type='ITEM:Cash_Potion'
              AND j.item_uid=? AND j.side=1 AND j.delta_amount=2 AND j.balance_after=5
            """, "cash-storage:claim:101:" + order2, serial1) == 1L,
            "claim2 merge leg recorded with existing serial1 and afterStackCount=5");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key=? AND j.source_account='system:cash_storage'
              AND j.sink_account='character:101' AND j.asset_type='ITEM:Cash_Potion'
              AND j.item_uid=? AND j.side=1 AND j.delta_amount=1 AND j.balance_after=1
            """, "cash-storage:claim:101:" + order2, serial2) == 1L,
            "claim2 overflow leg recorded with new serial2 and afterStackCount=1");

        // Legacy dirty item_serial=0 partial stack merge backfill
        try (var st = conn.createStatement()) {
          st.execute("UPDATE character_inventory SET stack_count=5 WHERE id=" + claim2.changes().get(1).item().id());
          st.execute("""
              INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
                item_id,item_row_id,grade,durability,stack_count,equipped,tab)
              VALUES (101, 2, 2, 0, 0, 'Cash_Potion', 10, 'RARE', 100, 1, 0, 1)
              """);
          st.execute("""
              INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,stack_count)
              VALUES (101, 10, 'Cash_Potion', 'prod_mix_300', 'STORED', 'PURCHASE', 0, 2)
              """);
        }
        long dirtyOrder = UnifiedGameLedgerRepository.scalar(conn,
            "SELECT id FROM character_cash_storage WHERE character_id=101 AND status='STORED'");
        var dirtyClaim = featureDb.claimToInventory(101L, dirtyOrder, 1);
        assertCashCheck(checks, "OK".equals(dirtyClaim.code()), "dirty serial=0 merge claim succeeded");
        long backfilledSerial = UnifiedGameLedgerRepository.scalar(conn,
            "SELECT item_serial FROM character_inventory WHERE character_id=101 AND tab=1 AND slot_index=2");
        assertCashCheck(checks, backfilledSerial > 0L, "dirty row item_serial backfilled to non-zero");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key=? AND j.item_uid=? AND j.side=1 AND j.delta_amount=2 AND j.balance_after=3
            """, "cash-storage:claim:101:" + dirtyOrder, backfilledSerial) == 1L,
            "dirty merge recorded with backfilled non-zero item_uid");

        // Insufficient cash rejection writes 0 rows
        long rowsBeforeFail = UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_cash_double_entry_journal");
        try (var st = conn.createStatement()) {
          st.execute("UPDATE account SET cash_point=50 WHERE id=1");
        }
        var poor = service.purchase(1L, 101L, "prod_solo_mix");
        assertCashCheck(checks, !poor.ok() && "NO_CASH".equals(poor.code()), "insufficient cash rejected");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_cash_double_entry_journal") == rowsBeforeFail,
            "insufficient cash wrote 0 cash journal rows");
      }
    }
  }

  private static void verifyVanillaCashShopDirectPurchasesAndImmutability(int[] checks) throws Exception {
    Path dir = Files.createTempDirectory("zenith-cash-direct-");
    Path dbPath = dir.resolve("direct.db");
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedCashAndStorageSchema(db);
      var service = new org.jfzr.feature.FeatureService(new org.jfzr.feature.FeatureDb(db));

      // Non-solo FeatureLedger.purchase (300 CASH)
      var vanillaBuy = service.purchase(1L, 101L, "prod_vanilla_300");
      assertCashCheck(checks, vanillaBuy.ok() && vanillaBuy.cashAfter() == 700, "vanilla FeatureLedger purchase ok");

      // Scenario B: InventoryCapacityDao.purchase (150 CASH) + SessionValuesDao.buyDye (80 CASH)
      var capDao = new org.jfzr.data.dao.InventoryCapacityDao(db);
      var expOk = capDao.purchase(101L, 1L, "expand-key-1");
      assertCashCheck(checks, expOk.ok() && expOk.changed() && expOk.cash() == 550, "inventory expand purchase ok");

      var sessionDao = new org.jfzr.data.dao.SessionValuesDao(db);
      var dyeOk = sessionDao.buyDye(1L, 101L, 5001L);
      assertCashCheck(checks, dyeOk.success() && dyeOk.cash() == 470, "dye point purchase ok");

      try (var conn = db.open()) {
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_cash_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:cash_shop'
              AND asset_type='CASH' AND side=-1 AND delta_amount=-300 AND balance_after=700
            """) == 1L, "vanilla FeatureLedger CASH debit recorded");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_cash_double_entry_journal j
            JOIN economy_cash_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key='inventory-expand:101:expand-key-1'
              AND j.source_account='account:1' AND j.sink_account='system:inventory_expand'
              AND j.asset_type='CASH' AND j.side=-1 AND j.delta_amount=-150 AND j.balance_after=550
            """) == 1L, "InventoryCapacityDao CASH debit recorded with request_key");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_cash_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:dye_point'
              AND asset_type='CASH' AND side=-1 AND delta_amount=-80 AND balance_after=470
            """) == 1L, "SessionValuesDao dye CASH debit recorded");

        // Insufficient cash rejects direct purchases with 0 new rows
        long beforePoor = UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_cash_double_entry_journal");
        try (var st = conn.createStatement()) {
          st.execute("UPDATE account SET cash_point=10 WHERE id=1");
          st.execute("INSERT INTO direct_purchase_product VALUES (3002, 200, 0, 6, 1, 1, 0, 0)");
          st.execute("INSERT INTO inventory_expansion_product VALUES (1004, 3002)");
        }
        var expPoor = capDao.purchase(101L, 1L, "expand-key-poor");
        var dyePoor = sessionDao.buyDye(1L, 101L, 5001L);
        assertCashCheck(checks, !expPoor.ok() && "NO_CASH".equals(expPoor.code()), "poor expand rejected");
        assertCashCheck(checks, !dyePoor.success(), "poor dye purchase rejected");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_cash_double_entry_journal") == beforePoor,
            "poor direct purchases wrote 0 cash journal rows");

        // Scenario C: Immutability triggers and deferred FK on economy_cash_double_entry_journal
        String[] tamperSql = {
            "DELETE FROM economy_cash_double_entry_journal",
            "UPDATE economy_cash_double_entry_journal SET balance_after=0",
            """
            INSERT OR REPLACE INTO economy_cash_double_entry_journal
            SELECT tx_id,timestamp_ms,source_account,sink_account,asset_type,delta_amount,
                   reason_opcode,balance_after+1,pair_no,side
            FROM economy_cash_double_entry_journal LIMIT 1
            """,
            "UPDATE economy_cash_ledger_tx SET timestamp_ms=0",
            "DELETE FROM economy_cash_ledger_tx"
        };
        for (String sql : tamperSql) {
          try (var st = conn.createStatement()) {
            st.execute(sql);
            throw new AssertionError("Cash journal tamper unexpectedly succeeded: " + sql);
          } catch (SQLException expected) {
            assertCashCheck(checks, expected.getMessage().contains("Immutable economy record"),
                "cash immutability trigger blocked tamper: " + expected.getMessage());
          }
        }
        try (var tx = new WriteTxn(conn); var st = conn.createStatement()) {
          st.execute("""
              INSERT INTO economy_cash_double_entry_journal
              SELECT tx_id,timestamp_ms,source_account,sink_account,asset_type,delta_amount,
                     reason_opcode,balance_after,9999,side
              FROM economy_cash_double_entry_journal WHERE side=-1 LIMIT 1
              """);
          tx.commit();
          throw new AssertionError("Single-sided cash journal insert unexpectedly committed");
        } catch (SQLException expected) {
          assertCashCheck(checks, expected.getMessage().contains("FOREIGN KEY"),
              "cash deferred FK blocked single-sided insert");
        }
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM (SELECT tx_id,pair_no FROM economy_cash_double_entry_journal"
                + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
            "all cash double-entry pairs strictly balanced");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM pragma_foreign_key_check") == 0L,
            "clean foreign keys after cash journal checks");
      }
    }
  }

  private static int nonSoloFourModulesAndLedgerGaps() throws Exception {
    int checks = 0;
    Path dir = Files.createTempDirectory("zenith-nonsolo-ledger-");
    try {
      Path resource = writeNonSoloEconomyResources(dir.resolve("res"));
      checks += runNonSoloLedgerSuite(dir.resolve("nonsolo-enabled.db"), resource, false);
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      try {
        checks += runNonSoloLedgerSuite(dir.resolve("nonsolo-fallback.db"), resource, true);
      } finally {
        System.clearProperty("jfzr.ledger.legacyFallback");
      }
      return checks;
    } finally {
      try (var stream = Files.walk(dir)) {
        for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  private static Path writeNonSoloEconomyResources(Path res) throws Exception {
    Path formulaDir = res.resolve("Common/Script/Formula");
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(formulaDir);
    Files.createDirectories(itemDir);
    Files.writeString(formulaDir.resolve("PriceTable.lua"), "-- empty\n");
    Files.writeString(formulaDir.resolve("GetPrice.lua"), "function GetSellPrice(l, g) return 1000 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l, g) return 0 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l, g) return '' end\n");
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/>"
            + "<RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("ShopInfoList.xml"),
        "<root><list><item value=\"/Database/ShopTest.xml\"/></list></root>");
    Files.writeString(dbDir.resolve("ShopTest.xml"),
        "<root><list><item><Id type=\"wstring\" value=\"SHOP_NONSOLO\"/><CraftItems type=\"array\">"
            + "<item><key type=\"int\" value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Craft_Result_01\"/><OutputItemStackCount value=\"1\"/>"
            + "<RequiredGold value=\"500\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"Material_Ore\"/><value value=\"2\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></list></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionTest.xml\"/></list></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionTest.xml"),
        "<root><list><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(1, 100)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 50)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails>"
            + "<GoodOptionDetails type=\"array\"><item><LevelRange value=\"(1, 100)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(20, 80)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></GoodOptionDetails></item></list></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost type=\"array\"><item><CostType value=\"IDENTIFY\"/>"
            + "<Grade value=\"RARE\"/><LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/>"
            + "<Materials type=\"associative_array\"/></item></IdentifyCost></item></root>");
    return res;
  }

  private static int runNonSoloLedgerSuite(Path dbPath, Path resource, boolean legacyFallback) throws Exception {
    int checks = 0;
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      if (db.solo().enabled()) {
        throw new AssertionError("expected solo=false");
      }
      checks++;
      db.applySchema();
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'nonsolo','x')");
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
            + " VALUES(1,1,0,'NonSoloHero',1,60,0,6000000000)");
        st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
        st.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
            + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
            + "capacity INTEGER NOT NULL,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
            + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
            + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
            + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
        st.execute("CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,"
            + "memo TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))");
        st.execute("CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,"
            + "inviter_id INTEGER NOT NULL DEFAULT 0,created_at INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))");
        st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,"
            + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))");
        st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER NOT NULL DEFAULT 0,"
            + "item_id TEXT NOT NULL,item_row_id INTEGER,grade TEXT NOT NULL DEFAULT 'MIDDLE',"
            + "durability REAL NOT NULL DEFAULT 100,stack_count INTEGER NOT NULL,equipped INTEGER NOT NULL DEFAULT 0,"
            + "tab INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,expire_time TEXT,option_choice TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER NOT NULL,slot TEXT NOT NULL,instance_id INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id,slot))");
        st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT OR REPLACE INTO guild_rule(key,value,source) VALUES"
            + "('GuildCreatableLevel','10','test'),('CostToCreateGuild','10000','test'),"
            + "('MaxGuildIdLength','20','test'),('MaxPromotion','60','test'),('DefaultMaxGuildMember','20','test')");
        st.execute("CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
        st.execute("CREATE TABLE ShopInfo(row_id INT, Id TEXT, IsCanonical INT)");
        st.execute("INSERT INTO FixedNpcInfo VALUES('NPC_Smith','ShopInfo',1)");
        st.execute("INSERT INTO ShopInfo VALUES(1,'SHOP_NONSOLO',1)");
        st.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
        st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
        st.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
        st.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
        st.execute("CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
        st.execute("CREATE TABLE equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL, PRIMARY KEY(level, status_key))");
        st.execute("CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL NOT NULL)");
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, BindType TEXT DEFAULT 'NONE',"
            + " MaxStackCount INTEGER DEFAULT 999, MaxPossessionLimit INTEGER DEFAULT 9999, Grade TEXT DEFAULT 'RARE',"
            + " ItemLevel INTEGER DEFAULT 50, EquipInfo_EquipPart TEXT, EquipInfo_MaxDurability REAL DEFAULT 100,"
            + " EquipInfo_InitialEnhanceLevel TEXT DEFAULT '0', EnhanceInfo_InitialEnhanceLevel TEXT DEFAULT '0',"
            + " EquipInfo_Identified TEXT DEFAULT 'false', EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,"
            + " EquipInfo_SpecificIdentifyTableId TEXT,"
            + " UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT,"
            + " UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id,Id,InventoryTab,Grade,ItemLevel,EquipInfo_EquipPart,EquipInfo_MaxDurability) VALUES"
            + "(1,'Material_Ore','MATERIAL_TAB','COMMON',1,'',0),"
            + "(2,'Craft_Result_01','CONSUME_TAB','COMMON',1,'',0),"
            + "(3,'Rare_Blade_01','EQUIPMENT_TAB','RARE',50,'MAIN_WEAPON',100)");
        st.execute("INSERT INTO ItemInfo(row_id,Id,InventoryTab,UsableInfo_UseEffect,UsableInfo_Params_key,"
            + "UsableInfo_Params_value,UsableInfo_TargetLimitGrade,UsableInfo_TargetLimitItemLevel,UsableInfo_LimitLevel) VALUES"
            + "(4,'Reforge_Stone_01','CONSUME_TAB','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)')");
        st.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
            + "(10,1,0,0,70001,0,'Material_Ore',1,'COMMON',0,10,0,3),"
            + "(11,1,0,0,70002,0,'Rare_Blade_01',3,'RARE',50,1,0,0),"
            + "(12,1,1,1,70003,0,'Rare_Blade_01',3,'RARE',40,1,0,0),"
            + "(13,1,2,2,70004,0,'Rare_Blade_01',3,'RARE',60,1,0,0),"
            + "(14,1,0,0,70005,0,'Reforge_Stone_01',4,'COMMON',0,2,0,1)");
      }

      // 1. Guild creation (solo=false)
      var guildChange = new org.jfzr.data.dao.GuildDao(db).create(1L, "NonSoloGuild", "Hello");
      if (guildChange.result() != 0 || !guildChange.changed()) {
        throw new AssertionError("non-solo guild creation failed: " + guildChange.result());
      }
      checks++;

      // 2. Bank deposit (> 0xFFFFFFFFL), withdraw, and expand (solo=false)
      var bank = new org.jfzr.economy.BankService(db);
      long bigTransfer = 5_000_000_000L;
      long withdrawAmount = 1_000_000_000L;
      var deposited = bank.putGold(1L, 0, bigTransfer);
      var withdrawn = bank.takeGold(1L, 0, withdrawAmount);
      var expanded = bank.expand(1L, 0);
      if (deposited.bankGold() != bigTransfer || withdrawn.bankGold() != bigTransfer - withdrawAmount
          || expanded.capacity() <= 0) {
        throw new AssertionError("non-solo bank operations failed");
      }
      checks++;

      // 3. Crafting (solo=false)
      var crafted = new org.jfzr.economy.CraftingService(db, resource).craft(1L, "NPC_Smith", 1, 1, 0.0);
      if (crafted.fee() != 500) {
        throw new AssertionError("non-solo craft fee mismatch: " + crafted.fee());
      }
      checks++;

      // 4. Repair (single-item repairOne, full-durability zero-fee repair, batch repairAll) and Identify (direct instance + bag + catalyst)
      var repairAndOption = new org.jfzr.economy.RepairAndOptionService(db, resource);
      var singleRepair = repairAndOption.repair(1L, 11L);
      var zeroRepair = repairAndOption.repair(1L, 11L);
      var allRepair = repairAndOption.repairAll(1L);
      if (singleRepair.fee() <= 0 || zeroRepair.fee() != 0 || allRepair.fee() <= 0) {
        throw new AssertionError("non-solo repair fees unexpected");
      }
      checks++;

      var directIdentify = repairAndOption.identify(1L, 11L, (Long) null, 11L);
      var bagIdentify = repairAndOption.identifyBag(1L, 0, 1, 12L);
      var catalystReforge = repairAndOption.identify(1L, 11L, 14L, 13L);
      if (directIdentify.rolls().isEmpty() || bagIdentify.rolls().isEmpty() || catalystReforge.rolls().isEmpty()) {
        throw new AssertionError("non-solo identify results empty");
      }
      checks++;

      try (var obs = db.open()) {
        long finalGold = UnifiedGameLedgerRepository.scalar(obs, "SELECT gold FROM game_character WHERE id=1");
        if (legacyFallback) {
          if (StockIdentity.table(obs, "economy_double_entry_journal")) {
            throw new AssertionError("legacyFallback=true must skip creating/writing ledger journal");
          }
          checks++;
          return checks;
        }
        // Verify all pairs balanced and no empty settlements
        long unbalanced = UnifiedGameLedgerRepository.scalar(obs, """
            SELECT count(*) FROM (
              SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
              HAVING count(*)<>2 OR sum(delta_amount)<>0 OR sum(side)<>0
            )
            """);
        if (unbalanced != 0) {
          throw new AssertionError("unbalanced non-solo double-entry journal: " + unbalanced);
        }
        checks++;
        // Verify each opcode row count
        long guildRows = UnifiedGameLedgerRepository.scalar(obs, JOURNAL + " WHERE reason_opcode=0x1080 AND sink_account='system:guild_creation'");
        long bankDepRows = UnifiedGameLedgerRepository.scalar(obs, JOURNAL + " WHERE reason_opcode=0xA1F5");
        long bankDepTotal = UnifiedGameLedgerRepository.scalar(obs, "SELECT coalesce(sum(delta_amount),0) FROM economy_double_entry_journal WHERE reason_opcode=0xA1F5 AND side=1");
        long bankWdrRows = UnifiedGameLedgerRepository.scalar(obs, JOURNAL + " WHERE reason_opcode=0xBD4D");
        long bankWdrTotal = UnifiedGameLedgerRepository.scalar(obs, "SELECT coalesce(sum(delta_amount),0) FROM economy_double_entry_journal WHERE reason_opcode=0xBD4D AND side=1");
        long bankExpRows = UnifiedGameLedgerRepository.scalar(obs, JOURNAL + " WHERE reason_opcode=0xE060 AND sink_account='system:bank_expansion'");
        long craftRows = UnifiedGameLedgerRepository.scalar(obs, JOURNAL + " WHERE reason_opcode=0xE4E4 AND sink_account='system:craft'");
        long repairRows = UnifiedGameLedgerRepository.scalar(obs, JOURNAL + " WHERE reason_opcode=0xD1E1 AND sink_account='system:repair'");
        long identifyRows = UnifiedGameLedgerRepository.scalar(obs, JOURNAL + " WHERE reason_opcode=0x2845 AND sink_account='system:identify'");
        long catalystRows = UnifiedGameLedgerRepository.scalar(obs, JOURNAL + " WHERE reason_opcode=0xDAFF AND sink_account='system:reforge'");
        if (guildRows != 2 || bankDepRows != 6 || bankDepTotal != bigTransfer
            || bankWdrRows != 2 || bankWdrTotal != withdrawAmount || bankExpRows != 2
            || craftRows != 2 || repairRows != 4 || identifyRows != 4 || catalystRows != 2) {
          throw new AssertionError("non-solo ledger row counts mismatch: guild=" + guildRows
              + " dep=" + bankDepRows + "(" + bankDepTotal + ") wdr=" + bankWdrRows + "(" + bankWdrTotal + ")"
              + " exp=" + bankExpRows + " craft=" + craftRows + " repair=" + repairRows
              + " identify=" + identifyRows + " catalyst=" + catalystRows);
        }
        checks++;
        // Verify last GOLD balance_after on character:1 matches game_character.gold
        long lastLedgerGold = UnifiedGameLedgerRepository.scalar(obs, """
            SELECT balance_after FROM economy_double_entry_journal
            WHERE asset_type='GOLD' AND ((source_account='character:1' AND side=-1) OR (sink_account='character:1' AND side=1))
            ORDER BY tx_id DESC, pair_no DESC LIMIT 1
            """);
        if (lastLedgerGold != finalGold) {
          throw new AssertionError("ledger gold mismatch: ledger=" + lastLedgerGold + " wallet=" + finalGold);
        }
        checks++;
      }
    }
    return checks;

  private static void verifyCashCreditCapAndShortWindowIdempotency(int[] checks) throws Exception {
    Path dir = Files.createTempDirectory("zenith-cash-credit-cap-");
    Path dbPath = dir.resolve("cash-chain.db");
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedCashAndStorageSchema(db);
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("UPDATE cash_product SET is_refundable=1 WHERE product_id='prod_solo_mix'");
      }
      var featureDb = new org.jfzr.feature.FeatureDb(db);
      var service = new org.jfzr.feature.FeatureService(featureDb);
      var stateDao = new P12WaveStateDao(db);

      // 1. 全链路对账守恒：0xC30D 购买 -> 0x5706 撤单退款 -> 0x1BAD 返利领取
      long initCash = 1000L;
      long initBound = 40L;
      var buy = service.purchase(1L, 101L, "prod_solo_mix");
      assertCashCheck(checks, buy.ok() && buy.cashAfter() == 932, "全链路 0xC30D 购买成功");

      long storageId;
      try (var conn = db.open()) {
        storageId = UnifiedGameLedgerRepository.scalar(
            conn, "SELECT id FROM character_cash_storage WHERE character_id=101 AND status='STORED'");
      }
      var cancelOut = new HashMap<String, Object>();
      P12EconomyService.handleWave2(
          stateDao,
          101,
          new Session("chain-sess", new EmbeddedChannel(), org.jfzr.session.Stage.GAME),
          "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE, new PacketWriter().u64(storageId).toByteArray()),
          cancelOut);
      assertCashCheck(checks, Integer.valueOf(0).equals(cancelOut.get("Result")), "全链路 0x5706 撤单退款成功");

      // 确保有待领取返利并执行 0x1BAD 返利领取
      try (var conn = db.open(); var st = conn.createStatement()) {
        if (UnifiedGameLedgerRepository.scalar(
            conn, "SELECT count(*) FROM p12_cashshop_point_ledger WHERE account_id=1 AND status='PENDING'") == 0L) {
          st.execute("""
              INSERT INTO p12_cashshop_point_ledger(account_id,character_id,purchase_log_id,oid_product,
                spent_points,rebate_points,status,created_at)
              VALUES (1,101,1,2001,68,25,'PENDING',1000)
              """);
        }
      }
      var rebate = P12EconomyService.claimCashShopPointRebates(stateDao, 101);
      assertCashCheck(checks, rebate.claimed() && rebate.claimedPoints() > 0L, "全链路 0x1BAD 返利领取成功");

      try (var conn = db.open()) {
        long actualCash = UnifiedGameLedgerRepository.scalar(conn, "SELECT cash_point FROM account WHERE id=1");
        long actualBound = UnifiedGameLedgerRepository.scalar(conn, "SELECT bound_cash_point FROM account WHERE id=1");
        long netCash = UnifiedGameLedgerRepository.scalar(conn, """
            SELECT COALESCE(SUM(
              CASE WHEN side=-1 AND source_account='account:1' THEN delta_amount
                   WHEN side=1 AND sink_account='account:1' THEN delta_amount
                   ELSE 0 END), 0)
            FROM economy_cash_double_entry_journal WHERE asset_type='CASH'
            """);
        long netBound = UnifiedGameLedgerRepository.scalar(conn, """
            SELECT COALESCE(SUM(
              CASE WHEN side=-1 AND source_account='account:1' THEN delta_amount
                   WHEN side=1 AND sink_account='account:1' THEN delta_amount
                   ELSE 0 END), 0)
            FROM economy_cash_double_entry_journal WHERE asset_type='BOUND_CASH'
            """);
        assertCashCheck(checks, netCash == actualCash - initCash,
            "全链路 CASH 账本净变动与账户差额严格一致: net=" + netCash + " diff=" + (actualCash - initCash));
        assertCashCheck(checks, netBound == actualBound - initBound,
            "全链路 BOUND_CASH 账本净变动与账户差额严格一致: net=" + netBound + " diff=" + (actualBound - initBound));
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM (SELECT tx_id,pair_no FROM economy_cash_double_entry_journal"
                + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
            "全链路复式分录借贷严格配平");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT balance FROM economy_cash_system_account WHERE account='system:cash_shop_refund' AND asset='CASH'") < 0L,
            "退款系统科目负余额合法入账");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT balance FROM economy_cash_system_account WHERE account='system:cash_shop_rebate' AND asset='CASH'") < 0L,
            "返利系统科目负余额合法入账");

        // 2. 上限溢出拦截：cash_point = Integer.MAX_VALUE - 10，尝试退款 100 与领返利 100
        long nearCap = Integer.MAX_VALUE - 10L;
        long journalRowsBeforeCap = UnifiedGameLedgerRepository.scalar(
            conn, "SELECT count(*) FROM economy_cash_double_entry_journal");
        try (var st = conn.createStatement()) {
          st.execute("UPDATE account SET cash_point=" + nearCap + " WHERE id=1");
          st.execute("""
              INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,stack_count)
              VALUES (101,10,'Cash_Potion','prod_solo_mix','STORED','PURCHASE',1,3)
              """);
          st.execute("""
              INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result)
              VALUES (1,101,'prod_solo_mix',100,900,'OK')
              """);
          st.execute("""
              INSERT INTO p12_cashshop_point_ledger(account_id,character_id,purchase_log_id,oid_product,
                spent_points,rebate_points,status,created_at)
              VALUES (1,101,999,2001,1000,100,'PENDING',2000)
              """);
        }
        long overflowStorageId = UnifiedGameLedgerRepository.scalar(
            conn, "SELECT max(id) FROM character_cash_storage WHERE character_id=101 AND status='STORED'");
        var capCancelOut = new HashMap<String, Object>();
        P12EconomyService.handleWave2(
            stateDao,
            101,
            new Session("cap-sess", new EmbeddedChannel(), org.jfzr.session.Stage.GAME),
            "CashShopSystem",
            new Packet(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE, new PacketWriter().u64(overflowStorageId).toByteArray()),
            capCancelOut);
        assertCashCheck(checks, !Integer.valueOf(0).equals(capCancelOut.get("Result")), "溢出退款被原子拒绝");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, "SELECT cash_point FROM account WHERE id=1") == nearCap,
            "溢出退款拒绝后余额保持 Integer.MAX_VALUE - 10");

        var capRebate = P12EconomyService.claimCashShopPointRebates(stateDao, 101);
        assertCashCheck(checks, !capRebate.claimed(), "溢出返利领取被原子拒绝");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, "SELECT cash_point FROM account WHERE id=1") == nearCap,
            "溢出返利拒绝后余额保持 Integer.MAX_VALUE - 10");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(
            conn, "SELECT count(*) FROM economy_cash_double_entry_journal") == journalRowsBeforeCap,
            "溢出拒绝未产生任何脏分录");

        // 3. 短窗 3 秒重复发包幂等拦截：0xE036 染色直购
        try (var st = conn.createStatement()) {
          st.execute("UPDATE account SET cash_point=1000 WHERE id=1");
        }
        var clockMs = new java.util.concurrent.atomic.AtomicLong(10_000L);
        var window = new CashPointJournal.ReplayKeyWindow(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clockMs::get);
        var sessionDao = new org.jfzr.data.dao.SessionValuesDao(db);
        String dyeKey1 = org.jfzr.data.dao.SessionValuesDao.resolveDyeRequestKey(window, 1L, 101L, 5001L);
        var dyeFirst = sessionDao.buyDye(1L, 101L, 5001L, dyeKey1);
        assertCashCheck(checks, dyeFirst.success() && dyeFirst.cash() == 920, "0xE036 首次购买成功");
        clockMs.set(11_500L);
        String dyeKey2 = org.jfzr.data.dao.SessionValuesDao.resolveDyeRequestKey(window, 1L, 101L, 5001L);
        assertCashCheck(checks, dyeKey1.equals(dyeKey2), "3 秒窗口内 0xE036 生成相同 requestKey");
        boolean dyeDupRejected = false;
        try {
          sessionDao.buyDye(1L, 101L, 5001L, dyeKey2);
        } catch (BusinessRejectionException expected) {
          dyeDupRejected = "Duplicate cash settlement".equals(expected.getMessage());
        }
        assertCashCheck(checks, dyeDupRejected, "0xE036 3 秒内重复发包被 Duplicate cash settlement 拒绝");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, "SELECT cash_point FROM account WHERE id=1") == 920L,
            "0xE036 重复发包拦截后余额仅扣一次");
        clockMs.set(13_000L);
        String dyeKey3 = org.jfzr.data.dao.SessionValuesDao.resolveDyeRequestKey(window, 1L, 101L, 5001L);
        var dyeAfterWindow = sessionDao.buyDye(1L, 101L, 5001L, dyeKey3);
        assertCashCheck(checks, dyeAfterWindow.success() && dyeAfterWindow.cash() == 840,
            "超过 3 秒窗口后 0xE036 可再次正常购买");
      }
    }

  private static int nonSoloGuildCreationLedger() throws Exception {
    int[] checks = {0};
    Path dir = Files.createTempDirectory("zenith-nonsolo-guild-");
    try (var db = new Database(dir.resolve("guild.db").toString(), SoloBalance.VANILLA)) {
      assertCashCheck(checks, !db.solo().enabled() && UnifiedGameLedgerRepository.enabled(),
          "non-solo guild creation test requires solo=false and unified ledger enabled");
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY,guild_id TEXT UNIQUE,promotion,"
            + "master_character_id,level DEFAULT 1,capacity,novice DEFAULT 0,hidden DEFAULT 0,"
            + "notice_title DEFAULT '',notice_content DEFAULT '',notice_writer DEFAULT '',notice_time DEFAULT 0)");
        st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,grade,joined_at)");
        st.execute("CREATE TABLE guild_application(guild_id INTEGER,character_id INTEGER,memo,created_at,"
            + "PRIMARY KEY(guild_id,character_id))");
        st.execute("CREATE TABLE guild_invitation(character_id INTEGER)");
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,gold INTEGER)");
        st.execute("CREATE TABLE guild_rule(key,value)");
        st.execute("INSERT INTO game_character VALUES(101,30,1000),(102,30,800),(103,30,50),(104,30,600)");
        st.execute("INSERT INTO guild_rule VALUES('MaxGuildIdLength','12'),('MaxPromotion','32'),"
            + "('GuildCreatableLevel','20'),('CostToCreateGuild','250'),"
            + "('DefaultMaxGuildMember','8'),('MaxApplicantCount','8')");
      }
      var guilds = new org.jfzr.data.dao.GuildDao(db);
      var created = guilds.create(101L, "VanillaPaid", "memo");
      assertCashCheck(checks, created.changed() && created.result() == 0 && created.guild() != null,
          "non-solo paid guild creation succeeded");
      String reqKey = "guild:creation:gold:" + created.guild().oid();
      // Duplicate name and insufficient gold must not write any ledger rows
      var duplicate = guilds.create(102L, "VanillaPaid", "memo");
      var poor = guilds.create(103L, "TooPoor", "memo");
      assertCashCheck(checks, !duplicate.changed() && duplicate.result() == 4, "duplicate guild name rejected");
      assertCashCheck(checks, !poor.changed() && poor.result() == 5, "insufficient gold rejected");
      // Legacy fallback disabled ledger skips GuildGoldJournal while still debiting gold
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      try {
        assertCashCheck(checks, !UnifiedGameLedgerRepository.enabled(), "legacyFallback disables unified ledger");
        var legacy = guilds.create(104L, "LegacyPaid", "memo");
        assertCashCheck(checks, legacy.changed() && legacy.result() == 0,
            "non-solo paid guild creation succeeds when ledger disabled");
      } finally {
        System.clearProperty("jfzr.ledger.legacyFallback");
      }
      // Free creation (CostToCreateGuild == 0) must succeed without writing ledger rows
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("UPDATE guild_rule SET value='0' WHERE key='CostToCreateGuild'");
      }
      var free = guilds.create(102L, "VanillaFree", "memo");
      assertCashCheck(checks, free.changed() && free.result() == 0, "non-solo free guild creation succeeded");

      try (var conn = db.open()) {
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT gold FROM game_character WHERE id=101") == 750L, "paid creator gold debited by 250");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT gold FROM game_character WHERE id=102") == 800L, "free creator gold unchanged");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT gold FROM game_character WHERE id=103") == 50L, "rejected creator gold unchanged");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT gold FROM game_character WHERE id=104") == 350L, "legacy creator gold debited by 250");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_ledger_tx") == 1L, "exactly one guild creation ledger tx");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=4224 AND request_key=?", reqKey) == 1L,
            "guild creation tx has opcode 0x1080 and request_key");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM economy_double_entry_journal") == 2L,
            "exactly two journal rows (no entries for free or failed creations)");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key=? AND j.reason_opcode=4224
              AND j.source_account='character:101' AND j.sink_account='system:guild_creation'
              AND j.asset_type='GOLD' AND j.item_uid=0
              AND j.side=-1 AND j.delta_amount=-250 AND j.balance_after=750
            """, reqKey) == 1L, "non-solo guild creation debit leg matches wallet");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key=? AND j.reason_opcode=4224
              AND j.source_account='character:101' AND j.sink_account='system:guild_creation'
              AND j.asset_type='GOLD' AND j.item_uid=0
              AND j.side=1 AND j.delta_amount=250 AND j.balance_after=250
            """, reqKey) == 1L, "non-solo guild creation credit leg matches system account");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT balance FROM economy_system_account WHERE account='system:guild_creation' AND asset='GOLD'") == 250L,
            "system:guild_creation GOLD balance conserved");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn, """
            SELECT count(*) FROM (
              SELECT tx_id,pair_no FROM economy_double_entry_journal
              GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0 OR sum(side)<>0
            )
            """) == 0L, "non-solo guild creation double-entry pairs balanced");
        assertCashCheck(checks, UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM pragma_foreign_key_check") == 0L,
            "clean foreign keys after non-solo guild creation ledger checks");
      }
    }
    return checks[0];

  private static int liveTradeZenithLedger() throws Exception {
    int total = 0;
    try (var fx = new LedgerFixture()) {
      fx.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
      new P12WaveStateDao(fx.db).runAtomic(false, conn -> null);
      liveTradeCurrencyAndFee(fx);
      liveTradeItemsSplitAndUidCollision(fx);
      liveTradeRollbackAndReplay(fx);
      fx.audit();
      total += fx.checks();
    }
    try (var fx = new LedgerFixture()) {
      fx.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
      liveTradeLegacyFallbackDisabled(fx);
      total += fx.checks();
    }
    return total;
  }

  private static void liveTradeCurrencyAndFee(LedgerFixture fx) throws Exception {
    fx.exec("UPDATE game_character SET gold=5000, dia=200 WHERE id=1");
    fx.exec("UPDATE game_character SET gold=1000, dia=0 WHERE id=2");
    var chA = new EmbeddedChannel();
    var chB = new EmbeddedChannel();
    try {
      Session onlineAlice = new Session("live-ledger-a", chA, null);
      onlineAlice.account("LedgerAlice");
      onlineAlice.characterId(1);
      Session onlineBob = new Session("live-ledger-b", chB, null);
      onlineBob.account("LedgerBob");
      onlineBob.characterId(2);
      var dao = new P12WaveStateDao(fx.db);
      var svc = new TradeTransactionService(fx.db);
      var openRes = new HashMap<String, Object>();
      P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
          LedgerFixture.signed(0xFDC8, RoleListBuilder.wstr("LedgerBob")), openRes);
      fx.check("LedgerBob".equals(openRes.get("Target")), "live currency trade opened");
      var ansRes = new HashMap<String, Object>();
      P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
          LedgerFixture.signed(0xA631, ints(0)), ansRes);
      fx.check(!Integer.valueOf(1).equals(ansRes.get("Result")), "live currency trade accepted");
      var putRes = new HashMap<String, Object>();
      P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
          LedgerFixture.signed(0x410E, ints(1000, 100)), putRes);
      fx.check(Integer.valueOf(1000).equals(putRes.get("Gold"))
          && Integer.valueOf(100).equals(putRes.get("Dia")), "live currency offer escrowed");
      var active = svc.getActiveTradeForCharacter(1L);
      String tradeId = active.tradeId();
      int ver = active.version();
      fx.exec("UPDATE trade_sessions SET offer_updated_ms = offer_updated_ms - 5000 WHERE trade_id=?", tradeId);
      var firstRes = new HashMap<String, Object>();
      P12SocialService.handleWave3(dao, 1, onlineAlice, "TradeSystem",
          LedgerFixture.signed(0xD57C, ints(ver)), firstRes);
      fx.check("LedgerAlice".equals(firstRes.get("Confirmer")), "live currency firstConfirm");
      var secondRes = new HashMap<String, Object>();
      P12SocialService.handleWave3(dao, 2, onlineBob, "TradeSystem",
          LedgerFixture.signed(0x5005, ints(ver + 1)), secondRes);
      fx.check(Integer.valueOf(0).equals(secondRes.get("Result")), "live currency secondConfirm settled");
      fx.wallet(1, 4000, 100);
      fx.wallet(2, 2000, 95);
      String key = "trade:" + tradeId;
      long txId = fx.value(
          "SELECT tx_id FROM economy_ledger_tx WHERE reason_opcode=0x5005 AND request_key=?", key);
      fx.check(fx.value(JOURNAL + " WHERE tx_id=?", txId) == 10L, "live trade 10 journal rows");
      fx.check(fx.value(JOURNAL + " WHERE tx_id=? AND asset_type='GOLD'", txId) == 4L, "4 GOLD rows");
      fx.check(fx.value(JOURNAL + " WHERE tx_id=? AND asset_type='DIA'", txId) == 6L, "6 DIA rows");
      for (String asset : new String[] {"GOLD", "DIA"}) {
        long escrowNet = fx.value("""
            SELECT coalesce(sum(CASE
              WHEN sink_account=? AND side=1 THEN delta_amount
              WHEN source_account=? AND side=-1 THEN delta_amount
              ELSE 0 END), 0)
            FROM economy_double_entry_journal WHERE tx_id=? AND asset_type=?
            """, key, key, txId, asset);
        fx.check(escrowNet == 0L, "live trade escrow net zero for " + asset);
      }
      fx.check(fx.value(
          "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'") == 5L,
          "live trade DIA fee accumulated to 5");
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void liveTradeItemsSplitAndUidCollision(LedgerFixture fx) throws Exception {
    fx.insert(1, 0, 0, 7101L, 3, 1);
    fx.insert(1, 1, 0, 7102L, 2, 10);
    fx.insert(2, 0, 0, 7201L, 3, 1);
    var svc = new TradeTransactionService(fx.db);
    String tradeId = svc.beginOpenTrade(1L, 2L, "LedgerBob").tradeId();
    svc.putItem(1L, tradeId, 0, 0, 1, 7101L);
    svc.putItem(1L, tradeId, 1, 0, 4, 7102L);
    svc.putItem(2L, tradeId, 0, 0, 1, 7201L);
    // Inject UID collision for 7201 while it is HELD in escrow so commit must reallocate its UID.
    fx.insert(3, 0, 0, 7201L, 3, 1);
    int ver = svc.getSession(tradeId).version();
    fx.exec("UPDATE trade_sessions SET offer_updated_ms = offer_updated_ms - 5000 WHERE trade_id=?", tradeId);
    svc.firstConfirm(1L, tradeId, ver);
    var settled = svc.secondConfirmAndSettle(2L, tradeId, ver + 1);
    fx.check("COMMITTED".equals(settled.status()), "item/split/collision trade committed");
    long splitPotionUid = fx.value("""
        SELECT COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)
        FROM character_inventory WHERE character_id=2 AND item_id='Potion' AND stack_count=4
        """);
    long reallocatedBladeUid = fx.value("""
        SELECT COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)
        FROM character_inventory WHERE character_id=1 AND item_id='Blade'
        """);
    fx.check(splitPotionUid != 7102L, "split stack received distinct UID");
    fx.check(reallocatedBladeUid != 7201L, "colliding blade UID was reallocated");
    StockIdentity.assertStack(fx.observer, 2L, 7101L, "Blade", 1);
    StockIdentity.assertStack(fx.observer, 2L, splitPotionUid, "Potion", 4);
    StockIdentity.assertStack(fx.observer, 1L, 7102L, "Potion", 6);
    StockIdentity.assertStack(fx.observer, 1L, reallocatedBladeUid, "Blade", 1);
    long txId = fx.value(
        "SELECT tx_id FROM economy_ledger_tx WHERE reason_opcode=0x5005 AND request_key=?",
        "trade:" + tradeId);
    fx.check(fx.value(JOURNAL + " WHERE tx_id=?", txId) == 6L, "3 transferred items = 6 journal rows");
    fx.check(fx.value(JOURNAL
        + " WHERE tx_id=? AND source_account='character:1' AND sink_account='character:2'"
        + " AND asset_type='ITEM:Blade' AND item_uid=7101 AND side=1 AND delta_amount=1", txId) == 1L,
        "full blade transfer recorded");
    fx.check(fx.value(JOURNAL
        + " WHERE tx_id=? AND source_account='character:1' AND sink_account='character:2'"
        + " AND asset_type='ITEM:Potion' AND item_uid=? AND side=1 AND delta_amount=4",
        txId, splitPotionUid) == 1L, "split potion transfer recorded with split UID");
    fx.check(fx.value(JOURNAL
        + " WHERE tx_id=? AND source_account='character:2' AND sink_account='character:1'"
        + " AND asset_type='ITEM:Blade' AND item_uid=? AND side=1 AND delta_amount=1",
        txId, reallocatedBladeUid) == 1L, "colliding blade transfer recorded with reallocated UID");
    fx.check(fx.value(JOURNAL + " WHERE tx_id=? AND item_uid=7201", txId) == 0L,
        "old collided UID absent from journal");
  }

  private static void liveTradeRollbackAndReplay(LedgerFixture fx) throws Exception {
    fx.insert(1, 0, 5, 7301L, 3, 1);
    var svc = new TradeTransactionService(fx.db);
    String tradeId = svc.beginOpenTrade(1L, 2L, "LedgerBob").tradeId();
    svc.putCurrencyOffer(1L, tradeId, 300L, 40L);
    svc.putCurrencyOffer(2L, tradeId, 200L, 20L);
    svc.putItem(1L, tradeId, 0, 5, 1, 7301L);
    int ver = svc.getSession(tradeId).version();
    fx.exec("UPDATE trade_sessions SET offer_updated_ms = offer_updated_ms - 5000 WHERE trade_id=?", tradeId);
    svc.firstConfirm(1L, tradeId, ver);
    long txCountBefore = fx.value("SELECT count(*) FROM economy_ledger_tx");
    long journalBefore = fx.value(JOURNAL);
    long aliceGoldBefore = fx.value("SELECT gold FROM game_character WHERE id=1");
    long aliceDiaBefore = fx.value("SELECT dia FROM game_character WHERE id=1");
    long bobGoldBefore = fx.value("SELECT gold FROM game_character WHERE id=2");
    long bobDiaBefore = fx.value("SELECT dia FROM game_character WHERE id=2");
    fx.exec("CREATE TRIGGER fail_live_trade_ledger BEFORE INSERT ON economy_double_entry_journal "
        + "BEGIN SELECT RAISE(ABORT, 'injected live trade ledger failure'); END");
    boolean failed = false;
    try {
      svc.secondConfirmAndSettle(2L, tradeId, ver + 1);
    } catch (SQLException expected) {
      failed = expected.getMessage().contains("injected live trade ledger failure");
    } finally {
      fx.exec("DROP TRIGGER fail_live_trade_ledger");
    }
    fx.check(failed, "ledger trigger aborted live trade settlement");
    fx.check("FIRST_CONFIRMED".equals(svc.getSession(tradeId).status()),
        "trade_sessions rolled back to FIRST_CONFIRMED");
    fx.check(fx.value("SELECT count(*) FROM trade_escrow_items WHERE trade_id=? AND state='HELD'", tradeId) == 1L,
        "trade_escrow_items remained HELD");
    fx.check(fx.value("SELECT count(*) FROM trade_escrow_currency WHERE trade_id=? AND state='HELD'", tradeId) == 4L,
        "trade_escrow_currency remained HELD");
    fx.wallet(1, aliceGoldBefore, aliceDiaBefore);
    fx.wallet(2, bobGoldBefore, bobDiaBefore);
    fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE item_serial=7301") == 0L,
        "escrowed item not partially restored");
    fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx") == txCountBefore,
        "no orphan economy_ledger_tx header");
    fx.check(fx.value(JOURNAL) == journalBefore, "no partial journal rows");

    var retry = svc.secondConfirmAndSettle(2L, tradeId, ver + 1);
    fx.check("COMMITTED".equals(retry.status()), "retry after trigger removal succeeded");
    fx.wallet(1, aliceGoldBefore + 200L, aliceDiaBefore + 19L);
    fx.wallet(2, bobGoldBefore + 300L, bobDiaBefore + 38L);
    StockIdentity.assertStack(fx.observer, 2L, 7301L, "Blade", 1);
    fx.check(fx.value(
        "SELECT balance FROM economy_system_account WHERE account='system:trade_fee' AND asset='DIA'") == 8L,
        "bilateral live trade DIA fees accumulated (5 + 3 = 8)");

    boolean duplicateRejected = false;
    try (var tx = new WriteTxn(fx.observer)) {
      try {
        TradeJournal.recordLiveSettlement(fx.observer, tradeId, 1L, 2L,
            new long[] {300L, 40L}, new long[] {200L, 20L},
            new long[] {aliceGoldBefore + 300L, aliceDiaBefore + 40L},
            new long[] {bobGoldBefore + 200L, bobDiaBefore + 20L},
            new long[] {aliceGoldBefore + 200L, aliceDiaBefore + 19L},
            new long[] {bobGoldBefore + 300L, bobDiaBefore + 38L},
            List.of());
      } catch (BusinessRejectionException expected) {
        duplicateRejected = true;
      }
      tx.rollback();
    }
    fx.check(duplicateRejected, "duplicate trade request_key rejected");
  }

  private static void liveTradeLegacyFallbackDisabled(LedgerFixture fx) throws Exception {
    fx.exec("UPDATE game_character SET gold=5000, dia=200 WHERE id=1");
    fx.exec("UPDATE game_character SET gold=1000, dia=0 WHERE id=2");
    fx.insert(1, 0, 0, 7401L, 3, 1);
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      fx.check(!UnifiedGameLedgerRepository.enabled(), "ledger disabled under legacyFallback=true");
      var svc = new TradeTransactionService(fx.db);
      String tradeId = svc.beginOpenTrade(1L, 2L, "LedgerBob").tradeId();
      svc.putCurrencyOffer(1L, tradeId, 500L, 100L);
      svc.putItem(1L, tradeId, 0, 0, 1, 7401L);
      int ver = svc.getSession(tradeId).version();
      fx.exec("UPDATE trade_sessions SET offer_updated_ms = offer_updated_ms - 5000 WHERE trade_id=?", tradeId);
      svc.firstConfirm(1L, tradeId, ver);
      var settled = svc.secondConfirmAndSettle(2L, tradeId, ver + 1);
      fx.check("COMMITTED".equals(settled.status()), "legacyFallback live trade committed");
      fx.wallet(1, 4500, 100);
      fx.wallet(2, 1500, 95);
      fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=7401") == 2L,
          "legacyFallback item transferred to Bob");
      fx.check(!StockIdentity.table(fx.observer, "economy_double_entry_journal"),
          "legacyFallback did not create or write ledger tables");
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
  }
}
