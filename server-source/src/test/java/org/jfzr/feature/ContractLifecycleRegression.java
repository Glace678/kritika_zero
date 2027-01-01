/* 【模块职责】核对已移除契约的迟到到期通知、重复通知、重新授权与人物隔离。
 * 【上游入口与下游输出】运行正式契约接口，并从同一隔离 SQLite 读取状态和最后变更时间。
 * 【线程模型与不变量】通知按测试指定顺序到达；重放不可改变已生效的决定。
 * 【安全修改指南】两种移除与两种到期消息均须覆盖，勿用内存替代数据库断言。 */
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_DRAW;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_RANK_INFO;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX;

public final class ContractLifecycleRegression {
  private static final long OWNER = 101L;
  private static final String ID = "timed-public-event";
  private ContractLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    var file = Files.createTempFile("phase22-contract-lifecycle-", ".db");
    try (var db = new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      run(db);
    } finally {
      Files.delete(file);
    }
  }

  public static void run(Database db) throws Exception {
    long now = 1000L;
    require(ContractAndLuckyService.createContract(db, OWNER, ID, "EVENT", now + 100, now), "create");
    assertChange(db, OP_CONTRACT_REMOVE, now + 1, "REMOVED", now + 1);
    assertChange(db, OP_ITEM_PERIOD_EXPIRED, now + 101, "REMOVED", now + 1);
    assertChange(db, OP_ITEM_PERIOD_REMOVE, now + 102, "REMOVED", now + 1);
    require(ContractAndLuckyService.createContract(db, OWNER, ID, "EVENT", now + 500, now + 200), "renew");
    assertChange(db, OP_CONTRACT_EXPIRED, now + 500, "EXPIRED", now + 500);
    assertChange(db, OP_ITEM_PERIOD_EXPIRED, now + 501, "EXPIRED", now + 500);
    assertChange(db, OP_ITEM_PERIOD_REMOVE, now + 502, "REMOVED", now + 502);
    var absent = ContractAndLuckyService.handleContractOp(db, OWNER + 1, OP_CONTRACT_REMOVE, ID, now);
    require(!absent.accepted() && absent.reason().equals("not_found"), "separate owner");
    var omitted = ContractAndLuckyService.handleContractOp(db, OWNER, 0, ID, now + 503);
    require(!omitted.accepted() && omitted.reason().equals("unsupported"), "non-contract opcode");
    assertChange(db, OP_CONTRACT_REMOVE, now + 504, "REMOVED", now + 502);
    assertPrematureExpiryRejected(db, now + 1000);
    assertCrossKindRejected(db, now + 2000);
    assertActiveRenewalNeverShortens(db, now + 3000);
    assertEmptyPacketRejected(db, now + 4000);
    verifyRenewalAndExpiryGuard(db, now);
    verifyNobleMembershipRevokeSyncsAccountVip();
    verifyCrossCharacterNobleMembershipAndSlotAccountParity();
    verifyLuckyRoundScopedExpiryRecovery(db, now + 5000L);

    System.out.println("Contract lifecycle: remove, late expiry, replay, renewal and owner isolation PASS");
  }

  private static void assertPrematureExpiryRejected(Database db, long now) throws Exception {
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-early", "VIP", now + 86400, now), "create vip");
    var earlyContract = ContractAndLuckyService.handleContractOp(db, OWNER, OP_CONTRACT_EXPIRED, "vip-early", now + 100);
    require(!earlyContract.accepted() && "not_expired".equals(earlyContract.reason()), "premature contract expire");
    assertStoredRow(db, OWNER, "vip-early", "VIP", "ACTIVE", now + 86400, now);

    require(ContractAndLuckyService.createContract(db, OWNER, "item-early", "ITEM_PERIOD", now + 3600, now), "create item");
    var earlyItem = ContractAndLuckyService.handleContractOp(db, OWNER, OP_ITEM_PERIOD_EXPIRED, "item-early", now + 100);
    require(!earlyItem.accepted() && "not_expired".equals(earlyItem.reason()), "premature item expire");
    assertStoredRow(db, OWNER, "item-early", "ITEM_PERIOD", "ACTIVE", now + 3600, now);
  }

  private static void assertCrossKindRejected(Database db, long now) throws Exception {
    require(ContractAndLuckyService.createContract(db, OWNER, "std-contract", "CONTRACT", now + 100, now), "create std");
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-contract", "VIP", now + 100, now), "create vip kind");
    require(ContractAndLuckyService.createContract(db, OWNER, "item-contract", "ITEM_PERIOD", now + 100, now), "create item kind");

    assertKindMismatch(db, OP_ITEM_PERIOD_EXPIRED, "std-contract", now + 200);
    assertKindMismatch(db, OP_ITEM_PERIOD_REMOVE, "std-contract", now + 200);
    assertStoredRow(db, OWNER, "std-contract", "CONTRACT", "ACTIVE", now + 100, now);

    assertKindMismatch(db, OP_ITEM_PERIOD_EXPIRED, "vip-contract", now + 200);
    assertKindMismatch(db, OP_ITEM_PERIOD_REMOVE, "vip-contract", now + 200);
    assertStoredRow(db, OWNER, "vip-contract", "VIP", "ACTIVE", now + 100, now);

    assertKindMismatch(db, OP_CONTRACT_EXPIRED, "item-contract", now + 200);
    assertKindMismatch(db, OP_CONTRACT_REMOVE, "item-contract", now + 200);
    assertStoredRow(db, OWNER, "item-contract", "ITEM_PERIOD", "ACTIVE", now + 100, now);
  }

  private static void assertKindMismatch(Database db, int op, String contractId, long eventTime) throws Exception {
    var result = ContractAndLuckyService.handleContractOp(db, OWNER, op, contractId, eventTime);
    require(!result.accepted() && "kind_mismatch".equals(result.reason()), "kind mismatch " + contractId);
  }

  private static void assertActiveRenewalNeverShortens(Database db, long now) throws Exception {
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-renew", "VIP", now + 1000, now), "create renew");
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-renew", "CONTRACT", now + 500, now + 10), "shorter renew");
    assertStoredRow(db, OWNER, "vip-renew", "VIP", "ACTIVE", now + 1000, now + 10);
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-renew", "CONTRACT", now + 2000, now + 20), "longer renew");
    assertStoredRow(db, OWNER, "vip-renew", "VIP", "ACTIVE", now + 2000, now + 20);
  }

  private static void assertEmptyPacketRejected(Database db, long now) throws Exception {
    var emptyExpire = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_CONTRACT_EXPIRED, new byte[0]), now);
    require(!emptyExpire.accepted() && "invalid_contract".equals(emptyExpire.reason()), "empty expire packet");
    var emptyRemove = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_CONTRACT_REMOVE, new byte[0]), now);
    require(!emptyRemove.accepted() && "invalid_contract".equals(emptyRemove.reason()), "empty remove packet");
    var nulOnly = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_CONTRACT_EXPIRED, new byte[8]), now);
    require(!nulOnly.accepted() && "invalid_contract".equals(nulOnly.reason()), "nul-only packet");
    byte[] oversized = "x".repeat(129).getBytes(StandardCharsets.UTF_8);
    var tooLong = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_CONTRACT_REMOVE, oversized), now);
    require(!tooLong.accepted() && "invalid_contract".equals(tooLong.reason()), "oversized packet");
    try (var conn = db.open();
         var query = conn.prepareStatement("SELECT count(*) FROM e2_contracts WHERE contract_id='default'")) {
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getInt(1) == 0, "no default contract row");
      }
    }
  }

  private static void assertStoredRow(Database db, long owner, String contractId,
      String kind, String status, long expiresAt, long updatedAt) throws Exception {
    String sql = "SELECT kind,status,expires_at,updated_at FROM e2_contracts WHERE character_id=? AND contract_id=?";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, contractId);
      try (var rows = query.executeQuery()) {
        require(rows.next()
            && kind.equals(rows.getString(1))
            && status.equals(rows.getString(2))
            && rows.getLong(3) == expiresAt
            && rows.getLong(4) == updatedAt, "stored row " + contractId);
      }
    }
  }

  private static void verifyRenewalAndExpiryGuard(Database db, long now) throws Exception {
    String extId = "contract_skill_instrument";
    long firstExp = ContractStore.extend(db, OWNER, extId, "SKILL_INSTRUMENT", 1000L, now);
    require(firstExp == now + 1000L, "initial extend sets now + duration");
    long stackedExp = ContractStore.extend(db, OWNER, extId, "SKILL_INSTRUMENT", 300L, now + 100L);
    require(stackedExp == now + 1300L, "active extend stacks remaining duration");
    long recalcExp = ContractStore.extend(db, OWNER, extId, "SKILL_INSTRUMENT", 400L, now + 1500L);
    require(recalcExp == now + 1900L, "expired extend recalculates from nowEpoch");

    // Premature expiry notifications must be rejected without mutating status or updated_at.
    var earlyContract = ContractAndLuckyService.handleContractOp(
        db, OWNER, OP_CONTRACT_EXPIRED, extId, now + 1600L);
    require(!earlyContract.accepted() && "not_expired".equals(earlyContract.reason()),
        "early OP_CONTRACT_EXPIRED rejected");
    var earlyItem = ContractAndLuckyService.handleContractOp(
        db, OWNER, OP_ITEM_PERIOD_EXPIRED, extId, now + 1601L);
    require(!earlyItem.accepted()
            && ("not_expired".equals(earlyItem.reason()) || "kind_mismatch".equals(earlyItem.reason())),
        "early OP_ITEM_PERIOD_EXPIRED rejected");
    assertStoredRow(db, extId, "ACTIVE", now + 1500L, now + 1900L);

    // Seed linked cashshop entitlement & quota and verify same-tx revocation on valid expiry.
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement("
          + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, quantity INTEGER NOT NULL,"
          + " expires_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
          + " PRIMARY KEY(character_id, product_key))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_cashshop_quota("
          + "character_id INTEGER NOT NULL, quota_key TEXT NOT NULL, used_count INTEGER NOT NULL,"
          + " max_count INTEGER NOT NULL, last_purchased_at INTEGER NOT NULL,"
          + " expires_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
          + " PRIMARY KEY(character_id, quota_key))");
      long futureMs = (now + 2500L) * 1000L;
      st.execute("INSERT OR REPLACE INTO p12_cashshop_entitlement VALUES("
          + OWNER + ",'" + extId + "',1," + futureMs + "," + futureMs + ")");
      st.execute("INSERT OR REPLACE INTO p12_cashshop_quota VALUES("
          + OWNER + ",'" + extId + "',1,0," + futureMs + "," + futureMs + "," + futureMs + ")");
    }
    var expiredOk = ContractAndLuckyService.handleContractOp(
        db, OWNER, OP_CONTRACT_EXPIRED, extId, now + 1900L);
    require(expiredOk.accepted() && "EXPIRED".equals(expiredOk.fields().get("Status")),
        "valid expiry accepted at expires_at");
    assertStoredRow(db, extId, "EXPIRED", now + 1900L, now + 1900L);
    long expectedMs = (now + 1900L) * 1000L;
    try (var conn = db.open()) {
      try (var q = conn.prepareStatement(
          "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id=? AND product_key=?")) {
        q.setLong(1, OWNER);
        q.setString(2, extId);
        try (var rs = q.executeQuery()) {
          require(rs.next() && rs.getLong(1) == expectedMs, "entitlement revoked on expiry");
        }
      }
      try (var q = conn.prepareStatement(
          "SELECT expires_at FROM p12_cashshop_quota WHERE character_id=? AND quota_key=?")) {
        q.setLong(1, OWNER);
        q.setString(2, extId);
        try (var rs = q.executeQuery()) {
          require(rs.next() && rs.getLong(1) == expectedMs, "quota revoked on expiry");
        }
      }
    }
  }

  private static void verifyNobleMembershipRevokeSyncsAccountVip() throws Exception {
    var file = Files.createTempFile("phase22-noble-revoke-", ".db");
    try (var db = new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      runNobleMembershipRevokeSyncsAccountVip(db);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void runNobleMembershipRevokeSyncsAccountVip(Database db) throws Exception {
    DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    long nowSec = System.currentTimeMillis() / 1000L;
    long charA = 701L;
    long charB = 702L;
    long accountId = 77L;
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip("
          + "account_id INTEGER PRIMARY KEY, vip_step INTEGER NOT NULL DEFAULT 1,"
          + " membership_expire TEXT DEFAULT '', noble_ticket_expire TEXT DEFAULT '')");
      st.execute("INSERT OR REPLACE INTO game_character(id, account_id, delete_at) VALUES"
          + "(" + charA + "," + accountId + ",NULL),(" + charB + "," + accountId + ",NULL)");
    }

    // 1. Single active noble membership -> 0xDC79 removes contract and invalidates account_vip.membership_expire
    long expA = ContractStore.extend(
        db, charA, "contract_noble_membership", "NOBLE_MEMBERSHIP", 30L * 86_400L, nowSec);
    String expAStr = Instant.ofEpochSecond(expA).atZone(DailyGrants.ZONE).toLocalDateTime().format(fmt);
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO account_vip(account_id, vip_step, membership_expire, noble_ticket_expire)"
          + " VALUES(" + accountId + ",1,'" + expAStr + "','')");
      require(CashShopCatalogPolicy.hasActiveVip(conn, accountId, DailyGrants.now()),
          "VIP active after noble membership contract granted");
    }

    var removedA = ContractStore.transition(
        db, charA, OP_CONTRACT_REMOVE, "contract_noble_membership", nowSec + 5L);
    require(removedA.accepted() && "REMOVED".equals(removedA.fields().get("Status")),
        "0xDC79 removes charA noble membership");
    try (var conn = db.open()) {
      require(!CashShopCatalogPolicy.hasActiveVip(conn, accountId, DailyGrants.now()),
          "CashShopCatalogPolicy.hasActiveVip returns false immediately after removing last noble contract");
      try (var q = conn.prepareStatement("SELECT membership_expire FROM account_vip WHERE account_id=?")) {
        q.setLong(1, accountId);
        try (var rs = q.executeQuery()) {
          require(rs.next() && rs.getString(1).isEmpty(),
              "account_vip.membership_expire cleared when no active noble contract remains");
        }
      }
    }

    // 2. Two characters hold active noble membership -> removing charA retains charB's expiry
    long expA2 = ContractStore.extend(
        db, charA, "contract_noble_membership", "NOBLE_MEMBERSHIP", 30L * 86_400L, nowSec + 10L);
    long expB = ContractStore.extend(
        db, charB, "contract_noble_membership", "NOBLE_MEMBERSHIP", 10L * 86_400L, nowSec + 10L);
    String expA2Str = Instant.ofEpochSecond(expA2).atZone(DailyGrants.ZONE).toLocalDateTime().format(fmt);
    String expBStr = Instant.ofEpochSecond(expB).atZone(DailyGrants.ZONE).toLocalDateTime().format(fmt);
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE account_vip SET membership_expire='" + expA2Str + "' WHERE account_id=" + accountId);
    }

    var removedA2 = ContractStore.transition(
        db, charA, OP_CONTRACT_REMOVE, "contract_noble_membership", nowSec + 20L);
    require(removedA2.accepted(), "0xDC79 removes charA noble membership while charB remains active");
    try (var conn = db.open()) {
      require(CashShopCatalogPolicy.hasActiveVip(conn, accountId, DailyGrants.now()),
          "VIP remains active when another character on same account still holds noble membership");
      try (var q = conn.prepareStatement("SELECT membership_expire FROM account_vip WHERE account_id=?")) {
        q.setLong(1, accountId);
        try (var rs = q.executeQuery()) {
          require(rs.next() && expBStr.equals(rs.getString(1)),
              "account_vip.membership_expire updated to remaining charB expiry");
        }
      }
    }

    // 3. Removing remaining charB noble membership -> VIP immediately becomes false
    var removedB = ContractStore.transition(
        db, charB, OP_CONTRACT_REMOVE, "contract_noble_membership", nowSec + 30L);
    require(removedB.accepted(), "0xDC79 removes charB noble membership");
    try (var conn = db.open()) {
      require(!CashShopCatalogPolicy.hasActiveVip(conn, accountId, DailyGrants.now()),
          "VIP becomes false once last character's noble membership is removed");
    }
  }

  private static void verifyCrossCharacterNobleMembershipAndSlotAccountParity() throws Exception {
    var file = Files.createTempFile("phase22-noble-stack-slots-", ".db");
    try (var db = new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      runCrossCharacterNobleMembershipAndSlotAccountParity(db);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void runCrossCharacterNobleMembershipAndSlotAccountParity(Database db) throws Exception {
    seedCrossCharacterShopSchema(db);
    P12WaveStateDao dao = new P12WaveStateDao(db, null);
    Session charA = makeTestSession(801, 88L, "NobleAcct");
    Session charB = makeTestSession(802, 88L, "NobleAcct");

    // 1. Precheck 0x0353 & 0x279C reject VIP-only product for Char B before Char A buys noble membership
    Map<String, Object> preBuyableBefore = new LinkedHashMap<>();
    P12CashShop.handleCashShop(
        dao, 802, charB, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
        new Packet(P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new PacketWriter().u32(90001).toByteArray()),
        preBuyableBefore);
    require(Integer.valueOf(1).equals(preBuyableBefore.get("Result")),
        "0x0353 rejects VIP-only item for Char B before noble membership");
    List<P12EntitlementTransactions.PrecheckResult> batchBefore =
        P12EntitlementTransactions.checkPurchaseConstraintsBatch(dao, 802, List.of(90001L));
    require(batchBefore != null && batchBefore.size() == 1
            && !batchBefore.get(0).buyable()
            && batchBefore.get(0).reasonCode() == P12EntitlementTransactions.CONSTRAINT_VIP_REQUIRED,
        "0x279C rejects VIP-only item for Char B with CONSTRAINT_VIP_REQUIRED");

    // 2. Probe 5: Char A buys 180d (105000024), then Char B buys 30d (105000023) -> +210d total
    long startMs = System.currentTimeMillis();
    long dayMs = 86_400_000L;
    Map<String, Object> buy180 = new LinkedHashMap<>();
    P12CashShop.handleCashShop(
        dao, 801, charA, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
        new Packet(P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, new PacketWriter().u32(105000024).toByteArray()),
        buy180);
    require(Integer.valueOf(0).equals(buy180.get("Result")), "Char A 0x2263 180d succeeds");
    long exp180Ms = readAccountVipExpireMs(db, 88L);
    require(exp180Ms >= startMs + 180L * dayMs - 5_000L && exp180Ms <= startMs + 180L * dayMs + 5_000L,
        "account_vip.membership_expire is +180d after Char A purchase");

    // Char B immediately sees VIP active on 0x0353 & 0x279C
    Map<String, Object> preBuyableAfter = new LinkedHashMap<>();
    P12CashShop.handleCashShop(
        dao, 802, charB, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE,
        new Packet(P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, new PacketWriter().u32(90001).toByteArray()),
        preBuyableAfter);
    require(Integer.valueOf(0).equals(preBuyableAfter.get("Result")),
        "0x0353 accepts VIP-only item for Char B after Char A buys noble membership");
    List<P12EntitlementTransactions.PrecheckResult> batchAfter =
        P12EntitlementTransactions.checkPurchaseConstraintsBatch(dao, 802, List.of(90001L));
    require(batchAfter != null && batchAfter.size() == 1 && batchAfter.get(0).buyable(),
        "0x279C accepts VIP-only item for Char B after Char A buys noble membership");

    Map<String, Object> buy30 = new LinkedHashMap<>();
    P12CashShop.handleCashShop(
        dao, 802, charB, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
        new Packet(P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, new PacketWriter().u32(105000023).toByteArray()),
        buy30);
    require(Integer.valueOf(0).equals(buy30.get("Result")), "Char B 0x2263 30d succeeds");
    long exp210Ms = readAccountVipExpireMs(db, 88L);
    long delta30Ms = exp210Ms - exp180Ms;
    require(delta30Ms >= 30L * dayMs - 5_000L && delta30Ms <= 30L * dayMs + 5_000L,
        "Char B 30d extends account_vip.membership_expire by +30d on top of Char A's 180d");
    require(exp210Ms >= startMs + 210L * dayMs - 5_000L && exp210Ms <= startMs + 210L * dayMs + 5_000L,
        "account_vip.membership_expire reaches +210d total");
    assertContractExpireNear(db, 802L, "contract_noble_membership", exp210Ms / 1000L);

    // Expired account_vip + contract must recalculate from now (fail-closed)
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE account_vip SET membership_expire='2020-01-01 00:00:00' WHERE account_id=88");
      st.execute("UPDATE e2_contracts SET expires_at=1000 WHERE contract_id='contract_noble_membership'");
      st.execute("UPDATE p12_cashshop_entitlement SET expires_at=1000000 WHERE product_key='contract_noble_membership'");
    }
    long beforeExpiredRenewMs = System.currentTimeMillis();
    Map<String, Object> buyAfterExpiry = new LinkedHashMap<>();
    P12CashShop.handleCashShop(
        dao, 802, charB, P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
        new Packet(P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, new PacketWriter().u32(105000023).toByteArray()),
        buyAfterExpiry);
    require(Integer.valueOf(0).equals(buyAfterExpiry.get("Result")), "0x2263 after expiry succeeds");
    long expRenewedMs = readAccountVipExpireMs(db, 88L);
    require(expRenewedMs >= beforeExpiredRenewMs + 30L * dayMs - 5_000L
            && expRenewedMs <= beforeExpiredRenewMs + 30L * dayMs + 5_000L,
        "expired noble membership recalculates from now + 30d");

    // 3. 0xE2C7: Char A buys 2 slots, Char B buys 1 slot -> Char B reply PremiumPlayerSlot = 3
    for (int i = 1; i <= 2; i++) {
      Map<String, Object> slotA = new LinkedHashMap<>();
      P12CashShop.handleCashShop(
          dao, 801, charA, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT,
          new Packet(P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]), slotA);
      require(Integer.valueOf(0).equals(slotA.get("Result"))
              && Long.valueOf(i).equals(slotA.get("PremiumPlayerSlot")),
          "0xE2C7 Char A slot #" + i + " returns PremiumPlayerSlot=" + i);
    }
    Map<String, Object> slotB = new LinkedHashMap<>();
    P12CashShop.handleCashShop(
        dao, 802, charB, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT,
        new Packet(P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]), slotB);
    require(Integer.valueOf(0).equals(slotB.get("Result"))
            && Long.valueOf(3L).equals(slotB.get("PremiumPlayerSlot")),
        "0xE2C7 Char B 1st slot returns account total PremiumPlayerSlot=3");
  }

  private static Session makeTestSession(int charId, long accountId, String accountLogin) {
    Session s = new Session("contract-reg-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.account(accountLogin);
    return s;
  }

  private static void seedCrossCharacterShopSchema(Database db) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
          + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
          + " vip_step INTEGER NOT NULL DEFAULT 1, membership_expire TEXT DEFAULT '',"
          + " noble_ticket_expire TEXT DEFAULT '')");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
          + " delete_at TEXT, updated_at TEXT)");
      st.execute("CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
          + " category TEXT DEFAULT '', price_point INTEGER, discount_price INTEGER DEFAULT 0,"
          + " on_shelf INTEGER, is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0,"
          + " usable_class INTEGER DEFAULT 0, min_level INTEGER DEFAULT 0, max_level INTEGER DEFAULT 0,"
          + " is_buyable_vip INTEGER DEFAULT 0, purchase_limit INTEGER DEFAULT 0,"
          + " account_max_quantity INTEGER DEFAULT 0, purchase_interval INTEGER DEFAULT 0,"
          + " sold_count INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
          + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, price INTEGER NOT NULL,"
          + " discount_price INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
          + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
          + " account_max_quantity INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1)");
      st.execute("CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
          + " price_point INTEGER, cash_point_after INTEGER, result TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute("INSERT INTO account VALUES(88,'NobleAcct',50000,0)");
      st.execute("INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at) VALUES"
          + "(801,88,'CharA',1,60,10000,0,NULL,'now'),(802,88,'CharB',1,60,10000,0,NULL,'now')");
      st.execute("INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,discount_price) VALUES"
          + "(105000023,'CN_Membership30days_01_Bind','疾风贵族（30天）',1500,1500),"
          + "(105000024,'CN_Membership180days_01_Bind','疾风贵族（180天）',8000,8000),"
          + "(104100301,'#direct#','角色栏位扩展券',500,500)");
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
          + "is_cash_usable,is_buyable_vip) VALUES('vip_only_box',90001,'GENERAL',300,1,1,1)");
    }
  }

  private static long readAccountVipExpireMs(Database db, long accountId) throws Exception {
    DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    try (var conn = db.open();
         var q = conn.prepareStatement("SELECT membership_expire FROM account_vip WHERE account_id=?")) {
      q.setLong(1, accountId);
      try (var rs = q.executeQuery()) {
        require(rs.next(), "account_vip row exists");
        String raw = rs.getString(1);
        require(raw != null && !raw.isBlank(), "account_vip.membership_expire is non-blank");
        return LocalDateTime.parse(raw, fmt).atZone(DailyGrants.ZONE).toInstant().toEpochMilli();
      }
    }
  }

  private static void assertContractExpireNear(
      Database db, long characterId, String contractId, long expectedSec) throws Exception {
    try (var conn = db.open();
         var q = conn.prepareStatement(
             "SELECT expires_at FROM e2_contracts WHERE character_id=? AND contract_id=?")) {
      q.setLong(1, characterId);
      q.setString(2, contractId);
      try (var rs = q.executeQuery()) {
        require(rs.next() && Math.abs(rs.getLong(1) - expectedSec) <= 5L,
            "e2_contracts expires_at aligned with account_vip.membership_expire");
      }
    }
  }

  private static void assertStoredRow(
      Database db, String contractId, String status, long updatedAt, long expiresAt)
      throws Exception {
    try (var conn = db.open();
         var query = conn.prepareStatement(
             "SELECT status,updated_at,expires_at FROM e2_contracts WHERE character_id=? AND contract_id=?")) {
      query.setLong(1, OWNER);
      query.setString(2, contractId);
      try (var rows = query.executeQuery()) {
        require(rows.next()
            && status.equals(rows.getString(1))
            && rows.getLong(2) == updatedAt
            && rows.getLong(3) == expiresAt,
            "stored row " + contractId + " " + status);
      }
    }
  }

  private static void assertChange(Database db, int op, long eventTime, String status, long changedAt)
      throws Exception {
    var result = ContractAndLuckyService.handleContractOp(db, OWNER, op, ID, eventTime);
    require(result.accepted() && status.equals(result.fields().get("Status")), "receipt " + status);
    try (var conn = db.open();
         var query = conn.prepareStatement("SELECT status,updated_at FROM e2_contracts WHERE character_id=? AND contract_id=?")) {
      query.setLong(1, OWNER);
      query.setString(2, ID);
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getString(1).equals(status) && rows.getLong(2) == changedAt,
            "stored " + status);
      }
    }
  }

  private static void verifyLuckyRoundScopedExpiryRecovery(Database db, long now) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, name TEXT, gold INTEGER NOT NULL DEFAULT 0,"
          + " dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_lucky_config("
          + "round_id INTEGER PRIMARY KEY, min_number INTEGER, max_number INTEGER,"
          + " draw_cost_gold INTEGER, fix_cost_gold INTEGER, active INTEGER)");
      st.execute("INSERT OR REPLACE INTO game_character(id, name, gold, dia, updated_at) VALUES("
          + OWNER + ",'LuckyHero',10000,0,'now')");
      st.execute("INSERT OR REPLACE INTO p12_lucky_config"
          + "(round_id, min_number, max_number, draw_cost_gold, fix_cost_gold, active)"
          + " VALUES(1,1,100,100,200,1)");
    }
    byte[] pick42 = new PacketWriter().u32(42).toByteArray();
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_CHANGE_NUMBER, pick42), now).accepted(),
        "round 1 change number accepted");
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_DRAW, new byte[0]), now + 1).accepted(),
        "round 1 draw accepted");

    // 第 1 轮触发过期后，同轮次写操作与榜单同步均应拦截
    var expired = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_EVENT_EXPIRED, new byte[0]), now + 2);
    require(expired.accepted() && Integer.valueOf(1).equals(expired.fields().get("ExpiredRoundId")),
        "round 1 expiry recorded");
    assertLuckyEventActive(db, 0, 1);
    assertLuckyOpRejected(db, OP_LUCKY_CHANGE_NUMBER, pick42, now + 3);
    assertLuckyOpRejected(db, OP_LUCKY_DRAW, new byte[0], now + 4);
    assertLuckyOpRejected(db, OP_LUCKY_REROLL_AFFIX, new byte[0], now + 5);
    var rankR1 = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_RANK_INFO, new byte[0]), now + 6);
    require(Boolean.FALSE.equals(rankR1.fields().get("SyncUI")) && !"rank".equals(rankR1.reason()),
        "round 1 rank inactive");

    // 切换至第 2 轮后，角色可正常改号、抽奖与重掷，并自动恢复 event_active=1
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE p12_lucky_config SET active=0 WHERE round_id=1");
      st.execute("INSERT OR REPLACE INTO p12_lucky_config"
          + "(round_id, min_number, max_number, draw_cost_gold, fix_cost_gold, active)"
          + " VALUES(2,1,100,100,200,1)");
    }
    var rankR2 = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_RANK_INFO, new byte[0]), now + 7);
    require(rankR2.accepted() && Boolean.TRUE.equals(rankR2.fields().get("SyncUI")), "round 2 rank active");
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_CHANGE_NUMBER, pick42), now + 8).accepted(),
        "round 2 change number recovered");
    assertLuckyEventActive(db, 1, 1);
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_DRAW, new byte[0]), now + 9).accepted(),
        "round 2 draw recovered");
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_REROLL_AFFIX, new byte[0]), now + 10).accepted(),
        "round 2 reroll recovered");

    // 无活跃轮次时触发过期不得写入 -1 永久锁死未来新轮次
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE p12_lucky_config SET active=0");
    }
    var idleExpired = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_EVENT_EXPIRED, new byte[0]), now + 11);
    require(idleExpired.accepted() && Integer.valueOf(0).equals(idleExpired.fields().get("ExpiredRoundId")),
        "unconfigured expiry does not lock future rounds");
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO p12_lucky_config"
          + "(round_id, min_number, max_number, draw_cost_gold, fix_cost_gold, active)"
          + " VALUES(3,1,100,100,200,1)");
    }
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_CHANGE_NUMBER, pick42), now + 12).accepted(),
        "round 3 remains open after idle expiry");
  }

  private static void assertLuckyOpRejected(Database db, int op, byte[] body, long now) throws Exception {
    var res = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(op, body), now);
    require(!res.accepted() && "event_expired".equals(res.reason()),
        "same round must reject op 0x" + Integer.toHexString(op));
  }

  private static void assertLuckyEventActive(Database db, int expectedActive, int expectedExpiredRound) throws Exception {
    try (var conn = db.open();
         var q1 = conn.prepareStatement("SELECT event_active FROM e2_lucky_state WHERE character_id=?");
         var q2 = conn.prepareStatement("SELECT expired_round_id FROM e2_lucky_affix_state WHERE character_id=?")) {
      q1.setLong(1, OWNER);
      try (var rs = q1.executeQuery()) {
        require(rs.next() && rs.getInt(1) == expectedActive, "e2_lucky_state.event_active=" + expectedActive);
      }
      q2.setLong(1, OWNER);
      try (var rs = q2.executeQuery()) {
        require(rs.next() && rs.getInt(1) == expectedExpiredRound,
            "e2_lucky_affix_state.expired_round_id=" + expectedExpiredRound);
      }
    }
  }

  private static void require(boolean condition, String fact) {
    if (!condition) {
      throw new AssertionError(fact);
    }
  }
}
