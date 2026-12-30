// 【模块职责】为单机已核验练习房提供有界的原生体积和关节接触计算队列。
// 【上游入口与下游输出】启动期显式装载固定 ABI；一次付费双斩只交付一份不可变原创场景结果。
// 【线程模型与不变量】单原生工作线程、固定排队上限，游戏房间的所有状态仍只能由房间线程发布。
// 【安全修改指南】禁止普通场景、网络路径或未知 DLL 激活本功能，关闭后的结果不得发布。
package org.jfzr.physics.authored;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PracticeSceneBackend implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(PracticeSceneBackend.class);
  private static final int WAITING_ROOMS = 2;
  private static final String ACTIVE = "jfzr.p14.authoredPracticeScene";
  private static final String DEPLOYMENT = "jfzr.p14.authoredPracticeDeployment";
  private static final String CAPTURE = "jfzr.p14.capturePaidPractice";
  private final ScenePhysics provider;
  private final ThreadPoolExecutor nativeLane;
  private final AtomicBoolean closed = new AtomicBoolean();

  private PracticeSceneBackend(ScenePhysics provider) {
    this.provider = provider;
    nativeLane = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(WAITING_ROOMS),
        Thread.ofPlatform().daemon().name("zenith-practice-physics").factory());
  }

  public static PracticeSceneBackend configured(boolean verifiedSoloTimeline) {
    if (!verifiedSoloTimeline || !Boolean.getBoolean(ACTIVE)) {
      return null;
    }
    try {
      String directory = System.getProperty(DEPLOYMENT, "");
      if (directory.isBlank()) {
        throw new IOException("Missing explicit authored practice deployment");
      }
      ScenePhysics provider = ScenePhysicsFactory.open(true, Path.of(directory));
      return assemble(provider, PracticeSceneBackend::new);
    } catch (IOException | IllegalArgumentException refused) {
      LOG.warn("Authored practice scene disabled during preflight: {}", refused.getMessage());
      return null;
    }
  }

  private static PracticeSceneBackend assemble(
      ScenePhysics provider, Function<ScenePhysics, PracticeSceneBackend> constructor) {
    try {
      return constructor.apply(provider);
    } catch (RuntimeException | Error failure) {
      closeWithSuppressed(provider, failure);
      throw failure;
    }
  }

  private static void closeWithSuppressed(ScenePhysics provider, Throwable primary) {
    if (provider == null) {
      return;
    }
    try {
      provider.close();
    } catch (Throwable closeFailure) {
      primary.addSuppressed(closeFailure);
    }
  }

  public boolean queue(Consumer<ScenePhysics.Outcome> publish) {
    return submit(() -> solve(publish));
  }

  public void observe(long castId, ScenePhysics.Outcome geometry) {
    if (Boolean.getBoolean(CAPTURE)) {
      submit(() -> capture(castId, geometry));
    }
  }

  private boolean submit(Runnable work) {
    if (closed.get()) {
      return false;
    }
    try {
      nativeLane.execute(work);
      return true;
    } catch (RejectedExecutionException fullOrClosing) {
      LOG.debug("Practice physics task not queued: lane is full or closing");
      return false;
    }
  }

  private static void capture(long castId, ScenePhysics.Outcome geometry) {
    try {
      PracticeSceneRecording.record(castId, geometry);
    } catch (LinkageError | IllegalArgumentException unavailable) {
      LOG.debug("Local authored scene recording unavailable: {}", unavailable.getClass().getSimpleName());
    }
  }

  private void solve(Consumer<ScenePhysics.Outcome> publish) {
    ScenePhysics.Outcome result = null;
    try {
      result = TrainingLabLayout.doubleSlash(provider);
    } catch (IllegalArgumentException | IllegalStateException refused) {
      if (!closed.get()) {
        LOG.warn("Authored practice scene outcome rejected: {}", refused.getClass().getSimpleName());
      }
    }
    if (!closed.get()) {
      publish.accept(result);
    }
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      nativeLane.shutdownNow();
      provider.close();
    }
  }
}
