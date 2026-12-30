// 【模块职责】维护全局与单 IP 并发 TCP 连接配额并保证异常关闭不泄漏或下溢。
// 【上游入口与下游输出】TcpService 在接入初始化时申请配额，通道关闭或失活时幂等归还。
// 【线程模型与不变量】配额增减在实例锁内原子完成；每个 Permit 最多释放一次且计数永不为负。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或归还路径后跑 Phase4TransportRegression 与 TcpEventLoopOwnershipRegression。
package org.jfzr.net;

import io.netty.channel.Channel;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jfzr.session.Stage;

final class ConnectionQuota {
  static final String PROP_MAX_GLOBAL = "jfzr.net.maxConnections";
  static final String PROP_MAX_PER_IP = "jfzr.net.maxConnectionsPerIp";
  static final String PROP_WORLD_STATUS_MAX_GLOBAL = "jfzr.net.worldStatusMaxConnections";
  static final String PROP_WORLD_STATUS_MAX_PER_IP = "jfzr.net.worldStatusMaxConnectionsPerIp";
  static final int DEFAULT_MAX_GLOBAL = 2048;
  static final int DEFAULT_MAX_PER_IP = 32;
  static final int DEFAULT_WORLD_STATUS_MAX_GLOBAL = 256;
  static final int DEFAULT_WORLD_STATUS_MAX_PER_IP = 4;

  private static final ConnectionQuota SHARED = new ConnectionQuota(true, 0, 0, 0, 0);

  private final boolean dynamicLimits;
  private final int fixedMaxGlobal;
  private final int fixedMaxPerIp;
  private final int fixedWorldStatusMaxGlobal;
  private final int fixedWorldStatusMaxPerIp;
  private final Map<String, Integer> activeByIp = new HashMap<>();
  private final Map<String, Integer> activeWorldStatusByIp = new HashMap<>();
  private int activeGlobal;
  private int activeWorldStatusGlobal;

  ConnectionQuota(int maxGlobal, int maxPerIp) {
    this(false, maxGlobal, maxPerIp, maxGlobal, maxPerIp);
  }

  ConnectionQuota(
      int maxGlobal, int maxPerIp, int worldStatusMaxGlobal, int worldStatusMaxPerIp) {
    this(false, maxGlobal, maxPerIp, worldStatusMaxGlobal, worldStatusMaxPerIp);
  }

  private ConnectionQuota(
      boolean dynamicLimits,
      int fixedMaxGlobal,
      int fixedMaxPerIp,
      int fixedWorldStatusMaxGlobal,
      int fixedWorldStatusMaxPerIp) {
    this.dynamicLimits = dynamicLimits;
    this.fixedMaxGlobal = fixedMaxGlobal;
    this.fixedMaxPerIp = fixedMaxPerIp;
    this.fixedWorldStatusMaxGlobal = fixedWorldStatusMaxGlobal;
    this.fixedWorldStatusMaxPerIp = fixedWorldStatusMaxPerIp;
  }

  static ConnectionQuota shared() {
    return SHARED;
  }

  AcquireResult tryAcquire(Channel channel) {
    return tryAcquire(channel, null);
  }

  AcquireResult tryAcquire(Channel channel, Stage stage) {
    return tryAcquire(extractRemoteIp(channel == null ? null : channel.remoteAddress()), stage);
  }

  synchronized AcquireResult tryAcquire(String remoteIp) {
    return tryAcquire(remoteIp, null);
  }

  synchronized AcquireResult tryAcquire(String remoteIp, Stage stage) {
    String ip = remoteIp == null || remoteIp.isBlank() ? "unknown" : remoteIp;
    if (stage == Stage.WORLD_STATUS) {
      return tryAcquireWorldStatus(ip);
    }
    return tryAcquireCore(ip);
  }

  private AcquireResult tryAcquireCore(String ip) {
    int maxGlobal = currentMaxGlobal();
    int maxPerIp = currentMaxPerIp();
    int ipCount = activeByIp.getOrDefault(ip, 0);
    if (maxGlobal > 0 && activeGlobal >= maxGlobal) {
      return new AcquireResult(false, "global_limit", ip, activeGlobal, ipCount, maxGlobal, maxPerIp, null);
    }
    if (maxPerIp > 0 && ipCount >= maxPerIp) {
      return new AcquireResult(false, "per_ip_limit", ip, activeGlobal, ipCount, maxGlobal, maxPerIp, null);
    }

    activeGlobal++;
    int nextIpCount = ipCount + 1;
    activeByIp.put(ip, nextIpCount);
    Permit permit = new Permit(this, ip, false);
    return new AcquireResult(true, "ok", ip, activeGlobal, nextIpCount, maxGlobal, maxPerIp, permit);
  }

  private AcquireResult tryAcquireWorldStatus(String ip) {
    int maxGlobal = currentWorldStatusMaxGlobal();
    int maxPerIp = currentWorldStatusMaxPerIp();
    int ipCount = activeWorldStatusByIp.getOrDefault(ip, 0);
    if (maxGlobal > 0 && activeWorldStatusGlobal >= maxGlobal) {
      return new AcquireResult(
          false,
          "stage_global_limit",
          ip,
          activeWorldStatusGlobal,
          ipCount,
          maxGlobal,
          maxPerIp,
          null);
    }
    if (maxPerIp > 0 && ipCount >= maxPerIp) {
      return new AcquireResult(
          false,
          "stage_per_ip_limit",
          ip,
          activeWorldStatusGlobal,
          ipCount,
          maxGlobal,
          maxPerIp,
          null);
    }

    activeWorldStatusGlobal++;
    int nextIpCount = ipCount + 1;
    activeWorldStatusByIp.put(ip, nextIpCount);
    Permit permit = new Permit(this, ip, true);
    return new AcquireResult(
        true, "ok", ip, activeWorldStatusGlobal, nextIpCount, maxGlobal, maxPerIp, permit);
  }

  private synchronized void release(String ip, boolean worldStatus) {
    if (worldStatus) {
      if (activeWorldStatusGlobal > 0) {
        activeWorldStatusGlobal--;
      }
      decrementIpCount(activeWorldStatusByIp, ip);
      return;
    }
    if (activeGlobal > 0) {
      activeGlobal--;
    }
    decrementIpCount(activeByIp, ip);
  }

  private static void decrementIpCount(Map<String, Integer> counts, String ip) {
    Integer current = counts.get(ip);
    if (current == null || current <= 1) {
      counts.remove(ip);
      return;
    }
    counts.put(ip, current - 1);
  }

  synchronized int activeGlobal() {
    return activeGlobal + activeWorldStatusGlobal;
  }

  synchronized int activeForStage(Stage stage) {
    return stage == Stage.WORLD_STATUS ? activeWorldStatusGlobal : activeGlobal;
  }

  synchronized int activeForIp(String ip) {
    return activeByIp.getOrDefault(ip, 0) + activeWorldStatusByIp.getOrDefault(ip, 0);
  }

  synchronized int activeForStageAndIp(Stage stage, String ip) {
    return stage == Stage.WORLD_STATUS
        ? activeWorldStatusByIp.getOrDefault(ip, 0)
        : activeByIp.getOrDefault(ip, 0);
  }

  private int currentMaxGlobal() {
    if (!dynamicLimits) {
      return fixedMaxGlobal;
    }
    return Integer.getInteger(PROP_MAX_GLOBAL, DEFAULT_MAX_GLOBAL);
  }

  private int currentMaxPerIp() {
    if (!dynamicLimits) {
      return fixedMaxPerIp;
    }
    return Integer.getInteger(PROP_MAX_PER_IP, DEFAULT_MAX_PER_IP);
  }

  private int currentWorldStatusMaxGlobal() {
    if (!dynamicLimits) {
      return fixedWorldStatusMaxGlobal;
    }
    return Integer.getInteger(PROP_WORLD_STATUS_MAX_GLOBAL, DEFAULT_WORLD_STATUS_MAX_GLOBAL);
  }

  private int currentWorldStatusMaxPerIp() {
    if (!dynamicLimits) {
      return fixedWorldStatusMaxPerIp;
    }
    return Integer.getInteger(PROP_WORLD_STATUS_MAX_PER_IP, DEFAULT_WORLD_STATUS_MAX_PER_IP);
  }

  static String extractRemoteIp(SocketAddress remoteAddress) {
    if (remoteAddress instanceof InetSocketAddress inet) {
      if (inet.getAddress() != null) {
        return inet.getAddress().getHostAddress();
      }
      if (inet.getHostString() != null && !inet.getHostString().isBlank()) {
        return inet.getHostString();
      }
    }
    return "unknown";
  }

  static final class Permit {
    private final ConnectionQuota owner;
    private final String ip;
    private final boolean worldStatus;
    private final AtomicBoolean released = new AtomicBoolean();

    private Permit(ConnectionQuota owner, String ip, boolean worldStatus) {
      this.owner = owner;
      this.ip = ip;
      this.worldStatus = worldStatus;
    }

    void release() {
      if (released.compareAndSet(false, true)) {
        owner.release(ip, worldStatus);
      }
    }
  }

  record AcquireResult(
      boolean allowed,
      String reason,
      String remoteIp,
      int activeGlobal,
      int activeForIp,
      int maxGlobal,
      int maxPerIp,
      Permit permit) {}
}
