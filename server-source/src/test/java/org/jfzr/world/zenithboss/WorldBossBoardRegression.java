/* 【职责】在自有领主练习库的两次已登记出手之间读取排名，验证可见贡献总和。
 * 【上下游】真实数据库与原生业务函数；只在排名读取前提交另一名角色的正常伤害。
 * 【不变量】两个连接、一个新实例；查询行和分母必须属于同一快照，不调整任何伤害数值。
 * 【修改指南】保持先后顺序确定；不要用睡眠和随机碰撞代替读写交错。
 */
package org.jfzr.world.zenithboss;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class WorldBossBoardRegression {
  private WorldBossBoardRegression() {}

  public static void concurrentContribution(Database db) throws Exception {
    Instant now = Instant.parse("2026-12-20T12:01:35Z");
    long instance = WorldBossService.spawnInstance(db, 71, 1, "practice", "practice", 1000L,
        now.minusSeconds(5), now.plusSeconds(30), now).instanceId();
    hit(db, instance, 101, now);
    hit(db, instance, 102, now);
    var advanced = new AtomicBoolean();
    try (var connection = db.open()) {
      var scheduled = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
          new Class<?>[] {Connection.class}, (proxy, method, arguments) -> {
            if (method.getName().equals("prepareStatement")
                && arguments[0] instanceof String sql && sql.startsWith("SELECT character_id,player_name")
                && advanced.compareAndSet(false, true)) {
              hit(db, instance, 101, now);
            }
            try {
              return method.invoke(connection, arguments);
            } catch (InvocationTargetException failure) {
              throw failure.getCause();
            }
          });
      var rows = WorldBossService.leaderboard(scheduled, instance, 10);
      double sum = rows.stream().mapToDouble(WorldBossService.DamageEntry::sharePercent).sum();
      if (!advanced.get() || rows.size() != 2 || rows.getFirst().totalDamage() != 200
          || Math.abs(sum - 100) > 1e-8) {
        throw new AssertionError("live leaderboard reported a mixed share total: " + sum);
      }
      System.out.println("World boss ordinary two-connection damage total: " + sum + "%");
    }
  }

  public static void main(String[] args) throws Exception {
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      WorldBossService.ensureSchema(connection);
      seedClaimPractice(connection);
      if (args.length == 1 && "rank".equals(args[0])) {
        verifyRankClaims(connection);
      } else {
        ignoredReceipt(connection);
        verifyLazyExpiryAndShadowing();
        verifyBeyond10kFinisher();
        verifyCatalogTiersAndAtomicInventory();
        verifyOnlineReadOnlyQueriesRoute();
      }
    }
  }

  private static void seedClaimPractice(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.executeUpdate("INSERT INTO wb_instances(instance_id,boss_index,boss_level,"
          + "stage_id,npc_id,max_hp,current_hp,status,window_start,window_end,finish_character_id)"
          + " VALUES(1,1,1,'practice','practice',1000000,0,'KILLED',1,2,7)");
      statement.executeUpdate("WITH RECURSIVE ids(id) AS (SELECT 1 UNION ALL"
          + " SELECT id+1 FROM ids WHERE id<10003)"
          + " INSERT INTO wb_damage_log(instance_id,character_id,player_name,total_damage,updated_at)"
          + " SELECT 1,id,'practice',CASE WHEN id=10003 THEN 0 ELSE 100 END,"
          + " CASE WHEN id=7 THEN 1 ELSE 2 END FROM ids");
    }
  }

  private static void verifyRankClaims(Connection connection) throws Exception {
    var board = WorldBossService.leaderboard(connection, 1, 10003);
    Instant now = Instant.ofEpochSecond(2);
    if (board.size() != 10003) {
      throw new AssertionError("practice rank boundary fixture mismatch");
    }
    WorldBossCatalog catalog = minimalEnabledCatalog();
    for (long owner : new long[] {7, 1, 2, 8, 9999, 10000, 10001, 10002, 10003, 19000}) {
      int expected = board.stream()
          .filter(row -> row.characterId() == owner && row.totalDamage() > 0)
          .mapToInt(WorldBossService.DamageEntry::rank).findFirst().orElse(0);
      var result = WorldBossRewards.claimTx(connection, 1, owner, catalog, now);
      if (result.claimed() != (expected > 0) || result.rank() != expected) {
        throw new AssertionError("rank or cutoff changed for " + owner + ": " + result);
      }
      if (expected > 0 && !WorldBossRewards.claimTx(connection, 1, owner, catalog, now).alreadyClaimed()) {
        throw new AssertionError("ordinary repeated claim must not grant twice");
      }
      System.out.println(owner + ":" + result);
    }
    System.out.println("World boss real SQLite ranked claim equivalence: PASS");
  }

  private static void verifyLazyExpiryAndShadowing() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-expiry-reg-");
    try (Database db = new Database(tmpDir.resolve("wb.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      var wb1 = WorldBossService.spawnInstance(db, 0, 1, "S1", "N1", 1000L, t0, t0.plusSeconds(300), t0);
      hit(db, wb1.instanceId(), 101, t0.plusSeconds(10));
      var d102 = WorldBossService.recordDamage(db, wb1.instanceId(), 102, "B", 0, 1, 250L, t0.plusSeconds(20));
      check(d102.applied() && "ACTIVE".equals(d102.status()), "wb1 active hit");

      Instant afterWb1 = t0.plusSeconds(400);
      Packet preview = WorldBossQueries.rewardPacket(db, 101L, afterWb1);
      int previewPoints = readLeInt(preview.body(), 12);
      check(preview.body()[16] == 1 && preview.body()[17] == 0, "overdue ACTIVE logically receivable");
      check(previewPoints == WorldBossRewards.computePoints(2, false), "preview points match formula");
      try (Connection conn = db.open()) {
        check("ACTIVE".equals(WorldBossService.findById(conn, wb1.instanceId()).orElseThrow().status()),
            "read-only rewardPacket must not mutate status");
      }

      var lateDmg = WorldBossService.recordDamage(db, wb1.instanceId(), 101, "A", 0, 1, 50L, afterWb1);
      check(!lateDmg.applied() && "outside_window".equals(lateDmg.reason()) && "EXPIRED".equals(lateDmg.status()),
          "late damage lazily expires instance");
      try (Connection conn = db.open()) {
        check("EXPIRED".equals(WorldBossService.findById(conn, wb1.instanceId()).orElseThrow().status()),
            "late damage persisted EXPIRED");
      }

      var wb2 = WorldBossService.spawnInstance(
          db, 0, 1, "S2", "N2", 1000L, t0.plusSeconds(1000), t0.plusSeconds(1300), t0.plusSeconds(1000));
      hit(db, wb2.instanceId(), 101, t0.plusSeconds(1010));
      Instant afterWb2 = t0.plusSeconds(1400);
      Packet wb2Preview = WorldBossQueries.rewardPacket(db, 101L, afterWb2);
      var wb2Claim = WorldBossService.claimReward(
          db, wb2.instanceId(), 101L, minimalEnabledCatalog(), afterWb2);
      check(wb2Claim.claimed() && wb2Claim.rewardPoints() == readLeInt(wb2Preview.body(), 12),
          "claimTx lazily expires overdue ACTIVE and matches preview points");
      try (Connection conn = db.open()) {
        check("EXPIRED".equals(WorldBossService.findById(conn, wb2.instanceId()).orElseThrow().status()),
            "claimTx persisted EXPIRED");
      }

      var wb3 = WorldBossService.spawnInstance(
          db, 0, 1, "S3", "N3", 1000L, t0.plusSeconds(2000), t0.plusSeconds(2300), t0.plusSeconds(2000));
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("INSERT INTO wb_instances(boss_index,boss_level,stage_id,npc_id,"
            + "max_hp,current_hp,status,window_start,window_end) VALUES(1,1,'S4','N4',1000,1000,'ACTIVE',"
            + t0.plusSeconds(3000).getEpochSecond() + "," + t0.plusSeconds(3300).getEpochSecond() + ")");
        var latest = WorldBossService.latestInstance(conn, t0.plusSeconds(3100)).orElseThrow();
        check(latest.instanceId() > wb3.instanceId() && "S4".equals(latest.stageId()),
            "expired ACTIVE wb3 must not shadow active wb4");
      }

      var wb5 = WorldBossService.spawnInstance(
          db, 0, 1, "S5", "N5", 1000L, t0.plusSeconds(4000), t0.plusSeconds(4300), t0.plusSeconds(4000));
      try (Connection conn = db.open()) {
        check("EXPIRED".equals(WorldBossService.findById(conn, wb3.instanceId()).orElseThrow().status()),
            "spawnInstance expires overdue wb3");
        check(WorldBossService.latestInstance(conn, t0.plusSeconds(4100)).orElseThrow().instanceId()
            == wb5.instanceId(), "latestInstance returns wb5");
      }
      System.out.println("World boss lazy expiry and anti-shadowing: PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyBeyond10kFinisher() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-finisher-reg-");
    try (Database db = new Database(tmpDir.resolve("wb.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      WorldBossService.ensureSchema(db);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("INSERT INTO wb_instances(instance_id,boss_index,boss_level,"
            + "stage_id,npc_id,max_hp,current_hp,status,window_start,window_end,finish_character_id)"
            + " VALUES(1,1,1,'S','N',2000000,0,'KILLED',10,20,10002)");
        st.executeUpdate("WITH RECURSIVE ids(id) AS (SELECT 1 UNION ALL SELECT id+1 FROM ids WHERE id<10002)"
            + " INSERT INTO wb_damage_log(instance_id,character_id,player_name,total_damage,updated_at)"
            + " SELECT 1,id,'P',CASE WHEN id=10002 THEN 1 ELSE 100 END,2 FROM ids");
      }
      Instant now = Instant.ofEpochSecond(25);
      Packet preview = WorldBossQueries.rewardPacket(db, 10002L, now);
      var claim = WorldBossService.claimReward(db, 1L, 10002L, minimalEnabledCatalog(), now);
      check(claim.claimed() && claim.rank() == 10002 && claim.finishBonusPoints() == 500
          && claim.rewardPoints() == readLeInt(preview.body(), 12),
          "rank >10000 finisher claim and preview parity");
      System.out.println("World boss >10000 finisher parity: PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCatalogTiersAndAtomicInventory() throws Exception {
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
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards>
              <item><key value='0'/><value value='DmgLow'/></item>
              <item><key value='50'/><value value='DmgHigh'/></item>
            </DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='RankR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards>
              <item><ConditionRange value='(0,50)'/><RewardId value='PctTop'/></item>
              <item><ConditionRange value='(51,100)'/><RewardId value='PctRest'/></item>
            </PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='DmgLow'/><value><key value='Item_DmgLow'/><value value='1'/></value></item>
            <item><key value='DmgHigh'/><value><key value='Item_DmgHigh'/><value value='2'/></value></item>
            <item><key value='RankR'/><value><key value='Item_Rank'/><value value='3'/></value></item>
            <item><key value='PctTop'/><value><key value='Item_PctTop'/><value value='4'/></value></item>
            <item><key value='PctRest'/><value><key value='Item_PctRest'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    WorldBossCatalog catalog = WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
    Path tmpDir = Files.createTempDirectory("wb-inv-reg-");
    try (Database db = new Database(tmpDir.resolve("wb.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      Instant t0 = Instant.parse("2026-12-21T12:00:00Z");
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 1000L, t0, t0.plusSeconds(300), t0);
      WorldBossService.recordDamage(db, inst.instanceId(), 101L, "A", 0, 1, 400L, t0.plusSeconds(10));
      WorldBossService.recordDamage(db, inst.instanceId(), 102L, "B", 0, 1, 600L, t0.plusSeconds(20));
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
        st.execute("INSERT INTO game_character(id,account_id,name,level) VALUES(102,1,'B',60)");
        st.execute("CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
        st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
        st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
        st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
            + " EquipInfo_MaxDurability REAL)");
        st.execute("INSERT INTO ItemInfo VALUES"
            + "(101,'Item_Finish','CONSUME_TAB',99,0,'HIGH',0),"
            + "(102,'Item_DmgLow','CONSUME_TAB',99,0,'HIGH',0),"
            + "(103,'Item_DmgHigh','CONSUME_TAB',99,0,'HIGH',0),"
            + "(104,'Item_Rank','CONSUME_TAB',99,0,'HIGH',0),"
            + "(105,'Item_PctTop','CONSUME_TAB',99,0,'HIGH',0),"
            + "(106,'Item_PctRest','CONSUME_TAB',99,0,'HIGH',0)");
        st.execute("CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0,item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL DEFAULT 0,grade TEXT DEFAULT 'LOW',"
            + "durability REAL NOT NULL DEFAULT 0,stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0,tab INTEGER NOT NULL DEFAULT 0,option_choice TEXT)");
        st.execute("CREATE TRIGGER abort_inv BEFORE INSERT ON character_inventory"
            + " BEGIN SELECT RAISE(ABORT,'inv offline'); END");
      }
      boolean threw = false;
      try {
        WorldBossService.claimReward(db, inst.instanceId(), 102L, catalog, t0.plusSeconds(30));
      } catch (SQLException expected) {
        threw = true;
      }
      check(threw, "inventory failure must fail claim transaction");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        check(!WorldBossService.hasClaimed(conn, inst.instanceId(), 102L),
            "rollback must leave no claim receipt");
        st.execute("DROP TRIGGER abort_inv");
      }
      var claimed = WorldBossService.claimReward(db, inst.instanceId(), 102L, catalog, t0.plusSeconds(30));
      check(claimed.claimed() && claimed.items().size() == 4, "all 4 catalog tiers granted");
      check(WorldBossService.claimReward(db, inst.instanceId(), 102L, catalog, t0.plusSeconds(30)).alreadyClaimed(),
          "duplicate claim idempotent with inventory");
      try (Connection conn = db.open(); var st = conn.createStatement();
          var rs = st.executeQuery("SELECT count(*), coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=102")) {
        check(rs.next() && rs.getInt(1) == 4 && rs.getInt(2) == 10,
            "4 distinct reward items with total stack 10 atomically persisted");
      }
      System.out.println("World boss catalog tiers and atomic inventory grant: PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyOnlineReadOnlyQueriesRoute() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-p4-route-");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    try {
      Path dbFile = tmpDir.resolve("route.db");
      System.setProperty("jfzr.db.path", dbFile.toString());
      System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
      var config = ServerConfig.load();
      try (Database db = new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        db.applySchema();
        var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (var context = ctor.newInstance(config, db)) {
          var handler = new GameHandler(context);
          var channel = new EmbeddedChannel();
          try {
            var session = new Session("wb-online-route", channel, Stage.GAME);
            long acctId = context.accounts().findOrCreate("wb_route_user", "").id();
            session.account("wb_route_user");
            session.accountId(acctId);
            context.sessions().claimAccountOwnership(session);
            var role = context.characters().create(acctId, 0, "WbHero", 1);
            session.selectCharacter(role);
            session.playerSerial(Math.toIntExact(role.id()));
            session.villageEntry(true);

            var emptyInfoOut = invoke(handler, session, checkedEnvelope(WorldBossQueries.INFO, new byte[0]));
            check(emptyInfoOut.size() == 1
                && java.util.Arrays.equals(emptyInfoOut.getFirst().body(),
                    Phase8EconomyCodec.worldBossInfoEmpty().body()),
                "empty 0xC356 must return native empty info");
            var emptyRewOut = invoke(handler, session, checkedEnvelope(WorldBossQueries.REWARD, new byte[] {0}));
            check(emptyRewOut.size() == 1
                && java.util.Arrays.equals(emptyRewOut.getFirst().body(),
                    Phase8EconomyCodec.worldBossRewardEmpty().body()),
                "empty 0x4BB9 must return native empty reward");
            try (Connection conn = db.open()) {
              check(!WorldBossService.hasSchema(conn),
                  "read-only empty queries must not create wb_instances schema");
            }

            Instant now = Instant.now();
            var inst = WorldBossService.spawnInstance(
                db, 0, 1, "S", "N", 750L, now.minusSeconds(60), now.plusSeconds(600));
            var hit = WorldBossService.recordDamage(
                db, inst.instanceId(), role.id(), role.name(), 0L, 1, 750L, now);
            check(hit.applied() && hit.killedNow(), "route fixture boss killed");

            var infoOut = invoke(handler, session, checkedEnvelope(WorldBossQueries.INFO, new byte[0]));
            check(infoOut.size() == 1 && infoOut.getFirst().opcode() == 0xD479, "0xC356 answered");
            long dealt = readLeLong(infoOut.getFirst().body(), 24);
            check(dealt == 750L, "0xC356 must return character real damage instead of 0: " + dealt);

            var rewOut = invoke(handler, session, checkedEnvelope(WorldBossQueries.REWARD, new byte[] {1}));
            check(rewOut.size() == 1 && rewOut.getFirst().opcode() == 0x9ED3, "0x4BB9 answered");
            byte[] rBody = rewOut.getFirst().body();
            check(readLeInt(rBody, 12) == WorldBossRewards.computePoints(1, true)
                && rBody[16] == 1 && rBody[17] == 0,
                "0x4BB9 must return character real points and receivable flag");
            System.out.println("World boss P4ReadOnlyQueries characterId propagation: PASS");
          } finally {
            channel.finishAndReleaseAll();
          }
        }
      }
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resource.root", prevRes);
      deleteTree(tmpDir);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static List<Packet> invoke(GameHandler handler, Session session, Packet uplink) {
    handler.onPacket(session, uplink);
    var out = new ArrayList<Packet>();
    var channel = (EmbeddedChannel) session.channel();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        byte[] body = new byte[length - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static Packet checkedEnvelope(int opcode, byte[] payload) {
    var body = ByteBuffer.allocate(payload.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    body.put(payload).put((byte) 40);
    int length = FrameCodec.HEADER_LEN + body.capacity();
    var input = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    input.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    input.put(body.array(), 0, body.position());
    int check = 0;
    for (byte data : input.array()) {
      check ^= (data & 255) << 8;
      for (int index = 0; index < 8; index++) {
        int poly = (check & 32768) == 0 ? 0 : 0x8005;
        check = ((check << 1) ^ poly) & 65535;
      }
    }
    body.put((byte) (check >>> 8)).put((byte) check);
    return new Packet(opcode, body.array());
  }

  private static int readLeInt(byte[] buf, int off) {
    return ByteBuffer.wrap(buf, off, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static long readLeLong(byte[] buf, int off) {
    return ByteBuffer.wrap(buf, off, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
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

  private static void ignoredReceipt(Connection connection) throws Exception {
    Instant now = Instant.ofEpochSecond(2);
    try (var statement = connection.createStatement()) {
      statement.executeUpdate("CREATE TRIGGER deny_practice_claim BEFORE INSERT ON wb_reward_claims"
          + " BEGIN SELECT RAISE(IGNORE); END");
      expectIgnoredClaim(connection, now);
      statement.executeUpdate("DROP TRIGGER deny_practice_claim");
    }
    if (WorldBossService.hasClaimed(connection, 1, 7)) {
      throw new AssertionError("ignored claim unexpectedly wrote a receipt");
    }
    WorldBossCatalog catalog = minimalEnabledCatalog();
    var retry = WorldBossRewards.claimTx(connection, 1, 7, catalog, now);
    if (!retry.claimed() || retry.rank() != 1 || retry.finishBonusPoints() != 500
        || !WorldBossRewards.claimTx(connection, 1, 7, catalog, now).alreadyClaimed()) {
      throw new AssertionError("normal retry or duplicate handling changed");
    }
    System.out.println("World boss ignored receipt rejected, real retry and repeat: PASS");
  }

  private static void expectIgnoredClaim(Connection connection, Instant now) throws Exception {
    try {
      WorldBossRewards.claimTx(connection, 1, 7, minimalEnabledCatalog(), now);
      throw new AssertionError("unwritten reward was reported as an existing receipt");
    } catch (SQLException failure) {
      if (!failure.getMessage().contains("receipt was not written")) {
        throw failure;
      }
    }
  }

  private static WorldBossCatalog minimalEnabledCatalog() {
    return new WorldBossCatalog(
        new WorldBossXml.Tables(
            true, List.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, 1, 1.0, 1.0, 1),
        "minimal-enabled");
  }

  private static void hit(Database db, long instance, int owner, Instant now) throws Exception {
    var result = WorldBossService.recordDamage(db, instance, owner, "practice", 0, 1, 100, now);
    if (!result.applied() || result.appliedDamage() != 100) {
      throw new AssertionError("ordinary practice contribution did not commit");
    }
  }
}
