/*
 * 【模块职责】编码关卡许可、变更和拒绝结果。
 * 【上游入口与下游输出】StageLicenseSync 输出 0x0BF8、0x53F6、0x907E，DungeonEntry 拒绝走 0x050D。
 * 【线程模型与不变量】只读许可快照，不自行授予权限；许可 OID 保留 64 位。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改结构时对照 StageLicenseSync，跑 zenith_native_journey.py 的进出链。
 */
package org.jfzr.protocol;

import java.util.List;
import org.jfzr.data.dao.StageLicenseDao;

public final class StageLicenseCodec {
  public static final int PARTIAL = 3064;
  public static final int SET = 21494;
  public static final int START = 36249;
  public static final int FAILED = 1293;
  public static final int CHANGED = 36990;
  public static final int INVALID_LICENSE = 9;
  public static final int BLOCK_STAGE = 15;

  private StageLicenseCodec() {}

  public static byte[] licenses(List<StageLicenseDao.License> licenseList) {
    PacketWriter packetWriter =
        new PacketWriter().fieldTag("Licenses").u16(52878).u32((long) licenseList.size());

    for (int index = 0; index < licenseList.size(); index++) {
      StageLicenseDao.License license = (StageLicenseDao.License) licenseList.get(index);
      packetWriter
          .bytes(RoleListBuilder.wstr(license.stageId()))
          .fieldTag("item_second_" + index)
          .u16(63039)
          .bytes(RoleListBuilder.wstr(license.difficulty()))
          .u64(license.oid())
          .u32((long) license.type());
    }

    return packetWriter.toByteArray();
  }

  public static byte[] partial(
      String partialKey, String inputPartialKey, List<StageLicenseDao.License> licenseList) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(partialKey))
        .bytes(RoleListBuilder.wstr(inputPartialKey))
        .bytes(licenses(licenseList))
        .toByteArray();
  }

  public static byte[] changed(StageLicenseDao.License license) {
    return new PacketWriter()
        .u32((long) ItemHash.of(license.stageId()))
        .u32((long) license.wire())
        .u32((long) license.type())
        .u8(0)
        .toByteArray();
  }

  public static byte[] failure(String failureKey, int failureIndex) {
    return new PacketWriter()
        .fieldTag("PlayerIds")
        .u16(14652)
        .u32(1L)
        .bytes(RoleListBuilder.wstr(failureKey))
        .fieldTag("BlockExpiration")
        .u16(30425)
        .u64(0L)
        .u32((long) failureIndex)
        .toByteArray();
  }

  public static byte[] start(byte[] payload, String startKey, int startIndex, int inputStartIndex) {
    PacketReader packetReader = new PacketReader(payload);
    packetReader.u32();
    QuestCodec.readString(packetReader);
    int position = packetReader.position();
    if (payload.length < position + 8) {
      throw new IllegalArgumentException("Short StartStage template");
    } else {
      byte[] clone = (byte[]) payload.clone();
      put32(clone, 0, ItemHash.of(startKey));
      put32(clone, position, startIndex);
      int number = position + 20;
      if (clone.length >= number + 4) {
        put32(clone, number, inputStartIndex);
      }

      return clone;
    }
  }

  public static byte[] start(byte[] payload, String startKey, int startIndex) {
    return start(payload, startKey, startIndex, -1);
  }

  private static void put32(byte[] payload, int put32Index, int inputPut32Index) {
    for (int index = 0; index < 4; index++) {
      payload[put32Index + index] = (byte) (inputPut32Index >>> index * 8);
    }
  }
}
