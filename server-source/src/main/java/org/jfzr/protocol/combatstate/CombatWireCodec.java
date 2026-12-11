package org.jfzr.protocol.combatstate;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.WaveSpawner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 副本战斗与关卡推进协议帧的二进制编解码工具类。
 * <p>集中维护小端整数/浮点数读取、{@code ChangeHpResult}、{@code DestroyActors}、
 * {@code SectorClear}、{@code EnableWarpGate}、{@code ChangeSectorLoadEnd} 及 {@code CreatePopInfoNpc} 的字节构造。
 */
public final class CombatWireCodec {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);
  private static final int HASH16_SERIALS = 9281;
  private static final int HASH16_LAST_ATTACKED = 25058;
  private static final int CONTAINER_TYPE_HASH = 14652;
  private static final long CHANGE_HP_INFO_HASH = Long.parseLong(System.getProperty("jfzr.combatChangeHpInfoHash", "-1"));
  private static final boolean HP_AS_INT = "i64".equalsIgnoreCase(System.getProperty("jfzr.combatHpEncoding", "i64"));

  private CombatWireCodec() {}

  /** 按小端序读取 32 位无符号整型（以 {@code int} 位模式返回）。 */
  public static int readU32(byte[] buffer, int offset) {
    return buffer != null && offset >= 0 && offset + 4 <= buffer.length
        ? (buffer[offset] & 0xFF)
            | ((buffer[offset + 1] & 0xFF) << 8)
            | ((buffer[offset + 2] & 0xFF) << 16)
            | ((buffer[offset + 3] & 0xFF) << 24)
        : 0;
  }

  /** 按小端序读取 32 位有符号整型。 */
  public static int readI32(byte[] buffer, int offset) {
    return buffer != null && offset >= 0 && offset + 4 <= buffer.length
        ? (buffer[offset] & 0xFF)
            | ((buffer[offset + 1] & 0xFF) << 8)
            | ((buffer[offset + 2] & 0xFF) << 16)
            | (buffer[offset + 3] << 24)
        : 0;
  }

  /** 按小端序读取 64 位整型。 */
  public static long readU64(byte[] buffer, int offset) {
    if (buffer != null && offset >= 0 && offset + 8 <= buffer.length) {
      long result = 0L;
      for (int byteIndex = 7; byteIndex >= 0; byteIndex--) {
        result = (result << 8) | ((long) buffer[offset + byteIndex] & 0xFFL);
      }
      return result;
    }
    return 0L;
  }

  /** 按小端序读取 32 位 IEEE-754 单精度浮点数。 */
  public static float readF32(byte[] buffer, int offset) {
    return Float.intBitsToFloat(readU32(buffer, offset));
  }

  /** 跳过 {@code CreateNpc}（0x6D54）首部连续 4 个 UTF-16LE 宽字符串并返回后续固定字段起始偏移。 */
  public static int skipFourWstr(byte[] payload) {
    if (payload == null) {
      return -1;
    }
    int cursor = 0;
    for (int index = 0; index < 4; index++) {
      if (cursor + 2 > payload.length) {
        return -1;
      }
      int charCount = (payload[cursor] & 0xFF) | ((payload[cursor + 1] & 0xFF) << 8);
      if (charCount < 0 || cursor + 2 + charCount * 2 > payload.length) {
        return -1;
      }
      cursor += 2 + charCount * 2;
    }
    return cursor;
  }

  /** 提取 {@code CreateNpc} 首部第一个宽字符串作为 NPC 模板 ID。 */
  public static String npcIdOf(byte[] payload) {
    if (payload != null && payload.length >= 2) {
      int charCount = (payload[0] & 0xFF) | ((payload[1] & 0xFF) << 8);
      if (charCount > 0 && 2 + charCount * 2 <= payload.length) {
        return new String(payload, 2, charCount * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
      }
    }
    return "";
  }

  /** 读取离线无表探针回退用的 NPC 基础血量二元组 {@code [currentHp, maxHp]}。 */
  public static double[] npcHp(String npcId) {
    long resolvedHp = WaveSpawner.hpOf(npcId);
    if (resolvedHp <= 0L) {
      resolvedHp = 270L;
    }
    return new double[]{(double) resolvedHp, (double) resolvedHp};
  }

  /** 构造血量变更结果帧（0xE776 {@code ChangeHpResult}）。 */
  public static byte[] buildChangeHpResult(
      int targetSerial,
      double remainingHp,
      boolean isHit,
      boolean showUi,
      int attackerSerial) {
    PacketWriter writer = new PacketWriter();
    writer.u32((long) targetSerial & 0xFFFFFFFFL);
    if (HP_AS_INT) {
      writer.u64(remainingHp > 0.0 ? Math.max(1L, (long) remainingHp) : 0L);
    } else {
      writer.f64(remainingHp);
    }
    writer.u8(isHit ? 1 : 0);
    writer.u8(showUi ? 1 : 0);
    writer.u32((long) attackerSerial & 0xFFFFFFFFL);
    if (attackerSerial != 0) {
      writer.u32(CHANGE_HP_INFO_HASH < 0L ? 0L : CHANGE_HP_INFO_HASH);
    }
    return writer.toByteArray();
  }

  /** 构造带 3 字节上行尾部的销毁 Actor 请求帧（用于探针与测试构造）。 */
  public static byte[] buildDestroyActorsFrame(int... actorSerials) {
    int count = actorSerials == null ? 0 : actorSerials.length;
    PacketWriter writer = new PacketWriter();
    writer.u16(HASH16_SERIALS);
    writer.u16(CONTAINER_TYPE_HASH);
    writer.u32((long) count);
    for (int index = 0; index < count; index++) {
      writer.u32((long) actorSerials[index] & 0xFFFFFFFFL);
    }
    writer.u16(HASH16_LAST_ATTACKED);
    writer.u16(CONTAINER_TYPE_HASH);
    writer.u32(0L);
    writer.u8(0).u8(0).u8(0);
    return writer.toByteArray();
  }

  /** 根据客户端上行 {@code DestroyActors}（0x8C56）构造确认应答帧（0xF7C0）。 */
  public static byte[] buildDestroyActorsReply(byte[] requestBody) {
    if (requestBody == null || requestBody.length < 12) {
      return null;
    }
    int declaredCount = readU32(requestBody, 4);
    int maxSlots = (requestBody.length - 8 - 8 - 3) / 4;
    int resolvedCount = Math.min(declaredCount, Math.max(0, maxSlots));
    PacketWriter writer = new PacketWriter();
    writer.u16(HASH16_SERIALS);
    writer.u16(CONTAINER_TYPE_HASH);
    writer.u32((long) resolvedCount);
    StringBuilder serialSummary = new StringBuilder();
    for (int index = 0; index < resolvedCount; index++) {
      int actorSerial = readU32(requestBody, 8 + index * 4);
      writer.u32((long) actorSerial & 0xFFFFFFFFL);
      if (index > 0) {
        serialSummary.append(',');
      }
      serialSummary.append(actorSerial);
    }
    writer.u16(HASH16_LAST_ATTACKED);
    writer.u16(CONTAINER_TYPE_HASH);
    writer.u32(0L);
    log.info("[combat] ★0x8C56 DestroyActors count={} serials=[{}] ⇒ 回 0xF7C0 确认（带字段标签）", resolvedCount, serialSummary);
    return writer.toByteArray();
  }

  /** 构造合并剩余存活小怪序列号的 {@code DestroyActors} 确认应答帧（领主结算清场用）。 */
  public static byte[] buildDestroyActorsReply(byte[] requestBody, int[] extraSerials) {
    byte[] baseReply = buildDestroyActorsReply(requestBody);
    if (baseReply == null || extraSerials == null || extraSerials.length == 0) {
      return baseReply;
    }
    int baseCount = readU32(baseReply, 4);
    Set<Integer> mergedSerials = new LinkedHashSet<>();
    for (int index = 0; index < baseCount; index++) {
      mergedSerials.add(readU32(baseReply, 8 + index * 4));
    }
    for (int extraSerial : extraSerials) {
      mergedSerials.add(extraSerial);
    }
    if (mergedSerials.size() == baseCount) {
      return baseReply;
    }
    PacketWriter writer = new PacketWriter();
    writer.u16(HASH16_SERIALS);
    writer.u16(CONTAINER_TYPE_HASH);
    writer.u32((long) mergedSerials.size());
    StringBuilder serialSummary = new StringBuilder();
    for (Integer serial : mergedSerials) {
      writer.u32((long) serial & 0xFFFFFFFFL);
      if (serialSummary.length() > 0) {
        serialSummary.append(',');
      }
      serialSummary.append(serial);
    }
    writer.u16(HASH16_LAST_ATTACKED);
    writer.u16(CONTAINER_TYPE_HASH);
    writer.u32(0L);
    log.info("[combat] ★0xF7C0 应答并入剩余小怪 ⇒ 合计销毁 {} 只：[{}]", mergedSerials.size(), serialSummary);
    return writer.toByteArray();
  }

  /** 计算已清场扇区重入时剔除基础刷怪帧（63236）后的帧范围描述符。 */
  public static int[] sectorTailWithoutSpawn(int spawnStart, int spawnEnd, int tailStart, int tailEnd) {
    int firstKept = -1;
    int lastKept = -1;
    for (int scheduleIdx = spawnStart; scheduleIdx <= spawnEnd; scheduleIdx++) {
      int opcode = ServerFrameCatalog.opcodeAt(scheduleIdx);
      if (opcode >= 0 && opcode != 63236) {
        if (firstKept < 0) {
          firstKept = scheduleIdx;
        }
        lastKept = scheduleIdx;
      }
    }
    int resolvedStart = firstKept < 0 ? 1 : firstKept;
    int resolvedEnd = firstKept < 0 ? 0 : lastKept;
    log.info(
        "[combat] 已清扇区重入：spawn 段 #{}-#{} 剔除刷怪帧后保留 #{}-#{}，tail #{}-#{}",
        spawnStart, spawnEnd, resolvedStart, resolvedEnd, tailStart, tailEnd);
    return new int[]{resolvedStart, resolvedEnd, tailStart, tailEnd, 0, -1};
  }

  /** 构造扇区清场通知帧（0x3D5E {@code SectorClear}）。 */
  public static byte[] buildSectorClear(int playerSerial, String sectorMovieOrId, boolean playMovie) {
    PacketWriter writer = new PacketWriter();
    writer.u32((long) playerSerial & 0xFFFFFFFFL);
    String normalized = sectorMovieOrId == null ? "" : sectorMovieOrId;
    if (normalized.indexOf(0) < 0 && normalized.length() <= 65534) {
      writer.bytes(RoleListBuilder.wstr(normalized));
      writer.u8(playMovie ? 1 : 0);
      return writer.toByteArray();
    }
    throw new IllegalArgumentException("Invalid sector movie path");
  }

  /** 构造开启扇区传送门帧（0x43D1 {@code EnableWarpGate}）。 */
  public static byte[] buildEnableWarpGate(int gateState) {
    PacketWriter writer = new PacketWriter();
    writer.u32((long) gateState & 0xFFFFFFFFL);
    return writer.toByteArray();
  }

  /** 构造默认零朝向的切图加载完成帧（0x7B86 {@code ChangeSectorLoadEnd}）。 */
  public static byte[] buildChangeSectorLoadEnd(int playerSerial, float posX, float posY, float posZ) {
    return buildChangeSectorLoadEnd(playerSerial, posX, posY, posZ, 0.0F, 0.0F, 0.0F);
  }

  /** 构造带完整坐标与朝向向量的切图加载完成帧（0x7B86 {@code ChangeSectorLoadEnd}）。 */
  public static byte[] buildChangeSectorLoadEnd(
      int playerSerial, float posX, float posY, float posZ, float dirX, float dirY, float dirZ) {
    PacketWriter writer = new PacketWriter();
    writer.u32((long) playerSerial & 0xFFFFFFFFL);
    writer.f32(posX);
    writer.f32(posY);
    writer.f32(posZ);
    writer.f32(dirX);
    writer.f32(dirY);
    writer.f32(dirZ);
    return writer.toByteArray();
  }

  /** 构造基础刷怪点怪物生成帧（0xF704 {@code CreatePopInfoNpc}）。 */
  public static byte[] buildCreatePopInfoNpc(
      int registryIndex, int actorSerial, int stageMasterSerial, long currentHp, long maxHp) {
    return NpcSpawnCodec.encode(
        new NpcSpawnCodec.CreatePopInfoNpc(
            registryIndex,
            actorSerial,
            stageMasterSerial,
            ThreadLocalRandom.current().nextInt(),
            -1,
            maxHp,
            currentHp,
            null,
            NpcSpawnCodec.Buffs.empty(),
            Map.of()));
  }
}
