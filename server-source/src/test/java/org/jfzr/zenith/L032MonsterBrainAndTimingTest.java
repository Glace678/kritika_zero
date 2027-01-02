// 【模块职责】验证练习怪防溢出权重归一化、距离段升序稳定排序与最小 1 拍预警前摇下限。
// 【上下游】调用 TieredMonsterBrain.Profile、NativeNpcActionClock 与 SparringRoom 隔离验证。
// 【线程模型与不变量】单线程独立房间与临时目录；不访问生产数据库、私有资产或游戏会话。
// 【修改指南】编译服务端后运行 org.jfzr.zenith.L032MonsterBrainAndTimingTest 复核三项回归。
package org.jfzr.zenith;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.AdminSupport;
import org.jfzr.combat.NativeNpcActionClock;
import org.jfzr.feature.dojo.SparringRoom;
import org.jfzr.feature.dojo.StockNpcDecisionBook.ActionFile;
import org.jfzr.feature.dojo.StockNpcDecisionBook.Actor;
import org.jfzr.feature.dojo.StockNpcDecisionBook.Condition;
import org.jfzr.feature.dojo.StockNpcInspector;

public final class L032MonsterBrainAndTimingTest {
  private L032MonsterBrainAndTimingTest() {}

  public static void main(String[] args) throws Exception {
    verifyOverflowWeightsNormalized();
    verifyDistanceBandsSortedAscending();
    verifyZeroLaunchNativeWindupFloor();
    verifyNullChoiceFieldsRejected();
    verifyInspectorAllowsNullReferencePath();
    verifySpatialSlotterLargeRadiusGuard();
    verifySpatialSlotterHeightGuard();
    System.out.println("PASS L032MonsterBrainAndTimingTest");
  }

  private static void verifyOverflowWeightsNormalized() throws Exception {
    var hugeActor =
        actor(
            "HugeWeights",
            List.of(
                new Condition(0, "5", 0, "StrikeA", "1e308"),
                new Condition(0, "5", 1, "StrikeB", "1e308")),
            List.of());
    Object profile = profileFrom(hugeActor);
    int hitsA = 0;
    int hitsB = 0;
    for (long tick = 0; tick < 997; tick++) {
      String picked = profileChoose(profile, 1.0, 1, tick);
      require(picked != null, "overflowing finite weights must not return null at tick=" + tick);
      if ("StrikeA".equals(picked)) {
        hitsA++;
      } else if ("StrikeB".equals(picked)) {
        hitsB++;
      } else {
        throw new AssertionError("unexpected action: " + picked);
      }
    }
    require(hitsA > 400 && hitsB > 400, "equal 1e308 weights should split evenly: " + hitsA + "/" + hitsB);

    var zeroActor =
        actor(
            "ZeroWeights",
            List.of(
                new Condition(0, "5", 0, "ZeroA", "0"),
                new Condition(0, "5", 1, "ZeroB", "0")),
            List.of());
    require(profileChoose(profileFrom(zeroActor), 1.0, 1, 7L) == null, "all-zero band must return null");

    var mixedActor =
        actor(
            "MixedWeights",
            List.of(
                new Condition(0, "5", 0, "OnlyPositive", "1e308"),
                new Condition(0, "5", 1, "NeverZero", "0")),
            List.of());
    Object mixedProfile = profileFrom(mixedActor);
    for (long tick = 0; tick < 997; tick++) {
      require("OnlyPositive".equals(profileChoose(mixedProfile, 1.0, 2, tick)),
          "zero-weight choice must never be selected");
    }

    Map<String, Object> telegraph = firstTelegraph(hugeActor, null);
    String choice = (String) telegraph.get("stock_choice");
    require("StrikeA".equals(choice) || "StrikeB".equals(choice),
        "SparringRoom must telegraph with overflowing weights, got: " + choice);
  }

  private static void verifyDistanceBandsSortedAscending() throws Exception {
    var reverseActor =
        actor(
            "ReverseBands",
            List.of(
                new Condition(0, "10", 0, "FarAttack", "1"),
                new Condition(1, "2", 0, "NearAttack", "1")),
            List.of());
    Object profile = profileFrom(reverseActor);
    require("NearAttack".equals(profileChoose(profile, 1.0, 1, 5L)),
        "distance=1.0 must match NearAttack instead of FarAttack");
    require("FarAttack".equals(profileChoose(profile, 5.0, 1, 5L)),
        "distance=5.0 must match FarAttack");
    require(profileChoose(profile, 12.0, 1, 5L) == null,
        "distance=12.0 must return null");

    var equalBandActor =
        actor(
            "EqualBands",
            List.of(
                new Condition(0, "3", 0, "FirstBand", "1"),
                new Condition(1, "3", 0, "SecondBand", "1")),
            List.of());
    require("FirstBand".equals(profileChoose(profileFrom(equalBandActor), 1.0, 1, 5L)),
        "equal-distance bands must preserve original band_ord order");

    Map<String, Object> telegraph = firstTelegraph(reverseActor, null);
    require("NearAttack".equals(telegraph.get("stock_choice")),
        "SparringRoom at distance=1.0 must pick NearAttack, got: " + telegraph.get("stock_choice"));
  }

  private static void verifyZeroLaunchNativeWindupFloor() throws Exception {
    Path tempDb = Files.createTempDirectory("l032-native-clock-");
    try {
      Path actionDir = Files.createDirectories(tempDb.resolve("Action"));
      Files.writeString(
          actionDir.resolve("ZeroLaunch.xml"), zeroLaunchXml(), StandardCharsets.UTF_8);

      var clock = new NativeNpcActionClock(tempDb);
      var cues = clock.actions("ZeroLaunchGroup", List.of("/Database/Action/ZeroLaunch.xml"));
      var cue = cues.get("InstantShot");
      require(cue != null, "native cue must load for InstantShot");
      require(cue.launchNanos() == 0L, "expected launchNanos == 0");
      require(cue.launchTicks(SparringRoom.STEP_NANOS) == 0L, "expected launchTicks == 0");

      var nativeActor =
          actor(
              "ZeroLaunchGroup",
              List.of(new Condition(0, "5", 0, "InstantShot", "1")),
              List.of(
                  new ActionFile(
                      "/Database/Action/ZeroLaunch.xml", "ZeroLaunchGroup", true, "explicit_tag")));

      var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
      room.initialPlayer(0, 0, 0);
      spawnWithClock(room, nativeActor, 1.0, clock);

      Map<String, Object> telegraph = advanceUntilTelegraph(room);
      require("registered_xml_unit_speed".equals(telegraph.get("timing_source")),
          "expected registered_xml_unit_speed timing source");
      require(Long.valueOf(0L).equals(telegraph.get("native_launch_ns")),
          "expected native_launch_ns == 0");
      long begin = ((Number) telegraph.get("begin")).longValue();
      long due = ((Number) telegraph.get("due")).longValue();
      require(due - begin >= 1L,
          "zero-launch windup must be at least 1 tick: begin=" + begin + " due=" + due);
      require(findEvent(room.snapshot(), "resolve") == null,
          "action must not resolve on the same tick as its telegraph");

      room.advance();
      Map<String, Object> resolved = findEvent(room.snapshot(), "resolve");
      require(resolved != null, "1-tick windup action must resolve on the next tick");
      require(((Number) resolved.get("tick")).longValue() == begin + 1L,
          "expected resolve at begin + 1");
    } finally {
      deleteRecursively(tempDb);
    }
  }

  private static void verifyNullChoiceFieldsRejected() throws Exception {
    var nullProbActor =
        actor("NullProb", List.of(new Condition(0, "5", 0, "StrikeA", null)), List.of());
    expectProfileIae(nullProbActor, "missing registered NPC probability field");

    var nullActionActor =
        actor("NullAction", List.of(new Condition(0, "5", 0, null, "1")), List.of());
    expectProfileIae(nullActionActor, "missing registered NPC action field");

    var blankActionActor =
        actor("BlankAction", List.of(new Condition(0, "5", 0, "   ", "1")), List.of());
    expectProfileIae(blankActionActor, "missing registered NPC action field");
  }

  private static void verifyInspectorAllowsNullReferencePath() throws Exception {
    var actorWithNullPath =
        actor(
            "NullPathActionList",
            List.of(new Condition(0, "5", 0, "StrikeA", "1")),
            List.of(new ActionFile(null, null, false, "explicit_tag")));
    Method describe = StockNpcInspector.class.getDeclaredMethod("describe", Actor.class);
    describe.setAccessible(true);
    Object described = describe.invoke(null, actorWithNullPath);
    String json = AdminSupport.json(described);
    require(json.contains("\"action_file_registrations\""), "inspector JSON missing registrations");
    require(json.contains("\"path\":null"), "inspector JSON must serialize null path: " + json);
  }

  private static void verifySpatialSlotterLargeRadiusGuard() throws Exception {
    var hugeRadiusActor =
        new Actor(
            "l032-fixture", 1, "HugeRadiusNpc", "NORMAL", "HugeRadius", "Idle",
            "20", "1e308", "1.0", List.of(new Condition(0, "5", 0, "StrikeA", "1")), List.of());
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    room.initialPlayer(0, 0, 0);
    boolean threwIllegalState = false;
    try {
      room.spawn(hugeRadiusActor, false, 0, 0, 0);
    } catch (IllegalStateException expected) {
      threwIllegalState = "no unoccupied practice slot".equals(expected.getMessage());
    }
    require(threwIllegalState, "radius=1e308 must throw IllegalStateException");

    Class<?> slotterClass = Class.forName("org.jfzr.feature.dojo.MonsterSpatialSlotter");
    Class<?> spaceClass = Class.forName("org.jfzr.feature.dojo.DojoSpace");
    Class<?> pointClass = Class.forName("org.jfzr.feature.dojo.DojoSpace$Point");
    Object space = newDojoSpace(spaceClass);
    Object origin = newDojoPoint(pointClass, 0.0, 0.0, 0.0);
    Method spawn =
        slotterClass.getDeclaredMethod(
            "spawn", List.class, spaceClass, pointClass, double.class, double.class);
    spawn.setAccessible(true);
    for (double badRadius : new double[] {1e308, 16.01, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY}) {
      expectSlotterIllegalState(spawn, space, origin, badRadius, 1.0);
    }
  }

  private static void verifySpatialSlotterHeightGuard() throws Exception {
    Class<?> slotterClass = Class.forName("org.jfzr.feature.dojo.MonsterSpatialSlotter");
    Class<?> spaceClass = Class.forName("org.jfzr.feature.dojo.DojoSpace");
    Class<?> pointClass = Class.forName("org.jfzr.feature.dojo.DojoSpace$Point");
    Object space = newDojoSpace(spaceClass);
    Object origin = newDojoPoint(pointClass, 0.0, 0.0, 0.0);
    Method fits =
        slotterClass.getDeclaredMethod(
            "fits",
            List.class,
            spaceClass,
            pointClass,
            pointClass,
            double.class,
            double.class,
            int.class);
    fits.setAccessible(true);
    require(!(Boolean) fits.invoke(null, List.of(), space, origin, origin, 0.4, 0.0, -1),
        "fits must reject zero height");
    require(!(Boolean) fits.invoke(null, List.of(), space, origin, origin, 0.4, -1.0, -1),
        "fits must reject negative height");
    require(!(Boolean) fits.invoke(null, List.of(), space, origin, origin, 0.4, Double.NaN, -1),
        "fits must reject NaN height");
  }

  private static Object newDojoSpace(Class<?> spaceClass) throws Exception {
    var ctor = spaceClass.getDeclaredConstructor();
    ctor.setAccessible(true);
    return ctor.newInstance();
  }

  private static Object newDojoPoint(Class<?> pointClass, double x, double y, double z)
      throws Exception {
    var ctor = pointClass.getDeclaredConstructor(double.class, double.class, double.class);
    ctor.setAccessible(true);
    return ctor.newInstance(x, y, z);
  }

  private static void expectSlotterIllegalState(
      Method spawn, Object space, Object origin, double radius, double height) throws Exception {
    try {
      spawn.invoke(null, List.of(), space, origin, radius, height);
    } catch (InvocationTargetException failure) {
      Throwable cause = failure.getCause();
      require(
          cause instanceof IllegalStateException
              && "no unoccupied practice slot".equals(cause.getMessage()),
          "expected IllegalStateException for radius=" + radius + ", got: " + cause);
      return;
    }
    throw new AssertionError("expected IllegalStateException for radius=" + radius);
  }

  private static void expectProfileIae(Actor actor, String expectedMessage) throws Exception {
    try {
      profileFrom(actor);
    } catch (InvocationTargetException failure) {
      Throwable cause = failure.getCause();
      require(
          cause instanceof IllegalArgumentException
              && expectedMessage.equals(cause.getMessage()),
          "expected IllegalArgumentException(" + expectedMessage + "), got: " + cause);
      return;
    }
    throw new AssertionError("expected IllegalArgumentException(" + expectedMessage + ")");
  }

  private static String zeroLaunchXml() {
    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <ActionList>
          <Id value="ZeroLaunchGroup"/>
          <Actions>
            <item type="Apple::Sdb::ActionInfo">
              <Id value="InstantShot"/>
              <PlayTime value="0.5"/>
              <States>
                <item type="Apple::Sdb::ActionInfo::State">
                  <Id value="CreateProjectile"/>
                  <StartTime value="0"/>
                  <Params>
                    <item type="pair">
                      <key value="ProjectileId"/>
                      <value value="TestZeroProj"/>
                    </item>
                  </Params>
                </item>
              </States>
            </item>
          </Actions>
        </ActionList>
        """;
  }

  private static Map<String, Object> advanceUntilTelegraph(SparringRoom room) {
    for (int i = 0; i < 30; i++) {
      room.advance();
      Map<String, Object> telegraph = findEvent(room.snapshot(), "telegraph");
      if (telegraph != null) {
        return telegraph;
      }
    }
    throw new AssertionError("expected telegraph event within 30 ticks");
  }

  private static Actor actor(String actionList, List<Condition> options, List<ActionFile> refs) {
    return new Actor(
        "l032-fixture", 1, "L032Npc", "NORMAL", actionList, "Idle", "20", "0.4", "1.0", options, refs);
  }

  private static Object profileFrom(Actor actor) throws Exception {
    Class<?> profileClass = Class.forName("org.jfzr.feature.dojo.TieredMonsterBrain$Profile");
    Method from = profileClass.getDeclaredMethod("from", Actor.class);
    from.setAccessible(true);
    return from.invoke(null, actor);
  }

  private static String profileChoose(Object profile, double distance, int serial, long tick)
      throws Exception {
    Method choose = profile.getClass().getDeclaredMethod("choose", double.class, int.class, long.class);
    choose.setAccessible(true);
    return (String) choose.invoke(profile, distance, serial, tick);
  }

  private static void spawnWithClock(
      SparringRoom room, Actor actor, double x, NativeNpcActionClock clock) throws Exception {
    Method spawn =
        SparringRoom.class.getDeclaredMethod(
            "spawn",
            Actor.class,
            boolean.class,
            double.class,
            double.class,
            double.class,
            NativeNpcActionClock.class);
    spawn.setAccessible(true);
    spawn.invoke(room, actor, false, x, 0.0, 0.0, clock);
  }

  private static Map<String, Object> firstTelegraph(Actor actor, NativeNpcActionClock clock)
      throws Exception {
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    room.initialPlayer(0, 0, 0);
    if (clock == null) {
      room.spawn(actor, false, 1.0, 0, 0);
    } else {
      spawnWithClock(room, actor, 1.0, clock);
    }
    for (int i = 0; i < 30; i++) {
      room.advance();
      Map<String, Object> event = findEvent(room.snapshot(), "telegraph");
      if (event != null) {
        return event;
      }
    }
    throw new AssertionError("no telegraph event observed within 30 ticks");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> findEvent(Map<String, Object> snapshot, String kind) {
    for (Object item : (List<?>) snapshot.get("events")) {
      Map<String, Object> event = (Map<String, Object>) item;
      if (kind.equals(event.get("kind"))) {
        return event;
      }
    }
    return null;
  }

  private static void deleteRecursively(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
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
