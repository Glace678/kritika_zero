package org.jfzr.protocol.combatstate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.SdbSectorReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 动态波次增援刷怪（{@code 0x59CB RequestAdditionalNpcPop}）抽签规划与序列号分配器。
 * <p>支持 SDB 波次组加权随机抽签、内置回退表规划、动态波次序列号生成以及 {@code 0xF8EC} 确认缓存管理。
 */
public final class WavePopPlanner {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);
  private static final int[][] FALLBACK_WAVE_INDICES = {{10, 11, 12}, {13, 14}, {15, 16, 17, 18, 19}};
  private static final double[] FALLBACK_WAVE0_RATES = {0.4, 0.3, 0.3};

  private final AtomicInteger waveSerial = new AtomicInteger(Integer.getInteger("jfzr.waveSerialStart", 505800));
  private final AtomicInteger waveSerialSeq = new AtomicInteger(Integer.getInteger("jfzr.waveSerialStart", 505800));
  private final Set<Integer> waveSpawned = ConcurrentHashMap.newKeySet();
  private final Map<Integer, byte[]> waveLastBodies = new ConcurrentHashMap<>();
  private volatile byte[] waveLastF8ec;
  private volatile int waveLastPlayer = 494673;

  /** 依据 SDB 波次组定义规划增援刷怪（支持加权随机抽签与内置回退表）。 */
  public List<int[]> planAdditionalNpcPop(byte[] requestBody, List<SdbSectorReader.WaveGroup> waveGroups) {
    List<int[]> plannedFrames = new ArrayList<>();
    if (requestBody == null || requestBody.length < 12) {
      log.info("[combat] 0x59CB 过短 len={}", requestBody == null ? 0 : requestBody.length);
      return plannedFrames;
    }
    int triggerGroup = CombatWireCodec.readU32(requestBody, 0);
    int infoIndex = CombatWireCodec.readU32(requestBody, 4);
    if (waveGroups != null && !waveGroups.isEmpty()) {
      SdbSectorReader.WaveGroup matchedGroup = null;
      for (SdbSectorReader.WaveGroup candidate : waveGroups) {
        if (candidate.triggerIndex() == triggerGroup) {
          if (candidate.infoIndex() == infoIndex) {
            matchedGroup = candidate;
            break;
          }
          if (matchedGroup == null) {
            matchedGroup = candidate;
          }
        }
      }
      if (matchedGroup == null) {
        log.info("[combat] ★0x59CB 组={} 在 DB 波次表中不存在，仅回执", triggerGroup);
        return plannedFrames;
      }
      List<SdbSectorReader.WaveEntry> entries = matchedGroup.entries();
      List<SdbSectorReader.WaveEntry> selected = new ArrayList<>();
      if (entries.size() > 1 && hasWeights(entries)) {
        double draw = ThreadLocalRandom.current().nextDouble();
        double cumulative = 0.0;
        int chosenIdx = entries.size() - 1;
        for (int idx = 0; idx < entries.size(); idx++) {
          cumulative += entries.get(idx).rate();
          if (draw < cumulative) {
            chosenIdx = idx;
            break;
          }
        }
        SdbSectorReader.WaveEntry chosenEntry = entries.get(chosenIdx);
        selected.add(chosenEntry);
        log.info(
            "[combat] ★0x59CB 组{} 加权抽签 r={} → regIdx={} ({})",
            triggerGroup,
            String.format("%.3f", draw),
            chosenEntry.registryIndex(),
            chosenEntry.npcId());
      } else {
        selected.addAll(entries);
        log.info("[combat] ★0x59CB 组{} 全刷 {} 条（DB 推导）", triggerGroup, entries.size());
      }
      this.spawnWave(plannedFrames, selected);
      this.replyF8ec(triggerGroup, infoIndex);
      return plannedFrames;
    }

    log.warn("[combat] 0x59CB 组={} 无 DB 波次表，回退内置表", triggerGroup);
    if (triggerGroup >= 0 && triggerGroup < FALLBACK_WAVE_INDICES.length) {
      int[] indices = FALLBACK_WAVE_INDICES[triggerGroup];
      List<SdbSectorReader.WaveEntry> fallbackEntries = new ArrayList<>();
      if (triggerGroup == 0) {
        double draw = ThreadLocalRandom.current().nextDouble();
        double cumulative = 0.0;
        int chosenIdx = indices.length - 1;
        for (int idx = 0; idx < indices.length; idx++) {
          cumulative += FALLBACK_WAVE0_RATES[idx];
          if (draw < cumulative) {
            chosenIdx = idx;
            break;
          }
        }
        fallbackEntries.add(new SdbSectorReader.WaveEntry(indices[chosenIdx], "?", FALLBACK_WAVE0_RATES[chosenIdx], null));
      } else {
        for (int regIdx : indices) {
          fallbackEntries.add(new SdbSectorReader.WaveEntry(regIdx, "?", 1.0, null));
        }
      }
      this.spawnWave(plannedFrames, fallbackEntries);
      this.replyF8ec(triggerGroup, infoIndex);
    }
    return plannedFrames;
  }

  /** 仅按内置固定表规划离线探针增援刷怪。 */
  public List<int[]> planAdditionalNpcPop(byte[] requestBody) {
    List<int[]> plannedFrames = new ArrayList<>();
    if (requestBody == null || requestBody.length < 12) {
      log.info("[combat] 0x59CB 过短 len={}", requestBody == null ? 0 : requestBody.length);
      return plannedFrames;
    }
    int triggerGroup = CombatWireCodec.readU32(requestBody, 0);
    int infoIndex = CombatWireCodec.readU32(requestBody, 4);
    if (triggerGroup >= 0 && triggerGroup < FALLBACK_WAVE_INDICES.length) {
      int[] indices = FALLBACK_WAVE_INDICES[triggerGroup];
      int[] selectedIndices;
      if (triggerGroup == 0) {
        double draw = ThreadLocalRandom.current().nextDouble();
        double cumulative = 0.0;
        int chosenIdx = indices.length - 1;
        for (int idx = 0; idx < indices.length; idx++) {
          cumulative += FALLBACK_WAVE0_RATES[idx];
          if (draw < cumulative) {
            chosenIdx = idx;
            break;
          }
        }
        selectedIndices = new int[]{indices[chosenIdx]};
        log.info("[combat] ★0x59CB 组0 加权抽签 r={} → 注册表下标 {}", String.format("%.3f", draw), indices[chosenIdx]);
      } else {
        selectedIndices = indices;
        log.info("[combat] ★0x59CB 组{} 全刷 {} 条", triggerGroup, indices.length);
      }
      for (int regIdx : selectedIndices) {
        int generatedSerial = this.waveSerial.incrementAndGet();
        plannedFrames.add(new int[]{63236, 0});
        this.waveLastBodies.put(
            generatedSerial,
            CombatWireCodec.buildCreatePopInfoNpc(regIdx, generatedSerial, this.waveLastPlayer, 270L, 270L));
        log.info("[combat]   ★波次建怪 注册表下标={} serial={} MaxHp=270", regIdx, generatedSerial);
      }
      this.replyF8ec(triggerGroup, infoIndex);
    } else {
      log.info("[combat] ★0x59CB RequestAdditionalNpcPop 组={} InfoIndex={} 超出已建模范围，仅回执", triggerGroup, infoIndex);
    }
    return plannedFrames;
  }

  /** 生成下一个动态波次怪物序列号。 */
  public int nextWaveSerial() { return this.waveSerialSeq.incrementAndGet(); }

  /** 记录已下发的波次怪物序列号。 */
  public void noteWaveSerial(int serial) { this.waveSpawned.add(serial); }

  /** 返回当前扇区已刷出的波次怪物总数。 */
  public int waveSpawnedCount() { return this.waveSpawned.size(); }

  /** 清空当前扇区的波次已刷怪记录。 */
  public void resetWaveSerials() { this.waveSpawned.clear(); }

  /** 取出并清空最近一次规划生成的波次刷怪帧负载表。 */
  public Map<Integer, byte[]> takeWaveBodies() {
    Map<Integer, byte[]> snapshot = new LinkedHashMap<>(this.waveLastBodies);
    this.waveLastBodies.clear();
    return snapshot;
  }

  /** 取出并清空最近一次规划生成的 {@code 0xF8EC} 波次确认帧负载。 */
  public byte[] takeF8ec() {
    byte[] reply = this.waveLastF8ec;
    this.waveLastF8ec = null;
    return reply;
  }

  /** 设置波次刷怪关联的玩家序列号。 */
  public void setWavePlayer(int serial) { this.waveLastPlayer = serial; }

  /** 返回波次刷怪关联的玩家序列号。 */
  public int wavePlayerSerial() { return this.waveLastPlayer; }

  /** 重置进入新扇区时的波次缓存与已刷集合。 */
  public void resetWaveBuffers() {
    this.waveLastBodies.clear();
    this.waveLastF8ec = null;
    this.waveSpawned.clear();
  }

  private static boolean hasWeights(List<SdbSectorReader.WaveEntry> entries) {
    for (SdbSectorReader.WaveEntry entry : entries) {
      if (entry.rate() < 1.0) {
        return true;
      }
    }
    return false;
  }

  private void spawnWave(List<int[]> plannedFrames, List<SdbSectorReader.WaveEntry> selectedEntries) {
    for (SdbSectorReader.WaveEntry entry : selectedEntries) {
      int generatedSerial = this.waveSerial.incrementAndGet();
      this.waveLastBodies.put(
          generatedSerial,
          CombatWireCodec.buildCreatePopInfoNpc(entry.registryIndex(), generatedSerial, this.waveLastPlayer, 270L, 270L));
      plannedFrames.add(new int[]{63236, entry.registryIndex()});
      log.info(
          "[combat]   ★波次建怪 regIdx={} serial={} npc={} rate={}",
          entry.registryIndex(),
          generatedSerial,
          entry.npcId(),
          entry.rate());
    }
  }

  private void replyF8ec(int triggerGroup, int infoIndex) {
    PacketWriter writer = new PacketWriter();
    writer.u32((long) triggerGroup & 0xFFFFFFFFL);
    writer.u32((long) infoIndex & 0xFFFFFFFFL);
    this.waveLastF8ec = writer.toByteArray();
  }
}
