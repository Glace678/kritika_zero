// 【模块职责】验证 L138 统一分步隔离清理、静态进图状态回收及无尽裂隙/互动 NPC 断线清理契约。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel 与真实 GameContext/GameHandler 链路验证。
// 【线程模型与不变量】同连接换角必清四张静态进图状态表；单步或单旧会话抛错不阻断尾段清理与新会话登录。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离临时库运行；修改 handler 解绑与顶号逻辑后须复跑。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.InteractiveNpcService;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L138CleanupLifecycleHardeningTest {
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_GATEWAY_SELECTION_D102 = 0xD102;
  private static final int OP_STAGE_ENTER_MID = 0xD20F;
  private static int checks;

  private L138CleanupLifecycleHardeningTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("l138-cleanup-hardening-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      var handler = new GameHandler(ctx);
      testStageEntryStaticMapsClearedOnSwitchAndUnbind(ctx, handler);
      testEndlessRiftAndInteractiveNpcClearedOnUnbindAndDisconnect(ctx, handler);
      testDetachCharacterRuntimeIsolatesStepFailure(ctx);
      testTakeoverEvictionIsolatesOldSessionExceptions(ctx);
      System.out.println("PASS L138CleanupLifecycleHardeningTest checks=" + checks);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static void testStageEntryStaticMapsClearedOnSwitchAndUnbind(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_l138_stage_maps";
    ctx.accounts().findOrCreate(account, "");
    CharacterDao.Character charA =
        ctx.characters().create(account, 0, "L138CharA", 1, 10, null, null);
    CharacterDao.Character charB =
        ctx.characters().create(account, 1, "L138CharB", 1, 12, null, null);
    var ch = new EmbeddedChannel();
    Session session = registerGameSession(ctx, "l138-stage", ch);
    try {
      handler.onPacket(session, issueSwitchPacket(ctx, account));
      session.selectCharacter(charA);
      seedAllFourStageStaticMaps(session, (int) charA.id(), "run-char-a");
      assertAllFourStageStaticMaps(session, true, "before 0xD102");

      drainOutbound(ch);
      handler.onPacket(session, new Packet(OP_STAGE_ENTER_MID, buildStartStagePayload()));
      check(hasBlockStageFailure(ch), "0xD20F rejected with BLOCK_STAGE while ENTRY_IN_PROGRESS set");

      handler.onPacket(session, new Packet(OP_GATEWAY_SELECTION_D102, new byte[0]));
      check(session.characterId() == -1, "0xD102 resets characterId");
      assertAllFourStageStaticMaps(session, false, "after 0xD102");

      session.selectCharacter(charB);
      drainOutbound(ch);
      handler.onPacket(session, new Packet(OP_STAGE_ENTER_MID, buildStartStagePayload()));
      check(!hasBlockStageFailure(ch), "charB 0xD20F no longer rejected with BLOCK_STAGE");
      check(!entryInProgressSet().contains(session), "ENTRY_IN_PROGRESS clean after charB 0xD20F");

      seedAllFourStageStaticMaps(session, (int) charB.id(), "run-char-b");
      assertAllFourStageStaticMaps(session, true, "before unbindActiveCharacter");
      invokeUnbindActiveCharacter(handler, session);
      assertAllFourStageStaticMaps(session, false, "after unbindActiveCharacter");
    } finally {
      handler.onDisconnect(session);
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testEndlessRiftAndInteractiveNpcClearedOnUnbindAndDisconnect(
      GameContext ctx, GameHandler handler) throws Exception {
    EndlessRiftSessionService rift = readField(GameHandler.class, handler, "endlessRift");
    Map<?, ?> riftSessions = readField(EndlessRiftSessionService.class, rift, "sessions");

    String account = "acct_l138_online_modes";
    var ch = new EmbeddedChannel();
    Session session = registerGameSession(ctx, "l138-modes", ch);
    try {
      handler.onPacket(session, issueSwitchPacket(ctx, account));
      int charA = 3001;
      int charB = 3002;
      session.characterId(charA);
      session.playerSerial(7001);
      StageRoom room = session.stageRoom();
      rift.startRun(charA, 42L);
      check(riftSessions.containsKey((long) charA), "endlessRift session active before 0xD102");

      var lockA = InteractiveNpcService.press(room, charA, 7001, 9101, () -> 1_000L, session);
      check(lockA.accepted(), "charA acquired interactive NPC lock");
      var blocked = InteractiveNpcService.press(room, charB, 7002, 9101, () -> 1_050L, null);
      check(!blocked.accepted(), "charB blocked while charA holds interactive NPC lock");

      handler.onPacket(session, new Packet(OP_GATEWAY_SELECTION_D102, new byte[0]));
      check(!riftSessions.containsKey((long) charA), "0xD102 clears endlessRift in-memory session");
      var acquiredAfterSwitch =
          InteractiveNpcService.press(room, charB, 7002, 9101, () -> 1_100L, null);
      check(acquiredAfterSwitch.accepted(), "0xD102 immediately releases interactive NPC lock");
      InteractiveNpcService.releaseOwner(room, 7002);

      // Now verify normal disconnect also clears both.
      session.characterId(charB);
      session.playerSerial(7002);
      StageRoom room2 = session.stageRoom();
      rift.startRun(charB, 99L);
      var lockB = InteractiveNpcService.press(room2, charB, 7002, 9102, () -> 2_000L, session);
      check(lockB.accepted(), "charB acquired interactive NPC lock before disconnect");
      check(riftSessions.containsKey((long) charB), "endlessRift session active before disconnect");

      handler.onDisconnect(session);
      check(!riftSessions.containsKey((long) charB), "onDisconnect clears endlessRift session");
      var acquiredAfterDc =
          InteractiveNpcService.press(room2, charA, 7001, 9102, () -> 2_100L, null);
      check(acquiredAfterDc.accepted(), "onDisconnect immediately releases interactive NPC lock");
      InteractiveNpcService.releaseOwner(room2, 7001);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testDetachCharacterRuntimeIsolatesStepFailure(GameContext ctx)
      throws Exception {
    GameHandler faultyHandler = new GameHandler(ctx);
    // Null out partyService so party_disconnect throws NullPointerException mid-detach.
    setField(GameHandler.class, faultyHandler, "partyService", null);
    EndlessRiftSessionService rift = readField(GameHandler.class, faultyHandler, "endlessRift");
    Map<?, ?> riftSessions = readField(EndlessRiftSessionService.class, rift, "sessions");

    String account = "acct_l138_detach_fault";
    var ch = new EmbeddedChannel();
    Session session = registerGameSession(ctx, "l138-detach-fault", ch);
    try {
      faultyHandler.onPacket(session, issueSwitchPacket(ctx, account));
      int charId = 4001;
      session.characterId(charId);
      session.playerSerial(8001);
      session.currentStage("Village_Fault");
      session.combatSector("Sec1");
      StageRoom roomBefore = session.stageRoom();

      seedWarpPresence(ctx.database(), session, charId, "Village_Fault", "Sec1");
      seedAllFourStageStaticMaps(session, charId, "run-fault");
      rift.startRun(charId, 777L);
      var npcLock =
          InteractiveNpcService.press(roomBefore, charId, 8001, 9201, () -> 3_000L, session);
      check(npcLock.accepted(), "NPC lock acquired before faulty detach");
      P12CombatReports.stateOf(session).dead = true;

      invokeDetachCharacterRuntime(faultyHandler, session, true);

      check(!riftSessions.containsKey((long) charId), "online_modes ran despite partyService NPE");
      var npcAfter =
          InteractiveNpcService.press(roomBefore, 4002, 8002, 9201, () -> 3_100L, null);
      check(npcAfter.accepted(), "interactive NPC lock released despite partyService NPE");
      InteractiveNpcService.releaseOwner(roomBefore, 8002);
      check(
          activeWarpPresence(charId, "Village_Fault", "Sec1") == null,
          "StageWarpPresence forgotten despite partyService NPE");
      check(session.stageRoom() != roomBefore, "leaveStageRoom ran despite partyService NPE");
      check(!P12CombatReports.stateOf(session).dead, "P12CombatReports cleared despite partyService NPE");
      assertAllFourStageStaticMaps(session, false, "after faulty detachCharacterRuntime");
      P12CombatReports.clearState(session);
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testTakeoverEvictionIsolatesOldSessionExceptions(GameContext ctx)
      throws Exception {
    GameHandler faultyHandler = new GameHandler(ctx);
    // Cause party_disconnect NPE inside evicted old session cleanup.
    setField(GameHandler.class, faultyHandler, "partyService", null);
    EndlessRiftSessionService rift = readField(GameHandler.class, faultyHandler, "endlessRift");
    Map<?, ?> riftSessions = readField(EndlessRiftSessionService.class, rift, "sessions");

    String account = "acct_l138_takeover_fault";
    var delegateCh1 = new EmbeddedChannel();
    var closeAttempted = new AtomicBoolean(false);
    Channel throwingCh1 = throwingCloseChannel(delegateCh1, closeAttempted);
    var normalCh2 = new EmbeddedChannel();
    var newCh = new EmbeddedChannel();
    Session old1 = registerGameSession(ctx, "l138-old1", throwingCh1);
    Session old2 = registerGameSession(ctx, "l138-old2", normalCh2);
    Session incoming = registerGameSession(ctx, "l138-new", newCh);
    try {
      faultyHandler.onPacket(old1, issueSwitchPacket(ctx, account));
      old1.characterId(5001);
      old1.playerSerial(9001);
      StageRoom old1Room = old1.stageRoom();
      seedAllFourStageStaticMaps(old1, 5001, "run-old1");
      rift.startRun(5001, 888L);
      check(
          InteractiveNpcService.press(old1Room, 5001, 9001, 9301, () -> 4_000L, old1).accepted(),
          "old1 acquired NPC lock");

      // Register a second duplicate session on the same account to verify peer isolation.
      old2.account(account);
      old2.characterId(5002);

      // Takeover login must succeed even though old1 hits partyService NPE and close() throws.
      faultyHandler.onPacket(incoming, issueSwitchPacket(ctx, account));

      check(!incoming.isRevoked() && newCh.isOpen(), "new session stays active and open on takeover");
      check(
          activeGameSession(faultyHandler, account) == incoming,
          "activeGameSessions points to new session");
      check(ctx.sessions().isActiveAccountOwner(incoming), "new session owns account");

      check(old1.isRevoked(), "old1 revoked");
      check(!ctx.sessions().isActiveAccountOwner(old1), "old1 lost account ownership");
      check(closeAttempted.get(), "old1 channel close attempted");
      check(!riftSessions.containsKey(5001L), "old1 endlessRift cleaned despite faults");
      assertAllFourStageStaticMaps(old1, false, "old1 after takeover");
      check(
          InteractiveNpcService.press(old1Room, 5003, 9003, 9301, () -> 4_100L, null).accepted(),
          "old1 NPC lock released despite faults");
      InteractiveNpcService.releaseOwner(old1Room, 9003);

      check(old2.isRevoked(), "old2 revoked despite old1 exception");
      check(!normalCh2.isOpen(), "old2 channel closed despite old1 close() throwing");
      check(old2.characterId() == -1, "old2 unbound despite old1 exception");
    } finally {
      ctx.sessions().remove(old1);
      ctx.sessions().remove(old2);
      ctx.sessions().remove(incoming);
      faultyHandler.onDisconnect(incoming);
      delegateCh1.finishAndReleaseAll();
      normalCh2.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static Channel throwingCloseChannel(
      EmbeddedChannel delegate, AtomicBoolean closeAttempted) {
    return (Channel)
        Proxy.newProxyInstance(
            Channel.class.getClassLoader(),
            new Class<?>[] {Channel.class},
            (proxy, method, args) -> {
              if ("close".equals(method.getName())) {
                closeAttempted.set(true);
                throw new IllegalStateException("injected close failure");
              }
              try {
                return method.invoke(delegate, args);
              } catch (InvocationTargetException ex) {
                throw ex.getTargetException();
              }
            });
  }

  private static void seedAllFourStageStaticMaps(Session session, int charId, String runId)
      throws Exception {
    entryInProgressSet().add(session);
    Class<?> lifecycle = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method record =
        lifecycle.getDeclaredMethod("recordRunStartNanos", Session.class, String.class, long.class);
    record.setAccessible(true);
    record.invoke(null, session, runId, 123_456_789L);

    Class<?> loadRouter = Class.forName("org.jfzr.handler.StageLoadRouter");
    Class<?> loadedMarkCls = Class.forName("org.jfzr.handler.StageLoadRouter$LoadedMark");
    Constructor<?> lmCtor =
        loadedMarkCls.getDeclaredConstructor(
            int.class, String.class, String.class, String.class, long.class);
    lmCtor.setAccessible(true);
    Object mark = lmCtor.newInstance(charId, runId, "Stage_Test", "Sec1", 1L);
    loadedMarksMap().put(session, mark);

    Class<?> receiptCls = Class.forName("org.jfzr.game.DungeonEntry$EntryReceipt");
    Constructor<?> rcCtor =
        receiptCls.getDeclaredConstructor(int.class, String.class, DungeonEntry.Consumption.class);
    rcCtor.setAccessible(true);
    Object receipt =
        rcCtor.newInstance(
            charId,
            "Stage_Test",
            new DungeonEntry.Consumption(false, false, 0, "", true, false));
    receiptsMap().put(session, receipt);
  }

  private static void assertAllFourStageStaticMaps(Session session, boolean expected, String label)
      throws Exception {
    check(entryInProgressSet().contains(session) == expected, "ENTRY_IN_PROGRESS " + label);
    check(runStartNanosMap().containsKey(session.stageRoom()) == expected, "RUN_START_NANOS " + label);
    check(loadedMarksMap().containsKey(session) == expected, "LOADED_MARKS " + label);
    check(receiptsMap().containsKey(session) == expected, "RECEIPTS " + label);
  }

  @SuppressWarnings("unchecked")
  private static Set<Session> entryInProgressSet() throws Exception {
    return readStaticField("org.jfzr.handler.StageLifecycleRouter", "ENTRY_IN_PROGRESS");
  }

  @SuppressWarnings("unchecked")
  private static Map<Object, Object> runStartNanosMap() throws Exception {
    return readStaticField("org.jfzr.session.SessionDungeonProgress", "RUN_START_NANOS");
  }

  @SuppressWarnings("unchecked")
  private static Map<Session, Object> loadedMarksMap() throws Exception {
    return readStaticField("org.jfzr.handler.StageLoadRouter", "LOADED_MARKS");
  }

  @SuppressWarnings("unchecked")
  private static Map<Session, Object> receiptsMap() throws Exception {
    return readStaticField("org.jfzr.game.DungeonEntry", "RECEIPTS");
  }

  private static void seedWarpPresence(
      Database db, Session session, int charId, String stage, String sector) throws Exception {
    Class<?> warpStateCls = Class.forName("org.jfzr.handler.StageSectorRouter$WarpGateState");
    Constructor<?> ctor =
        warpStateCls.getDeclaredConstructor(
            long.class, String.class, String.class, String.class, boolean.class, String.class, long.class);
    ctor.setAccessible(true);
    Object state = ctor.newInstance((long) charId, stage, sector, "WarpGate1", true, "eff", 1L);
    Class<?> warpCls = Class.forName("org.jfzr.handler.StageWarpPresence");
    Method store = warpCls.getDeclaredMethod("store", Database.class, Session.class, warpStateCls);
    store.setAccessible(true);
    store.invoke(null, db, session, state);
  }

  private static Object activeWarpPresence(long charId, String stage, String sector)
      throws Exception {
    Class<?> warpCls = Class.forName("org.jfzr.handler.StageWarpPresence");
    Method active = warpCls.getDeclaredMethod("active", long.class, String.class, String.class);
    active.setAccessible(true);
    return active.invoke(null, charId, stage, sector);
  }

  private static void invokeUnbindActiveCharacter(GameHandler handler, Session session)
      throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.SessionGatewayRouter");
    Method m = router.getDeclaredMethod("unbindActiveCharacter", GameHandler.class, Session.class);
    m.setAccessible(true);
    m.invoke(null, handler, session);
  }

  private static void invokeDetachCharacterRuntime(
      GameHandler handler, Session session, boolean persistSharedState) throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.SessionGatewayRouter");
    Method m =
        router.getDeclaredMethod(
            "detachCharacterRuntime", GameHandler.class, Session.class, boolean.class);
    m.setAccessible(true);
    m.invoke(null, handler, session, persistSharedState);
  }

  private static byte[] buildStartStagePayload() {
    PacketWriter w = new PacketWriter();
    w.u32(0x12345678L); // stage handle
    w.u32(0L); // difficulty
    w.u8(1); // firstEntry
    w.u16(1); // gateName length (1 UTF-16LE null terminator)
    w.u16(0);
    w.u8(0); // restart
    w.u8(0); // intrusionItem
    w.u8(0); // stageEntrance
    w.u8(0); // insideStage
    w.u32(0L); // parallelMazeStep
    w.u32(0L); // affixLevel
    return w.toByteArray();
  }

  private static boolean hasBlockStageFailure(EmbeddedChannel ch) {
    for (Object msg : ch.outboundMessages()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      byte[] raw = new byte[buf.readableBytes()];
      buf.getBytes(buf.readerIndex(), raw);
      if (raw.length < 10) {
        continue;
      }
      int opcode = ((raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8));
      if (opcode == StageLicenseCodec.FAILED) {
        int code =
            (raw[raw.length - 4] & 0xFF)
                | ((raw[raw.length - 3] & 0xFF) << 8)
                | ((raw[raw.length - 2] & 0xFF) << 16)
                | ((raw[raw.length - 1] & 0xFF) << 24);
        if (code == StageLicenseCodec.BLOCK_STAGE) {
          return true;
        }
      }
    }
    return false;
  }

  private static void drainOutbound(EmbeddedChannel ch) {
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static Session activeGameSession(GameHandler handler, String account) throws Exception {
    Map<String, Session> map = readField(GameHandler.class, handler, "activeGameSessions");
    return map.get(account);
  }

  @SuppressWarnings("unchecked")
  private static <T> T readField(Class<?> owner, Object instance, String name) throws Exception {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    return (T) f.get(instance);
  }

  @SuppressWarnings("unchecked")
  private static <T> T readStaticField(String className, String fieldName) throws Exception {
    Class<?> cls = Class.forName(className);
    Field f = cls.getDeclaredField(fieldName);
    f.setAccessible(true);
    return (T) f.get(null);
  }

  private static void setField(Class<?> owner, Object instance, String name, Object value)
      throws Exception {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    f.set(instance, value);
  }

  private static Session registerGameSession(GameContext ctx, String id, Channel channel) {
    Session session = new Session(id, channel, Stage.GAME);
    ctx.sessions().add(session);
    return session;
  }

  private static Packet issueSwitchPacket(GameContext ctx, String account) {
    ctx.accounts().findOrCreate(account, "");
    var gatewayChannel = new EmbeddedChannel();
    try {
      Session gatewaySession = new Session("gw-" + account, gatewayChannel, Stage.GATEWAY);
      gatewaySession.account(account);
      Packet allow = ctx.loginFrames().allowSwitchChannel(gatewaySession);
      PacketReader reader = new PacketReader(allow.body());
      reader.u32();
      String channelId = readWide(reader);
      String accountId = readWide(reader);
      String sessionKey = readWide(reader);
      PacketWriter writer = new PacketWriter();
      writeWide(writer, channelId);
      writeWide(writer, accountId);
      writeWide(writer, sessionKey);
      return new Packet(OP_SWITCH_CHANNEL, writer.toByteArray());
    } finally {
      gatewayChannel.finishAndReleaseAll();
    }
  }

  private static String readWide(PacketReader reader) {
    int count = reader.u16();
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWide(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1);
    writer.bytes(utf16);
    writer.u16(0);
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0, kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0, is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT, returnee_grade INTEGER NOT NULL DEFAULT 0, yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0, return_attend_count INTEGER NOT NULL DEFAULT 0, returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0, leave_days INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS account_item_package_fever(account_id INTEGER NOT NULL, package_id INTEGER NOT NULL, point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      s.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      s.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
    }
  }

  private static void deleteTempDb(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    for (String f : new ArrayList<>(List.of("test.db-wal", "test.db-shm", "test.db-journal", "test.db"))) {
      Files.deleteIfExists(dir.resolve(f));
    }
    Files.deleteIfExists(dir);
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
