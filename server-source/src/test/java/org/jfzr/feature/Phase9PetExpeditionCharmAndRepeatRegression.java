// 【模块职责】回归验证宠物远征多候选魅力择优、自动续派前置资格重检与唯一索引冲突优雅停续。
// 【上下游】调用 Phase9GameplayRouter、Phase9Endgame、Phase9WirePetGarden 与 StockPetExpeditions。
// 【线程模型与不变量】仅使用临时目录与隔离 SQLite 库；退出前清理 StockPetExpeditions.CLOCK 系统属性。
// 【修改后的验证入口】执行 python3 server-source/build.py 后编译并运行 org.jfzr.feature.Phase9PetExpeditionCharmAndRepeatRegression。
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9PetExpeditionCharmAndRepeatRegression {
  private static final class MutableClock extends Clock {
    long sec = 1_760_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(sec);
    }
  }

  private record ExploreReply(
      int kind,
      int status,
      long serial,
      int petHash,
      int level,
      long completeTimeMicros,
      boolean repeat,
      List<P12ItemWireHelper.ItemData> rewards,
      List<P12ItemWireHelper.ItemData> specialRewards) {}

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private Phase9PetExpeditionCharmAndRepeatRegression() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }

  private static void rejects(Action action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static Packet envelope(int op, byte[] payload) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte b : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(op, framed);
  }

  private static Packet send(Phase9Endgame game, int op, Object... fields) throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(candidate -> candidate.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] body = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return Phase9GameplayRouter.dispatch(game, envelope(op, body), null, 1, 1L);
  }

  private static List<Packet> sendAll(Phase9Endgame game, int op, Object... fields)
      throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(candidate -> candidate.opcode() == op)
            .findFirst()
            .orElseThrow();
    byte[] body = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return Phase9GameplayRouter.dispatchAll(game, envelope(op, body), null, 1, 1L);
  }

  private static List<P12ItemWireHelper.ItemData> readRewardArray(PacketReader reader) {
    reader.u16();
    reader.u16();
    int count = (int) reader.u32();
    var items = new ArrayList<P12ItemWireHelper.ItemData>(count);
    for (int i = 0; i < count; i++) {
      items.add(P12ItemWireHelper.readTaggedItem(reader, "item_" + i));
    }
    return List.copyOf(items);
  }

  private static ExploreReply decodeExploreReply(Packet reply) {
    var reader = new PacketReader(reply.body());
    int kind = (int) reader.u32();
    int status = (int) reader.u32();
    reader.u16();
    reader.u16();
    long serial = reader.u64();
    int petHash = (int) reader.u32();
    int level = (int) reader.u32();
    reader.u16();
    reader.u16();
    long completeTimeMicros = reader.u64();
    boolean repeat = reader.u8() == 1;
    var rewards = readRewardArray(reader);
    var specialRewards = readRewardArray(reader);
    check(reader.remaining() == 0, "0x9FD5 reply fully decoded");
    return new ExploreReply(
        kind, status, serial, petHash, level, completeTimeMicros, repeat, rewards, specialRewards);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }

  private static String textScalar(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "text scalar row exists: " + sql);
      return rs.getString(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static String sha256Hex(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static String writeStockFixture(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("Common/Database"));
    String regXml =
        """
        <allm><DatabaseList>
          <PetExplorationInfoPath type="resource" value="/Database/PetExplorationInfo.xml"/>
        </DatabaseList></allm>
        """;
    String petXml =
        """
        <allm><PetExplorationInfo type="Apple::Sdb::PetExplorationInfo">
          <RepeatFactor value="2"/>
          <ReceiveSpecialRewardNeedItem value="Item_Pet_Special_Ticket"/>
          <ReceiveSpecialRewardNeedItemCount>
            <item><key value="N"/><value value="1"/></item>
            <item><key value="HIGH"/><value value="3"/></item>
          </ReceiveSpecialRewardNeedItemCount>
          <RewardTable>
            <item><key value="Table_A1"/><value>
              <item><ItemId value="Reward_A1"/><Count value="2"/><Probability value="1.0"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
            <item><key value="Table_A2"/><value>
              <item><ItemId value="Reward_A2"/><Count value="3"/><Probability value="1.0"/>
                <IsSpecial value="false"/><IsShowing value="true"/></item>
            </value></item>
          </RewardTable>
          <Areas>
            <item><key value="1"/><value>
              <Duration value="120"/><!-- 분 -->
              <NeedCharm value="0"/><RewardTableId value="Table_A1"/><Name value="AREA_1"/>
            </value></item>
            <item><key value="2"/><value>
              <Duration value="240"/><!-- 분 -->
              <NeedCharm value="50"/><RewardTableId value="Table_A2"/><Name value="AREA_2"/>
            </value></item>
          </Areas>
        </PetExplorationInfo></allm>
        """;
    byte[] regBytes = regXml.getBytes(StandardCharsets.UTF_8);
    byte[] petBytes = petXml.getBytes(StandardCharsets.UTF_8);
    Files.write(dbDir.resolve("DBList.xml"), regBytes);
    Files.write(dbDir.resolve("PetExplorationInfo.xml"), petBytes);
    return sha256Hex(regBytes) + ":" + sha256Hex(petBytes);
  }

  private static void seedFullSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    PetAndServantLifecycleService.ensureSchema(db);
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'hero','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(1,10,0,'Char1',1,60,1000),"
              + "(2,10,1,'Char2',1,60,1000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER,category TEXT,collection_id TEXT,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES"
              + "(2,'ROLE','MATERIAL_TAB','材料背包','test'),"
              + "(6,'PET','PET_TAB','宠物背包','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT NOT NULL,ExpandLevel INTEGER NOT NULL,"
              + "SlotSize INTEGER NOT NULL,CashInventoryNumber INTEGER NOT NULL)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,20,0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,InventoryTab TEXT NOT NULL,"
              + "MaxStackCount INTEGER NOT NULL,MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,"
              + "Grade TEXT NOT NULL DEFAULT 'HIGH',EquipInfo_MaxDurability REAL NOT NULL DEFAULT 100)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability) VALUES"
              + "(101,'Reward_A1','MATERIAL_TAB',999,0,'HIGH',100),"
              + "(102,'Reward_A2','MATERIAL_TAB',999,0,'HIGH',100)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER DEFAULT 0,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER DEFAULT 0,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'N',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "tab INTEGER DEFAULT 0,option_choice TEXT DEFAULT '')");
    }
  }

  private static void seedPet(
      Database db, long charId, String petId, long serial, int level, int evolveStage, String grade)
      throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "INSERT OR IGNORE INTO p4_account_collection VALUES(10,'PET','" + petId + "')");
      st.execute(
          "INSERT OR REPLACE INTO p19_pet_instance("
              + "pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
              + " VALUES("
              + serial
              + ","
              + charId
              + ",'"
              + petId
              + "',"
              + level
              + ",0,100,100,"
              + evolveStage
              + ",0,'',0)");
      st.execute(
          "INSERT INTO character_inventory("
              + "character_id,slot_index,item_serial,item_id,grade,stack_count,equipped,tab)"
              + " VALUES("
              + charId
              + ","
              + (serial % 100)
              + ","
              + serial
              + ",'"
              + petId
              + "','"
              + grade
              + "',1,0,6)");
    }
  }

  private static long inventoryCount(Database db, long charId, String itemId) throws Exception {
    return scalar(
        db,
        "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
            + " WHERE character_id="
            + charId
            + " AND item_id='"
            + itemId
            + "'");
  }

  /** Criterion 1: 多候选魅力过滤与最小达标择优（0xCCEF 与离线 explore）。 */
  private static void testMultiCandidateCharmBestFitSelection() throws Exception {
    Path dir = Files.createTempDirectory("p9-charm-select-");
    String digestPair = writeStockFixture(dir);
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    System.setProperty(StockPetExpeditions.CLOCK, digestPair);
    try (var db = new Database(dir.resolve("charm.sqlite").toString(), solo)) {
      seedFullSchema(db);
      // Pet_A: 派生魅力 0 (level 1, evolve 0, grade N)
      // Pet_B: 派生魅力 60 (level 30 -> 15, evolve 3 -> 45, grade N -> 0)
      // Pet_C: 派生魅力 125 (level 60 -> 30, evolve 4 -> 60, grade LEGEND -> 35)
      seedPet(db, 1L, "Pet_A", 7001L, 1, 0, "N");
      seedPet(db, 1L, "Pet_B", 7002L, 30, 3, "N");
      seedPet(db, 1L, "Pet_C", 7003L, 60, 4, "LEGEND");

      var game = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // 1) 0xCCEF 派遣区域 2 (NeedCharm=50)：跳过 Pet_A(0)，在 Pet_B(60) 与 Pet_C(125) 间选最低达标 Pet_B
      ExploreReply area2 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 0));
      check(area2.status == 0, "area 2 dispatch succeeds with multi-candidate selection");
      check(area2.petHash == ItemHash.of("Pet_B"), "area 2 picks best-fit Pet_B");
      check(
          "Pet_B".equals(textScalar(db, "SELECT pet_id FROM p9_explore_pet_binding WHERE owner=1 AND slot=0")),
          "binding records Pet_B for area 2");

      // 2) 0xCCEF 派遣区域 1 (NeedCharm=0)：从剩余 Pet_A(0) 与 Pet_C(125) 中选低魅力 Pet_A
      ExploreReply area1 = decodeExploreReply(send(game, 0xCCEF, 1, 1, 0));
      check(area1.status == 0 && area1.petHash == ItemHash.of("Pet_A"), "area 1 picks lowest charm Pet_A");

      // 领取回收后验证两宠均空闲时区域 1 依然优先选 Pet_A
      clock.sec += 14401L;
      check(decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1))).status == 0, "claim slot 0");
      check(decodeExploreReply(send(game, 0x54C1, 1, Map.of(1, 1))).status == 0, "claim slot 1");

      // 3) 离线入口 Phase9Endgame.explore(2, 0) 同样跳过 Pet_A 选中 Pet_B
      game.explore(2, 0);
      check(
          "Pet_B".equals(textScalar(db, "SELECT pet_id FROM p9_explore_pet_binding WHERE owner=1 AND slot=0")),
          "offline explore picks best-fit Pet_B for area 2");
      clock.sec += 14401L;
      check(game.returnPet(0) == 2, "offline return slot 0 succeeds");

      // 4) 仅剩魅力不足的 Pet_A 空闲时（Pet_B 出战、Pet_C 乘骑），派遣区域 2 失败且无脏写入
      execSql(db, "UPDATE p19_pet_instance SET summoned=1 WHERE character_id=1 AND pet_id='Pet_B'");
      execSql(
          db,
          "INSERT OR REPLACE INTO p19_servant_ride_state("
              + "character_id,servant_id,servant_serial,riding,updated_at)"
              + " VALUES(1,'Pet_C',7003,1,0)");
      ExploreReply denied = decodeExploreReply(send(game, 0xCCEF, 2, 0, 1));
      check(denied.status != 0, "area 2 rejected when all idle pets below NeedCharm");
      check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0, "no dirty p9_explore row");
      check(
          scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1") == 0,
          "no dirty binding row");
      check(
          scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1") == 0,
          "no dirty repeat row");
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
  }

  /** Criterion 2: 自动续派四类前置重检拦截并保留到期领奖提交。 */
  private static void testRepeatPrecheckBlocksAndPreservesRewards() throws Exception {
    Path dir = Files.createTempDirectory("p9-repeat-precheck-");
    String digestPair = writeStockFixture(dir);
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    System.setProperty(StockPetExpeditions.CLOCK, digestPair);
    try (var db = new Database(dir.resolve("precheck.sqlite").toString(), solo)) {
      seedFullSchema(db);
      seedPet(db, 1L, "Pet_High", 8001L, 30, 3, "N");
      var game = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // 场景 1: 原宠从 p4_account_collection 移除
      verifyRepeatBlockedPreservesReward(
          db,
          game,
          clock,
          2,
          "Reward_A2",
          3L,
          "collection removed",
          () -> execSql(db, "DELETE FROM p4_account_collection WHERE account_id=10 AND collection_id='Pet_High'"),
          () -> execSql(db, "INSERT INTO p4_account_collection VALUES(10,'PET','Pet_High')"));

      // 场景 2: 原宠在 p19_pet_instance 被置为 summoned=1
      verifyRepeatBlockedPreservesReward(
          db,
          game,
          clock,
          2,
          "Reward_A2",
          3L,
          "summoned=1",
          () -> execSql(db, "UPDATE p19_pet_instance SET summoned=1 WHERE character_id=1 AND pet_id='Pet_High'"),
          () -> execSql(db, "UPDATE p19_pet_instance SET summoned=0 WHERE character_id=1 AND pet_id='Pet_High'"));

      // 场景 3: 原宠在 p19_servant_ride_state 被置为 riding=1
      verifyRepeatBlockedPreservesReward(
          db,
          game,
          clock,
          2,
          "Reward_A2",
          3L,
          "riding=1",
          () ->
              execSql(
                  db,
                  "INSERT OR REPLACE INTO p19_servant_ride_state("
                      + "character_id,servant_id,servant_serial,riding,updated_at)"
                      + " VALUES(1,'Pet_High',8001,1,0)"),
          () -> execSql(db, "DELETE FROM p19_servant_ride_state WHERE character_id=1"));

      // 场景 4a: 角色等级降至 < tier * 5 (tier=2 -> 需要 10 级，降为 9 级)
      verifyRepeatBlockedPreservesReward(
          db,
          game,
          clock,
          2,
          "Reward_A2",
          3L,
          "level below tier*5",
          () -> execSql(db, "UPDATE game_character SET level=9 WHERE id=1"),
          () -> execSql(db, "UPDATE game_character SET level=60 WHERE id=1"));

      // 场景 4b: 显式魅力被调低，即使经过 growPetCharm (+2) 仍低于 NeedCharm=50
      execSql(db, "DELETE FROM p4_account_collection WHERE account_id=10");
      seedPet(db, 1L, "Pet_LowDerived", 8002L, 1, 0, "N");
      execSql(db, "INSERT OR REPLACE INTO p9_traits(owner,k,v) VALUES(1,'pet_charm:Pet_LowDerived',50)");
      verifyRepeatBlockedPreservesReward(
          db,
          game,
          clock,
          2,
          "Reward_A2",
          3L,
          "charm below NeedCharm after growPetCharm",
          () -> execSql(db, "UPDATE p9_traits SET v=10 WHERE owner=1 AND k='pet_charm:Pet_LowDerived'"),
          () -> {});
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
  }

  private static void verifyRepeatBlockedPreservesReward(
      Database db,
      Phase9Endgame game,
      MutableClock clock,
      int tier,
      String rewardItem,
      long expectedDelta,
      String label,
      Action mutateBeforeClaim,
      Action restoreAfter)
      throws Exception {
    long beforeCount = inventoryCount(db, 1L, rewardItem);
    ExploreReply dispatch = decodeExploreReply(send(game, 0xCCEF, tier, 0, 1));
    check(dispatch.status == 0 && dispatch.repeat, "dispatch with repeat=true for " + label);
    clock.sec += 14401L;

    mutateBeforeClaim.run();

    ExploreReply claim = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
    check(claim.status == 0, "claim succeeds when repeat blocked by " + label);
    check(claim.completeTimeMicros == 0L, "ready==0 when repeat blocked by " + label);
    check(!claim.repeat, "repeat==false when repeat blocked by " + label);
    check(!claim.rewards.isEmpty(), "rewards present in reply when repeat blocked by " + label);
    check(
        inventoryCount(db, 1L, rewardItem) == beforeCount + expectedDelta,
        "inventory reward committed when repeat blocked by " + label);
    check(
        scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1 AND slot=0") == 0,
        "no new p9_explore when repeat blocked by " + label);
    check(
        scalar(db, "SELECT count(*) FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 0,
        "no new binding when repeat blocked by " + label);
    check(
        scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1 AND slot=0") == 0,
        "p9_pet_repeat cleaned when repeat blocked by " + label);

    restoreAfter.run();
  }

  /** Criterion 3: 续派唯一索引冲突优雅停续，不回滚同批多槽位领奖且不覆盖角色 2 绑定。 */
  private static void testRepeatConflictDoesNotRollbackMultiSlotClaim() throws Exception {
    Path dir = Files.createTempDirectory("p9-repeat-conflict-");
    String digestPair = writeStockFixture(dir);
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    System.setProperty(StockPetExpeditions.CLOCK, digestPair);
    try (var db = new Database(dir.resolve("conflict.sqlite").toString(), solo)) {
      seedFullSchema(db);
      seedPet(db, 1L, "Pet_Other", 9001L, 10, 1, "N");
      seedPet(db, 1L, "Pet_Shared", 9002L, 30, 3, "N");
      var game1 = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // 槽位 0 派 Pet_Shared（NeedCharm=50, repeat=true），槽位 1 派 Pet_Other（NeedCharm=0, repeat=false）
      ExploreReply s0 = decodeExploreReply(send(game1, 0xCCEF, 2, 0, 1));
      check(s0.status == 0 && s0.petHash == ItemHash.of("Pet_Shared") && s0.repeat, "slot 0 Pet_Shared repeat=true");
      ExploreReply s1 = decodeExploreReply(send(game1, 0xCCEF, 1, 1, 0));
      check(s1.status == 0 && s1.petHash == ItemHash.of("Pet_Other") && !s1.repeat, "slot 1 Pet_Other repeat=false");
      clock.sec += 14401L;

      // 模拟角色 1 释放槽位 0 旧绑定瞬间，同账号角色 2 抢占 Pet_Shared 触发账号级唯一冲突
      execSql(
          db,
          "CREATE TRIGGER trg_char2_steal_pet AFTER DELETE ON p9_explore_pet_binding"
              + " WHEN OLD.owner=1 AND OLD.slot=0 AND OLD.pet_id='Pet_Shared'"
              + " BEGIN"
              + "   INSERT INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count,account_id)"
              + "   VALUES(2,0,'Pet_Shared',9002,0,10);"
              + " END");

      Map<Integer, Integer> batch = new LinkedHashMap<>();
      batch.put(0, 1);
      batch.put(1, 1);
      List<Packet> replies = sendAll(game1, 0x54C1, 1, batch);
      check(replies.size() == 2, "batch claim returns 2 replies");
      ExploreReply r0 = decodeExploreReply(replies.get(0));
      ExploreReply r1 = decodeExploreReply(replies.get(1));
      check(r0.status == 0 && r0.completeTimeMicros == 0L && !r0.repeat, "slot 0 gracefully stopped repeat");
      check(r1.status == 0 && r1.completeTimeMicros == 0L && !r1.repeat, "slot 1 claimed normally");
      check(inventoryCount(db, 1L, "Reward_A2") == 3L, "slot 0 reward committed without rollback");
      check(inventoryCount(db, 1L, "Reward_A1") == 2L, "slot 1 reward committed without rollback");
      check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0, "char 1 explores cleared");
      check(scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1") == 0, "char 1 repeat cleared");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p9_explore_pet_binding"
                      + " WHERE owner=2 AND slot=0 AND pet_id='Pet_Shared' AND account_id=10")
              == 1,
          "char 2 binding preserved intact");

      execSql(db, "DROP TRIGGER trg_char2_steal_pet");
      execSql(db, "DELETE FROM p9_explore_pet_binding");

      // 子场景 2: 前置重检通过后，在 repeatSlot 执行 INSERT OR IGNORE 瞬间命中 uq_p9_explore_account_pet
      ExploreReply s0b = decodeExploreReply(send(game1, 0xCCEF, 2, 0, 1));
      check(s0b.status == 0 && s0b.repeat, "slot 0 second round dispatch");
      ExploreReply s1b = decodeExploreReply(send(game1, 0xCCEF, 1, 1, 0));
      check(s1b.status == 0 && !s1b.repeat, "slot 1 second round dispatch");
      clock.sec += 14401L;

      execSql(
          db,
          "CREATE TRIGGER trg_char2_race_insert BEFORE INSERT ON p9_explore_pet_binding"
              + " WHEN NEW.owner=1 AND NEW.slot=0 AND NEW.repeat_count=1"
              + " BEGIN"
              + "   INSERT INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count,account_id)"
              + "   VALUES(2,0,'Pet_Shared',9002,0,10);"
              + " END");

      List<Packet> replies2 = sendAll(game1, 0x54C1, 1, batch);
      check(replies2.size() == 2, "race batch claim returns 2 replies");
      ExploreReply r0b = decodeExploreReply(replies2.get(0));
      ExploreReply r1b = decodeExploreReply(replies2.get(1));
      check(r0b.status == 0 && r0b.completeTimeMicros == 0L && !r0b.repeat, "race slot 0 gracefully stopped");
      check(r1b.status == 0 && r1b.completeTimeMicros == 0L && !r1b.repeat, "race slot 1 claimed normally");
      check(inventoryCount(db, 1L, "Reward_A2") == 6L, "race slot 0 reward committed without rollback");
      check(inventoryCount(db, 1L, "Reward_A1") == 4L, "race slot 1 reward committed without rollback");
      check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0, "race left no half-written p9_explore");
      check(scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1") == 0, "race cleaned p9_pet_repeat");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p9_explore_pet_binding"
                      + " WHERE owner=2 AND slot=0 AND pet_id='Pet_Shared' AND account_id=10")
              == 1,
          "race preserved char 2 binding intact");

      execSql(db, "DROP TRIGGER trg_char2_race_insert");
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
  }

  /** Criterion 4: 正常续派递增 repeat_count、RepeatFactor 上限停续、无 catalog 降级与跨角色防重。 */
  private static void testNormalRepeatCapMinimalAndCrossCharacterMutex() throws Exception {
    // 4a) 正常续派 + RepeatFactor=2 上限停续
    Path dir = Files.createTempDirectory("p9-repeat-cap-");
    String digestPair = writeStockFixture(dir);
    var clock = new MutableClock();
    var solo = SoloBalance.from(new Properties());
    System.setProperty(StockPetExpeditions.CLOCK, digestPair);
    try (var db = new Database(dir.resolve("cap.sqlite").toString(), solo)) {
      seedFullSchema(db);
      seedPet(db, 1L, "Pet_Cap", 9101L, 30, 3, "N");
      var game = new Phase9Endgame(db, 1L, dir.toString(), clock);

      ExploreReply d0 = decodeExploreReply(send(game, 0xCCEF, 2, 0, 1));
      check(d0.status == 0 && d0.repeat, "initial repeat dispatch succeeds");

      // 升级宠物等级后第 1 次领奖续派：repeat_count 0 -> 1，回包携带最新等级 35
      execSql(db, "UPDATE p19_pet_instance SET level=35 WHERE character_id=1 AND pet_id='Pet_Cap'");
      clock.sec += 14401L;
      ExploreReply c1 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
      check(c1.status == 0 && c1.repeat && c1.completeTimeMicros > 0L, "1st claim repeats");
      check(c1.level == 35 && c1.serial == 9101L, "1st repeat uses latest pet level and serial");
      check(
          scalar(db, "SELECT repeat_count FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 1L,
          "repeat_count incremented to 1");

      // 第 2 次领奖续派：repeat_count 1 -> 2
      clock.sec += 14401L;
      ExploreReply c2 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
      check(c2.status == 0 && c2.repeat && c2.completeTimeMicros > 0L, "2nd claim repeats");
      check(
          scalar(db, "SELECT repeat_count FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 2L,
          "repeat_count incremented to 2");

      // 第 3 次领奖达到 RepeatFactor=2 上限：优雅停续
      clock.sec += 14401L;
      ExploreReply c3 = decodeExploreReply(send(game, 0x54C1, 1, Map.of(0, 1)));
      check(c3.status == 0 && !c3.repeat && c3.completeTimeMicros == 0L, "3rd claim stops at RepeatFactor cap");
      check(scalar(db, "SELECT count(*) FROM p9_explore WHERE owner=1") == 0, "cap stops p9_explore");
      check(scalar(db, "SELECT count(*) FROM p9_pet_repeat WHERE owner=1") == 0, "cap clears p9_pet_repeat");
      check(inventoryCount(db, 1L, "Reward_A2") == 9L, "all 3 claims granted Reward_A2 x3");
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }

    // 4b) 无 catalog 极简库降级续派 + 同账号跨角色防重
    Path minDir = Files.createTempDirectory("p9-repeat-minimal-");
    System.setProperty(StockPetExpeditions.CLOCK, "off");
    try (var db = new Database(minDir.resolve("minimal.sqlite").toString(), solo)) {
      db.applySchema();
      Phase9Endgame.install(db);
      execSql(db, "INSERT INTO account(id,login,password_hash) VALUES(10,'min','')");
      execSql(
          db,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(1,10,0,'Min1',1,60,1000),(2,10,1,'Min2',1,60,1000)");
      execSql(
          db,
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER,category TEXT,collection_id TEXT,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      execSql(db, "INSERT INTO p4_account_collection VALUES(10,'PET','Pet_MinShared')");

      var g1 = new Phase9Endgame(db, 1L, minDir.toString(), clock);
      var g2 = new Phase9Endgame(db, 2L, minDir.toString(), clock);

      ExploreReply d1 = decodeExploreReply(send(g1, 0xCCEF, 1, 0, 1));
      check(d1.status == 0 && d1.repeat && d1.serial == 0L, "minimal db repeat dispatch succeeds");

      // 同账号角色 2 在角色 1 持有期间无法线上或离线派遣同一宠物
      check(decodeExploreReply(send(g2, 0xCCEF, 1, 0, 0)).status != 0, "char 2 online dispatch rejected");
      rejects(() -> g2.explore(1, 0), "char 2 offline explore rejected");

      // 角色 1 领奖触发极简库正常续派
      clock.sec += 601L;
      ExploreReply c1 = decodeExploreReply(send(g1, 0x54C1, 1, Map.of(0, 1)));
      check(c1.status == 0 && c1.repeat && c1.completeTimeMicros > 0L, "minimal db repeat succeeds");
      check(g1.count("P9_Essence") == 1L, "minimal db fallback essence granted");
      check(
          scalar(db, "SELECT repeat_count FROM p9_explore_pet_binding WHERE owner=1 AND slot=0") == 1L,
          "minimal db repeat_count incremented");
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
  }

  public static void main(String[] args) throws Exception {
    testMultiCandidateCharmBestFitSelection();
    testRepeatPrecheckBlocksAndPreservesRewards();
    testRepeatConflictDoesNotRollbackMultiSlotClaim();
    testNormalRepeatCapMinimalAndCrossCharacterMutex();
    System.out.println("Phase9PetExpeditionCharmAndRepeatRegression PASS assertions=" + assertions);
  }
}
