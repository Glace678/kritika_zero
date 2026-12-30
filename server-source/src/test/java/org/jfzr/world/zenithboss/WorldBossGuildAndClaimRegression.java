/* 【模块职责】验证世界领主公会伤害榜与分页、公会排名奖励原子发放、历史窗口跨期防重放与 32 位万分比血量编码。
 * 【上游入口与下游输出】独立命令行回归入口，使用隔离临时 SQLite 库调用 WorldBossService、WorldBossRewards 与 WorldBossQueries。
 * 【线程模型与不变量】单线程隔离临时库并自动清理；只读空库零建表，发奖与回执同事务提交或回滚，旧窗被取代严格拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】全部用例使用显式模拟时钟 now，禁止修改 RewardInventory 或放宽断言。
 */

package org.jfzr.world.zenithboss;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.util.SlotKey;

public final class WorldBossGuildAndClaimRegression {
  private WorldBossGuildAndClaimRegression() {}

  public static void main(String[] args) throws Exception {
    verifyGuildLeaderboardAndPagination();
    verifyPersonalLeaderboardPagination();
    verifyGuildRankRewardAndAtomicRollback();
    verifySupersededWindowClaimRejected();
    verifyBossHpU32BasisPointsNoSaturation();
    System.out.println("PASS WorldBossGuildAndClaimRegression: all 5 cases passed");
  }

  private static void verifyGuildLeaderboardAndPagination() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-guild-board-");
    try (Database db = openDb(tmpDir)) {
      var emptyGuild = WorldBossService.guildLeaderboardPage(db, 999L, 1, 10);
      check(emptyGuild.items().isEmpty() && emptyGuild.totalCount() == 0L && emptyGuild.pageCount() == 0,
          "empty db guildLeaderboardPage must return empty page");
      try (Connection conn = db.open()) {
        check(!WorldBossService.hasSchema(conn), "empty guildLeaderboardPage must not create schema");
      }

      Instant t0 = Instant.parse("2026-12-23T12:00:00Z");
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 10_000L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();
      // Guild 30: 300 total (last hit t0+20); Guild 10: 300 total (last hit t0+30);
      // Guild 20: 300 total (last hit t0+30, tie on damage & time -> guild_id 10 < 20);
      // Guild 40: 100 total (last hit t0+40); guild_id=0 excluded.
      record(db, id, 101L, "G30A", 30L, 100L, t0.plusSeconds(10));
      record(db, id, 102L, "G30B", 30L, 200L, t0.plusSeconds(20));
      record(db, id, 103L, "G10A", 10L, 300L, t0.plusSeconds(30));
      record(db, id, 104L, "G20A", 20L, 300L, t0.plusSeconds(30));
      record(db, id, 105L, "G40A", 40L, 100L, t0.plusSeconds(40));
      record(db, id, 106L, "Solo", 0L, 500L, t0.plusSeconds(5));

      var p1 = WorldBossService.guildLeaderboardPage(db, id, 1, 2);
      var p2 = WorldBossService.guildLeaderboardPage(db, id, 2, 2);
      var pOob = WorldBossService.guildLeaderboardPage(db, id, 5, 2);
      check(p1.pageIndex() == 1 && p1.pageSize() == 2 && p1.pageCount() == 2 && p1.totalCount() == 4L,
          "guild page 1 metadata");
      check(p1.items().size() == 2 && p1.items().get(0).guildId() == 30L && p1.items().get(0).rank() == 1
          && p1.items().get(0).memberCount() == 2 && p1.items().get(0).totalDamage() == 300L,
          "guild rank 1 must be guild 30 (earliest last_updated_at)");
      check(p1.items().get(1).guildId() == 10L && p1.items().get(1).rank() == 2,
          "guild rank 2 must be guild 10 (lower guild_id tie-breaker)");
      check(p2.items().size() == 2 && p2.items().get(0).guildId() == 20L && p2.items().get(0).rank() == 3
          && p2.items().get(1).guildId() == 40L && p2.items().get(1).rank() == 4,
          "guild page 2 ordering and continuous ranks");
      check(pOob.items().isEmpty() && pOob.totalCount() == 4L && pOob.pageCount() == 2 && pOob.pageIndex() == 5,
          "guild out-of-bounds page must preserve totalCount and pageCount");
      double shareSum = p1.items().stream().mapToDouble(WorldBossService.GuildDamageEntry::sharePercent).sum()
          + p2.items().stream().mapToDouble(WorldBossService.GuildDamageEntry::sharePercent).sum();
      check(Math.abs(shareSum - 100.0) < 1e-8, "guild sharePercent sum must equal 100%, got " + shareSum);

      try (Connection conn = db.open()) {
        check(WorldBossRewards.guildContributorCount(conn, id) == 4L, "guild contributor count = 4");
        check(WorldBossRewards.guildContributionRank(conn, id, 30L) == 1, "guild 30 rank 1");
        check(WorldBossRewards.guildContributionRank(conn, id, 10L) == 2, "guild 10 rank 2");
        check(WorldBossRewards.guildContributionRank(conn, id, 20L) == 3, "guild 20 rank 3");
        check(WorldBossRewards.guildContributionRank(conn, id, 40L) == 4, "guild 40 rank 4");
        check(WorldBossRewards.guildContributionRank(conn, id, 0L) == 0, "guild 0 must return rank 0");
      }
      System.out.println("Case 1 (guild leaderboard aggregation & pagination): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyPersonalLeaderboardPagination() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-personal-page-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-23T12:00:00Z");
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 10_000L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();
      record(db, id, 201L, "P1", 1L, 400L, t0.plusSeconds(10));
      record(db, id, 202L, "P2", 1L, 300L, t0.plusSeconds(11));
      record(db, id, 203L, "P3", 2L, 200L, t0.plusSeconds(12));
      record(db, id, 204L, "P4", 2L, 50L, t0.plusSeconds(13));
      record(db, id, 205L, "P5", 0L, 50L, t0.plusSeconds(14));

      var p1 = WorldBossService.leaderboardPage(db, id, 1, 2);
      var p2 = WorldBossService.leaderboardPage(db, id, 2, 2);
      var p3 = WorldBossService.leaderboardPage(db, id, 3, 2);
      var pOob = WorldBossService.leaderboardPage(db, id, 4, 2);
      check(p1.totalCount() == 5L && p1.pageCount() == 3 && p1.items().size() == 2, "personal page 1");
      check(p2.totalCount() == 5L && p2.pageCount() == 3 && p2.items().size() == 2, "personal page 2");
      check(p3.totalCount() == 5L && p3.pageCount() == 3 && p3.items().size() == 1, "personal page 3");
      check(pOob.totalCount() == 5L && pOob.pageCount() == 3 && pOob.items().isEmpty(), "personal OOB page");
      check(p1.items().get(0).rank() == 1 && p1.items().get(1).rank() == 2
          && p2.items().get(0).rank() == 3 && p2.items().get(1).rank() == 4
          && p3.items().get(0).rank() == 5, "personal ranks continuous 1..5");
      double sum = p1.items().stream().mapToDouble(WorldBossService.DamageEntry::sharePercent).sum()
          + p2.items().stream().mapToDouble(WorldBossService.DamageEntry::sharePercent).sum()
          + p3.items().stream().mapToDouble(WorldBossService.DamageEntry::sharePercent).sum();
      check(Math.abs(sum - 100.0) < 1e-8, "personal sharePercent sum = 100%, got " + sum);
      var clamped = WorldBossService.leaderboardPage(db, id, 0, 500);
      check(clamped.pageIndex() == 1 && clamped.pageSize() == 100 && clamped.items().size() == 5,
          "pageIndex/pageSize clamping");
      System.out.println("Case 2 (personal leaderboard pagination): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyGuildRankRewardAndAtomicRollback() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-guild-reward-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-23T12:00:00Z");
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 1000L, t0, t0.plusSeconds(300), t0);
      record(db, inst.instanceId(), 101L, "GuildHero", 77L, 600L, t0.plusSeconds(10));
      record(db, inst.instanceId(), 102L, "SoloHero", 0L, 400L, t0.plusSeconds(20));

      seedInventorySchema(db, 4);
      seedCharacter(db, 101L, "GuildHero");
      seedCharacter(db, 102L, "SoloHero");
      // Fill 3 of 4 slots for 101 -> only 1 slot free, cannot hold personal + guild reward items.
      fillSlots(db, 101L, 3);

      var fullRes = WorldBossService.claimReward(db, inst.instanceId(), 101L, catalog, t0.plusSeconds(30));
      check(!fullRes.claimed() && "inventory_full".equals(fullRes.reason()),
          "1 free slot must fail with inventory_full");
      check(claimCount(db, inst.instanceId(), 101L) == 0, "rolled back claim must leave 0 receipts");
      check(invCount(db, 101L, "Item_Guild1") == 0 && invCount(db, 101L, "Item_Personal") == 0,
          "rolled back claim must grant 0 items");

      clearSlots(db, 101L);
      var okGuild = WorldBossService.claimReward(db, inst.instanceId(), 101L, catalog, t0.plusSeconds(35));
      check(okGuild.claimed() && hasItem(okGuild.items(), "Item_Guild1")
          && hasItem(okGuild.items(), "Item_Personal"),
          "guild rank 1 member must receive personal + guild reward: " + okGuild.items());
      check(invCount(db, 101L, "Item_Guild1") == 1 && invCount(db, 101L, "Item_Personal") == 1,
          "both personal and guild items persisted in inventory");

      var okSolo = WorldBossService.claimReward(db, inst.instanceId(), 102L, catalog, t0.plusSeconds(35));
      check(okSolo.claimed() && !hasItem(okSolo.items(), "Item_Guild1")
          && hasItem(okSolo.items(), "Item_Personal"),
          "guild_id=0 player must not receive guild reward: " + okSolo.items());
      check(invCount(db, 102L, "Item_Guild1") == 0, "guild_id=0 inventory must not contain guild item");
      System.out.println("Case 3 (guild rank reward & atomic rollback): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifySupersededWindowClaimRejected() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-superseded-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-23T12:00:00Z");
      var instA = WorldBossService.spawnInstance(db, 0, 1, "SA", "NA", 1000L, t0, t0.plusSeconds(300), t0);
      record(db, instA.instanceId(), 101L, "P1", 77L, 500L, t0.plusSeconds(10));
      record(db, instA.instanceId(), 102L, "P2", 77L, 500L, t0.plusSeconds(20));
      seedInventorySchema(db, 32);
      seedCharacter(db, 101L, "P1");
      seedCharacter(db, 102L, "P2");

      // Pre-create future ACTIVE instance B (window starts at t0+1000).
      Instant tBeforeB = t0.plusSeconds(50);
      var instB = WorldBossService.spawnInstance(
          db, 0, 1, "SB", "NB", 1000L, t0.plusSeconds(1000), t0.plusSeconds(1300), tBeforeB);
      check(instB.instanceId() > instA.instanceId(), "future instance B created");

      // While B is pre-created in the future, A is still claimable.
      var claimA1 = WorldBossService.claimReward(db, instA.instanceId(), 101L, catalog, tBeforeB);
      check(claimA1.claimed(), "pre-created future B must not block claiming finished A");

      // Advance clock to B's start -> A is now superseded.
      Instant tAtB = t0.plusSeconds(1000);
      var blocked = WorldBossService.claimReward(db, instA.instanceId(), 102L, catalog, tAtB);
      check(!blocked.claimed() && !blocked.alreadyClaimed() && "window_superseded".equals(blocked.reason()),
          "started window B must supersede historical A: " + blocked);
      check(claimCount(db, instA.instanceId(), 102L) == 0, "superseded claim must not write receipt");
      check(invCount(db, 102L, "Item_Personal") == 0, "superseded claim must not grant items");

      // Also verify settled B (KILLED) supersedes A even if now < B.windowStart.
      try (Connection conn = db.open()) {
        check(WorldBossRewards.isSuperseded(conn, instA, tAtB), "isSuperseded true at B start");
        check(!WorldBossRewards.isSuperseded(conn, instA, tBeforeB), "isSuperseded false before B start");
        try (var st = conn.createStatement()) {
          st.executeUpdate("UPDATE wb_instances SET status='KILLED' WHERE instance_id=" + instB.instanceId());
        }
        check(WorldBossRewards.isSuperseded(conn, instA, tBeforeB), "settled B supersedes A");
      }
      System.out.println("Case 4 (historical superseded window claim rejected): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyBossHpU32BasisPointsNoSaturation() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-hp-scale-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-23T12:00:00Z");
      long maxHp = 1_000_000_000_000_000L; // 1e15
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", maxHp, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();

      check(readBossHpU32(WorldBossQueries.rewardPacket(db, 101L, t0.plusSeconds(5))) == 10_000L,
          "full 1e15 HP must encode to 10000");

      record(db, id, 101L, "P1", 0L, 500_000_000_000_000L, t0.plusSeconds(10));
      check(readBossHpU32(WorldBossQueries.rewardPacket(db, 101L, t0.plusSeconds(15))) == 5_000L,
          "50% of 1e15 HP must encode to 5000");

      record(db, id, 101L, "P1", 0L, 499_999_999_999_999L, t0.plusSeconds(20));
      check(readBossHpU32(WorldBossQueries.rewardPacket(db, 101L, t0.plusSeconds(25))) == 1L,
          "1 remaining HP must encode to 1 (never 0 while alive)");

      record(db, id, 101L, "P1", 0L, 1L, t0.plusSeconds(30));
      check(readBossHpU32(WorldBossQueries.rewardPacket(db, 101L, t0.plusSeconds(35))) == 0L,
          "0 remaining HP (killed) must encode to 0");
      System.out.println("Case 5 (32-bit BossHp basis-point scaling 10000/5000/1/0): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static long readBossHpU32(Packet packet) {
    check(packet.opcode() == 0x9ED3, "expected 0x9ED3 packet");
    int raw = ByteBuffer.wrap(packet.body(), 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    return Integer.toUnsignedLong(raw);
  }

  private static void record(
      Database db, long instanceId, long charId, String name, long guildId, long dmg, Instant now)
      throws SQLException {
    var res = WorldBossService.recordDamage(db, instanceId, charId, name, guildId, 1, dmg, now);
    check(res.applied(), "recordDamage must apply for char " + charId);
  }

  private static WorldBossCatalog guildRewardCatalog() {
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='PersonalR'/>
            <DamageRewards><item><key value='0'/><value value='PersonalR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='Guild1R'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='PersonalR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='PersonalR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='PersonalR'/><value><key value='Item_Personal'/><value value='1'/></value></item>
            <item><key value='Guild1R'/><value><key value='Item_Guild1'/><value value='2'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static void seedInventorySchema(Database db, int slotSize) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize
          + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES"
          + "(501,'Item_Personal','CONSUME_TAB',99,0,'HIGH',0),"
          + "(502,'Item_Guild1','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
    }
  }

  private static void seedCharacter(Database db, long charId, String name) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("INSERT INTO game_character VALUES(?,1,?,60)")) {
      ps.setLong(1, charId);
      ps.setString(2, name);
      ps.executeUpdate();
    }
  }

  private static void fillSlots(Database db, long charId, int count) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      for (int slot = 0; slot < count; slot++) {
        st.execute("INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab) VALUES(" + charId + ","
            + SlotKey.of(slot) + "," + slot + "," + (200 + slot) + ",0,'Filler_" + slot
            + "',9100,'LOW',0,1,0,1)");
      }
    }
  }

  private static void clearSlots(Database db, long charId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("DELETE FROM character_inventory WHERE character_id=?")) {
      ps.setLong(1, charId);
      ps.executeUpdate();
    }
  }

  private static int claimCount(Database db, long instanceId, long charId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int invCount(Database db, long charId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean hasItem(List<WorldBossCatalog.Item> items, String itemId) {
    return items.stream().anyMatch(item -> itemId.equals(item.id()));
  }

  private static Database openDb(Path tmpDir) {
    return new Database(
        tmpDir.resolve("wb.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
