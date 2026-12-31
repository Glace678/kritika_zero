/* 【模块职责】对抗验证脚本对象到期解除 waiting 阻塞后，在房间 owner 线程幂等补探清场并防重/防旧代次越界。
 * 【上游入口与下游输出】使用临时 Stage/Npc/Action 夹具与真实 Netty LocalChannel，校验 0x3D5E 与 0x43D1 出站帧。
 * 【线程模型与不变量】所有绑定、杀怪、到期与补探均在房间 owner EventLoop 执行；旧扇区与已离房代次不得发包。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 StageWaveRuntime 边沿解除逻辑后运行本回归确认 5 类场景全绿。
 */

package org.jfzr.world.stage;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageWaveScriptedExpiryClearReprobeRegression {
  private static final String STAGE_SINGLE = "ReprobeSingleStage";
  private static final String STAGE_DUAL = "ReprobeDualStage";
  private static final String STAGE_MULTI_WAVE = "ReprobeMultiWaveStage";
  private static final String SECTOR = "Sector01";
  private static final String MOB = "ReprobeCombatMob";
  private static final String GUIDE_A = "ReprobeGuideA";
  private static final String GUIDE_B = "ReprobeGuideB";
  private static final int PLAYER = 9101;
  private static final int OP_SECTOR_CLEAR = 0x3D5E;
  private static final int OP_ENABLE_WARP_GATE = 0x43D1;

  private record Fixture(
      Path dir, Path formulaDir, Database db, UniversalStageCatalog catalog, StageActionCatalog actions) {}

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static Fixture buildFixture() throws Exception {
    Path dir = Files.createTempDirectory("wave-scripted-reprobe-");
    Path dbDir = dir.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.createDirectories(dbDir.resolve("Sdb"));
    writeNpcXml(dbDir.resolve("NpcList/" + MOB + ".xml"), MOB, "TestOrdinaryCreature", "AI_RecordedFixture", false);
    writeNpcXml(dbDir.resolve("NpcList/" + GUIDE_A + ".xml"), GUIDE_A, "Destructibleobject", "AI_Object", true);
    writeNpcXml(dbDir.resolve("NpcList/" + GUIDE_B + ".xml"), GUIDE_B, "Destructibleobject", "AI_Object", true);
    writeActionListDb(dbDir.resolve("Sdb/ActionList.db"));
    Files.writeString(dbDir.resolve("ActionList.xml"),
        "<allm><ActionList>"
            + "<item type=\"resource\" value=\"/Database/Action/" + GUIDE_A + ".xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Action/" + GUIDE_B + ".xml\"/>"
            + "</ActionList></allm>");
    Files.writeString(dbDir.resolve("Stage/" + STAGE_SINGLE + ".xml"),
        stageXml(STAGE_SINGLE, List.<String[]>of(new String[] {GUIDE_A, "BeginA"}), List.of(GUIDE_A), null));
    Files.writeString(dbDir.resolve("Stage/" + STAGE_DUAL + ".xml"),
        stageXml(STAGE_DUAL,
            List.of(new String[] {GUIDE_A, "BeginA"}, new String[] {GUIDE_B, "BeginB"}),
            List.of(GUIDE_A, GUIDE_B), null));
    Files.writeString(dbDir.resolve("Stage/" + STAGE_MULTI_WAVE + ".xml"),
        stageXml(STAGE_MULTI_WAVE,
            List.<String[]>of(new String[] {GUIDE_A, "BeginA"}),
            List.of(GUIDE_A, GUIDE_B), new String[] {GUIDE_B, "BeginB"}));
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList>"
            + "<item type=\"resource\" value=\"/Database/Stage/" + STAGE_SINGLE + ".xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Stage/" + STAGE_DUAL + ".xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Stage/" + STAGE_MULTI_WAVE + ".xml\"/>"
            + "</StageList></allm>");
    UniversalStageCatalog catalog = UniversalStageCatalog.load(dir);
    StageActionCatalog actions = compileActions(catalog);
    NpcClassifier.bindResourceRoot(dir.toString());
    Path formulaDir = prepareFormulaRoot(dir);
    Database db = new Database(dir.resolve("reprobe-test.db").toString());
    initCombatSchema(db);
    return new Fixture(dir, formulaDir, db, catalog, actions);
  }

  private static void initCombatSchema(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE Npc(row_id INTEGER, Id TEXT, ClassType TEXT, Rank TEXT, Level INTEGER,"
          + " DeltaLevel INTEGER, RaceId TEXT, src_file TEXT, Unhitable TEXT, _parent_type TEXT)");
      sql.execute("CREATE TABLE NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      sql.execute("CREATE TABLE RaceInfo(row_id INTEGER, Id TEXT, src_file TEXT)");
      sql.execute("CREATE TABLE npc_vital_default(npc_id TEXT, absolute_hp REAL, hp_rate REAL, little_hp INTEGER)");
      sql.execute("CREATE TABLE npc_vital_race(race_id TEXT, hp_rate REAL)");
    }
  }

  private static Path prepareFormulaRoot(Path dir) throws Exception {
    Path src = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(src)) {
      src = Path.of("../resource-minimal").toAbsolutePath().normalize();
    }
    Path formulaRoot = dir.resolve("formula-root");
    Path luaDst = formulaRoot.resolve("Common/Script/Formula");
    Path stageDst = formulaRoot.resolve("Common/Database/Stage");
    Files.createDirectories(luaDst);
    Files.createDirectories(stageDst);
    Files.copy(src.resolve("Common/Script/Formula/NpcStatus.lua"), luaDst.resolve("NpcStatus.lua"));
    Files.copy(src.resolve("Common/Script/Formula/RequiredValueTable.lua"), luaDst.resolve("RequiredValueTable.lua"));
    Files.writeString(stageDst.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    return formulaRoot;
  }

  private static void writeNpcXml(Path file, String id, String race, String ai, boolean ignorable) throws Exception {
    Files.writeString(file,
        "<?xml version=\"1.0\" encoding=\"utf-8\"?><NpcList><item type=\"Apple::Sdb::Npc\">"
            + "<Id type=\"wstring\" value=\"" + id + "\"/>"
            + "<RaceId type=\"wstring\" value=\"" + race + "\"/>"
            + "<AiScript type=\"wstring\" value=\"" + ai + "\"/>"
            + "<Ignorable type=\"bool\" value=\"" + ignorable + "\"/>"
            + "</item></NpcList>");
  }

  private static String stageXml(
      String stageId, List<String[]> initialGuides, List<String> triggerGuides, String[] extraPoolGuide) {
    StringBuilder pops = new StringBuilder();
    for (String[] guide : initialGuides) {
      pops.append("<item type=\"Apple::Sdb::SectorInfo::PopInfo\">")
          .append("<NpcId value=\"").append(guide[0]).append("\"/>")
          .append("<Position value=\"(1, 1)\"/><Direction value=\"(0, 0, 1)\"/>")
          .append("<DefaultActionId value=\"").append(guide[1]).append("\"/></item>");
    }
    StringBuilder triggers = new StringBuilder();
    int groupIdx = 0;
    for (String guide : triggerGuides) {
      String poolNpc = extraPoolGuide != null && groupIdx == 0 ? extraPoolGuide[0] : MOB;
      String poolAction = extraPoolGuide != null && groupIdx == 0
          ? "<DefaultActionId value=\"" + extraPoolGuide[1] + "\"/>" : "";
      triggers.append("<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo\">")
          .append("<Condition><MaxNpcCount value=\"-1\"/><DestroyedNpcId value=\"").append(guide)
          .append("\"/></Condition>")
          .append("<EndCondition><DestroyedNpcId value=\"").append(guide).append("\"/></EndCondition>")
          .append("<PopGroupInfos><item><RateValue value=\"1\"/><PopInfos>")
          .append("<item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"").append(poolNpc)
          .append("\"/><Position value=\"(2, 2)\"/><Direction value=\"(0, 0, 1)\"/>")
          .append(poolAction).append("</item>")
          .append("</PopInfos></item></PopGroupInfos></item>");
      groupIdx++;
    }
    return "<allm><Stage type=\"array\"><item type=\"Apple::Sdb::StageInfo\">"
        + "<Id value=\"" + stageId + "\"/><StageType value=\"STAGE\"/><StartingSectorId value=\"" + SECTOR + "\"/>"
        + "<Sectors><item type=\"Apple::Sdb::Sector\"><Id value=\"" + SECTOR + "\"/>"
        + "<SectorPath value=\"/reprobe/s1\"/><SectorCenterPosition value=\"(0, 0)\"/>"
        + "<PopInfos>" + pops + "</PopInfos>"
        + "<AdditionalNpcPopInfos>" + triggers + "</AdditionalNpcPopInfos>"
        + "</item><item type=\"Apple::Sdb::Sector\"><Id value=\"Sector02\"/>"
        + "<SectorPath value=\"/reprobe/s2\"/><SectorCenterPosition value=\"(0, 0)\"/>"
        + "</item></Sectors></item></Stage></allm>";
  }

  private static void writeActionListDb(Path dbPath) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        var sql = db.createStatement()) {
      sql.execute("CREATE TABLE ActionList(Hash INTEGER, ClassId TEXT, SerializedBinary BLOB)");
      try (var ins = db.prepareStatement("INSERT INTO ActionList(Hash,ClassId,SerializedBinary) VALUES (?,?,?)")) {
        insertAction(ins, GUIDE_A, "BeginA", "ALL", "NONE", 0.06F, "SelfDestroy");
        insertAction(ins, GUIDE_A, "SelfDestroy", "PASSIVE", "NONE", 0.06F, "");
        insertAction(ins, GUIDE_B, "BeginB", "ALL", "NONE", 0.14F, "SelfDestroy");
        insertAction(ins, GUIDE_B, "SelfDestroy", "PASSIVE", "NONE", 0.14F, "");
      }
    }
  }

  private static void insertAction(
      java.sql.PreparedStatement ins, String owner, String action, String type, String speed,
      float seconds, String next) throws Exception {
    ins.setInt(1, ItemHash.of(owner + action));
    ins.setString(2, owner);
    ins.setBytes(3, encodeActionBlob(action, type, speed, seconds, next));
    ins.executeUpdate();
  }

  private static byte[] encodeActionBlob(
      String action, String type, String speed, float seconds, String next) throws Exception {
    var out = new ByteArrayOutputStream();
    writeUtf16(out, action);
    writeUtf16(out, type);
    writeUtf16(out, speed);
    writeUtf16(out, "");
    out.write(new byte[20]);
    writeUtf16(out, "NONE");
    out.write(new byte[26]);
    writeUtf16(out, "OLD");
    out.write(new byte[96 + 6]);
    out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(seconds).array());
    out.write(new byte[4]);
    writeUtf16(out, next);
    return out.toByteArray();
  }

  private static void writeUtf16(ByteArrayOutputStream out, String value) throws Exception {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_16LE);
    int units = value.length() + 1;
    out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(units).array());
    out.write(bytes);
    out.write(0);
    out.write(0);
  }

  private static StageActionCatalog compileActions(UniversalStageCatalog catalog) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
        var sql = db.createStatement()) {
      sql.execute("CREATE TABLE Npc(Id,ActionListId,RaceId,Ignorable,AiScript)");
      sql.execute("INSERT INTO Npc VALUES ('" + GUIDE_A + "','" + GUIDE_A
          + "','Destructibleobject','true','AI_Object')");
      sql.execute("INSERT INTO Npc VALUES ('" + GUIDE_B + "','" + GUIDE_B
          + "','Destructibleobject','true','AI_Object')");
      sql.execute("CREATE TABLE ActionInfo(row_id,src_file,Id,ActionType,SpeedDependency,PlayTime,NextActionId)");
      sql.execute("INSERT INTO ActionInfo VALUES (1,'Action/" + GUIDE_A
          + ".xml','BeginA','ALL','NONE','0.06','SelfDestroy')");
      sql.execute("INSERT INTO ActionInfo VALUES (2,'Action/" + GUIDE_A
          + ".xml','SelfDestroy','PASSIVE','NONE','0.06','')");
      sql.execute("INSERT INTO ActionInfo VALUES (3,'Action/" + GUIDE_B
          + ".xml','BeginB','ALL','NONE','0.14','SelfDestroy')");
      sql.execute("INSERT INTO ActionInfo VALUES (4,'Action/" + GUIDE_B
          + ".xml','SelfDestroy','PASSIVE','NONE','0.14','')");
      var compiled = StageActionCatalog.compile(db, catalog);
      need(compiled.get(STAGE_SINGLE, SECTOR, GUIDE_A, "BeginA") != null, "GUIDE_A action not compiled");
      need(compiled.get(STAGE_MULTI_WAVE, SECTOR, GUIDE_B, "BeginB") != null, "GUIDE_B action not compiled");
      return compiled;
    }
  }

  private static Session createSession(Fixture fx, Channel channel, String name, String stageId, String runId) {
    Session session = new Session(name, channel, Stage.GAME);
    session.characterId(101);
    session.playerSerial(PLAYER);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.currentStage(stageId);
    var combat = session.stageRoom().combat();
    combat.setCurrentSector(session, SECTOR);
    byte[] idFrame = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(PLAYER).array();
    combat.noteFrame(session, 0, 0x1DD9, idFrame);
    combat.bindCombat(fx.db(), fx.formulaDir(), session, 1, 1, "NORMAL");
    return session;
  }

  private static List<Packet> registerInitialGuides(Session session, List<String> guideIds) {
    var combat = session.stageRoom().combat();
    List<Packet> packets = new ArrayList<>();
    for (int i = 0; i < guideIds.size(); i++) {
      int serial = combat.baseSerial(i);
      session.questNpc(serial, guideIds.get(i));
      byte[] body = StageCombatState.buildCreatePopInfoNpc(i, serial, PLAYER, 0, 0);
      combat.noteFrame(session, i + 1, 0xF704, body);
      packets.add(new Packet(0xF704, body));
    }
    return packets;
  }

  private static int spawnCombatMob(Session session) {
    var combat = session.stageRoom().combat();
    int serial = combat.nextWaveSerial();
    var npc = new WaveSpawner.WaveNpc(MOB, 1, 2, 0, 0, 1, 1, "", 1, 1, 1, 620);
    byte[] body = WaveSpawner.buildCreateNpc(npc, serial, PLAYER);
    combat.noteFrame(session, 10, 0x6D54, body);
    combat.noteWaveSerial(serial);
    need(combat.sectorAliveCount() == 1, "combat mob was not registered as alive");
    return serial;
  }

  private static int emitScriptedReinforcement(Session session, String npcId, String actionId) {
    var combat = session.stageRoom().combat();
    int serial = combat.nextWaveSerial();
    var npc = new WaveSpawner.WaveNpc(npcId, 1, 2, 0, 0, 1, 1, actionId, 1, 1, 1, 620);
    byte[] body = WaveSpawner.buildCreateNpc(npc, serial, PLAYER);
    combat.noteFrame(session, 11, 0x6D54, body);
    combat.noteWaveSerial(serial);
    try {
      Field field = StageWaveRuntime.class.getDeclaredField("objects");
      field.setAccessible(true);
      StageObjectTimeline timeline = (StageObjectTimeline) field.get(session.stageRoom().waves());
      timeline.emitted(serial, npcId, actionId);
    } catch (Exception ex) {
      throw new AssertionError("Failed to emit scripted reinforcement", ex);
    }
    return serial;
  }

  private static void attachReprobeCallback(
      Session session, AtomicInteger callbackCalls, AtomicInteger clearSuccesses, CountDownLatch clearLatch) {
    session.stageRoom().waves().onWaitingCleared(owner -> {
      need(owner.channel().eventLoop().inEventLoop(), "callback must run on owner EventLoop");
      callbackCalls.incrementAndGet();
      if (!CombatHandler.sendSectorClearProbe(owner, "scripted-object-expiry")) {
        return;
      }
      clearSuccesses.incrementAndGet();
      owner.channel().writeAndFlush(new Packet(OP_SECTOR_CLEAR, CombatHandler.buildSectorClear(0, "", false)));
      owner.channel().writeAndFlush(
          new Packet(OP_ENABLE_WARP_GATE, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
      if (clearLatch != null) {
        clearLatch.countDown();
      }
    });
  }

  private static void verifyClearPacketsOnce(LinkedBlockingQueue<Packet> packets, String label) throws Exception {
    Packet p1 = packets.poll(2, TimeUnit.SECONDS);
    Packet p2 = packets.poll(2, TimeUnit.SECONDS);
    need(p1 != null && p1.opcode() == OP_SECTOR_CLEAR, label + ": expected 0x3D5E SectorClear");
    need(p2 != null && p2.opcode() == OP_ENABLE_WARP_GATE, label + ": expected 0x43D1 EnableWarpGate");
    need(packets.poll(150, TimeUnit.MILLISECONDS) == null, label + ": unexpected duplicate packet");
  }

  private static void case1SingleObjectAfterMonstersCleared(
      Fixture fx, Channel channel, LinkedBlockingQueue<Packet> packets) throws Exception {
    packets.clear();
    var calls = new AtomicInteger();
    var clears = new AtomicInteger();
    var latch = new CountDownLatch(1);
    Session session = channel.eventLoop().submit(() -> {
      Session s = createSession(fx, channel, "case1", STAGE_SINGLE, "run-1");
      List<Packet> initial = registerInitialGuides(s, List.of(GUIDE_A));
      int mob = spawnCombatMob(s);
      s.stageRoom().waves().bind(s, fx.catalog(), System.nanoTime());
      attachReprobeCallback(s, calls, clears, latch);
      s.stageRoom().waves().registerScripts(s, fx.actions(), initial);
      s.stageRoom().waves().onAllLoaded(s).run();
      need(!s.stageRoom().combat().onMonsterDeath(s, mob), "case1: clear should be blocked by waiting");
      need(!s.clearedSectors().contains(STAGE_SINGLE + "/" + SECTOR), "case1: sector cleared prematurely");
      return s;
    }).get(5, TimeUnit.SECONDS);
    need(latch.await(3, TimeUnit.SECONDS), "case1: scripted expiry reprobe did not trigger");
    verifyClearPacketsOnce(packets, "case1");
    channel.eventLoop().submit(() -> {
      need(calls.get() == 1 && clears.get() == 1, "case1: expected 1 callback & 1 clear");
      need(session.clearedSectors().contains(STAGE_SINGLE + "/" + SECTOR), "case1: clearedSectors missing");
    }).get(5, TimeUnit.SECONDS);
  }

  private static void case2TwoObjectsSequentialAndIdempotent(
      Fixture fx, Channel channel, LinkedBlockingQueue<Packet> packets) throws Exception {
    packets.clear();
    var calls = new AtomicInteger();
    var clears = new AtomicInteger();
    var latch = new CountDownLatch(1);
    Session session = channel.eventLoop().submit(() -> {
      Session s = createSession(fx, channel, "case2", STAGE_DUAL, "run-2");
      List<Packet> initial = registerInitialGuides(s, List.of(GUIDE_A, GUIDE_B));
      int mob = spawnCombatMob(s);
      s.stageRoom().waves().bind(s, fx.catalog(), System.nanoTime());
      attachReprobeCallback(s, calls, clears, latch);
      s.stageRoom().waves().registerScripts(s, fx.actions(), initial);
      s.stageRoom().waves().onAllLoaded(s).run();
      need(!s.stageRoom().combat().onMonsterDeath(s, mob), "case2: clear should be blocked by waiting");
      return s;
    }).get(5, TimeUnit.SECONDS);
    Thread.sleep(170L);
    need(calls.get() == 0 && packets.isEmpty(), "case2: first object expiry must not clear while second waits");
    need(latch.await(3, TimeUnit.SECONDS), "case2: second object expiry did not trigger clear");
    verifyClearPacketsOnce(packets, "case2");
    channel.eventLoop().submit(() -> {
      need(calls.get() == 1 && clears.get() == 1, "case2: expected exactly 1 callback & 1 clear");
      need(!CombatHandler.sendSectorClearProbe(session, "duplicate-probe"), "case2: duplicate probe returned true");
    }).get(5, TimeUnit.SECONDS);
    need(packets.isEmpty(), "case2: duplicate probe emitted packet");
  }

  private static void case3ExpiryWhileMonsterAliveThenKill(
      Fixture fx, Channel channel, LinkedBlockingQueue<Packet> packets) throws Exception {
    packets.clear();
    var calls = new AtomicInteger();
    var clears = new AtomicInteger();
    var firstEdge = new CountDownLatch(1);
    int[] mobHolder = new int[1];
    Session session = channel.eventLoop().submit(() -> {
      Session s = createSession(fx, channel, "case3", STAGE_SINGLE, "run-3");
      List<Packet> initial = registerInitialGuides(s, List.of(GUIDE_A));
      mobHolder[0] = spawnCombatMob(s);
      s.stageRoom().waves().bind(s, fx.catalog(), System.nanoTime());
      s.stageRoom().waves().onWaitingCleared(owner -> {
        calls.incrementAndGet();
        if (CombatHandler.sendSectorClearProbe(owner, "scripted-object-expiry")) {
          clears.incrementAndGet();
        }
        firstEdge.countDown();
      });
      s.stageRoom().waves().registerScripts(s, fx.actions(), initial);
      s.stageRoom().waves().onAllLoaded(s).run();
      return s;
    }).get(5, TimeUnit.SECONDS);
    need(firstEdge.await(3, TimeUnit.SECONDS), "case3: waiting cleared edge did not fire");
    channel.eventLoop().submit(() -> {
      need(calls.get() == 1 && clears.get() == 0, "case3: probe must return false while mob alive");
      need(!session.clearedSectors().contains(STAGE_SINGLE + "/" + SECTOR), "case3: premature clear");
      need(session.stageRoom().combat().onMonsterDeath(session, mobHolder[0]),
          "case3: normal kill after expiry should clear");
      need(session.clearedSectors().contains(STAGE_SINGLE + "/" + SECTOR), "case3: clearedSectors missing");
    }).get(5, TimeUnit.SECONDS);
    need(packets.isEmpty(), "case3: unexpected packet before normal kill");
  }

  private static void case4MultiWaveScriptedObjects(
      Fixture fx, Channel channel, LinkedBlockingQueue<Packet> packets) throws Exception {
    packets.clear();
    var calls = new AtomicInteger();
    var clears = new AtomicInteger();
    var firstEdge = new CountDownLatch(1);
    var secondClear = new CountDownLatch(1);
    int[] mobHolder = new int[1];
    Session session = channel.eventLoop().submit(() -> {
      Session s = createSession(fx, channel, "case4", STAGE_MULTI_WAVE, "run-4");
      List<Packet> initial = registerInitialGuides(s, List.of(GUIDE_A));
      mobHolder[0] = spawnCombatMob(s);
      s.stageRoom().waves().bind(s, fx.catalog(), System.nanoTime());
      s.stageRoom().waves().onWaitingCleared(owner -> {
        calls.incrementAndGet();
        if (!CombatHandler.sendSectorClearProbe(owner, "scripted-object-expiry")) {
          firstEdge.countDown();
          return;
        }
        clears.incrementAndGet();
        owner.channel().writeAndFlush(new Packet(OP_SECTOR_CLEAR, CombatHandler.buildSectorClear(0, "", false)));
        owner.channel().writeAndFlush(
            new Packet(OP_ENABLE_WARP_GATE, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
        secondClear.countDown();
      });
      s.stageRoom().waves().registerScripts(s, fx.actions(), initial);
      s.stageRoom().waves().onAllLoaded(s).run();
      return s;
    }).get(5, TimeUnit.SECONDS);
    need(firstEdge.await(3, TimeUnit.SECONDS), "case4: first wave scripted expiry did not fire");
    channel.eventLoop().submit(() -> {
      need(calls.get() == 1 && clears.get() == 0, "case4: first expiry should not clear with mob alive");
      emitScriptedReinforcement(session, GUIDE_B, "BeginB");
      need(!session.stageRoom().combat().onMonsterDeath(session, mobHolder[0]),
          "case4: kill during second scripted wave must be blocked");
    }).get(5, TimeUnit.SECONDS);
    need(secondClear.await(3, TimeUnit.SECONDS), "case4: second scripted wave expiry did not reprobe and clear");
    verifyClearPacketsOnce(packets, "case4");
    need(calls.get() == 2 && clears.get() == 1, "case4: expected 2 edge callbacks and 1 clear");
  }

  private static void case5StaleGenerationBlocked(
      Fixture fx, Channel channel, LinkedBlockingQueue<Packet> packets) throws Exception {
    packets.clear();
    var calls = new AtomicInteger();
    var clears = new AtomicInteger();
    channel.eventLoop().submit(() -> {
      Session s = createSession(fx, channel, "case5a", STAGE_SINGLE, "run-5a");
      List<Packet> initial = registerInitialGuides(s, List.of(GUIDE_A));
      int mob = spawnCombatMob(s);
      s.stageRoom().waves().bind(s, fx.catalog(), System.nanoTime());
      attachReprobeCallback(s, calls, clears, null);
      s.stageRoom().waves().registerScripts(s, fx.actions(), initial);
      s.stageRoom().waves().onAllLoaded(s).run();
      need(!s.stageRoom().combat().onMonsterDeath(s, mob), "case5a: clear should be blocked before switch");
      s.stageRoom().combat().setCurrentSector(s, "Sector02");
      s.stageRoom().waves().bind(s, fx.catalog(), System.nanoTime());
    }).get(5, TimeUnit.SECONDS);
    channel.eventLoop().submit(() -> {
      Session s = createSession(fx, channel, "case5b", STAGE_SINGLE, "run-5b");
      List<Packet> initial = registerInitialGuides(s, List.of(GUIDE_A));
      int mob = spawnCombatMob(s);
      s.stageRoom().waves().bind(s, fx.catalog(), System.nanoTime());
      attachReprobeCallback(s, calls, clears, null);
      s.stageRoom().waves().registerScripts(s, fx.actions(), initial);
      s.stageRoom().waves().onAllLoaded(s).run();
      need(!s.stageRoom().combat().onMonsterDeath(s, mob), "case5b: clear should be blocked before leave");
      s.leaveStageRoom();
    }).get(5, TimeUnit.SECONDS);
    Thread.sleep(300L);
    need(calls.get() == 0 && clears.get() == 0 && packets.isEmpty(),
        "case5: stale sector/room callback must be blocked with zero packets");
  }

  private static void case6DefaultNoCallbackNoCombatLockBlock(Fixture fx, Channel channel) throws Exception {
    int[] guideSerial = new int[1];
    Session session = channel.eventLoop().submit(() -> {
      Session s = createSession(fx, channel, "case6", STAGE_SINGLE, "run-6");
      List<Packet> initial = registerInitialGuides(s, List.of(GUIDE_A));
      guideSerial[0] = s.stageRoom().combat().baseSerial(0);
      s.stageRoom().waves().bind(s, fx.catalog(), System.nanoTime());
      s.stageRoom().waves().registerScripts(s, fx.actions(), initial);
      s.stageRoom().waves().onAllLoaded(s).run();
      return s;
    }).get(5, TimeUnit.SECONDS);
    synchronized (session.stageRoom().combat()) {
      channel.eventLoop().schedule(() -> {
        need(!session.stageRoom().combat().monsterSerials().containsKey(guideSerial[0]),
            "case6: scripted object did not unlink while combat monitor held");
        need(session.questNpcId(guideSerial[0]) == null,
            "case6: questNpcId not cleared while combat monitor held");
      }, 280L, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 清理临时目录失败不影响测试判定，仅尽力删除
        }
      });
    } catch (Exception ignored) {
      // 临时目录已不存在
    }
  }

  public static void main(String[] args) throws Exception {
    Fixture fx = buildFixture();
    var worker = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var server = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("stage-wave-scripted-reprobe");
    var packets = new LinkedBlockingQueue<Packet>();
    try {
      Channel listener = new ServerBootstrap().group(server).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel child) {
              child.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                  packets.add((Packet) msg);
                }
              });
            }
          }).bind(address).syncUninterruptibly().channel();
      Channel client = new Bootstrap().group(worker).channel(LocalChannel.class)
          .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
      case1SingleObjectAfterMonstersCleared(fx, client, packets);
      case2TwoObjectsSequentialAndIdempotent(fx, client, packets);
      case3ExpiryWhileMonsterAliveThenKill(fx, client, packets);
      case4MultiWaveScriptedObjects(fx, client, packets);
      case5StaleGenerationBlocked(fx, client, packets);
      case6DefaultNoCallbackNoCombatLockBlock(fx, client);
      client.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
      System.out.println("STAGE_WAVE_SCRIPTED_EXPIRY_CLEAR_REPROBE_REGRESSION passed (6/6 cases)");
    } finally {
      worker.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      server.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      fx.db().close();
      deleteTree(fx.dir());
    }
  }
}
