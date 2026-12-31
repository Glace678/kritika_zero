// 【模块职责】提供 L096 战斗热路径无锁/分区防线：攻击窗口 O(1) 缓存、弱键并发反馈索引与韧性技能类别快照缓存。
// 【上游入口与下游输出】供 CombatActionRouter、MonsterAiScheduler、StageCombatCoordinator 与 ToughnessEngine 1 行接线调用。
// 【线程模型与不变量】所有热路径读均基于 ConcurrentHashMap 无全局锁；保持 AttackWindowSnapshot 取新规则、entryGeneration 重置与 HitType 回退一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L096_CombatLockFreeGuardTest 与 BotSwarm200DungeonCombatLoadTest 验证一致性与 60Hz 红线。
package org.jfzr.redteam.guards;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.ObjLongConsumer;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.combat.ai.MonsterAiScheduler.AttackWindowSnapshot;
import org.jfzr.protocol.StageCombatState;

/**
 * Lock-free and partitioned combat hot-path guard capsule (L096):
 * O(1) attack window cache, GC-safe weak-key feedback index, and skill-type snapshot cache.
 */
public final class L096_CombatLockFreeGuard {
  private static final String SKILL_TYPE_PROP_PREFIX = "jfzr.toughness.skillType.";
  private static final String VERIFIED_TAGS_RESOURCE = "/p6-verified-skill-tags.tsv";
  private static final Set<String> ALLOWED_VERIFIED_TAGS = Set.of("EX", "GRAB", "CRASH");
  private static final int MAX_EXPUNGE_PER_CALL = 32;

  private static final ConcurrentHashMap<Integer, AttackWindowSnapshot> ATTACK_WINDOWS =
      new ConcurrentHashMap<>(256);
  private static final FeedbackIndex<Object> DEFAULT_FEEDBACK_INDEX = new FeedbackIndex<>();
  private static final Map<String, String> VERIFIED_SKILL_TAGS = loadVerifiedSkillTags();
  private static final ConcurrentHashMap<String, ToughnessEngine.HitType> SKILL_TYPE_CACHE =
      new ConcurrentHashMap<>(128);

  private L096_CombatLockFreeGuard() {}

  /** Records a monster attack hit-window for targetSerial using per-bin atomic update. */
  public static AttackWindowSnapshot recordWindow(int targetSerial, long nowMs) {
    if (targetSerial <= 0) {
      return AttackWindowSnapshot.EMPTY;
    }
    return ATTACK_WINDOWS.compute(
        targetSerial, (serial, prev) -> advanceWindow(serial, prev, nowMs));
  }

  /** Returns the latest immutable AttackWindowSnapshot for targetSerial in O(1) wait-free time. */
  public static AttackWindowSnapshot latestSnapshot(int targetSerial) {
    if (targetSerial <= 0) {
      return AttackWindowSnapshot.EMPTY;
    }
    return ATTACK_WINDOWS.getOrDefault(targetSerial, AttackWindowSnapshot.EMPTY);
  }

  /** Merges an external snapshot using MonsterAiScheduler's exact isNewerWindow ordering. */
  public static AttackWindowSnapshot publishSnapshot(AttackWindowSnapshot candidate) {
    if (candidate == null || candidate.targetSerial() <= 0) {
      return AttackWindowSnapshot.EMPTY;
    }
    return ATTACK_WINDOWS.merge(
        candidate.targetSerial(), candidate, L096_CombatLockFreeGuard::selectNewerWindow);
  }

  /** Removes all cached attack windows belonging to a room's target serials on room teardown. */
  public static int clearRoom(Collection<Integer> targetSerials) {
    if (targetSerials == null || targetSerials.isEmpty()) {
      return 0;
    }
    int removed = 0;
    for (Integer serial : targetSerials) {
      if (serial != null && serial > 0 && ATTACK_WINDOWS.remove(serial) != null) {
        removed++;
      }
    }
    return removed;
  }

  public static void clearAllWindows() {
    ATTACK_WINDOWS.clear();
  }

  public static int trackedWindowCount() {
    return ATTACK_WINDOWS.size();
  }

  static boolean isNewerWindow(AttackWindowSnapshot candidate, AttackWindowSnapshot current) {
    if (candidate.hitWindowCount() != current.hitWindowCount()) {
      return candidate.hitWindowCount() > current.hitWindowCount();
    }
    return candidate.lastWindowMs() > current.lastWindowMs();
  }

  private static AttackWindowSnapshot advanceWindow(
      int serial, AttackWindowSnapshot prev, long nowMs) {
    if (prev == null) {
      return new AttackWindowSnapshot(serial, 1L, nowMs, nowMs);
    }
    long firstMs = Math.min(prev.firstWindowMs(), nowMs);
    long lastMs = Math.max(prev.lastWindowMs(), nowMs);
    return new AttackWindowSnapshot(serial, prev.hitWindowCount() + 1L, firstMs, lastMs);
  }

  private static AttackWindowSnapshot selectNewerWindow(
      AttackWindowSnapshot current, AttackWindowSnapshot candidate) {
    return isNewerWindow(candidate, current) ? candidate : current;
  }

  /** Creates a dedicated GC-safe concurrent feedback state index. */
  public static <V> FeedbackIndex<V> newFeedbackIndex() {
    return new FeedbackIndex<>();
  }

  @SuppressWarnings("unchecked")
  public static <V> V feedbackState(
      StageCombatState room, Function<StageCombatState, V> factory) {
    if (room == null) {
      return null;
    }
    return (V) DEFAULT_FEEDBACK_INDEX.getOrCreate(room, factory::apply);
  }

  @SuppressWarnings("unchecked")
  public static <V> V feedbackState(
      StageCombatState room,
      Function<StageCombatState, V> factory,
      ObjLongConsumer<V> onGenerationReset) {
    if (room == null) {
      return null;
    }
    ObjLongConsumer<Object> adapter =
        onGenerationReset == null ? null : (state, gen) -> onGenerationReset.accept((V) state, gen);
    return (V) DEFAULT_FEEDBACK_INDEX.getOrReset(room, factory::apply, adapter);
  }

  public static boolean evictFeedbackState(StageCombatState room) {
    return DEFAULT_FEEDBACK_INDEX.evict(room);
  }

  public static void clearFeedbackStates() {
    DEFAULT_FEEDBACK_INDEX.clear();
  }

  public static int trackedFeedbackStateCount() {
    DEFAULT_FEEDBACK_INDEX.expungeStaleEntries();
    return DEFAULT_FEEDBACK_INDEX.size();
  }

  private sealed interface IdentityKey permits LookupKey, WeakIdentityKey {
    int identityHash();

    Object referent();
  }

  private static final class LookupKey implements IdentityKey {
    private final Object ref;
    private final int hash;

    LookupKey(Object ref) {
      this.ref = ref;
      this.hash = System.identityHashCode(ref);
    }

    @Override
    public int identityHash() {
      return hash;
    }

    @Override
    public Object referent() {
      return ref;
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof IdentityKey key)) {
        return false;
      }
      return hash == key.identityHash() && ref == key.referent();
    }
  }

  private static final class WeakIdentityKey extends WeakReference<StageCombatState>
      implements IdentityKey {
    private final int hash;

    WeakIdentityKey(StageCombatState referent, ReferenceQueue<StageCombatState> queue) {
      super(referent, queue);
      this.hash = System.identityHashCode(referent);
    }

    @Override
    public int identityHash() {
      return hash;
    }

    @Override
    public Object referent() {
      return get();
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof IdentityKey key)) {
        return false;
      }
      if (hash != key.identityHash()) {
        return false;
      }
      StageCombatState current = get();
      return current != null && current == key.referent();
    }
  }

  private static final class GenerationSlot<V> {
    final V state;
    volatile long entryGeneration;

    GenerationSlot(V state, long entryGeneration) {
      this.state = state;
      this.entryGeneration = entryGeneration;
    }

    void syncGeneration(long generation, ObjLongConsumer<V> onReset) {
      if (entryGeneration == generation) {
        return;
      }
      synchronized (this) {
        if (entryGeneration != generation) {
          entryGeneration = generation;
          if (onReset != null) {
            onReset.accept(state, generation);
          }
        }
      }
    }
  }

  /**
   * GC-safe weak-key concurrent index for per-room feedback states, eliminating global {@code
   * WeakHashMap} monitor contention while preserving {@code entryGeneration} reset semantics.
   */
  public static final class FeedbackIndex<V> {
    private final ConcurrentHashMap<IdentityKey, GenerationSlot<V>> slots =
        new ConcurrentHashMap<>(256);
    private final ReferenceQueue<StageCombatState> staleQueue = new ReferenceQueue<>();

    public V getOrCreate(StageCombatState room, Function<StageCombatState, V> factory) {
      return getOrReset(room, factory, null);
    }

    public V getOrReset(
        StageCombatState room,
        Function<StageCombatState, V> factory,
        ObjLongConsumer<V> onGenerationReset) {
      if (room == null) {
        return null;
      }
      Objects.requireNonNull(factory, "factory");
      LookupKey lookup = new LookupKey(room);
      GenerationSlot<V> slot = slots.get(lookup);
      if (slot == null) {
        expungeStaleEntries();
        WeakIdentityKey weakKey = new WeakIdentityKey(room, staleQueue);
        slot =
            slots.computeIfAbsent(
                weakKey,
                ignored -> new GenerationSlot<>(factory.apply(room), room.sectorEntryGeneration()));
      }
      slot.syncGeneration(room.sectorEntryGeneration(), onGenerationReset);
      return slot.state;
    }

    public boolean evict(StageCombatState room) {
      if (room == null) {
        return false;
      }
      expungeStaleEntries();
      return slots.remove(new LookupKey(room)) != null;
    }

    public void clear() {
      slots.clear();
      while (staleQueue.poll() != null) {
        // Drain cleared weak references after explicit reset.
      }
    }

    public int size() {
      return slots.size();
    }

    public int expungeStaleEntries() {
      int removed = 0;
      for (int i = 0; i < MAX_EXPUNGE_PER_CALL; i++) {
        Object ref = staleQueue.poll();
        if (ref == null) {
          break;
        }
        if (slots.remove(ref) != null) {
          removed++;
        }
      }
      return removed;
    }
  }

  // =========================================================================
  // 3. Read-Only Toughness SkillType Snapshot Cache
  // =========================================================================

  /**
   * Resolves {@link ToughnessEngine.HitType} from an O(1) lock-free cache backed by {@code
   * jfzr.toughness.skillType.<skill>} and {@code /p6-verified-skill-tags.tsv}.
   */
  public static ToughnessEngine.HitType resolveSkillType(String skill) {
    return resolveSkillType(skill, L096_CombatLockFreeGuard::defaultVerifiedTag);
  }

  /**
   * Resolves {@link ToughnessEngine.HitType} with a caller-provided fallback tag supplier (for
   * 1-line wiring inside {@code ToughnessEngine.trustedType} using {@code P6SkillTags::forSkill}).
   */
  public static ToughnessEngine.HitType resolveSkillType(
      String skill, Function<String, String> fallbackTagProvider) {
    if (skill == null || skill.isEmpty()) {
      return ToughnessEngine.HitType.SKILL;
    }
    ToughnessEngine.HitType cached = SKILL_TYPE_CACHE.get(skill);
    if (cached != null) {
      return cached;
    }
    Function<String, String> provider =
        fallbackTagProvider != null
            ? fallbackTagProvider
            : L096_CombatLockFreeGuard::defaultVerifiedTag;
    return SKILL_TYPE_CACHE.computeIfAbsent(skill, key -> loadSkillType(key, provider));
  }

  /** Explicitly invalidates the cached skill-type snapshot (e.g. after test property changes). */
  public static void invalidate() {
    SKILL_TYPE_CACHE.clear();
  }

  /** Alias for {@link #invalidate()} for explicit readability at call sites. */
  public static void invalidateSkillTypeCache() {
    SKILL_TYPE_CACHE.clear();
  }

  /** Current number of cached skill-type entries. */
  public static int cachedSkillTypeCount() {
    return SKILL_TYPE_CACHE.size();
  }

  private static ToughnessEngine.HitType loadSkillType(
      String skill, Function<String, String> fallbackTagProvider) {
    String fallback = fallbackTagProvider.apply(skill);
    String value = System.getProperty(SKILL_TYPE_PROP_PREFIX + skill, fallback);
    if (value == null) {
      return ToughnessEngine.HitType.SKILL;
    }
    try {
      return ToughnessEngine.HitType.valueOf(value);
    } catch (IllegalArgumentException invalid) {
      return ToughnessEngine.HitType.SKILL;
    }
  }

  private static String defaultVerifiedTag(String skill) {
    return skill == null ? "SKILL" : VERIFIED_SKILL_TAGS.getOrDefault(skill, "SKILL");
  }

  private static Map<String, String> loadVerifiedSkillTags() {
    var src = L096_CombatLockFreeGuard.class.getResourceAsStream(VERIFIED_TAGS_RESOURCE);
    if (src == null) {
      return Map.of();
    }
    var map = new HashMap<String, String>();
    try (var reader = new BufferedReader(new InputStreamReader(src, StandardCharsets.UTF_8))) {
      for (String line; (line = reader.readLine()) != null; ) {
        parseVerifiedTagLine(line, map);
      }
    } catch (IOException ioException) {
      throw new IllegalStateException("Cannot load P6 skill tags", ioException);
    }
    return Map.copyOf(map);
  }

  private static void parseVerifiedTagLine(String line, Map<String, String> target)
      throws IOException {
    if (line.isBlank() || line.startsWith("#")) {
      return;
    }
    String[] split = line.split("\\t", -1);
    if (split.length != 2
        || split[0].isBlank()
        || !ALLOWED_VERIFIED_TAGS.contains(split[1])
        || target.putIfAbsent(split[0], split[1]) != null) {
      throw new IOException("Invalid P6 skill tags");
    }
  }
}
