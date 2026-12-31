// 【模块职责】验证 SkillBlessingBook 祖先软链解析、子树防软链逃逸以及缺失 SDB/行失配告警日志。
// 【上游入口与下游输出】独立构造临时 SQLite/XML/SDB 夹具，调用 SkillBlessingBook 并断言加载结果与 Logback 日志。
// 【线程模型与不变量】单线程临时目录运行，退出时清理全部临时文件，不依赖仓库私有资产或外部数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改路径校验或日志格式后直接运行本测试与 server-source/build.py 验证。
package org.jfzr.hardening;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.SkillBlessingBook;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.slf4j.LoggerFactory;

public final class L129BlessingBookPathAndLogTest {
  private static final String SKILL = "TestBlessSkill";
  private static final String ACTION = "TestBlessAction";
  private static final String BUFF = "TestBlessBuff";
  private static final String DELTA = "TestBlessDelta";
  private static final String OWNER = "WARRIOR";

  private L129BlessingBookPathAndLogTest() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("l129-blessing-test-");
    Logger logger = (Logger) LoggerFactory.getLogger(SkillBlessingBook.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      Path realRoot = workspace.resolve("releases/v1/resource");
      Path linkParent = workspace.resolve("current");
      Files.createDirectories(linkParent);
      Path symlinkRoot = Files.createSymbolicLink(linkParent.resolve("resource"), realRoot);
      Path dbFile = workspace.resolve("projection.db");
      buildFixture(realRoot, dbFile);
      try (Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()))) {
        verifyAncestorSymlinkLoads(db, symlinkRoot, realRoot, appender);
        verifyInTreeXmlFileSymlinkRejected(db, symlinkRoot, realRoot, workspace, appender);
        verifyInTreeXmlDirSymlinkRejected(db, symlinkRoot, realRoot, workspace, appender);
        verifyInTreeSdbFileSymlinkRejected(db, symlinkRoot, realRoot, workspace, appender);
        verifyMissingSdbWarnsAndDegrades(db, symlinkRoot, realRoot, workspace, appender);
      }
      System.out.println("L129BlessingBookPathAndLogTest PASS");
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      deleteTree(workspace);
    }
  }

  private static void verifyAncestorSymlinkLoads(
      Database db, Path symlinkRoot, Path realRoot, ListAppender<ILoggingEvent> appender)
      throws Exception {
    appender.list.clear();
    SkillBlessingBook book = SkillBlessingBook.load(db, symlinkRoot);
    Object viaLink = invokeFind(book, db, symlinkRoot, SKILL);
    Object viaReal = invokeFind(book, db, realRoot, SKILL);
    Object wrongRoot = invokeFind(book, db, symlinkRoot.resolve("other"), SKILL);
    require(viaLink != null, "ancestor symlink root should load valid blessing");
    require(viaReal != null, "real root lookup should match canonicalized book");
    require(wrongRoot == null, "unrelated root lookup must return null");
    require(
        appender.list.stream().anyMatch(e -> e.getFormattedMessage().contains("verified 1 of 1")),
        "expected verified 1 of 1 info log");
  }

  private static void verifyInTreeXmlFileSymlinkRejected(
      Database db, Path symlinkRoot, Path realRoot, Path workspace,
      ListAppender<ILoggingEvent> appender) throws Exception {
    Path skillXml = realRoot.resolve("Common/Database/Skill/WarriorSkills.xml");
    Path outside = workspace.resolve("outside-xml/WarriorSkills.xml");
    Files.createDirectories(outside.getParent());
    Files.move(skillXml, outside);
    Files.createSymbolicLink(skillXml, outside);
    try {
      appender.list.clear();
      SkillBlessingBook book = SkillBlessingBook.load(db, symlinkRoot);
      require(invokeFind(book, db, symlinkRoot, SKILL) == null, "in-tree XML symlink must be rejected");
      assertWarnContains(appender.list, SKILL, "Ambiguous blessing XML or unsupported attribute");
    } finally {
      Files.deleteIfExists(skillXml);
      Files.move(outside, skillXml);
    }
  }

  private static void verifyInTreeXmlDirSymlinkRejected(
      Database db, Path symlinkRoot, Path realRoot, Path workspace,
      ListAppender<ILoggingEvent> appender) throws Exception {
    Path skillDir = realRoot.resolve("Common/Database/Skill");
    Path outsideDir = workspace.resolve("outside-skill-dir");
    Files.move(skillDir, outsideDir);
    Files.createSymbolicLink(skillDir, outsideDir);
    try {
      appender.list.clear();
      SkillBlessingBook book = SkillBlessingBook.load(db, symlinkRoot);
      require(invokeFind(book, db, symlinkRoot, SKILL) == null, "in-tree XML dir symlink must be rejected");
      assertWarnContains(appender.list, SKILL, "Ambiguous blessing XML or unsupported attribute");
    } finally {
      Files.deleteIfExists(skillDir);
      Files.move(outsideDir, skillDir);
    }
  }

  private static void verifyInTreeSdbFileSymlinkRejected(
      Database db, Path symlinkRoot, Path realRoot, Path workspace,
      ListAppender<ILoggingEvent> appender) throws Exception {
    Path sdbFile = realRoot.resolve("Common/Database/Sdb/SkillList.db");
    Path outsideSdb = workspace.resolve("outside-sdb/SkillList.db");
    Files.createDirectories(outsideSdb.getParent());
    Files.move(sdbFile, outsideSdb);
    Files.createSymbolicLink(sdbFile, outsideSdb);
    try {
      appender.list.clear();
      SkillBlessingBook book = SkillBlessingBook.load(db, symlinkRoot);
      require(invokeFind(book, db, symlinkRoot, SKILL) == null, "in-tree SDB symlink must be rejected");
      assertWarnContains(appender.list, SKILL, "Blessing SDB mismatch");
      assertSdbReadRejects(realRoot.resolve("Common/Database/Sdb"), "SkillList", SKILL);
    } finally {
      Files.deleteIfExists(sdbFile);
      Files.move(outsideSdb, sdbFile);
    }
  }

  private static void verifyMissingSdbWarnsAndDegrades(
      Database db, Path symlinkRoot, Path realRoot, Path workspace,
      ListAppender<ILoggingEvent> appender) throws Exception {
    Path sdbDir = realRoot.resolve("Common/Database/Sdb");
    deleteTree(sdbDir);
    appender.list.clear();
    SkillBlessingBook book = SkillBlessingBook.load(db, symlinkRoot);
    require(invokeFind(book, db, symlinkRoot, SKILL) == null, "missing SDB must degrade to empty table");
    List<ILoggingEvent> warns = appender.list.stream()
        .filter(e -> e.getLevel() == Level.WARN).toList();
    require(!warns.isEmpty(), "missing SDB directory must emit WARN log");
    String message = warns.getFirst().getFormattedMessage();
    require(message.contains("SDB") && message.contains("empty table"),
        "missing SDB WARN should explain empty table fallback: " + message);
    require(!message.contains(workspace.toString()),
        "missing SDB WARN must not leak absolute workspace path: " + message);
  }

  private static void assertSdbReadRejects(Path sdbDir, String table, String key) throws Exception {
    Class<?> sdbClass = Class.forName("org.jfzr.combat.BlessingSdb");
    Method read = sdbClass.getDeclaredMethod("read", Path.class, String.class, String.class);
    read.setAccessible(true);
    try {
      read.invoke(null, sdbDir, table, key);
    } catch (InvocationTargetException expected) {
      require(expected.getCause() instanceof IllegalArgumentException,
          "expected IllegalArgumentException, got: " + expected.getCause());
      return;
    }
    throw new AssertionError("BlessingSdb.read accepted symlinked .db file");
  }

  private static Object invokeFind(SkillBlessingBook book, Database db, Path root, String skill)
      throws Exception {
    Method find = SkillBlessingBook.class.getDeclaredMethod("find", Database.class, Path.class, String.class);
    find.setAccessible(true);
    return find.invoke(book, db, root, skill);
  }

  private static void assertWarnContains(List<ILoggingEvent> events, String skillKey, String detail) {
    boolean matched = events.stream()
        .filter(e -> e.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .anyMatch(msg -> msg.contains(skillKey) && msg.contains(detail));
    require(matched, "expected WARN log containing skill=" + skillKey + " and detail=" + detail);
  }

  private static void buildFixture(Path resourceRoot, Path dbFile) throws Exception {
    Path dbDir = resourceRoot.resolve("Common/Database");
    Path skillDir = dbDir.resolve("Skill");
    Path buffDir = dbDir.resolve("Buff");
    Path sdbDir = dbDir.resolve("Sdb");
    Files.createDirectories(skillDir);
    Files.createDirectories(buffDir);
    Files.createDirectories(sdbDir);
    writeXmlFixtures(dbDir, skillDir, buffDir);
    writeSdbFixtures(sdbDir);
    writeProjectionDatabase(dbFile);
  }

  private static void writeXmlFixtures(Path dbDir, Path skillDir, Path buffDir) throws IOException {
    Files.writeString(skillDir.resolve("WarriorSkills.xml"), """
        <Root><Skills><item type="Apple::Sdb::Skill">
          <Id value="TestBlessSkill"/><SkillType value="ACTIVE"/><OwnerClassType value="WARRIOR"/>
          <UsableClassTypeList><item value="WARRIOR"/></UsableClassTypeList>
          <SkillDetailInfo><MaxLevel value="5"/><LearnInterval value="2"/><MinLevelToLearn value="10"/></SkillDetailInfo>
          <ActionListInfo><StartActionId value="TestBlessAction"/>
            <ActionIdList><item value="TestBlessAction"/></ActionIdList>
          </ActionListInfo>
        </item></Skills></Root>
        """, StandardCharsets.UTF_8);
    Files.writeString(buffDir.resolve("WarriorBuffs.xml"), """
        <Root><Buffs><item type="Apple::Sdb::Buff">
          <Id value="TestBlessBuff"/><Name value="LOC_TEST_BLESS"/><Category value="TestBlessBuff"/>
          <IconPath value="Icon/TestBless.dds"/><BuffType value="BLESS"/><GlobalBuffType value="NONE"/>
          <StateId value="Dummy"/><RemoveWhenDie value="true"/><ShowUi value="true"/>
          <MaxDuplicationCount value="1"/><StatusDeltaInfoId value="TestBlessDelta"/>
          <Levels><item><Level value="1"/><OverrideActionId value="TestBlessAction"/>
            <SuccessRate value="1"/><Duration value="15.0"/><Params/></item></Levels>
        </item></Buffs></Root>
        """, StandardCharsets.UTF_8);
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), """
        <Root><StatusDeltaInfo><item type="Apple::Sdb::StatusDeltaInfo">
          <Id value="TestBlessDelta"/><StatusDeltaType value="ADD"/><StringParams/>
          <NumberParams><item><key value="ElementalEnchantFireLevel"/><value value="12"/></item></NumberParams>
        </item></StatusDeltaInfo></Root>
        """, StandardCharsets.UTF_8);
  }

  private static void writeSdbFixtures(Path sdbDir) throws Exception {
    writeSdbTable(sdbDir.resolve("SkillList.db"), "SkillList", SKILL, encodeSkillBlob());
    writeSdbTable(sdbDir.resolve("ActionList.db"), "ActionList", OWNER + ACTION, encodeActionBlob());
    writeSdbTable(sdbDir.resolve("BuffList.db"), "BuffList", BUFF, encodeBuffBlob());
    writeSdbTable(sdbDir.resolve("StatusDeltaInfo.db"), "StatusDeltaInfo", DELTA, encodeDeltaBlob());
  }

  private static void writeSdbTable(Path dbPath, String table, String key, byte[] blob) throws Exception {
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try (var conn = DriverManager.getConnection(url); var st = conn.createStatement()) {
      st.execute("PRAGMA journal_mode=DELETE");
      st.execute("CREATE TABLE " + table + " (Hash INTEGER, SerializedBinary BLOB)");
      try (var ps = conn.prepareStatement("INSERT INTO " + table + " (Hash, SerializedBinary) VALUES (?, ?)")) {
        ps.setInt(1, ItemHash.of(key));
        ps.setBytes(2, blob);
        ps.executeUpdate();
      }
    }
  }

  private static byte[] encodeSkillBlob() {
    ByteBuffer buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    putWide(buf, SKILL);
    putWide(buf, ACTION);
    buf.putInt(1);
    putWide(buf, ACTION);
    putWide(buf, "CLASS");
    putWide(buf, OWNER);
    buf.putInt(1);
    putWide(buf, OWNER);
    return buf.array();
  }

  private static byte[] encodeActionBlob() {
    ByteBuffer buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    putWide(buf, ACTION);
    putWide(buf, "ALL");
    putWide(buf, "ATTACK_SPEED");
    buf.putInt(1);
    putWide(buf, BUFF);
    putWide(buf, "AddBuffLevel_1");
    buf.putFloat(0.5f).putFloat(15.0f);
    return buf.array();
  }

  private static byte[] encodeBuffBlob() {
    ByteBuffer buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    putWide(buf, BUFF);
    putWide(buf, "LOC_TEST_BLESS");
    putWide(buf, BUFF);
    putWide(buf, "BLESS");
    putWide(buf, "NONE");
    putWide(buf, "DEFAULT");
    buf.putFloat(-1.0f);
    buf.put((byte) 1).put((byte) 1);
    putNarrow(buf, "Dummy");
    putWide(buf, "Icon/TestBless.dds");
    buf.putInt(1).put((byte) 0).put((byte) 1).put((byte) 1).put((byte) 1).put((byte) 0);
    buf.putInt(1).putInt(1).putFloat(1.0f).putFloat(15.0f).putInt(0);
    putWide(buf, ACTION);
    buf.putInt(0);
    putWide(buf, "ICON_AND_TIMER");
    buf.putInt(0);
    buf.put((byte) 0);
    putWide(buf, "UNKNOWN");
    buf.putInt(1).putInt(666);
    putWide(buf, "");
    putWide(buf, "");
    putWide(buf, "UNDEFINED");
    buf.putFloat(0.0f);
    buf.put((byte) 0).put((byte) 0);
    putWide(buf, "ALL_OBJECT_TYPE");
    buf.put((byte) 0);
    putWide(buf, "");
    buf.putInt(0).put((byte) 0);
    putWide(buf, DELTA);
    return buf.array();
  }

  private static byte[] encodeDeltaBlob() {
    ByteBuffer buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    putWide(buf, DELTA);
    putWide(buf, "ADD");
    putWide(buf, "UNKNOWN");
    buf.putInt(0);
    buf.putInt(1);
    putWide(buf, "ElementalEnchantFireLevel");
    buf.putDouble(12.0);
    return buf.array();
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

  private static void writeProjectionDatabase(Path dbFile) throws Exception {
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        var st = conn.createStatement()) {
      st.execute("""
          CREATE TABLE AddBuffInfo (row_id INTEGER, _parent_row_id INTEGER, _parent_table TEXT,
            _parent_type TEXT, src_file TEXT, BuffId TEXT, ConditionFunc TEXT, Level TEXT,
            Probability TEXT, StartTime TEXT, Duration TEXT)""");
      st.execute("""
          CREATE TABLE ActionInfo (row_id INTEGER, src_file TEXT, Id TEXT, PlayTime TEXT,
            ActionType TEXT, SpeedDependency TEXT)""");
      st.execute("""
          CREATE TABLE Buff (Id TEXT, _parent_table TEXT, src_file TEXT, IconPath TEXT, Name TEXT,
            StatusDeltaInfoId TEXT, BuffType TEXT, StateId TEXT, GlobalBuffType TEXT,
            MaxDuplicationCount TEXT, Category TEXT, RemoveWhenDie TEXT, ShowUi TEXT, AddType TEXT)""");
      st.execute("""
          CREATE TABLE StatusDeltaInfo (Id TEXT, src_file TEXT, StatusDeltaType TEXT,
            NumberParams_key TEXT, NumberParams_value TEXT)""");
      st.execute("""
          CREATE TABLE Skill (Id TEXT, src_file TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT,
            ActionListInfo_StartActionId TEXT, ActionListInfo_ActionIdList TEXT, SkillType TEXT,
            SkillDetailInfo_MinLevelToLearn TEXT, SkillDetailInfo_LearnInterval TEXT,
            SkillDetailInfo_MaxLevel TEXT, SkillActivateCondition_ScriptFuncName TEXT,
            SkillActivateCondition_Enable TEXT)""");
      st.execute("CREATE TABLE ClassInfo (Id TEXT, ClassType TEXT, ActionListId TEXT)");
      st.execute("""
          INSERT INTO AddBuffInfo VALUES (1, 10, 'ActionInfo', 'Apple::Sdb::ActionInfo',
            'Action/Warrior.xml', 'TestBlessBuff', 'AddBuffLevel_1', NULL, '1', '0.5', '15.0')""");
      st.execute("""
          INSERT INTO ActionInfo VALUES (10, 'Action/Warrior.xml', 'TestBlessAction', '1.5',
            'ALL', 'ATTACK_SPEED')""");
      st.execute("""
          INSERT INTO Buff VALUES ('TestBlessBuff', NULL, 'Buff/WarriorBuffs.xml',
            'Icon/TestBless.dds', 'LOC_TEST_BLESS', 'TestBlessDelta', 'BLESS', 'Dummy', 'NONE',
            '1', 'TestBlessBuff', 'true', 'true', NULL)""");
      st.execute("""
          INSERT INTO StatusDeltaInfo VALUES ('TestBlessDelta', 'StatusDeltaInfo.xml', 'ADD',
            'ElementalEnchantFireLevel', '12')""");
      st.execute("""
          INSERT INTO Skill VALUES ('TestBlessSkill', 'Skill/WarriorSkills.xml', 'WARRIOR',
            'WARRIOR', 'TestBlessAction', 'TestBlessAction', 'ACTIVE', '10', '2', '5', NULL, 'false')""");
      st.execute("INSERT INTO ClassInfo VALUES ('WARRIOR', '1', 'WARRIOR')");
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
