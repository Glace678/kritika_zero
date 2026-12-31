// 【模块职责】严格解码并校验 0x78A0 装备显隐上行包，拒绝同包重复 selector 与越界参数。
// 【上游入口与下游输出】L015VisibilityCommitPipeline 调用 decode；依赖 NativeRequestEnvelope 与 PacketReader。
// 【线程模型与不变量】无状态纯函数解码；同包重复 selector、非 0/1 布尔值或超出 0..31 均抛出 IllegalArgumentException。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展允许位域时须同步核对 p4_hidden_equipment 约束并运行 L015VisibilityGuardTest。

package org.jfzr.expansion.l015;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

/**
 * Strict decoder for ShowHideEquipments (0x78A0). Aligns duplicate-key rejection with
 * PlayerEquipInfoBuilder (0x3F91) so duplicate selectors in one packet are never silently
 * overwritten.
 */
public final class L015StrictVisibilityValidator {
  public static final int OPCODE_SHOW_HIDE_EQUIPMENTS = 0x78A0;
  public static final int MAP_TAG = 0xCE8EC044;
  public static final int MAX_SELECTOR = 31;
  private static final int MIN_PAYLOAD_BYTES = 13;
  private static final int MAX_PAYLOAD_BYTES = 8 + 32 * 5;
  private static final int ENTRY_BYTES = 5;

  private L015StrictVisibilityValidator() {}

  public static Map<Integer, Boolean> decode(Packet packet) {
    if (packet == null || packet.opcode() != OPCODE_SHOW_HIDE_EQUIPMENTS) {
      throw new IllegalArgumentException("Wrong preference message");
    }
    byte[] payload = NativeRequestEnvelope.payload(packet, MIN_PAYLOAD_BYTES, MAX_PAYLOAD_BYTES);
    PacketReader reader = new PacketReader(payload);
    if (reader.u32() != Integer.toUnsignedLong(MAP_TAG)) {
      throw new IllegalArgumentException("Unverified equipment preference selector");
    }
    long count = reader.u32();
    if (count < 1L || count > 32L || count * ENTRY_BYTES != reader.remaining()) {
      throw new IllegalArgumentException("Unverified equipment preference selector");
    }
    Map<Integer, Boolean> entries = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      long selector = reader.u32();
      int visible = reader.u8();
      if (selector > MAX_SELECTOR || visible > 1) {
        throw new IllegalArgumentException("Invalid equipment visibility entry");
      }
      int key = (int) selector;
      if (entries.put(key, visible == 1) != null) {
        throw new IllegalArgumentException("Duplicate equipment visibility selector: " + key);
      }
    }
    return Collections.unmodifiableMap(entries);
  }
}
