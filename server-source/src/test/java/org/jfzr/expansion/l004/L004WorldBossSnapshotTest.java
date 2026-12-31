/* 【模块职责】端到端验证 L004 世界 Boss 权威历史快照读模型、零退会迁移与非空容器强类型编解码。
 * 【上游入口与下游输出】构造隔离 SQLite 库、模拟世界 Boss 战斗与公会变动，校验 L004Reader/Store/WireCodec。
 * 【线程模型与不变量】单 JVM 临时目录运行并自动清理；验证空库/未结算不建表、已结算冻结不可变、逐字节往返一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L004 任一类后编译并运行本测试，全部断言通过方可交付。
 */

package org.jfzr.expansion.l004;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004WorldBossModels.ContributionResponseView;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.IndividualRankEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.WorldBossResultView;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L004WorldBossSnapshotTest {
  private L004WorldBossSnapshotTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l004-wb-snapshot-");
    try {
      Path dbFile = tmpDir.resolve("l004_wb.db");
      try (Database db = new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        seedGuildTables(db);
        verifyEmptyDbCase(db, dao);
        verifyAlignedRankTieBreakAndZeroMigration(db, dao);
        verifyPreFreezeGuildSwitchZeroMigration(db);
        verifyWireCodecRoundTrip(db, dao);
      }
      System.out.println("PASS L004WorldBossSnapshotTest: all 4 acceptance criteria verified");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyEmptyDbCase(Database db, P12WaveStateDao dao) throws Exception {
    Instant now = Instant.ofEpochSecond(1_700_000_000L);
    WorldBossResultView emptyRes = L004WorldBossSnapshotReader.readWorldBossResult(db, 101L, now);
    check(emptyRes.guildRank() == 0 && emptyRes.guildTotal() == 0L && emptyRes.guildDamage() == 0L,
        "empty DB result must have zero guild stats");
    ContributionResponseView emptyContrib =
        L004WorldBossSnapshotReader.readContribution(db, 0, 50, now);
    check(emptyContrib.playerRanks().isEmpty() && emptyContrib.guildRanks().isEmpty(),
        "empty DB contribution must be empty");

    Map<String, Object> overrides = new LinkedHashMap<>();
    check(L004WorldBossSnapshotReader.handlePacket(
        dao, 101, new Packet(L004WorldBossSnapshotReader.OP_C2S_GET_RESULT_MD5, new byte[0]), overrides),
        "0x1018 must be handled");
    check(L004WorldBossSnapshotReader.handlePacket(
        dao, 101, new Packet(L004WorldBossSnapshotReader.OP_C2S_LIST_CONTRIB_MD5, new byte[0]), overrides),
        "0x385F must be handled");

    try (Connection conn = db.open()) {
      check(!L004WorldBossSnapshotStore.hasSnapshotTable(conn),
          "empty DB query must not lazily create l004_wb_guild_snapshot");
    }
    System.out.println("Case 1 (empty DB zero-table & 0x1018/0x385F dispatch): PASS");
  }

  private static void verifyAlignedRankTieBreakAndZeroMigration(Database db, P12WaveStateDao dao)
      throws Exception {
    Instant start = Instant.ofEpochSecond(1_700_001_000L);
    WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
        db, 0, 5, "WB_STAGE_1", "WB_NPC_1", 10_000L, start, start.plusSeconds(600), start);

    // Guild 10 (level=1) reaches 1500 first at t+10s.
    WorldBossService.recordDamage(db, inst.instanceId(), 101L, "HeroA1", 10L, 1, 1000L, start.plusSeconds(10));
    WorldBossService.recordDamage(db, inst.instanceId(), 102L, "HeroA2", 10L, 2, 500L, start.plusSeconds(12));
    // Guild 20 (level=99) and Guild 30 (level=50) both reach 1500 at t+20s (same timestamp, tie-break by guild_id ASC).
    WorldBossService.recordDamage(db, inst.instanceId(), 201L, "HeroB1", 20L, 3, 1500L, start.plusSeconds(20));
    WorldBossService.recordDamage(db, inst.instanceId(), 301L, "HeroC1", 30L, 4, 1500L, start.plusSeconds(20));
    // Active window check: must align and must NOT create snapshot table yet.
    Instant mid = start.plusSeconds(25);
    ContributionResponseView activeContrib = L004WorldBossSnapshotReader.readContribution(db, 0, 50, mid);
    check(activeContrib.guildRanks().size() == 3, "active window has 3 guilds");
    check(activeContrib.guildRanks().get(0).guildId() == 10L
        && activeContrib.guildRanks().get(1).guildId() == 20L
        && activeContrib.guildRanks().get(2).guildId() == 30L,
        "active tie-break order must be 10 (t+10s) -> 20 (t+20s, id 20) -> 30 (t+20s, id 30)");
    try (Connection conn = db.open()) {
      check(!L004WorldBossSnapshotStore.hasSnapshotTable(conn),
          "active window query must not create l004_wb_guild_snapshot");
    }

    // Guild 40 deals 5500 damage at t+30s and kills the boss.
    var kill = WorldBossService.recordDamage(
        db, inst.instanceId(), 401L, "HeroD1", 40L, 5, 5500L, start.plusSeconds(30));
    check(kill.applied() && kill.killedNow(), "HeroD1 kills boss");

    Instant afterKill = start.plusSeconds(35);
    ContributionResponseView settledContrib =
        L004WorldBossSnapshotReader.readContribution(db, 0, 50, afterKill);
    List<GuildSnapshotEntry> guilds = settledContrib.guildRanks();
    check(guilds.size() == 4, "settled instance must have 4 guilds");
    checkGuildEntry(guilds.get(0), 1, 40L, "Delta", 5, 5500L, 1);
    checkGuildEntry(guilds.get(1), 2, 10L, "Alpha", 1, 1500L, 2);
    checkGuildEntry(guilds.get(2), 3, 20L, "Beta", 99, 1500L, 1);
    checkGuildEntry(guilds.get(3), 4, 30L, "Gamma", 50, 1500L, 1);

    try (Connection conn = db.open()) {
      check(L004WorldBossSnapshotStore.hasSnapshotTable(conn)
          && L004WorldBossSnapshotStore.hasFrozenSnapshot(conn, inst.instanceId()),
          "settled query must lazily create and freeze l004_wb_guild_snapshot");
    }

    // Verify 0x1018 (GetWorldBossResult) aligns 100% with 0x385F for every participant's guild.
    assertResultMatchesContrib(db, 401L, afterKill, guilds.get(0), 4L);
    assertResultMatchesContrib(db, 101L, afterKill, guilds.get(1), 4L);
    assertResultMatchesContrib(db, 201L, afterKill, guilds.get(2), 4L);
    assertResultMatchesContrib(db, 301L, afterKill, guilds.get(3), 4L);
    System.out.println("Case 2 (0x1018/0x385F 100% alignment & tie-breaking by first_achieved_at ASC): PASS");

    // Mutate guild_member & game_guild after settlement:
    // HeroD1 leaves Guild 40 and joins Guild 30; HeroA1 leaves Guild 10; Alpha renamed & Beta leveled up.
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("UPDATE guild_member SET guild_id=30 WHERE character_id=401");
      st.executeUpdate("DELETE FROM guild_member WHERE character_id=101");
      st.executeUpdate("UPDATE game_guild SET guild_id='AlphaRenamed', level=88 WHERE id=10");
      st.executeUpdate("UPDATE game_guild SET level=120 WHERE id=20");
    }

    ContributionResponseView postLeaveContrib =
        L004WorldBossSnapshotReader.readContribution(db, 0, 50, afterKill.plusSeconds(60));
    List<GuildSnapshotEntry> postGuilds = postLeaveContrib.guildRanks();
    check(postGuilds.equals(guilds), "frozen guild snapshot must be 100% immutable after guild leave/switch");

    // HeroD1 switched to Guild 30, but 0x1018 must still show Guild 40's historical Rank 1 / 5500 damage.
    WorldBossResultView heroD1Post =
        L004WorldBossSnapshotReader.readWorldBossResult(db, 401L, afterKill.plusSeconds(60));
    check(heroD1Post.guildRank() == 1 && heroD1Post.guildTotal() == 4L && heroD1Post.guildDamage() == 5500L,
        "post-switch HeroD1 0x1018 must retain historical Guild 40 rank=1 damage=5500");

    // Verify 0x1018 & 0x385F override maps via handlePacket remain aligned.
    Map<String, Object> resOverrides = new LinkedHashMap<>();
    check(L004WorldBossSnapshotReader.handlePacket(
        dao, 401, new Packet(L004WorldBossSnapshotReader.OP_C2S_GET_RESULT_MD5, new byte[0]), resOverrides),
        "0x1018 handlePacket succeeded");
    check(Long.valueOf(1L).equals(resOverrides.get("Rank_14"))
        && Long.valueOf(4L).equals(resOverrides.get("TotalRank_15"))
        && Long.valueOf(5500L).equals(resOverrides.get("Contribute_16")),
        "0x1018 overrides reflect frozen Guild 40 rank=1 damage=5500");
    System.out.println("Case 3 (post-battle guild leave/switch zero migration & immutable snapshot): PASS");
  }

  private static void verifyPreFreezeGuildSwitchZeroMigration(Database db) throws Exception {
    Instant start = Instant.ofEpochSecond(1_700_010_000L);
    WorldBossService.BossInstance inst2 = WorldBossService.spawnInstance(
        db, 1, 6, "WB_STAGE_2", "WB_NPC_2", 3_000L, start, start.plusSeconds(300), start);
    WorldBossService.recordDamage(db, inst2.instanceId(), 101L, "HeroA1", 10L, 1, 2000L, start.plusSeconds(5));
    WorldBossService.recordDamage(db, inst2.instanceId(), 301L, "HeroC1", 30L, 4, 1000L, start.plusSeconds(10));

    // Before ANY snapshot read on inst2, move HeroA1 to Guild 30 in guild_member.
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("INSERT OR REPLACE INTO guild_member VALUES(101, 30, 'MEMBER', '', '', 0, 0, 1700010015)");
    }

    Instant readAt = start.plusSeconds(20);
    ContributionResponseView contrib = L004WorldBossSnapshotReader.readContribution(db, 0, 50, readAt);
    check(contrib.guildRanks().size() == 2, "inst2 has 2 guilds");
    check(contrib.guildRanks().get(0).guildId() == 10L && contrib.guildRanks().get(0).totalDamage() == 2000L,
        "inst2 Guild 10 retains 2000 damage despite pre-freeze guild_member switch");
    check(contrib.guildRanks().get(1).guildId() == 30L && contrib.guildRanks().get(1).totalDamage() == 1000L,
        "inst2 Guild 30 retains 1000 damage with zero migration");
  }

  private static void verifyWireCodecRoundTrip(Database db, P12WaveStateDao dao) {
    Instant now = Instant.ofEpochSecond(1_700_010_030L);

    // 1. Multi-element non-empty contribution container (both PlayerRank & GuildRank).
    List<IndividualRankEntry> players = List.of(
        new IndividualRankEntry(1, 401L, "英雄一号", 5, 5500L, 40L),
        new IndividualRankEntry(2, 201L, "HeroB1", 3, 1500L, 20L),
        new IndividualRankEntry(3, 301L, "HeroC1", 4, 1500L, 30L),
        new IndividualRankEntry(4, 101L, "HeroA1", 1, 1000L, 10L));
    List<GuildSnapshotEntry> guilds = List.of(
        new GuildSnapshotEntry(1, 40L, "星辰骑士团", 5, 5500L, 1, 100L),
        new GuildSnapshotEntry(2, 10L, "Alpha", 1, 1500L, 2, 110L),
        new GuildSnapshotEntry(3, 20L, "Beta", 99, 1500L, 1, 120L));
    ContributionResponseView sample = new ContributionResponseView(0, players, guilds);

    Packet directEncoded = L004WireCodec.encodeContributionReply(sample);
    check(directEncoded.opcode() == L004WireCodec.S2C_LIST_WORLD_BOSS_CONTRIB,
        "contribution S2C opcode must be 0xCF54");

    // Verify byte-for-byte parity with P12BinaryWireCodec.encodeReply.
    Map<String, Object> contribOverrides = new LinkedHashMap<>();
    contribOverrides.put("Type", 0);
    contribOverrides.put("PlayerRank", L004WireCodec.toIndividualContainerPayload(players));
    contribOverrides.put("GuildRank", L004WireCodec.toGuildContainerPayload(guilds));
    var contribRoute = P12BinaryWireCodec.route(L004WorldBossSnapshotReader.OP_C2S_LIST_CONTRIB_WIRE);
    Packet p12Encoded = P12BinaryWireCodec.encodeReply(contribRoute, contribOverrides);
    check(Arrays.equals(directEncoded.body(), p12Encoded.body()),
        "L004WireCodec contribution bytes must match P12BinaryWireCodec.encodeReply byte-for-byte");

    // Decode non-empty multi-element container via L004WireCodec (no untyped container exception).
    ContributionResponseView decoded = L004WireCodec.decodeContributionReply(p12Encoded.body());
    check(decoded.type() == 0, "decoded type=0");
    check(decoded.playerRanks().equals(players), "decoded PlayerRank list matches element-for-element");
    check(decoded.guildRanks().size() == guilds.size(), "decoded GuildRank size matches");
    for (int i = 0; i < guilds.size(); i++) {
      GuildSnapshotEntry exp = guilds.get(i);
      GuildSnapshotEntry act = decoded.guildRanks().get(i);
      check(act.rank() == exp.rank()
          && act.guildId() == exp.guildId()
          && act.guildName().equals(exp.guildName())
          && act.guildLevel() == exp.guildLevel()
          && act.totalDamage() == exp.totalDamage()
          && act.memberCount() == exp.memberCount(),
          "decoded GuildRank[" + i + "] matches wire fields");
    }
    Packet reEncoded = L004WireCodec.encodeContributionReply(decoded);
    check(Arrays.equals(directEncoded.body(), reEncoded.body()),
        "re-encoded contribution bytes must match original byte-for-byte");

    // 2. Verify live DB overrides for 0x8C25 (type=2 guilds only) and 0xB010 (result) round-trip.
    Map<String, Object> type2Overrides = new LinkedHashMap<>();
    byte[] type2Body = new PacketWriter().u32(2).toByteArray();
    L004WorldBossSnapshotReader.fillContributionOverrides(db, type2Body, type2Overrides, now);
    Packet type2Pkt = P12BinaryWireCodec.encodeReply(contribRoute, type2Overrides);
    ContributionResponseView type2Decoded = L004WireCodec.decodeContributionReply(type2Pkt.body());
    check(type2Decoded.type() == 2 && type2Decoded.playerRanks().isEmpty() && type2Decoded.guildRanks().size() == 2,
        "type=2 contribution round-trip decodes 0 players and 2 guilds");

    Map<String, Object> resultOverrides = new LinkedHashMap<>();
    L004WorldBossSnapshotReader.fillWorldBossResultOverrides(db, 101, resultOverrides, now);
    var resultRoute = P12BinaryWireCodec.route(L004WorldBossSnapshotReader.OP_C2S_GET_RESULT_WIRE);
    Packet p12Result = P12BinaryWireCodec.encodeReply(resultRoute, resultOverrides);
    WorldBossResultView decodedResult = L004WireCodec.decodeResultReply(p12Result.body());
    Packet directResult = L004WireCodec.encodeResultReply(decodedResult);
    check(Arrays.equals(p12Result.body(), directResult.body()),
        "L004WireCodec result bytes must match P12BinaryWireCodec.encodeReply byte-for-byte");
    check(decodedResult.guildRank() == 1 && decodedResult.guildTotal() == 2L && decodedResult.guildDamage() == 2000L,
        "decoded 0xB010 result matches inst2 Guild 10 rank=1 total=2 damage=2000");

    // Also verify handlePacket with 0x8C25 wire opcode.
    Map<String, Object> wireContribOverrides = new LinkedHashMap<>();
    check(L004WorldBossSnapshotReader.handlePacket(
        dao, 101, new Packet(L004WorldBossSnapshotReader.OP_C2S_LIST_CONTRIB_WIRE, new byte[0]), wireContribOverrides),
        "0x8C25 handlePacket succeeded");
    System.out.println("Case 4 (non-empty multi-element container byte-for-byte wire round-trip): PASS");
  }

  private static void assertResultMatchesContrib(
      Database db, long charId, Instant now, GuildSnapshotEntry expectedGuild, long totalGuilds) {
    WorldBossResultView res = L004WorldBossSnapshotReader.readWorldBossResult(db, charId, now);
    check(res.guildRank() == expectedGuild.rank()
        && res.guildTotal() == totalGuilds
        && res.guildDamage() == expectedGuild.totalDamage(),
        "0x1018 result for char=" + charId + " must match 0x385F guild rank="
            + expectedGuild.rank() + " dmg=" + expectedGuild.totalDamage());
  }

  private static void checkGuildEntry(
      GuildSnapshotEntry actual, int rank, long guildId, String name, int level, long dmg, int members) {
    check(actual.rank() == rank
        && actual.guildId() == guildId
        && name.equals(actual.guildName())
        && actual.guildLevel() == level
        && actual.totalDamage() == dmg
        && actual.memberCount() == members,
        "unexpected guild entry: " + actual);
  }

  private static void seedGuildTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE,"
          + " level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 30)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL,"
          + " grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '',"
          + " title TEXT NOT NULL DEFAULT '', contribution INTEGER NOT NULL DEFAULT 0,"
          + " coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL)");
      st.execute("INSERT INTO game_guild VALUES(10, 'Alpha', 1, 30)");
      st.execute("INSERT INTO game_guild VALUES(20, 'Beta', 99, 30)");
      st.execute("INSERT INTO game_guild VALUES(30, 'Gamma', 50, 30)");
      st.execute("INSERT INTO game_guild VALUES(40, 'Delta', 5, 30)");
      st.execute("INSERT INTO guild_member VALUES(101, 10, 'MASTER', '', '', 0, 0, 1700000000)");
      st.execute("INSERT INTO guild_member VALUES(102, 10, 'MEMBER', '', '', 0, 0, 1700000000)");
      st.execute("INSERT INTO guild_member VALUES(201, 20, 'MASTER', '', '', 0, 0, 1700000000)");
      st.execute("INSERT INTO guild_member VALUES(301, 30, 'MASTER', '', '', 0, 0, 1700000000)");
      st.execute("INSERT INTO guild_member VALUES(401, 40, 'MASTER', '', '', 0, 0, 1700000000)");
    }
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
