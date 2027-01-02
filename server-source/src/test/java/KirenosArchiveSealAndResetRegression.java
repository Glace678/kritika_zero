// 【模块职责】验证 RankingPersistenceService 原生赛季封板、CURRENT 归档清空、双唯一键领奖核销与单事务选季闭环。
// 【上游入口与下游输出】直接调用 archiveCurrentSeason 与经 P12WaveRouter.dispatch 驱动 0x9914，使用独立临时 SQLite 库，不依赖外部 Resource 目录。
// 【线程模型与不变量】覆盖串行跨周/二次归档/存量库兼容与多线程并发齐射，断言零刷金、同名次单赢家及异常整事务回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更归档封板表、领奖唯一索引或 handleKirenosReward 事务边界后运行本回归。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;

public final class KirenosArchiveSealAndResetRegression {
  private static int assertions;

  private KirenosArchiveSealAndResetRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("kirenos-archive-seal-reset-");
    try {
      verifyScenarioACrossWeekNoGoldFarm(dir);
      verifyScenarioBSealProtectsCurrentAndDualChampion(dir);
      verifyScenarioCConcurrentClaimSingleWinner(dir);
      verifyScenarioDLegacyCompatEmptyAndRollbacks(dir);
    } finally {
      deleteTempDir(dir);
    }
    System.out.println("PASS: KirenosArchiveSealAndResetRegression assertions=" + assertions);
  }

  private static void verifyScenarioACrossWeekNoGoldFarm(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenarioA.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedWalletTable(db);
        insertCharacter(db, 1001, 0L);
        P12WaveStateDao dao = new P12WaveStateDao(db);

        RankingPersistenceService.recordDps(
            dao, 1001, "PlayerA", 1, 70, RankingPersistenceService.STAGE_GROUP_KIRENOS,
            "GuildA", 500_000L, 12_000L, true);
        int archivedW51 = RankingPersistenceService.archiveCurrentSeason(dao, "2026-W51");
        check(archivedW51 == 1, "A: archive 2026-W51 copied 1 row");
        check(countSeasonRows(db, "CURRENT") == 0L, "A: CURRENT cleared to 0 after archive");
        check(countSealRows(db, "2026-W51") == 1L, "A: 2026-W51 sealed in rank_season_seal");

        Session playerA = makeSession(1001, "PlayerA");
        long res1 = claimKirenos(db, playerA, null);
        check(res1 == 0L, "A: PlayerA first claim on 2026-W51 succeeds");
        check(readGold(db, 1001) == 500_000L, "A: PlayerA credited 500,000 gold");

        // Next week with zero participation: archive 2026-W52 copies 0 rows and seals 2026-W52
        int archivedW52 = RankingPersistenceService.archiveCurrentSeason(dao, "2026-W52");
        check(archivedW52 == 0, "A: empty CURRENT archive 2026-W52 returns 0");
        check(countSeasonRows(db, "2026-W52") == 0L, "A: 2026-W52 has 0 rows");
        check(countSealRows(db, "2026-W52") == 1L, "A: empty 2026-W52 still sealed");

        // Re-claiming default latest season resolves 2026-W51 -> Result=4
        long resDefault = claimKirenos(db, playerA, null);
        check(resDefault == 4L, "A: default repeat claim returns Result=4");
        // Explicitly claiming 2026-W52 -> unranked Result=3
        long resExplicitW52 = claimKirenos(db, playerA, "2026-W52");
        check(resExplicitW52 == 3L, "A: explicit empty 2026-W52 returns Result=3");
        check(readGold(db, 1001) == 500_000L, "A: PlayerA total gold stays 500,000");

        // Empty-sealed 2026-W52 must reject later backfill and preserve new CURRENT rows
        RankingPersistenceService.recordDps(
            dao, 1001, "PlayerA", 1, 70, RankingPersistenceService.STAGE_GROUP_KIRENOS,
            "GuildA", 600_000L, 11_000L, true);
        int backfillW52 = RankingPersistenceService.archiveCurrentSeason(dao, "2026-W52");
        check(backfillW52 == 0, "A: re-archiving empty-sealed 2026-W52 returns 0");
        check(countSeasonRows(db, "2026-W52") == 0L, "A: 2026-W52 remains empty");
        check(countSeasonRows(db, "CURRENT") == 1L, "A: new CURRENT preserved on rejected re-archive");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyScenarioBSealProtectsCurrentAndDualChampion(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenarioB.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedWalletTable(db);
        insertCharacter(db, 2001, 0L);
        insertCharacter(db, 2002, 0L);
        P12WaveStateDao dao = new P12WaveStateDao(db);

        RankingPersistenceService.recordDps(
            dao, 2001, "PlayerA", 1, 70, RankingPersistenceService.STAGE_GROUP_KIRENOS,
            "GuildA", 500_000L, 15_000L, true);
        check(RankingPersistenceService.archiveCurrentSeason(dao, "2026-W51") == 1,
            "B: archive 2026-W51 copied 1 row");

        // PlayerA claims rank 1 of 2026-W51
        Session playerA = makeSession(2001, "PlayerA");
        check(claimKirenos(db, playerA, "2026-W51") == 0L, "B: PlayerA claims rank 1");
        check(readGold(db, 2001) == 500_000L, "B: PlayerA received 500,000");

        // PlayerB posts higher DPS in new season CURRENT
        RankingPersistenceService.recordDps(
            dao, 2002, "PlayerB", 2, 70, RankingPersistenceService.STAGE_GROUP_KIRENOS,
            "GuildB", 900_000L, 10_000L, true);

        // Repeat archive into sealed 2026-W51 must return 0, not append, and not wipe CURRENT
        int repeat = RankingPersistenceService.archiveCurrentSeason(dao, "2026-W51");
        check(repeat == 0, "B: repeat archive into sealed 2026-W51 returns 0");
        check(countSeasonRows(db, "2026-W51") == 1L, "B: 2026-W51 snapshot row count unchanged");
        check(countSeasonRows(db, "CURRENT") == 1L, "B: PlayerB CURRENT row not deleted");

        // PlayerB explicitly claiming 2026-W51 is unranked (Result=3)
        Session playerB = makeSession(2002, "PlayerB");
        check(claimKirenos(db, playerB, "2026-W51") == 3L, "B: PlayerB unranked in 2026-W51");

        // Even if DB is tampered to inject PlayerB as rank 1 in 2026-W51, unique (season_key, claimed_rank) blocks it
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT INTO rank_dps_record VALUES("
              + "2002,'PlayerB',2,70,'KIRENOS','GuildB',900000,10000,1,'2026-W51',999999)");
        }
        check(claimKirenos(db, playerB, "2026-W51") == 4L,
            "B: dual-champion same claimed_rank=1 blocked with Result=4");
        check(readGold(db, 2002) == 0L, "B: PlayerB gold remains 0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyScenarioCConcurrentClaimSingleWinner(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenarioC.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedWalletTable(db);
        insertCharacter(db, 3001, 0L);
        P12WaveStateDao dao = new P12WaveStateDao(db);

        RankingPersistenceService.recordDps(
            dao, 3001, "RaceHero", 1, 70, RankingPersistenceService.STAGE_GROUP_KIRENOS,
            "GuildR", 777_000L, 12_000L, true);
        check(RankingPersistenceService.archiveCurrentSeason(dao, "2026-W51") == 1,
            "C: archive 2026-W51 copied 1 row");

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger alreadyClaimed = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          futures.add(pool.submit(() -> {
            ready.countDown();
            try {
              start.await();
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              return;
            }
            long code = claimKirenos(db, makeSession(3001, "RaceHero"), "2026-W51");
            if (code == 0L) {
              wins.incrementAndGet();
            } else if (code == 4L) {
              alreadyClaimed.incrementAndGet();
            } else {
              throw new AssertionError("Unexpected concurrent claim result=" + code);
            }
          }));
        }
        ready.await();
        start.countDown();
        for (Future<?> future : futures) {
          future.get();
        }
        pool.shutdownNow();

        check(wins.get() == 1, "C: exactly 1 concurrent winner, got " + wins.get());
        check(alreadyClaimed.get() == threads - 1,
            "C: all other threads got Result=4, got " + alreadyClaimed.get());
        check(readGold(db, 3001) == 500_000L, "C: wallet credited exactly once");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyScenarioDLegacyCompatEmptyAndRollbacks(Path dir) throws Exception {
    verifyEmptyAndUnrankedDoNotCreateClaimTable(dir);
    verifyLegacyUnsealedSeasonAndOnlineIndexBackfill(dir);
    verifyGoldOverflowAndInventoryFullRollbacks(dir);
  }

  private static void verifyEmptyAndUnrankedDoNotCreateClaimTable(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenarioD-empty.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        Session actor = makeSession(4001, "EmptyUser");
        check(claimKirenos(db, actor, null) == 1L, "D1: empty DB returns Result=1");
        check(!tableExists(db, "rank_kirenos_reward_claim"),
            "D1: empty DB did not create rank_kirenos_reward_claim");

        // Create rank_dps_record only (without rank_kirenos_reward_claim), insert CURRENT only
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE rank_dps_record ("
              + "character_id INTEGER NOT NULL, player_name TEXT NOT NULL DEFAULT '', "
              + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
              + "stage_group_id TEXT NOT NULL DEFAULT 'GLOBAL', guild_name TEXT NOT NULL DEFAULT '', "
              + "dps INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
              + "is_overcome INTEGER NOT NULL DEFAULT 0, season_key TEXT NOT NULL DEFAULT 'CURRENT', "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, stage_group_id, season_key))");
          st.execute("INSERT INTO rank_dps_record VALUES("
              + "4001,'EmptyUser',1,70,'KIRENOS','G',10000,1000,0,'CURRENT',100)");
        }
        check(claimKirenos(db, actor, null) == 2L, "D1: CURRENT-only returns Result=2");
        check(!tableExists(db, "rank_kirenos_reward_claim"),
            "D1: CURRENT-only did not create rank_kirenos_reward_claim");

        // Add archived row for another player -> actor is unranked (Result=3) and still no claim table
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT INTO rank_dps_record VALUES("
              + "4002,'Other',1,70,'KIRENOS','G',50000,1000,0,'S2026_W1',200)");
        }
        check(claimKirenos(db, actor, null) == 3L, "D1: unranked player returns Result=3");
        check(!tableExists(db, "rank_kirenos_reward_claim"),
            "D1: unranked rejection did not create rank_kirenos_reward_claim");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyLegacyUnsealedSeasonAndOnlineIndexBackfill(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenarioD-legacy.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedWalletTable(db);
        insertCharacter(db, 5001, 1000L);
        insertCharacter(db, 5002, 1000L);
        // Simulate pre-upgrade DB: no rank_season_seal, legacy claim table WITHOUT UNIQUE(season_key, claimed_rank)
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE rank_dps_record ("
              + "character_id INTEGER NOT NULL, player_name TEXT NOT NULL DEFAULT '', "
              + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
              + "stage_group_id TEXT NOT NULL DEFAULT 'GLOBAL', guild_name TEXT NOT NULL DEFAULT '', "
              + "dps INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
              + "is_overcome INTEGER NOT NULL DEFAULT 0, season_key TEXT NOT NULL DEFAULT 'CURRENT', "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, stage_group_id, season_key))");
          st.execute("CREATE TABLE rank_kirenos_reward_claim ("
              + "season_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
              + "claimed_rank INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
              + "PRIMARY KEY (season_key, character_id))");
          st.execute("INSERT INTO rank_dps_record VALUES"
              + "(5001,'LegacyK',1,70,'KIRENOS','G1',60000,20000,1,'S2026_W1',2000),"
              + "(5002,'GlobalOnly',1,70,'GLOBAL','G2',999000,10000,1,'S2026_W2',3000),"
              + "(5002,'CurrentPlayer',1,70,'KIRENOS','G2',80000,15000,1,'CURRENT',4000)");
        }

        // Claiming default skips S2026_W2 (GLOBAL-only) and claims legacy unsealed S2026_W1
        Session char5001 = makeSession(5001, "LegacyK");
        check(claimKirenos(db, char5001, null) == 0L, "D2: legacy S2026_W1 claim skips S2026_W2");
        check(readGold(db, 5001) == 501_000L, "D2: legacy S2026_W1 credited 500,000");

        // Online unique index must now block a second character claiming rank 1 in S2026_W1
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT INTO rank_dps_record VALUES("
              + "5002,'InjectedTop',1,70,'KIRENOS','G2',999999,5000,1,'S2026_W1',2500)");
        }
        check(claimKirenos(db, makeSession(5002, "InjectedTop"), "S2026_W1") == 4L,
            "D2: online unique index blocks duplicate claimed_rank=1 on legacy table");

        // Calling archiveCurrentSeason on legacy S2026_W1 must return 0, backfill seal, and NOT clear CURRENT
        P12WaveStateDao dao = new P12WaveStateDao(db);
        check(RankingPersistenceService.archiveCurrentSeason(dao, "S2026_W1") == 0,
            "D2: archiveCurrentSeason on legacy S2026_W1 returns 0");
        check(countSealRows(db, "S2026_W1") == 1L, "D2: legacy S2026_W1 seal backfilled");
        check(countSeasonRows(db, "CURRENT") == 1L, "D2: CURRENT preserved when legacy season rejected");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyGoldOverflowAndInventoryFullRollbacks(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenarioD-rollback.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedFullRewardFixtures(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        RankingPersistenceService.recordDps(
            dao, 6001, "RichHero", 1, 70, RankingPersistenceService.STAGE_GROUP_KIRENOS,
            "G", 90_000L, 10_000L, true);
        RankingPersistenceService.recordDps(
            dao, 6002, "FullBagHero", 1, 70, RankingPersistenceService.STAGE_GROUP_KIRENOS,
            "G", 80_000L, 11_000L, true);
        check(RankingPersistenceService.archiveCurrentSeason(dao, "2026-W51") == 2,
            "D3: archived 2 players");

        // Gold overflow -> Result=6, claim rolled back, retry succeeds after lowering gold
        Session rich = makeSession(6001, "RichHero");
        check(claimKirenos(db, rich, "2026-W51") == 6L, "D3: gold overflow returns Result=6");
        check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim WHERE character_id=6001") == 0L,
            "D3: gold overflow rolled back claim receipt");
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("UPDATE game_character SET gold=1000 WHERE id=6001");
        }
        check(claimKirenos(db, rich, "2026-W51") == 0L, "D3: retry after gold fix succeeds");
        check(readGold(db, 6001) == 121_000L, "D3: gold retry credited +120,000");

        // Full inventory -> Result=5, claim & gold rolled back, retry succeeds after freeing slot
        Session fullBag = makeSession(6002, "FullBagHero");
        check(claimKirenos(db, fullBag, "2026-W51") == 5L, "D3: full bag returns Result=5");
        check(scalarCount(db, "SELECT COUNT(*) FROM rank_kirenos_reward_claim WHERE character_id=6002") == 0L,
            "D3: full bag rolled back claim receipt");
        check(readGold(db, 6002) == 5000L, "D3: full bag rolled back gold");
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("DELETE FROM character_inventory WHERE character_id=6002 AND slot_index=1");
        }
        check(claimKirenos(db, fullBag, "2026-W51") == 0L, "D3: retry after freeing slot succeeds");
        check(readGold(db, 6002) == 125_000L, "D3: bag retry credited +120,000");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void seedWalletTable(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70, "
          + "gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
    }
  }

  private static void insertCharacter(Database db, int charId, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO game_character(id,level,gold,delete_at) VALUES(?,70,?,NULL)")) {
      ps.setInt(1, charId);
      ps.setLong(2, gold);
      ps.executeUpdate();
    }
  }

  private static void seedFullRewardFixtures(Database db) throws Exception {
    seedWalletTable(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting("
          + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
          + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
          + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
          + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, "
          + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER, item_id TEXT, "
          + "item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, "
          + "equipped INTEGER, tab INTEGER, option_choice TEXT)");
      st.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES('CONSUME', 2, 'ROLE')");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(9001, 'KIRENOS_MEDAL', 'CONSUME', 10, 999, 'RARE', 0.0)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 2, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT OR REPLACE INTO gameplay_setting VALUES("
          + "'kirenos_rank_reward_tiers','1-10=gold:120000,item:KIRENOS_MEDAL:2','test')");
      st.execute("INSERT OR REPLACE INTO game_character(id,level,gold,delete_at) VALUES"
          + "(6001,70,2147483600,NULL),(6002,70,5000,NULL)");
      st.execute("INSERT INTO character_inventory("
          + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,"
          + "item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
          + "(6002,0,0,1001,0,'BLOCKER_A',9901,'COMMON',0.0,1,0,2),"
          + "(6002,1,1,1002,0,'BLOCKER_B',9902,'COMMON',0.0,1,0,2)");
    }
  }

  private static Session makeSession(int charId, String accountName) {
    Session session = new Session("kirenos-seal-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(accountName);
    return session;
  }

  private static long claimKirenos(Database db, Session session, String explicitSeason) {
    byte[] body = explicitSeason == null ? new byte[0] : RoleListBuilder.wstr(explicitSeason);
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, session, new Packet(RankingPersistenceService.OP_KIRENOS_REWARD, body), sink::add);
    check(handled && sink.size() == 1, "0x9914 dispatched with single reply");
    P12BinaryWireCodec.RouteSchema schema =
        P12BinaryWireCodec.route(RankingPersistenceService.OP_KIRENOS_REWARD);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
    Object val = decoded.get("Result");
    check(val instanceof Number, "0x9914 reply has numeric Result");
    return ((Number) val).longValue();
  }

  private static long countSeasonRows(Database db, String seasonKey) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM rank_dps_record WHERE season_key=?")) {
      ps.setString(1, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long countSealRows(Database db, String seasonKey) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM rank_season_seal WHERE season_key=?")) {
      ps.setString(1, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long scalarCount(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static void deleteTempDir(Path dir) throws Exception {
    try (var stream = Files.list(dir)) {
      for (Path entry : stream.toList()) {
        Files.deleteIfExists(entry);
      }
    }
    Files.deleteIfExists(dir);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("KirenosArchiveSealAndResetRegression failed: " + message);
    }
  }
}
