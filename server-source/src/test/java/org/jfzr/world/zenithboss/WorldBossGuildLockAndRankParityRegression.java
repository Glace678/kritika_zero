/* 【模块职责】验证世界领主首次参战公会锁定及 0x0806/0x8C25/0xB010/0x7C2B 全链路公会榜口径一致。
 * 【上游入口与下游输出】独立命令行回归入口，调用 WorldBossService、WorldBossQueries、WorldBossRankAssembly 与 RankingPersistenceService。
 * 【线程模型与不变量】单线程隔离临时 SQLite 库并自动清理；换会不改写历史 guild_id，同分统一按 MAX(updated_at) ASC, guild_id ASC。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改世界领主记伤或公会榜查询后运行本回归与 WorldBossGuildAndClaimRegression。
 */

package org.jfzr.world.zenithboss;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RankingPersistenceService;

public final class WorldBossGuildLockAndRankParityRegression {
  private static final int RANKS_FIELD_TAG = 59689;
  private static final int PLAYER_RANK_FIELD_TAG = 36591;
  private static final int GUILD_RANK_FIELD_TAG = 41314;

  private record GuildRow(long rank, long guildId, long damage, long members) {}

  private WorldBossGuildLockAndRankParityRegression() {}

  public static void main(String[] args) throws Exception {
    verifyInWindowGuildSwitchLockedToFirstHit();
    verifyGuildlessFirstHitLockedToZero();
    verifyPostSettlementGuildMemberMutationDoesNotAlterSnapshot();
    verifyTiedGuildDamageAllRoutesParity();
    System.out.println("PASS WorldBossGuildLockAndRankParityRegression: all 4 scenarios verified");
  }

  private static void verifyInWindowGuildSwitchLockedToFirstHit() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-guild-lock-switch-");
    try (Database db = openDb(tmpDir)) {
      seedInventory(db, 101L, 201L, 301L);
      Instant t0 = Instant.parse("2026-12-24T10:00:00Z");
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "S", "N", 10_000L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();
      hit(db, id, 101L, "Switcher", 100L, 9_000L, t0.plusSeconds(10));
      hit(db, id, 201L, "Guild200Member", 200L, 500L, t0.plusSeconds(12));
      hit(db, id, 101L, "Switcher", 200L, 1L, t0.plusSeconds(15));
      hit(db, id, 301L, "Finisher", 0L, 499L, t0.plusSeconds(20));

      try (Connection conn = db.open()) {
        check(WorldBossService.playerGuildId(conn, id, 101L) == 100L,
            "char 101 guild_id must remain locked to 100");
        var board = WorldBossService.guildLeaderboard(conn, id, 10);
        check(board.size() == 2
            && board.get(0).guildId() == 100L && board.get(0).totalDamage() == 9_001L
            && board.get(1).guildId() == 200L && board.get(1).totalDamage() == 500L,
            "guild 100 must keep 9001 damage and rank #1, got " + board);
      }

      var c101 = WorldBossService.claimReward(db, id, 101L, catalog, t0.plusSeconds(30));
      var c201 = WorldBossService.claimReward(db, id, 201L, catalog, t0.plusSeconds(31));
      check(c101.claimed() && hasItem(c101.items(), "Item_Guild1") && !hasItem(c101.items(), "Item_Guild2"),
          "guild 100 member must receive rank 1 guild reward: " + c101.items());
      check(c201.claimed() && hasItem(c201.items(), "Item_Guild2") && !hasItem(c201.items(), "Item_Guild1"),
          "guild 200 member must receive rank 2 guild reward, not rank 1: " + c201.items());
      System.out.println("Scenario A (in-window guild switch locked to first hit): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyGuildlessFirstHitLockedToZero() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-guild-lock-zero-");
    try (Database db = openDb(tmpDir)) {
      seedInventory(db, 101L, 201L);
      Instant t0 = Instant.parse("2026-12-24T11:00:00Z");
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "S", "N", 2_000L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();
      hit(db, id, 101L, "SoloFirst", 0L, 900L, t0.plusSeconds(10));
      hit(db, id, 101L, "SoloFirst", 200L, 1L, t0.plusSeconds(15));
      hit(db, id, 201L, "Guild200", 200L, 1_099L, t0.plusSeconds(20));

      try (Connection conn = db.open()) {
        check(WorldBossService.playerGuildId(conn, id, 101L) == 0L,
            "guildless first hit must stay locked to guild_id=0");
        var board = WorldBossService.guildLeaderboard(conn, id, 10);
        check(board.size() == 1 && board.get(0).guildId() == 200L
            && board.get(0).totalDamage() == 1_099L && board.get(0).memberCount() == 1,
            "guild 200 must not absorb solo player's 901 damage, got " + board);
      }

      var c101 = WorldBossService.claimReward(db, id, 101L, catalog, t0.plusSeconds(30));
      check(c101.claimed() && !hasItem(c101.items(), "Item_Guild1") && !hasItem(c101.items(), "Item_Guild2"),
          "guildless-locked char must receive no guild reward: " + c101.items());
      System.out.println("Scenario B (guildless first hit stays 0 after joining guild): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyPostSettlementGuildMemberMutationDoesNotAlterSnapshot() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-post-settle-guild-");
    try (Database db = openDb(tmpDir)) {
      seedInventory(db, 101L, 201L);
      seedGuildTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant now = Instant.now();
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "S", "N", 10_000L, now.minusSeconds(120), now.plusSeconds(600), now);
      long id = inst.instanceId();
      hit(db, id, 101L, "Hero101", 100L, 9_000L, now.minusSeconds(30));
      hit(db, id, 201L, "Hero201", 200L, 1_000L, now.minusSeconds(20));

      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("UPDATE guild_member SET guild_id=200 WHERE character_id=101");
      }

      assertRankingAndRouteGuildOrder(dao, 101, 100L, 9_000L, 200L, 1_000L, now);
      var c101 = WorldBossService.claimReward(db, id, 101L, catalog, now);
      var c201 = WorldBossService.claimReward(db, id, 201L, catalog, now);
      check(c101.claimed() && hasItem(c101.items(), "Item_Guild1"),
          "post-settlement 0x7C2B keeps guild 100 rank 1 reward for char 101");
      check(c201.claimed() && hasItem(c201.items(), "Item_Guild2"),
          "post-settlement 0x7C2B keeps guild 200 rank 2 reward for char 201");
      System.out.println("Scenario C (post-settlement guild_member mutation preserves snapshot): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyTiedGuildDamageAllRoutesParity() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-tie-parity-");
    try (Database db = openDb(tmpDir)) {
      seedInventory(db, 101L, 201L, 202L, 301L);
      seedGuildTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant now = Instant.now();
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "S", "N", 2_000L, now.minusSeconds(120), now.plusSeconds(600), now);
      long id = inst.instanceId();
      // Guild 200 (level 99): 300 at -50s + 300 at -10s => total 600, MIN=-50s, MAX=-10s
      hit(db, id, 201L, "G200_A", 200L, 300L, now.minusSeconds(50));
      hit(db, id, 202L, "G200_B", 200L, 300L, now.minusSeconds(10));
      // Guild 100 (level 1): 600 at -30s => total 600, MIN=-30s, MAX=-30s (beats Guild 200!)
      hit(db, id, 101L, "G100_A", 100L, 600L, now.minusSeconds(30));
      hit(db, id, 301L, "Finisher", 0L, 800L, now.minusSeconds(5));

      try (Connection conn = db.open()) {
        var list = WorldBossService.guildLeaderboard(conn, id, 10);
        var page = WorldBossService.guildLeaderboardPage(conn, id, 1, 10);
        check(list.get(0).guildId() == 100L && list.get(1).guildId() == 200L,
            "WorldBossService.guildLeaderboard tie-break must rank 100 before 200");
        check(page.items().get(0).guildId() == 100L && page.items().get(1).guildId() == 200L,
            "WorldBossService.guildLeaderboardPage tie-break must rank 100 before 200");
        check(WorldBossRewards.guildContributionRank(conn, id, 100L) == 1
            && WorldBossRewards.guildContributionRank(conn, id, 200L) == 2,
            "WorldBossRewards.guildContributionRank tie-break must rank 100 before 200");
      }

      assertRankingAndRouteGuildOrder(dao, 101, 100L, 600L, 200L, 600L, now);
      var c101 = WorldBossService.claimReward(db, id, 101L, catalog, now);
      var c201 = WorldBossService.claimReward(db, id, 201L, catalog, now);
      check(c101.claimed() && hasItem(c101.items(), "Item_Guild1"),
          "tied guild 100 must win rank 1 reward");
      check(c201.claimed() && hasItem(c201.items(), "Item_Guild2"),
          "tied guild 200 must receive rank 2 reward");
      System.out.println("Scenario D (tied guild damage all-routes parity): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void assertRankingAndRouteGuildOrder(
      P12WaveStateDao dao, int char101, long firstGuild, long firstDmg,
      long secondGuild, long secondDmg, Instant now) {
    List<GuildRow> rps0806 = decodeGuildPage(encodeViaRankingService(
        dao, char101, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]));
    assertTwoGuilds("RankingPersistenceService 0x0806", rps0806, firstGuild, firstDmg, secondGuild, secondDmg);

    List<GuildRow> rps8C25 = decodeContribGuilds(encodeViaRankingService(
        dao, char101, RankingPersistenceService.OP_WB_CONTRIB, new PacketWriter().u32(2).toByteArray()));
    assertTwoGuilds("RankingPersistenceService 0x8C25", rps8C25, firstGuild, firstDmg, secondGuild, secondDmg);

    List<GuildRow> route0806 = decodeGuildPage(encodeViaWorldBossQueries(
        dao, char101, WorldBossQueries.OP_WB_GUILD_RANK, new byte[0], now));
    assertTwoGuilds("WorldBossRankRoutes 0x0806", route0806, firstGuild, firstDmg, secondGuild, secondDmg);

    List<GuildRow> route8C25 = decodeContribGuilds(encodeViaWorldBossQueries(
        dao, char101, WorldBossQueries.OP_WB_CONTRIB, new PacketWriter().u32(2).toByteArray(), now));
    assertTwoGuilds("WorldBossRankRoutes 0x8C25", route8C25, firstGuild, firstDmg, secondGuild, secondDmg);

    var routeB010 = decodeResult(encodeViaWorldBossQueries(
        dao, char101, WorldBossQueries.OP_WB_RESULT, new byte[0], now));
    check(Long.valueOf(1L).equals(routeB010.get("Rank_14"))
        && Long.valueOf(firstDmg).equals(routeB010.get("Contribute_16")),
        "WorldBossRankRoutes 0xB010 must report Rank_14=1 Contribute_16=" + firstDmg);

    Map<String, Object> asmOv = new LinkedHashMap<>();
    WorldBossRankAssembly.fillWorldBossResult(dao.database(), char101, asmOv, now);
    check(Long.valueOf(1L).equals(asmOv.get("Rank_14"))
        && Long.valueOf(firstDmg).equals(asmOv.get("Contribute_16")),
        "WorldBossRankAssembly 0xB010 must report Rank_14=1 Contribute_16=" + firstDmg);
  }

  private static void assertTwoGuilds(
      String label, List<GuildRow> rows, long g1, long d1, long g2, long d2) {
    check(rows.size() == 2
        && rows.get(0).rank() == 1L && rows.get(0).guildId() == g1 && rows.get(0).damage() == d1
        && rows.get(1).rank() == 2L && rows.get(1).guildId() == g2 && rows.get(1).damage() == d2,
        label + " mismatch: " + rows);
  }

  private static byte[] encodeViaRankingService(
      P12WaveStateDao dao, int characterId, int opcode, byte[] reqBody) {
    Map<String, Object> ov = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, characterId, null, new Packet(opcode, reqBody), ov);
    var schema = P12BinaryWireCodec.route(opcode);
    return P12BinaryWireCodec.encodeReply(schema, ov).body();
  }

  private static byte[] encodeViaWorldBossQueries(
      P12WaveStateDao dao, int characterId, int opcode, byte[] reqBody, Instant now) {
    Map<String, Object> ov = new LinkedHashMap<>();
    WorldBossQueries.handleRankSystemPacket(dao, characterId, null, new Packet(opcode, reqBody), ov, null, now);
    var schema = P12BinaryWireCodec.route(opcode);
    return P12BinaryWireCodec.encodeReply(schema, ov).body();
  }

  private static Map<String, Object> decodeResult(byte[] wire) {
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(WorldBossQueries.OP_WB_RESULT), wire);
  }

  private static List<GuildRow> decodeGuildPage(byte[] wire) {
    PacketReader r = new PacketReader(wire);
    r.u32();
    r.u32();
    r.u32();
    r.u32();
    return readGuildArray(r, RANKS_FIELD_TAG);
  }

  private static List<GuildRow> decodeContribGuilds(byte[] wire) {
    PacketReader r = new PacketReader(wire);
    r.u32();
    skipIndivArray(r);
    return readGuildArray(r, GUILD_RANK_FIELD_TAG);
  }

  private static void skipIndivArray(PacketReader r) {
    check(r.u16() == PLAYER_RANK_FIELD_TAG && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "indiv header");
    int count = (int) r.u32();
    for (int i = 0; i < count; i++) {
      r.u16();
      r.u16();
      r.u32();
      r.u64();
      r.bytes(r.u16() * 2);
      r.u32();
      r.u64();
      r.u64();
    }
  }

  private static List<GuildRow> readGuildArray(PacketReader r, int expectedTag) {
    check(r.u16() == expectedTag && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "guild header");
    int count = (int) r.u32();
    List<GuildRow> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      r.u16();
      r.u16();
      long rank = r.u32();
      long guildId = r.u64();
      r.bytes(r.u16() * 2);
      r.u32();
      long dmg = r.u64();
      long members = r.u32();
      out.add(new GuildRow(rank, guildId, dmg, members));
    }
    return out;
  }

  private static void hit(
      Database db, long instanceId, long charId, String name, long guildId, long dmg, Instant now)
      throws SQLException {
    var res = WorldBossService.recordDamage(db, instanceId, charId, name, guildId, 1, dmg, now);
    check(res.applied() && res.appliedDamage() == dmg, "damage applied for " + name);
  }

  private static boolean hasItem(List<WorldBossCatalog.Item> items, String itemId) {
    return items.stream().anyMatch(item -> itemId.equals(item.id()));
  }

  private static Database openDb(Path tmpDir) {
    return new Database(tmpDir.resolve("wb.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void seedGuildTables(Database db) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("INSERT INTO game_guild VALUES(100, 'Guild100', 1),(200, 'Guild200', 99)");
      st.execute("CREATE TABLE guild_member(guild_id INTEGER NOT NULL, character_id INTEGER PRIMARY KEY)");
      st.execute("INSERT INTO guild_member VALUES(100, 101),(200, 201),(200, 202)");
    }
  }

  private static void seedInventory(Database db, long... charIds) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      for (long cid : charIds) {
        st.execute("INSERT INTO game_character VALUES(" + cid + ", " + cid + ", 'C" + cid + "', 60)");
      }
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 16, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES"
          + "(501,'Item_Finish','CONSUME_TAB',99,0,'HIGH',0),"
          + "(502,'Item_Dmg','CONSUME_TAB',99,0,'HIGH',0),"
          + "(503,'Item_Guild1','CONSUME_TAB',99,0,'HIGH',0),"
          + "(504,'Item_Guild2','CONSUME_TAB',99,0,'HIGH',0),"
          + "(505,'Item_Rank','CONSUME_TAB',99,0,'HIGH',0),"
          + "(506,'Item_Pct','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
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
          <HpPerLevel><item><key value='1'/><value value='10000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='DmgR'/></item></DamageRewards>
            <GuildRankRewards>
              <item><key value='1'/><value value='GuildR1'/></item>
              <item><key value='2'/><value value='GuildR2'/></item>
            </GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='RankR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='PctR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='DmgR'/><value><key value='Item_Dmg'/><value value='1'/></value></item>
            <item><key value='GuildR1'/><value><key value='Item_Guild1'/><value value='2'/></value></item>
            <item><key value='GuildR2'/><value><key value='Item_Guild2'/><value value='1'/></value></item>
            <item><key value='RankR'/><value><key value='Item_Rank'/><value value='1'/></value></item>
            <item><key value='PctR'/><value><key value='Item_Pct'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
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
