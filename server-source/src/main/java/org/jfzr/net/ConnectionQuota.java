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

final class ConnectionQuota {
  static final String PROP_MAX_GLOBAL = "jfzr.net.maxConnections";
  static final String PROP_MAX_PER_IP = "jfzr.net.maxConnectionsPerIp";
  static final int DEFAULT_MAX_GLOBAL = 2048;
  static final int DEFAULT_MAX_PER_IP = 32;

  private static final ConnectionQuota SHARED = new ConnectionQuota(true, 0, 0);

  private final boolean dynamicLimits;
  private final int fixedMaxGlobal;
  private final int fixedMaxPerIp;
  private final Map<String, Integer> activeByIp = new HashMap<>();
  private int activeGlobal;

  ConnectionQuota(int maxGlobal, int maxPerIp) {
    this(false, maxGlobal, maxPerIp);
  }

  private ConnectionQuota(boolean dynamicLimits, int fixedMaxGlobal, int fixedMaxPerIp) {
    this.dynamicLimits = dynamicLimits;
    this.fixedMaxGlobal = fixedMaxGlobal;
    this.fixedMaxPerIp = fixedMaxPerIp;
  }

  static ConnectionQuota shared() {
    return SHARED;
  }

  AcquireResult tryAcquire(Channel channel) {
    return tryAcquire(extractRemoteIp(channel == null ? null : channel.remoteAddress()));
  }

  synchronized AcquireResult tryAcquire(String remoteIp) {
    String ip = remoteIp == null || remoteIp.isBlank() ? "unknown" : remoteIp;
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
    Permit permit = new Permit(this, ip);
    return new AcquireResult(true, "ok", ip, activeGlobal, nextIpCount, maxGlobal, maxPerIp, permit);
  }

  private synchronized void release(String ip) {
    if (activeGlobal > 0) {
      activeGlobal--;
    }
    Integer current = activeByIp.get(ip);
    if (current == null || current <= 1) {
      activeByIp.remove(ip);
      return;
    }
    activeByIp.put(ip, current - 1);
  }

  synchronized int activeGlobal() {
    return activeGlobal;
  }

  synchronized int activeForIp(String ip) {
    return activeByIp.getOrDefault(ip, 0);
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
    private final AtomicBoolean released = new AtomicBoolean();

    private Permit(ConnectionQuota owner, String ip) {
      this.owner = owner;
      this.ip = ip;
    }

    void release() {
      if (released.compareAndSet(false, true)) {
        owner.release(ip);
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
