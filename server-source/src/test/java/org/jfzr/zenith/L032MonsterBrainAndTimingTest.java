// 【模块职责】验证练习怪防溢出权重归一化、距离段升序稳定排序与最小 1 拍预警前摇下限。
// 【上下游】调用 TieredMonsterBrain.Profile、NativeNpcActionClock 与 SparringRoom 隔离验证。
// 【线程模型与不变量】单线程独立房间与临时目录；不访问生产数据库、私有资产或游戏会话。
// 【修改指南】编译服务端后运行 org.jfzr.zenith.L032MonsterBrainAndTimingTest 复核三项回归。
package org.jfzr.zenith;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.NativeNpcActionClock;
import org.jfzr.feature.dojo.SparringRoom;
import org.jfzr.feature.dojo.StockNpcDecisionBook.ActionFile;
import org.jfzr.feature.dojo.StockNpcDecisionBook.Actor;
import org.jfzr.feature.dojo.StockNpcDecisionBook.Condition;

public final class L032MonsterBrainAndTimingTest {
  private L032MonsterBrainAndTimingTest() {}

  public static void main(String[] args) throws Exception {
    verifyOverflowWeightsNormalized();
    verifyDistanceBandsSortedAscending();
    verifyZeroLaunchNativeWindupFloor();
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
