// 【模块职责】L008 定向单元与红队回归测试：验证三维贡献门禁、纯辅助免误杀、满包待领幂等补领与 0x57F0 战力防伪造。
// 【上游入口与下游输出】使用 java.io.tmpdir 临时 SQLite 库，独立运行且绝不触碰生产库。
// 【线程模型与不变量】包含 8 线程并发补领幂等压测，断言零双发、满包零丢奖、0/1 伤蹭奖率为 0%。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 org.jfzr.expansion.l008 任意类后必须全量通过本套件。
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
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l008.L008ContributionPolicy_PR1007;
import org.jfzr.expansion.l008.L008MemberPowerSanitizer_PR1007;
import org.jfzr.expansion.l008.L008PendingLootVault_PR1007;
import org.jfzr.expansion.l008.RaidParticipationContributions;
import org.jfzr.expansion.l008.L008RaidContributionLedger;
import org.jfzr.expansion.l008.L008RaidSettlementCoordinator_PR1007;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L008ContributionAndPendingLootTest_PR1007 {
  private L008ContributionAndPendingLootTest_PR1007() {}

  static void checkCrossWidthContribution(P12WaveStateDao dao) {
    final int raid = 9007, character = 9041;
    long wideScore = (long) Integer.MAX_VALUE + 17;
    boolean wrote = L008RaidContributionLedger.recordMechanicAction(dao, raid, character, wideScore);
    if (!wrote) {
      throw new AssertionError("ordinary raid contribution was not stored");
    }
    var view = RaidParticipationContributions.findContribution(dao, raid, character);
    if (view.mechanicScore() != Integer.MAX_VALUE
        || RaidParticipationContributions.loadContributions(dao, raid).getFirst().mechanicScore()
            != Integer.MAX_VALUE) {
      throw new AssertionError("participation view wrapped a legitimate wide mechanic score");
    }
    L008RaidContributionLedger.recordCappedMechanicAction(dao, raid, character, 3);
    var stored = L008RaidContributionLedger.loadContributions(dao, raid).getFirst();
    if (stored.mechanicScore() != wideScore || stored.activeTicks() != 2) {
      throw new AssertionError("a narrower contribution removed earlier points: " + stored);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l008-raid-guard-test-");
    Path dbPath = dir.resolve("l008_test.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testEmptyDbReadOnlySafety(dao);
      checkCrossWidthContribution(dao);
      seedTestSchema(dao);
      testCase1BlockProbe8LeecherAndAfk(dao);
      testCase2PureSupportAndMechanicEligibility(dao);
      testCase3FullInventoryFallbackAndConcurrentIdempotentClaim(dao);
      testCase4PowerSanitizerBlocks0x57F0Forgery(dao);
      testPendingLootExpiryAndNonRaidPassthrough(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L008ContributionAndPendingLootTest_PR1007 (all 4 acceptance cases + edge cases passed)");
  }

  private static void testEmptyDbReadOnlySafety(P12WaveStateDao dao) throws Exception {
    check(RaidParticipationContributions.loadContributions(dao, 1).isEmpty(), "empty contrib list");
    check(!RaidParticipationContributions.isEligibleContributor(dao, 1, 101), "empty not eligible");
    check(L008PendingLootVault_PR1007.listPendingLoot(dao, 101).isEmpty(), "empty pending list");
    check(L008PendingLootVault_PR1007.findPendingLoot(dao, 1, 101) == null, "empty pending find null");
    check(L008PendingLootVault_PR1007.expireStalePendingLoot(dao, System.currentTimeMillis()) == 0, "empty expire 0");
    var snap = L008MemberPowerSanitizer_PR1007.loadAuthoritativeSnapshot(dao, null, 101);
    check(snap.level() == 0 && snap.villageDps() == 0L && snap.overPower() == 0, "empty power snap zero");
    try (Connection conn = dao.database().open()) {
      check(!tableExists(conn, L008RaidContributionLedger.TABLE_CONTRIB), "read-only must not create contrib table");
      check(!tableExists(conn, L008PendingLootVault_PR1007.TABLE_PENDING_LOOT), "read-only must not create pending table");
    }
  }

  private static void seedTestSchema(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, "
          + "slot_index INTEGER NOT NULL DEFAULT 0, name TEXT NOT NULL DEFAULT '', "
          + "class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70, "
          + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, "
          + "dia INTEGER NOT NULL DEFAULT 0, "
          + "part_head INTEGER NOT NULL DEFAULT 0, part_upper INTEGER NOT NULL DEFAULT 0, "
          + "part_lower INTEGER NOT NULL DEFAULT 0, part_hand INTEGER NOT NULL DEFAULT 0, "
          + "part_foot INTEGER NOT NULL DEFAULT 0, part_face INTEGER NOT NULL DEFAULT 0, "
          + "part_eye INTEGER NOT NULL DEFAULT 0, color_head INTEGER NOT NULL DEFAULT 0, "
          + "color_upper INTEGER NOT NULL DEFAULT 0, color_lower INTEGER NOT NULL DEFAULT 0, "
          + "color_hand INTEGER NOT NULL DEFAULT 0, color_foot INTEGER NOT NULL DEFAULT 0, "
          + "color_face INTEGER NOT NULL DEFAULT 0, color_eye INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level, gold, dia) VALUES"
          + "(1001,1001,0,'MainDps',70,0,0),"
          + "(1002,1002,0,'OneDmgLeech',70,0,0),"
          + "(1003,1003,0,'ZeroDmgAfk',70,0,0),"
          + "(2001,2001,0,'CarryDps',70,0,0),"
          + "(2002,2002,0,'PureHealer',70,0,0),"
          + "(2003,2003,0,'MechSpec',70,0,0),"
          + "(3001,3001,0,'BagNormal',70,0,0),"
          + "(3002,3002,0,'BagFull',70,0,0),"
          + "(4001,4001,0,'LowLevelAlt',10,0,0)");
      st.execute("CREATE TABLE IF NOT EXISTS rank_dps_record("
          + "character_id INTEGER NOT NULL, player_name TEXT NOT NULL DEFAULT '', "
          + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
          + "stage_group_id TEXT NOT NULL DEFAULT 'GLOBAL', guild_name TEXT NOT NULL DEFAULT '', "
          + "dps INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
          + "is_overcome INTEGER NOT NULL DEFAULT 0, season_key TEXT NOT NULL DEFAULT 'CURRENT', "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, stage_group_id, season_key))");
      st.execute("CREATE TABLE IF NOT EXISTS rank_combat_power("
          + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
          + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
          + "guild_name TEXT NOT NULL DEFAULT '', combat_power INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL)");
      st.execute("INSERT OR REPLACE INTO rank_dps_record(character_id, player_name, dps, updated_at) "
          + "VALUES(4001, 'LowLevelAlt', 1234, 1000)");
      st.execute("INSERT OR REPLACE INTO rank_combat_power(character_id, player_name, combat_power, updated_at) "
          + "VALUES(4001, 'LowLevelAlt', 5678, 1000)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(801,'L008BossCore','CONSUME_TAB',99,0,'HIGH',0),"
          + "(802,'FillerItem','CONSUME_TAB',1,0,'LOW',0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1,"
          + " equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  /** 用例 1：封堵 PROBE8 1 伤蹭奖与 0 伤翻牌 */
  private static void testCase1BlockProbe8LeecherAndAfk(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-23T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 1001, 1001L, "MainDps", "Probe8Raid", "SKY_RAID", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 1002, 1002L, "OneDmgLeech", 2, wk), "leecher joined");
    check(RaidInstanceService.joinRaid(dao, raid, 1003, 1003L, "ZeroDmgAfk", 3, wk), "afk joined");
    check(RaidInstanceService.startRaid(dao, raid, 1001, wk), "raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "phase 2 reached");

    check(L008RaidContributionLedger.recordDamage(dao, raid, 1001, 10_000_000L), "main damage recorded");
    check(L008RaidContributionLedger.recordDamage(dao, raid, 1002, 1L), "1dmg leecher recorded");
    check(!L008RaidContributionLedger.recordDamage(dao, raid, 1003, 0L), "0dmg rejected by ledger");

    List<Integer> eligible =
        RaidParticipationContributions.loadEligibleContributorIds(dao, raid, L008ContributionPolicy_PR1007.DEFAULT);
    check(eligible.equals(List.of(1001)), "only main dps eligible, got " + eligible);

    List<Packet> sentNotices = new ArrayList<>();
    L008RaidSettlementCoordinator_PR1007 coordinator =
        new L008RaidSettlementCoordinator_PR1007(dao, L008ContributionPolicy_PR1007.DEFAULT, (s, p) -> sentNotices.add(p));
    Session mainSession = mockSession(1001);
    Session leechSession = mockSession(1002);
    Session afkSession = mockSession(1003);

    check(coordinator.guardStageSettlementOpen(null, mainSession, raid), "main dps can open cards");
    check(coordinator.guardStageSettlementClaim(null, mainSession, new byte[0], raid), "main dps can claim cards");
    check(!coordinator.guardStageSettlementOpen(null, leechSession, raid), "1dmg leecher blocked from open");
    check(!coordinator.guardStageSettlementClaim(null, leechSession, new byte[0], raid), "1dmg leecher blocked from claim");
    check(!coordinator.guardStageSettlementOpen(null, afkSession, raid), "0dmg afk blocked from open");
    check(!coordinator.guardStageSettlementClaim(null, afkSession, new byte[0], raid), "0dmg afk blocked from claim");
    check(sentNotices.size() == 4, "4 rejection notices sent, got " + sentNotices.size());
    check(sentNotices.stream().allMatch(p -> p.opcode() == L008RaidSettlementCoordinator_PR1007.SYSTEM_NOTICE_OPCODE),
        "all notices use opcode 3695");

    var outcome =
        L008RaidSettlementCoordinator_PR1007.settleRaidClearWithFallback(
            dao, raid, wk, 100_000L, 500L, "L008BossCore", 1);
    check(outcome.grants().size() == 1, "only 1 grant");
    check(outcome.grants().get(0).characterId() == 1001, "main dps gets grant");
    check(outcome.grants().get(0).goldReward() == 100_000L, "main dps gets 100% gold");
    check(outcome.grants().get(0).diaReward() == 500L, "main dps gets 100% dia");
    check(outcome.excludedMembers().contains(1002) && outcome.excludedMembers().contains(1003),
        "leecher and afk recorded in excludedMembers");
    check(queryGold(dao, 1001) == 100_000L && queryDia(dao, 1001) == 500L, "main wallet credited 100%");
    check(queryGold(dao, 1002) == 0L && queryGold(dao, 1003) == 0L, "leecher & afk wallet untouched");
    check(countItem(dao, 1001, "L008BossCore") == 1L
        && countItem(dao, 1002, "L008BossCore") == 0L
        && countItem(dao, 1003, "L008BossCore") == 0L, "only main dps receives boss item");
  }

  /** 用例 2：纯辅助治疗与纯机制位免误杀 */
  private static void testCase2PureSupportAndMechanicEligibility(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-23T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 2001, 2001L, "CarryDps", "SupportRaid", "VOID_RAID", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 2002, 2002L, "PureHealer", 2, wk), "healer joined");
    check(RaidInstanceService.joinRaid(dao, raid, 2003, 2003L, "MechSpec", 3, wk), "mech joined");
    check(RaidInstanceService.startRaid(dao, raid, 2001, wk), "raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "phase 2 reached");

    check(L008RaidContributionLedger.recordDamage(dao, raid, 2001, 8_000_000L), "carry dps recorded");
    check(L008RaidContributionLedger.recordEffectiveHeal(dao, raid, 2001, 9_500L), "carry self heal");
    check(L008RaidContributionLedger.recordEffectiveHeal(dao, raid, 2002, 500L), "healer 5% effective heal");
    check(L008RaidContributionLedger.recordCappedMechanicAction(dao, raid, 2003, 1), "mech specialist score=1");

    List<Integer> eligible =
        RaidParticipationContributions.loadEligibleContributorIds(dao, raid, L008ContributionPolicy_PR1007.DEFAULT);
    check(eligible.equals(List.of(2001, 2002, 2003)), "all 3 roles eligible, got " + eligible);

    L008RaidSettlementCoordinator_PR1007 coordinator = new L008RaidSettlementCoordinator_PR1007(dao);
    check(coordinator.guardStageSettlementOpen(null, mockSession(2002), raid), "pure healer passes card open");
    check(coordinator.guardStageSettlementClaim(null, mockSession(2002), new byte[0], raid), "pure healer passes claim");
    check(coordinator.guardStageSettlementOpen(null, mockSession(2003), raid), "mech spec passes card open");
    check(coordinator.guardStageSettlementClaim(null, mockSession(2003), new byte[0], raid), "mech spec passes claim");

    var outcome =
        L008RaidSettlementCoordinator_PR1007.settleRaidClearWithFallback(
            dao, raid, wk, 90_000L, 300L, "L008BossCore", 1);
    check(outcome.grants().size() == 3, "all 3 members granted");
    check(outcome.excludedMembers().isEmpty(), "no member falsely excluded");
    check(queryGold(dao, 2001) == 30_000L
        && queryGold(dao, 2002) == 30_000L
        && queryGold(dao, 2003) == 30_000L, "equal gold split across dps/healer/mech");
    check(countItem(dao, 2001, "L008BossCore") == 1L
        && countItem(dao, 2002, "L008BossCore") == 1L
        && countItem(dao, 2003, "L008BossCore") == 1L, "all 3 receive boss item");
  }

  /** 用例 3：满包待领兜底与并发/重复幂等补领 */
  private static void testCase3FullInventoryFallbackAndConcurrentIdempotentClaim(
      P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-23T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 3001, 3001L, "BagNormal", "FullBagRaid", "ICE_RAID", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 3002, 3002L, "BagFull", 2, wk), "bagFull joined");
    check(RaidInstanceService.startRaid(dao, raid, 3001, wk), "raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "phase 2 reached");

    check(L008RaidContributionLedger.recordDamage(dao, raid, 3001, 5_000_000L), "3001 damage");
    check(L008RaidContributionLedger.recordDamage(dao, raid, 3002, 5_000_000L), "3002 damage");

    fillInventoryToCapacity(dao, 3002, 32);

    var outcome =
        L008RaidSettlementCoordinator_PR1007.settleRaidClearWithFallback(
            dao, raid, wk, 20_000L, 200L, "L008BossCore", 1);
    check(outcome.grants().size() == 1 && outcome.grants().get(0).characterId() == 3001,
        "3001 granted immediately");
    check(outcome.stashedMembers().size() == 1 && outcome.stashedMembers().get(0).characterId() == 3002,
        "3002 stashed to pending vault");
    check("CLEARED".equals(queryRaidState(dao, raid)), "raid state CLEARED");
    check(queryGold(dao, 3001) == 10_000L && countItem(dao, 3001, "L008BossCore") == 1L,
        "3001 received immediate loot");
    check(queryGold(dao, 3002) == 0L && countItem(dao, 3002, "L008BossCore") == 0L,
        "3002 immediate wallet/bag untouched before claim");

    var pendingList = L008PendingLootVault_PR1007.listPendingLoot(dao, 3002);
    check(pendingList.size() == 1, "3002 has 1 pending loot row");
    long pendingId = pendingList.get(0).pendingId();
    check(L008PendingLootVault_PR1007.STATUS_PENDING.equals(pendingList.get(0).status()), "status PENDING");

    var stillFull = L008PendingLootVault_PR1007.claimPendingLoot(dao, 3002, pendingId);
    check(!stillFull.claimed() && "INVENTORY_FULL".equals(stillFull.code()),
        "claim while still full returns INVENTORY_FULL");
    check(L008PendingLootVault_PR1007.STATUS_PENDING.equals(
            L008PendingLootVault_PR1007.findPendingLoot(dao, raid, 3002).status()),
        "rollback keeps status PENDING");
    check(queryGold(dao, 3002) == 0L && queryDia(dao, 3002) == 0L, "wallet unchanged after full rollback");

    freeOneInventorySlot(dao, 3002);

    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger successCount = new AtomicInteger(0);
    List<Future<L008PendingLootVault_PR1007.ClaimResult>> futures = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      futures.add(
          pool.submit(
              () -> {
                ready.countDown();
                start.await();
                var res = L008PendingLootVault_PR1007.claimPendingLoot(dao, 3002, pendingId);
                if (res.claimed()) {
                  successCount.incrementAndGet();
                }
                return res;
              }));
    }
    ready.await();
    start.countDown();
    for (Future<L008PendingLootVault_PR1007.ClaimResult> f : futures) {
      f.get();
    }
    pool.shutdown();

    var repeat = L008PendingLootVault_PR1007.claimPendingLoot(dao, 3002, pendingId);
    check(successCount.get() == 1, "exactly 1 concurrent claim succeeded, got " + successCount.get());
    check(!repeat.claimed() && "ALREADY_CLAIMED".equals(repeat.code()), "repeat claim idempotently rejected");
    check(L008PendingLootVault_PR1007.STATUS_CLAIMED.equals(
            L008PendingLootVault_PR1007.findPendingLoot(dao, raid, 3002).status()),
        "status transitioned to CLAIMED");
    check(countItem(dao, 3002, "L008BossCore") == 1L, "boss item granted exactly once");
    check(queryGold(dao, 3002) == 10_000L && queryDia(dao, 3002) == 100L,
        "wallet credited exactly once (zero double-grant)");
  }

  /** 用例 4：0x57F0 战力防伪造 */
  private static void testCase4PowerSanitizerBlocks0x57F0Forgery(P12WaveStateDao dao) throws Exception {
    int raid = RaidInstanceService.createRaid(dao, 4001, 4001L, "LowLevelAlt", "PowerRaid", "FIRE_RAID", 2);
    check(raid > 0, "raid created for power test");

    byte[] forgedBody =
        new PacketWriter()
            .u32(70L)
            .u64(999_999_999L)
            .u32(999_999L)
            .u8(1)
            .u8(1)
            .toByteArray();
    Packet forgedPacket = new Packet(RaidInstanceService.OP_UPDATE_MEMBER_INFO, forgedBody);
    CharacterDao characterDao = new CharacterDao(dao.database());
    Map<String, Object> overrides = new LinkedHashMap<>();

    var sanitizeResult =
        L008MemberPowerSanitizer_PR1007.handleSanitizedUpdateMemberInfo(
            dao, characterDao, 4001, mockSession(4001), forgedPacket, overrides);

    check(sanitizeResult.modified(), "forged packet detected as modified");
    check(sanitizeResult.reportedLevel() == 70 && sanitizeResult.reportedOverPower() == 999_999,
        "reported forged values captured");
    check(sanitizeResult.authoritative().level() == 10
        && sanitizeResult.authoritative().villageDps() == 1234L
        && sanitizeResult.authoritative().overPower() == 5678,
        "authoritative snapshot matches server tables");
    check(Integer.valueOf(0).equals(overrides.get("Result")), "RaidInstanceService accepted sanitized packet");

    try (Connection conn = dao.database().open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT level, village_dps, over_power, is_ready, in_waiting_village "
                    + "FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raid);
      ps.setInt(2, 4001);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "raid_member row exists");
        check(rs.getInt(1) == 10, "persisted level strictly authoritative 10, got " + rs.getInt(1));
        check(rs.getLong(2) == 1234L, "persisted village_dps strictly 1234, got " + rs.getLong(2));
        check(rs.getInt(3) == 5678, "persisted over_power strictly 5678, got " + rs.getInt(3));
        check(rs.getInt(4) == 1 && rs.getInt(5) == 1, "is_ready and in_waiting flags preserved");
      }
    }
  }

  private static void testPendingLootExpiryAndNonRaidPassthrough(P12WaveStateDao dao) {
    L008RaidSettlementCoordinator_PR1007 coordinator = new L008RaidSettlementCoordinator_PR1007(dao);
    check(coordinator.guardStageSettlementOpen(null, mockSession(1003), 0),
        "non-raid raidSerial=0 passes open");
    check(coordinator.guardStageSettlementClaim(null, mockSession(1003), new byte[0], -1),
        "non-raid raidSerial=-1 passes claim");

    long pendingId =
        L008PendingLootVault_PR1007.stashPendingLoot(
            dao, 9999, "EXPIRE_RAID", "2026-W52", 3002, 500L, 10L, "L008BossCore", 1);
    check(pendingId > 0L, "stashed record for expiry test");
    long futureMs = System.currentTimeMillis() + L008PendingLootVault_PR1007.DEFAULT_TTL_MILLIS + 60_000L;
    var expiredClaim = L008PendingLootVault_PR1007.claimPendingLoot(dao, 3002, pendingId, futureMs);
    check(!expiredClaim.claimed() && "EXPIRED".equals(expiredClaim.code()),
        "expired pending loot rejected");
  }

  private static Session mockSession(int characterId) {
    Session s = new Session("l008-test-" + characterId, null, Stage.GAME);
    s.characterId(characterId);
    s.accountId(characterId);
    return s;
  }

  private static void fillInventoryToCapacity(P12WaveStateDao dao, int characterId, int slots)
      throws Exception {
    dao.runAtomic(
        true,
        conn -> {
          for (int i = 0; i < slots; i++) {
            try {
              RewardInventory.give(conn, characterId, "FillerItem", 1);
            } catch (Exception ex) {
              throw new IllegalStateException("Failed to fill inventory slot " + i, ex);
            }
          }
          return null;
        });
  }

  private static void freeOneInventorySlot(P12WaveStateDao dao, int characterId) throws Exception {
    dao.runAtomic(
        true,
        conn -> {
          try {
            RewardInventory.remove(conn, characterId, "FillerItem", 1);
          } catch (Exception ex) {
            throw new IllegalStateException("Failed to free inventory slot", ex);
          }
          return null;
        });
  }

  private static long countItem(P12WaveStateDao dao, int characterId, String itemId) throws Exception {
    try (Connection conn = dao.database().open()) {
      return RewardInventory.count(conn, characterId, itemId);
    }
  }

  private static long queryGold(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long queryDia(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement("SELECT dia FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String queryRaidState(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT state FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
