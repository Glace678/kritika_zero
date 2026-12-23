// 【模块职责】按房间维护战斗实体、生命值、落点和发奖队列。
// 【上游入口与下游输出】Session 把本次遭遇内事件交给实体状态。
// 【线程模型与不变量】实体、掉落和奖励不跨会话或关卡泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对重生、换房和正常清理后的实体集合。
// Room-scoped actors, combat health, drop positions and award queues.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SessionEncounterActors {
  private final Session owner;
  private volatile double combatPlayerHp = -1.0;
  private final Map<Integer, String> questNpcs = new HashMap<>();
  private final Set<Integer> trialMentors = new HashSet<>();
  private final Map<String, Integer> trialSummons = new HashMap<>();
  private List<String> baseNpcIds = List.of();
  private final Set<Integer> questDeadSerials = new HashSet<>();
  private final List<String> questDeaths = new ArrayList<>();
  private final List<Integer> lootDeaths = new ArrayList<>();
  private final List<Integer> experienceDeaths = new ArrayList<>();
  private final Map<Integer, float[]> lootPositions = new HashMap<>();
  private final Set<Integer> lootActorsSent = new HashSet<>();
  private volatile int combatHits;
  private volatile StageRoom stageRoom;
  private volatile String lastServiceNpcKey;
  private volatile long diagnosticProbeMillis;

  SessionEncounterActors(Session owner) {
    this.owner = owner;
    this.stageRoom = new StageRoom(owner);
  }

  void trialMentor(int mentorSerial) {
    this.trialMentors.add(mentorSerial);
  }

  boolean isTrialMentor(int mentorSerial) {
    return this.trialMentors.contains(mentorSerial);
  }

  Integer trialSummon(String mentorId) {
    return this.trialSummons.get(mentorId);
  }

  void trialSummon(String mentorId, int summonSerial) {
    this.trialSummons.put(mentorId, summonSerial);
  }

  List<String> baseNpcIds() {
    return this.baseNpcIds;
  }

  void baseNpcIds(List<String> npcIds) {
    this.baseNpcIds = List.copyOf(npcIds);
  }

  String questNpcId(int npcSerial) {
    return this.questNpcs.get(npcSerial);
  }

  List<Integer> takeExperienceDeaths() {
    List entries = List.copyOf(this.experienceDeaths);
    this.experienceDeaths.clear();
    return entries;
  }

  void retryExperienceDeath(int defeatedSerial) {
    if (!this.experienceDeaths.contains(defeatedSerial)) {
      this.experienceDeaths.add(defeatedSerial);
    }
  }

  boolean lootActorSent(int actorSerial) {
    return this.lootActorsSent.contains(actorSerial);
  }

  void markLootActorSent(int actorSerial) {
    this.lootActorsSent.add(actorSerial);
  }

  void lootPosition(int actorSerial, float[] coordinates) {
    this.lootPositions.put(actorSerial, (float[]) coordinates.clone());
  }

  float[] lootPosition(int actorSerial) {
    float[] storedPosition = this.lootPositions.get(actorSerial);
    return storedPosition == null ? null : (float[]) storedPosition.clone();
  }

  List<Integer> takeLootDeaths() {
    List entries = List.copyOf(this.lootDeaths);
    this.lootDeaths.clear();
    return entries;
  }

  void questNpc(int npcSerial, String npcId) {
    if (npcSerial != 0 && npcId != null && !npcId.isBlank()) {
      this.questNpcs.put(npcSerial, npcId);
    }
  }

  /** 仅接收房间已核验且正在同步提交的到期清理，不产生击杀队列。 */
  boolean expireScriptObject(org.jfzr.world.stage.StageObjectPermit permit) {
    var room = stageRoom;
    if (permit == null || owner.channel() == null || !owner.channel().eventLoop().inEventLoop()
        || !permit.authorizes(owner) || room != stageRoom || questDeadSerials.contains(permit.serial())
        || !room.combat().consumeScriptedRetirement(owner, permit)) {
      return false;
    }
    return questNpcs.remove(permit.serial(), permit.npc());
  }

  String visibleNpc(int hash) {
    String found = null;
    for (String id : questNpcs.values()) {
      if (id != null && org.jfzr.protocol.ItemHash.of(id) == hash) {
        if (found != null && !found.equals(id)) {
          return null;
        }
        found = id;
      }
    }

    return found;
  }

  boolean hasQuestNpc(String npcId) {
    return this.questNpcs.containsValue(npcId);
  }

  void noteQuestDeath(int defeatedSerial) {
    String npcId = this.questNpcs.get(defeatedSerial);
    if (npcId != null && this.questDeadSerials.add(defeatedSerial)) {
      if (!isTrialMentor(defeatedSerial)
          && org.jfzr.protocol.NpcClassifier.kindOf(npcId)
              == org.jfzr.protocol.NpcClassifier.Kind.HOSTILE) {
        stageRoom.metrics().kill(System.nanoTime());
      }

      this.questDeaths.add(npcId);
      this.lootDeaths.add(defeatedSerial);
      this.experienceDeaths.add(defeatedSerial);
    }
  }

  List<String> takeQuestDeaths() {
    List entries = List.copyOf(this.questDeaths);
    this.questDeaths.clear();
    return entries;
  }

  void resetQuestActors() {
    stageRoom.combat().clearMonsterHp();
    this.questNpcs.clear();
    this.trialMentors.clear();
    this.trialSummons.clear();
    this.baseNpcIds = List.of();
    this.questDeadSerials.clear();
    this.questDeaths.clear();
    this.lootDeaths.clear();
    this.experienceDeaths.clear();
    this.lootPositions.clear();
    this.lootActorsSent.clear();
  }

  StageRoom stageRoom() {
    return stageRoom;
  }

  /** Drop our reference; never clear state that a different room/member owns. */
  void leaveStageRoom() {
    var departing = stageRoom;
    departing.retireWavesOnOwner();
    this.stageRoom = new StageRoom(owner);
    this.lastServiceNpcKey = null;
  }

  String lastServiceNpcKey() {
    return lastServiceNpcKey;
  }

  void lastServiceNpcKey(String value) {
    lastServiceNpcKey = value;
  }

  long diagnosticProbeMillis() {
    return diagnosticProbeMillis;
  }

  void diagnosticProbeMillis(long value) {
    diagnosticProbeMillis = value;
  }

  double combatPlayerHp() {
    return this.combatPlayerHp;
  }

  void combatPlayerHp(double inputCombatPlayerHp) {
    this.combatPlayerHp = inputCombatPlayerHp;
  }

  double combatMonsterHp(int npcSerial) {
    return stageRoom.combat().monsterHp(npcSerial);
  }

  void combatMonsterHp(int npcSerial, double remainingHp) {
    stageRoom.combat().monsterHp(npcSerial, remainingHp);
  }

  int combatHits() {
    return this.combatHits;
  }

  void combatHits(int inputCombatHits) {
    this.combatHits = inputCombatHits;
  }
}
