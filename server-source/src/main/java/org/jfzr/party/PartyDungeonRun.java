// 【职责】持有一次真实组队副本的生命值、队员生命状态及已分配掉落。
// 【输入输出】由 PartyDungeonSync 在同一把锁内调用，产生旧监听器使用的不可变快照。
// 【不变量】已发布的历史序列不再改动。只在对应数据真的变化后重新复制该类视图。
// 【复核】检查跨波次怪物、队员加入离开、重新连接及重复掉落时保留的旧回执。

package org.jfzr.party;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jfzr.party.PartyDungeonSync.DropAssignment;
import org.jfzr.party.PartyDungeonSync.MemberVitals;
import org.jfzr.party.PartyDungeonSync.MonsterHpSnapshot;
import org.jfzr.party.PartyDungeonSync.RunSnapshot;
import org.jfzr.party.PartyDungeonSync.SessionActivityDigest;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;

final class PartyDungeonRun {
  final String runId;
  final int partySerial;
  final String stageId;
  final String sectorId;
  final int difficulty;
  final int parallelMazeStep;
  final long startedAtNs;
  long lastActivityAtNs;
  LootRule lootRule;
  int leaderCharId;
  final List<Integer> memberOrder;
  final Set<Integer> inDungeonCharIds = new LinkedHashSet<>();
  int waveIndex = 1;
  int roundRobinCursor;
  boolean completed;
  final String launchVillage;
  boolean observedInDungeon;
  private final Map<Integer, MonsterHpSnapshot> monsters = new LinkedHashMap<>();
  private final Map<Integer, MemberVitals> vitals = new LinkedHashMap<>();
  private final Map<String, DropAssignment> drops = new LinkedHashMap<>();
  final Map<Integer, Long> disconnectedMembers = new LinkedHashMap<>();
  final Map<Integer, SessionActivityDigest> memberActivity = new LinkedHashMap<>();
  PartyDungeonMaze mazeState;
  private Map<Integer, MonsterHpSnapshot> publishedMonsters;
  private Map<Integer, MemberVitals> publishedVitals;
  private List<DropAssignment> publishedDrops;

  PartyDungeonRun(
      PartySnapshot party,
      String stageId,
      String sectorId,
      int difficulty,
      int step,
      long startedAtNs) {
    this.runId = UUID.randomUUID().toString();
    this.partySerial = party.partySerial();
    this.stageId = stageId == null ? party.stageId() : stageId;
    this.sectorId = sectorId == null ? "S1" : sectorId;
    this.difficulty = difficulty;
    this.parallelMazeStep = step;
    this.startedAtNs = startedAtNs;
    this.lastActivityAtNs = startedAtNs;
    this.lootRule = party.lootRule();
    this.leaderCharId = party.leaderCharId();
    String origin = this.stageId == null ? "" : this.stageId;
    this.memberOrder = new ArrayList<>();
    for (MemberSnapshot m : party.members()) {
      this.memberOrder.add(m.characterId());
      this.inDungeonCharIds.add(m.characterId());
      this.vitals.put(
          m.characterId(),
          new MemberVitals(m.characterId(), m.hp(), m.maxHp(), m.mp(), m.maxMp()));
      if (m.characterId() == this.leaderCharId && m.villageId() != null && !m.villageId().isBlank()) {
        origin = m.villageId();
      }
    }
    this.launchVillage = origin;
  }

  void syncParty(PartySnapshot party) {
    Set<Integer> activeIds = new HashSet<>();
    memberOrder.clear();
    for (MemberSnapshot m : party.members()) {
      int id = m.characterId();
      activeIds.add(id);
      memberOrder.add(id);
      if (!vitals.containsKey(id)) {
        recordVitals(new MemberVitals(id, m.hp(), m.maxHp(), m.mp(), m.maxMp()));
      }
    }
    if (vitals.keySet().retainAll(activeIds)) {
      publishedVitals = null;
    }
    inDungeonCharIds.retainAll(activeIds);
    disconnectedMembers.keySet().retainAll(activeIds);
    memberActivity.keySet().retainAll(activeIds);
    leaderCharId =
        activeIds.contains(party.leaderCharId()) ? party.leaderCharId() : memberOrder.get(0);
    if (party.lootRule() != null) {
      lootRule = party.lootRule();
    }
    roundRobinCursor = Math.floorMod(roundRobinCursor, memberOrder.size());
  }

  void replaceWaveMonsters(Map<Integer, Long> maxHp) {
    monsters.clear();
    publishedMonsters = null;
    if (maxHp == null) {
      return;
    }
    for (var entry : maxHp.entrySet()) {
      int id = entry.getKey();
      long cap = Math.max(1L, entry.getValue());
      monsters.put(id, new MonsterHpSnapshot(id, cap, cap, false));
    }
  }

  MonsterHpSnapshot monster(int serial) {
    return monsters.get(serial);
  }

  void recordMonster(MonsterHpSnapshot next) {
    monsters.put(next.monsterSerial(), next);
    publishedMonsters = null;
  }

  void recordVitals(MemberVitals next) {
    vitals.put(next.characterId(), next);
    publishedVitals = null;
  }

  void forgetVitals(int id) {
    if (vitals.remove(id) != null) {
      publishedVitals = null;
    }
  }

  DropAssignment drop(String id) {
    return drops.get(id);
  }

  void recordDrop(DropAssignment drop) {
    drops.put(drop.dropId(), drop);
    publishedDrops = null;
  }

  RunSnapshot snapshot() {
    // Listeners may retain a snapshot after this synchronized event. Never expose a live map.
    if (publishedMonsters == null) {
      publishedMonsters = Collections.unmodifiableMap(new LinkedHashMap<>(monsters));
    }
    if (publishedVitals == null) {
      publishedVitals = Collections.unmodifiableMap(new LinkedHashMap<>(vitals));
    }
    if (publishedDrops == null) {
      publishedDrops = List.copyOf(drops.values());
    }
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
        publishedMonsters, publishedVitals, publishedDrops);
  }
}
