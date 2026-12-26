// 【职责】真实 JVM 线程核查：最后一只怪离场后不再空转，下次登记仍能恢复原定时器。
// 【输入输出】仅新建自有 AI 练习房与三个普通怪物，观察本进程创建的工作线程。
// 【不变量】不改战斗参数，不访问游戏客户端、数据库或常驻进程。
// 【复核】从既有 PhaseCCombatAiRegression --ordinary-ai 入口执行。
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;

final class AiRoomDrainRegression {
  static void verify() throws Exception {
    var observed = new AtomicReference<CountDownLatch>();
    var existing = workers();
    try (var room = new MonsterAiScheduler(20, 1, () -> {
      observed.get().countDown();
      return new MonsterAiScheduler.TargetSnapshot(7, 90, 0, true);
    }, null, null)) {
      room.start();
      var first = register(room, 743, observed, existing);
      require(room.unregister(743) != null, "ordinary removal lost its actor");
      confirmRetired(room, first, "unregister");
      var second = register(room, 744, observed, existing);
      room.clear();
      confirmRetired(room, second, "clear");
      var third = register(room, 745, observed, existing);
      room.stop();
      require(!third.isAlive() && !room.isRunning(), "repopulated worker leaked at shutdown");
    }
    System.out.println("PASS two genuinely drained AI workers and a third ordinary rearm");
  }

  private static Thread register(MonsterAiScheduler room, int serial, AtomicReference<CountDownLatch> observed,
      Set<Thread> existing) throws InterruptedException {
    var called = new CountDownLatch(1);
    observed.set(called);
    room.register(new MonsterAiBrain(serial, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, 0));
    require(called.await(3, TimeUnit.SECONDS), "stocked AI room never called its target supplier");
    var current = workers();
    current.removeAll(existing);
    require(current.size() == 1, "unexpected worker count in an occupied room: " + current.size());
    return current.iterator().next();
  }

  private static void confirmRetired(MonsterAiScheduler room, Thread worker, String action)
      throws InterruptedException {
    worker.join(3000);
    System.out.println("Actual AI worker after " + action + ": alive=" + worker.isAlive());
    require(!worker.isAlive() && room.isRunning(), "drained room kept its polling worker after " + action);
  }

  private static Set<Thread> workers() {
    var result = new HashSet<Thread>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.getName().startsWith("jfzr-monster-ai-")) {
        result.add(thread);
      }
    }
    return result;
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
