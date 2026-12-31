// 【模块职责】提供主城 AOI 分层扇出预算截断、3872 位置条目预编码缓存及超 512 容量显式溢出保护。
// 【上游入口与下游输出】供 VillagePositionStream.dispatch 与 TieredInterestGrid.drain 接入；输出合规 3872 字节载荷与接纳决策。
// 【线程模型与不变量】预编码缓存与溢出表内部并发安全；仅缓存单实体明文位置切片，绝不跨会话共享 SboxCryptor 流加密态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改编码布局、预算或替换策略后运行 L095_AoiFanoutBudgetGuardTest 核对逐字节一致性。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class L095_AoiFanoutBudgetGuard {
  public static final int DEFAULT_NEAR_LIMIT = 32;
  public static final int DEFAULT_MID_LIMIT = 16;
  public static final int DEFAULT_FAR_LIMIT = 8;
  public static final int DEFAULT_MAX_ENTITIES = 56;
  public static final int DEFAULT_MAX_FRAME_BYTES = 1200;
  public static final int DEFAULT_CAPACITY = 512;

  public static final int FRAME_HEADER_BYTES = 8;
  public static final int ENTRY_WIRE_BYTES = 28;
  public static final int CACHED_SLICE_BYTES = 26;

  private static final int LIST_TYPE_TAG = 14652;
  private static final int POSITIONS_FIELD_TAG = wireHash("Positions");
  private static final int POSITION_DATA_TYPE_TAG =
      wireHash("FromServer::StageSystem::VillagePositionSync::PositionData");
  private static final int PRECOMPUTED_ITEM_TAGS = 512;
  private static final int[] ITEM_FIELD_TAGS = buildItemFieldTags(PRECOMPUTED_ITEM_TAGS);

  public enum Tier {
    NEAR(0),
    MID(1),
    FAR(2);

    final int rank;

    Tier(int rank) {
      this.rank = rank;
    }
  }

  public enum AdmissionStatus {
    ADMITTED,
    UPDATED,
    REPLACED_FARTHEST,
    REJECTED_OVERFLOW
  }

  public record BudgetConfig(
      int nearLimit,
      int midLimit,
      int farLimit,
      int maxEntitiesPerFrame,
      int maxFrameBytes,
      int capacity) {
    public BudgetConfig {
      if (nearLimit < 0 || midLimit < 0 || farLimit < 0) {
        throw new IllegalArgumentException("tier limits must be >= 0");
      }
      if (maxEntitiesPerFrame < 0) {
        throw new IllegalArgumentException("maxEntitiesPerFrame must be >= 0");
      }
      if (maxFrameBytes < FRAME_HEADER_BYTES) {
        throw new IllegalArgumentException("maxFrameBytes must be >= " + FRAME_HEADER_BYTES);
      }
      if (capacity < 1) {
        throw new IllegalArgumentException("capacity must be >= 1");
      }
    }

    public static BudgetConfig defaults() {
      return new BudgetConfig(
          DEFAULT_NEAR_LIMIT,
          DEFAULT_MID_LIMIT,
          DEFAULT_FAR_LIMIT,
          DEFAULT_MAX_ENTITIES,
          DEFAULT_MAX_FRAME_BYTES,
          DEFAULT_CAPACITY);
    }

    public int maxEntriesAllowedByBytes() {
      return (maxFrameBytes - FRAME_HEADER_BYTES) / ENTRY_WIRE_BYTES;
    }
  }

  public record NeighborSnapshot(
      int actorSerial,
      long motionRevision,
      Tier tier,
      double distanceSq,
      float posX,
      float posY,
      float posZ,
      float dirX,
      float dirZ) {
    public NeighborSnapshot {
      Objects.requireNonNull(tier, "tier");
      if (!Double.isFinite(distanceSq) || distanceSq < 0.0) {
        throw new IllegalArgumentException("distanceSq must be finite and >= 0");
      }
      requireFinite(posX, "posX");
      requireFinite(posY, "posY");
      requireFinite(posZ, "posZ");
      requireFinite(dirX, "dirX");
      requireFinite(dirZ, "dirZ");
    }
  }

  public record BudgetedFrame(
      List<NeighborSnapshot> selected,
      byte[] payload3872,
      int droppedByTier,
      int droppedByEntityCap,
      int droppedByByteCap) {}

  public record AdmissionResult(
      AdmissionStatus status,
      int admittedSerial,
      int evictedSerial,
      long overflowCount,
      int activeMembers) {}

  public record GuardStats(
      long cacheHits,
      long cacheMisses,
      long framesEncoded,
      long truncatedByTier,
      long truncatedByEntityCap,
      long truncatedByByteCap,
      long overflowEvents,
      long overflowReplacements,
      long overflowRejections) {}

  private record CachedSlice(long revision, byte[] slice26) {}

  private record MemberSlot(int actorSerial, double x, double z, double anchorDistSq) {}

  private static final Comparator<NeighborSnapshot> PRIORITY_ORDER =
      Comparator.comparingInt((NeighborSnapshot n) -> n.tier().rank)
          .thenComparingDouble(NeighborSnapshot::distanceSq)
          .thenComparingInt(NeighborSnapshot::actorSerial);

  private final BudgetConfig config;
  private final ConcurrentHashMap<Integer, CachedSlice> sliceCache = new ConcurrentHashMap<>();
  private final Map<Integer, MemberSlot> members = new HashMap<>();

  private final AtomicLong cacheHits = new AtomicLong();
  private final AtomicLong cacheMisses = new AtomicLong();
  private final AtomicLong framesEncoded = new AtomicLong();
  private final AtomicLong truncatedByTier = new AtomicLong();
  private final AtomicLong truncatedByEntityCap = new AtomicLong();
  private final AtomicLong truncatedByByteCap = new AtomicLong();
  private final AtomicLong overflowEvents = new AtomicLong();
  private final AtomicLong overflowReplacements = new AtomicLong();
  private final AtomicLong overflowRejections = new AtomicLong();

  public L095_AoiFanoutBudgetGuard() {
    this(BudgetConfig.defaults());
  }

  public L095_AoiFanoutBudgetGuard(BudgetConfig config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public BudgetConfig config() {
    return config;
  }

  public BudgetedFrame selectAndEncode3872(Collection<NeighborSnapshot> candidates) {
    if (candidates == null || candidates.isEmpty()) {
      byte[] empty = new byte[FRAME_HEADER_BYTES];
      writeListHeader(empty, 0);
      framesEncoded.incrementAndGet();
      return new BudgetedFrame(List.of(), empty, 0, 0, 0);
    }

    List<NeighborSnapshot> sorted = new ArrayList<>(candidates.size());
    for (NeighborSnapshot item : candidates) {
      if (item != null) {
        sorted.add(item);
      }
    }
    sorted.sort(PRIORITY_ORDER);

    int maxByBytes = config.maxEntriesAllowedByBytes();
    int effectiveMax = Math.min(config.maxEntitiesPerFrame(), maxByBytes);
    List<NeighborSnapshot> chosen = new ArrayList<>(Math.min(sorted.size(), effectiveMax));

    int nearUsed = 0;
    int midUsed = 0;
    int farUsed = 0;
    int dropTier = 0;
    int dropEntity = 0;
    int dropByte = 0;

    for (NeighborSnapshot candidate : sorted) {
      if (!withinTierLimit(candidate.tier(), nearUsed, midUsed, farUsed)) {
        dropTier++;
        continue;
      }
      if (chosen.size() >= config.maxEntitiesPerFrame()) {
        dropEntity++;
        continue;
      }
      if (chosen.size() >= maxByBytes) {
        dropByte++;
        continue;
      }
      chosen.add(candidate);
      if (candidate.tier() == Tier.NEAR) {
        nearUsed++;
      } else if (candidate.tier() == Tier.MID) {
        midUsed++;
      } else {
        farUsed++;
      }
    }

    byte[] payload = assemblePayload3872(chosen);
    recordFrameMetrics(dropTier, dropEntity, dropByte);
    return new BudgetedFrame(
        List.copyOf(chosen), payload, dropTier, dropEntity, dropByte);
  }

  public byte[] encodeOrReuseEntrySlice(NeighborSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    CachedSlice cached = sliceCache.get(snapshot.actorSerial());
    if (cached != null && cached.revision() == snapshot.motionRevision()) {
      cacheHits.incrementAndGet();
      return cached.slice26();
    }
    byte[] fresh = buildEntrySlice(snapshot);
    sliceCache.put(snapshot.actorSerial(), new CachedSlice(snapshot.motionRevision(), fresh));
    cacheMisses.incrementAndGet();
    return fresh;
  }

  public void evictActor(int actorSerial) {
    sliceCache.remove(actorSerial);
    synchronized (members) {
      members.remove(actorSerial);
    }
  }

  public int activeMemberCount() {
    synchronized (members) {
      return members.size();
    }
  }

  public AdmissionResult admitOrReplace(
      int actorSerial, double x, double z, double anchorX, double anchorZ) {
    requireFiniteDouble(x, "x");
    requireFiniteDouble(z, "z");
    requireFiniteDouble(anchorX, "anchorX");
    requireFiniteDouble(anchorZ, "anchorZ");
    double dx = x - anchorX;
    double dz = z - anchorZ;
    double distSq = dx * dx + dz * dz;

    synchronized (members) {
      if (members.containsKey(actorSerial)) {
        members.put(actorSerial, new MemberSlot(actorSerial, x, z, distSq));
        return new AdmissionResult(
            AdmissionStatus.UPDATED, actorSerial, -1, overflowEvents.get(), members.size());
      }
      if (members.size() < config.capacity()) {
        members.put(actorSerial, new MemberSlot(actorSerial, x, z, distSq));
        return new AdmissionResult(
            AdmissionStatus.ADMITTED, actorSerial, -1, overflowEvents.get(), members.size());
      }
      return handleCapacityOverflowLocked(actorSerial, x, z, distSq);
    }
  }

  public boolean containsMember(int actorSerial) {
    synchronized (members) {
      return members.containsKey(actorSerial);
    }
  }

  public GuardStats stats() {
    return new GuardStats(
        cacheHits.get(),
        cacheMisses.get(),
        framesEncoded.get(),
        truncatedByTier.get(),
        truncatedByEntityCap.get(),
        truncatedByByteCap.get(),
        overflowEvents.get(),
        overflowReplacements.get(),
        overflowRejections.get());
  }

  private AdmissionResult handleCapacityOverflowLocked(
      int actorSerial, double x, double z, double incomingDistSq) {
    long totalOverflows = overflowEvents.incrementAndGet();
    MemberSlot farthest = findFarthestMemberLocked();
    if (farthest != null && incomingDistSq < farthest.anchorDistSq()) {
      members.remove(farthest.actorSerial());
      sliceCache.remove(farthest.actorSerial());
      members.put(actorSerial, new MemberSlot(actorSerial, x, z, incomingDistSq));
      overflowReplacements.incrementAndGet();
      return new AdmissionResult(
          AdmissionStatus.REPLACED_FARTHEST,
          actorSerial,
          farthest.actorSerial(),
          totalOverflows,
          members.size());
    }
    overflowRejections.incrementAndGet();
    return new AdmissionResult(
        AdmissionStatus.REJECTED_OVERFLOW, actorSerial, -1, totalOverflows, members.size());
  }

  private MemberSlot findFarthestMemberLocked() {
    MemberSlot farthest = null;
    for (MemberSlot slot : members.values()) {
      if (farthest == null || isFarther(slot, farthest)) {
        farthest = slot;
      }
    }
    return farthest;
  }

  private static boolean isFarther(MemberSlot candidate, MemberSlot current) {
    if (candidate.anchorDistSq() != current.anchorDistSq()) {
      return candidate.anchorDistSq() > current.anchorDistSq();
    }
    return candidate.actorSerial() > current.actorSerial();
  }

  private boolean withinTierLimit(Tier tier, int nearUsed, int midUsed, int farUsed) {
    if (tier == Tier.NEAR) {
      return nearUsed < config.nearLimit();
    }
    if (tier == Tier.MID) {
      return midUsed < config.midLimit();
    }
    return farUsed < config.farLimit();
  }

  private byte[] assemblePayload3872(List<NeighborSnapshot> chosen) {
    int count = chosen.size();
    byte[] payload = new byte[FRAME_HEADER_BYTES + count * ENTRY_WIRE_BYTES];
    writeListHeader(payload, count);
    int offset = FRAME_HEADER_BYTES;
    for (int i = 0; i < count; i++) {
      int itemTag = itemFieldTag(i);
      writeU16Le(payload, offset, itemTag);
      byte[] slice = encodeOrReuseEntrySlice(chosen.get(i));
      System.arraycopy(slice, 0, payload, offset + 2, CACHED_SLICE_BYTES);
      offset += ENTRY_WIRE_BYTES;
    }
    return payload;
  }

  private void recordFrameMetrics(int dropTier, int dropEntity, int dropByte) {
    framesEncoded.incrementAndGet();
    if (dropTier > 0) {
      truncatedByTier.addAndGet(dropTier);
    }
    if (dropEntity > 0) {
      truncatedByEntityCap.addAndGet(dropEntity);
    }
    if (dropByte > 0) {
      truncatedByByteCap.addAndGet(dropByte);
    }
  }

  private static byte[] buildEntrySlice(NeighborSnapshot snapshot) {
    byte[] slice = new byte[CACHED_SLICE_BYTES];
    writeU16Le(slice, 0, POSITION_DATA_TYPE_TAG);
    writeU32Le(slice, 2, snapshot.actorSerial());
    writeU32Le(slice, 6, Float.floatToRawIntBits(snapshot.dirX()));
    writeU32Le(slice, 10, Float.floatToRawIntBits(snapshot.dirZ()));
    writeU32Le(slice, 14, Float.floatToRawIntBits(snapshot.posX()));
    writeU32Le(slice, 18, Float.floatToRawIntBits(snapshot.posY()));
    writeU32Le(slice, 22, Float.floatToRawIntBits(snapshot.posZ()));
    return slice;
  }

  private static void writeListHeader(byte[] out, int count) {
    writeU16Le(out, 0, POSITIONS_FIELD_TAG);
    writeU16Le(out, 2, LIST_TYPE_TAG);
    writeU32Le(out, 4, count);
  }

  private static void writeU16Le(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  private static void writeU32Le(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static int itemFieldTag(int index) {
    if (index >= 0 && index < ITEM_FIELD_TAGS.length) {
      return ITEM_FIELD_TAGS[index];
    }
    return wireHash("item_" + index);
  }

  private static int[] buildItemFieldTags(int size) {
    int[] tags = new int[size];
    for (int i = 0; i < size; i++) {
      tags[i] = wireHash("item_" + i);
    }
    return tags;
  }

  static int wireHash(String key) {
    long id = 0L;
    for (int i = 0; i < key.length(); i++) {
      id = ((long) (key.charAt(i) % 31) + id * 31L) % 64000000L;
    }
    return (int) id & 0xFFFF;
  }

  private static void requireFinite(float value, String name) {
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException(name + " must be finite");
    }
  }

  private static void requireFiniteDouble(double value, String name) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(name + " must be finite");
    }
  }
}
