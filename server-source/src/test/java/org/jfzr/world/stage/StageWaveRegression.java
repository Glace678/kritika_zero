/* 【模块职责】验证波次引擎的时序、配额、外部条件、击杀消费、无放回池与转场房间身份。
 * 【上游入口与下游输出】UniversalStageRegression 提供真目录；合成谓词与真实多来路门并行核对。
 * 【线程模型与不变量】事实由测试显式提供，不当作真实击杀；嵌入式频道只验证本地房间，绝不连接外服。
 * 【安全修改指南（供人类与轻量 AI 阅读）】边界同时测试前一纳秒、等值点及重放，拒绝时不得消耗次数。
 */

package org.jfzr.world.stage;

import static org.jfzr.world.stage.UniversalStageRegression.require;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph.Condition;
import org.jfzr.world.stage.StageGraph.Endpoint;
import org.jfzr.world.stage.StageGraph.Key;
import org.jfzr.world.stage.StageGraph.Pool;
import org.jfzr.world.stage.StageGraph.Population;
import org.jfzr.world.stage.StageGraph.Trigger;
import org.jfzr.world.stage.StageWaveEngine.Facts;
import org.jfzr.world.stage.StageWaveEngine.Reason;

final class StageWaveRegression {
  private static final long SECOND = 1_000_000_000L;
  private static final Key FIRST = new Key(0, 0);
  private static final Key NEXT = new Key(0, 1);
  private static final Condition FREE = new Condition(
      0, 0, -1, "", "", "", "", 0, Set.of(), false, false);

  private StageWaveRegression() {}

  public static void main(String[] args) throws Exception {
    protocol();
    timing();
    conditions();
    scripted();
    pools();
    negativeDefinitions();
    failClosedClearGate();
    locationWaveClearGate();
    untriggerableAndMixedLocationClearGate();
    System.out.println("WAVE_REGRESSION standalone fail-closed and location-wave checks passed");
  }

  static void run(UniversalStageCatalog catalog, StageInfoDao dao) throws Exception {
    protocol();
    timing();
    conditions();
    scripted();
    pools();
    negativeDefinitions();
    failClosedClearGate();
    locationWaveClearGate();
    untriggerableAndMixedLocationClearGate();
    transfers(catalog, dao);
    StageTransferRegression.run(catalog);
    System.out.println("WAVE_REGRESSION conditions, timing, ownership, transfer and replay passed");
  }

  private static Trigger trigger(Key key, int repeats, long interval, Condition condition, boolean unique) {
    var actor = new Population(0, "creature", "", "NPC", "", "(1,2)", "(0,0,1)",
        new StageGraph.Point(1, 2), new StageGraph.Vector(0, 0, 1), false);
    return new Trigger(key, repeats, interval, false, false, unique, condition,
        List.of(new Pool(1, List.of(actor)), new Pool(2, List.of(actor, actor))));
  }

  private static StageWaveEngine engine(Trigger... steps) {
    Map<Key, Trigger> ordered = new LinkedHashMap<>();
    for (var step : steps) {
      ordered.put(step.key(), step);
    }
    var area = new StageGraph.Sector("room", "scene", false, 0.0, null, Map.of(),
        List.of(), ordered, WaveDependencies.build(List.of(), ordered));
    var stage = new StageGraph("fixture", "test", "STAGE", "", 1, area.id(), 0,
        4, 7, 0.9, 3, Set.of(), Map.of("crystal", 2), Map.of(area.id(), 15 * SECOND),
        Set.of("normal"), Map.of(area.id(), area), List.of());
    return new StageWaveEngine(stage, area.id());
  }

  private static Facts facts(long now) {
    return new Facts(now, 0, 0, Map.of(), false, Map.of());
  }

  private static void denied(StageWaveEngine engine, Key key, Facts facts, Reason reason) {
    int before = engine.completed(key);
    var plan = engine.plan(key, facts, () -> {
      throw new AssertionError("A rejected attempt consumed the random draw");
    });
    require(plan.reason() == reason && !plan.ready(), "expected " + reason + ", got " + plan.reason());
    if (reason != Reason.TIME) {
      require(plan.retryAfterNanos() == 0, "non-time gate scheduled");
    }
    try {
      engine.commit(plan);
      throw new AssertionError("rejected commit");
    } catch (IllegalStateException expected) {
      require(engine.completed(key) == before, "rejection mutated counter");
    }
  }

  private static void protocol() {
    var key = new Key(7, 42);
    for (int length : List.of(8, 9)) {
      var bytes = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN).putInt(7).putInt(42).array();
      require(key.equals(StageWaveProtocol.fields(bytes)), "request field order");
      var checked = StageRequestFixture.checked(0x59CB, bytes);
      require(key.equals(StageWaveProtocol.request(checked)), "native packet rejected");
      byte[] altered = checked.body().clone();
      altered[altered.length - 1] ^= 1;
      require(StageWaveProtocol.request(new Packet(0x59CB, altered)) == null, "damaged trailer accepted");
      if (length == 9) {
        bytes[8] = 1;
        require(key.equals(StageWaveProtocol.fields(bytes)), "native bool");
        bytes[8] = 2;
        require(StageWaveProtocol.fields(bytes) == null, "invalid bool");
      }
    }
    for (int size : List.of(11, 12)) {
      var body = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).putInt(7).putInt(42);
      if (size == 12) {
        body.put((byte) 1);
      }
      body.put((byte) 40).put((byte) 0xAA).put((byte) 0x55);
      var envelope = StageWaveProtocol.request(new Packet(0x59CB, body.array()));
      require(key.equals(envelope) == Boolean.getBoolean("jfzr.test.legacyUplinks"), "fixture envelope mode");
      if (size == 12) {
        body.put(8, (byte) 2);
        require(StageWaveProtocol.request(new Packet(0x59CB, body.array())) == null, "invalid bool with trailer");
      }
    }
    for (int size : List.of(0, 4, 7, 8, 9, 10, 11, 12, 13)) {
      require(StageWaveProtocol.request(new Packet(0x59CB, new byte[size])) == null, "invalid request size");
    }
    var negative = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(-1).array();
    require(StageWaveProtocol.fields(negative) == null, "negative group");
    var success = StageWaveProtocol.success(key);
    var failure = StageWaveProtocol.failure(key, 3);
    require(success.opcode() == 0xF8EC && success.bodyLength() == 8, "reply shape");
    require(failure.opcode() == 0x211C && failure.bodyLength() == 12, "failure shape");
    for (var packet : List.of(success, failure)) {
      var buf = ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN);
      require(buf.getInt() == 7 && buf.getInt() == 42, "wrong subindex in reply");
      if (buf.hasRemaining()) {
        require(buf.getInt() == 3, "wrong repeat count");
      }
    }
  }

  private static void timing() {
    var delayed = new Condition(2 * SECOND, SECOND, 0, "", "", "", "", 0, Set.of(), false, false);
    var engine = engine(trigger(FIRST, 2, 2 * SECOND, delayed, false), trigger(NEXT, 1, 0, delayed, false));
    denied(engine, NEXT, facts(0), Reason.OUT_OF_ORDER);
    denied(engine, FIRST, facts(-1), Reason.CLOCK);
    denied(engine, FIRST, new Facts(0, 1, 0, Map.of(), true, Map.of()), Reason.ABOVE_THRESHOLD);
    denied(engine, FIRST, facts(1), Reason.TIME);
    require(engine.plan(FIRST, facts(1), () -> 0).retryAfterNanos() == 1_999_999_999L, "time residual");
    var atStart = engine.plan(FIRST, facts(2 * SECOND), () -> 0);
    require(atStart.ready(), "first activation");
    engine.commit(atStart);
    try {
      engine.commit(atStart);
      throw new AssertionError("double commit");
    } catch (IllegalStateException expected) {
      require(engine.completed(FIRST) == 1, "duplicate advanced cursor");
    }
    denied(engine, FIRST, facts(2 * SECOND - 1), Reason.CLOCK);
    denied(engine, FIRST, facts(4 * SECOND - 1), Reason.TIME);
    engine.commit(engine.plan(FIRST, facts(4 * SECOND), () -> 0));
    denied(engine, FIRST, facts(4 * SECOND), Reason.EXHAUSTED);
    denied(engine, NEXT, facts(6 * SECOND - 1), Reason.TIME);
    engine.commit(engine.plan(NEXT, facts(6 * SECOND), () -> 0));
    require(engine.fronts().isEmpty(), "completed group still blocks clear");
    require(engine.overtimeDecrease(7 * SECOND) == 0, "race cutoff");
    require(engine.overtimeDecrease(7 * SECOND + 1) == 0.9, "race penalty not applied to projection");
    denied(engine, new Key(7, 99), facts(1), Reason.UNKNOWN);
  }

  private static void conditions() {
    var condition = new Condition(SECOND, 0, 2, "quest", "altar", "end", "EVENT",
        2, Set.of("a", "b"), true, true);
    var engine = engine(trigger(FIRST, 1, 0, condition, false), trigger(NEXT, 1, 0, condition, false));
    var kills = Map.of("altar", 1, "a", 1, "b", 1);
    var event = Map.of("EVENT", SECOND);
    denied(engine, FIRST, new Facts(1, 0, 0, kills, false, event), Reason.QUEST);
    denied(engine, FIRST, new Facts(1, 0, 0, kills, true, Map.of()), Reason.EVENT);
    denied(engine, FIRST, new Facts(SECOND, 0, 0, Map.of(), true, event), Reason.DESTROYED);
    denied(engine, FIRST, new Facts(SECOND, 0, 0, Map.of("altar", 1, "a", 1), true, event), Reason.KILLS);
    denied(engine, FIRST, new Facts(SECOND, 0, 0, Map.of("end", 1), true, event), Reason.ENDED);
    denied(engine, FIRST, new Facts(SECOND, 0, 0, Map.of("crystal", 2), true, event), Reason.PROTECTED_ACTOR);
    denied(engine, FIRST, new Facts(SECOND, 0, 3, kills, true, event), Reason.PLAYER_DEATHS);
    denied(engine, FIRST, new Facts(15 * SECOND, 0, 0, kills, true, event), Reason.DEADLINE);
    denied(engine, FIRST, new Facts(2 * SECOND - 1, 0, 0, kills, true, event), Reason.TIME);
    engine.commit(engine.plan(FIRST, new Facts(2 * SECOND, 2, 0, kills, true, event), () -> .5));
    denied(engine, NEXT, new Facts(3 * SECOND, 0, 0, kills, true, event), Reason.KILLS);
    var more = new Facts(3 * SECOND, 0, 0, Map.of("altar", 1, "a", 3, "b", 1), true, event);
    engine.commit(engine.plan(NEXT, more, () -> .5));
    require(engine.completed(NEXT) == 1, "new credits not usable");
  }

  private static void scripted() {
    var condition = new Condition(0, 0, -1, "", "note", "", "", 1, Set.of("note"), false, false);
    var engine = engine(trigger(FIRST, 1, 0, condition, false));
    var facts = new Facts(0, 0, 0, Map.of(), false, Map.of(), Set.of("note"));
    denied(engine, FIRST, facts, Reason.KILLS);
    require(!engine.fronts().getFirst().pending(Map.of(), Set.of("note")), "scripted object counted as a kill");
    var actual = new Facts(0, 0, 0, Map.of("note", 1), false, Map.of());
    require(engine.plan(FIRST, actual, () -> 0).ready(), "genuine kill rejected");
  }

  private static void pools() {
    var engine = engine(trigger(FIRST, -1, SECOND, FREE, true));
    require(engine.fronts().isEmpty(), "infinite reinforcements permanently blocked clear");
    var left = engine.plan(FIRST, facts(0), () -> .32);
    var right = engine.plan(FIRST, facts(0), () -> .34);
    require(left.pool() == 0 && right.pool() == 1, "unnormalized probability");
    engine.commit(left);
    try {
      engine.commit(right);
      throw new AssertionError("committed stale alternative");
    } catch (IllegalStateException expected) {
      require(engine.completed(FIRST) == 1, "stale cursor mutated");
    }
    denied(engine, FIRST, new Facts(1, 3, 0, Map.of(), true, Map.of()), Reason.NO_CAPACITY);
    var second = engine.plan(FIRST, facts(SECOND), () -> 0);
    require(second.pool() == 1, "repeated pool within a cycle");
    engine.commit(second);
    require(engine.plan(FIRST, facts(2 * SECOND), () -> 0).pool() == 0, "pool cycle not reset");
    for (double invalid : new double[] {-1, 1, Double.NaN, Double.POSITIVE_INFINITY}) {
      try {
        engine.plan(FIRST, facts(2 * SECOND), () -> invalid);
        throw new AssertionError("invalid draw");
      } catch (IllegalArgumentException expected) {
        require(engine.completed(FIRST) == 2, "invalid draw mutated cursor");
      }
    }
  }

  private static void negativeDefinitions() {
    try {
      trigger(FIRST, -1, 0, FREE, false);
      throw new AssertionError("unbounded zero-time trigger");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("pacing"), "wrong unbounded trigger rejection");
    }
    try {
      new Condition(0, 0, -1, "", "", "", "", 2, Set.of(), false, false);
      throw new AssertionError("missing kill targets");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("threshold"), "invalid counter rejection");
    }
  }

  static Session session(EmbeddedChannel channel, String id, String sector) {
    var session = new Session("wave-regression", channel, Stage.GAME);
    session.characterId(1);
    session.currentStage(id);
    session.combatSector(sector);
    session.dungeonRunId("local-first-run");
    session.playerSerial(77);
    byte[] actor = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(77).array();
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, actor);
    return session;
  }

  private static void transfers(UniversalStageCatalog catalog, StageInfoDao dao) {
    var multi = new HashSet<Endpoint>();
    var stages = new HashSet<String>();
    int paths = 0;
    for (var stage : catalog.records()) {
      var arrivals = new HashMap<Endpoint, List<Endpoint>>();
      for (var link : stage.links()) {
        var pair = link.endpoints();
        if (pair.size() == 2 && pair.stream().allMatch(end -> StagePortals.contains(stage, end))) {
          arrivals.computeIfAbsent(pair.getFirst(), key -> new ArrayList<>()).add(pair.getLast());
          arrivals.computeIfAbsent(pair.getLast(), key -> new ArrayList<>()).add(pair.getFirst());
        }
      }
      for (var entry : arrivals.entrySet()) {
        if (entry.getValue().size() > 1) {
          var to = entry.getKey();
          multi.add(to);
          stages.add(to.stage());
          for (var from : entry.getValue()) {
            transfer(dao, to, from, paths++ % 2 == 0);
          }
        }
      }
    }
    require(multi.size() == 9 && stages.size() == 3, "unexpected convergence corpus");
    System.out.println("MULTI_PORTAL stages=" + stages.size() + " gates=" + multi.size() + " paths=" + paths);
  }

  private static void transfer(StageInfoDao dao, Endpoint to, Endpoint from, boolean tailFirst) {
    var channel = new EmbeddedChannel();
    try {
      var session = session(channel, to.stage(), to.sector());
      var room = session.stageRoom();
      room.waves().bind(session, dao.catalog(), System.nanoTime());
      var history = room.transfers();
      var target = new StageInfoDao.Destination(to.stage(), to.sector(), to.gate());
      session.pendingSectorName(to.sector());
      session.pendingSectorTail(new int[6]);
      history.begin(session, from.sector(), from.gate(), target);
      require(dao.destination(to.stage(), to.sector(), to.gate()) == null, "guessed return route");
      require(!room.waves().mayTransfer(session, room.combat(), to.stage(), to.sector()),
          "pending transfer repeated");
      if (tailFirst) {
        session.pendingSectorTail(null);
        history.tailSent(session);
      } else {
        session.pendingSectorName(null);
        history.actorsLoaded(session);
      }
      require(history.previous(session, to.gate()) == null, "one-sided acknowledgement");
      session.pendingSectorName(null);
      session.pendingSectorTail(null);
      history.actorsLoaded(session);
      history.tailSent(session);
      session.clearedSectors().add(to.stage() + "/" + to.sector());
      require(room.waves().mayTransfer(session, room.combat(), to.stage(), to.sector()), "valid return rejected");
      var prior = history.previous(session, to.gate());
      var actual = dao.destination(to.stage(), to.sector(), to.gate(), prior);
      require(from.equals(prior) && actual != null && actual.sectorId().equals(from.sector())
          && actual.gateId().equals(from.gate()), "wrong proven return");
      require(history.previous(session, "unrelated-gate") == null, "unrelated return");
      history.cancel();
      require(history.previous(session, to.gate()) == null, "canceled return retained");
      session.pendingSectorName(to.sector());
      history.begin(session, from.sector(), from.gate(), target);
      session.pendingSectorName(null);
      history.tailSent(session);
      history.actorsLoaded(session);
      session.dungeonRunId("new-run");
      require(history.previous(session, to.gate()) == null, "cross-run route retained");
      session.leaveStageRoom();
      require(!room.waves().mayTransfer(session, room.combat(), to.stage(), to.sector()), "old room transfer");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void failClosedClearGate() throws Exception {
    Path root = Files.createTempDirectory("wave-fail-closed-");
    var channel = new EmbeddedChannel();
    try {
      Path dbDir = root.resolve("Common/Database");
      Files.createDirectories(dbDir.resolve("Stage"));
      Files.createDirectories(dbDir.resolve("NpcList"));
      Files.writeString(dbDir.resolve("Stage/FailClosedStage.xml"),
          """
          <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="FailClosedStage"/><StageType value="Normal"/><StartingSectorId value="Sector01"/>
          <StartingPosition value="(0,0)"/><Level value="1"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="/Test/S1"/><SectorCenterPosition value="(0,0,0)"/>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector02"/><SectorPath value="/Test/S2"/><SectorCenterPosition value="(0,0,0)"/>
              <IsBossSector value="true"/>
            </item>
          </Sectors></item></Stage></allm>
          """);
      Files.writeString(dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/FailClosedStage.xml\"/></StageList></allm>");
      Files.writeString(dbDir.resolve("NpcList/TestMob.xml"),
          "<allm><Npc><item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item></Npc></allm>");
      NpcClassifier.bindResourceRoot(root.toString());
      var catalog = UniversalStageCatalog.load(root);

      var session = session(channel, "FailClosedStage", "Sector01");
      var room = session.stageRoom();
      var waves = room.waves();
      var combat = room.combat();

      // 1. Unbound dungeon room must fail-closed on needsClearCheck, blocksClear, passage, and clear probes.
      require(!waves.isBound(session), "unbound room must report isBound=false");
      require(!waves.isBound(null) && !waves.needsClearCheck(null) && !waves.blocksClear(null, Map.of()),
          "null session must return false");
      require(waves.needsClearCheck(session), "unbound dungeon room must require clear check");
      require(waves.blocksClear(session, Map.of()), "unbound dungeon room must block clear");
      require(waves.passage(session, combat, "FailClosedStage", "Sector01")
          == StageWaveRuntime.Passage.STALE_BINDING, "unbound passage must be STALE_BINDING");

      int serial = combat.baseSerial(0);
      session.questNpc(serial, "TestMob");
      combat.noteFrame(session, 0, 0xF704,
          StageCombatState.buildCreatePopInfoNpc(0, serial, session.playerSerial(), 100, 100));
      session.combatMonsterHp(serial, 0);
      require(!combat.onMonsterDeath(session, serial), "unbound ordinary sector must not clear");
      require(session.clearedSectors().isEmpty(), "unbound ordinary sector must not record clearedSectors");

      session.combatSector("Sector02");
      session.combatBossSector(true);
      combat.setBossSerial(9901);
      require(!combat.onMonsterDeath(session, 9901) && !combat.settlementDone(),
          "unbound boss sector must not publish settlement");

      // 2. Village exemption must not fail-closed.
      session.villageEntry(true);
      require(!waves.needsClearCheck(session) && !waves.blocksClear(session, Map.of()),
          "village session must not be blocked by dungeon clear gate");
      session.villageEntry(false);

      // 3. Stale/mismatched binding must fail-closed.
      waves.bind(session, catalog, System.nanoTime());
      require(waves.isBound(session), "bound boss sector must report isBound=true");
      require(!waves.needsClearCheck(session) && !waves.blocksClear(session, Map.of()),
          "bound unguarded sector must not block clear");

      session.dungeonRunId("mismatched-run");
      require(!waves.isBound(session), "run mismatch must report isBound=false");
      require(waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "run mismatch must fail-closed");
      require(!combat.sendSectorClearProbe(session, "stale-run") && !combat.settlementDone(),
          "run mismatch must block boss settlement");

      session.dungeonRunId("local-first-run");
      combat.resetSectorClear();
      require(!waves.isBound(session) && waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "entryGeneration bump must fail-closed");

      waves.bind(session, catalog, System.nanoTime());
      session.leaveStageRoom();
      require(!waves.isBound(session) && waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "old room runtime after leaveStageRoom must fail-closed");
    } finally {
      channel.finishAndReleaseAll();
      deleteRecursively(root);
    }
  }

  private static void locationWaveClearGate() throws Exception {
    Path root = Files.createTempDirectory("wave-location-gate-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    var channel = new EmbeddedChannel();
    GameContext context = null;
    Database db = null;
    try {
      Path dbDir = resources.resolve("Common/Database");
      Files.createDirectories(dbDir.resolve("Stage"));
      Files.createDirectories(dbDir.resolve("NpcList"));
      Files.writeString(dbDir.resolve("Stage/LocGateStage.xml"),
          """
          <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="LocGateStage"/><StageType value="Normal"/><StartingSectorId value="Sector01"/>
          <StartingPosition value="(0,0)"/><Level value="1"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="/Test/LocS1"/><SectorCenterPosition value="(0,0,0)"/>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="TestMob"/><Position value="(2,0)"/><Direction value="(0,0,1)"/>
                </item>
              </PopInfos>
              <SectorSpecificEvents>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="LocEvt01"/>
                  <Condition>
                    <SpecificConditionType value="ENTER_LOCATION"/>
                    <MonsterCount value="0"/>
                    <LocationConditions>
                      <item><Position value="(10,10)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                    </LocationConditions>
                  </Condition>
                  <Achieve>
                    <CreateMonsterInfos>
                      <item><NpcId value="LocMob"/><Position value="(10,10)"/><Direction value="(0,0,1)"/></item>
                    </CreateMonsterInfos>
                  </Achieve>
                </item>
              </SectorSpecificEvents>
            </item>
          </Sectors></item></Stage></allm>
          """);
      Files.writeString(dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/LocGateStage.xml\"/></StageList></allm>");
      Files.writeString(dbDir.resolve("NpcList/TestMob.xml"),
          "<allm><Npc>"
              + "<item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
              + "<item><Id value=\"LocMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
              + "</Npc></allm>");

      db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      db.applySchema();
      try (Connection c = db.open(); Statement s = c.createStatement()) {
        s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Condition_SpecificConditionType TEXT, Condition_MonsterCount TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS LocationConditionInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Position TEXT, Range TEXT, UserCount TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS CreateMonsterInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
        s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
        s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
        s.execute("INSERT INTO StageInfo(row_id,Id,StageType,StartingSectorId,StartingPosition,Level) VALUES(1,'LocGateStage','STAGE','Sector01','(0,0)','1')");
        s.execute("INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,SectorCenterPosition,SectorPath,IsBossSector) VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','/Test/LocS1','false')");
        s.execute("INSERT INTO SectorSpecificEventInfo VALUES(1,'Sector','1','0','LocEvt01','ENTER_LOCATION','0')");
        s.execute("INSERT INTO LocationConditionInfo VALUES(1,'SectorSpecificEventInfo','1','0','(10,10)','(4,4)','1')");
        s.execute("INSERT INTO CreateMonsterInfo VALUES(1,'SectorSpecificEventInfo','1','0','LocMob','(10,10)','(0,0,1)','')");
        s.execute("INSERT INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
        s.execute("INSERT INTO Npc VALUES(2,'','LocMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
        s.execute("INSERT INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0),('LocMob',0,120,1.0,0.0)");
      }
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      var config = new ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
          "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          SoloBalance.VANILLA);
      Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      context = ctor.newInstance(config, db);

      var session = session(channel, "LocGateStage", "Sector01");
      var room = session.stageRoom();
      var combat = room.combat();
      var waves = room.waves();
      waves.bind(session, context.stageInfos().catalog(), System.nanoTime());

      // Untriggered location wave must block clear and passage even after initial mob is defeated.
      require(waves.isBound(session), "location sector must be bound");
      require(waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "untriggered location wave must block clear");
      require(waves.passage(session, combat, "LocGateStage", "Sector01")
          == StageWaveRuntime.Passage.WAVE_OR_OBJECT,
          "untriggered location wave must report Passage.WAVE_OR_OBJECT");

      int initialSerial = combat.baseSerial(0);
      session.questNpc(initialSerial, "TestMob");
      combat.noteFrame(session, 0, 0xF704,
          StageCombatState.buildCreatePopInfoNpc(0, initialSerial, session.playerSerial(), 100, 100));
      session.combatMonsterHp(initialSerial, 0);
      require(!combat.onMonsterDeath(session, initialSerial),
          "defeating initial mob without triggering location wave must not clear sector");
      require(combat.sectorAliveCount() == 0 && session.clearedSectors().isEmpty(),
          "sector must remain uncleared while location wave is untriggered");
      require(waves.blocksClear(session, Map.of())
          && waves.passage(session, combat, "LocGateStage", "Sector01")
              == StageWaveRuntime.Passage.WAVE_OR_OBJECT,
          "bypassing location trigger must still block clear and passage");

      // Trigger location wave, verify snapshot refreshed and spawned mob keeps sector alive until killed.
      require(waves.authoritativeLocation(context, session, 10.0, 10.0) == 1,
          "location wave must spawn 1 actor");
      require(!waves.blocksClear(session, Map.of()),
          "blocksClear must clear once all location waves are triggered");
      require(waves.passage(session, combat, "LocGateStage", "Sector01")
          == StageWaveRuntime.Passage.LIVING_ACTORS,
          "alive location actor must report Passage.LIVING_ACTORS");

      int locSerial = combat.monsterSerials().keySet().stream()
          .filter(serial -> serial != initialSerial && "LocMob".equals(session.questNpcId(serial)))
          .findFirst()
          .orElseThrow(() -> new AssertionError("spawned LocMob serial missing"));
      session.combatMonsterHp(locSerial, 0);
      require(combat.onMonsterDeath(session, locSerial),
          "defeating all triggered location actors must clear sector");
      require(session.clearedSectors().contains("LocGateStage/Sector01"),
          "cleared sector must be recorded after location wave cleared");
      require(waves.passage(session, combat, "LocGateStage", "Sector01")
          == StageWaveRuntime.Passage.READY,
          "passage must become READY after all location actors are cleared");
    } finally {
      channel.finishAndReleaseAll();
      if (context != null) {
        context.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void untriggerableAndMixedLocationClearGate() throws Exception {
    Path root = Files.createTempDirectory("wave-location-filter-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    GameContext context = null;
    Database db = null;
    try {
      writeLocationFilterFixtureXml(resources);
      db = buildLocationFilterFixtureDb(dbPath);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      var config = new ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
          "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          SoloBalance.VANILLA);
      Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      context = ctor.newInstance(config, db);

      verifyUntriggerableOnlySector(context);
      verifyMixedLocationSector(context);
    } finally {
      if (context != null) {
        context.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void writeLocationFilterFixtureXml(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/LocFilterStage.xml"),
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="LocFilterStage"/><StageType value="Normal"/><StartingSectorId value="SectorUntriggable"/>
        <StartingPosition value="(0,0)"/><Level value="1"/>
        <Sectors>
          <item type="Apple::Sdb::Sector">
            <Id value="SectorUntriggable"/><SectorPath value="/Test/LocFilter1"/><SectorCenterPosition value="(0,0,0)"/>
            <PopInfos>
              <item type="Apple::Sdb::SectorInfo::PopInfo">
                <NpcId value="TestMob"/><Position value="(2,0)"/><Direction value="(0,0,1)"/>
              </item>
            </PopInfos>
            <SectorSpecificEvents>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="MultiUserEvt"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="0"/>
                  <LocationConditions>
                    <item><Position value="(10,10)"/><Range value="(4,4)"/><UserCount value="2"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve>
                  <CreateMonsterInfos>
                    <item><NpcId value="LocMob"/><Position value="(10,10)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos>
                </Achieve>
              </item>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="MonsterCondEvt"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="1"/>
                  <LocationConditions>
                    <item><Position value="(20,20)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve>
                  <CreateMonsterInfos>
                    <item><NpcId value="LocMob"/><Position value="(20,20)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos>
                </Achieve>
              </item>
            </SectorSpecificEvents>
          </item>
          <item type="Apple::Sdb::Sector">
            <Id value="SectorMixed"/><SectorPath value="/Test/LocFilter2"/><SectorCenterPosition value="(0,0,0)"/>
            <PopInfos>
              <item type="Apple::Sdb::SectorInfo::PopInfo">
                <NpcId value="TestMob"/><Position value="(2,0)"/><Direction value="(0,0,1)"/>
              </item>
            </PopInfos>
            <SectorSpecificEvents>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="TriggerableEvt"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="0"/>
                  <LocationConditions>
                    <item><Position value="(10,10)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve>
                  <CreateMonsterInfos>
                    <item><NpcId value="LocMob"/><Position value="(10,10)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos>
                </Achieve>
              </item>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="MixedMultiUserEvt"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="0"/>
                  <LocationConditions>
                    <item><Position value="(15,15)"/><Range value="(4,4)"/><UserCount value="2"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve>
                  <CreateMonsterInfos>
                    <item><NpcId value="LocMob"/><Position value="(15,15)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos>
                </Achieve>
              </item>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="MixedMonsterCondEvt"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="1"/>
                  <LocationConditions>
                    <item><Position value="(20,20)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve>
                  <CreateMonsterInfos>
                    <item><NpcId value="LocMob"/><Position value="(20,20)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos>
                </Achieve>
              </item>
            </SectorSpecificEvents>
          </item>
        </Sectors></item></Stage></allm>
        """);
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/LocFilterStage.xml\"/></StageList></allm>");
    Files.writeString(dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc>"
            + "<item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "<item><Id value=\"LocMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "</Npc></allm>");
  }

  private static Database buildLocationFilterFixtureDb(Path dbPath) throws Exception {
    var db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Condition_SpecificConditionType TEXT, Condition_MonsterCount TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS LocationConditionInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Position TEXT, Range TEXT, UserCount TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS CreateMonsterInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
      s.execute("INSERT INTO StageInfo(row_id,Id,StageType,StartingSectorId,StartingPosition,Level) VALUES(1,'LocFilterStage','STAGE','SectorUntriggable','(0,0)','1')");
      s.execute("INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,SectorCenterPosition,SectorPath,IsBossSector) VALUES(1,'StageInfo','1','0','SectorUntriggable','(0,0,0)','/Test/LocFilter1','false')");
      s.execute("INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,SectorCenterPosition,SectorPath,IsBossSector) VALUES(2,'StageInfo','1','1','SectorMixed','(0,0,0)','/Test/LocFilter2','false')");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(1,'Sector','1','0','MultiUserEvt','ENTER_LOCATION','0')");
      s.execute("INSERT INTO LocationConditionInfo VALUES(1,'SectorSpecificEventInfo','1','0','(10,10)','(4,4)','2')");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(1,'SectorSpecificEventInfo','1','0','LocMob','(10,10)','(0,0,1)','')");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(2,'Sector','1','1','MonsterCondEvt','ENTER_LOCATION','1')");
      s.execute("INSERT INTO LocationConditionInfo VALUES(2,'SectorSpecificEventInfo','2','0','(20,20)','(4,4)','1')");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(2,'SectorSpecificEventInfo','2','0','LocMob','(20,20)','(0,0,1)','')");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(3,'Sector','2','0','TriggerableEvt','ENTER_LOCATION','0')");
      s.execute("INSERT INTO LocationConditionInfo VALUES(3,'SectorSpecificEventInfo','3','0','(10,10)','(4,4)','1')");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(3,'SectorSpecificEventInfo','3','0','LocMob','(10,10)','(0,0,1)','')");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(4,'Sector','2','1','MixedMultiUserEvt','ENTER_LOCATION','0')");
      s.execute("INSERT INTO LocationConditionInfo VALUES(4,'SectorSpecificEventInfo','4','0','(15,15)','(4,4)','2')");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(4,'SectorSpecificEventInfo','4','0','LocMob','(15,15)','(0,0,1)','')");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(5,'Sector','2','2','MixedMonsterCondEvt','ENTER_LOCATION','1')");
      s.execute("INSERT INTO LocationConditionInfo VALUES(5,'SectorSpecificEventInfo','5','0','(20,20)','(4,4)','1')");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(5,'SectorSpecificEventInfo','5','0','LocMob','(20,20)','(0,0,1)','')");
      s.execute("INSERT INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT INTO Npc VALUES(2,'','LocMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0),('LocMob',0,120,1.0,0.0)");
    }
    return db;
  }

  private static void verifyUntriggerableOnlySector(GameContext context) {
    var channel = new EmbeddedChannel();
    try {
      var session = session(channel, "LocFilterStage", "SectorUntriggable");
      var room = session.stageRoom();
      var combat = room.combat();
      var waves = room.waves();
      waves.bind(session, context.stageInfos().catalog(), System.nanoTime());

      // 仅含不可触发区域事件时不得阻断清场，且踩入 UserCount=1, MonsterCount=1 区域不会触发或增加计数。
      require(waves.isBound(session), "untriggerable sector must be bound");
      require(!waves.needsClearCheck(session) && !waves.blocksClear(session, Map.of()),
          "untriggerable-only location events must not block clear");
      require(waves.authoritativeLocation(context, session, 20.0, 20.0) == 0,
          "monsters>0 location event must not trigger");
      require(waves.onValidatedPosition(context, session, 20.0, 20.0) == 0,
          "onValidatedPosition must short-circuit when no triggerable location remains");
      require(waves.authoritativeLocation(context, session, 10.0, 10.0) == 0,
          "users>1 location event must not trigger");
      require(waves.confirmedLocationCount(session) == 0,
          "untriggerable location events must not increment confirmedLocationCount");

      int initialSerial = combat.baseSerial(0);
      session.questNpc(initialSerial, "TestMob");
      combat.noteFrame(session, 0, 0xF704,
          StageCombatState.buildCreatePopInfoNpc(0, initialSerial, session.playerSerial(), 100, 100));
      session.combatMonsterHp(initialSerial, 0);
      require(combat.onMonsterDeath(session, initialSerial),
          "defeating initial mob in untriggable-only sector must clear sector");
      require(session.clearedSectors().contains("LocFilterStage/SectorUntriggable"),
          "untriggerable-only sector must be recorded as cleared");
      require(waves.passage(session, combat, "LocFilterStage", "SectorUntriggable")
          == StageWaveRuntime.Passage.READY,
          "untriggerable-only sector passage must become READY after initial mob dies");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMixedLocationSector(GameContext context) {
    var channel = new EmbeddedChannel();
    try {
      var session = session(channel, "LocFilterStage", "SectorMixed");
      var room = session.stageRoom();
      var combat = room.combat();
      var waves = room.waves();
      waves.bind(session, context.stageInfos().catalog(), System.nanoTime());

      // 混合扇区在可触发事件未触发前仍须阻断清场与开门。
      require(waves.isBound(session), "mixed sector must be bound");
      require(waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "mixed sector must block clear before triggerable location event fires");
      require(waves.passage(session, combat, "LocFilterStage", "SectorMixed")
          == StageWaveRuntime.Passage.WAVE_OR_OBJECT,
          "mixed sector must report Passage.WAVE_OR_OBJECT before triggerable event fires");

      int initialSerial = combat.baseSerial(0);
      session.questNpc(initialSerial, "TestMob");
      combat.noteFrame(session, 0, 0xF704,
          StageCombatState.buildCreatePopInfoNpc(0, initialSerial, session.playerSerial(), 100, 100));
      session.combatMonsterHp(initialSerial, 0);
      require(!combat.onMonsterDeath(session, initialSerial),
          "defeating initial mob before triggerable event must not clear mixed sector");
      require(waves.authoritativeLocation(context, session, 20.0, 20.0) == 0
          && waves.confirmedLocationCount(session) == 0,
          "stepping into untriggable rectangle must not trigger or advance location count");
      require(waves.blocksClear(session, Map.of())
          && waves.passage(session, combat, "LocFilterStage", "SectorMixed")
              == StageWaveRuntime.Passage.WAVE_OR_OBJECT,
          "mixed sector must stay blocked until triggerable event fires");

      // 触发唯一可触发事件并击杀刷出怪物后立即清场，不被不可触发事件拖死。
      require(waves.authoritativeLocation(context, session, 10.0, 10.0) == 1,
          "triggerable location event in mixed sector must spawn 1 actor");
      require(waves.confirmedLocationCount(session) == 1,
          "confirmedLocationCount must record only the triggerable event");
      require(!waves.blocksClear(session, Map.of()),
          "blocksClear must clear once the only triggerable location event fires");
      require(waves.onValidatedPosition(context, session, 20.0, 20.0) == 0,
          "onValidatedPosition must short-circuit after all triggerable events fired");
      require(waves.passage(session, combat, "LocFilterStage", "SectorMixed")
          == StageWaveRuntime.Passage.LIVING_ACTORS,
          "alive location actor in mixed sector must report Passage.LIVING_ACTORS");

      int locSerial = combat.monsterSerials().keySet().stream()
          .filter(serial -> serial != initialSerial && "LocMob".equals(session.questNpcId(serial)))
          .findFirst()
          .orElseThrow(() -> new AssertionError("spawned LocMob serial missing in mixed sector"));
      session.combatMonsterHp(locSerial, 0);
      require(combat.onMonsterDeath(session, locSerial),
          "defeating triggerable location actor must clear mixed sector immediately");
      require(session.clearedSectors().contains("LocFilterStage/SectorMixed"),
          "mixed sector must be recorded as cleared");
      require(waves.passage(session, combat, "LocFilterStage", "SectorMixed")
          == StageWaveRuntime.Passage.READY,
          "mixed sector passage must become READY without waiting for untriggable events");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
      });
    } catch (Exception ignored) {
    }
  }
}
