/* 【模块职责】验证波次引擎的时序、配额、外部条件、击杀消费、无放回池与转场房间身份。
 * 【上游入口与下游输出】UniversalStageRegression 提供真目录；合成谓词与真实多来路门并行核对。
 * 【线程模型与不变量】事实由测试显式提供，不当作真实击杀；嵌入式频道只验证本地房间，绝不连接外服。
 * 【安全修改指南（供人类与轻量 AI 阅读）】边界同时测试前一纳秒、等值点及重放，拒绝时不得消耗次数。
 */

package org.jfzr.world.stage;

import static org.jfzr.world.stage.UniversalStageRegression.require;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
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

public final class StageWaveRegression {
  private static final long SECOND = 1_000_000_000L;
  private static final Key FIRST = new Key(0, 0);
  private static final Key NEXT = new Key(0, 1);
  private static final Condition FREE = new Condition(
      0, 0, -1, "", "", "", "", 0, Set.of(), false, false);

  private StageWaveRegression() {}

  public static void main(String[] args) {
    protocol();
    timing();
    conditions();
    scripted();
    pools();
    negativeDefinitions();
    failClosedAndLocationGuards();
    System.out.println("WAVE_REGRESSION standalone adversarial checks passed");
  }

  static void run(UniversalStageCatalog catalog, StageInfoDao dao) {
    protocol();
    timing();
    conditions();
    scripted();
    pools();
    negativeDefinitions();
    failClosedAndLocationGuards();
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

  private static void failClosedAndLocationGuards() {
    Path root = null;
    try {
      root = Files.createTempDirectory("stage-wave-guard-");
      Path res = root.resolve("res");
      writeGuardResources(res);
      Path dbPath = root.resolve("guard.db");
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", res.toString());
      NpcClassifier.bindResourceRoot(res.toString());
      WaveSpawner.bindResourceRoot(res.toString());
      try (var db = new Database(dbPath.toString())) {
        db.applySchema();
        seedGuardDb(db);
        Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (var ctx = ctor.newInstance(ServerConfig.load(), db)) {
          verifyLocationClearAndPortalGuard(ctx);
          verifyFailClosedOnMismatchAndInvalidate(ctx);
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("failClosedAndLocationGuards failed", failure);
    } finally {
      deleteTempTree(root);
    }
  }

  private static void verifyLocationClearAndPortalGuard(GameContext ctx) {
    var channel = new EmbeddedChannel();
    try {
      var session = session(channel, "LocGuardStage", "Sector01");
      var room = session.stageRoom();
      var combat = room.combat();
      var waves = room.waves();
      require(!waves.needsClearCheck(session) && !waves.blocksClear(session, Map.of()),
          "fresh unbound room must stay open");
      waves.bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      var initialNpc = new WaveSpawner.WaveNpc("GuardMob", 10, 0, 0, 0, 1, 0, "", 1, 1, 1, 100);
      combat.noteFrame(session, 1, 0x6D54, WaveSpawner.buildCreateNpc(initialNpc, 8001, session.playerSerial()));
      require(waves.needsClearCheck(session), "untriggered location must require clear check");
      require(waves.blocksClear(session, combat.defeatedWaveNpcCounts(session)),
          "untriggered location must block clear");
      require(waves.passage(session, combat, "LocGuardStage", "Sector01")
          == StageWaveRuntime.Passage.WAVE_OR_OBJECT, "untriggered location must block passage");
      session.combatMonsterHp(8001, 0);
      require(!combat.onMonsterDeath(session, 8001),
          "killing initial mob must not clear sector before location wave");
      require(waves.onValidatedPosition(ctx, session, 50.0, 0.0) == 1, "location wave must spawn");
      int spawnedSerial = decodeSpawnedSerial(channel);
      require(!waves.blocksClear(session, combat.defeatedWaveNpcCounts(session)),
          "snapshot must clear remainingLocations after spawn");
      require(waves.passage(session, combat, "LocGuardStage", "Sector01")
          == StageWaveRuntime.Passage.LIVING_ACTORS, "living location mob must block passage");
      session.combatMonsterHp(spawnedSerial, 0);
      require(combat.onMonsterDeath(session, spawnedSerial), "killing location mob must clear sector");
      require(waves.passage(session, combat, "LocGuardStage", "Sector01")
          == StageWaveRuntime.Passage.READY, "passage must be READY after location wave cleared");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyFailClosedOnMismatchAndInvalidate(GameContext ctx) throws Exception {
    var bossNpc = new WaveSpawner.WaveNpc("GuardMob", 22, 0, 0, 0, 1, 0, "", 1, 1, 1, 100);
    var channel = new EmbeddedChannel();
    try {
      var session = session(channel, "LocGuardStage", "Sector02");
      var combat = session.stageRoom().combat();
      var waves = session.stageRoom().waves();
      waves.bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      combat.noteFrame(session, 1, 0x6D54, WaveSpawner.buildCreateNpc(bossNpc, 8101, session.playerSerial()));
      combat.setBossSerial(8101);
      session.dungeonRunId("tampered-run-id");
      require(waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "runId mismatch must fail-closed");
      session.combatMonsterHp(8101, 0);
      require(!combat.onMonsterDeath(session, 8101) && !combat.settlementDone(),
          "runId mismatch must block boss settlement");
    } finally {
      channel.finishAndReleaseAll();
    }
    var channel2 = new EmbeddedChannel();
    try {
      var session = session(channel2, "LocGuardStage", "Sector02");
      var combat = session.stageRoom().combat();
      var waves = session.stageRoom().waves();
      waves.bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      long beforeGen = combat.sectorEntryGeneration();
      combat.resetSectorClear();
      require(combat.sectorEntryGeneration() != beforeGen, "sectorEntryGeneration must advance");
      require(waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "sectorEntryGeneration mismatch must fail-closed");
      waves.bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      combat.noteFrame(session, 1, 0x6D54, WaveSpawner.buildCreateNpc(bossNpc, 8201, session.playerSerial()));
      combat.setBossSerial(8201);
      Method invalidate = StageWaveRuntime.class.getDeclaredMethod("invalidate");
      invalidate.setAccessible(true);
      invalidate.invoke(waves);
      require(waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "invalidated runtime must fail-closed");
      session.combatMonsterHp(8201, 0);
      require(!combat.onMonsterDeath(session, 8201) && !combat.settlementDone(),
          "invalidated runtime must block boss settlement");
      waves.reset(session);
      require(!waves.needsClearCheck(session) && !waves.blocksClear(session, Map.of()),
          "explicit reset must restore clean unbound state");
      session.leaveStageRoom();
      require(waves.needsClearCheck(session) && waves.blocksClear(session, Map.of()),
          "wrong room owner must fail-closed");
      require(!waves.needsClearCheck(null) && !waves.blocksClear(null, Map.of()),
          "null session must remain untracked");
      session.villageEntry(true);
      require(!waves.needsClearCheck(session) && !waves.blocksClear(session, Map.of()),
          "village entry must remain untracked");
    } finally {
      channel2.finishAndReleaseAll();
    }
  }

  private static int decodeSpawnedSerial(EmbeddedChannel channel) {
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          for (int off = 0; off + 6 <= raw.length; ) {
            int len = (raw[off] & 255) | ((raw[off + 1] & 255) << 8);
            if (len < 6 || off + len > raw.length) {
              break;
            }
            int op = (raw[off + 4] & 255) | ((raw[off + 5] & 255) << 8);
            if (op == 0x6D54) {
              byte[] body = new byte[len - 6];
              System.arraycopy(raw, off + 6, body, 0, body.length);
              return NpcSpawnCodec.decodeCreateNpc(body).value().serial();
            }
            off += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    throw new AssertionError("missing 0x6D54 location spawn frame");
  }

  private static void writeGuardResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/LocGuard.xml"), """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="LocGuardStage"/><StageType value="Normal"/><StartingSectorId value="Sector01"/>
        <StartingPosition value="(0,0)"/><Level value="1"/>
        <Sectors>
          <item type="Apple::Sdb::Sector"><Id value="Sector01"/>
            <SectorPath value="/Test/S1"/><SectorCenterPosition value="(0,5,0)"/>
            <Locations><item type="Apple::Sdb::SectorInfo::Location">
              <Id value="MidZone"/><Position value="(50,0)"/><Range value="(20,20)"/>
            </item></Locations>
            <SectorSpecificEvents><item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
              <Id value="MidZone"/><Condition><SpecificConditionType value="ENTER_LOCATION"/>
              <LocationConditions><item><Position value="(50,0)"/><Range value="(20,20)"/>
              <UserCount value="1"/></item></LocationConditions><MonsterCount value="0"/></Condition>
              <Achieve><CreateMonsterInfos>
                <item><NpcId value="GuardMob"/><Position value="(52,0)"/><Direction value="(1,0,0)"/></item>
              </CreateMonsterInfos></Achieve>
            </item></SectorSpecificEvents>
          </item>
          <item type="Apple::Sdb::Sector"><Id value="Sector02"/>
            <SectorPath value="/Test/S2"/><SectorCenterPosition value="(20,5,0)"/>
            <IsBossSector value="true"/>
          </item>
        </Sectors></item></Stage></allm>
        """);
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/LocGuard.xml\"/></StageList></allm>");
    Files.writeString(dbDir.resolve("NpcList/GuardMob.xml"),
        "<allm><Npc><item><Id value=\"GuardMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item></Npc></allm>");
  }

  private static void seedGuardDb(Database db) throws Exception {
    try (var c = db.open(); var s = c.createStatement()) {
      s.execute("CREATE TABLE StageInfo(row_id INT, Id TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT)");
      s.execute("INSERT INTO StageInfo VALUES(1,'LocGuardStage','Sector01','(0,0)','')");
      s.execute("CREATE TABLE Sector(row_id INT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorPath TEXT, SectorCenterPosition TEXT, IsBossSector TEXT)");
      s.execute("INSERT INTO Sector VALUES(10,'StageInfo','1','0','Sector01','/Test/S1','(0,5,0)','false')");
      s.execute("INSERT INTO Sector VALUES(11,'StageInfo','1','1','Sector02','/Test/S2','(20,5,0)','true')");
      s.execute("CREATE TABLE SectorSpecificEventInfo(row_id INT, _parent_table TEXT, _parent_row_id TEXT, Id TEXT, Condition_SpecificConditionType TEXT)");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(30,'Sector','10','MidZone','ENTER_LOCATION')");
      s.execute("CREATE TABLE LocationConditionInfo(row_id INT, _parent_table TEXT, _parent_row_id TEXT, Position TEXT, Range TEXT, UserCount TEXT)");
      s.execute("INSERT INTO LocationConditionInfo VALUES(20,'SectorSpecificEventInfo','30','(50,0)','(20,20)','1')");
      s.execute("CREATE TABLE CreateMonsterInfo(row_id INT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT)");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(40,'SectorSpecificEventInfo','30','0','GuardMob','(52,0)','(1,0,0)','')");
      s.execute("CREATE TABLE Npc(row_id INT, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel INT, Level INT, AiScript TEXT, HpGaugeLine TEXT)");
      s.execute("INSERT INTO Npc VALUES(1,'','GuardMob','MONSTER','NORMAL','NORMAL','false',0,1,'AI_Monster','1')");
      s.execute("CREATE TABLE npc_vital_default(npc_id TEXT, hit_counter REAL, absolute_hp REAL, hp_rate REAL, little_hp REAL)");
      s.execute("INSERT INTO npc_vital_default VALUES('GuardMob',0,100,1,0)");
    }
  }

  private static void deleteTempTree(Path root) {
    if (root == null) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup in test teardown.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup in test teardown.
    }
  }
}
