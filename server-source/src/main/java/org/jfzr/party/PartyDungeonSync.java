// 【模块职责】管理组队副本共享波次、怪物血量、队员血蓝快照、按拾取规则分配掉落及成员位置/城镇同步。
// 【上游入口与下游输出】PartyRuntimeService 开本时创建实例；战斗/掉落侧调用更新并通过监听器与 0x05C5/0x56A4 广播。
// 【线程模型与不变量】所有实例变更受 synchronized 保护；怪物血量夹紧于 [0,maxHp]，掉落 ID 幂等防重复分配。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在此直接发放背包物品；实际入库由结算服务按 DropAssignment 执行。

package org.jfzr.party;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** Shared dungeon run state and loot-rule coordinator for multi-player parties. */
public final class PartyDungeonSync {
  public record MonsterHpSnapshot(int monsterSerial, long hp, long maxHp, boolean dead) {}

  public record MemberVitals(int characterId, long hp, long maxHp, int mp, int maxMp) {}

  public record DropAssignment(
      String dropId,
      String itemId,
      int quantity,
      int ownerCharId,
      LootRule rule,
      boolean freeForAll) {}

  public record RunSnapshot(
      String runId,
      int partySerial,
      String stageId,
      String sectorId,
      int difficulty,
      int parallelMazeStep,
      int waveIndex,
      boolean completed,
      LootRule lootRule,
      Map<Integer, MonsterHpSnapshot> monsters,
      Map<Integer, MemberVitals> memberVitals,
      List<DropAssignment> drops) {}

  public interface DungeonEventListener {
    default void onRunStarted(RunSnapshot run) {}

    default void onWaveChanged(RunSnapshot run, int waveIndex) {}

    default void onMonsterHpChanged(
        RunSnapshot run, MonsterHpSnapshot monster, int attackerCharId) {}

    default void onMemberVitalsChanged(RunSnapshot run, MemberVitals vitals) {}

    default void onDropAssigned(RunSnapshot run, DropAssignment drop) {}

    default void onRunCompleted(RunSnapshot run) {}
  }

  private static final class MutableRun {
    final String runId;
    final int partySerial;
    final String stageId;
    final String sectorId;
    final int difficulty;
    final int parallelMazeStep;
    LootRule lootRule;
    int leaderCharId;
    final List<Integer> memberOrder;
    int waveIndex = 1;
    int roundRobinCursor;
    boolean completed;
    final String launchVillage;
    final long createdAtNs;
    long lastActivityNs;
    boolean observedInDungeon;
    final Map<Integer, MonsterHpSnapshot> monsters = new LinkedHashMap<>();
    final Map<Integer, MemberVitals> vitals = new LinkedHashMap<>();
    final Map<String, DropAssignment> drops = new LinkedHashMap<>();

    MutableRun(
        PartySnapshot party, String stageId, String sectorId, int difficulty, int step, long nowNs) {
      this.runId = UUID.randomUUID().toString();
      this.partySerial = party.partySerial();
      this.stageId = stageId == null ? party.stageId() : stageId;
      this.sectorId = sectorId == null ? "S1" : sectorId;
      this.difficulty = difficulty;
      this.parallelMazeStep = step;
      this.lootRule = party.lootRule();
      this.leaderCharId = party.leaderCharId();
      this.createdAtNs = nowNs;
      this.lastActivityNs = nowNs;
      String origin = this.stageId == null ? "" : this.stageId;
      this.memberOrder = new ArrayList<>();
      for (MemberSnapshot m : party.members()) {
        this.memberOrder.add(m.characterId());
        this.vitals.put(
            m.characterId(),
            new MemberVitals(m.characterId(), m.hp(), m.maxHp(), m.mp(), m.maxMp()));
        if (m.characterId() == this.leaderCharId && m.villageId() != null && !m.villageId().isBlank()) {
          origin = m.villageId();
        }
      }
      this.launchVillage = origin;
    }

    RunSnapshot snapshot() {
      return new RunSnapshot(
          runId,
          partySerial,
          stageId,
          sectorId,
          difficulty,
          parallelMazeStep,
          waveIndex,
          completed,
          lootRule,
          Collections.unmodifiableMap(new LinkedHashMap<>(monsters)),
          Collections.unmodifiableMap(new LinkedHashMap<>(vitals)),
          List.copyOf(drops.values()));
    }
  }

  private final Map<Integer, MutableRun> runs = new LinkedHashMap<>();
  private final SecureRandom random = new SecureRandom();
  private final LongSupplier clockNs;
  private volatile DungeonEventListener listener;

  public PartyDungeonSync() {
    this(System::nanoTime);
  }

  PartyDungeonSync(LongSupplier clockNs) {
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
  }

  public void setListener(DungeonEventListener eventListener) {
    this.listener = eventListener;
  }

  public RunSnapshot beginRun(
      PartySnapshot party, String stageId, String sectorId, int difficulty, int parallelMazeStep) {
    return beginRunIfAbsent(party, stageId, sectorId, difficulty, parallelMazeStep);
  }

  public RunSnapshot beginRunIfAbsent(
      PartySnapshot party, String stageId, String sectorId, int difficulty, int parallelMazeStep) {
    RunSnapshot snap =
        registerRunIfAbsent(party, stageId, sectorId, difficulty, parallelMazeStep);
    notifyRunStarted(snap);
    return snap;
  }

  RunSnapshot registerRunIfAbsent(
      PartySnapshot party, String stageId, String sectorId, int difficulty, int parallelMazeStep) {
    if (party == null || party.members().isEmpty()) {
      return null;
    }
    synchronized (this) {
      MutableRun existing = runs.get(party.partySerial());
      if (existing != null && !existing.completed) {
        return null;
      }
      MutableRun run =
          new MutableRun(party, stageId, sectorId, difficulty, parallelMazeStep, clockNs.getAsLong());
      runs.put(party.partySerial(), run);
      return run.snapshot();
    }
  }

  synchronized String launchVillage(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run == null || run.completed ? "" : run.launchVillage;
  }

  synchronized RunSnapshot reconcileRun(
      int partySerial, int onlineMemberCount, boolean anyInDungeon, boolean anyHasDungeonRunId) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed) {
      return null;
    }
    long nowNs = clockNs.getAsLong();
    if (onlineMemberCount <= 0) {
      run.completed = true;
      return run.snapshot();
    }
    if (anyInDungeon) {
      run.observedInDungeon = true;
      run.lastActivityNs = nowNs;
      return null;
    }
    if (run.observedInDungeon
        || (!anyHasDungeonRunId && nowNs - run.lastActivityNs >= PartyModels.STALE_RUN_TTL_NS)) {
      run.completed = true;
      return run.snapshot();
    }
    return null;
  }

  void notifyRunCompleted(RunSnapshot snap) {
    if (snap == null) {
      return;
    }
    DungeonEventListener cb = listener;
    if (cb != null) {
      cb.onRunCompleted(snap);
    }
  }

  void notifyRunStarted(RunSnapshot snap) {
    if (snap == null) {
      return;
    }
    DungeonEventListener cb = listener;
    if (cb != null) {
      cb.onRunStarted(snap);
    }
  }

  public synchronized boolean hasActiveRun(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run != null && !run.completed;
  }

  public synchronized void syncPartyState(int partySerial, PartySnapshot party) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed) {
      return;
    }
    if (party == null || party.members().isEmpty()) {
      runs.remove(partySerial);
      return;
    }
    Set<Integer> activeIds = new HashSet<>();
    run.memberOrder.clear();
    for (MemberSnapshot m : party.members()) {
      int id = m.characterId();
      activeIds.add(id);
      run.memberOrder.add(id);
      run.vitals.putIfAbsent(id, new MemberVitals(id, m.hp(), m.maxHp(), m.mp(), m.maxMp()));
    }
    run.vitals.keySet().retainAll(activeIds);
    run.leaderCharId =
        activeIds.contains(party.leaderCharId()) ? party.leaderCharId() : run.memberOrder.get(0);
    if (party.lootRule() != null) {
      run.lootRule = party.lootRule();
    }
    run.roundRobinCursor = Math.floorMod(run.roundRobinCursor, run.memberOrder.size());
  }

  public RunSnapshot advanceWave(
      int partySerial, int newWaveIndex, Map<Integer, Long> monsterMaxHp) {
    if (newWaveIndex <= 0) {
      return null;
    }
    RunSnapshot snap;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed) {
        return null;
      }
      run.waveIndex = newWaveIndex;
      run.lastActivityNs = clockNs.getAsLong();
      run.monsters.clear();
      if (monsterMaxHp != null) {
        for (var e : monsterMaxHp.entrySet()) {
          long cap = Math.max(1L, e.getValue());
          run.monsters.put(e.getKey(), new MonsterHpSnapshot(e.getKey(), cap, cap, false));
        }
      }
      snap = run.snapshot();
    }
    DungeonEventListener cb = listener;
    if (cb != null) {
      cb.onWaveChanged(snap, newWaveIndex);
    }
    return snap;
  }

  public MonsterHpSnapshot applyMonsterDamage(
      int partySerial, int monsterSerial, long rawDamage, int attackerCharId) {
    if (rawDamage <= 0) {
      return null;
    }
    RunSnapshot snap;
    MonsterHpSnapshot updated;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed || !run.memberOrder.contains(attackerCharId)) {
        return null;
      }
      MonsterHpSnapshot prev = run.monsters.get(monsterSerial);
      if (prev == null || prev.dead()) {
        return prev;
      }
      long nextHp = Math.max(0L, prev.hp() - rawDamage);
      updated = new MonsterHpSnapshot(monsterSerial, nextHp, prev.maxHp(), nextHp == 0L);
      run.monsters.put(monsterSerial, updated);
      run.lastActivityNs = clockNs.getAsLong();
      snap = run.snapshot();
    }
    DungeonEventListener cb = listener;
    if (cb != null) {
      cb.onMonsterHpChanged(snap, updated, attackerCharId);
    }
    return updated;
  }

  public MemberVitals syncMemberVitals(
      int partySerial, int characterId, long hp, long maxHp, int mp, int maxMp) {
    RunSnapshot snap;
    MemberVitals updated;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || !run.memberOrder.contains(characterId)) {
        return null;
      }
      long safeMaxHp = Math.max(1L, maxHp);
      int safeMaxMp = Math.max(0, maxMp);
      long safeHp = Math.max(0L, Math.min(hp, safeMaxHp));
      int safeMp = Math.max(0, Math.min(mp, safeMaxMp));
      updated = new MemberVitals(characterId, safeHp, safeMaxHp, safeMp, safeMaxMp);
      run.vitals.put(characterId, updated);
      run.lastActivityNs = clockNs.getAsLong();
      snap = run.snapshot();
    }
    DungeonEventListener cb = listener;
    if (cb != null) {
      cb.onMemberVitalsChanged(snap, updated);
    }
    return updated;
  }

  public DropAssignment assignDrop(
      int partySerial, String dropId, String itemId, int quantity, int killerCharId) {
    if (dropId == null || dropId.isBlank() || itemId == null || itemId.isBlank() || quantity <= 0) {
      return null;
    }
    RunSnapshot snap;
    DropAssignment assignment;
    boolean fresh;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.memberOrder.isEmpty()) {
        return null;
      }
      DropAssignment existing = run.drops.get(dropId);
      if (existing != null) {
        return existing;
      }
      int owner = resolveDropOwner(run, killerCharId);
      boolean ffa = run.lootRule == LootRule.FREE_FOR_ALL;
      assignment = new DropAssignment(dropId, itemId, quantity, owner, run.lootRule, ffa);
      run.drops.put(dropId, assignment);
      run.lastActivityNs = clockNs.getAsLong();
      snap = run.snapshot();
      fresh = true;
    }
    DungeonEventListener cb = listener;
    if (fresh && cb != null) {
      cb.onDropAssigned(snap, assignment);
    }
    return assignment;
  }

  private int resolveDropOwner(MutableRun run, int killerCharId) {
    return switch (run.lootRule) {
      case FREE_FOR_ALL -> 0;
      case LEADER_MASTER -> run.leaderCharId;
      case ROUND_ROBIN -> {
        int idx = run.roundRobinCursor % run.memberOrder.size();
        run.roundRobinCursor = (idx + 1) % run.memberOrder.size();
        yield run.memberOrder.get(idx);
      }
      case RANDOM -> run.memberOrder.get(random.nextInt(run.memberOrder.size()));
    };
  }

  public RunSnapshot completeRun(int partySerial) {
    RunSnapshot snap;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed) {
        return run == null ? null : run.snapshot();
      }
      run.completed = true;
      snap = run.snapshot();
    }
    notifyRunCompleted(snap);
    return snap;
  }

  public synchronized void endRun(int partySerial) {
    runs.remove(partySerial);
  }

  public synchronized RunSnapshot snapshot(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run == null ? null : run.snapshot();
  }

  public int broadcastMemberPosition(
      SessionManager sessions,
      PartySnapshot party,
      Session mover,
      float x,
      float y,
      float z,
      BiConsumer<Session, Packet> sink) {
    if (sessions == null || party == null || mover == null || sink == null) {
      return 0;
    }
    String moverName = memberName(party, mover.characterId());
    if (moverName == null) {
      return 0;
    }
    Packet packet = PartyModels.encodeMemberSyncPosition(moverName, x, y, z);
    return sendToPeers(sessions, party, mover.characterId(), packet, sink);
  }

  public int broadcastMemberVillage(
      SessionManager sessions,
      PartySnapshot party,
      Session mover,
      String villageId,
      BiConsumer<Session, Packet> sink) {
    if (sessions == null || party == null || mover == null || sink == null) {
      return 0;
    }
    String moverName = memberName(party, mover.characterId());
    if (moverName == null) {
      return 0;
    }
    Packet packet =
        PartyModels.encodeMemberChangeVillage(moverName, villageId == null ? "" : villageId);
    return sendToPeers(sessions, party, mover.characterId(), packet, sink);
  }

  private static String memberName(PartySnapshot party, int charId) {
    for (MemberSnapshot m : party.members()) {
      if (m.characterId() == charId) {
        return m.name();
      }
    }
    return null;
  }

  private static int sendToPeers(
      SessionManager sessions,
      PartySnapshot party,
      int excludeCharId,
      Packet pkt,
      BiConsumer<Session, Packet> sink) {
    int count = 0;
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (peer.characterId() == excludeCharId || !peer.channel().isActive()) {
        continue;
      }
      if (memberName(party, peer.characterId()) != null) {
        sink.accept(peer, pkt);
        count++;
      }
    }
    return count;
  }
}
