/*
 * 【模块职责】读取装备显示开关上行的选择项及布尔值。
 * 【上游入口与下游输出】P4FeatureRouter 处理 0x78A0，校验后才交 WearPreferences 保存。
 * 【线程模型与不变量】仅解析，不改装备；限定选择器范围并先检查原生请求尾。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增选项先验实际标签，再跑 Phase8PlayabilityRegression。
 */
package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reader for the native ShowHideEquipments (0x78A0) map<int32, bool>. JFZR.exe
 * (UserOptionSystem::SelectPlayer @ 0x00ba0ff0) sends selector 0 (disable_weapon_invillage) and
 * selector 16 (disable_fishingrod), with 1 or more entries.
 */
public final class EquipmentVisibilityUplink {
  private static final int MAP_TAG = 0xce8ec044;
  private static final int MAX_SELECTOR = 31;

  private EquipmentVisibilityUplink() {}

  public static Map<Integer, Boolean> decode(Packet packet) {
    if (packet.opcode() != 0x78a0) {
      throw new IllegalArgumentException("Wrong preference message");
    }

    var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 13, 8 + 32 * 5));
    if (reader.u32() != Integer.toUnsignedLong(MAP_TAG)) {
      throw new IllegalArgumentException("Unverified equipment preference selector");
    }
    long count = reader.u32();
    if (count < 1 || count > 32 || count * 5 != reader.remaining()) {
      throw new IllegalArgumentException("Unverified equipment preference selector");
    }
    Map<Integer, Boolean> entries = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      long selector = reader.u32();
      int visible = reader.u8();
      if (selector > MAX_SELECTOR || visible > 1) {
        throw new IllegalArgumentException("Invalid equipment visibility entry");
      }
      entries.put((int) selector, visible == 1);
    }
    return Map.copyOf(entries);
  }
}
