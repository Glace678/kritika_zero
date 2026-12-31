/* 【模块职责】在无玩家的临时数据库上比较预热前后实包字段，断开数据库再核对静态读取与计时。
 * 【上游入口与下游输出】由 zenith_stage_entry.py 建隔离副本，调用真实 GameContext 和 StageBusinessFrames。
 * 【线程模型与不变量】在隔离副本新建两名临时角色，区分无角色、固定关卡和按角色缩放；均不代表完整进图。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留随机路由拒绝、动态等级和错误扇区负控；不得接受玩家数据库。
 */

package org.jfzr.game;

import static org.jfzr.game.StageEntryIndexRegression.check;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.internal.ThreadExecutorMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jfzr.config.ServerConfig;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageEntryFramesRegression {
  private record Location(String stage, String sector) {}
  private static final String TOWN = "Ep01Village01";
  private static final String FIRST = "Ep01Stage01";
  private static final String SECTOR = "Sector01";

  private StageEntryFramesRegression() {}

  private static List<Location> validate(Path path) throws Exception {
    check(Files.isRegularFile(path) && !Files.isSymbolicLink(path), "separate fixture required");
    check(path.getFileName().toString().equals("stage-entry.sqlite"), "private name");
    check(path.getParent().toRealPath().equals(Path.of(".").toRealPath()), "private directory");
    var cells = new ArrayList<Location>();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path.toUri() + "?mode=ro");
        var query = db.createStatement()) {
      try (var row = query.executeQuery("SELECT allow_entry_test FROM stage_isolated_entry")) {
        check(row.next() && row.getInt(1) == 1 && !row.next(), "no test marker");
      }
      for (String table : List.of("account", "game_character", "character_quest")) {
        try (var row = query.executeQuery("SELECT COUNT(*) FROM " + table)) {
          check(row.next() && row.getLong(1) == 0L, "fixture has player data");
        }
      }
      String sql = "SELECT DISTINCT i.Id,s.Id FROM StageInfo i JOIN Sector s"
          + " ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(i.row_id AS TEXT)"
          + " WHERE i.Id IS NOT NULL AND s.Id IS NOT NULL ORDER BY i.Id,s.Id";
      try (var rows = query.executeQuery(sql)) {
        while (rows.next()) {
          cells.add(new Location(rows.getString(1), rows.getString(2)));
        }
      }
    }
    check(!cells.isEmpty(), "empty stage data");
    return List.copyOf(cells);
  }

  private static Session select(String stage, String sector) {
    return select(stage, sector, null);
  }

  private static Session select(String stage, String sector, EmbeddedChannel channel) {
    var actor = new Session("static-room-fixture", channel, Stage.GAME);
    actor.currentStage(stage);
    actor.combatSector(sector);
    actor.dungeonDifficulty(1);
    check(actor.characterId() <= 0, "this probe must not select a character");
    return actor;
  }

  private static void reject(Class<? extends RuntimeException> kind, Runnable operation) {
    try {
      operation.run();
    } catch (RuntimeException problem) {
      if (!kind.isInstance(problem)) {
        throw problem;
      }
      return;
    }
    throw new AssertionError("expected " + kind);
  }

  private static Map<String, Object> normalize(Packet packet) {
    Map<String, Object> decoded;
    if (packet.opcode() == 42021) {
      decoded = NativeScalarCodec.decode(packet);
    } else {
      decoded = StageLifecycleNativeCodec.decode(packet.opcode(), packet.body()).values();
    }
    var result = new HashMap<>(decoded);
    result.remove("TimeStamp");
    result.remove("WeekDay");
    return result;
  }

  private static Map<String, Object> restart(StageBusinessFrames frames) {
    var channel = new EmbeddedChannel();
    try {
      var actor = select(FIRST, SECTOR, channel);
      check(actor.gate().open("restart-frame-contract"), "failed to open loading gate");
      check(actor.gate().intercept(0xF704, new byte[] {1, 2, 3, 4}), "failed to buffer gated frame");
      var packet = frames.start(actor, true);
      check(actor.gate().isOpen(), "restart start frame discarded loading gate");
      check(actor.gate().bufferedFrames() == 1, "restart start frame cleared buffered gate frames");
      var wire = normalize(packet);
      check(((Number) wire.get("IsRestart")).longValue() == 1L, "restart flag not encoded");
      return wire;
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static List<Map<String, Object>> contract(StageBusinessFrames frames) {
    var actor = select(FIRST, SECTOR);
    reject(IllegalArgumentException.class, () -> frames.start(select(FIRST, "absent")));
    reject(IllegalStateException.class, () -> frames.start(select("Rg01_Arena", SECTOR)));
    reject(IllegalArgumentException.class, () -> frames.joinVillage(actor, FIRST, SECTOR, false, false, false));
    return List.of(
        normalize(frames.start(actor)),
        restart(frames),
        normalize(frames.loadEnd(actor)),
        normalize(frames.joinVillage(actor, TOWN, SECTOR, false, false, false)),
        normalize(frames.joinVillage(actor, FIRST, SECTOR, true, true, false)));
  }

  private static void time(StageBusinessFrames frames, Session actor, String label, int repetitions) {
    long[] samples = new long[repetitions];
    boolean newRun = label.endsWith("_fresh");
    for (int i = 0; i < 16 + repetitions; i++) {
      if (newRun) {
        actor.dungeonRunId(UUID.randomUUID().toString());
      }
      long start = System.nanoTime();
      var response = frames.start(actor);
      long elapsed = System.nanoTime() - start;
      if (i >= 16) {
        samples[i - 16] = elapsed;
      }
      check(response.opcode() == 36249 && response.bodyLength() > 0, "missing start packet");
    }
    String prefix = "ENTRY_FRAME " + ProcessHandle.current().pid() + " " + label;
    System.out.println(prefix + " " + Arrays.toString(samples));
  }

  private static void verifyStatic(StageBusinessFrames frames, StageEntryIndex index, List<Location> cells) {
    int random = 0;
    int scaled = 0;
    int encoded = 0;
    for (var cell : cells) {
      var actor = select(cell.stage(), cell.sector());
      var metadata = index.lookup(cell.stage());
      if (metadata.randomSectors()) {
        reject(IllegalStateException.class, () -> frames.start(actor));
        random++;
      } else if (metadata.playerLevel()) {
        scaled++;
      } else {
        var wire = normalize(frames.start(actor));
        check(wire.get("SectorId").equals(cell.sector()), "wrong sector");
        check(((Number) wire.get("ChangeStageLevel")).intValue() == metadata.level(), "wrong level");
        var hit = normalize(frames.loadEnd(actor));
        check(hit.containsKey("LoadEndInfos"), "load-end was not encoded");
        encoded++;
      }
    }
    check(encoded > 0 && random > 0 && scaled > 0, "control categories missing");
    System.out.println("ENTRY_CLOSED " + encoded + " " + random + " " + scaled);
  }

  private static Session seat(GameContext context, EmbeddedChannel channel, int level) {
    String login = "entry-test-" + UUID.randomUUID();
    long account = context.accounts().findOrCreate(login, "").id();
    String name = "测试" + login.substring(11, 19);
    var role = context.characters().create(login, 0, name, 1, level, null, null);
    check(role != null && role.level() == level && role.accountId() == account, "new character");
    var session = new Session("entry-seat", channel, Stage.GAME);
    session.account(login);
    session.accountId(account);
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.dungeonDifficulty(1);
    check(!session.villageEntry(), "expected a combat session");
    return session;
  }

  private static void enter(StageBusinessFrames frames, Session actor, String stage, int level) {
    actor.currentStage(stage);
    actor.combatSector(SECTOR);
    actor.dungeonRunId(UUID.randomUUID().toString());
    var wire = normalize(frames.start(actor));
    check(((Number) wire.get("ChangeStageLevel")).intValue() == level, "cross-seat level contamination");
  }

  private static void verifyRoles(GameContext context, StageBusinessFrames frames) {
    var firstChannel = new EmbeddedChannel();
    var secondChannel = new EmbeddedChannel();
    try {
      var left = seat(context, firstChannel, 7);
      var right = seat(context, secondChannel, 21);
      String event = "Event_GoldenToad_2015_01";
      enter(frames, left, event, 7);
      enter(frames, right, event, 21);
      enter(frames, left, event, 7);
      time(frames, left, "scaled_role", 64);
      enter(frames, left, FIRST, 1);
      enter(frames, right, FIRST, 1);
      time(frames, right, "fixed_role", 64);
    } finally {
      firstChannel.finishAndReleaseAll();
      secondChannel.finishAndReleaseAll();
    }
  }

  private static void loopWork(GameContext context, StageBusinessFrames frames, String label) {
    var channel = new EmbeddedChannel();
    try {
      var actor = seat(context, channel, 11);
      enter(frames, actor, "Event_GoldenToad_2015_01", 11);
      time(frames, actor, label + "_scaled_fresh", 256);
      enter(frames, actor, FIRST, 1);
      time(frames, actor, label + "_fixed_fresh", 256);
      dispatchSeries(context, actor, label);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static StartStagePacket.Result normalRequest() {
    return new StartStagePacket.Result(ItemHash.of(FIRST), true, "", 1, false, false, true, false, 0, 0);
  }

  private static void dispatchSeries(GameContext context, Session actor, String label) {
    long[] encoding = new long[64];
    long[] dispatch = new long[64];
    for (int step = -8; step < encoding.length; step++) {
      var request = normalRequest();
      var packet = new Packet[1];
      var elapsed = new long[1];
      actor.dungeonRunId(UUID.randomUUID().toString());
      long start = System.nanoTime();
      var destination = DungeonEntry.authorize(context, actor, request, frame -> {
        long before = System.nanoTime();
        packet[0] = new StageBusinessFrames(context, frame).start(actor, request);
        elapsed[0] = System.nanoTime() - before;
      });
      long nanos = System.nanoTime() - start;
      check(destination != null && destination.id().equals(FIRST) && packet[0] != null, "not admitted");
      check(((Number) normalize(packet[0]).get("ChangeStageLevel")).intValue() == 1, "wrong admitted level");
      if (step >= 0) {
        dispatch[step] = nanos;
        encoding[step] = elapsed[0];
      }
    }
    String prefix = "ENTRY_FRAME " + ProcessHandle.current().pid() + " " + label;
    System.out.println(prefix + "_emit " + Arrays.toString(encoding));
    System.out.println(prefix + "_admit_emit " + Arrays.toString(dispatch));
  }

  private static void closeAfterDecision(GameContext context) {
    var channel = new EmbeddedChannel();
    try {
      var actor = seat(context, channel, 11);
      actor.currentStage(FIRST);
      actor.combatSector(SECTOR);
      actor.dungeonRunId(UUID.randomUUID().toString());
      var request = normalRequest();
      var reference = normalize(new StageBusinessFrames(context).start(actor, request));
      var result = new StageBusinessFrames[1];
      var destination = DungeonEntry.authorize(context, actor, request, frame -> {
        var frames = new StageBusinessFrames(context, frame);
        result[0] = frames;
        reject(IllegalStateException.class, () -> frames.start(actor, normalRequest()));
        context.database().close();
        actor.dungeonRunId(UUID.randomUUID().toString());
        check(normalize(frames.start(actor, request)).equals(reference), "admitted frame drift");
      });
      check(destination != null && result[0] != null, "fixture did not admit");
      reject(IllegalStateException.class, () -> result[0].start(actor, request));
      System.out.println("ENTRY_SCOPED 1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void onLoop(GameContext context, StageBusinessFrames frames, String label) throws Exception {
    var database = context.database();
    var events = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var executor = events.next();
    var closed = new CountDownLatch(1);
    long initial = database.statementCacheHits();
    try {
      executor.submit(() -> {
        check(executor.inEventLoop() && ThreadExecutorMap.currentExecutor() == executor, "not a Netty worker");
        loopWork(context, frames, label);
      }).get(180, TimeUnit.SECONDS);
      check(database.openLeaseCounts()[0] == 0, "lease leaked from event loop");
      long hits = database.statementCacheHits() - initial;
      check(hits > 0, "missing statement reuse");
      System.out.println("ENTRY_LOOP " + label + " " + hits);
      executor.terminationFuture().addListener(done -> closed.countDown());
    } finally {
      events.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
    check(closed.await(5, TimeUnit.SECONDS), "missing close receipt");
    for (int count : database.openLeaseCounts()) {
      check(count == 0, "executor retained statement or database lease");
    }
  }

  private static void verifyOwnedRosterSnapshot(GameContext context) throws Exception {
    var channel = new EmbeddedChannel();
    try (var connection = context.database().open()) {
      var actor = seat(context, channel, 7);
      actor.currentStage(FIRST);
      actor.combatSector(SECTOR);
      var cells = context.stageInfos().preparedInitial(connection, FIRST, SECTOR);
      var roster = cells.stream().map(org.jfzr.protocol.SdbSectorReader.Pop::npcId).toList();
      check(roster.size() >= 3, "the real first-stage sector roster is required");
      actor.baseNpcIds(roster);
      long owner = org.jfzr.protocol.SdbSectorReader.sectorRowId(connection, FIRST, SECTOR);
      int ordinal = 2;
      String expected = roster.get(ordinal);
      String edited = "CP115_New_Static_Generation";
      changeFixtureNpc(connection, owner, ordinal, expected, edited);
      try {
        int serial = actor.stageRoom().combat().baseSerial(ordinal);
        var frame = StageBaseRoster.buildPopPacket(ordinal, serial, actor.playerSerial());
        new GameRolePresentation(context).observeOutgoingActorFrame(actor, frame);
        String bound = actor.questNpcId(serial);
        System.out.println("ACTUAL_PUBLISHED_ROSTER expected=" + expected + " observed=" + bound);
        check(expected.equals(bound), "an emitted ordinal must retain its room's published NPC identity");
        check(edited.equals(context.quests().npcForPopInfo(FIRST, SECTOR, ordinal)),
            "independent new static lookup did not see the test edit");
      } finally {
        changeFixtureNpc(connection, owner, ordinal, edited, expected);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void changeFixtureNpc(java.sql.Connection connection, long owner, int ordinal,
      String before, String after) throws Exception {
    String sql = "UPDATE PopInfo SET NpcId=? WHERE _parent_table='Sector' AND _parent_row_id=?"
        + " AND CAST(_ordinal AS INTEGER)=? AND NpcId=?";
    try (var edit = connection.prepareStatement(sql)) {
      edit.setString(1, after);
      edit.setString(2, Long.toString(owner));
      edit.setInt(3, ordinal);
      edit.setString(4, before);
      check(edit.executeUpdate() == 1, "only one named row of the isolated fixture may change");
    }
  }

  private static void noPlayer(StageBusinessFrames frames) {
    var event = select("Event_GoldenToad_2015_01", SECTOR);
    reject(IllegalStateException.class, () -> frames.start(event));
  }

  public static void main(String[] args) throws Exception {
    var config = ServerConfig.load();
    List<Location> cells = validate(Path.of(config.databasePath()).toAbsolutePath().normalize());
    try (var context = GameContext.create(config)) {
      if (args.length == 1 && "--published-roster".equals(args[0])) {
        verifyOwnedRosterSnapshot(context);
        return;
      }
      check(context.stageEntryIndex() == null, "SQL baseline was skipped");
      var frames = new StageBusinessFrames(context);
      var before = contract(frames);
      noPlayer(frames);
      time(frames, select(FIRST, SECTOR), "original", 128);
      onLoop(context, frames, "sql");
      context.preloadStages();
      var index = context.stageEntryIndex();
      check(index != null, "snapshot not published");
      context.preloadStages();
      check(index == context.stageEntryIndex(), "not idempotent");
      noPlayer(frames);
      check(contract(frames).equals(before), "live contract differs");
      onLoop(context, frames, "warm");
      verifyRoles(context, frames);
      closeAfterDecision(context);
      check(contract(frames).equals(before), "closed database contract differs");
      verifyStatic(frames, index, cells);
      time(frames, select(FIRST, SECTOR), "static", 2048);
    }
  }
}
