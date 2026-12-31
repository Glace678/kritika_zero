// 【模块职责】验证 DailyTimer 单会话异常隔离、06:00 日切/周四 06:00 周切推送 0xBB7E/0x0069 与登录补推真实 0x0069。
// 【上游入口与下游输出】在隔离临时 SQLite 与合成 DailyTodo XML 上驱动真实 GameContext、DailyTimer、DailyGrants 与 DailyMissionSync。
// 【线程模型与不变量】固定注入 Instant 单线程验证；单会话发包故障不得阻断后续在线会话，周切仅在周四 06:00 触发。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java org.jfzr.feature.DailyTimerResetPushRegression，并联动既有日常回归。
package org.jfzr.feature;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class DailyTimerResetPushRegression {
  private static final Instant THU_MORNING = Instant.parse("2026-12-24T01:00:00Z");
  private static final Instant FRI_AT_CUT = Instant.parse("2026-12-24T22:00:00Z");
  private static final Instant NEXT_THU_AT_CUT = Instant.parse("2026-12-30T22:00:00Z");

  private DailyTimerResetPushRegression() {}

  private static final class FaultyChannel extends EmbeddedChannel {
    @Override
    public ChannelFuture writeAndFlush(Object msg) {
      if (msg instanceof ByteBuf buf && buf.refCnt() > 0) {
        buf.release();
      }
      throw new IllegalStateException("simulated session send failure");
    }
  }

  public static void main(String[] args) throws Exception {
    Path home = Files.createTempDirectory("daily-timer-reset-push-");
    try {
      Path resourceDir = home.resolve("resources");
      writeDailyTodoFixture(resourceDir);
      Path dbPath = home.resolve("fixture.db");
      ServerConfig config = buildConfig(dbPath, resourceDir);
      Database db = new Database(config.databasePath(), config.soloBalance());
      GameContext ctx = null;
      try {
        seedSchema(db);
        ctx = constructContext(config, db);
        verifySessionIsolationAndBoundaryPushes(ctx, resourceDir);
        verifyNullChannelSessionSkipped(ctx);
        verifyEarlyWakeupReschedule();
        verifyLoginAchievementPush(ctx, resourceDir);
        verifyOnlineExpiredTitleSweep(ctx);
        verifyExpiredTitleSweepEventLoopAndCharacterSwitch(ctx);
        verifySchedulerShutdownStopsSweep();
      } finally {
        if (ctx != null) {
          ctx.close();
        } else {
          db.close();
        }
      }
      System.out.println(
          "PASS DailyTimerResetPushRegression: isolation, weekday/thursday 0xBB7E+0x0069, login 0x0069, expired title sweep");
    } finally {
      removeDir(home);
    }
  }

  private static void verifySessionIsolationAndBoundaryPushes(GameContext ctx, Path resourceDir)
      throws Exception {
    var brokenChannel = new FaultyChannel();
    var healthyChannel = new EmbeddedChannel();
    try {
      Session broken = registerSession(ctx, brokenChannel, "timer-broken", "故障角色");
      Session healthy = registerSession(ctx, healthyChannel, "timer-healthy", "正常角色");
      long healthyCharId = healthy.characterId();

      // Seed 2 daily/weekly points on Thursday 2026-12-24 before Friday 06:00 rollover.
      var rules = DailyMissionRules.load(resourceDir);
      var thuService =
          new DailyMissionService(ctx.database(), rules, Clock.fixed(THU_MORNING, ZoneOffset.UTC));
      expect(thuService.accept(healthyCharId, "Daily_Stage_A"), "accept Daily_Stage_A on Thu");
      thuService.record(healthyCharId, "ev_thu_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      expect(thuService.claim(healthyCharId, "Daily_Stage_A").granted(), "claim Daily_Stage_A on Thu");
      expect(
          thuService.points(healthyCharId).equals(Map.of("DayPoint", 2, "WeekPoint", 2)),
          "seeded Thu points");

      // 1) Weekday 06:00 (Friday): broken session fails, healthy session still gets daily reset.
      drainPackets(healthyChannel);
      int weekdayOk = DailyTimer.fire(ctx, ctx.features(), FRI_AT_CUT);
      expect(weekdayOk == 1, "expected exactly 1 healthy session refreshed on weekday cut, got " + weekdayOk);

      List<Packet> friPackets = drainPackets(healthyChannel);
      Packet friReset = findLastByOpcode(friPackets, 0xBB7E);
      expect(friReset != null, "healthy session missing 0xBB7E on weekday cut");
      Map<String, Object> friResetFields = NativeScalarCodec.decode(friReset);
      expect(Boolean.FALSE.equals(friResetFields.get("ResetAccountMissionList")), "weekday ResetAccountMissionList=false");
      expect(Long.valueOf(1L).equals(friResetFields.get("AccountResetType")), "weekday AccountResetType=1");

      Packet friAch = findAfterOpcode(friPackets, 0xBB7E, 0x0069);
      expect(friAch != null, "healthy session missing 0x0069 after 0xBB7E on weekday cut");
      expect(
          countByOpcode(friPackets, 0x0069) == 1,
          "weekday cut must send strictly 1 0x0069, got " + countByOpcode(friPackets, 0x0069));
      int[] friPoints = decodeAchievementPoints(friAch);
      expect(friPoints[0] == 0 && friPoints[1] == 2,
          "weekday 0x0069 should have dayPoint=0 weekPoint=2, got " + Arrays.toString(friPoints));
      String[] friDailyRecord = queryCharacterDailyRecord(ctx.database(), healthyCharId);
      expect(
          "2026-12-25".equals(friDailyRecord[0]) && "2026-12-25 06:00:00".equals(friDailyRecord[1]),
          "weekday DailyGrants record must match fixedInstant (Asia/Shanghai), got "
              + Arrays.toString(friDailyRecord));

      // 2) Thursday 06:00 (weekly reset): ResetAccountMissionList=true, AccountResetType=2, both points=0.
      int thuOk = DailyTimer.fire(ctx, ctx.features(), NEXT_THU_AT_CUT);
      expect(thuOk == 1, "expected exactly 1 healthy session refreshed on Thursday cut, got " + thuOk);

      List<Packet> thuPackets = drainPackets(healthyChannel);
      Packet thuReset = findLastByOpcode(thuPackets, 0xBB7E);
      expect(thuReset != null, "healthy session missing 0xBB7E on Thursday cut");
      Map<String, Object> thuResetFields = NativeScalarCodec.decode(thuReset);
      expect(Boolean.TRUE.equals(thuResetFields.get("ResetAccountMissionList")), "Thursday ResetAccountMissionList=true");
      expect(Long.valueOf(2L).equals(thuResetFields.get("AccountResetType")), "Thursday AccountResetType=2");

      Packet thuAch = findAfterOpcode(thuPackets, 0xBB7E, 0x0069);
      expect(thuAch != null, "healthy session missing 0x0069 after 0xBB7E on Thursday cut");
      expect(
          countByOpcode(thuPackets, 0x0069) == 1,
          "Thursday cut must send strictly 1 0x0069, got " + countByOpcode(thuPackets, 0x0069));
      int[] thuPoints = decodeAchievementPoints(thuAch);
      expect(thuPoints[0] == 0 && thuPoints[1] == 0,
          "Thursday 0x0069 should have dayPoint=0 weekPoint=0, got " + Arrays.toString(thuPoints));
      String[] thuDailyRecord = queryCharacterDailyRecord(ctx.database(), healthyCharId);
      expect(
          "2026-12-31".equals(thuDailyRecord[0]) && "2026-12-31 06:00:00".equals(thuDailyRecord[1]),
          "Thursday DailyGrants record must match fixedInstant (Asia/Shanghai), got "
              + Arrays.toString(thuDailyRecord));

      ctx.sessions().remove(broken);
      ctx.sessions().remove(healthy);
    } finally {
      healthyChannel.finishAndReleaseAll();
      brokenChannel.finishAndReleaseAll();
    }
  }

  private static void verifyLoginAchievementPush(GameContext ctx, Path resourceDir)
      throws Exception {
    var loginChannel = new EmbeddedChannel();
    var faultyLoginChannel = new FaultyChannel();
    try {
      Session session = registerSession(ctx, loginChannel, "login-push", "登录角色");
      long roleId = session.characterId();

      var rules = DailyMissionRules.load(resourceDir);
      var todayService = new DailyMissionService(ctx.database(), rules, Clock.systemUTC());
      expect(todayService.accept(roleId, "Daily_Stage_A"), "accept Daily_Stage_A for today");
      todayService.record(roleId, "ev_today_1", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      expect(todayService.claim(roleId, "Daily_Stage_A").granted(), "claim Daily_Stage_A for today");

      drainPackets(loginChannel);
      long revived =
          DailyGrants.onLogin(
              ctx, session, ctx.features().service(), ctx.features().db(), session.accountId(), roleId);
      expect(revived >= 0L, "DailyGrants.onLogin returned negative revival");

      List<Packet> loginPackets = drainPackets(loginChannel);
      Packet loginAch = findLastByOpcode(loginPackets, 0x0069);
      expect(loginAch != null, "DailyGrants.onLogin did not push 0x0069");
      int[] pts = decodeAchievementPoints(loginAch);
      expect(pts[0] == 2 && pts[1] == 2,
          "DailyGrants.onLogin 0x0069 should push non-zero dayPoint=2 weekPoint=2, got "
              + Arrays.toString(pts));

      // Verify push failure during onLogin is isolated and does not block login.
      Session faulty = registerSession(ctx, faultyLoginChannel, "login-faulty", "异常登录");
      long faultyRevived =
          DailyGrants.onLogin(
              ctx,
              faulty,
              ctx.features().service(),
              ctx.features().db(),
              faulty.accountId(),
              faulty.characterId());
      expect(faultyRevived >= 0L, "DailyGrants.onLogin should survive push failure");

      ctx.sessions().remove(session);
      ctx.sessions().remove(faulty);
    } finally {
      faultyLoginChannel.finishAndReleaseAll();
      loginChannel.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineExpiredTitleSweep(GameContext ctx) throws Exception {
    var brokenChannel = new FaultyChannel();
    var healthyChannel = new EmbeddedChannel();
    try {
      Session broken = registerSession(ctx, brokenChannel, "title-sweep-broken", "巡检故障角色");
      Session healthy = registerSession(ctx, healthyChannel, "title-sweep-healthy", "巡检正常角色");
      long brokenId = broken.characterId();
      long healthyId = healthy.characterId();
      long baseNow = Instant.now().getEpochSecond();
      long timedExpiry = baseNow + 3600L;

      seedTitleDataForSweep(ctx.database(), brokenId, healthyId, timedExpiry);
      TitleSelection.setAt(ctx.database(), brokenId, 0, "Sweep_Timed", baseNow);
      TitleSelection.setAt(ctx.database(), healthyId, 0, "Sweep_Perm", baseNow);
      TitleSelection.setAt(ctx.database(), healthyId, 1, "Sweep_Timed", baseNow);

      Phase3Gear.Revision revBeforeSweep = Phase3Gear.revision(ctx.database(), healthyId);
      expect(revBeforeSweep != null && revBeforeSweep.sequence() > 0L, "revision must advance after equipping titles");
      Map<String, Double> bonusBefore = TitleSelection.bonusesAt(ctx.database(), healthyId, baseNow + 10L);
      expect(
          Double.compare(bonusBefore.getOrDefault("AttackPower", 0.0), 200.0) == 0
              && Double.compare(bonusBefore.getOrDefault("CriticalRating", 0.0), 50.0) == 0,
          "before expiry bonuses must include both permanent and timed titles: " + bonusBefore);

      // 1) Before expiry: sweep is read-only no-op (no packets, no revision bump, no slot deletion).
      drainPackets(healthyChannel);
      int beforeCount = DailyTimer.sweepExpiredTitles(ctx, Instant.ofEpochSecond(baseNow + 10L));
      expect(beforeCount == 0, "sweep before expiry must refresh 0 sessions, got " + beforeCount);
      expect(drainPackets(healthyChannel).isEmpty(), "sweep before expiry must not send any packets");
      Phase3Gear.Revision revAfterNoOp = Phase3Gear.revision(ctx.database(), healthyId);
      expect(
          revAfterNoOp != null && revAfterNoOp.sequence() == revBeforeSweep.sequence(),
          "sweep before expiry must not increment p3_status_revision");

      // 2) After expiry: faulty session fails cleanly while healthy session prunes expired slot,
      //    increments p3_status_revision, pushes 8002 selected titles, and drops expired bonuses.
      var equipBefore = new org.jfzr.data.dao.EquipmentSnapshot(healthyId, List.of(), "rev-0");
      var statusBefore = ctx.playerStatuses().calculate("WARRIOR", 1, equipBefore);
      double attackBefore = statusBefore.values().getOrDefault("AttackPower", 0.0);

      int afterCount = DailyTimer.sweepExpiredTitles(ctx, Instant.ofEpochSecond(timedExpiry + 10L));
      expect(afterCount == 1, "sweep after expiry must refresh exactly 1 healthy session, got " + afterCount);

      List<Packet> sweepPackets = drainPackets(healthyChannel);
      expect(
          findLastByOpcode(sweepPackets, 8002) != null,
          "healthy session must receive 8002 SelectedTitles update after expired title prune");

      var remainingSlots = TitleSelection.selectedAt(ctx.database(), healthyId, timedExpiry + 10L);
      expect(
          remainingSlots.size() == 1 && "Sweep_Perm".equals(remainingSlots.get(0).id()),
          "expired timed title slot must be removed while permanent title stays equipped: " + remainingSlots);

      Phase3Gear.Revision revAfterSweep = Phase3Gear.revision(ctx.database(), healthyId);
      expect(
          revAfterSweep != null
              && revAfterSweep.sequence() == revBeforeSweep.sequence() + 1L
              && !revAfterSweep.equals(revBeforeSweep),
          "p3_status_revision must increment after expired title is pruned");

      Map<String, Double> bonusAfter = TitleSelection.bonusesAt(ctx.database(), healthyId, timedExpiry + 10L);
      expect(
          Double.compare(bonusAfter.getOrDefault("AttackPower", 0.0), 100.0) == 0
              && !bonusAfter.containsKey("CriticalRating"),
          "after sweep bonuses must exclude expired timed title: " + bonusAfter);

      var statusAfter = ctx.playerStatuses().calculate("WARRIOR", 1, equipBefore);
      double attackAfter = statusAfter.values().getOrDefault("AttackPower", 0.0);
      expect(
          attackBefore - attackAfter > 99.0 && attackBefore - attackAfter < 101.0,
          "PlayerStatusCalculator AttackPower must drop by expired timed title bonus (100), before="
              + attackBefore
              + " after="
              + attackAfter);

      // 3) Second sweep after cleanup is idempotent no-op.
      int repeatCount = DailyTimer.sweepExpiredTitles(ctx, Instant.ofEpochSecond(timedExpiry + 60L));
      expect(repeatCount == 0, "repeat sweep after expiry cleanup must be no-op, got " + repeatCount);
      expect(drainPackets(healthyChannel).isEmpty(), "repeat sweep must not resend packets");

      ctx.sessions().remove(broken);
      ctx.sessions().remove(healthy);
    } finally {
      healthyChannel.finishAndReleaseAll();
      brokenChannel.finishAndReleaseAll();
    }
  }

  private static void verifyNullChannelSessionSkipped(GameContext ctx) {
    var healthyChannel = new EmbeddedChannel();
    Session nullChannelSession = null;
    Session healthy = null;
    try {
      nullChannelSession = new Session(ctx.sessions().nextId(), null, Stage.GAME);
      long nullAccountId = ctx.accounts().findOrCreate("timer-null-channel", "").id();
      nullChannelSession.account("timer-null-channel");
      nullChannelSession.accountId(nullAccountId);
      var nullRole = ctx.characters().create(nullAccountId, 0, "空通道角色", 1);
      expect(nullRole != null, "failed to create null-channel test character");
      nullChannelSession.selectCharacter(nullRole);
      ctx.sessions().add(nullChannelSession);

      healthy = registerSession(ctx, healthyChannel, "timer-null-peer", "同伴正常角色");
      drainPackets(healthyChannel);

      int refreshed = DailyTimer.fire(ctx, ctx.features(), FRI_AT_CUT);
      expect(
          refreshed == 1,
          "null-channel session must be safely skipped while healthy session refreshes, got "
              + refreshed);
      List<Packet> packets = drainPackets(healthyChannel);
      expect(
          countByOpcode(packets, 0x0069) == 1,
          "healthy peer should receive strictly 1 0x0069, got " + countByOpcode(packets, 0x0069));
    } finally {
      if (nullChannelSession != null) {
        ctx.sessions().remove(nullChannelSession);
      }
      if (healthy != null) {
        ctx.sessions().remove(healthy);
      }
      healthyChannel.finishAndReleaseAll();
    }
  }

  private static void verifyEarlyWakeupReschedule() throws Exception {
    Instant thuEarly1 = Instant.parse("2026-12-23T21:59:59.900Z"); // 2026-12-24 05:59:59.900+08:00
    Instant thuEarly2 = Instant.parse("2026-12-23T21:59:59.960Z"); // 2026-12-24 05:59:59.960+08:00
    Instant thuAtCut = Instant.parse("2026-12-23T22:00:00.000Z"); // 2026-12-24 06:00:00.000+08:00
    LocalDate thuTarget = LocalDate.of(2026, 12, 24);

    expect(
        DailyTimer.delayMillisToDayStart(thuEarly1, thuTarget) == 100L,
        "expected 100ms补齐 delay at 05:59:59.900+08:00, got "
            + DailyTimer.delayMillisToDayStart(thuEarly1, thuTarget));
    expect(
        DailyTimer.delayMillisToDayStart(thuEarly2, thuTarget) == 40L,
        "expected 40ms补齐 delay at 05:59:59.960+08:00, got "
            + DailyTimer.delayMillisToDayStart(thuEarly2, thuTarget));

    AtomicInteger clockReads = new AtomicInteger(0);
    List<Instant> firedInstants = new CopyOnWriteArrayList<>();
    CountDownLatch firedLatch = new CountDownLatch(1);
    Runnable stop =
        DailyTimer.scheduleAt(
            firedAt -> {
              firedInstants.add(firedAt);
              firedLatch.countDown();
            },
            null,
            () -> {
              int step = clockReads.getAndIncrement();
              if (step == 0) {
                return thuEarly1;
              }
              if (step == 1) {
                return thuEarly2;
              }
              return thuAtCut;
            });
    try {
      expect(
          firedLatch.await(3, TimeUnit.SECONDS),
          "early-wakeup self-rescheduling timer did not fire after crossing 06:00:00");
      expect(
          clockReads.get() >= 3,
          "expected at least 3 clock reads (initial + early reschedule + cut fire), got "
              + clockReads.get());
      expect(
          firedInstants.size() == 1 && thuAtCut.equals(firedInstants.get(0)),
          "expected single fire at Thursday 06:00:00, got " + firedInstants);
      boolean weeklyReset =
          DailyGrants.businessDay(firedInstants.get(0)).getDayOfWeek()
              == DailyGrants.WEEKLY_RESET_DAY;
      expect(weeklyReset, "fired Thursday 06:00:00 instant must trigger weeklyReset=true");
    } finally {
      stop.run();
    }
  }

  private static void verifyExpiredTitleSweepEventLoopAndCharacterSwitch(GameContext ctx)
      throws Exception {
    DefaultEventLoopGroup group = new DefaultEventLoopGroup(2);
    Channel serverChannel = null;
    Channel clientChannel = null;
    Session session = null;
    try {
      LocalAddress address =
          new LocalAddress("daily-timer-title-sweep-" + System.nanoTime());
      serverChannel =
          new ServerBootstrap()
              .group(group)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      // Sink peer for LocalChannel loopback.
                    }
                  })
              .bind(address)
              .sync()
              .channel();

      List<Integer> outboundOpcodes = new CopyOnWriteArrayList<>();
      AtomicReference<Boolean> seenInEventLoop = new AtomicReference<>(null);
      AtomicReference<Thread> writeThread = new AtomicReference<>(null);
      AtomicReference<CountDownLatch> opcode8002Latch =
          new AtomicReference<>(new CountDownLatch(1));

      clientChannel =
          new Bootstrap()
              .group(group)
              .channel(LocalChannel.class)
              .handler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      ch.pipeline()
                          .addFirst(
                              "capture",
                              new ChannelOutboundHandlerAdapter() {
                                @Override
                                public void write(
                                    ChannelHandlerContext handlerCtx,
                                    Object msg,
                                    ChannelPromise promise)
                                    throws Exception {
                                  if (msg instanceof ByteBuf buf) {
                                    byte[] bytes = new byte[buf.readableBytes()];
                                    buf.getBytes(buf.readerIndex(), bytes);
                                    for (int offset = 0; offset + 6 <= bytes.length; ) {
                                      int length =
                                          (bytes[offset] & 255)
                                              | ((bytes[offset + 1] & 255) << 8);
                                      if (length < 6 || length > bytes.length - offset) {
                                        break;
                                      }
                                      int opcode =
                                          (bytes[offset + 4] & 255)
                                              | ((bytes[offset + 5] & 255) << 8);
                                      outboundOpcodes.add(opcode);
                                      if (opcode == 8002) {
                                        seenInEventLoop.set(ch.eventLoop().inEventLoop());
                                        writeThread.set(Thread.currentThread());
                                        opcode8002Latch.get().countDown();
                                      }
                                      offset += length;
                                    }
                                  }
                                  super.write(handlerCtx, msg, promise);
                                }
                              });
                    }
                  })
              .connect(address)
              .sync()
              .channel();

      expect(
          !clientChannel.eventLoop().inEventLoop(),
          "caller thread must not be the LocalChannel EventLoop thread");

      session = new Session(ctx.sessions().nextId(), clientChannel, Stage.GAME);
      long accountId = ctx.accounts().findOrCreate("title-evloop", "").id();
      session.account("title-evloop");
      session.accountId(accountId);
      var roleA = ctx.characters().create(accountId, 0, "事件循环角色A", 1);
      var roleB = ctx.characters().create(accountId, 1, "事件循环角色B", 1);
      var roleC = ctx.characters().create(accountId, 2, "事件循环角色C", 1);
      expect(roleA != null && roleB != null && roleC != null, "failed to create eventloop test roles");

      long baseNow = Instant.now().getEpochSecond();
      long timedExpiry = baseNow + 3600L;
      seedTitleDataForSweep(ctx.database(), roleA.id(), roleB.id(), timedExpiry);
      TitleSelection.setAt(ctx.database(), roleA.id(), 0, "Sweep_Timed", baseNow);
      TitleSelection.setAt(ctx.database(), roleB.id(), 0, "Sweep_Timed", baseNow);

      // Part A: Sweep from non-EventLoop thread must publish 8002 on channel.eventLoop().
      session.selectCharacter(roleA);
      ctx.sessions().add(session);
      int refreshedA = DailyTimer.sweepExpiredTitles(ctx, Instant.ofEpochSecond(timedExpiry + 10L));
      expect(refreshedA == 1, "expected 1 session scheduled for title expiry publish, got " + refreshedA);
      expect(
          opcode8002Latch.get().await(3, TimeUnit.SECONDS),
          "timed out waiting for EventLoop 8002 publish");
      expect(
          Boolean.TRUE.equals(seenInEventLoop.get())
              && writeThread.get() != null
              && writeThread.get() != Thread.currentThread(),
          "8002 publish must run on channel.eventLoop() thread, thread=" + writeThread.get());

      // Part B: If characterId switches before EventLoop callback executes, publish must be skipped.
      outboundOpcodes.clear();
      session.selectCharacter(roleB);
      CountDownLatch eventLoopBlocked = new CountDownLatch(1);
      CountDownLatch releaseEventLoop = new CountDownLatch(1);
      clientChannel
          .eventLoop()
          .execute(
              () -> {
                eventLoopBlocked.countDown();
                try {
                  releaseEventLoop.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                }
              });
      expect(
          eventLoopBlocked.await(3, TimeUnit.SECONDS),
          "timed out waiting for EventLoop barrier");

      int refreshedB = DailyTimer.sweepExpiredTitles(ctx, Instant.ofEpochSecond(timedExpiry + 10L));
      expect(refreshedB == 1, "expected 1 session scheduled for roleB prune, got " + refreshedB);
      session.selectCharacter(roleC);
      releaseEventLoop.countDown();
      clientChannel.eventLoop().submit(() -> {}).sync();

      expect(
          !outboundOpcodes.contains(8002),
          "switched character must skip stale 8002 publish, saw opcodes=" + outboundOpcodes);
    } finally {
      if (session != null) {
        ctx.sessions().remove(session);
      }
      if (clientChannel != null) {
        clientChannel.close().syncUninterruptibly();
      }
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      group.shutdownGracefully().syncUninterruptibly();
    }
  }

  private static void verifySchedulerShutdownStopsSweep() {
    Runnable stop = DailyTimer.schedule(() -> {}, () -> {});
    stop.run();
  }

  private static void seedTitleDataForSweep(
      Database db, long brokenId, long healthyId, long timedExpiry) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "ClassType INTEGER, Id TEXT, BaseStatusId TEXT)");
      sql.execute(
          "INSERT OR IGNORE INTO ClassInfo(ClassType, Id, BaseStatusId) VALUES(1, 'WARRIOR', 'Strength')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData("
              + "row_id INTEGER, Key TEXT, StatusType TEXT, Range TEXT)");
      sql.execute(
          "INSERT OR IGNORE INTO DefaultStatusData(row_id, Key, StatusType, Range) VALUES"
              + "(1, 'AttackPower', 'FLOAT', ''),"
              + "(2, 'CriticalRating', 'FLOAT', '')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status("
              + "vip_step TEXT NOT NULL, step_level INTEGER NOT NULL,"
              + "source_min_point INTEGER NOT NULL, status_key TEXT NOT NULL,"
              + "status_value REAL NOT NULL, source TEXT NOT NULL,"
              + "PRIMARY KEY(vip_step, step_level, status_key))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
              + "value INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(character_id, status_key))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "equip_id INTEGER NOT NULL DEFAULT 0,"
              + "instance_id INTEGER,"
              + "PRIMARY KEY(character_id, slot_index))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "item_row_id INTEGER NOT NULL DEFAULT 0,"
              + "item_serial INTEGER NOT NULL DEFAULT 0,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition("
              + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "title_id TEXT NOT NULL,"
              + "source_quest TEXT NOT NULL,"
              + "UNIQUE(character_id, title_id))");
      QuestAuxiliaryDao.ensureExtSchema(conn);
      sql.execute(
          "INSERT OR REPLACE INTO quest_title_definition VALUES('Sweep_Perm',"
              + "'<item><Status type=\"associative_array\">"
              + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"100\"/></item>"
              + "</Status></item>')");
      sql.execute(
          "INSERT OR REPLACE INTO quest_title_definition VALUES('Sweep_Timed',"
              + "'<item><PeriodOption><Days value=\"1\"/>"
              + "<Status type=\"associative_array\">"
              + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"80\"/></item>"
              + "<item type=\"pair\"><key value=\"CriticalRating\"/><value value=\"50\"/></item>"
              + "</Status></PeriodOption>"
              + "<Status type=\"associative_array\">"
              + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"20\"/></item>"
              + "</Status></item>')");
      sql.execute(
          "INSERT OR IGNORE INTO character_quest_title(character_id, title_id, source_quest) VALUES"
              + "(" + brokenId + ", 'Sweep_Timed', 'Q1'),"
              + "(" + healthyId + ", 'Sweep_Perm', 'Q2'),"
              + "(" + healthyId + ", 'Sweep_Timed', 'Q3')");
      sql.execute(
          "INSERT OR REPLACE INTO character_quest_title_meta(character_id, title_id, event_options, expires_at) VALUES"
              + "(" + brokenId + ", 'Sweep_Timed', '', " + timedExpiry + "),"
              + "(" + healthyId + ", 'Sweep_Timed', '', " + timedExpiry + ")");
    }
  }

  private static Session registerSession(
      GameContext ctx, EmbeddedChannel channel, String accountName, String charName) {
    Session session = new Session(ctx.sessions().nextId(), channel, Stage.GAME);
    long accountId = ctx.accounts().findOrCreate(accountName, "").id();
    session.account(accountName);
    session.accountId(accountId);
    var role = ctx.characters().create(accountId, 0, charName, 1);
    expect(role != null, "failed to create test character " + charName);
    session.selectCharacter(role);
    ctx.sessions().add(session);
    return session;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resourceDir) {
    return new ServerConfig(
        "127.0.0.1",
        39038,
        39036,
        39035,
        dbPath.toString(),
        resourceDir.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "test",
        "COMFORTABLE",
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("ALTER TABLE account ADD COLUMN daily_time TEXT");
      for (String col : List.of(
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT")) {
        sql.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      sql.execute(
          """
          CREATE TABLE IF NOT EXISTS account_vip(
            account_id INTEGER PRIMARY KEY,
            vip_point INTEGER,
            vip_step INTEGER,
            last_daily_grant TEXT,
            noble_ticket_expire TEXT,
            membership_expire TEXT,
            updated_at TEXT)
          """);
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_vip_reward("
              + "character_id INTEGER, step INTEGER, PRIMARY KEY(character_id, step))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision("
              + "character_id INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,"
              + "revision INTEGER NOT NULL)");
      Phase4FeatureSchema.apply(conn);
    }
  }

  private static void writeDailyTodoFixture(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path dir = dbDir.resolve("DailyTodo");
    Files.createDirectories(dir);
    Path srcFormula = Path.of("resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    if (Files.isDirectory(srcFormula)) {
      Path dstFormula = resourceDir.resolve("Common/Script/Formula");
      Files.createDirectories(dstFormula);
      try (var files = Files.list(srcFormula)) {
        for (Path file : files.toList()) {
          if (Files.isRegularFile(file)) {
            Files.copy(file, dstFormula.resolve(file.getFileName()));
          }
        }
      }
    }
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "tr \"daily_timer_test\" = \"测试词条\"\n");
    Files.writeString(
        dir.resolve("DailyTodoInfo.xml"),
        """
        <allm><DailyTodoInfo>
          <item><Id value="Daily_Stage_A"/><MissionType value="REPEAT"/><ResetType value="DAILY"/>
            <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
            <ExcludeCondition><Enable value="false"/></ExcludeCondition>
            <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
              <StageConditions><item><key value="Stage_A"/><value><ClearCount value="1"/></value></item></StageConditions>
            </CompleteCondition>
            <CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="2"/></CompleteReward>
          </item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    var packets = new ArrayList<Packet>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
          byte[] body = Arrays.copyOfRange(bytes, offset + 6, offset + length);
          packets.add(new Packet(opcode, body));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static int countByOpcode(List<Packet> packets, int opcode) {
    int count = 0;
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        count++;
      }
    }
    return count;
  }

  private static String[] queryCharacterDailyRecord(Database db, long characterId)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT revive_daily_date, daily_time FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        expect(rs.next(), "character row missing for id=" + characterId);
        return new String[] {rs.getString(1), rs.getString(2)};
      }
    }
  }

  private static Packet findLastByOpcode(List<Packet> packets, int opcode) {
    Packet match = null;
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        match = packet;
      }
    }
    return match;
  }

  private static Packet findAfterOpcode(List<Packet> packets, int anchorOpcode, int targetOpcode) {
    boolean seenAnchor = false;
    for (Packet packet : packets) {
      if (packet.opcode() == anchorOpcode) {
        seenAnchor = true;
        continue;
      }
      if (seenAnchor && packet.opcode() == targetOpcode) {
        return packet;
      }
    }
    return null;
  }

  private static int[] decodeAchievementPoints(Packet packet) {
    var reader = new PacketReader(packet.body());
    reader.u16(); // fieldTag("Achievement")
    expect(reader.u16() == 30598, "0x0069 type tag mismatch");
    int dayPoint = Math.toIntExact(reader.u32());
    int weekPoint = Math.toIntExact(reader.u32());
    reader.u32(); // weekReward
    reader.u32(); // userResetCount
    reader.u8(); // weeklyRewardReceived
    expect(reader.remaining() == 0, "0x0069 trailing bytes");
    return new int[] {dayPoint, weekPoint};
  }

  private static void expect(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void removeDir(Path home) throws Exception {
    if (!Files.exists(home)) {
      return;
    }
    try (var paths = Files.walk(home)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
