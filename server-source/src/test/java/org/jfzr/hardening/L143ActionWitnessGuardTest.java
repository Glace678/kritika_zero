/* 【模块职责】验证动作见证缺库默认拒绝、终止破坏条件物件及位置事件物件的目录编译回归。
 * 【上游入口与下游输出】构造临时关卡/动作目录与内存 SQLite，校验 StageActionCatalog 与 StageActionWitness 契约。
 * 【线程模型与不变量】单线程独立临时目录，结束后清理临时文件，不依赖私有资产或在线服务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持缺库 Fail-Closed、护送排除与二进制头格式对照。
 */

package org.jfzr.hardening;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import org.jfzr.protocol.ItemHash;
import org.jfzr.world.stage.StageActionCatalog;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class L143ActionWitnessGuardTest {
  private static final String STAGE = "L143GuardStage";
  private static final String SECTOR1 = "Sector01";
  private static final String SECTOR2 = "Sector02";

  private L143ActionWitnessGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l143-action-witness-guard-");
    try {
      writeCorpus(tempRoot);
      try (Connection db = createRegistryDb(true);
          Connection emptyDb = createRegistryDb(false)) {
        verifyFailClosedWhenMissingDb(tempRoot, db, emptyDb);
        writeNativeActionListDb(tempRoot.resolve("Common/Database/Sdb/ActionList.db"));
        verifyEndDestroyedAndLocationCompilation(tempRoot, db);
      }
      System.out.println("L143_ACTION_WITNESS_GUARD_TEST OK");
    } finally {
      deleteRecursively(tempRoot);
    }
  }

  private static void verifyFailClosedWhenMissingDb(
      Path root, Connection db, Connection emptyDb) throws Exception {
    var catalog = UniversalStageCatalog.load(root, null);
    var missing = StageActionCatalog.compile(db, catalog);
    require(missing.size() == 0, "missing ActionList.db must clear programs, got " + missing.size());
    require(missing.nativePrograms() == 0, "expected 0 verified programs");
    require(missing.nativeRows() == 0, "expected 0 verified rows");
    require(missing.rejectedPrograms() == 2,
        "expected 2 rejected programs on missing db, got " + missing.rejectedPrograms());
    require(missing.get(STAGE, SECTOR1, "EndCondObj", "RunEnd") == null,
        "unwitnessed endDestroyed program must not remain");
    require(missing.get(STAGE, SECTOR1, "LocationObj", "RunLoc") == null,
        "unwitnessed location program must not remain");

    var emptyResult = StageActionCatalog.compile(emptyDb, catalog);
    require(emptyResult.size() == 0 && emptyResult.rejectedPrograms() == 0,
        "empty programs with missing db must report 0 rejected");
  }

  private static void verifyEndDestroyedAndLocationCompilation(Path root, Connection db)
      throws Exception {
    var catalog = UniversalStageCatalog.load(root, null);
    var full = StageActionCatalog.compile(db, catalog);
    assertWitnessedCatalog(full, "full compile");

    var sector = StageActionCatalog.compileSector(db, catalog, STAGE, SECTOR1);
    assertWitnessedCatalog(sector, "sector compile");

    var emptySector = StageActionCatalog.compileSector(db, catalog, STAGE, SECTOR2);
    require(emptySector.size() == 0 && emptySector.rejectedPrograms() == 0,
        "empty sector without locations must compile cleanly");
  }

  private static void assertWitnessedCatalog(StageActionCatalog compiled, String label) {
    require(compiled.size() == 2, label + ": expected 2 programs, got " + compiled.size());
    require(compiled.nativePrograms() == 2, label + ": expected 2 nativePrograms");
    require(compiled.nativeRows() == 4, label + ": expected 4 nativeRows");
    require(compiled.rejectedPrograms() == 0, label + ": expected 0 rejectedPrograms");

    var endProg = compiled.get(STAGE, SECTOR1, "EndCondObj", "RunEnd");
    require(endProg != null && endProg.nanos() == 2_000_000_000L
        && endProg.rows().equals(List.of(1L, 2L)), label + ": missing endDestroyed program");

    var locProg = compiled.get(STAGE, SECTOR1, "LocationObj", "RunLoc");
    require(locProg != null && locProg.nanos() == 3_000_000_000L
        && locProg.rows().equals(List.of(3L, 4L)), label + ": missing location actor program");

    require(compiled.get(STAGE, SECTOR1, "DefendedObj", "RunDefended") == null,
        label + ": defended object must remain excluded");
  }

  private static Connection createRegistryDb(boolean populated) throws SQLException {
    var db = DriverManager.getConnection("jdbc:sqlite::memory:");
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE Npc(Id,ActionListId,RaceId,Ignorable,AiScript)");
      sql.execute("CREATE TABLE ActionInfo("
          + "row_id,src_file,Id,ActionType,SpeedDependency,PlayTime,NextActionId)");
      if (!populated) {
        return db;
      }
      sql.execute("INSERT INTO Npc VALUES ('EndCondObj','EndCondObj',"
          + "'Destructibleobject','true','AI_Object')");
      sql.execute("INSERT INTO Npc VALUES ('LocationObj','LocationObj',"
          + "'Destructibleobject','true','AI_Object')");
      sql.execute("INSERT INTO Npc VALUES ('DefendedObj','DefendedObj',"
          + "'Destructibleobject','true','AI_Object')");
      sql.execute("INSERT INTO ActionInfo VALUES (1,'Action/EndCondObj.xml',"
          + "'RunEnd','ALL','NONE','1.5','SelfDestroy')");
      sql.execute("INSERT INTO ActionInfo VALUES (2,'Action/EndCondObj.xml',"
          + "'SelfDestroy','PASSIVE','NONE','0.5','')");
      sql.execute("INSERT INTO ActionInfo VALUES (3,'Action/LocationObj.xml',"
          + "'RunLoc','ALL','NONE','2.0','SelfDestroy')");
      sql.execute("INSERT INTO ActionInfo VALUES (4,'Action/LocationObj.xml',"
          + "'SelfDestroy','PASSIVE','NONE','1.0','')");
      sql.execute("INSERT INTO ActionInfo VALUES (5,'Action/DefendedObj.xml',"
          + "'RunDefended','ALL','NONE','1.0','SelfDestroy')");
      sql.execute("INSERT INTO ActionInfo VALUES (6,'Action/DefendedObj.xml',"
          + "'SelfDestroy','PASSIVE','NONE','1.0','')");
    }
    return db;
  }

  private static void writeNativeActionListDb(Path dbPath) throws Exception {
    Files.createDirectories(dbPath.getParent());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
        var stmt = db.createStatement()) {
      stmt.execute("CREATE TABLE ActionList(Hash INTEGER, ClassId TEXT, SerializedBinary BLOB)");
      insertActionRow(db, "EndCondObj", "RunEnd", "ALL", "NONE", 1.5f, "SelfDestroy");
      insertActionRow(db, "EndCondObj", "SelfDestroy", "PASSIVE", "NONE", 0.5f, "");
      insertActionRow(db, "LocationObj", "RunLoc", "ALL", "NONE", 2.0f, "SelfDestroy");
      insertActionRow(db, "LocationObj", "SelfDestroy", "PASSIVE", "NONE", 1.0f, "");
      insertActionRow(db, "DefendedObj", "RunDefended", "ALL", "NONE", 1.0f, "SelfDestroy");
      insertActionRow(db, "DefendedObj", "SelfDestroy", "PASSIVE", "NONE", 1.0f, "");
    }
  }

  private static void insertActionRow(
      Connection db, String owner, String action, String type, String speed,
      float seconds, String next) throws SQLException {
    String sql = "INSERT INTO ActionList(Hash, ClassId, SerializedBinary) VALUES (?,?,?)";
    try (var ps = db.prepareStatement(sql)) {
      ps.setInt(1, ItemHash.of(owner + action));
      ps.setString(2, owner);
      ps.setBytes(3, encodeActionBlob(action, type, speed, seconds, next));
      ps.executeUpdate();
    }
  }

  private static byte[] encodeActionBlob(
      String action, String type, String speed, float seconds, String next) {
    var out = new ByteArrayOutputStream();
    writeUtf16String(out, action);
    writeUtf16String(out, type);
    writeUtf16String(out, speed);
    writeUtf16String(out, "");
    out.writeBytes(new byte[20]);
    writeUtf16String(out, "NONE");
    out.writeBytes(new byte[26]);
    writeUtf16String(out, "OLD");
    out.writeBytes(new byte[96]);
    out.writeBytes(new byte[6]);
    out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(seconds).array());
    out.writeBytes(new byte[4]);
    writeUtf16String(out, next);
    return out.toByteArray();
  }

  private static void writeUtf16String(ByteArrayOutputStream out, String text) {
    int units = text.length() + 1;
    out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(units).array());
    if (!text.isEmpty()) {
      out.writeBytes(text.getBytes(StandardCharsets.UTF_16LE));
    }
    out.write(0);
    out.write(0);
  }

  private static void writeCorpus(Path root) throws IOException {
    Path dbDir = root.resolve("Common/Database");
    Path stageDir = dbDir.resolve("Stage");
    Files.createDirectories(stageDir);

    String actionListXml = """
        <allm>
          <ActionList>
            <item type="resource" value="/Database/Action/EndCondObj.xml" />
            <item type="resource" value="/Database/Action/LocationObj.xml" />
            <item type="resource" value="/Database/Action/DefendedObj.xml" />
          </ActionList>
        </allm>
        """;
    Files.writeString(dbDir.resolve("ActionList.xml"), actionListXml, StandardCharsets.UTF_8);

    String stageXml = """
        <allm>
          <Stage type="array">
            <item type="Apple::Sdb::StageInfo">
              <Id value="L143GuardStage" />
              <StageType value="STAGE" />
              <StartingSectorId value="Sector01" />
              <StageFailObjectNpcs>
                <item value="DefendedObj" />
              </StageFailObjectNpcs>
              <Sectors>
                <item type="Apple::Sdb::Sector">
                  <Id value="Sector01" />
                  <SectorPath value="/l143/sector01" />
                  <SectorCenterPosition value="(0, 0)" />
                  <PopInfos>
                    <item type="Apple::Sdb::SectorInfo::PopInfo">
                      <NpcId value="EndCondObj" />
                      <Position value="(1, 1)" />
                      <Direction value="(0, 0, 1)" />
                      <DefaultActionId value="RunEnd" />
                    </item>
                    <item type="Apple::Sdb::SectorInfo::PopInfo">
                      <NpcId value="DefendedObj" />
                      <Position value="(2, 2)" />
                      <Direction value="(0, 0, 1)" />
                      <DefaultActionId value="RunDefended" />
                    </item>
                  </PopInfos>
                  <AdditionalNpcPopInfos>
                    <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                      <Condition>
                        <MaxNpcCount value="-1" />
                      </Condition>
                      <EndCondition>
                        <DestroyedNpcId value="EndCondObj" />
                      </EndCondition>
                      <PopGroupInfos>
                        <item>
                          <RateValue value="1" />
                          <PopInfos>
                            <item type="Apple::Sdb::SectorInfo::PopInfo">
                              <NpcId value="WaveMobA" />
                              <Position value="(3, 3)" />
                              <Direction value="(0, 0, 1)" />
                            </item>
                          </PopInfos>
                        </item>
                      </PopGroupInfos>
                    </item>
                    <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                      <Condition>
                        <MaxNpcCount value="-1" />
                        <DestroyedNpcId value="LocationObj" />
                      </Condition>
                      <EndCondition>
                        <DestroyedNpcId value="DefendedObj" />
                      </EndCondition>
                      <PopGroupInfos>
                        <item>
                          <RateValue value="1" />
                          <PopInfos>
                            <item type="Apple::Sdb::SectorInfo::PopInfo">
                              <NpcId value="WaveMobB" />
                              <Position value="(4, 4)" />
                              <Direction value="(0, 0, 1)" />
                            </item>
                          </PopInfos>
                        </item>
                      </PopGroupInfos>
                    </item>
                    <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                      <Condition>
                        <MaxNpcCount value="-1" />
                      </Condition>
                      <EndCondition>
                        <DestroyedNpcId value="   " />
                      </EndCondition>
                      <PopGroupInfos>
                        <item>
                          <RateValue value="1" />
                          <PopInfos>
                            <item type="Apple::Sdb::SectorInfo::PopInfo">
                              <NpcId value="WaveMobC" />
                              <Position value="(5, 5)" />
                              <Direction value="(0, 0, 1)" />
                            </item>
                          </PopInfos>
                        </item>
                      </PopGroupInfos>
                    </item>
                  </AdditionalNpcPopInfos>
                  <SectorSpecificEvents>
                    <item>
                      <Id value="LocSpawnEvent" />
                      <Condition>
                        <SpecificConditionType value="ENTER_LOCATION" />
                        <MonsterCount value="0" />
                        <LocationConditions>
                          <item>
                            <Position value="(10, 10)" />
                            <Range value="(4, 4)" />
                            <UserCount value="1" />
                          </item>
                        </LocationConditions>
                      </Condition>
                      <Achieve>
                        <CreateMonsterInfos>
                          <item>
                            <NpcId value="LocationObj" />
                            <DefaultActionId value="RunLoc" />
                            <Position value="(10, 10)" />
                            <Direction value="(0, 0, 1)" />
                          </item>
                        </CreateMonsterInfos>
                      </Achieve>
                    </item>
                  </SectorSpecificEvents>
                </item>
                <item type="Apple::Sdb::Sector">
                  <Id value="Sector02" />
                  <SectorPath value="/l143/sector02" />
                  <SectorCenterPosition value="(20, 20)" />
                </item>
              </Sectors>
            </item>
          </Stage>
        </allm>
        """;
    Files.writeString(stageDir.resolve("L143GuardStage.xml"), stageXml, StandardCharsets.UTF_8);
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
