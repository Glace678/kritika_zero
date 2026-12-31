// 【模块职责】验证 l008 三维贡献账本、满包待领兜底仓、幂等补领与 0x57F0 战力防伪造闭环。
// 【上游入口与下游输出】使用临时 SQLite 库独立运行，不触碰真实存档，覆盖 4 大验收与红队场景。
// 【线程模型与不变量】包含多线程并发补领竞态校验，断言单次成功、零双发与零丢奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 l008 策略或字段后同步补充正向与反例断言。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l008.L008ContributionPolicy;
import org.jfzr.expansion.l008.L008MemberPowerSanitizer;
import org.jfzr.expansion.l008.L008PendingLootVault;
import org.jfzr.expansion.l008.L008RaidContributionLedger;
import org.jfzr.expansion.l008.L008RaidGuardStore;
import org.jfzr.expansion.l008.L008RaidSettlementCoordinator;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventListener;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L008ContributionAndPendingLootTest {
  private L008ContributionAndPendingLootTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l008-test-");
    Path dbPath = dir.resolve("l008_test.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedFixture(db);
      testCase1BlockProbe8OneDamageLeecherAndZeroDamageAfk(dao);
      testCase2PureHealerAndMechanicNotMisclassified(dao);
      testCase3FullInventoryFallbackAndConcurrentIdempotentClaim(dao);
      testCase4UpdateMemberInfoPowerSanitizer(db, dao);
      testCase5AntiArbitrageEscrowLootCap(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L008ContributionAndPendingLootTest (all 5 cases passed)");
  }

  private static void testCase1BlockProbe8OneDamageLeecherAndZeroDamageAfk(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int mainDps = 1001;
    int oneDmgLeecher = 1002;
    int zeroDmgAfk = 1003;

    int raid = RaidInstanceService.createRaid(dao, mainDps, 1001L, "MainDPS", "Probe8", "RgRd01", 1);
    check(raid > 0, "case1 raid created");
    check(RaidInstanceService.joinRaid(dao, raid, oneDmgLeecher, 1002L, "Leech1", 2, wk), "leech joined");
    check(RaidInstanceService.joinRaid(dao, raid, zeroDmgAfk, 1003L, "Afk0", 3, wk), "afk joined");
    check(RaidInstanceService.startRaid(dao, raid, mainDps, wk), "case1 raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == -1, "1-phase raid already at max_phases");

    check(L008RaidContributionLedger.recordDamage(dao, raid, mainDps, 10_000_000L), "main damage");
    check(L008RaidContributionLedger.recordDamage(dao, raid, oneDmgLeecher, 1L), "1dmg leecher");
    check(!L008RaidContributionLedger.recordDamage(dao, raid, zeroDmgAfk, 0L), "0dmg rejected");

    List<Packet> notices = new ArrayList<>();
    L008RaidSettlementCoordinator coordinator =
        new L008RaidSettlementCoordinator(dao, L008ContributionPolicy.DEFAULT, (s, p) -> notices.add(p));

    Session mainSession = newSession(mainDps);
    Session deadMainSession = newSession(mainDps);
    deadMainSession.combatPlayerHp(0.0);
    Session leechSession = newSession(oneDmgLeecher);
    Session afkSession = newSession(zeroDmgAfk);

    check(coordinator.guardStageSettlementOpen(null, mainSession, raid), "main allowed open");
    check(coordinator.guardStageSettlementClaim(null, mainSession, new byte[0], raid), "main allowed claim");
    check(!coordinator.guardStageSettlementOpen(null, deadMainSession, raid), "dead main blocked open");
    check(!coordinator.guardStageSettlementClaim(null, deadMainSession, new byte[0], raid), "dead main blocked claim");
    check(!coordinator.guardStageSettlementOpen(null, leechSession, raid), "1dmg blocked open");
    check(!coordinator.guardStageSettlementClaim(null, leechSession, new byte[0], raid), "1dmg blocked claim");
    check(!coordinator.guardStageSettlementOpen(null, afkSession, raid), "0dmg blocked open");
    check(!coordinator.guardStageSettlementClaim(null, afkSession, new byte[0], raid), "0dmg blocked claim");
    check(notices.size() == 6, "6 rejection notices sent");
    check(notices.get(0).opcode() == L008RaidSettlementCoordinator.OP_SYSTEM_NOTICE, "notice opcode 3695");
    check(coordinator.guardStageSettlementOpen(null, afkSession, 0), "non-raid open passthrough");
    check(coordinator.guardStageSettlementClaim(null, afkSession, new byte[0], 0), "non-raid claim passthrough");

    AtomicReference<RaidEvent> clearedEvent = new AtomicReference<>();
    RaidEventListener previousListener = RaidInstanceService.eventListener();
    RaidInstanceService.setEventListener(event -> {
      if (event != null && event.type() == RaidEventType.CLEARED) {
        clearedEvent.set(event);
      }
    });
    L008RaidSettlementCoordinator.SettlementOutcome outcome;
    try {
      outcome =
          L008RaidSettlementCoordinator.settleRaidClearWithFallback(
              dao, raid, wk, 10_000L, 500L, "BossCore", 1);
    } finally {
      RaidInstanceService.setEventListener(previousListener);
    }
    check(clearedEvent.get() != null, "CLEARED event dispatched");
    check(clearedEvent.get().raidSerial() == raid, "CLEARED event raidSerial matches");
    check("RgRd01".equals(clearedEvent.get().detail()), "CLEARED event regionId matches");
    check(outcome.directGrants().size() == 1, "only main DPS gets loot");
    check(outcome.directGrants().get(0).characterId() == mainDps, "winner is main DPS");
    check(outcome.directGrants().get(0).goldReward() == 10_000L, "main DPS gets 100% gold");
    check(outcome.directGrants().get(0).diaReward() == 500L, "main DPS gets 100% dia");
    check(outcome.excludedNonContributors().contains(oneDmgLeecher), "1dmg excluded");
    check(outcome.excludedNonContributors().contains(zeroDmgAfk), "0dmg excluded");
    check(queryGold(dao, mainDps) == 10_000L && queryDia(dao, mainDps) == 500L, "main wallet credited");
    check(queryGold(dao, oneDmgLeecher) == 0L && queryGold(dao, zeroDmgAfk) == 0L, "leechers got 0 gold");
    check(queryItemCount(dao, mainDps, "BossCore") == 1, "main got BossCore");
    check(queryItemCount(dao, oneDmgLeecher, "BossCore") == 0, "1dmg got 0 BossCore");
  }

  private static void testCase2PureHealerAndMechanicNotMisclassified(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int dps = 2001;
    int healer = 2002;
    int mechanic = 2003;
    int leecher = 2004;

    int raid = RaidInstanceService.createRaid(dao, dps, 2001L, "Carry", "SupportTest", "RgRd02", 2);
    check(RaidInstanceService.joinRaid(dao, raid, healer, 2002L, "Healer", 2, wk), "healer joined");
    check(RaidInstanceService.joinRaid(dao, raid, mechanic, 2003L, "Mech", 3, wk), "mech joined");
    check(RaidInstanceService.joinRaid(dao, raid, leecher, 2004L, "Leech", 4, wk), "leech joined");
    check(RaidInstanceService.startRaid(dao, raid, dps, wk), "case2 raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "case2 advanced to phase 2");

    check(L008RaidContributionLedger.recordDamage(dao, raid, dps, 5_000_000L), "dps dmg");
    check(L008RaidContributionLedger.recordEffectiveHeal(dao, raid, dps, 10_000L), "dps self-heal");
    check(L008RaidContributionLedger.recordEffectiveHeal(dao, raid, healer, 2_000L), "healer >=5% share");
    check(L008RaidContributionLedger.recordMechanicAction(dao, raid, mechanic, 1L), "mechanic >=1");
    check(L008RaidContributionLedger.recordDamage(dao, raid, leecher, 1L), "leecher 1dmg");

    var healerEval =
        L008RaidContributionLedger.evaluateMember(dao, raid, healer, L008ContributionPolicy.DEFAULT);
    var mechEval =
        L008RaidContributionLedger.evaluateMember(dao, raid, mechanic, L008ContributionPolicy.DEFAULT);
    var leechEval =
        L008RaidContributionLedger.evaluateMember(dao, raid, leecher, L008ContributionPolicy.DEFAULT);
    check(healerEval.eligible() && "HEAL_QUALIFIED".equals(healerEval.reason()), "healer qualified");
    check(mechEval.eligible() && "MECHANIC_QUALIFIED".equals(mechEval.reason()), "mechanic qualified");
    check(!leechEval.eligible(), "leecher still rejected");

    var outcome =
        L008RaidSettlementCoordinator.settleRaidClearWithFallback(
            dao, raid, wk, 9_000L, 300L, "BossCore", 1);
    check(outcome.directGrants().size() == 3, "dps + healer + mechanic all granted");
    check(outcome.excludedNonContributors().size() == 1
        && outcome.excludedNonContributors().contains(leecher), "only leecher excluded");
    check(queryGold(dao, healer) == 3_000L && queryItemCount(dao, healer, "BossCore") == 1, "healer paid");
    check(queryGold(dao, mechanic) == 3_000L && queryItemCount(dao, mechanic, "BossCore") == 1, "mech paid");
    check(queryGold(dao, leecher) == 0L && queryItemCount(dao, leecher, "BossCore") == 0, "leecher unpaid");
  }

  private static void testCase3FullInventoryFallbackAndConcurrentIdempotentClaim(
      P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int memberNormal = 3001;
    int memberFullBag = 3002;

    fillInventoryCompletely(dao, memberFullBag, 32);

    int raid =
        RaidInstanceService.createRaid(dao, memberNormal, 3001L, "NormalBag", "VaultTest", "RgRd03", 1);
    check(
        RaidInstanceService.joinRaid(dao, raid, memberFullBag, 3002L, "FullBag", 2, wk),
        "full bag member joined");
    check(RaidInstanceService.startRaid(dao, raid, memberNormal, wk), "case3 raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == -1, "case3 1-phase at max_phases");

    check(L008RaidContributionLedger.recordDamage(dao, raid, memberNormal, 500_000L), "normal dmg");
    check(L008RaidContributionLedger.recordDamage(dao, raid, memberFullBag, 500_000L), "fullbag dmg");

    var outcome =
        L008RaidSettlementCoordinator.settleRaidClearWithFallback(
            dao, raid, wk, 6_000L, 200L, "BossCore", 1);
    check(outcome.directGrants().size() == 1
        && outcome.directGrants().get(0).characterId() == memberNormal, "normal member direct grant");
    check(outcome.inventoryFullMembers().size() == 1
        && outcome.inventoryFullMembers().contains(memberFullBag), "fullbag detected");
    check(outcome.pendingLootEntries().size() == 1, "1 pending loot entry deposited");
    check("CLEARED".equals(queryRaidState(dao, raid)), "raid marked CLEARED");

    var pending = outcome.pendingLootEntries().get(0);
    check(L008PendingLootVault.STATUS_PENDING.equals(pending.status()), "pending status PENDING");
    check(pending.goldReward() == 3_000L && pending.diaReward() == 100L, "pending gold/dia exact");
    check("BossCore".equals(pending.itemId()) && pending.itemQty() == 1, "pending item exact");
    check(queryGold(dao, memberFullBag) == 0L, "fullbag wallet untouched before claim");

    // Claim while still full -> must rollback, leave no raid_loot_log, and not fire callback
    AtomicInteger walletSyncCalls = new AtomicInteger(0);
    AtomicLong syncedGold = new AtomicLong(0L);
    AtomicLong syncedDia = new AtomicLong(0L);
    L008PendingLootVault.WalletSyncCallback syncCallback =
        (charId, goldDelta, diaDelta, entry) -> {
          walletSyncCalls.incrementAndGet();
          syncedGold.addAndGet(goldDelta);
          syncedDia.addAndGet(diaDelta);
        };
    var stillFull =
        L008PendingLootVault.claimPendingLoot(dao, memberFullBag, pending.pendingId(), syncCallback);
    check(!stillFull.claimed() && "INVENTORY_FULL".equals(stillFull.code()), "still full rejected");
    var afterFullRetry = L008PendingLootVault.findByRaidAndCharacter(dao, raid, memberFullBag);
    check(L008PendingLootVault.STATUS_PENDING.equals(afterFullRetry.status()), "status stays PENDING");
    check(queryGold(dao, memberFullBag) == 0L, "wallet still 0 after rollback");
    check(queryLootLogCount(dao, raid, memberFullBag) == 0, "no raid_loot_log row on full rollback");
    check(walletSyncCalls.get() == 0, "wallet sync callback not invoked on rollback");

    // Clear 1 slot, then fire 6 concurrent claim calls + 1 sequential duplicate
    clearOneInventorySlot(dao, memberFullBag);
    int threads = 6;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger successes = new AtomicInteger(0);
    AtomicInteger alreadyClaimed = new AtomicInteger(0);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    start.await();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  var res =
                      L008PendingLootVault.claimPendingLoot(
                          dao, memberFullBag, pending.pendingId(), syncCallback);
                  if (res.claimed()) {
                    successes.incrementAndGet();
                  } else if ("ALREADY_CLAIMED".equals(res.code())) {
                    alreadyClaimed.incrementAndGet();
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(successes.get() == 1, "exactly 1 concurrent claim succeeded, got " + successes.get());
    check(alreadyClaimed.get() == threads - 1, "all other concurrent claims got ALREADY_CLAIMED");

    var dup =
        L008PendingLootVault.claimPendingLoot(dao, memberFullBag, pending.pendingId(), syncCallback);
    check(!dup.claimed() && "ALREADY_CLAIMED".equals(dup.code()), "sequential duplicate rejected");
    check(queryGold(dao, memberFullBag) == 3_000L, "gold credited exactly once");
    check(queryDia(dao, memberFullBag) == 100L, "dia credited exactly once");
    check(queryItemCount(dao, memberFullBag, "BossCore") == 1, "BossCore granted exactly once");
    check(queryLootLogCount(dao, raid, memberFullBag) == 1, "raid_loot_log written once on claim");
    check(walletSyncCalls.get() == 1, "wallet sync callback invoked exactly once");
    check(syncedGold.get() == 3_000L && syncedDia.get() == 100L, "wallet sync callback deltas exact");
    var finalRow = L008PendingLootVault.findByRaidAndCharacter(dao, raid, memberFullBag);
    check(L008PendingLootVault.STATUS_CLAIMED.equals(finalRow.status()), "final status CLAIMED");
  }

  private static void testCase4UpdateMemberInfoPowerSanitizer(Database db, P12WaveStateDao dao)
      throws Exception {
    int lowbieId = 4001; // seeded in game_character with level = 10
    int authLevel = 10;
    long authDps = 12_345L;
    int authOverPower = 3_456;

    int raid = RaidInstanceService.createRaid(dao, lowbieId, 4001L, "Lowbie", "PowerTest", "RgRd04", 1);
    check(raid > 0, "case4 raid created");

    // Client forges level=70, villageDps=999_999_999, overPower=999_999, isReady=1, inWaiting=1
    byte[] forgedBody =
        new PacketWriter()
            .u32(70)
            .u64(999_999_999L)
            .u32(999_999)
            .u8(1)
            .u8(1)
            .toByteArray();
    Packet forgedPacket = new Packet(RaidInstanceService.OP_UPDATE_MEMBER_INFO, forgedBody);

    CharacterDao characterDao = new CharacterDao(db);
    Session lowbieSession = newSession(lowbieId);
    Map<String, Object> overrides = new LinkedHashMap<>();

    L008MemberPowerSanitizer.PowerSnapshotProvider authoritativeProvider =
        (database, session, ch) -> new L008MemberPowerSanitizer.PowerSnapshot(ch.level(), authDps, authOverPower);

    var sanitized =
        L008MemberPowerSanitizer.sanitizeAndDispatch(
            dao, characterDao, lowbieId, lowbieSession, forgedPacket, overrides, authoritativeProvider);
    check(sanitized.accepted(), "valid character accepted");
    check(sanitized.modified(), "forged payload detected and modified");
    check(sanitized.claimed().level() == 70 && sanitized.claimed().overPower() == 999_999, "claimed recorded");
    check(sanitized.authoritative().level() == authLevel, "authoritative level is 10");
    check(sanitized.authoritative().villageDps() == authDps, "authoritative dps exact");
    check(sanitized.authoritative().overPower() == authOverPower, "authoritative overPower exact");
    check(Integer.valueOf(0).equals(overrides.get("Result")), "dispatch succeeded");

    PacketReader checkReader = new PacketReader(sanitized.sanitizedPacket().body());
    check(checkReader.u32() == authLevel, "sanitized wire level == 10");
    check(checkReader.u64() == authDps, "sanitized wire dps == 12345");
    check(checkReader.u32() == authOverPower, "sanitized wire overPower == 3456");
    check(checkReader.u8() == 1 && checkReader.u8() == 1, "ready & waiting flags preserved");

    // Verify raid_member table in SQLite stored authoritative values, not forged values
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT level, village_dps, over_power, is_ready, in_waiting_village "
                    + "FROM raid_member WHERE raid_serial = ? AND character_id = ?")) {
      ps.setInt(1, raid);
      ps.setInt(2, lowbieId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "raid_member row exists");
        check(rs.getInt(1) == authLevel, "db level == 10, got " + rs.getInt(1));
        check(rs.getLong(2) == authDps, "db village_dps == 12345, got " + rs.getLong(2));
        check(rs.getInt(3) == authOverPower, "db over_power == 3456, got " + rs.getInt(3));
        check(rs.getInt(4) == 0 && rs.getInt(5) == 0, "db ready/waiting flags protected from 0x57F0 tamper");
      }
    }

    // Verify defaultPowerSnapshot reads authoritative rank_dps_record & rank_combat_power tables
    CharacterDao.Character lowbieChar = characterDao.findById((long) lowbieId);
    var defaultSnap = L008MemberPowerSanitizer.defaultPowerSnapshot(db, lowbieSession, lowbieChar);
    check(defaultSnap.level() == authLevel, "default snapshot level == 10");
    check(defaultSnap.villageDps() == 888_888L, "default snapshot villageDps from rank_dps_record");
    check(defaultSnap.overPower() == 45_678, "default snapshot overPower from rank_combat_power");

    Map<String, Object> defaultOverrides = new LinkedHashMap<>();
    var defaultSanitized =
        L008MemberPowerSanitizer.sanitizeAndDispatch(
            dao, characterDao, lowbieId, lowbieSession, forgedPacket, defaultOverrides);
    check(defaultSanitized.accepted() && defaultSanitized.modified(), "default sanitizer overwrote forged packet");
    check(defaultSanitized.authoritative().villageDps() == 888_888L, "default dispatch dps == 888888");
    check(defaultSanitized.authoritative().overPower() == 45_678, "default dispatch overPower == 45678");
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT village_dps, over_power FROM raid_member WHERE raid_serial = ? AND character_id = ?")) {
      ps.setInt(1, raid);
      ps.setInt(2, lowbieId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "raid_member row exists after default dispatch");
        check(rs.getLong(1) == 888_888L, "db village_dps updated to rank_dps_record value");
        check(rs.getInt(2) == 45_678, "db over_power updated to rank_combat_power value");
      }
    }

    // Unknown character must be rejected before reaching RaidInstanceService
    Map<String, Object> badOverrides = new LinkedHashMap<>();
    var rejected =
        L008MemberPowerSanitizer.sanitizeAndDispatch(
            dao, characterDao, 999_999, newSession(999_999), forgedPacket, badOverrides);
    check(!rejected.accepted() && "CHARACTER_NOT_FOUND".equals(rejected.reason()), "unknown char rejected");
    check(Integer.valueOf(1).equals(badOverrides.get("Result")), "rejected Result=1");
  }

  private static void testCase5AntiArbitrageEscrowLootCap(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    int survivor = 5001;
    int kickedEscrowed = 5002;

    int raid = RaidInstanceService.createRaid(dao, survivor, 5001L, "Survivor", "AntiArb", "RgRd05", 1);
    check(raid > 0, "case5 raid created");
    check(RaidInstanceService.startRaid(dao, raid, survivor, wk), "case5 raid started");

    check(L008RaidContributionLedger.recordDamage(dao, raid, survivor, 1_000_000L), "survivor dmg");
    long now = System.currentTimeMillis();
    long minContrib = L008RaidGuardStore.configuredMinContribDamage();
    L008RaidGuardStore.recordContribution(dao, raid, survivor, 1_000_000L, minContrib, now);
    L008RaidGuardStore.recordContribution(dao, raid, kickedEscrowed, 1_000_000L, minContrib, now);

    var outcome =
        L008RaidSettlementCoordinator.settleRaidClearWithFallback(
            dao, raid, wk, 10_000L, 400L, "BossCore", 1);
    check(outcome.directGrants().size() == 1, "1 surviving contributor granted");
    check(outcome.directGrants().get(0).goldReward() == 5_000L, "anti-arbitrage capped gold to 50%");
    check(outcome.directGrants().get(0).diaReward() == 200L, "anti-arbitrage capped dia to 50%");
    check(queryGold(dao, survivor) == 5_000L && queryDia(dao, survivor) == 200L, "capped wallet persisted");
  }

  private static void seedFixture(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, "
              + "slot_index INTEGER NOT NULL DEFAULT 0, name TEXT NOT NULL DEFAULT 'P', "
              + "class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60, "
              + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, "
              + "dia INTEGER NOT NULL DEFAULT 0, "
              + "part_head INTEGER NOT NULL DEFAULT 0, part_upper INTEGER NOT NULL DEFAULT 0, "
              + "part_lower INTEGER NOT NULL DEFAULT 0, part_hand INTEGER NOT NULL DEFAULT 0, "
              + "part_foot INTEGER NOT NULL DEFAULT 0, part_face INTEGER NOT NULL DEFAULT 0, "
              + "part_eye INTEGER NOT NULL DEFAULT 0, "
              + "color_head INTEGER NOT NULL DEFAULT 0, color_upper INTEGER NOT NULL DEFAULT 0, "
              + "color_lower INTEGER NOT NULL DEFAULT 0, color_hand INTEGER NOT NULL DEFAULT 0, "
              + "color_foot INTEGER NOT NULL DEFAULT 0, color_face INTEGER NOT NULL DEFAULT 0, "
              + "color_eye INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) VALUES "
              + "(1001,1001,0,'MainDPS',1,70,0,0),"
              + "(1002,1002,0,'Leech1',1,70,0,0),"
              + "(1003,1003,0,'Afk0',1,70,0,0),"
              + "(2001,2001,0,'Carry',1,70,0,0),"
              + "(2002,2002,0,'Healer',2,70,0,0),"
              + "(2003,2003,0,'Mech',3,70,0,0),"
              + "(2004,2004,0,'Leech',1,70,0,0),"
              + "(3001,3001,0,'NormalBag',1,70,0,0),"
              + "(3002,3002,0,'FullBag',1,70,0,0),"
              + "(4001,4001,0,'Lowbie',1,10,0,0),"
              + "(5001,5001,0,'Survivor',1,70,0,0),"
              + "(5002,5002,0,'KickedEscrow',1,70,0,0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS rank_dps_record ("
              + "character_id INTEGER NOT NULL, player_name TEXT NOT NULL DEFAULT '', "
              + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
              + "stage_group_id TEXT NOT NULL DEFAULT 'GLOBAL', guild_name TEXT NOT NULL DEFAULT '', "
              + "dps INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
              + "is_overcome INTEGER NOT NULL DEFAULT 0, season_key TEXT NOT NULL DEFAULT 'CURRENT', "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, stage_group_id, season_key))");
      st.execute(
          "INSERT OR REPLACE INTO rank_dps_record("
              + "character_id, player_name, level, stage_group_id, dps, season_key, updated_at) VALUES "
              + "(4001, 'Lowbie', 10, 'GLOBAL', 320000, 'S1', 1000),"
              + "(4001, 'Lowbie', 10, 'RAID', 888888, 'CURRENT', 2000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS rank_combat_power ("
              + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
              + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
              + "guild_name TEXT NOT NULL DEFAULT '', combat_power INTEGER NOT NULL DEFAULT 0, "
              + "updated_at INTEGER NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO rank_combat_power("
              + "character_id, player_name, level, combat_power, updated_at) VALUES "
              + "(4001, 'Lowbie', 10, 45678, 2000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map (code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, "
              + "EquipInfo_MaxDurability REAL)");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo VALUES "
              + "(201,'BossCore','CONSUME_TAB',99,0,'HIGH',0),"
              + "(205,'FillerItem','CONSUME_TAB',1,0,'LOW',0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 0, "
              + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static void fillInventoryCompletely(P12WaveStateDao dao, int characterId, int slots) {
    dao.runAtomic(
        true,
        conn -> {
          for (int i = 0; i < slots; i++) {
            try {
              RewardInventory.give(conn, characterId, "FillerItem", 1);
            } catch (Exception failure) {
              throw new IllegalStateException("Failed to fill inventory slot " + i, failure);
            }
          }
          return null;
        });
  }

  private static void clearOneInventorySlot(P12WaveStateDao dao, int characterId) {
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "DELETE FROM character_inventory WHERE id = ("
                      + "SELECT id FROM character_inventory WHERE character_id = ? LIMIT 1)")) {
            ps.setInt(1, characterId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static long queryGold(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long queryDia(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement("SELECT dia FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryItemCount(P12WaveStateDao dao, int characterId, String itemId)
      throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryRaidState(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT state FROM raid_instance WHERE raid_serial = ?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int queryLootLogCount(P12WaveStateDao dao, int raidSerial, int characterId)
      throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial = ? AND character_id = ?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static Session newSession(int characterId) {
    Session session = new Session("l008-test-" + characterId, null, Stage.GAME);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account("acc-" + characterId);
    session.combatPlayerHp(1000.0);
    return session;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
