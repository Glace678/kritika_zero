// 【模块职责】验证世界领主公会排名在 0x0806/0x8C25/0xB010/0x7C2B 四条路由下的同分破平与战后转会一致性。
// 【上游入口与下游输出】经 P12WaveRouter.dispatch() 驱动真实编解码，使用独立临时 SQLite 库与临时 WorldBossInfo_CN.xml。
// 【线程模型与不变量】单 JVM 串行断言按 wb_damage_log.guild_id 聚合与 MAX(updated_at) ASC, guild_id ASC 破平一致，且个人榜规则不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 RankingPersistenceService 世界领主查询或领奖路由后运行本回归。

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossService;

public final class WorldBossGuildRankConsistencyRegression {
  private static int assertions;

  private WorldBossGuildRankConsistencyRegression() {}

  private record DecodedWbIndiv(
      long rank, long charId, String name, long classType, long damage, long guildId) {}

  private record DecodedWbGuild(
      long rank, long guildId, String name, long level, long damage, long members) {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-guild-rank-consistency-");
    Path resDir = tmpDir.resolve("res");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      writeCatalogXml(resDir);
      System.setProperty("jfzr.resourceRoot", resDir.toString());
      verifyTiedGuildRankConsistency(tmpDir);
      verifyPostBattleGuildTransferConsistency(tmpDir);
      verifyIndividualTieBreakUnchanged(tmpDir);
    } finally {
      restoreProperty("jfzr.resourceRoot", prevRoot);
      deleteTree(tmpDir);
    }
    System.out.println("PASS: WorldBossGuildRankConsistencyRegression assertions=" + assertions);
  }

  private static void verifyTiedGuildRankConsistency(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("tie-consistency.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedRewardAndGuildSchema(db);
        long now = Instant.now().getEpochSecond();
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
              + "max_hp,current_hp,status,window_start,window_end,finish_character_id,"
              + "finish_player_name,finish_guild_id,finish_class_type,killed_at) VALUES("
              + "1,0,1,'WB_S1','NPC_1',150000,0,'KILLED'," + (now - 120) + "," + (now + 3600)
              + ",2003,'MidHero',200,1," + now + ")");
          st.execute("INSERT INTO game_guild VALUES"
              + "(100,'EarlyStartLateFinish',5,'LeadA'),"
              + "(200,'MidStartEarlyFinish',8,'LeadB'),"
              + "(300,'SameMaxHigherId',9,'LeadC')");
          st.execute("INSERT INTO guild_member VALUES(2001,100),(2002,100),(2003,200),(2004,300)");
          // Guild 100: total=50000, MIN=1000, MAX=3000 -> Rank 3
          // Guild 200: total=50000, MIN=2000, MAX=2000, id=200 -> Rank 1
          // Guild 300: total=50000, MIN=2000, MAX=2000, id=300 -> Rank 2
          st.execute("INSERT INTO wb_damage_log VALUES"
              + "(1,2001,'EarlyA',100,1,30000,2,1000),"
              + "(1,2002,'LateA',100,2,20000,2,3000),"
              + "(1,2003,'MidHero',200,3,50000,3,2000),"
              + "(1,2004,'TieHero',300,4,50000,3,2000)");
        }
        Session s2001 = makeSession(2001, "EarlyA");
        Session s2003 = makeSession(2003, "MidHero");
        Session s2004 = makeSession(2004, "TieHero");

        List<DecodedWbGuild> rankBoard = queryGuildRankBoard(db, s2003);
        assertTiedOrder("0x0806", rankBoard);

        List<DecodedWbGuild> contribBoth = queryContribGuilds(db, s2003, 0);
        assertTiedOrder("0x8C25(type=0)", contribBoth);
        List<DecodedWbGuild> contribGuildOnly = queryContribGuilds(db, s2003, 2);
        assertTiedOrder("0x8C25(type=2)", contribGuildOnly);

        Map<String, Object> res2003 = dispatchAndDecode(db, s2003, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        Map<String, Object> res2004 = dispatchAndDecode(db, s2004, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        Map<String, Object> res2001 = dispatchAndDecode(db, s2001, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        check(asLong(res2003, "Rank_14") == 1L && asLong(res2003, "Contribute_16") == 50000L,
            "0xB010 guild 200 rank=1");
        check(asLong(res2004, "Rank_14") == 2L && asLong(res2004, "Contribute_16") == 50000L,
            "0xB010 guild 300 rank=2");
        check(asLong(res2001, "Rank_14") == 3L && asLong(res2001, "Contribute_16") == 50000L,
            "0xB010 guild 100 rank=3");

        assertClaimGuildRewardItem(db, s2003, 1L, "WB_GUILD_RANK1_BOX");
        assertClaimGuildRewardItem(db, s2004, 1L, "WB_GUILD_RANK2_BOX");
        assertClaimGuildRewardItem(db, s2001, 1L, "WB_GUILD_RANK3_BOX");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void assertTiedOrder(String route, List<DecodedWbGuild> guilds) {
    check(guilds.size() == 3, route + " has 3 guilds");
    check(guilds.get(0).rank() == 1L && guilds.get(0).guildId() == 200L && guilds.get(0).damage() == 50000L,
        route + " rank1=guild200 (MAX=2000,id=200)");
    check(guilds.get(1).rank() == 2L && guilds.get(1).guildId() == 300L && guilds.get(1).damage() == 50000L,
        route + " rank2=guild300 (MAX=2000,id=300)");
    check(guilds.get(2).rank() == 3L && guilds.get(2).guildId() == 100L && guilds.get(2).damage() == 50000L,
        route + " rank3=guild100 (MAX=3000,id=100)");
  }

  private static void verifyPostBattleGuildTransferConsistency(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("transfer-consistency.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedRewardAndGuildSchema(db);
        long now = Instant.now().getEpochSecond();
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
              + "max_hp,current_hp,status,window_start,window_end,finish_character_id,"
              + "finish_player_name,finish_guild_id,finish_class_type,killed_at) VALUES("
              + "2,0,1,'WB_S1','NPC_1',100000,0,'KILLED'," + (now - 120) + "," + (now + 3600)
              + ",3001,'Mover',400,1," + now + ")");
          st.execute("INSERT INTO game_guild VALUES"
              + "(400,'OriginGuild',6,'LeadO'),"
              + "(500,'TargetGuild',9,'LeadT')");
          // Member 3001 fought under guild 400 (60000), member 3002 under guild 500 (40000)
          st.execute("INSERT INTO wb_damage_log VALUES"
              + "(2,3001,'Mover',400,1,60000,4,1000),"
              + "(2,3002,'Stayer',500,2,40000,3,1001)");
          // After battle, 3001 transfers in guild_member from 400 -> 500
          st.execute("INSERT INTO guild_member VALUES(3001,500),(3002,500)");
        }
        Session mover = makeSession(3001, "Mover");
        Session stayer = makeSession(3002, "Stayer");

        List<DecodedWbGuild> rankBoard = queryGuildRankBoard(db, mover);
        assertTransferOrder("0x0806", rankBoard);
        List<DecodedWbGuild> contribGuilds = queryContribGuilds(db, mover, 0);
        assertTransferOrder("0x8C25", contribGuilds);

        Map<String, Object> moverRes = dispatchAndDecode(db, mover, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        Map<String, Object> stayerRes = dispatchAndDecode(db, stayer, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
        check(asLong(moverRes, "Rank_14") == 1L && asLong(moverRes, "TotalRank_15") == 2L
            && asLong(moverRes, "Contribute_16") == 60000L,
            "0xB010 transferred member keeps OriginGuild rank=1");
        check(asLong(stayerRes, "Rank_14") == 2L && asLong(stayerRes, "TotalRank_15") == 2L
            && asLong(stayerRes, "Contribute_16") == 40000L,
            "0xB010 TargetGuild stays rank=2 without absorbing transferred damage");

        assertClaimGuildRewardItem(db, mover, 2L, "WB_GUILD_RANK1_BOX");
        assertClaimGuildRewardItem(db, stayer, 2L, "WB_GUILD_RANK2_BOX");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void assertTransferOrder(String route, List<DecodedWbGuild> guilds) {
    check(guilds.size() == 2, route + " keeps 2 guilds after transfer");
    check(guilds.get(0).rank() == 1L && guilds.get(0).guildId() == 400L
        && "OriginGuild".equals(guilds.get(0).name()) && guilds.get(0).damage() == 60000L
        && guilds.get(0).members() == 1L,
        route + " rank1=OriginGuild(60000,1)");
    check(guilds.get(1).rank() == 2L && guilds.get(1).guildId() == 500L
        && "TargetGuild".equals(guilds.get(1).name()) && guilds.get(1).damage() == 40000L
        && guilds.get(1).members() == 1L,
        route + " rank2=TargetGuild(40000,1)");
  }

  private static void verifyIndividualTieBreakUnchanged(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("indiv-tiebreak.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedRewardAndGuildSchema(db);
        long now = Instant.now().getEpochSecond();
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
              + "max_hp,current_hp,status,window_start,window_end,finish_character_id,"
              + "finish_player_name,finish_guild_id,finish_class_type,killed_at) VALUES("
              + "3,0,1,'WB_S1','NPC_1',90000,0,'KILLED'," + (now - 60) + "," + (now + 3600)
              + ",4001,'IndivA',0,1," + now + ")");
          st.execute("INSERT INTO wb_damage_log VALUES"
              + "(3,4002,'IndivLate',0,1,30000,1,2000),"
              + "(3,4003,'IndivSameTsHighId',0,1,30000,1,1000),"
              + "(3,4001,'IndivSameTsLowId',0,1,30000,1,1000)");
        }
        Session actor = makeSession(4002, "IndivLate");
        PacketReader board = new PacketReader(dispatchRaw(
            db, actor, RankingPersistenceService.OP_WB_INDIV_RANK, new PacketWriter().u32(1).u32(10).toByteArray()));
        check(board.u32() == 0L && board.u32() == 1L && board.u32() == 1L && board.u32() == 3L,
            "0x0547 indiv tie-break pagination");
        List<DecodedWbIndiv> rows = readWbIndivArray(board);
        check(rows.size() == 3 && rows.get(0).charId() == 4001L && rows.get(1).charId() == 4003L
            && rows.get(2).charId() == 4002L,
            "0x0547 preserves updated_at ASC, character_id ASC");

        PacketReader my = new PacketReader(dispatchRaw(
            db, actor, RankingPersistenceService.OP_WB_INDIV_MY, new PacketWriter().u32(1).u32(2).toByteArray()));
        check(my.u32() == 0L && my.u32() == 2L && my.u32() == 2L && my.u32() == 3L,
            "0x1032 places char 4002 on page 2 (rank 3)");
        List<DecodedWbIndiv> myRows = readWbIndivArray(my);
        check(myRows.size() == 1 && myRows.get(0).rank() == 3L && myRows.get(0).charId() == 4002L,
            "0x1032 rank 3 matches 0x0547");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void assertClaimGuildRewardItem(
      Database db, Session actor, long instanceId, String expectedItemId) throws Exception {
    Map<String, Object> claim = dispatchAndDecode(
        db, actor, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(asLong(claim, "Result") == 0L,
        "0x7C2B claim succeeds for char=" + actor.characterId());
    String recorded = queryString(db,
        "SELECT reward_items FROM wb_reward_claims WHERE instance_id=" + instanceId
            + " AND character_id=" + actor.characterId());
    check(recorded != null && recorded.contains(expectedItemId + ":1"),
        "0x7C2B reward_items contains " + expectedItemId + " for char=" + actor.characterId()
            + " actual=" + recorded);
    long invCount = queryLong(db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id="
            + actor.characterId() + " AND item_id='" + expectedItemId + "'");
    check(invCount == 1L,
        "0x7C2B granted inventory item " + expectedItemId + " for char=" + actor.characterId());
  }

  private static List<DecodedWbGuild> queryGuildRankBoard(Database db, Session actor) {
    PacketReader reader = new PacketReader(dispatchRaw(
        db, actor, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]));
    check(reader.u32() == 0L, "0x0806 Result=0");
    reader.u32(); // PageIndex
    reader.u32(); // PageCount
    reader.u32(); // TotalCount
    List<DecodedWbGuild> guilds = readWbGuildArray(reader);
    check(reader.remaining() == 0, "0x0806 fully decoded");
    return guilds;
  }

  private static List<DecodedWbGuild> queryContribGuilds(Database db, Session actor, int type) {
    PacketReader reader = new PacketReader(dispatchRaw(
        db, actor, RankingPersistenceService.OP_WB_CONTRIB, new PacketWriter().u32(type).toByteArray()));
    check(reader.u32() == type, "0x8C25 Type=" + type);
    readWbIndivArray(reader);
    List<DecodedWbGuild> guilds = readWbGuildArray(reader);
    check(reader.remaining() == 0, "0x8C25 fully decoded");
    return guilds;
  }

  private static void seedRewardAndGuildSchema(Database db) throws Exception {
    WorldBossService.ensureSchema(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70, "
          + "gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute("INSERT OR REPLACE INTO game_character(id,level,gold,delete_at) VALUES"
          + "(2001,70,0,NULL),(2002,70,0,NULL),(2003,70,0,NULL),(2004,70,0,NULL),"
          + "(3001,70,0,NULL),(3002,70,0,NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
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
      st.execute("INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(9100, 'WB_FINISH_BOX', 'CONSUME', 99, 999, 'RARE', 0.0),"
          + "(9101, 'WB_GUILD_RANK1_BOX', 'CONSUME', 99, 999, 'RARE', 0.0),"
          + "(9102, 'WB_GUILD_RANK2_BOX', 'CONSUME', 99, 999, 'RARE', 0.0),"
          + "(9103, 'WB_GUILD_RANK3_BOX', 'CONSUME', 99, 999, 'RARE', 0.0)");
    }
  }

  private static void writeCatalogXml(Path resDir) throws Exception {
    Path xmlPath = resDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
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
            <Name value='s'/><Cautions value='s'/><StageId value='WB_S1'/><NpcId value='NPC_1'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='150000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='R_Finish'/>
            <DamageRewards><item><key value='0'/><value value='R_Finish'/></item></DamageRewards>
            <GuildRankRewards>
              <item><key value='1'/><value value='R_Guild1'/></item>
              <item><key value='2'/><value value='R_Guild2'/></item>
              <item><key value='3'/><value value='R_Guild3'/></item>
            </GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='R_Finish'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='R_Finish'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='R_Finish'/><value><key value='WB_FINISH_BOX'/><value value='1'/></value></item>
            <item><key value='R_Guild1'/><value><key value='WB_GUILD_RANK1_BOX'/><value value='1'/></value></item>
            <item><key value='R_Guild2'/><value><key value='WB_GUILD_RANK2_BOX'/><value value='1'/></value></item>
            <item><key value='R_Guild3'/><value><key value='WB_GUILD_RANK3_BOX'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
  }

  private static Session makeSession(int charId, String accountName) {
    Session session = new Session("wb-cons-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(accountName);
    return session;
  }

  private static byte[] dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    return sink.get(0).body();
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    byte[] replyBody = dispatchRaw(db, session, opcode, body);
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    return P12BinaryWireCodec.decodeReply(schema, replyBody);
  }

  private static List<DecodedWbIndiv> readWbIndivArray(PacketReader reader) {
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "indiv array tag");
    int count = (int) reader.u32();
    List<DecodedWbIndiv> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == RankingPersistenceService.WB_INDIV_RANK_ELEM_TYPE16, "indiv elem type16");
      out.add(new DecodedWbIndiv(reader.u32(), reader.u64(), readWstr(reader),
          reader.u32(), reader.u64(), reader.u64()));
    }
    return out;
  }

  private static List<DecodedWbGuild> readWbGuildArray(PacketReader reader) {
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "guild array tag");
    int count = (int) reader.u32();
    List<DecodedWbGuild> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == RankingPersistenceService.WB_GUILD_RANK_ELEM_TYPE16, "guild elem type16");
      out.add(new DecodedWbGuild(reader.u32(), reader.u64(), readWstr(reader),
          reader.u32(), reader.u64(), reader.u32()));
    }
    return out;
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, Math.max(0, raw.length - 2), StandardCharsets.UTF_16LE);
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("WorldBossGuildRankConsistencyRegression failed: " + message);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
