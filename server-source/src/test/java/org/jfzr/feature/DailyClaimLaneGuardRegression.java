// 【职责】验证 DailyMissionSync.claimDailyMissions 的 0xD3DA 双向通道隔离守卫（ONCE / 日常与宝箱 / 非法通道）。
// 【上下游】在隔离 SQLite 与合成 DailyTodo XML 上驱动 DailyMissionService、DailyMissionSync 与 EmbeddedChannel。
// 【线程模型与不变量】单线程顺序执行；跨通道与非法 missionType 不得发奖、不得写回执、不得进入 0x5584 完成列表。
// 【修改后的验证入口】编译后运行 java org.jfzr.feature.DailyClaimLaneGuardRegression。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class DailyClaimLaneGuardRegression {
  private static final Instant FIXED_NOW = Instant.parse("2026-12-23T22:05:00Z");

  private record Harness(
      Path home,
      Database db,
      GameContext context,
      EmbeddedChannel channel,
      Session session,
      long owner,
      DailyMissionRules rules)
      implements AutoCloseable {
    @Override
    public void close() throws Exception {
      channel.finishAndReleaseAll();
      context.close();
      db.close();
      removeDir(home);
    }
  }

  private DailyClaimLaneGuardRegression() {}

  public static void main(String[] args) throws Exception {
    verifyOnceLaneIsolation();
    verifyDayAndBoxLaneIsolation();
    verifyInvalidMissionTypesRejected();
    System.out.println("PASS DailyClaimLaneGuardRegression: 0xD3DA bidirectional claim lane guard");
  }

  private static void verifyOnceLaneIsolation() throws Exception {
    try (var h = createHarness("daily-lane-once-")) {
      var svc = new DailyMissionService(h.db, h.rules, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
      expect(svc.isOnce("Once_Test"), "Once_Test 应为 ONCE 规则");
      expect(svc.acceptOnce(h.owner, List.of("Once_Test")).size() == 1, "接取 Once_Test");
      svc.record(h.owner, "ev_once_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Once");

      // 用例 1a：missionType=2 直接调用提交已就绪 ONCE 任务，必须拒绝
      DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, 2, List.of("Once_Test"));
      var rejected = drain(h.channel);
      expect(decodeCompleteIds(findPacket(rejected, 0x5584)).isEmpty(), "missionType=2 拒绝 Once_Test");
      expect(findPacket(rejected, 0x0069) != null, "拒绝时仍回发 0x0069");
      expect(readGold(h.db, h.owner) == 100L, "missionType=2 拒绝后金币不变");
      expect(!isMissionClaimed(h.db, h.owner, "Once_Test"), "missionType=2 拒绝后无领奖回执");

      // 用例 1b：经 0xD3DA tryHandle 线协议通道提交 missionType=2 + Once_Test，同样必须拒绝
      expect(DailyMissionSync.tryHandle(h.context, h.session, buildClaimPacket(2, List.of("Once_Test"))),
          "tryHandle 处理 0xD3DA");
      var wireRejected = drain(h.channel);
      expect(decodeCompleteIds(findPacket(wireRejected, 0x5584)).isEmpty(), "wire missionType=2 拒绝 Once_Test");
      expect(readGold(h.db, h.owner) == 100L && !isMissionClaimed(h.db, h.owner, "Once_Test"),
          "wire missionType=2 不发奖不写回执");

      // 用例 2：missionType=1 提交该 Once_Test，正常发奖 +77 金币
      DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, 1, List.of("Once_Test"));
      var granted = drain(h.channel);
      expect(decodeCompleteIds(findPacket(granted, 0x5584)).equals(List.of("Once_Test")),
          "missionType=1 正常领取 Once_Test");
      expect(readGold(h.db, h.owner) == 177L && isMissionClaimed(h.db, h.owner, "Once_Test"),
          "missionType=1 发放 77 金币并写入回执");
    }
  }

  private static void verifyDayAndBoxLaneIsolation() throws Exception {
    try (var h = createHarness("daily-lane-day-box-")) {
      var svc = new DailyMissionService(h.db, h.rules, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
      expect(!svc.isOnce("Daily_Stage_A") && !svc.isOnce("DailyBox_1"), "DAY 任务与宝箱非 ONCE");
      expect(svc.acceptOnce(h.owner, List.of("Once_Mixed")).size() == 1, "接取 Once_Mixed");
      expect(svc.accept(h.owner, "Daily_Stage_A"), "接取 Daily_Stage_A");
      svc.record(h.owner, "ev_day_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      svc.record(h.owner, "ev_mixed_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Once");

      // 用例 3：missionType=1 提交 DAY 任务与 DailyBox，均被拒绝
      DailyMissionSync.claimDailyMissions(
          h.context, h.session, svc, h.owner, 1, List.of("Daily_Stage_A", "DailyBox_1"));
      var wrongLane = drain(h.channel);
      expect(decodeCompleteIds(findPacket(wrongLane, 0x5584)).isEmpty(), "missionType=1 拒绝 DAY 与 DailyBox");
      expect(readGold(h.db, h.owner) == 100L && itemCount(h.db, h.owner, "Reward_Potion") == 0L,
          "missionType=1 不发金币与道具");
      expect(!isMissionClaimed(h.db, h.owner, "Daily_Stage_A"), "Daily_Stage_A 无回执");

      // 用例 4a：missionType=2 混合提交 Daily_Stage_A 与 Once_Mixed -> 仅 Daily_Stage_A 发奖
      DailyMissionSync.claimDailyMissions(
          h.context, h.session, svc, h.owner, 2, List.of("Once_Mixed", "Daily_Stage_A"));
      var dayGranted = drain(h.channel);
      expect(decodeCompleteIds(findPacket(dayGranted, 0x5584)).equals(List.of("Daily_Stage_A")),
          "missionType=2 混合批次仅放行 Daily_Stage_A");
      expect(readGold(h.db, h.owner) == 150L && isMissionClaimed(h.db, h.owner, "Daily_Stage_A"),
          "Daily_Stage_A 发放 50 金币并记录回执");
      expect(!isMissionClaimed(h.db, h.owner, "Once_Mixed"), "混合批次中 Once_Mixed 保持未领");

      // 用例 4b：活跃度已满 2 分后，missionType=1 仍拒绝 DailyBox_1，missionType=2 正常发放 DailyBox_1
      DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, 1, List.of("DailyBox_1"));
      var boxWrongLane = drain(h.channel);
      expect(decodeCompleteIds(findPacket(boxWrongLane, 0x5584)).isEmpty(), "活跃度达标后 missionType=1 仍拒 DailyBox_1");
      expect(readGold(h.db, h.owner) == 150L && itemCount(h.db, h.owner, "Reward_Potion") == 0L,
          "missionType=1 拒 DailyBox_1 无奖励");

      DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, 2, List.of("DailyBox_1"));
      var boxGranted = drain(h.channel);
      expect(decodeCompleteIds(findPacket(boxGranted, 0x5584)).equals(List.of("DailyBox_1")),
          "missionType=2 正常发放 DailyBox_1");
      expect(readGold(h.db, h.owner) == 175L && itemCount(h.db, h.owner, "Reward_Potion") == 1L,
          "DailyBox_1 发放 25 金币与 1 个药水");
    }
  }

  private static void verifyInvalidMissionTypesRejected() throws Exception {
    try (var h = createHarness("daily-lane-invalid-")) {
      var svc = new DailyMissionService(h.db, h.rules, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
      expect(svc.acceptOnce(h.owner, List.of("Once_Test")).size() == 1, "接取 Once_Test");
      expect(svc.accept(h.owner, "Daily_Stage_A"), "接取 Daily_Stage_A");
      expect(svc.accept(h.owner, "Daily_Enhance_B"), "接取 Daily_Enhance_B");
      svc.record(h.owner, "ev_inv_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Once");
      svc.record(h.owner, "ev_inv_2", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      svc.record(h.owner, "ev_inv_3", DailyMissionRules.Event.ATTEMPT_ENHANCE, "*");
      expect(svc.claim(h.owner, "Daily_Stage_A").granted(), "先领 Daily_Stage_A 解锁 DailyBox_1");
      long goldBaseline = readGold(h.db, h.owner);
      expect(goldBaseline == 150L, "基准金币为 150");

      // 用例 5：非法 missionType=0 与 missionType=3 提交任意就绪任务均被拒绝
      var batch = List.of("Once_Test", "Daily_Enhance_B", "DailyBox_1");
      for (int invalidType : List.of(0, 3)) {
        DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, invalidType, batch);
        var reply = drain(h.channel);
        expect(decodeCompleteIds(findPacket(reply, 0x5584)).isEmpty(), "非法 missionType=" + invalidType + " 拒绝全部");
        expect(findPacket(reply, 0x0069) != null, "非法 missionType=" + invalidType + " 仍返回 0x0069");
        expect(readGold(h.db, h.owner) == goldBaseline && itemCount(h.db, h.owner, "Reward_Potion") == 0L,
            "非法 missionType=" + invalidType + " 不发金币与道具");
        expect(!isMissionClaimed(h.db, h.owner, "Once_Test") && !isMissionClaimed(h.db, h.owner, "Daily_Enhance_B"),
            "非法 missionType=" + invalidType + " 不写任务回执");
        expect(dailyBoxReceiptCount(h.db, h.owner, "DailyBox_1", svc.currentDay().toString()) == 0,
            "非法 missionType=" + invalidType + " 不写宝箱回执");
      }
    }
  }

  private static Harness createHarness(String prefix) throws Exception {
    Path home = Files.createTempDirectory(prefix);
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    try {
      var rules = writeFixture(home);
      Path dbFile = home.resolve("fixture.db");
      System.setProperty("jfzr.db.path", dbFile.toString());
      System.setProperty("jfzr.resource.root", home.toAbsolutePath().toString());
      var config = ServerConfig.load();
      var db = new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
      db.applySchema();
      installInventorySchema(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      var context = ctor.newInstance(config, db);
      var channel = new EmbeddedChannel();
      var session = new Session(prefix + "sess", channel, Stage.GAME);
      long acctId = context.accounts().findOrCreate("lane_guard_user", "").id();
      session.account("lane_guard_user");
      session.accountId(acctId);
      var role = context.characters().create(acctId, 0, "LaneGuardHero", 1);
      try (var conn = db.open(); var st = conn.prepareStatement("UPDATE game_character SET level=70,gold=100 WHERE id=?")) {
        st.setLong(1, role.id());
        st.executeUpdate();
      }
      session.selectCharacter(role);
      session.playerSerial(Math.toIntExact(role.id()));
      return new Harness(home, db, context, channel, session, role.id(), rules);
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resource.root", prevRes);
    }
  }

  private static void installInventorySchema(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES('CONSUME',1,'SHARED')");
      sql.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
          + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,"
          + "ItemLevel INTEGER DEFAULT 1,EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
          + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value REAL DEFAULT 0)");
      sql.execute("INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability)"
          + " VALUES(1,'Reward_Potion','CONSUME',99,0,'NORMAL',0)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
          + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
          + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
          + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,"
          + "name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,"
          + "equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,attack_power REAL,"
          + "uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,"
          + "kind TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
          + "PRIMARY KEY(instance_id,kind,status_key))");
      Phase4FeatureSchema.apply(conn);
    }
  }

  private static DailyMissionRules writeFixture(Path home) throws Exception {
    Path dir = home.resolve("Common/Database/DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("DailyTodoInfo.xml"), """
        <allm><DailyTodoInfo>
          <item><Id value="Once_Test"/><MissionType value="ONCE"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Once"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="77"/></CompleteReward>
          </item>
          <item><Id value="Once_Mixed"/><MissionType value="ONCE"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_Once"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="88"/></CompleteReward>
          </item>
          <item><Id value="Daily_Stage_A"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_A"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
          <item><Id value="Daily_Enhance_B"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><AttemptEnhanceCount value="1"/></CompleteCondition>
            <CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="3"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(dir.resolve("DailyTodoSupportInfo.xml"), """
        <allm><DailyTodoSupportInfo>
          <MaxUserResetCount value="1"/>
          <DailyRewards>
            <item><Id value="DailyBox_1"/><RequiredPoint value="2"/>
              <CompleteReward><Gold value="25"/><ItemsToGive><item><key value="Reward_Potion"/><value value="1"/></item></ItemsToGive></CompleteReward>
            </item>
          </DailyRewards>
        </DailyTodoSupportInfo></allm>
        """);
    return DailyMissionRules.load(home);
  }

  private static Packet buildClaimPacket(int missionType, List<String> ids) {
    var writer = new PacketWriter().u32(missionType).fieldTag("CompleteIds").u16(14652).u32(ids.size());
    for (String id : ids) {
      writer.bytes(RoleListBuilder.wstr(id));
    }
    return checkedEnvelope(0xD3DA, writer.toByteArray());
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
      for (int i = 0; i < 8; i++) {
        check = ((check << 1) ^ ((check & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    body.put((byte) (check >>> 8)).put((byte) check);
    return new Packet(opcode, body.array());
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var out = new ArrayList<Packet>();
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

  private static List<String> decodeCompleteIds(Packet pkt) {
    expect(pkt != null && pkt.opcode() == 0x5584, "0x5584 回包存在");
    var reader = new PacketReader(pkt.body());
    expect(reader.u16() == fieldHash("CompleteIds") && reader.u16() == 14652, "CompleteIds 字段头");
    int size = (int) reader.u32();
    var ids = new ArrayList<String>(size);
    for (int i = 0; i < size; i++) {
      ids.add(QuestCodec.readString(reader));
    }
    expect(reader.u16() == fieldHash("CompletedTime") && reader.u16() == 30425, "CompletedTime 字段头");
    reader.u64();
    expect(reader.remaining() == 0, "0x5584 长度精确匹配");
    return ids;
  }

  private static int fieldHash(String name) {
    return new PacketReader(new PacketWriter().fieldTag(name).toByteArray()).u16();
  }

  private static Packet findPacket(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElse(null);
  }

  private static long readGold(Database db, long owner) throws Exception {
    try (var conn = db.open(); var st = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      st.setLong(1, owner);
      try (var rs = st.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static long itemCount(Database db, long owner, String itemId) throws Exception {
    try (var conn = db.open()) {
      return RewardInventory.count(conn, owner, itemId);
    }
  }

  private static boolean isMissionClaimed(Database db, long owner, String missionId) throws Exception {
    try (var conn = db.open();
        var st = conn.prepareStatement(
            "SELECT 1 FROM p4_daily_mission WHERE owner=? AND mission=? AND claimed_at IS NOT NULL")) {
      st.setLong(1, owner);
      st.setString(2, missionId);
      try (var rs = st.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int dailyBoxReceiptCount(Database db, long owner, String boxId, String day) throws Exception {
    try (var conn = db.open()) {
      return DailyGrants.countPrefix(conn, owner, "DAILY_BOX:" + boxId, day);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void expect(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Failed assertion: " + label);
    }
  }

  private static void removeDir(Path dir) throws Exception {
    try (var walk = Files.walk(dir)) {
      for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
