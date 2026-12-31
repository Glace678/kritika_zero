/* 【模块职责】对 0xF9C3 自动对战频道列表请求执行字节上限、白名单、战力区间、分页边界与 500ms 频控守卫。
 * 【上游入口与下游输出】L006AutoBattleChannelService 在读库前调用；拒绝时返回显式原因且不抛未捕获异常。
 * 【线程模型与不变量】并发安全（ConcurrentHashMap 原子窗口更新）；畸形或越界载荷恒安全拒绝，频控表有容量上限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整载荷上限、白名单或频控窗口后，运行 L006AutoBattleChannelTest 验测。
 */

package org.jfzr.expansion.l006;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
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
  private static final int MAX_TRACKED_CHARACTERS = 16_384;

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

  private final L006ChannelCatalog catalog;
  private final LongSupplier clockMs;
  private final ConcurrentHashMap<Integer, Long> lastRequestAtMs = new ConcurrentHashMap<>();

  public L006ChannelRequestGuard(L006ChannelCatalog catalog) {
    this(catalog, System::currentTimeMillis);
  }

  public L006ChannelRequestGuard(L006ChannelCatalog catalog, LongSupplier clockMs) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
  }

  public GuardResult validateAndAcquire(int characterId, byte[] payload) {
    if (characterId <= 0) {
      return GuardResult.reject("invalid_character_id");
    }
    if (payload != null && payload.length > MAX_PAYLOAD_BYTES) {
      return GuardResult.reject("payload_too_large");
    }
    GuardResult parsed = parsePayload(payload);
    if (!parsed.allowed()) {
      return parsed;
    }
    if (!acquireRateLimitSlot(characterId)) {
      return GuardResult.reject("rate_limited");
    }
    return parsed;
  }

  public GuardResult parsePayload(byte[] payload) {
    if (payload == null || payload.length == 0) {
      return GuardResult.allow(ChannelListRequest.defaultAll());
    }
    if (payload.length > MAX_PAYLOAD_BYTES) {
      return GuardResult.reject("payload_too_large");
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
    pruneIfOversized(now);
    AtomicBoolean acquired = new AtomicBoolean(false);
    lastRequestAtMs.compute(
        characterId,
        (key, previous) -> {
          if (previous != null && now - previous < RATE_LIMIT_WINDOW_MS) {
            return previous;
          }
          acquired.set(true);
          return now;
        });
    return acquired.get();
  }

  private void pruneIfOversized(long now) {
    if (lastRequestAtMs.size() < MAX_TRACKED_CHARACTERS) {
      return;
    }
    lastRequestAtMs.entrySet().removeIf(entry -> now - entry.getValue() >= RATE_LIMIT_WINDOW_MS);
  }
}
