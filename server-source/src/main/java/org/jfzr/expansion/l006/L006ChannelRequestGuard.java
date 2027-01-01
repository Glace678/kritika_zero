/* 【模块职责】对 0xF9C3 自动对战频道列表请求执行字节上限、白名单、战力区间、分页边界与 500ms 频控守卫。
 * 【上游入口与下游输出】L006AutoBattleChannelService 在读库前调用；拒绝时返回显式原因且不抛未捕获异常。
 * 【线程模型与不变量】并发安全（ConcurrentHashMap 原子窗口更新）；畸形或越界载荷恒安全拒绝，频控表有容量上限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整载荷上限、白名单或频控窗口后，运行 L006AutoBattleChannelTest 验测。
 */

package org.jfzr.expansion.l006;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.jfzr.protocol.PacketReader;

/** Strict parser, parameter validator, and 500ms per-character rate limiter for C2S 0xF9C3. */
public final class L006ChannelRequestGuard {
  public static final int C2S_GET_AUTO_BATTLE_CHANNEL_LIST = 0xF9C3;
  public static final int MAX_PAYLOAD_BYTES = 256;
  public static final int STRUCTURED_PAYLOAD_BYTES = 20;
  public static final int MIN_COMBAT_POWER = 0;
  public static final int MAX_COMBAT_POWER = 10_000_000;
  public static final int MAX_PAGE = 100;
  public static final int MAX_PAGE_SIZE = 50;
  public static final long RATE_LIMIT_WINDOW_MS = 500L;
  public static final int MAX_TRACKED_CHARACTERS = 16_384;
  private static final int SHARD_COUNT = 64;
  private static final int SHARD_CAPACITY = MAX_TRACKED_CHARACTERS / SHARD_COUNT;
  private static final int EXPIRED_EVICT_BATCH = 16;

  public record ChannelListRequest(
      int channelIdFilter, int minCombatPower, int maxCombatPower, int page, int pageSize) {
    public static ChannelListRequest defaultAll() {
      return new ChannelListRequest(0, MIN_COMBAT_POWER, MAX_COMBAT_POWER, 1, MAX_PAGE_SIZE);
    }
  }

  public record GuardResult(boolean allowed, String rejectReason, ChannelListRequest request) {
    public static GuardResult allow(ChannelListRequest request) {
      return new GuardResult(true, "", request);
    }

    public static GuardResult reject(String reason) {
      return new GuardResult(false, reason, null);
    }
  }

  private static final class RateLimitShard {
    private final int capacity;
    private final LinkedHashMap<Integer, Long> entries;

    private RateLimitShard(int capacity) {
      this.capacity = capacity;
      this.entries = new LinkedHashMap<>(Math.min(capacity, 64), 0.75f, false);
    }

    synchronized boolean tryAcquire(int characterId, long now) {
      Long previous = entries.get(characterId);
      if (previous != null) {
        if (now - previous < RATE_LIMIT_WINDOW_MS) {
          return false;
        }
        entries.remove(characterId);
        entries.put(characterId, now);
        return true;
      }
      evictIfFull(now);
      entries.put(characterId, now);
      return true;
    }

    synchronized int size() {
      return entries.size();
    }

    private void evictIfFull(long now) {
      if (entries.size() < capacity) {
        return;
      }
      evictExpiredHead(now);
      if (entries.size() >= capacity) {
        Iterator<Map.Entry<Integer, Long>> it = entries.entrySet().iterator();
        if (it.hasNext()) {
          it.next();
          it.remove();
        }
      }
    }

    private void evictExpiredHead(long now) {
      Iterator<Map.Entry<Integer, Long>> it = entries.entrySet().iterator();
      int removed = 0;
      while (it.hasNext() && removed < EXPIRED_EVICT_BATCH) {
        Map.Entry<Integer, Long> eldest = it.next();
        if (now - eldest.getValue() < RATE_LIMIT_WINDOW_MS) {
          break;
        }
        it.remove();
        removed++;
      }
    }
  }

  private final L006ChannelCatalog catalog;
  private final LongSupplier clockMs;
  private final boolean allowStructuredFilterPayload;
  private final RateLimitShard[] rateLimitShards;

  public L006ChannelRequestGuard(L006ChannelCatalog catalog) {
    this(catalog, System::currentTimeMillis, false);
  }

  public L006ChannelRequestGuard(L006ChannelCatalog catalog, LongSupplier clockMs) {
    this(catalog, clockMs, false);
  }

  public L006ChannelRequestGuard(
      L006ChannelCatalog catalog, LongSupplier clockMs, boolean allowStructuredFilterPayload) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    this.allowStructuredFilterPayload = allowStructuredFilterPayload;
    this.rateLimitShards = new RateLimitShard[SHARD_COUNT];
    for (int i = 0; i < SHARD_COUNT; i++) {
      this.rateLimitShards[i] = new RateLimitShard(SHARD_CAPACITY);
    }
  }

  public GuardResult validateAndAcquire(int characterId, byte[] payload) {
    if (characterId <= 0) {
      return GuardResult.reject("invalid_character_id");
    }
    if (payload != null && payload.length > MAX_PAYLOAD_BYTES) {
      return GuardResult.reject("payload_too_large");
    }
    if (!acquireRateLimitSlot(characterId)) {
      return GuardResult.reject("rate_limited");
    }
    return parsePayload(payload);
  }

  public GuardResult parsePayload(byte[] payload) {
    if (payload == null || payload.length == 0) {
      return GuardResult.allow(ChannelListRequest.defaultAll());
    }
    if (payload.length > MAX_PAYLOAD_BYTES) {
      return GuardResult.reject("payload_too_large");
    }
    if (!allowStructuredFilterPayload) {
      return GuardResult.reject("non_empty_payload_not_allowed");
    }
    if (payload.length != STRUCTURED_PAYLOAD_BYTES) {
      return GuardResult.reject("malformed_payload_length");
    }
    PacketReader reader = new PacketReader(payload);
    int channelIdFilter = (int) reader.u32();
    int minPower = (int) reader.u32();
    int maxPower = (int) reader.u32();
    int page = (int) reader.u32();
    int pageSize = (int) reader.u32();
    return validateFields(channelIdFilter, minPower, maxPower, page, pageSize);
  }

  public int trackedCharacterCount() {
    int total = 0;
    for (RateLimitShard shard : rateLimitShards) {
      total += shard.size();
    }
    return total;
  }

  private GuardResult validateFields(
      int channelIdFilter, int minPower, int maxPower, int page, int pageSize) {
    if (channelIdFilter < 0) {
      return GuardResult.reject("invalid_channel_id");
    }
    if (channelIdFilter > 0 && !catalog.hasChannel(channelIdFilter)) {
      return GuardResult.reject("channel_not_in_whitelist");
    }
    if (minPower < MIN_COMBAT_POWER || maxPower < MIN_COMBAT_POWER) {
      return GuardResult.reject("combat_power_out_of_bounds");
    }
    if (minPower > MAX_COMBAT_POWER || maxPower > MAX_COMBAT_POWER || minPower > maxPower) {
      return GuardResult.reject("combat_power_out_of_bounds");
    }
    if (page < 1 || page > MAX_PAGE || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
      return GuardResult.reject("pagination_out_of_bounds");
    }
    return GuardResult.allow(
        new ChannelListRequest(channelIdFilter, minPower, maxPower, page, pageSize));
  }

  private boolean acquireRateLimitSlot(int characterId) {
    long now = clockMs.getAsLong();
    int shardIndex = (characterId ^ (characterId >>> 16)) & (SHARD_COUNT - 1);
    return rateLimitShards[shardIndex].tryAcquire(characterId, now);
  }
}
