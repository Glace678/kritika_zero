// 【模块职责】复现 L077 邮件回退绕过 MaxPossessionLimit 基线漏洞，并验证 L077_MarketPossessionLimitGuard 全部不变量。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 Phase9GameplayRouter、Phase9Endgame、MailService 与 L077 防线胶囊。
// 【线程模型与不变量】每次运行独占临时库；32 线程并发齐射下严格精确 1 次成功、0 异常泄漏、总持有量不超上限。
// 【安全修改指南】以 javac --release 21 编译并以 java -ea org.jfzr.redteam.race.L077_MaxPossessionBypassTest 运行。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.redteam.guards.L077_MarketPossessionLimitGuard;
import org.jfzr.redteam.guards.L077_MarketPossessionLimitGuard.CheckResult;
import org.jfzr.redteam.guards.L077_MarketPossessionLimitGuard.PossessionLimitExceededException;
import org.jfzr.util.SlotKey;

public final class L077_MaxPossessionBypassTest {
  private static final long BASE_EPOCH_SEC = 1_800_000_000L;
  private static final String AVATAR_LIMITED = "Avatar_Limited_Crown";
  private static final String MATERIAL_LIMITED = "Material_Limited_Token";
  private static final String MATERIAL_TRIPLE = "Material_Limited_Triple";
  private static final String MATERIAL_UNLIMITED = "Material_Unlimited_Ore";
  private static final String AVATAR_FILLER = "Avatar_Filler_Item";
  private static final int CONCURRENCY = 32;
  private static int assertions;

  private L077_MaxPossessionBypassTest() {}

  public static void main(String[] args) throws Exception {
    String prevLegacy = System.getProperty("jfzr.ledger.legacyFallback");
    Path tempDir = Files.createTempDirectory("l077-max-possession-");
    try {
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      testGuardSelfTest();
      testBaselineAvatarLimitedBypassToThree(tempDir);
      testBaselineMaterialLimitedBypassToTwo(tempDir);
      testGuardAllowsLegitimateFullBagFallbackAndCountsPendingMail(tempDir);
      testGuardMultiSourceAccountingAndBoundaries(tempDir);
      testGuard32ThreadConcurrentNormalBagIdempotency(tempDir);
      testGuard32ThreadConcurrentFullBagMailFallbackIdempotency(tempDir);
      testGuard32ThreadReadOnlyEvaluateIdempotency(tempDir);
      System.out.printf("PASS L077_MaxPossessionBypassTest assertions=%d%n", assertions);
    } finally {
      restoreProp("jfzr.ledger.legacyFallback", prevLegacy);
    }
  }

  private static void testGuardSelfTest() {
    check(L077_MarketPossessionLimitGuard.selfTest(), "L077_MarketPossessionLimitGuard.selfTest");
  }

  private static void testBaselineAvatarLimitedBypassToThree(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("baseline-avatar.db"))) {
      var mailService = new MailService(db);
      for (int round = 0; round < 3; round++) {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC + round * 1800L), ZoneOffset.UTC);
        var buyer = new Phase9Endgame(db, 101L, dir.toString(), clock);
        List<Phase9Endgame.Offer> offers = buyer.market();
        Phase9Endgame.Offer crownOffer = findOffer(offers, AVATAR_LIMITED);
        check(dispatchP9(buyer, 0x3356, crownOffer.id(), 1) == 0, "0x3356 购买 Avatar_Limited_Crown round=" + round);
        if (round >= 1) {
          claimUnclaimedMailsForItem(db, mailService, 101L, AVATAR_LIMITED);
        }
      }
      long held = queryLong(
          db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101 AND item_id=?",
          AVATAR_LIMITED);
      check(held == 3L, "基线探针证实 Avatar_Limited_Crown (MaxPossessionLimit=1) 可经邮件回退叠加至 3 件，实测=" + held);

      // 同一状态下防线胶囊必须立即拦截后续购买
      try (Connection conn = db.open()) {
        CheckResult res = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, AVATAR_LIMITED, 1);
        check(!res.allowed() && res.inventoryCount() == 3L && res.maxPossessionLimit() == 1,
            "防线胶囊对已超限角色返回明确拒绝");
        expectThrows(
            PossessionLimitExceededException.class,
            () -> L077_MarketPossessionLimitGuard.requireWithinPossessionLimit(conn, 101L, AVATAR_LIMITED, 1),
            "已满额角色调用 requireWithinPossessionLimit 必须抛出 PossessionLimitExceededException");
      }
    }
  }

  private static void testBaselineMaterialLimitedBypassToTwo(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("baseline-material.db"))) {
      Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC), ZoneOffset.UTC);
      var buyer = new Phase9Endgame(db, 101L, dir.toString(), clock);
      var mailService = new MailService(db);

      // 第 1 件通过 0x3356 限时市场正常入包
      Phase9Endgame.Offer tokenOffer = findOffer(buyer.market(), MATERIAL_LIMITED);
      check(dispatchP9(buyer, 0x3356, tokenOffer.id(), 1) == 0, "0x3356 购买第 1 件 Material_Limited_Token");
      check(inventoryCount(db, 101L, MATERIAL_LIMITED) == 1L, "第 1 件正常入包");

      // 第 2 件通过旧拍买断 (p9_trades, 0x3356) 触发 RewardInventory.Full 回退邮件并领取绕过
      long legacyOid = insertLegacyListing(db, 201L, MATERIAL_LIMITED, 1, 500L, BASE_EPOCH_SEC + 86_400L);
      check(dispatchP9(buyer, 0x3356, -legacyOid, 1) == 0, "旧拍 0x3356 买断第 2 件 Material_Limited_Token");
      claimUnclaimedMailsForItem(db, mailService, 101L, MATERIAL_LIMITED);

      long held = inventoryCount(db, 101L, MATERIAL_LIMITED);
      check(held == 2L, "基线探针证实 Material_Limited_Token (MaxPossessionLimit=1) 可经旧拍邮件回退叠加至 2 件，实测=" + held);
    }
  }

  private static void testGuardAllowsLegitimateFullBagFallbackAndCountsPendingMail(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("guard-full-bag.db"))) {
      int avatarCap;
      try (Connection conn = db.open()) {
        avatarCap = InventoryCapacityDao.capacity(conn, 101L, 4);
      }
      fillTabSlots(db, 101L, 4, avatarCap, AVATAR_FILLER, 2L);
      check(inventoryCount(db, 101L, AVATAR_LIMITED) == 0L, "角色初始持有 0 件 Avatar_Limited_Crown");

      // 场景 1：背包已满但未达限量上限 -> 防线胶囊必须放行，允许走原有邮件回退
      try (Connection conn = db.open()) {
        CheckResult beforeBuy = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, AVATAR_LIMITED, 1);
        check(beforeBuy.allowed(), "未超限且仅背包满格时防线胶囊必须放行");
        check(beforeBuy.inventoryCount() == 0L && beforeBuy.pendingMailCount() == 0L, "初始计数均为 0");
        L077_MarketPossessionLimitGuard.requireWithinPossessionLimit(conn, 101L, AVATAR_LIMITED, 1);
      }

      // 执行原版市场购买 -> 合法触发邮件回退
      Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC), ZoneOffset.UTC);
      var buyer = new Phase9Endgame(db, 101L, dir.toString(), clock);
      Phase9Endgame.Offer offer = findOffer(buyer.market(), AVATAR_LIMITED);
      check(dispatchP9(buyer, 0x3356, offer.id(), 1) == 0, "合法满包购买走邮件回退成功");

      // 场景 2：邮件尚未领取 -> 防线胶囊计入待领邮件附件量=1（且不重复计数），阻断二次购买
      try (Connection conn = db.open()) {
        CheckResult withMail = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, AVATAR_LIMITED, 1);
        check(!withMail.allowed(), "已有 1 封未领托管邮件时必须阻断第 2 件购买");
        check(withMail.inventoryCount() == 0L, "背包持有量仍为 0");
        check(withMail.pendingMailCount() == 1L, "未领邮件附件量精准为 1，无双重计数");
        check(withMail.totalHeld() == 1L && withMail.projectedTotal() == 2L, "总量与预计总量精准");
        expectThrows(
            PossessionLimitExceededException.class,
            () -> L077_MarketPossessionLimitGuard.requireWithinPossessionLimit(conn, 101L, AVATAR_LIMITED, 1),
            "待领邮件满额时必须抛 PossessionLimitExceededException");
      }

      // 清理 1 个背包空槽并领取邮件 -> 物品从邮件迁入背包，总量保持 1，仍阻断第 2 件
      exec(db, "DELETE FROM character_inventory WHERE character_id=101 AND tab=4 AND slot_index=0");
      var mailService = new MailService(db);
      claimUnclaimedMailsForItem(db, mailService, 101L, AVATAR_LIMITED);
      try (Connection conn = db.open()) {
        CheckResult afterClaim = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, AVATAR_LIMITED, 1);
        check(!afterClaim.allowed(), "领取入包后仍必须阻断第 2 件");
        check(afterClaim.inventoryCount() == 1L && afterClaim.pendingMailCount() == 0L,
            "已领邮件不再计入 pendingMailCount，背包计数为 1");
      }
    }
  }

  private static void testGuardMultiSourceAccountingAndBoundaries(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("guard-boundaries.db"))) {
      exec(
          db,
          "CREATE TABLE p8_bank_item(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " owner_id INTEGER NOT NULL, category INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " stack_count INTEGER NOT NULL)");
      // 1 件在背包 + 1 件在个人银行(category=0) + 1 件在未领遗留邮件 = 3 件 (MaxPossessionLimit=3)
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,stack_count,tab) VALUES(101,?,0,5001,0,?,3,1,3)",
          SlotKey.of(0), MATERIAL_TRIPLE);
      exec(db, "INSERT INTO p8_bank_item(owner_id,category,item_id,stack_count) VALUES(101,0,?,1)", MATERIAL_TRIPLE);
      // 公共仓库 category=1 不计入角色个人持有上限
      exec(db, "INSERT INTO p8_bank_item(owner_id,category,item_id,stack_count) VALUES(101,1,?,5)", MATERIAL_TRIPLE);
      exec(
          db,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
              + "VALUES(101,-10,'legacy','legacy',1,0,?,1,0,0)",
          MATERIAL_TRIPLE);
      // 已删邮件与已退回附件不得计入
      exec(
          db,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
              + "VALUES(101,-11,'deleted','deleted',1,0,?,2,0,1)",
          MATERIAL_TRIPLE);
      exec(
          db,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
              + "VALUES(101,-12,'returned','returned',1,0,'',0,0,0)");
      long retMailId = queryLong(db, "SELECT id FROM track2_mail WHERE owner=101 AND milestone=-12");
      exec(
          db,
          "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,durability,"
              + "stack_count,tab,origin_slot,state) VALUES(?,77701,77701,?,3,'LOW',0,2,3,0,'RETURNED')",
          retMailId, MATERIAL_TRIPLE);

      try (Connection conn = db.open()) {
        CheckResult full = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, MATERIAL_TRIPLE, 1);
        check(!full.allowed() && full.inventoryCount() == 2L && full.pendingMailCount() == 1L,
            "背包(1)+个人银行(1)+未领遗留邮件(1)=3，应拦截 +1");

        // 将遗留邮件标为已领后，余量 1：允许 +1，拦截 +2
        exec(db, "UPDATE track2_mail SET claimed=1 WHERE owner=101 AND milestone=-10");
        CheckResult allowOne = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, MATERIAL_TRIPLE, 1);
        CheckResult denyTwo = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, MATERIAL_TRIPLE, 2);
        check(allowOne.allowed() && allowOne.totalHeld() == 2L, "余量 1 时允许 +1");
        check(!denyTwo.allowed() && denyTwo.projectedTotal() == 4L, "余量 1 时拦截 +2");

        // 无上限道具(MaxPossessionLimit=0) 始终放行
        CheckResult unlimited = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, MATERIAL_UNLIMITED, 500);
        check(unlimited.allowed() && unlimited.isUnlimited(), "MaxPossessionLimit=0 始终放行");

        // 参数边界校验
        expectThrows(
            NullPointerException.class,
            () -> L077_MarketPossessionLimitGuard.evaluate(null, 101L, AVATAR_LIMITED, 1),
            "null conn 抛 NullPointerException");
        expectThrows(
            IllegalArgumentException.class,
            () -> L077_MarketPossessionLimitGuard.evaluate(conn, 0L, AVATAR_LIMITED, 1),
            "ownerId<=0 抛 IllegalArgumentException");
        expectThrows(
            IllegalArgumentException.class,
            () -> L077_MarketPossessionLimitGuard.evaluate(conn, 101L, "  ", 1),
            "空白 itemId 抛 IllegalArgumentException");
        expectThrows(
            IllegalArgumentException.class,
            () -> L077_MarketPossessionLimitGuard.evaluate(conn, 101L, AVATAR_LIMITED, 0),
            "incomingQuantity<=0 抛 IllegalArgumentException");
      }
    }
  }

  private static void testGuard32ThreadConcurrentNormalBagIdempotency(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("race-32t-normal.db"))) {
      long initialGold = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
      long unitPrice = 500L;
      int[] outcomes = run32ThreadGuardedDelivery(db, 101L, AVATAR_LIMITED, unitPrice, false);
      check(outcomes[0] == 1, "32 线程正常入包并发仅允许 1 次成功，实测=" + outcomes[0]);
      check(outcomes[1] == CONCURRENCY - 1, "32 线程正常入包并发应有 31 次超限拦截，实测=" + outcomes[1]);
      check(outcomes[2] == 0, "32 线程正常入包并发应 0 异常泄漏，实测=" + outcomes[2]);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == initialGold - unitPrice,
          "并发扣款精确发生 1 次且无负值");
      check(inventoryCount(db, 101L, AVATAR_LIMITED) == 1L, "最终背包持有量严格为 1");
    }
  }

  private static void testGuard32ThreadConcurrentFullBagMailFallbackIdempotency(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("race-32t-fullbag.db"))) {
      int avatarCap;
      try (Connection conn = db.open()) {
        avatarCap = InventoryCapacityDao.capacity(conn, 101L, 4);
      }
      fillTabSlots(db, 101L, 4, avatarCap, AVATAR_FILLER, 2L);
      long initialGold = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
      long unitPrice = 500L;

      int[] outcomes = run32ThreadGuardedDelivery(db, 101L, AVATAR_LIMITED, unitPrice, true);
      check(outcomes[0] == 1, "32 线程满包邮件回退并发仅允许 1 次成功，实测=" + outcomes[0]);
      check(outcomes[1] == CONCURRENCY - 1, "32 线程满包邮件回退并发应有 31 次超限拦截，实测=" + outcomes[1]);
      check(outcomes[2] == 0, "32 线程满包邮件回退并发应 0 异常泄漏，实测=" + outcomes[2]);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == initialGold - unitPrice,
          "满包回退并发扣款精确发生 1 次");
      try (Connection conn = db.open()) {
        CheckResult after = L077_MarketPossessionLimitGuard.evaluate(conn, 101L, AVATAR_LIMITED, 1);
        check(!after.allowed() && after.inventoryCount() == 0L && after.pendingMailCount() == 1L,
            "最终仅生成 1 封回退邮件且总持有量严格等于 1");
      }
    }
  }

  private static void testGuard32ThreadReadOnlyEvaluateIdempotency(Path dir) throws Exception {
    try (Database db = openSeededDb(dir.resolve("race-32t-readonly.db"))) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,stack_count,tab) VALUES(101,?,0,6001,0,?,1,1,4)",
          SlotKey.of(0), AVATAR_LIMITED);
      var barrier = new CyclicBarrier(CONCURRENCY);
      var mismatches = new AtomicInteger();
      var errors = new AtomicInteger();
      try (var pool = Executors.newFixedThreadPool(CONCURRENCY)) {
        List<Future<?>> futures = new ArrayList<>(CONCURRENCY);
        for (int i = 0; i < CONCURRENCY; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    try {
                      barrier.await();
                      try (Connection conn = db.open()) {
                        CheckResult r =
                            L077_MarketPossessionLimitGuard.evaluate(conn, 101L, AVATAR_LIMITED, 1);
                        if (r.allowed() || r.inventoryCount() != 1L || r.pendingMailCount() != 0L) {
                          mismatches.incrementAndGet();
                        }
                      }
                    } catch (Throwable t) {
                      errors.incrementAndGet();
                    }
                  }));
        }
        for (Future<?> f : futures) {
          f.get();
        }
      }
      check(mismatches.get() == 0 && errors.get() == 0, "32 线程只读 evaluate 并发结果 100% 一致且零异常");
    }
  }

  private static int[] run32ThreadGuardedDelivery(
      Database db, long ownerId, String itemId, long price, boolean fullBagMailFallback)
      throws Exception {
    var barrier = new CyclicBarrier(CONCURRENCY);
    var succeeded = new AtomicInteger();
    var rejected = new AtomicInteger();
    var unexpected = new AtomicInteger();
    try (var pool = Executors.newFixedThreadPool(CONCURRENCY)) {
      List<Future<?>> futures = new ArrayList<>(CONCURRENCY);
      for (int i = 0; i < CONCURRENCY; i++) {
        final int worker = i;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await();
                    TradeModels.runImmediate(
                        db,
                        conn -> {
                          L077_MarketPossessionLimitGuard.requireWithinPossessionLimit(
                              conn, ownerId, itemId, 1);
                          debitGold(conn, ownerId, price);
                          if (fullBagMailFallback) {
                            deliverEscrowedAvatarByMail(conn, ownerId, itemId, "race:" + worker);
                          } else {
                            RewardInventory.give(conn, ownerId, itemId, 1);
                          }
                          return null;
                        });
                    succeeded.incrementAndGet();
                  } catch (PossessionLimitExceededException expectedReject) {
                    rejected.incrementAndGet();
                  } catch (Throwable other) {
                    unexpected.incrementAndGet();
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    }
    return new int[] {succeeded.get(), rejected.get(), unexpected.get()};
  }

  private static void debitGold(Connection conn, long ownerId, long price) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")) {
      ps.setLong(1, price);
      ps.setLong(2, ownerId);
      ps.setLong(3, price);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Insufficient gold");
      }
    }
  }

  private static void deliverEscrowedAvatarByMail(
      Connection conn, long ownerId, String itemId, String sourceKey) throws SQLException {
    long uid = TradeModels.allocateSplitUid(conn);
    EscrowedItemSpec spec =
        new EscrowedItemSpec(uid, uid, itemId, 1L, "RARE", 0.0, 1, 0, null, 4, 0);
    MailService.deliverEscrowedItem(
        conn, ownerId, sourceKey, "市场购买到货", "背包已满，已邮件寄出。", 0, 0L, 0L, "拍卖行", "AUCTION", spec);
  }

  private static Database openSeededDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,"
              + " level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL, dia INTEGER NOT NULL,"
              + " delete_at TEXT, updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id,name,account_id,level,gold,dia) VALUES"
              + " (101,'Buyer',1,60,100000,1000),(201,'Seller',2,60,100000,1000)");
      st.execute(
          "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT,"
              + " scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
      st.execute(
          "INSERT INTO inventory_tab_map(tab_value, code) VALUES"
              + " (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER REFERENCES game_character(id),"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER,"
              + " grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 80.25,"
              + " stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
              + " tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
              + " expire_time TEXT, option_choice TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,"
              + " BindType TEXT DEFAULT 'NONE', MarketCategory TEXT DEFAULT '050200',"
              + " ItemLevel INTEGER DEFAULT 30, Grade TEXT DEFAULT 'RARE',"
              + " MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0,"
              + " EquipInfo_MaxDurability REAL DEFAULT 0.0)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit) VALUES"
              + " (1,'Avatar_Limited_Crown','AVATAR_TAB',1,1),"
              + " (2,'Avatar_Filler_Item','AVATAR_TAB',1,0),"
              + " (3,'Material_Limited_Triple','MATERIAL_TAB',10,3),"
              + " (4,'Material_Limited_Token','MATERIAL_TAB',10,1),"
              + " (5,'Material_Unlimited_Ore','MATERIAL_TAB',9999,0)");
      st.execute(
          "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
              + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
              + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
              + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
              + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute(
          "CREATE TABLE p4_mail_delivery("
              + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + " source_key TEXT NOT NULL,"
              + " mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + " PRIMARY KEY(owner,source_key))");
      MailService.ensureSchema(conn);
    }
    Phase9Endgame.install(db);
    return db;
  }

  private static void fillTabSlots(
      Database db, long ownerId, int tab, int capacity, String itemId, long itemRowId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,stack_count,tab) VALUES(?,?,?,?,0,?,?,1,?)")) {
      for (int slot = 0; slot < capacity; slot++) {
        ps.setLong(1, ownerId);
        ps.setInt(2, SlotKey.of(slot));
        ps.setInt(3, slot);
        ps.setLong(4, 90_000L + slot);
        ps.setString(5, itemId);
        ps.setLong(6, itemRowId);
        ps.setInt(7, tab);
        ps.executeUpdate();
      }
    }
  }

  private static Phase9Endgame.Offer findOffer(List<Phase9Endgame.Offer> offers, String itemId) {
    return offers.stream()
        .filter(o -> itemId.equals(o.item()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("Offer not found in market: " + itemId));
  }

  private static void claimUnclaimedMailsForItem(
      Database db, MailService mailService, long ownerId, String itemId) throws Exception {
    List<Long> mailIds = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT id FROM track2_mail WHERE owner=? AND claimed=0 AND deleted=0 AND item=?")) {
      ps.setLong(1, ownerId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          mailIds.add(rs.getLong(1));
        }
      }
    }
    check(!mailIds.isEmpty(), "应存在待领取的回退邮件: " + itemId);
    for (long mailId : mailIds) {
      mailService.claim(ownerId, mailId);
    }
  }

  private static long insertLegacyListing(
      Database db, long owner, String item, int qty, long price, long expires) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?) RETURNING oid")) {
      ps.setLong(1, owner);
      ps.setString(2, item);
      ps.setInt(3, qty);
      ps.setLong(4, price);
      ps.setLong(5, expires);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static long inventoryCount(Database db, long ownerId, String itemId) throws SQLException {
    return queryLong(
        db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?",
        ownerId, itemId);
  }

  private static int dispatchP9(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(entry -> entry.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    var req = new Phase9Wire.Request(shape, List.of(args));
    byte[] payload = Phase9Wire.encode(req);
    Packet reply =
        Phase9GameplayRouter.dispatch(actor, signedPacket(opcode, payload), null, 1, System.nanoTime());
    if (reply == null || reply.opcode() != req.shape().response()) {
      throw new AssertionError("P9 response mismatch for opcode " + Integer.toHexString(opcode));
    }
    return reply.body()[0];
  }

  private static Packet signedPacket(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + wire.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode)
            .bytes(body)
            .u8(0)
            .toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static void exec(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void check(boolean condition, String detail) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L077_MaxPossessionBypassTest failed: " + detail);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static <T extends Throwable> void expectThrows(
      Class<T> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught, caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }
}
