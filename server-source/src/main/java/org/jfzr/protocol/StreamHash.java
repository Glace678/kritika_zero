/*
 * 【模块职责】集中声明三种原生流类型及其启动自检。
 * 【上游入口与下游输出】GameContext 调用 selfCheck，诊断表区分 NetStream、压缩流和附加头。
 * 【线程模型与不变量】纯值转换；未知类型只给诊断名称，不把它登记为合法流。
 * 【安全修改指南（供人类与轻量 AI 阅读）】更新编号须与 FrameCodec 对照并跑 Phase4TransportRegression。
 */
package org.jfzr.protocol;

public final class StreamHash {
  public static final int NETSTREAM = 21984;
  public static final int COMPRESSED = 29662;
  public static final int ADDITIONAL_HEADER = 64682;

  private StreamHash() {}

  public static String name(int nameIndex) {
    return switch (nameIndex) {
      case 21984 -> "NetStream";
      case 29662 -> "CompressedNetStream";
      case 64682 -> "AdditionalHeaderNetStream";
      default -> "0x" + Integer.toHexString(nameIndex);
    };
  }

  public static boolean selfCheck() {
    return OpcodeHash.hash16("NetStream") == 21984
        && OpcodeHash.hash16("CompressedNetStream") == 29662
        && OpcodeHash.hash16("AdditionalHeaderNetStream") == 64682;
  }
}
