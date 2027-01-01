// 【模块职责】维护副本运行不可变组队绑定注册表与结本墓碑集合，阻断退队/踢人/结本后回退 solo: 运行键。
// 【上游入口与下游输出】由 L016SecretRoomCoordinator 持有，L016SharedRunKeyResolver 在解析运行键时读写。
// 【线程模型与不变量】全部映射采用 ConcurrentHashMap 与单调时钟 TTL 惰性清理，无阻塞锁、不持有 Session 引用。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更绑定或墓碑语义后须复跑 L016PartyConcurrentLootTest 全部红队用例。

package org.jfzr.expansion.l016;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;

/**
 * Immutable party-run membership registry and completed-run tombstone store.
 *
 * <p>Once a character or {@code dungeonRunId} participates in a party dungeon run, it is bound to
 * that party run and prohibited from silently falling back to {@code solo:<dungeonRunId>} after
 * leaving the party, being kicked, or after the run completes/aborts.
 */
public final class L016RunMembershipRegistry {
  public static final long DEFAULT_TTL_NS = L016SecretRoomCoordinator.DEFAULT_ROOM_TTL_NS;
  private static final long SWEEP_INTERVAL_NS = 60_000_000_000L;

  public record BoundPartyRun(
      String sharedRunKey, int partySerial, String runId, long boundAtNs) {}

  private final LongSupplier clockNs;
  private final long ttlNs;
  private final AtomicLong lastSweepNs = new AtomicLong(0L);
  private final ConcurrentHashMap<String, BoundPartyRun> dungeonRunBindings =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, BoundPartyRun> characterBindings =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> completedPartyRunKeys = new ConcurrentHashMap<>();

  public L016RunMembershipRegistry() {
    this(System::nanoTime, DEFAULT_TTL_NS);
  }

  public L016RunMembershipRegistry(LongSupplier clockNs, long ttlNs) {
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
    this.ttlNs = ttlNs > 0L ? ttlNs : DEFAULT_TTL_NS;
  }

  public void bindPartyRun(
      int characterId, String dungeonRunId, int partySerial, String runId) {
    if (partySerial <= 0 || runId == null || runId.isBlank()) {
      return;
    }
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    String sharedRunKey = L016SharedRunKeyResolver.partyRunKey(partySerial, runId);
    BoundPartyRun bound = new BoundPartyRun(sharedRunKey, partySerial, runId, nowNs);
    if (dungeonRunId != null && !dungeonRunId.isBlank()) {
      dungeonRunBindings.put(dungeonRunId, bound);
    }
    if (characterId > 0) {
      characterBindings.put(characterId, bound);
    }
  }

  public void bindPartyMembers(PartyDungeonSync.RunSnapshot run) {
    if (run == null || run.partySerial() <= 0 || run.runId() == null || run.runId().isBlank()) {
      return;
    }
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    String sharedRunKey = L016SharedRunKeyResolver.partyRunKey(run.partySerial(), run.runId());
    BoundPartyRun bound = new BoundPartyRun(sharedRunKey, run.partySerial(), run.runId(), nowNs);
    if (run.memberVitals() != null) {
      for (Integer charId : run.memberVitals().keySet()) {
        if (charId != null && charId > 0) {
          characterBindings.put(charId, bound);
        }
      }
    }
  }

  public void bindPartyMembers(PartyModels.PartySnapshot party, int partySerial, String runId) {
    if (party == null || partySerial <= 0 || runId == null || runId.isBlank()) {
      return;
    }
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    String sharedRunKey = L016SharedRunKeyResolver.partyRunKey(partySerial, runId);
    BoundPartyRun bound = new BoundPartyRun(sharedRunKey, partySerial, runId, nowNs);
    if (party.members() != null) {
      for (PartyModels.MemberSnapshot member : party.members()) {
        if (member != null && member.characterId() > 0) {
          characterBindings.put(member.characterId(), bound);
        }
      }
    }
  }

  public void markRunCompleted(int partySerial, String runId) {
    if (partySerial <= 0 || runId == null || runId.isBlank()) {
      return;
    }
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    completedPartyRunKeys.put(L016SharedRunKeyResolver.partyRunKey(partySerial, runId), nowNs);
  }

  public void markDungeonRunCompleted(
      int characterId, String dungeonRunId, int partySerial, String runId) {
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    String effectiveRunId =
        (runId != null && !runId.isBlank()) ? runId : ("completed:" + Math.max(0, partySerial));
    String sharedRunKey = L016SharedRunKeyResolver.partyRunKey(partySerial, effectiveRunId);
    BoundPartyRun bound = new BoundPartyRun(sharedRunKey, partySerial, effectiveRunId, nowNs);
    if (dungeonRunId != null && !dungeonRunId.isBlank()) {
      dungeonRunBindings.put(dungeonRunId, bound);
    }
    if (characterId > 0) {
      characterBindings.put(characterId, bound);
    }
    if (partySerial > 0 && runId != null && !runId.isBlank()) {
      completedPartyRunKeys.put(L016SharedRunKeyResolver.partyRunKey(partySerial, runId), nowNs);
    }
  }

  public boolean isCompletedPartyRun(String sharedRunKey) {
    if (sharedRunKey == null || sharedRunKey.isBlank()) {
      return false;
    }
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    Long completedAtNs = completedPartyRunKeys.get(sharedRunKey);
    if (completedAtNs == null) {
      return false;
    }
    if (nowNs - completedAtNs >= ttlNs) {
      completedPartyRunKeys.remove(sharedRunKey, completedAtNs);
      return false;
    }
    return true;
  }

  public boolean isBoundToPartyRun(int characterId, String dungeonRunId) {
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    if (dungeonRunId != null && !dungeonRunId.isBlank()) {
      BoundPartyRun byRun = dungeonRunBindings.get(dungeonRunId);
      if (byRun != null) {
        if (nowNs - byRun.boundAtNs() < ttlNs) {
          return true;
        }
        dungeonRunBindings.remove(dungeonRunId, byRun);
      }
    }
    if (characterId > 0) {
      BoundPartyRun byChar = characterBindings.get(characterId);
      if (byChar != null) {
        if (nowNs - byChar.boundAtNs() < ttlNs) {
          return true;
        }
        characterBindings.remove(characterId, byChar);
      }
    }
    return false;
  }

  public BoundPartyRun lookupByDungeonRunId(String dungeonRunId) {
    if (dungeonRunId == null || dungeonRunId.isBlank()) {
      return null;
    }
    long nowNs = clockNs.getAsLong();
    BoundPartyRun bound = dungeonRunBindings.get(dungeonRunId);
    if (bound != null && nowNs - bound.boundAtNs() >= ttlNs) {
      dungeonRunBindings.remove(dungeonRunId, bound);
      return null;
    }
    return bound;
  }

  public void maybeSweepExpired(long nowNs) {
    long previous = lastSweepNs.get();
    if (nowNs - previous < SWEEP_INTERVAL_NS) {
      return;
    }
    if (!lastSweepNs.compareAndSet(previous, nowNs)) {
      return;
    }
    dungeonRunBindings.entrySet().removeIf(e -> nowNs - e.getValue().boundAtNs() >= ttlNs);
    characterBindings.entrySet().removeIf(e -> nowNs - e.getValue().boundAtNs() >= ttlNs);
    completedPartyRunKeys.entrySet().removeIf(e -> nowNs - e.getValue() >= ttlNs);
  }
}
