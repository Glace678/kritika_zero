// 【模块职责】验证 SkillBlessings.paid() 在过期边界竞态、冷却缩减合法重施与非祝福施法下的完整生命周期。
// 【上游入口与下游输出】在临时目录构造自包含 SQLite/XML/SDB 夹具，驱动 EmbeddedChannel 核验 0xBB4E、0x77F7 与 0x221A。
// 【线程模型与不变量】单线程显式推进 EmbeddedChannel 调度队列；任意时刻最多单层祝福生效，不叠层且旧定时器不误清。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时隔离夹具，不依赖外部资产或真实玩家库；改动 SkillBlessings 后直接运行本类验证。
package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.SkillBlessingBook;
import org.jfzr.combat.SkillBlessings;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L129SkillBlessingsLifecycleTest {
  private static final int OP_ATTACH = 0xBB4E;
  private static final int OP_DETACH = 0x77F7;
  private static final int OP_STATUS = 8730;
  private static final String SKILL = "MoltenCore";
  private static final String NON_BLESSING = "HandShot";
  private static final String BUFF = "Buff_MoltenCore";
  private static final String ACTION = "Act_MoltenCore";
  private static final String DELTA = "Delta_MoltenCore";
  private static final String STAGE = "Ep01Stage01";
  private static final String FIRE = "ElementalEnchantFireLevel";
  private static final String CRIT = "CriticalDamageRatePlusToMonster";
  private static final double BASE_FIRE = 10.0;
  private static final double BASE_CRIT = 0.5;
  private static final double DELTA_FIRE = 40.0;
  private static final double DELTA_CRIT = 0.25;
  private static final double DELAY_SEC = 0.03;
  private static final double DURATION_SEC = 0.16;
  private static final long DELAY_NS = (long) Math.ceil(DELAY_SEC * 1e9);
  private static final long DURATION_NS = (long) Math.ceil(DURATION_SEC * 1e9);

  private record Harness(
      Path root, Database db, SkillBlessingBook book, EmbeddedChannel channel,
      Session actor, SkillBlessings blessings, List<Packet> sent) implements AutoCloseable {
    @Override
    public void close() throws Exception {
      channel.finishAndReleaseAll();
      db.close();
      try (var walk = Files.walk(root)) {
        walk.sorted(Comparator.reverseOrder()).forEach(path -> {
          try {
            Files.deleteIfExists(path);
          } catch (Exception ignored) {
            throw new IllegalStateException("清理临时夹具失败: " + path, ignored);
          }
        });
      }
    }
  }

  public static void main(String[] args) throws Exception {
    testExpiredBoundaryRaceRefreshesCleanly();
    testUnexpiredRecastCancelsOldTimerWithoutDoubleStack();
    testNonBlessingCastDoesNotClearActiveBlessing();
    testPendingUnappliedBlessingReplacedWithoutSpuriousDetach();
    System.out.println("L129_SKILL_BLESSINGS_LIFECYCLE PASS");
  }

  private static void testExpiredBoundaryRaceRefreshesCleanly() throws Exception {
    try (var h = buildHarness()) {
      var contact = new SkillCast.Contact(1.0, "FIRE", "MAGIC", SKILL, 1L, 1);
      long t1 = System.nanoTime();
      h.blessings().paid(h.db(), h.root(), h.actor(), contact, h.book(), t1, h.sent()::add);
      sleepUntil(t1 + DELAY_NS + 15_000_000L);
      pump(h.channel());
      require(opcodes(h.sent()).equals(List.of(OP_ATTACH, OP_STATUS)), "首次施法应激活祝福");
      int firstBuffSerial = readIntLE(h.sent().get(0).body(), 0);
      assertBoostedPanel(h, System.nanoTime());

      // 等待旧祝福超过 end，但故意不推进事件循环，模拟 Netty 定时 tick() 尚未执行。
      sleepUntil(t1 + DELAY_NS + DURATION_NS + 20_000_000L);
      assertBasePanel(h, System.nanoTime());
      require(h.sent().size() == 2, "未执行 tick() 前不应提前发出 0x77F7");

      h.sent().clear();
      long t2 = System.nanoTime();
      h.blessings().paid(h.db(), h.root(), h.actor(), contact, h.book(), t2, h.sent()::add);
      require(opcodes(h.sent()).equals(List.of(OP_DETACH, OP_STATUS)), "过期重施应同步清理旧祝福");
      require(readIntLE(h.sent().get(0).body(), 4) == firstBuffSerial, "解除包应指向旧祝福序号");
      assertStatusBundle(h.sent().get(1), BASE_FIRE, BASE_CRIT);

      // 旧定时器已被取消，立即推进不应干扰新挂起的祝福。
      h.sent().clear();
      pump(h.channel());
      require(h.sent().isEmpty(), "新祝福延迟期内不应提前触发或误清");

      sleepUntil(t2 + DELAY_NS + 15_000_000L);
      pump(h.channel());
      require(opcodes(h.sent()).equals(List.of(OP_ATTACH, OP_STATUS)), "新祝福应正常挂载生效");
      int secondBuffSerial = readIntLE(h.sent().get(0).body(), 0);
      require(secondBuffSerial != firstBuffSerial, "新祝福应分配新序号");
      assertBoostedPanel(h, System.nanoTime());

      h.sent().clear();
      sleepUntil(t2 + DELAY_NS + DURATION_NS + 20_000_000L);
      pump(h.channel());
      require(opcodes(h.sent()).equals(List.of(OP_DETACH, OP_STATUS)), "新祝福应在新 end 正常到期");
      require(readIntLE(h.sent().get(0).body(), 4) == secondBuffSerial, "到期解除应指向新祝福序号");
      assertBasePanel(h, System.nanoTime());
    }
  }

  private static void testUnexpiredRecastCancelsOldTimerWithoutDoubleStack() throws Exception {
    try (var h = buildHarness()) {
      var contact = new SkillCast.Contact(1.0, "FIRE", "MAGIC", SKILL, 2L, 1);
      long t1 = System.nanoTime();
      h.blessings().paid(h.db(), h.root(), h.actor(), contact, h.book(), t1, h.sent()::add);
      sleepUntil(t1 + DELAY_NS + 15_000_000L);
      pump(h.channel());
      int firstBuffSerial = readIntLE(h.sent().get(0).body(), 0);
      assertBoostedPanel(h, System.nanoTime());

      // 在旧祝福仍有效期间模拟冷却缩减后的合法重施刷新。
      sleepUntil(t1 + DELAY_NS + 70_000_000L);
      h.sent().clear();
      long t2 = System.nanoTime();
      require(t2 < t1 + DELAY_NS + DURATION_NS, "重施必须发生在旧祝福到期之前");
      h.blessings().paid(h.db(), h.root(), h.actor(), contact, h.book(), t2, h.sent()::add);
      require(opcodes(h.sent()).equals(List.of(OP_DETACH, OP_STATUS)), "未到期重施应先解除旧祝福");
      require(readIntLE(h.sent().get(0).body(), 4) == firstBuffSerial, "应解除旧祝福图标");
      assertBasePanel(h, System.nanoTime());

      h.sent().clear();
      sleepUntil(t2 + DELAY_NS + 15_000_000L);
      pump(h.channel());
      require(opcodes(h.sent()).equals(List.of(OP_ATTACH, OP_STATUS)), "重施新祝福应按单层生效");
      int secondBuffSerial = readIntLE(h.sent().get(0).body(), 0);
      require(secondBuffSerial != firstBuffSerial, "刷新后祝福序号应递增");
      assertStatusBundle(h.sent().get(1), BASE_FIRE + DELTA_FIRE, BASE_CRIT + DELTA_CRIT);
      assertBoostedPanel(h, System.nanoTime());

      // 跨过旧 end1 但仍在 t2 的新有效期之内，验证旧定时器不会误拆新祝福。
      h.sent().clear();
      sleepUntil(t1 + DELAY_NS + DURATION_NS + 20_000_000L);
      pump(h.channel());
      require(h.sent().isEmpty(), "旧祝福到期点不得误解除已刷新的新祝福");
      assertBoostedPanel(h, System.nanoTime());

      sleepUntil(t2 + DELAY_NS + DURATION_NS + 20_000_000L);
      pump(h.channel());
      require(opcodes(h.sent()).equals(List.of(OP_DETACH, OP_STATUS)), "新祝福应在新 end2 正常解除");
      require(readIntLE(h.sent().get(0).body(), 4) == secondBuffSerial, "最终解除应匹配新祝福");
      assertBasePanel(h, System.nanoTime());
    }
  }

  private static void testNonBlessingCastDoesNotClearActiveBlessing() throws Exception {
    try (var h = buildHarness()) {
      var blessing = new SkillCast.Contact(1.0, "FIRE", "MAGIC", SKILL, 3L, 1);
      var normal = new SkillCast.Contact(1.0, "", "PHYSICAL", NON_BLESSING, 4L, 1);
      long t1 = System.nanoTime();
      h.blessings().paid(h.db(), h.root(), h.actor(), blessing, h.book(), t1, h.sent()::add);
      sleepUntil(t1 + DELAY_NS + 15_000_000L);
      pump(h.channel());
      require(opcodes(h.sent()).equals(List.of(OP_ATTACH, OP_STATUS)), "初始祝福应生效");
      assertBoostedPanel(h, System.nanoTime());

      h.sent().clear();
      h.blessings().paid(h.db(), h.root(), h.actor(), normal, h.book(), System.nanoTime(), h.sent()::add);
      require(h.sent().isEmpty(), "非祝福技能不得清除当前生效祝福");
      assertBoostedPanel(h, System.nanoTime());

      sleepUntil(t1 + DELAY_NS + DURATION_NS + 20_000_000L);
      pump(h.channel());
      require(opcodes(h.sent()).equals(List.of(OP_DETACH, OP_STATUS)), "原祝福应在原定 end 自然到期");
      assertBasePanel(h, System.nanoTime());
    }
  }

  private static void testPendingUnappliedBlessingReplacedWithoutSpuriousDetach() throws Exception {
    try (var h = buildHarness()) {
      var contact = new SkillCast.Contact(1.0, "FIRE", "MAGIC", SKILL, 5L, 1);
      long t1 = System.nanoTime();
      h.blessings().paid(h.db(), h.root(), h.actor(), contact, h.book(), t1, h.sent()::add);
      long t2 = System.nanoTime();
      h.blessings().paid(h.db(), h.root(), h.actor(), contact, h.book(), t2, h.sent()::add);
      require(h.sent().isEmpty(), "未生效旧祝福被替换时不应发出 0x77F7 解除包");

      sleepUntil(t2 + DELAY_NS + 15_000_000L);
      pump(h.channel());
      require(opcodes(h.sent()).equals(List.of(OP_ATTACH, OP_STATUS)), "替换后应仅激活一次新祝福");
      assertBoostedPanel(h, System.nanoTime());
    }
  }

  private static Harness buildHarness() throws Exception {
    Path root = Files.createTempDirectory("l129-skill-blessings-");
    Path dbFile = root.resolve("test-blessing.db");
    writeXmlFixtures(root.resolve("Common/Database"));
    writeSdbFixtures(root.resolve("Common/Database/Sdb"));
    var db = new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
    seedDatabase(db);
    var book = SkillBlessingBook.load(db, root);
    var channel = new EmbeddedChannel();
    var actor = new Session("l129-actor", channel, Stage.GAME);
    actor.account("l129-owner");
    actor.accountId(1);
    actor.characterId(1);
    actor.playerSerial(31001);
    actor.currentStage(STAGE);
    actor.dungeonRunId(UUID.randomUUID().toString());
    actor.dungeonDifficulty(0);
    actor.actorStatusValues(Map.of(FIRE, BASE_FIRE, CRIT, BASE_CRIT));
    actor.combatPlayerHp(1000.0);
    var blessings = new SkillBlessings(actor.stageRoom().combat(), actor);
    return new Harness(root, db, book, channel, actor, blessings, new ArrayList<>());
  }

  private static void seedDatabase(Database db) throws Exception {
    String[] ddl = {
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, class_id INTEGER, level INTEGER, delete_at TEXT)",
        "CREATE TABLE character_skill(character_id INTEGER, skill_id TEXT, level INTEGER)",
        "CREATE TABLE StageInfo(Id TEXT, StageType TEXT, IsPractice TEXT, Practice_Enable TEXT)",
        "CREATE TABLE ClassInfo(Id TEXT, ClassType TEXT, ActionListId TEXT)",
        "CREATE TABLE Skill(Id TEXT, src_file TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, ActionListInfo_StartActionId TEXT, ActionListInfo_ActionIdList TEXT, SkillType TEXT, SkillDetailInfo_MinLevelToLearn TEXT, SkillDetailInfo_LearnInterval TEXT, SkillDetailInfo_MaxLevel TEXT, SkillActivateCondition_ScriptFuncName TEXT, SkillActivateCondition_Enable TEXT)",
        "CREATE TABLE ActionInfo(row_id INTEGER, src_file TEXT, Id TEXT, PlayTime TEXT, ActionType TEXT, SpeedDependency TEXT)",
        "CREATE TABLE AddBuffInfo(row_id INTEGER, _parent_row_id INTEGER, _parent_table TEXT, _parent_type TEXT, src_file TEXT, BuffId TEXT, ConditionFunc TEXT, Level TEXT, Probability TEXT, StartTime TEXT, Duration TEXT)",
        "CREATE TABLE Buff(Id TEXT, _parent_table TEXT, src_file TEXT, IconPath TEXT, Name TEXT, StatusDeltaInfoId TEXT, BuffType TEXT, StateId TEXT, GlobalBuffType TEXT, MaxDuplicationCount TEXT, Category TEXT, RemoveWhenDie TEXT, ShowUi TEXT, AddType TEXT)",
        "CREATE TABLE StatusDeltaInfo(Id TEXT, src_file TEXT, StatusDeltaType TEXT, NumberParams_key TEXT, NumberParams_value TEXT)"
    };
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String stmt : ddl) {
        sql.execute(stmt);
      }
      insertSeedRows(sql);
    }
  }

  private static void insertSeedRows(java.sql.Statement sql) throws Exception {
    sql.execute("INSERT INTO account VALUES(1,'l129-owner')");
    sql.execute("INSERT INTO game_character VALUES(1,1,4,70,NULL)");
    sql.execute("INSERT INTO character_skill VALUES(1,'" + SKILL + "',1)");
    sql.execute("INSERT INTO character_skill VALUES(1,'" + NON_BLESSING + "',1)");
    sql.execute("INSERT INTO StageInfo VALUES('" + STAGE + "','STAGE','false','false')");
    sql.execute("INSERT INTO ClassInfo VALUES('GIGONGSA','4','GIGONGSA_ACT')");
    sql.execute("INSERT INTO Skill VALUES('" + SKILL + "','Skill/SyntheticSkill.xml','GIGONGSA',"
        + "'GIGONGSA','" + ACTION + "','" + ACTION + "','ACTIVE','15','2','10',NULL,'false')");
    sql.execute("INSERT INTO ActionInfo VALUES(1,'Action/Synthetic.xml','" + ACTION
        + "','1.0','ALL','ATTACK_SPEED')");
    sql.execute("INSERT INTO AddBuffInfo VALUES(10,1,'ActionInfo','Apple::Sdb::ActionInfo',"
        + "'Action/Synthetic.xml','" + BUFF + "','AddBuffLevel_1',NULL,'1','" + DELAY_SEC + "','"
        + DURATION_SEC + "')");
    sql.execute("INSERT INTO Buff VALUES('" + BUFF + "',NULL,'Buff/SyntheticBuff.xml','Icon_MC',"
        + "'LOC_BUFF_MC','" + DELTA + "','BLESS','Dummy','NONE','1','" + BUFF + "','true','true',NULL)");
    sql.execute("INSERT INTO StatusDeltaInfo VALUES('" + DELTA + "','StatusDeltaInfo.xml','ADD','"
        + FIRE + "','" + (int) DELTA_FIRE + "')");
  }

  private static void writeXmlFixtures(Path dbDir) throws Exception {
    Files.createDirectories(dbDir.resolve("Skill"));
    Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(dbDir.resolve("Skill/SyntheticSkill.xml"), """
        <Root><Skills><item type="Apple::Sdb::Skill">
          <Id value="MoltenCore"/><SkillType value="ACTIVE"/><OwnerClassType value="GIGONGSA"/>
          <UsableClassTypeList><item value="GIGONGSA"/></UsableClassTypeList>
          <SkillDetailInfo><MaxLevel value="10"/><LearnInterval value="2"/><MinLevelToLearn value="15"/></SkillDetailInfo>
          <ActionListInfo><StartActionId value="Act_MoltenCore"/>
            <ActionIdList><item value="Act_MoltenCore"/></ActionIdList>
          </ActionListInfo>
        </item></Skills></Root>
        """);
    Files.writeString(dbDir.resolve("Buff/SyntheticBuff.xml"), """
        <Root><Buffs><item type="Apple::Sdb::Buff">
          <Id value="Buff_MoltenCore"/><Name value="LOC_BUFF_MC"/><Category value="Buff_MoltenCore"/>
          <IconPath value="Icon_MC"/><BuffType value="BLESS"/><GlobalBuffType value="NONE"/>
          <StateId value="Dummy"/><RemoveWhenDie value="true"/><ShowUi value="true"/>
          <MaxDuplicationCount value="1"/><StatusDeltaInfoId value="Delta_MoltenCore"/>
          <Levels><item><Level value="1"/><OverrideActionId value="Act_MoltenCore"/>
            <SuccessRate value="1"/><Duration value="%s"/><Params/>
          </item></Levels>
        </item></Buffs></Root>
        """.formatted(DURATION_SEC));
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), """
        <Root><StatusDeltaInfo><item type="Apple::Sdb::StatusDeltaInfo">
          <Id value="Delta_MoltenCore"/><StatusDeltaType value="ADD"/><StringParams/>
          <NumberParams>
            <item><key value="ElementalEnchantFireLevel"/><value value="40"/></item>
            <item><key value="CriticalDamageRatePlusToMonster"/><value value="0.25"/></item>
          </NumberParams>
        </item></StatusDeltaInfo></Root>
        """);
  }

  private static void writeSdbFixtures(Path sdbDir) throws Exception {
    Files.createDirectories(sdbDir);
    writeSdbTable(sdbDir, "SkillList", SKILL, encodeSkillBlob());
    writeSdbTable(sdbDir, "ActionList", "GIGONGSA_ACT" + ACTION, encodeActionBlob());
    writeSdbTable(sdbDir, "BuffList", BUFF, encodeBuffBlob());
    writeSdbTable(sdbDir, "StatusDeltaInfo", DELTA, encodeDeltaBlob());
  }

  private static void writeSdbTable(Path dir, String table, String key, byte[] blob) throws Exception {
    Path file = dir.resolve(table + ".db");
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file);
        var st = conn.createStatement()) {
      st.execute("PRAGMA journal_mode=DELETE");
      st.execute("CREATE TABLE " + table + "(Hash INTEGER, SerializedBinary BLOB)");
      try (var ps = conn.prepareStatement("INSERT INTO " + table + " VALUES(?,?)")) {
        ps.setInt(1, ItemHash.of(key));
        ps.setBytes(2, blob);
        ps.executeUpdate();
      }
    }
  }

  private static byte[] encodeSkillBlob() {
    var buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    putWide(buf, SKILL);
    putWide(buf, ACTION);
    buf.putInt(1);
    putWide(buf, ACTION);
    putWide(buf, "CLASS");
    putWide(buf, "GIGONGSA");
    buf.putInt(1);
    putWide(buf, "GIGONGSA");
    return buf.array();
  }

  private static byte[] encodeActionBlob() {
    var buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    putWide(buf, ACTION);
    putWide(buf, "ALL");
    putWide(buf, "ATTACK_SPEED");
    buf.putInt(1);
    putWide(buf, BUFF);
    putWide(buf, "AddBuffLevel_1");
    buf.putFloat((float) DELAY_SEC);
    buf.putFloat((float) DURATION_SEC);
    return buf.array();
  }

  private static byte[] encodeBuffBlob() {
    var buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    putWides(buf, BUFF, "LOC_BUFF_MC", BUFF, "BLESS", "NONE", "DEFAULT");
    buf.putFloat(-1.0f).put((byte) 1).put((byte) 1);
    putNarrow(buf, "Dummy");
    putWide(buf, "Icon_MC");
    buf.putInt(1).put((byte) 0).put((byte) 1).put((byte) 1).put((byte) 1).put((byte) 0);
    buf.putInt(1).putInt(1).putFloat(1.0f).putFloat((float) DURATION_SEC).putInt(0);
    putWide(buf, ACTION);
    buf.putInt(0);
    putWide(buf, "ICON_AND_TIMER");
    buf.putInt(0).put((byte) 0);
    putWide(buf, "UNKNOWN");
    buf.putInt(1).putInt(666);
    putWides(buf, "", "", "UNDEFINED");
    buf.putFloat(0.0f).put((byte) 0).put((byte) 0);
    putWide(buf, "ALL_OBJECT_TYPE");
    buf.put((byte) 0);
    putWide(buf, "");
    buf.putInt(0).put((byte) 0);
    putWide(buf, DELTA);
    return buf.array();
  }

  private static byte[] encodeDeltaBlob() {
    var buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    putWides(buf, DELTA, "ADD", "UNKNOWN");
    buf.putInt(0).putInt(2);
    putWide(buf, FIRE);
    buf.putDouble(DELTA_FIRE);
    putWide(buf, CRIT);
    buf.putDouble(DELTA_CRIT);
    return buf.array();
  }

  private static void putWides(ByteBuffer buf, String... texts) {
    for (String text : texts) {
      putWide(buf, text);
    }
  }

  private static void putWide(ByteBuffer buf, String text) {
    buf.putInt(text.length() + 1);
    buf.put(text.getBytes(StandardCharsets.UTF_16LE));
    buf.putChar((char) 0);
  }

  private static void putNarrow(ByteBuffer buf, String text) {
    buf.putInt(text.length() + 1);
    buf.put(text.getBytes(StandardCharsets.US_ASCII));
    buf.put((byte) 0);
  }

  private static void pump(EmbeddedChannel channel) {
    channel.runPendingTasks();
    channel.runScheduledPendingTasks();
    channel.checkException();
  }

  private static void sleepUntil(long deadlineNanos) throws InterruptedException {
    long remaining = deadlineNanos - System.nanoTime();
    while (remaining > 0) {
      TimeUnit.NANOSECONDS.sleep(Math.min(remaining, 10_000_000L));
      remaining = deadlineNanos - System.nanoTime();
    }
  }

  private static List<Integer> opcodes(List<Packet> packets) {
    return packets.stream().map(Packet::opcode).toList();
  }

  private static int readIntLE(byte[] body, int offset) {
    return ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(offset);
  }

  private static void assertBoostedPanel(Harness h, long now) {
    var panel = h.blessings().panel(h.actor(), now);
    require(panel.get(FIRE) == BASE_FIRE + DELTA_FIRE, "火强面板应为单层加成");
    require(panel.get(CRIT) == BASE_CRIT + DELTA_CRIT, "暴伤面板应为单层加成");
  }

  private static void assertBasePanel(Harness h, long now) {
    var panel = h.blessings().panel(h.actor(), now);
    require(panel.get(FIRE) == BASE_FIRE, "火强面板应为基础值");
    require(panel.get(CRIT) == BASE_CRIT, "暴伤面板应为基础值");
  }

  private static void assertStatusBundle(Packet packet, double expectedFire, double expectedCrit) {
    require(packet.opcode() == OP_STATUS, "预期 0x221A 属性同步包");
    var bundle = StatusBundleCodec.parse(packet.body());
    require(bundle.values().get(StatusBundleCodec.statusKey(FIRE)) == expectedFire, "火强同步值不符");
    require(bundle.values().get(StatusBundleCodec.statusKey(CRIT)) == expectedCrit, "暴伤同步值不符");
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
