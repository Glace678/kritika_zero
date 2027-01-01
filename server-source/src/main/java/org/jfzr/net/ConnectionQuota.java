// 【模块职责】维护全局、分阶段预留与单 IP 并发 TCP 连接配额，规范化远端 IP 并保证异常关闭零泄漏与零负漂移。
// 【上游入口与下游输出】TcpService 在接入初始化时申请配额，通道关闭或失活时通过 Permit 幂等归还。
// 【线程模型与不变量】配额判定与增减在实例锁内原子完成；Permit 基于 AtomicBoolean CAS 最多释放一次，计数基于 CAS 防下溢。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值、阶段隔离或归还路径后跑 TcpEventLoopOwnershipRegression 与 L046QuotaAndRateLimitTest。
package org.jfzr.net;

import io.netty.channel.Channel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.session.Stage;

public final class ConnectionQuota {
  public static final String PROP_MAX_GLOBAL = "jfzr.net.maxConnections";
  public static final String PROP_MAX_PER_IP = "jfzr.net.maxConnectionsPerIp";
  public static final String PROP_WORLD_STATUS_MAX_GLOBAL = "jfzr.net.worldStatusMaxConnections";
  public static final String PROP_WORLD_STATUS_MAX_PER_IP = "jfzr.net.worldStatusMaxConnectionsPerIp";
  public static final int DEFAULT_MAX_GLOBAL = 2048;
  public static final int DEFAULT_MAX_PER_IP = 32;
  public static final int DEFAULT_WORLD_STATUS_MAX_GLOBAL = 512;
  public static final int DEFAULT_WORLD_STATUS_MAX_PER_IP = 8;
  public static final int ENTRY_STAGE_SHARE_PERCENT = 35;

  private static final ConnectionQuota SHARED =
      new ConnectionQuota(PROP_MAX_GLOBAL, DEFAULT_MAX_GLOBAL, PROP_MAX_PER_IP, DEFAULT_MAX_PER_IP, true);
  private static final ConnectionQuota WORLD_STATUS_SHARED =
      new ConnectionQuota(PROP_WORLD_STATUS_MAX_GLOBAL, DEFAULT_WORLD_STATUS_MAX_GLOBAL,
          PROP_WORLD_STATUS_MAX_PER_IP, DEFAULT_WORLD_STATUS_MAX_PER_IP, false);

  private final boolean dynamicLimits;
  private final boolean enforceEntryStageCap;
  private final int fixedMaxGlobal;
  private final int fixedMaxPerIp;
  private final String maxGlobalProp;
  private final int defaultMaxGlobal;
  private final String maxPerIpProp;
  private final int defaultMaxPerIp;
  private final Map<String, Integer> activeByIp = new HashMap<>();
  private final AtomicInteger activeGlobal = new AtomicInteger();
  private final AtomicInteger activeEntry = new AtomicInteger();

  public ConnectionQuota(int maxGlobal, int maxPerIp) {
    this(false, true, sanitizeLimit(maxGlobal, DEFAULT_MAX_GLOBAL), sanitizeLimit(maxPerIp, DEFAULT_MAX_PER_IP), null, 0, null, 0);
  }

  private ConnectionQuota(
      String maxGlobalProp, int defaultMaxGlobal, String maxPerIpProp, int defaultMaxPerIp, boolean enforceEntryStageCap) {
    this(true, enforceEntryStageCap, 0, 0, maxGlobalProp, defaultMaxGlobal, maxPerIpProp, defaultMaxPerIp);
  }

  private ConnectionQuota(
      boolean dynamicLimits,
      boolean enforceEntryStageCap,
      int fixedMaxGlobal,
      int fixedMaxPerIp,
      String maxGlobalProp,
      int defaultMaxGlobal,
      String maxPerIpProp,
      int defaultMaxPerIp) {
    this.dynamicLimits = dynamicLimits;
    this.enforceEntryStageCap = enforceEntryStageCap;
    this.fixedMaxGlobal = sanitizeLimit(fixedMaxGlobal, DEFAULT_MAX_GLOBAL);
    this.fixedMaxPerIp = sanitizeLimit(fixedMaxPerIp, DEFAULT_MAX_PER_IP);
    this.maxGlobalProp = maxGlobalProp;
    this.defaultMaxGlobal = defaultMaxGlobal;
    this.maxPerIpProp = maxPerIpProp;
    this.defaultMaxPerIp = defaultMaxPerIp;
  }

  public static ConnectionQuota shared() {
    return SHARED;
  }

  public static ConnectionQuota worldStatus() {
    return WORLD_STATUS_SHARED;
  }

  public static ConnectionQuota defaultFor(Stage stage) {
    return stage == Stage.WORLD_STATUS ? WORLD_STATUS_SHARED : SHARED;
  }

  public AcquireResult tryAcquire(Channel channel) {
    return tryAcquire(Stage.GAME, channel);
  }

  public AcquireResult tryAcquire(Stage stage, Channel channel) {
    SocketAddress remote = channel == null ? null : channel.remoteAddress();
    return tryAcquire(stage, remote);
  }

  public AcquireResult tryAcquire(Stage stage, SocketAddress remoteAddress) {
    return tryAcquire(stage, extractRemoteIp(remoteAddress));
  }

  public AcquireResult tryAcquire(String remoteIp) {
    return tryAcquire(Stage.GAME, remoteIp);
  }

  public synchronized AcquireResult tryAcquire(Stage stage, String remoteIp) {
    Stage effectiveStage = stage == null ? Stage.WORLD_STATUS : stage;
    boolean entryStage = isEntryStage(effectiveStage);
    String ip = normalizeIp(remoteIp);
    int maxGlobal = currentMaxGlobal();
    int maxPerIp = currentMaxPerIp();
    int currentGlobal = activeGlobal.get();
    int ipCount = activeByIp.getOrDefault(ip, 0);

    if (currentGlobal >= maxGlobal) {
      return rejected("global_limit", ip, currentGlobal, ipCount, maxGlobal, maxPerIp);
    }
    if (enforceEntryStageCap && entryStage && activeEntry.get() >= entryStageCap(maxGlobal)) {
      return rejected("stage_limit", ip, currentGlobal, ipCount, maxGlobal, maxPerIp);
    }
    if (ipCount >= maxPerIp) {
      return rejected("per_ip_limit", ip, currentGlobal, ipCount, maxGlobal, maxPerIp);
    }

    int nextGlobal = activeGlobal.incrementAndGet();
    if (entryStage) {
      activeEntry.incrementAndGet();
    }
    int nextIpCount = ipCount + 1;
    activeByIp.put(ip, nextIpCount);
    Permit permit = new Permit(this, ip, entryStage);
    return new AcquireResult(true, "ok", ip, nextGlobal, nextIpCount, maxGlobal, maxPerIp, permit);
  }

  private synchronized void release(String ip, boolean entryStage) {
    decrementIfPositive(activeGlobal);
    if (entryStage) {
      decrementIfPositive(activeEntry);
    }
    Integer current = activeByIp.get(ip);
    if (current == null || current <= 1) {
      activeByIp.remove(ip);
      return;
    }
    activeByIp.put(ip, current - 1);
  }

  public synchronized int activeGlobal() {
    return activeGlobal.get();
  }

  public synchronized int activeTotal() {
    return activeGlobal.get();
  }

  public synchronized int activeEntryStage() {
    return activeEntry.get();
  }

  public synchronized int activeForIp(String ip) {
    return activeByIp.getOrDefault(normalizeIp(ip), 0);
  }

  public int maxGlobal() {
    return currentMaxGlobal();
  }

  public int maxPerIp() {
    return currentMaxPerIp();
  }

  public int maxEntryStage() {
    int maxGlobal = currentMaxGlobal();
    return enforceEntryStageCap ? entryStageCap(maxGlobal) : maxGlobal;
  }

  private int currentMaxGlobal() {
    if (!dynamicLimits) {
      return fixedMaxGlobal;
    }
    return readPositiveInt(maxGlobalProp, defaultMaxGlobal);
  }

  private int currentMaxPerIp() {
    if (!dynamicLimits) {
      return fixedMaxPerIp;
    }
    return readPositiveInt(maxPerIpProp, defaultMaxPerIp);
  }

  private static int readPositiveInt(String property, int fallback) {
    String raw = System.getProperty(property);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      if (parsed > 0) {
        return parsed;
      }
    } catch (NumberFormatException ignored) {
      return fallback;
    }
    return fallback;
  }

  private static int entryStageCap(int maxGlobal) {
    int cap = (int) ((long) maxGlobal * ENTRY_STAGE_SHARE_PERCENT / 100L);
    return Math.max(1, Math.min(maxGlobal, cap));
  }

  private static boolean isEntryStage(Stage stage) {
    return stage == Stage.WORLD_STATUS || stage == Stage.GATEWAY;
  }

  private static int sanitizeLimit(int value, int fallback) {
    return value > 0 ? value : fallback;
  }

  private static int readPositiveProperty(String property, int fallback) {
    String raw = System.getProperty(property);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      return sanitizeLimit(Integer.parseInt(raw.trim()), fallback);
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static void decrementIfPositive(AtomicInteger counter) {
    while (true) {
      int current = counter.get();
      if (current <= 0) {
        return;
      }
      if (counter.compareAndSet(current, current - 1)) {
        return;
      }
    }
  }

  private static AcquireResult rejected(
      String reason, String ip, int currentGlobal, int ipCount, int maxGlobal, int maxPerIp) {
    return new AcquireResult(false, reason, ip, currentGlobal, ipCount, maxGlobal, maxPerIp, null);
  }

  public static String extractRemoteIp(SocketAddress remoteAddress) {
    if (!(remoteAddress instanceof InetSocketAddress inet)) {
      return "unknown";
    }
    InetAddress address = inet.getAddress();
    if (address != null) {
      byte[] raw = address.getAddress();
      if (isIpv4MappedIpv6(raw)) {
        return formatIpv4(raw, 12);
      }
      return normalizeIp(address.getHostAddress());
    }
    return normalizeIp(inet.getHostString());
  }

  public static String normalizeIp(String rawIp) {
    if (rawIp == null || rawIp.isBlank()) {
      return "unknown";
    }
    String trimmed = stripBracketsAndZone(rawIp.trim());
    if (trimmed.isEmpty()) {
      return "unknown";
    }
    String lower = trimmed.toLowerCase(Locale.ROOT);
    if (lower.indexOf(':') < 0) {
      return lower;
    }
    byte[] ipv6 = parseIpv6Literal(lower);
    if (ipv6 == null) {
      return lower;
    }
    if (isIpv4MappedIpv6(ipv6)) {
      return formatIpv4(ipv6, 12);
    }
    return canonicalIpv6String(ipv6, lower);
  }

  private static String stripBracketsAndZone(String input) {
    String result = input;
    if (result.length() >= 2 && result.charAt(0) == '[' && result.charAt(result.length() - 1) == ']') {
      result = result.substring(1, result.length() - 1);
    }
    int zoneIndex = result.indexOf('%');
    if (zoneIndex >= 0) {
      result = result.substring(0, zoneIndex);
    }
    return result.trim();
  }

  private static boolean isIpv4MappedIpv6(byte[] raw) {
    if (raw == null || raw.length != 16) {
      return false;
    }
    for (int i = 0; i < 10; i++) {
      if (raw[i] != 0) {
        return false;
      }
    }
    return raw[10] == (byte) 0xFF && raw[11] == (byte) 0xFF;
  }

  private static String formatIpv4(byte[] raw, int offset) {
    return (raw[offset] & 0xFF)
        + "."
        + (raw[offset + 1] & 0xFF)
        + "."
        + (raw[offset + 2] & 0xFF)
        + "."
        + (raw[offset + 3] & 0xFF);
  }

  private static String canonicalIpv6String(byte[] ipv6, String fallback) {
    try {
      String host = InetAddress.getByAddress(ipv6).getHostAddress();
      int zoneIndex = host.indexOf('%');
      return zoneIndex >= 0 ? host.substring(0, zoneIndex) : host;
    } catch (UnknownHostException ignored) {
      return fallback;
    }
  }

  private static byte[] parseIpv6Literal(String input) {
    int doubleColon = input.indexOf("::");
    if (doubleColon >= 0 && input.indexOf("::", doubleColon + 2) >= 0) {
      return null;
    }
    String leftPart = doubleColon >= 0 ? input.substring(0, doubleColon) : input;
    String rightPart = doubleColon >= 0 ? input.substring(doubleColon + 2) : "";
    int[] leftGroups = parseIpv6Groups(leftPart);
    int[] rightGroups = parseIpv6Groups(rightPart);
    if (leftGroups == null || rightGroups == null) {
      return null;
    }
    int totalGroups = leftGroups.length + rightGroups.length;
    if ((doubleColon < 0 && totalGroups != 8) || (doubleColon >= 0 && totalGroups >= 8)) {
      return null;
    }
    byte[] out = new byte[16];
    writeGroups(out, 0, leftGroups);
    writeGroups(out, (8 - rightGroups.length) * 2, rightGroups);
    return out;
  }

  private static int[] parseIpv6Groups(String segment) {
    if (segment.isEmpty()) {
      return new int[0];
    }
    String[] tokens = segment.split(":", -1);
    int lastIdx = tokens.length - 1;
    boolean hasIpv4Tail = tokens[lastIdx].indexOf('.') >= 0;
    int groupCount = hasIpv4Tail ? tokens.length + 1 : tokens.length;
    int[] groups = new int[groupCount];
    int hexLimit = hasIpv4Tail ? lastIdx : tokens.length;
    for (int i = 0; i < hexLimit; i++) {
      int parsed = parseHexGroup(tokens[i]);
      if (parsed < 0) {
        return null;
      }
      groups[i] = parsed;
    }
    if (!hasIpv4Tail) {
      return groups;
    }
    return appendIpv4Tail(groups, lastIdx, tokens[lastIdx]) ? groups : null;
  }

  private static int parseHexGroup(String token) {
    if (token.isEmpty() || token.length() > 4) {
      return -1;
    }
    try {
      int val = Integer.parseInt(token, 16);
      return (val >= 0 && val <= 0xFFFF) ? val : -1;
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }

  private static boolean appendIpv4Tail(int[] groups, int offset, String ipv4Token) {
    String[] octets = ipv4Token.split("\\.", -1);
    if (octets.length != 4) {
      return false;
    }
    int[] nums = new int[4];
    for (int i = 0; i < 4; i++) {
      if (octets[i].isEmpty() || octets[i].length() > 3) {
        return false;
      }
      try {
        int val = Integer.parseInt(octets[i]);
        if (val < 0 || val > 255) {
          return false;
        }
        nums[i] = val;
      } catch (NumberFormatException ignored) {
        return false;
      }
    }
    groups[offset] = (nums[0] << 8) | nums[1];
    groups[offset + 1] = (nums[2] << 8) | nums[3];
    return true;
  }

  private static void writeGroups(byte[] out, int byteOffset, int[] groups) {
    for (int i = 0; i < groups.length; i++) {
      out[byteOffset + i * 2] = (byte) ((groups[i] >>> 8) & 0xFF);
      out[byteOffset + i * 2 + 1] = (byte) (groups[i] & 0xFF);
    }
  }

  public static final class Permit {
    private final ConnectionQuota owner;
    private final String ip;
    private final boolean entryStage;
    private final AtomicBoolean released = new AtomicBoolean();

    private Permit(ConnectionQuota owner, String ip, boolean entryStage) {
      this.owner = owner;
      this.ip = ip;
      this.entryStage = entryStage;
    }

    public void release() {
      if (released.compareAndSet(false, true)) {
        owner.release(ip, entryStage);
      }
    }
  }

  public record AcquireResult(
      boolean allowed,
      String reason,
      String remoteIp,
      int activeGlobal,
      int activeForIp,
      int maxGlobal,
      int maxPerIp,
      Permit permit) {}
}
