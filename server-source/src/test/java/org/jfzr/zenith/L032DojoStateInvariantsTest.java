// 【模块职责】验证 L032 道场玩家状态机的闪避反制互斥、闪避限速、倒地冻结与正伤害契约。
// 【上下游】独立调用 SparringRoom 公开入口与同域反射校验 DojoPlayerState 和 BossHabitEstimator。
// 【线程模型与不变量】单线程隔离道场演练，不触碰真实会话或数据库；所有断言确定性可复现。
// 【验证入口】编译 server.jar 后运行 java org.jfzr.zenith.L032DojoStateInvariantsTest。
package org.jfzr.zenith;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.dojo.SparringRoom;
import org.jfzr.feature.dojo.StockNpcDecisionBook;

public final class L032DojoStateInvariantsTest {
  private L032DojoStateInvariantsTest() {}

  public static void main(String[] args) throws Exception {
    verifyCounterBlockedDuringDodge();
    verifyWalkPlusDodgeSpeedCap();
    verifyDownedFreezesDodgeAndHabits();
    verifyGuardBlockedDuringDodgeAndDowned();
    verifySetWallRejectsOccupiedWallArea();
    verifyPositiveDamageAndDownedHurtContract();
    verifyHabitEstimatorStressStream();
    System.out.println("PASS L032DojoStateInvariantsTest");
  }

  private static StockNpcDecisionBook.Actor testActor() {
    var band = new StockNpcDecisionBook.Condition(0, "20", 1, "owned_strike", "1");
    return new StockNpcDecisionBook.Actor(
        "l032-invariant-fixture",
        1,
        "L032Actor",
        "NORMAL",
        "",
        "Idle",
        "20",
        "0.4",
        "1",
        List.of(band),
        List.of());
  }

  private static void verifyCounterBlockedDuringDodge() {
    var room = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    room.initialPlayer(0, 0, 0);
    int serial = room.spawn(testActor(), false, 1.5, 0, 0);
    waitForTelegraph(room, 60);

    require(room.dodge(1), "正常闪避应启动成功");
    require(!room.counter(serial), "闪避启动当拍必须拒绝反制");

    for (int step = 0; step < 5; step++) {
      room.advance();
      var snap = room.snapshot();
      require(Boolean.TRUE.equals(snap.get("player_evading")), "闪避无敌期 5 拍内应保持闪避态");
      require(!room.counter(serial), "闪避无敌期内必须拒绝反制，step=" + step);
    }

    room.advance();
    var afterDodge = room.snapshot();
    require(Boolean.FALSE.equals(afterDodge.get("player_evading")), "第 6 拍后应退出闪避态");
    require(intVal(afterDodge, "completed_dodge_samples") == 1, "正常闪避结束后应记录 1 条习惯样本");

    // 验证非闪避正常状态下反制依然保持 12 拍硬直与 10 拍冷却
    var room2 = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    room2.initialPlayer(0, 0, 0);
    int serial2 = room2.spawn(testActor(), false, 1.5, 0, 0);
    waitForTelegraph(room2, 60);
    long tickBeforeCounter = longVal(room2.snapshot(), "tick");
    require(room2.counter(serial2), "非闪避预警期内正常反制必须成功");
    var npc = firstNpc(room2.snapshot());
    require(
        longVal(npc, "stagger_until") == tickBeforeCounter + 12,
        "正常反制必须保持 12 拍硬直窗口");
    require(!room2.counter(serial2), "反制冷却期内不能立即二次反制");
  }

  private static void verifyWalkPlusDodgeSpeedCap() {
    var room = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    room.initialPlayer(0, 0, 0);
    room.walk(4.0, 0.0);
    require(room.dodge(1), "走位时发起闪避应成功");

    for (int step = 0; step < 5; step++) {
      var beforePos = pointList(room.snapshot(), "player_position");
      room.advance();
      var snap = room.snapshot();
      var afterPos = pointList(snap, "player_position");
      var vel = pointList(snap, "player_velocity");
      double stepDist = norm3(
          afterPos.get(0) - beforePos.get(0),
          afterPos.get(1) - beforePos.get(1),
          afterPos.get(2) - beforePos.get(2));
      double speed = norm3(vel.get(0), vel.get(1), vel.get(2));
      require(stepDist <= 0.20 + 1e-9, "走位叠闪避单拍位移不得超过 0.20m，实测=" + stepDist);
      require(speed <= 4.0 + 1e-9, "走位叠闪避合速度不得超过 4.0 m/s，实测=" + speed);
      require(Math.abs(speed - 2.8) < 1e-6, "闪避优先于步行，速度应为 2.8 m/s，实测=" + speed);
    }

    // 第 6 拍退出闪避后恢复步行，但 12 拍冷却尚未结束
    room.advance();
    var after = room.snapshot();
    var velAfter = pointList(after, "player_velocity");
    double walkSpeed = norm3(velAfter.get(0), velAfter.get(1), velAfter.get(2));
    require(Math.abs(walkSpeed - 4.0) < 1e-6, "闪避结束后应恢复正常 4.0 m/s 走位");
    require(!room.dodge(-1), "12 拍冷却未结束前不可再次闪避");

    for (int i = 0; i < 6; i++) {
      room.advance();
    }
    require(room.dodge(-1), "达到 12 拍冷却后应允许再次闪避");
  }

  private static void verifyDownedFreezesDodgeAndHabits() throws Exception {
    var room = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    room.initialPlayer(0, 0, 0);
    room.walk(4.0, 2.0);
    room.guard(true);
    require(room.dodge(1), "闪避应成功启动");
    room.advance();

    Object player = field(SparringRoom.class, "player").get(room);
    Field hpField = field(player.getClass(), "hp");
    Field guardField = field(player.getClass(), "guard");
    hpField.setInt(player, 0);
    guardField.setBoolean(player, true);

    var posAtDown = pointList(room.snapshot(), "player_position");
    int samplesAtDown = intVal(room.snapshot(), "completed_dodge_samples");

    for (int step = 0; step < 10; step++) {
      room.advance();
      var snap = room.snapshot();
      var pos = pointList(snap, "player_position");
      var vel = pointList(snap, "player_velocity");
      require(pos.equals(posAtDown), "倒地后严禁继续位移，step=" + step);
      require(norm3(vel.get(0), vel.get(1), vel.get(2)) == 0.0, "倒地后速度必须归零");
      require(Boolean.FALSE.equals(snap.get("player_evading")), "倒地后必须清零闪避态");
      require(Boolean.FALSE.equals(snap.get("player_guard")), "倒地后必须清零格挡态");
      require(
          intVal(snap, "completed_dodge_samples") == samplesAtDown,
          "倒地后严禁向 BossHabitEstimator 写入伪样本");
    }
    require(!room.dodge(-1), "倒地后不可再次发起闪避");
  }

  private static void verifyGuardBlockedDuringDodgeAndDowned() throws Exception {
    var room = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    room.initialPlayer(0, 0, 0);
    Object player = field(SparringRoom.class, "player").get(room);
    Method defense = player.getClass().getDeclaredMethod("defense", long.class);
    defense.setAccessible(true);

    // 正常站立状态允许开启/关闭格挡
    room.guard(true);
    require(Boolean.TRUE.equals(room.snapshot().get("player_guard")), "正常站立时 guard(true) 应生效");
    room.guard(false);
    require(Boolean.FALSE.equals(room.snapshot().get("player_guard")), "guard(false) 应解除格挡");

    // 先 dodge(1) 再 guard(true)，快照必须保持 player_evading=true, player_guard=false
    require(room.dodge(1), "正常闪避应启动成功");
    room.guard(true);
    var immediate = room.snapshot();
    require(Boolean.TRUE.equals(immediate.get("player_evading")), "闪避中应保持 player_evading=true");
    require(Boolean.FALSE.equals(immediate.get("player_guard")), "闪避中调用 guard(true) 必须保持 player_guard=false");

    for (int step = 0; step < 5; step++) {
      room.advance();
      room.guard(true);
      var snap = room.snapshot();
      require(Boolean.TRUE.equals(snap.get("player_evading")), "闪避 5 拍内应保持闪避态，step=" + step);
      require(Boolean.FALSE.equals(snap.get("player_guard")), "闪避 5 拍内调用 guard(true) 必须保持 false，step=" + step);
    }

    // 第 6 拍退出闪避后不得残留 guard 状态
    room.advance();
    var tick6Snap = room.snapshot();
    long tick6 = longVal(tick6Snap, "tick");
    require(Boolean.FALSE.equals(tick6Snap.get("player_evading")), "第 6 拍应退出闪避态");
    require(Boolean.FALSE.equals(tick6Snap.get("player_guard")), "第 6 拍 player_guard 必须为 false");
    require(!"guard".equals(invokeUnwrapped(defense, player, tick6)), "第 6 拍防御态不得为 guard");

    // 倒地后调用 guard(true) 保持 player_guard=false，且 guard(false) 始终安全
    Field hpField = field(player.getClass(), "hp");
    hpField.setInt(player, 0);
    room.guard(true);
    require(Boolean.FALSE.equals(room.snapshot().get("player_guard")), "倒地后调用 guard(true) 必须保持 player_guard=false");
    room.advance();
    room.guard(true);
    require(Boolean.FALSE.equals(room.snapshot().get("player_guard")), "倒地推进后调用 guard(true) 仍须保持 player_guard=false");
    room.guard(false);
    require(Boolean.FALSE.equals(room.snapshot().get("player_guard")), "倒地后调用 guard(false) 应保持 false 且不抛异常");
  }

  private static void verifySetWallRejectsOccupiedWallArea() {
    // 玩家位于墙体占用区 (2.15, 0, 0) 时开启墙体必须被拒绝且墙体维持关闭
    var playerInWall = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    playerInWall.initialPlayer(2.15, 0, 0);
    expectIllegalState(() -> playerInWall.setWall(true), "玩家位于 (2.15, 0, 0) 时 setWall(true)");
    require(Boolean.FALSE.equals(playerInWall.snapshot().get("wall")), "玩家占墙被拒后墙体必须维持关闭");

    // 怪物位于墙体占用区 (2.15, 0, 0) 时开启墙体必须被拒绝且墙体维持关闭
    var mobInWall = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    mobInWall.initialPlayer(0, 0, 0);
    mobInWall.spawn(testActor(), false, 2.15, 0, 0);
    expectIllegalState(() -> mobInWall.setWall(true), "怪物位于 (2.15, 0, 0) 时 setWall(true)");
    require(Boolean.FALSE.equals(mobInWall.snapshot().get("wall")), "怪物占墙被拒后墙体必须维持关闭");

    // 实体均不在墙区时允许开启、重复开启保持幂等、关闭正常生效
    var clearRoom = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    clearRoom.initialPlayer(0, 0, 0);
    clearRoom.spawn(testActor(), false, -2.0, 0, 0);
    clearRoom.setWall(true);
    require(Boolean.TRUE.equals(clearRoom.snapshot().get("wall")), "无实体占墙时 setWall(true) 应成功开启");
    clearRoom.setWall(true);
    require(Boolean.TRUE.equals(clearRoom.snapshot().get("wall")), "已启墙时重复 setWall(true) 应保持幂等");
    clearRoom.setWall(false);
    require(Boolean.FALSE.equals(clearRoom.snapshot().get("wall")), "setWall(false) 应正常关闭墙体");
  }

  private static void verifyPositiveDamageAndDownedHurtContract() throws Exception {
    var room = new SparringRoom(40, SparringRoom.Mode.AUTHORED_PRACTICE);
    room.initialPlayer(0, 0, 0);
    Object player = field(SparringRoom.class, "player").get(room);
    Object space = field(SparringRoom.class, "space").get(room);
    Class<?> pointClass = Class.forName("org.jfzr.feature.dojo.DojoSpace$Point");
    Constructor<?> pointCtor =
        pointClass.getDeclaredConstructor(double.class, double.class, double.class);
    pointCtor.setAccessible(true);
    Object attacker = pointCtor.newInstance(1.0, 0.0, 0.0);

    Method hurt =
        player.getClass().getDeclaredMethod("hurt", int.class, pointClass, long.class, space.getClass());
    hurt.setAccessible(true);
    Field hpField = field(player.getClass(), "hp");
    Field atField = field(player.getClass(), "at");
    Field stunField = field(player.getClass(), "stunUntil");

    expectIllegalArgument(() -> invokeUnwrapped(hurt, player, 0, attacker, 1L, space), "hurt(0)");
    expectIllegalArgument(() -> invokeUnwrapped(hurt, player, -50, attacker, 1L, space), "hurt(-50)");
    require(hpField.getInt(player) == 100, "非法伤害被拒绝后 hp 必须维持 100");

    // 正常致死扣血，hp 归 0
    invokeUnwrapped(hurt, player, 150, attacker, 5L, space);
    require(hpField.getInt(player) == 0, "过量伤害后 hp 应钳制在 0");
    require(stunField.getLong(player) == 8L, "致死一击记录当前硬直截止拍");
    Object posAfterLethal = atField.get(player);

    // 倒地后再次受击不得二次击退或刷新 stunUntil
    invokeUnwrapped(hurt, player, 25, attacker, 20L, space);
    require(hpField.getInt(player) == 0, "倒地后再受击 hp 必须维持 0");
    require(posAfterLethal.equals(atField.get(player)), "倒地后再受击不得施加二次击退");
    require(stunField.getLong(player) == 8L, "倒地后再受击不得刷新 stunUntil");
  }

  private static void verifyHabitEstimatorStressStream() throws Exception {
    Class<?> estimatorClass = Class.forName("org.jfzr.feature.dojo.BossHabitEstimator");
    Constructor<?> ctor = estimatorClass.getDeclaredConstructor();
    ctor.setAccessible(true);
    Object estimator = ctor.newInstance();
    Method completed = estimatorClass.getDeclaredMethod("completed", int.class);
    Method size = estimatorClass.getDeclaredMethod("size");
    Method bias = estimatorClass.getDeclaredMethod("bias");
    completed.setAccessible(true);
    size.setAccessible(true);
    bias.setAccessible(true);

    expectIllegalArgument(() -> invokeUnwrapped(completed, estimator, 0), "completed(0)");
    expectIllegalArgument(() -> invokeUnwrapped(completed, estimator, 2), "completed(2)");

    for (int i = 0; i < 10_000; i++) {
      int side = streamSide(i);
      invokeUnwrapped(completed, estimator, side);
      int currentSize = (int) invokeUnwrapped(size, estimator);
      double currentBias = (double) invokeUnwrapped(bias, estimator);
      require(currentSize >= 1 && currentSize <= 6, "环形缓冲容量越界: " + currentSize);
      require(Double.isFinite(currentBias), "bias 必须为有限数: " + currentBias);
      require(
          currentBias == 0.0 || currentBias == 0.38 || currentBias == -0.38,
          "bias 超出合法枚举集合: " + currentBias);
    }

    // 最后一段为连续 2,500 次右闪，bias 必须稳定在 +0.38
    require((double) invokeUnwrapped(bias, estimator) == 0.38, "连续右闪流后 bias 应为 +0.38");
  }

  private static int streamSide(int index) {
    if (index < 2_500) {
      return 1;
    }
    if (index < 5_000) {
      return -1;
    }
    if (index < 7_500) {
      return (index % 2 == 0) ? 1 : -1;
    }
    return 1;
  }

  private static void waitForTelegraph(SparringRoom room, int maxTicks) {
    for (int i = 0; i < maxTicks; i++) {
      room.advance();
      var npc = firstNpc(room.snapshot());
      if (npc.containsKey("warning_due_tick")) {
        return;
      }
    }
    throw new AssertionError("等待怪物进入预警状态超时");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> firstNpc(Map<String, Object> snap) {
    var npcs = (List<Map<String, Object>>) snap.get("npcs");
    require(npcs != null && !npcs.isEmpty(), "快照中缺少 NPC 记录");
    return npcs.get(0);
  }

  @SuppressWarnings("unchecked")
  private static List<Double> pointList(Map<String, Object> snap, String key) {
    var list = (List<Double>) snap.get(key);
    require(list != null && list.size() == 3, "快照缺少三维坐标字段: " + key);
    return list;
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static long longVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static double norm3(double x, double y, double z) {
    return Math.sqrt(x * x + y * y + z * z);
  }

  private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    return f;
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static Object invokeUnwrapped(Method method, Object target, Object... args)
      throws Exception {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof Exception e) {
        throw e;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw new RuntimeException(cause);
    }
  }

  private static void expectIllegalArgument(ThrowingCall call, String label) {
    try {
      call.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError(label + " 抛出了非预期异常: " + other, other);
    }
    throw new AssertionError(label + " 必须抛出 IllegalArgumentException");
  }

  private static void expectIllegalState(ThrowingCall call, String label) {
    try {
      call.run();
    } catch (IllegalStateException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError(label + " 抛出了非预期异常: " + other, other);
    }
    throw new AssertionError(label + " 必须抛出 IllegalStateException");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
