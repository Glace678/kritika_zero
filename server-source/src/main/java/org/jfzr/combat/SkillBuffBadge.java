// 【模块职责】把已验证且已付费的单人自身祝福编码成一对原生添加与解除事件。
// 【上游入口与下游输出】SkillBlessings 驱动计时，P12BinaryWireCodec 按双向结构写出状态图标。
// 【线程模型与不变量】房间锁内创建，序号取自房间分配器。属性由服务器模型给出，非 UI 或客户端声明。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖本体施法、固定一级且不绑定投射物的已核实规则。
package org.jfzr.combat;

import java.util.Map;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

record SkillBuffBadge(int serial, int player, int hash, float seconds, int seed) {
  private static final int ADD = 0xBB4E;
  private static final int DETACH = 0x77F7;
  private static final int FIXED_LEVEL = 1;

  static SkillBuffBadge issue(int serial, int player, String run, SkillBlessingBook.Row rule) {
    int hash = ItemHash.of(rule.buff());
    // RandomSeed selects presentation only. Damage and the grant are independent of it.
    int seed = Integer.rotateLeft(ItemHash.of(run), 11) ^ serial ^ hash;
    return new SkillBuffBadge(serial, player, hash, (float) rule.seconds(), seed);
  }

  boolean describes(Packet packet) {
    if (packet.opcode() != ADD) {
      return false;
    }
    try {
      var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 30, 30));
      reader.u32(); // Client serial is neither an allocation nor proof of a cast.
      long self = Integer.toUnsignedLong(player);
      if (reader.u32() != self || reader.u32() != self || reader.u32() != self) {
        return false;
      }
      long reported = reader.u32();
      int level = reader.u16();
      float duration = Float.intBitsToFloat((int) reader.u32());
      reader.u32(); // The authoritative badge has its own seed.
      return reported == Integer.toUnsignedLong(hash) && level == FIXED_LEVEL && duration == seconds;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  Packet attach(long remainingNanos) {
    float remaining = Math.min(seconds, (float) (remainingNanos * 1e-9));
    if (!(remaining > 0)) {
      throw new IllegalArgumentException("Expired visual effect");
    }
    return P12BinaryWireCodec.encodeS2c(ADD, Map.of(
        "Serial", serial, "TargetSerial", player, "CasterSerial", player, "CasterOwnerSerial", player,
        "Hash", hash, "Level", FIXED_LEVEL, "Duration", remaining, "RandomSeed", seed));
  }

  Packet detach() {
    return P12BinaryWireCodec.encodeS2c(DETACH, Map.of(
        "TargetSerial", player, "BuffSerial", serial, "ProjectileSerialBound", 0));
  }
}
