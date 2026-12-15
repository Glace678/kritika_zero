/*
 * 【模块职责】校验 0x59CB 双下标与可选布尔位；按原生下行字段区分 0xF8EC 和 0x211C。
 * 【上游入口与下游输出】GameHandler 委派 StageWaveRuntime；返回扇区组号、子项号和失败时的已发轮数。
 * 【线程模型与不变量】无缓存；附加布尔位语义未证，不可作为任务或击杀授权；历史八字节请求只含两个下标。
 * 【安全修改指南（供人类与轻量 AI 阅读）】对照 StageSystem 字段顺序，不可把 InfoIndex 写成完成标志。
 */
package org.jfzr.world.stage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.world.stage.StageGraph.Key;

public final class StageWaveProtocol {
  private StageWaveProtocol() {}

  public static Key request(Packet packet) {
    if (packet == null || packet.opcode() != 0x59CB || packet.body() == null) {
      return null;
    }
    try {
      return fields(NativeRequestEnvelope.payload(packet, 8, 9));
    } catch (IllegalArgumentException malformed) {
      return null;
    }
  }

  static Key fields(byte[] body) {
    if (body.length != 8 && body.length != 9) {
      return null;
    }
    var bytes = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    int group = bytes.getInt();
    int info = bytes.getInt();
    if (group < 0 || info < 0 || (bytes.hasRemaining() && Byte.toUnsignedInt(bytes.get()) > 1)) {
      return null;
    }
    return new Key(group, info);
  }

  public static Packet success(Key key) {
    var body = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
    return new Packet(0xF8EC, body.putInt(key.group()).putInt(key.info()).array());
  }

  public static Packet failure(Key key, int completed) {
    var body = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
    return new Packet(0x211C, body.putInt(key.group()).putInt(key.info()).putInt(completed).array());
  }
}
