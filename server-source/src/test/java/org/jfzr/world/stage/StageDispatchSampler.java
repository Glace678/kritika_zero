/*
 * 【模块职责】只对同一进程的指定测试线程做额外栈采样，排查波次首发开销；样本不作为计时结论。
 * 【上游入口与下游输出】复用 StageRoomIntegrationRegression 的隔离库校验与业务路径，仅写类名、方法和计数。
 * 【线程模型与不变量】后台线程只观察本次测试入口，不附加其他进程；测试结束即撤销，采样不改变角色或请求。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不要采集环境、栈参数或外部线程，性能报告必须另跑未采样的冷进程。
 */
package org.jfzr.world.stage;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.LockSupport;

public final class StageDispatchSampler {
  static volatile Thread target;
  private final Map<String, Integer> samples = new TreeMap<>();
  private volatile boolean done;

  private StageDispatchSampler() {}

  public static void main(String[] args) throws Exception {
    var probe = new StageDispatchSampler();
    target = Thread.currentThread();
    Thread worker = Thread.ofPlatform().daemon().name("stage-test-sampler").start(probe::observe);
    try {
      StageRoomIntegrationRegression.main(args);
    } finally {
      probe.done = true;
      LockSupport.unpark(worker);
      worker.join(5000);
      if (!worker.isAlive()) {
        probe.samples.forEach((name, count) -> System.out.println("SAMPLED " + count + " " + name));
      }
    }
    if (worker.isAlive() || probe.samples.isEmpty()) {
      throw new IllegalStateException("Incomplete stage dispatch observation");
    }
  }

  private void observe() {
    while (!done) {
      Thread owner = target;
      var trace = owner.getStackTrace();
      if (dispatch(trace)) {
        String label = owner.getName().equals("main") ? "test" : "netty";
        StringBuilder chain = new StringBuilder(label + " ");
        for (var frame : trace) {
          String type = frame.getClassName();
          if (type.startsWith("org.jfzr.") && !type.contains("Regression") && !type.contains("Sampler")) {
            chain.append(type.substring(type.lastIndexOf('.') + 1)).append('.').append(frame.getMethodName());
            chain.append(' ');
          }
        }
        samples.merge(chain.toString().strip(), 1, Integer::sum);
      }
      LockSupport.parkNanos(2_000_000L);
    }
  }

  private static boolean dispatch(StackTraceElement[] trace) {
    String name = StageRoomIntegrationRegression.class.getName();
    for (var frame : trace) {
      if (name.equals(frame.getClassName()) && "send".equals(frame.getMethodName())) {
        return true;
      }
    }
    return false;
  }
}
