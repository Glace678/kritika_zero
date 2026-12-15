/*
 * 【模块职责】编码带 StageName 与 Difficulty 标签的历史进关回复体。
 * 【上游入口与下游输出】独立辅助当前未见生产调用；当前正式入口由 StageBusinessFrames 组帧。
 * 【线程模型与不变量】只编码两个输入字段，不校验或授予关卡许可。
 * 【安全修改指南（供人类与轻量 AI 阅读）】若复用先核对 StageBusinessFrames 和原生标签，再跑 zenith_native_journey.py。
 */
package org.jfzr.protocol;

public final class StartStageResponseBuilder {
  private StartStageResponseBuilder() {}

  public static byte[] build(String buildKey, int buildIndex) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.fieldTag("StageName");
    packetWriter.bytes(RoleListBuilder.wstr(buildKey == null ? "" : buildKey));
    packetWriter.fieldTag("Difficulty");
    packetWriter.u32((long) buildIndex);
    return packetWriter.toByteArray();
  }
}
