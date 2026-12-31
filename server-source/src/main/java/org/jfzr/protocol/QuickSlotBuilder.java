/* 【模块职责】组装技能和物品快捷槽的原生表示。
 * 【上游入口与下游输出】SkillActions、SkillResetSync 复用编码，区分 SKILL 和 ITEM。
 * 【线程模型与不变量】只编码当前绑定；不能把清空快捷槽视作卸装或删除包内物品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改槽类型后跑 p4_feature_completion_e2e.py 的快捷槽和重登。
 */

package org.jfzr.protocol;

public final class QuickSlotBuilder {
  private static final int TAG_ENTRY = 1418910766;
  public static final String TYPE_SKILL = "SKILL";
  public static final String TYPE_ITEM = "ITEM";
  private QuickSlotBuilder() {}

  public static byte[] build(int slot, String type, String command) {
    if (slot < 1 || type == null || type.isEmpty()) {
      return null;
    }
    var wire = new PacketWriter().u32(slot).u32(TAG_ENTRY);
    LoginProtocolCodec.wide(wire, type);
    LoginProtocolCodec.wide(wire, command == null ? "" : command);
    return wire.u16(0).toByteArray();
  }
}
