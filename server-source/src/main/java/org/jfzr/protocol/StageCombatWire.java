// 【模块职责】保持伤害、退场、开门与区块转场的原版二进制布局。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageCombatWire {
  /** Read once when the room class starts, not on the first hit or UI repaint. */
  record Output(boolean enabled, boolean showUi, HpFormat health, boolean projectileHit) {
    static Output configured() {
      return new Output(
          !"false".equalsIgnoreCase(System.getProperty("jfzr.combat", "true")),
          !"false".equalsIgnoreCase(System.getProperty("jfzr.combatShowUi", "true")),
          HpFormat.configured(),
          Boolean.parseBoolean(System.getProperty("jfzr.combat.emitProjectileHit", "true")));
    }
  }

  record HpFormat(long infoHash, boolean integer) {
    static HpFormat configured() {
      long infoHash = Long.parseLong(System.getProperty("jfzr.combatChangeHpInfoHash", "-1"));
      boolean integer = "i64".equalsIgnoreCase(System.getProperty("jfzr.combatHpEncoding", "i64"));
      return new HpFormat(infoHash, integer);
    }
  }

  static String baseNpc(String inputNpcId, int inputSerial) {
    if (inputNpcId != null && inputSerial >= 0) {
      List entries = NpcClassifier.basePopInfos(inputNpcId);
      return inputSerial < entries.size() ? (String) entries.get(inputSerial) : null;
    } else {
      return null;
    }
  }

  static int skipFourWstr(byte[] payload) {
    int offset = 0;

    for (int fieldIndex = 0; fieldIndex < 4; fieldIndex++) {
      if (offset + 2 > payload.length) {
        return -1;
      }

      int utf16Length = payload[offset] & 255 | (payload[offset + 1] & 255) << 8;
      if (utf16Length < 0 || offset + 2 + utf16Length * 2 > payload.length) {
        return -1;
      }

      offset += 2 + utf16Length * 2;
    }

    return offset;
  }

  static String npcIdOf(byte[] payload) {
    if (payload != null && payload.length >= 2) {
      int nameLength = payload[0] & 255 | (payload[1] & 255) << 8;
      return nameLength > 0 && 2 + nameLength * 2 <= payload.length
          ? new String(payload, 2, nameLength * 2, StandardCharsets.UTF_16LE).replace("\u0000", "")
          : "";
    } else {
      return "";
    }
  }

  static float readF32(byte[] payload, int offset) {
    return Float.intBitsToFloat(readU32(payload, offset));
  }

  static double[] npcHp(String inputNpcId) {
    long hpOf = WaveSpawner.hpOf(inputNpcId);
    if (hpOf <= 0L) {
      return null;
    }

    return new double[] {(double) hpOf, (double) hpOf};
  }

  static byte[] buildChangeHpResult(
      int actorSerial, double health, boolean updateFlag, boolean showUi, int sourceSerial) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) actorSerial & 4294967295L);
    if (StageCombatState.OUTPUT.health().integer()) {
      // Integer clients must not see a death before the authoritative HP/death transition.
      packetWriter.u64(health > 0.0 ? Math.max(1L, (long) health) : 0L);
    } else {
      packetWriter.f64(health);
    }

    packetWriter.u8(updateFlag ? 1 : 0);
    packetWriter.u8(showUi ? 1 : 0);
    packetWriter.u32((long) sourceSerial & 4294967295L);
    if (sourceSerial != 0) {
      packetWriter.u32(StageCombatState.OUTPUT.health().infoHash() < 0L ? 0L : StageCombatState.OUTPUT.health().infoHash());
    }

    return packetWriter.toByteArray();
  }

  static long readU64(byte[] payload, int offset) {
    if (payload != null && offset + 8 <= payload.length) {
      long decodedValue = 0L;

      for (int byteIndex = 7; byteIndex >= 0; byteIndex--) {
        decodedValue = decodedValue << 8 | (long) payload[offset + byteIndex] & 255L;
      }

      return decodedValue;
    } else {
      return 0L;
    }
  }

  static int readU32Static(byte[] payload, int offset) {
    return readU32(payload, offset);
  }

  static int readI32(byte[] payload, int offset) {
    return payload != null && offset + 4 <= payload.length
        ? payload[offset] & 0xFF
            | (payload[offset + 1] & 0xFF) << 8
            | (payload[offset + 2] & 0xFF) << 16
            | payload[offset + 3] << 24
        : 0;
  }

  static int readU32(byte[] payload, int offset) {
    return payload != null && offset + 4 <= payload.length
        ? payload[offset] & 0xFF
            | (payload[offset + 1] & 0xFF) << 8
            | (payload[offset + 2] & 0xFF) << 16
            | (payload[offset + 3] & 0xFF) << 24
        : 0;
  }

  static int readU32FromBody(StageCombatState room, Session clientSession) {
    return room.playerSerial;
  }

  static byte[] buildDestroyActorsFrame(int... actorSerials) {
    int actorCount = actorSerials == null ? 0 : actorSerials.length;
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u16(9281);
    packetWriter.u16(14652);
    packetWriter.u32((long) actorCount);

    for (int actorIndex = 0; actorIndex < actorCount; actorIndex++) {
      packetWriter.u32((long) actorSerials[actorIndex] & 4294967295L);
    }

    packetWriter.u16(25058);
    packetWriter.u16(14652);
    packetWriter.u32(0L);
    packetWriter.u8(0).u8(0).u8(0);
    return packetWriter.toByteArray();
  }

  static byte[] buildDestroyActorsReply(byte[] payload) {
    if (payload != null && payload.length >= 12) {
      int declaredCount = readU32(payload, 4);
      int serialCount = (payload.length - 8 - 8 - 3) / 4;
      int destroyedCount = Math.min(declaredCount, Math.max(0, serialCount));
      PacketWriter packetWriter = new PacketWriter();
      packetWriter.u16(9281);
      packetWriter.u16(14652);
      packetWriter.u32((long) destroyedCount);
      StringBuilder destroyedSerials = new StringBuilder();

      for (int actorIndex = 0; actorIndex < destroyedCount; actorIndex++) {
        int destroyedSerial = readU32(payload, 8 + actorIndex * 4);
        packetWriter.u32((long) destroyedSerial & 4294967295L);
        if (actorIndex > 0) {
          destroyedSerials.append(',');
        }

        destroyedSerials.append(destroyedSerial);
      }

      packetWriter.u16(25058);
      packetWriter.u16(14652);
      packetWriter.u32(0L);
      log.info(
          "[combat] ★0x8C56 DestroyActors count={} serials=[{}] ⇒ 回 0xF7C0 确认（带字段标签）",
          destroyedCount,
          destroyedSerials);
      return packetWriter.toByteArray();
    } else {
      return null;
    }
  }

  static byte[] buildDestroyActorsReply(byte[] payload, int[] actorSerials) {
    byte[] destroyActorsReply = buildDestroyActorsReply(payload);
    if (destroyActorsReply != null && actorSerials != null && actorSerials.length != 0) {
      int u32 = readU32(destroyActorsReply, 4);
      LinkedHashSet members = new LinkedHashSet();

      for (int writeIndex = 0; writeIndex < u32; writeIndex++) {
        members.add(Integer.valueOf(readU32(destroyActorsReply, 8 + writeIndex * 4)));
      }

      for (int actorSerial : actorSerials) {
        members.add(Integer.valueOf(actorSerial));
      }

      if (members.size() == u32) {
        return destroyActorsReply;
      } else {
        PacketWriter packetWriter = new PacketWriter();
        packetWriter.u16(9281);
        packetWriter.u16(14652);
        packetWriter.u32((long) members.size());
        StringBuilder destroyedNames = new StringBuilder();

        for (Integer actorSerial : (java.lang.Iterable<Integer>) (java.lang.Iterable<?>) (members)) {
          packetWriter.u32((long) actorSerial.intValue() & 4294967295L);
          if (destroyedNames.length() > 0) {
            destroyedNames.append(',');
          }

          destroyedNames.append(actorSerial);
        }

        packetWriter.u16(25058);
        packetWriter.u16(14652);
        packetWriter.u32(0L);
        log.info("[combat] ★0xF7C0 应答并入剩余小怪 ⇒ 合计销毁 {} 只：[{}]", members.size(), destroyedNames);
        return packetWriter.toByteArray();
      }
    } else {
      return destroyActorsReply;
    }
  }

  static int[] sectorTailWithoutSpawn(
      int spawnStart, int spawnEnd, int tailStart, int tailEnd) {
    int firstRetained = -1;
    int lastRetained = -1;

    for (int frameIndex = spawnStart; frameIndex <= spawnEnd; frameIndex++) {
      int opcode = ServerFrameCatalog.opcodeAt(frameIndex);
      if (opcode >= 0 && opcode != 63236) {
        if (firstRetained < 0) {
          firstRetained = frameIndex;
        }

        lastRetained = frameIndex;
      }
    }

    int rangeStart = firstRetained < 0 ? 1 : firstRetained;
    int rangeEnd = firstRetained < 0 ? 0 : lastRetained;
    log.info(
        "[combat] 已清扇区重入：spawn 段 #{}-#{} 剔除刷怪帧后保留 #{}-#{}，tail #{}-#{}",
        new Object[] {spawnStart, spawnEnd, rangeStart, rangeEnd, tailStart, tailEnd});
    return new int[] {rangeStart, rangeEnd, tailStart, tailEnd, 0, -1};
  }

  static byte[] buildSectorClear(int actorSerial, String moviePath, boolean clearFlag) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) actorSerial & 4294967295L);
    String normalizedMoviePath = moviePath == null ? "" : moviePath;
    if (normalizedMoviePath.indexOf(0) < 0 && normalizedMoviePath.length() <= 65534) {
      packetWriter.bytes(RoleListBuilder.wstr(normalizedMoviePath));
      packetWriter.u8(clearFlag ? 1 : 0);
      return packetWriter.toByteArray();
    } else {
      throw new IllegalArgumentException("Invalid sector movie path");
    }
  }

  static byte[] buildEnableWarpGate(int warpGateSerial) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) warpGateSerial & 4294967295L);
    return packetWriter.toByteArray();
  }

  static byte[] buildChangeSectorLoadEnd(
      int actorSerial, float positionX, float positionY, float positionZ) {
    return buildChangeSectorLoadEnd(actorSerial, positionX, positionY, positionZ, 0.0F, 0.0F, 0.0F);
  }

  static byte[] buildChangeSectorLoadEnd(
      int actorSerial,
      float positionX,
      float positionY,
      float positionZ,
      float rotationX,
      float rotationY,
      float rotationZ) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) actorSerial & 4294967295L);
    packetWriter.f32(positionX);
    packetWriter.f32(positionY);
    packetWriter.f32(positionZ);
    packetWriter.f32(rotationX);
    packetWriter.f32(rotationY);
    packetWriter.f32(rotationZ);
    return packetWriter.toByteArray();
  }

  static byte[] buildCreatePopInfoNpc(
      int spawnIndex,
      int actorSerial,
      int stageMasterSerial,
      long currentHealth,
      long maximumHealth) {
    return NpcSpawnCodec.encode(
        new NpcSpawnCodec.CreatePopInfoNpc(
            spawnIndex,
            actorSerial,
            stageMasterSerial,
            ThreadLocalRandom.current().nextInt(),
            -1,
            maximumHealth,
            currentHealth,
            null,
            NpcSpawnCodec.Buffs.empty(),
            Map.of()));
  }
}
