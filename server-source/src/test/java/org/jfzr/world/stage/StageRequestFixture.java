/*
 * 【模块职责】给隔离关卡回归生成含应用层校验尾的本地测试请求，禁止依赖旧 AA55 测试开关。
 * 【上游入口与下游输出】嵌入式测试提供已知 opcode 与合成参数；生产 NativeRequestEnvelope 再校验一次。
 * 【线程模型与不变量】临时字节数组不共享，不读存档或凭据；仅执行测试，不连外部服务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】校验变化应同步增加损坏尾部、非法长度与状态未变化的断言。
 */
package org.jfzr.world.stage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;

final class StageRequestFixture {
  private StageRequestFixture() {}

  static Packet gate(String name) {
    var payload = ByteBuffer.allocate(4 + 2 * name.length()).order(ByteOrder.LITTLE_ENDIAN);
    payload.putShort((short) (name.length() + 1));
    name.chars().forEach(unit -> payload.putShort((short) unit));
    payload.putShort((short) 0);
    return checked(0xD753, payload.array());
  }

  static Packet checked(int opcode, byte[] fields) {
    if (Boolean.getBoolean("jfzr.test.legacyUplinks")) {
      throw new IllegalStateException("Stage regression requires native checksums");
    }
    var wire = ByteBuffer.allocate(fields.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    wire.put(fields).put((byte) 40);
    int length = FrameCodec.HEADER_LEN + wire.capacity();
    var prefix = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    prefix.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    prefix.put(wire.array(), 0, wire.position());
    int checksum = 0;
    for (byte input : prefix.array()) {
      checksum ^= (input & 255) << 8;
      for (int bit = 0; bit < 8; bit++) {
        int polynomial = (checksum & 32768) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ polynomial) & 65535;
      }
    }
    wire.put((byte) (checksum >>> 8)).put((byte) checksum);
    return new Packet(opcode, wire.array());
  }
}
