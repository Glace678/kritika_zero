// 【职责】验证 0xD3DA 日常活跃宝箱领奖路由、重复回写抑制、注入时钟传播与背包满回滚。
// 【上下游】在隔离 SQLite 与合成 DailyTodo XML 上驱动 DailyMissionService、DailyMissionSync 与 EmbeddedChannel。
// 【线程模型与不变量】单线程顺序执行；未达阈值、重复领取与背包满不得发奖或写入 0x5584 完成列表。
// 【修改后的验证入口】编译后运行 java org.jfzr.feature.DailyBoxWireClaimRegression。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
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
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class DailyBoxWireClaimRegression {
  private static final Instant FIXED_NOW = Instant.parse("2026-12-23T22:05:00Z");

  private record CompleteReply(List<String> ids, long completedMicros) {}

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

  private DailyBoxWireClaimRegression() {}

  public static void main(String[] args) throws Exception {
    verifyFixedClockAndGuards();
    verifyWireTryHandleAndFullBagRollback();
    System.out.println("PASS DailyBoxWireClaimRegression: daily box 0xD3DA, clock, idempotency, full-bag rollback");
  }

  private static void verifyFixedClockAndGuards() throws Exception {
    try (var h = createHarness("daily-box-clock-")) {
      var svc = new DailyMissionService(h.db, h.rules, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
      expect(svc.isDailyBox("DailyBox_1") && svc.isDailyBox("DailyBox_2"), "isDailyBox matches configured boxes");
      expect(!svc.isDailyBox("Daily_Stage_A") && !svc.isDailyBox(null) && !svc.isDailyBox("Missing"),
          "isDailyBox rejects non-box and null");
      expect(svc.now().equals(FIXED_NOW), "service now matches injected clock");

      long expectedMicros = RoleProtocolDefaults.micros(LocalDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));

      // 1) Threshold unmet -> rejected, empty 0x5584, no gold/item delta
      DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, 2, List.of("DailyBox_1"));
      var unmet = drain(h.channel);
      var unmetComplete = decodeComplete(findPacket(unmet, 0x5584));
      expect(unmetComplete.ids().isEmpty() && unmetComplete.completedMicros() == expectedMicros,
          "unmet 0x5584 empty with injected clock");
      expect(countPackets(unmet, 60812) == 0 && findPacket(unmet, 0x0069) != null, "unmet no item, has 0x0069");
      expect(readGold(h.db, h.owner) == 100L && itemCount(h.db, h.owner, "Reward_Potion") == 0L,
          "unmet no wallet or item change");

      // Earn 2 points via Daily_Stage_A (50g -> 150g)
      expect(svc.accept(h.owner, "Daily_Stage_A"), "accept Daily_Stage_A");
      svc.record(h.owner, "ev_clock_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      expect(svc.claim(h.owner, "Daily_Stage_A").granted(), "claim Daily_Stage_A");

      // 2) missionType == 1 must still reject daily box IDs
      DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, 1, List.of("DailyBox_1"));
      var wrongLane = drain(h.channel);
      expect(decodeComplete(findPacket(wrongLane, 0x5584)).ids().isEmpty(), "missionType 1 skips daily box");
      expect(readGold(h.db, h.owner) == 150L && itemCount(h.db, h.owner, "Reward_Potion") == 0L,
          "missionType 1 grants nothing");

      // 3) Threshold met, missionType == 2 -> grants box, 0x5584 has DailyBox_1 & injected clock, pushes 0x0069
      DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, 2, List.of("DailyBox_1"));
      var claimed = drain(h.channel);
      var claimedReply = decodeComplete(findPacket(claimed, 0x5584));
      expect(claimedReply.ids().equals(List.of("DailyBox_1")), "0x5584 contains DailyBox_1");
      expect(claimedReply.completedMicros() == expectedMicros, "0x5584 timestamp matches injected clock");
      expect(countPackets(claimed, 60812) == 1 && findPacket(claimed, 0x0069) != null,
          "reward item packet and 0x0069 pushed");
      expect(readGold(h.db, h.owner) == 175L && itemCount(h.db, h.owner, "Reward_Potion") == 1L,
          "DailyBox_1 gold and potion granted");

      // 4) Duplicate claim -> 0x5584 empty, no reward packets, no additional grant
      DailyMissionSync.claimDailyMissions(h.context, h.session, svc, h.owner, 2, List.of("DailyBox_1"));
      var dup = drain(h.channel);
      var dupReply = decodeComplete(findPacket(dup, 0x5584));
      expect(dupReply.ids().isEmpty() && dupReply.completedMicros() == expectedMicros,
          "duplicate 0x5584 empty with injected clock");
      expect(countPackets(dup, 60812) == 0 && findPacket(dup, 0x0069) != null, "duplicate no item push");
      expect(readGold(h.db, h.owner) == 175L && itemCount(h.db, h.owner, "Reward_Potion") == 1L,
          "duplicate no extra gold or item");
    }
  }

  private static void verifyWireTryHandleAndFullBagRollback() throws Exception {
    try (var h = createHarness("daily-box-wire-")) {
      var svc = new DailyMissionService(h.db, h.rules, Clock.systemUTC());

      // 1) Unmet via 0xD3DA tryHandle
      expect(DailyMissionSync.tryHandle(h.context, h.session, buildClaimPacket(2, List.of("DailyBox_1"))),
          "tryHandle handles 0xD3DA");
      var unmet = drain(h.channel);
      expect(decodeComplete(findPacket(unmet, 0x5584)).ids().isEmpty(), "wire unmet 0x5584 empty");
      expect(readGold(h.db, h.owner) == 100L && itemCount(h.db, h.owner, "Reward_Potion") == 0L,
          "wire unmet no grant");

      // Earn 2 points -> claim DailyBox_1 via 0xD3DA tryHandle
      expect(svc.accept(h.owner, "Daily_Stage_A"), "wire accept Daily_Stage_A");
      svc.record(h.owner, "ev_wire_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      expect(svc.claim(h.owner, "Daily_Stage_A").granted(), "wire claim Daily_Stage_A");

      expect(DailyMissionSync.tryHandle(h.context, h.session, buildClaimPacket(2, List.of("DailyBox_1"))),
          "tryHandle claims DailyBox_1");
      var claimed = drain(h.channel);
      expect(decodeComplete(findPacket(claimed, 0x5584)).ids().equals(List.of("DailyBox_1")),
          "wire 0x5584 includes DailyBox_1");
      expect(countPackets(claimed, 60812) == 1 && findPacket(claimed, 0x0069) != null,
          "wire claim pushes item and 0x0069");
      expect(readGold(h.db, h.owner) == 175L && itemCount(h.db, h.owner, "Reward_Potion") == 1L,
          "wire claim updates gold and bag");

      // Duplicate via 0xD3DA tryHandle
      expect(DailyMissionSync.tryHandle(h.context, h.session, buildClaimPacket(2, List.of("DailyBox_1"))),
          "tryHandle handles duplicate 0xD3DA");
      var dup = drain(h.channel);
      expect(decodeComplete(findPacket(dup, 0x5584)).ids().isEmpty() && countPackets(dup, 60812) == 0,
          "wire duplicate returns empty 0x5584 and no reward");
      expect(readGold(h.db, h.owner) == 175L && itemCount(h.db, h.owner, "Reward_Potion") == 1L,
          "wire duplicate no extra grant");

      // Earn +3 points (total 5) to unlock DailyBox_2 (60g + 2x Reward_Potion), then force RewardInventory.Full
      expect(svc.accept(h.owner, "Daily_Enhance_B"), "wire accept Daily_Enhance_B");
      svc.record(h.owner, "ev_wire_2", DailyMissionRules.Event.ATTEMPT_ENHANCE, "*");
      expect(svc.claim(h.owner, "Daily_Enhance_B").granted(), "wire claim Daily_Enhance_B");
      try (var conn = h.db.open(); var sql = conn.createStatement()) {
        sql.execute("UPDATE ItemInfo SET MaxPossessionLimit=1 WHERE Id='Reward_Potion'");
      }

      expect(DailyMissionSync.tryHandle(h.context, h.session, buildClaimPacket(2, List.of("DailyBox_2"))),
          "tryHandle handles full-bag 0xD3DA");
      var full = drain(h.channel);
      expect(decodeComplete(findPacket(full, 0x5584)).ids().isEmpty() && countPackets(full, 60812) == 0,
          "full-bag 0x5584 excludes DailyBox_2");
      expect(readGold(h.db, h.owner) == 205L && itemCount(h.db, h.owner, "Reward_Potion") == 1L,
          "full-bag rolls back gold and items");
      try (var conn = h.db.open()) {
        expect(DailyGrants.countPrefix(conn, h.owner, "DAILY_BOX:DailyBox_2", svc.currentDay().toString()) == 0,
            "full-bag writes no DailyBox_2 receipt");
      }

      // Lift limit and retry DailyBox_2 -> succeeds cleanly
      try (var conn = h.db.open(); var sql = conn.createStatement()) {
        sql.execute("UPDATE ItemInfo SET MaxPossessionLimit=99 WHERE Id='Reward_Potion'");
      }
      expect(DailyMissionSync.tryHandle(h.context, h.session, buildClaimPacket(2, List.of("DailyBox_2"))),
          "tryHandle succeeds after bag space freed");
      var retry = drain(h.channel);
      expect(decodeComplete(findPacket(retry, 0x5584)).ids().equals(List.of("DailyBox_2")),
          "retry 0x5584 includes DailyBox_2");
      expect(readGold(h.db, h.owner) == 265L && itemCount(h.db, h.owner, "Reward_Potion") == 3L,
          "retry grants DailyBox_2 gold and items");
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
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      var context = ctor.newInstance(config, db);
      var channel = new EmbeddedChannel();
      var session = new Session(prefix + "sess", channel, Stage.GAME);
      long acctId = context.accounts().findOrCreate("daily_box_user", "").id();
      session.account("daily_box_user");
      session.accountId(acctId);
      var role = context.characters().create(acctId, 0, "DailyBoxHero", 1);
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

  private static DailyMissionRules writeFixture(Path home) throws Exception {
    Path dir = home.resolve("Common/Database/DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("DailyTodoInfo.xml"), """
        <allm><DailyTodoInfo>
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
            <item><Id value="DailyBox_2"/><RequiredPoint value="5"/>
              <CompleteReward><Gold value="60"/><ItemsToGive><item><key value="Reward_Potion"/><value value="2"/></item></ItemsToGive></CompleteReward>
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

  private static CompleteReply decodeComplete(Packet pkt) {
    expect(pkt != null && pkt.opcode() == 0x5584, "0x5584 packet present");
    var reader = new PacketReader(pkt.body());
    expect(reader.u16() == fieldHash("CompleteIds") && reader.u16() == 14652, "CompleteIds header");
    int size = (int) reader.u32();
    var ids = new ArrayList<String>(size);
    for (int i = 0; i < size; i++) {
      ids.add(QuestCodec.readString(reader));
    }
    expect(reader.u16() == fieldHash("CompletedTime") && reader.u16() == 30425, "CompletedTime header");
    long micros = reader.u64();
    expect(reader.remaining() == 0, "0x5584 exact length");
    return new CompleteReply(ids, micros);
  }

  private static int fieldHash(String name) {
    return new PacketReader(new PacketWriter().fieldTag(name).toByteArray()).u16();
  }

  private static Packet findPacket(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElse(null);
  }

  private static long countPackets(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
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
