package org.jfzr.protocol.combatstate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 副本房间怪物序列号分配、刷怪帧监听与扇区存活分类推进器。
 * <p>负责跟踪基础怪（{@code PopInfo}）与动态波次怪的唯一序列号、初始/最大血量登记、
 * 敌友分类（{@code HOSTILE} / {@code UNKNOWN} 回填），并将动态波次规划委派至 {@link WavePopPlanner}。
 */
public final class WaveSpawnAdvanceTracker {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);
  private static final double DEFAULT_MONSTER_MAX_HP =
      Double.parseDouble(System.getProperty("jfzr.combatMonsterMaxHp", "100"));

  private volatile int playerSerial;
  private final Map<Integer, String> monsterSerials = new ConcurrentHashMap<>();
  private final Map<Integer, Double> monsterMaxHpMap = new ConcurrentHashMap<>();
  private final Map<Integer, String> pendingAlive = new ConcurrentHashMap<>();
  private final Map<Integer, Integer> serialRegistryIndex = new ConcurrentHashMap<>();
  private final Map<Integer, Boolean> destroyedActors = new ConcurrentHashMap<>();
  private final Map<Integer, Boolean> sectorAlive = new ConcurrentHashMap<>();
  private final Map<String, Integer> sectorKindCount = new ConcurrentHashMap<>();
  private final AtomicInteger sectorClassified = new AtomicInteger();

  private final Map<Integer, Integer> baseSerials = new HashMap<>();
  private int nextBaseSerial = Integer.getInteger("jfzr.baseNpcSerialStart", 900000);
  private final WavePopPlanner wavePlanner = new WavePopPlanner();

  /** 返回当前采集到的玩家场景序列号。 */
  public int playerSerial() { return this.playerSerial; }

  /** 返回当前扇区已登记的怪物序列号到来源帧标识的只读映射。 */
  public Map<Integer, String> monsterSerials() { return Map.copyOf(this.monsterSerials); }

  /** 返回已登记怪物总数。 */
  public int knownMonsterCount() { return this.monsterSerials.size(); }

  /** 判断序列号是否已作为怪物被采集。 */
  public boolean isKnownMonsterSerial(int actorSerial) { return this.monsterSerials.containsKey(actorSerial); }

  /** 判断指定怪物序列号是否已标记为销毁。 */
  public boolean isDestroyed(int actorSerial) { return this.destroyedActors.containsKey(actorSerial); }

  /** 将指定序列号从当前扇区存活集合移除（例如不可受击摆件）。 */
  public void removeSectorAlive(int actorSerial) { this.sectorAlive.remove(actorSerial); }

  /** 标记单个怪物已死亡/销毁并从存活表移除。 */
  public void markSingleDestroyed(int actorSerial) {
    this.sectorAlive.remove(actorSerial);
    this.destroyedActors.put(actorSerial, Boolean.TRUE);
  }

  /** 批量标记怪物序列号已销毁。 */
  public void markDestroyed(int[] actorSerials) {
    if (actorSerials != null) {
      for (int serial : actorSerials) {
        this.markSingleDestroyed(serial);
      }
    }
  }

  /** 返回当前扇区所有存活敌对怪序列号快照数组。 */
  public int[] aliveSerials() {
    if (this.sectorAlive.isEmpty()) {
      return new int[0];
    }
    int[] snapshot = new int[this.sectorAlive.size()];
    int cursor = 0;
    for (Integer serial : this.sectorAlive.keySet()) {
      snapshot[cursor++] = serial;
    }
    return snapshot;
  }

  /** 为扇区基础刷怪点分配稳定且跨扇区单调不复用的唯一序列号。 */
  public int baseSerial(int popIndex) {
    if (popIndex < 0) {
      throw new IllegalArgumentException("negative PopInfo");
    }
    return this.baseSerials.computeIfAbsent(popIndex, ignored -> {
      if (this.nextBaseSerial < 1 || this.nextBaseSerial >= 0x50000000) {
        throw new IllegalStateException("Room serial range exhausted");
      }
      return this.nextBaseSerial++;
    });
  }

  /** 记录指定怪物序列号的最大生命值。 */
  public void recordMonsterMaxHp(int actorSerial, double maxHp) {
    this.monsterMaxHpMap.put(actorSerial, maxHp);
  }

  /** 查询怪物最大生命值（未登记时回退系统默认上限）。 */
  public double monsterMaxHp(int actorSerial) {
    Double recorded = this.monsterMaxHpMap.get(actorSerial);
    return recorded != null && recorded > 0.0 ? recorded : DEFAULT_MONSTER_MAX_HP;
  }

  /** 返回当前扇区按 NPC 分类统计的数量快照。 */
  public Map<String, Integer> sectorKindCount() { return Map.copyOf(this.sectorKindCount); }

  /** 返回当前扇区已完成敌友分类的 NPC 总数。 */
  public int sectorClassified() { return this.sectorClassified.get(); }

  /** 返回当前扇区剩余存活的敌对怪物数量。 */
  public int sectorAliveCount() { return this.sectorAlive.size(); }

  /** 判断当前扇区是否已无任何存活敌对怪物。 */
  public boolean isSectorAliveEmpty() { return this.sectorAlive.isEmpty(); }

  /** 返回待分类回填的 NPC 数量。 */
  public int pendingAliveCount() { return this.pendingAlive.size(); }

  /** 判断待分类队列是否为空。 */
  public boolean isPendingAliveEmpty() { return this.pendingAlive.isEmpty(); }

  /** 监听下行角色或刷怪协议帧（7641 / 27988 / 63236），同步登记序列号、几何位姿与权威血量。 */
  public void noteFrame(
      Session session,
      int frameIndex,
      int opcode,
      byte[] body,
      String activeSector,
      HitDamageScoreTracker hitTracker,
      StageClearSettlementSnapshot settlementSnapshot) {
    if (body == null || body.length < 8) {
      return;
    }
    switch (opcode) {
      case 7641 -> {
        int observedPlayerSerial = CombatWireCodec.readU32(body, 4);
        if (observedPlayerSerial != 0 && observedPlayerSerial != this.playerSerial) {
          this.playerSerial = observedPlayerSerial;
          log.info("[combat] ★身份帧(0x1DD9 帧{}) 采到本机玩家 Serial={}", frameIndex, observedPlayerSerial);
        }
      }
      case 27988 -> this.noteCreateNpcFrame(session, frameIndex, body, hitTracker, settlementSnapshot);
      case 63236 -> this.notePopInfoNpcFrame(session, frameIndex, body, activeSector, hitTracker, settlementSnapshot);
      default -> {}
    }
  }

  /** 在扇区字典就绪后回填此前处于 {@code UNKNOWN} 的待判定怪物分类。 */
  public int flushPendingAlive(Session session, String activeSector) {
    if (this.pendingAlive.isEmpty()) {
      return 0;
    }
    int resolvedCount = 0;
    for (Map.Entry<Integer, String> entry : new ArrayList<>(this.pendingAlive.entrySet())) {
      int actorSerial = entry.getKey();
      String npcId = this.npcForSerial(session, activeSector, actorSerial);
      NpcClassifier.Kind kind = NpcClassifier.kindOf(npcId);
      if (kind != NpcClassifier.Kind.UNKNOWN) {
        this.pendingAlive.remove(actorSerial);
        this.sectorKindCount.merge(kind.name(), 1, Integer::sum);
        this.sectorClassified.incrementAndGet();
        if (kind == NpcClassifier.Kind.HOSTILE && !this.destroyedActors.containsKey(actorSerial)) {
          this.sectorAlive.put(actorSerial, Boolean.TRUE);
        }
        resolvedCount++;
      }
    }
    if (resolvedCount > 0) {
      log.info("[combat] ★已回填 {} 只待判怪的分类（敌对存活={}）", resolvedCount, this.sectorAlive.size());
    }
    return resolvedCount;
  }

  /** 依据 SDB 波次组定义规划增援刷怪。 */
  public List<int[]> planAdditionalNpcPop(byte[] requestBody, List<SdbSectorReader.WaveGroup> waveGroups) {
    return this.wavePlanner.planAdditionalNpcPop(requestBody, waveGroups);
  }

  /** 仅按内置固定表规划离线探针增援刷怪。 */
  public List<int[]> planAdditionalNpcPop(byte[] requestBody) {
    return this.wavePlanner.planAdditionalNpcPop(requestBody);
  }

  /** 生成下一个动态波次怪物序列号。 */
  public int nextWaveSerial() { return this.wavePlanner.nextWaveSerial(); }

  /** 记录已下发的波次怪物序列号。 */
  public void noteWaveSerial(int serial) { this.wavePlanner.noteWaveSerial(serial); }

  /** 返回当前扇区已刷出的波次怪物总数。 */
  public int waveSpawnedCount() { return this.wavePlanner.waveSpawnedCount(); }

  /** 清空当前扇区的波次已刷怪记录。 */
  public void resetWaveSerials() { this.wavePlanner.resetWaveSerials(); }

  /** 取出并清空最近一次规划生成的波次刷怪帧负载表。 */
  public Map<Integer, byte[]> takeWaveBodies() { return this.wavePlanner.takeWaveBodies(); }

  /** 取出并清空最近一次规划生成的 {@code 0xF8EC} 波次确认帧负载。 */
  public byte[] takeF8ec() { return this.wavePlanner.takeF8ec(); }

  /** 设置波次刷怪关联的玩家序列号。 */
  public void setWavePlayer(int serial) { this.wavePlanner.setWavePlayer(serial); }

  /** 返回波次刷怪关联的玩家序列号。 */
  public int wavePlayerSerial() { return this.wavePlanner.wavePlayerSerial(); }

  /** 重置进入新扇区时的怪物存活表、血量表与波次缓存（保留 {@code nextBaseSerial} 单调递增）。 */
  public void resetForNewSector() {
    this.destroyedActors.clear();
    this.sectorAlive.clear();
    this.sectorKindCount.clear();
    this.sectorClassified.set(0);
    this.pendingAlive.clear();
    this.serialRegistryIndex.clear();
    this.monsterSerials.clear();
    this.monsterMaxHpMap.clear();
    this.baseSerials.clear();
    this.wavePlanner.resetWaveBuffers();
  }

  private void noteCreateNpcFrame(
      Session session,
      int frameIndex,
      byte[] body,
      HitDamageScoreTracker hitTracker,
      StageClearSettlementSnapshot settlementSnapshot) {
    int fixedOffset = CombatWireCodec.skipFourWstr(body);
    if (fixedOffset < 0 || fixedOffset + 72 > body.length) {
      log.warn("[combat] 0x6D54 布局异常 len={}，跳过采集", body.length);
      return;
    }
    int actorSerial = CombatWireCodec.readU32(body, fixedOffset);
    int ownerSerial = CombatWireCodec.readU32(body, fixedOffset + 12);
    if (actorSerial == 0) {
      return;
    }
    String npcId = CombatWireCodec.npcIdOf(body);
    String previousFrame = this.monsterSerials.put(actorSerial, "frame#" + frameIndex);
    if (session != null) {
      session.questNpc(actorSerial, npcId);
    }
    this.registerAlive(actorSerial, npcId);
    if (session == null && npcId != null && npcId.startsWith("GoblinFrontier")) {
      settlementSnapshot.setBossSerial(actorSerial);
    }
    if (session != null) {
      hitTracker.geometry().npc(
          actorSerial,
          new EncounterGeometry.Pose(
              CombatWireCodec.readF32(body, fixedOffset + 52),
              CombatWireCodec.readF32(body, fixedOffset + 56),
              CombatWireCodec.readF32(body, fixedOffset + 60),
              CombatWireCodec.readF32(body, fixedOffset + 68)));
    }
    hitTracker.bindSpawn(
        session, actorSerial, npcId, body, fixedOffset + 16, fixedOffset + 28, fixedOffset + 44, settlementSnapshot.tower(), this);

    double[] hpPair = null;
    long maxHpField = CombatWireCodec.readU64(body, fixedOffset + 28);
    long curHpField = CombatWireCodec.readU64(body, fixedOffset + 16);
    if (maxHpField > 0L) {
      hpPair = new double[]{(double) curHpField, (double) maxHpField};
    }
    if (hpPair == null && session == null) {
      hpPair = CombatWireCodec.npcHp(npcId);
    }
    if (hpPair != null) {
      this.monsterMaxHpMap.put(actorSerial, hpPair[1]);
      log.info(
          "[combat] 采集到波次/具名 NPC Serial={} npc={} 类型={} Hp={} MaxHp={} owner={} pos=({},{}) (0x6D54 帧{})",
          actorSerial, npcId, NpcClassifier.kindOf(npcId), hpPair[0], hpPair[1], ownerSerial,
          CombatWireCodec.readF32(body, fixedOffset + 52), CombatWireCodec.readF32(body, fixedOffset + 56), frameIndex);
    } else if (previousFrame == null) {
      log.info("[combat] 采集到波次/具名 NPC Serial={} npc={}（Npc SDB 无血量，用默认）owner={} (0x6D54 帧{})",
          actorSerial, npcId, ownerSerial, frameIndex);
    }
  }

  private void notePopInfoNpcFrame(
      Session session,
      int frameIndex,
      byte[] body,
      String activeSector,
      HitDamageScoreTracker hitTracker,
      StageClearSettlementSnapshot settlementSnapshot) {
    int actorSerial = CombatWireCodec.readU32(body, 4);
    if (actorSerial == 0) {
      return;
    }
    int registryIdx = CombatWireCodec.readU32(body, 0);
    this.serialRegistryIndex.put(actorSerial, registryIdx);
    String npcId = session == null ? baseNpc(activeSector, registryIdx) : session.questNpcId(actorSerial);
    String previousFrame = this.monsterSerials.put(actorSerial, "frame#" + frameIndex);
    if (session == null || !session.isTrialMentor(actorSerial)) {
      this.registerAlive(actorSerial, npcId);
    }
    if (session != null) {
      hitTracker.geometry().base(hitTracker.combatDb(), session, actorSerial, registryIdx);
    }
    hitTracker.bindSpawn(session, actorSerial, npcId, body, 28, 20, -1, settlementSnapshot.tower(), this);
    long maxHpField = CombatWireCodec.readU64(body, 20);
    long curHpField = CombatWireCodec.readU64(body, 28);
    if (maxHpField > 0L) {
      this.monsterMaxHpMap.put(actorSerial, (double) maxHpField);
    }
    if (previousFrame == null) {
      log.info(
          "[combat] 采集到怪物 Serial={} Hp={} MaxHp={} regIdx={} npc={} 类型={} (0xF704 帧{})",
          actorSerial, curHpField, maxHpField, registryIdx, npcId, NpcClassifier.kindOf(npcId), frameIndex);
    }
  }

  private void registerAlive(int actorSerial, String npcId) {
    if (this.destroyedActors.containsKey(actorSerial)) {
      return;
    }
    NpcClassifier.Kind kind = NpcClassifier.kindOf(npcId);
    if (kind == NpcClassifier.Kind.UNKNOWN) {
      this.pendingAlive.put(actorSerial, npcId == null ? "" : npcId);
      return;
    }
    this.sectorKindCount.merge(kind.name(), 1, Integer::sum);
    this.sectorClassified.incrementAndGet();
    if (kind == NpcClassifier.Kind.HOSTILE) {
      this.sectorAlive.put(actorSerial, Boolean.TRUE);
      log.info("[combat] 　计入清场：serial={} npc={} 类型=HOSTILE", actorSerial, npcId);
    } else {
      log.info("[combat] 　不计清场：serial={} npc={} 类型={}（仅敌对怪计入门开判定）", actorSerial, npcId, kind);
    }
  }

  private String npcForSerial(Session session, String activeSector, int actorSerial) {
    if (session != null) {
      return session.questNpcId(actorSerial);
    }
    Integer regIdx = this.serialRegistryIndex.get(actorSerial);
    return regIdx != null ? baseNpc(activeSector, regIdx) : null;
  }

  private static String baseNpc(String sectorId, int regIdx) {
    if (sectorId != null && regIdx >= 0) {
      List<String> popInfos = NpcClassifier.basePopInfos(sectorId);
      return regIdx < popInfos.size() ? popInfos.get(regIdx) : null;
    }
    return null;
  }
}
