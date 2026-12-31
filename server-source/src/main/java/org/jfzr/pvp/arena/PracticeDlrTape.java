// 【模块职责】将自有训练时间轴打包为 DLR1 回放字节与匿名双席轨迹。
// 【上游入口与下游输出】时间轴的已留存帧经 capture 生成有界热身段、校验码、走位和生命轨迹。
// 【线程模型与不变量】由练习房所有者读取一致快照；CRC 只检错，轨迹不含真实角色。
// 【安全修改指南】调整布局需保持小端字段偏移及旧 DLR1 回放读写相容。
package org.jfzr.pvp.arena;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.CRC32;

// DLR1 检错供已知本机来源使用，不是认证。投影只含匿名合成两席的走位和血量，不写真实角色。
public record PracticeDlrTape(int first, int last, byte[] dlr, byte[] projection) {
  public static final int TRACK_BYTES = 40;

  public PracticeDlrTape {
    if (first < 0 || last < first) {
      throw new IllegalArgumentException("invalid ghost frame range");
    }
    long span = (long) last - first + 1L;
    if (span > PracticeTimebox.DISPLAY) {
      throw new IllegalArgumentException("ghost frame range exceeds display limit");
    }
    if (dlr == null || dlr.length == 0) {
      throw new IllegalArgumentException("ghost dlr payload required");
    }
    if (projection == null || projection.length != span * TRACK_BYTES) {
      throw new IllegalArgumentException("ghost projection length mismatch");
    }
    dlr = dlr.clone();
    projection = projection.clone();
  }

  @Override
  public byte[] dlr() {
    return dlr.clone();
  }

  @Override
  public byte[] projection() {
    return projection.clone();
  }

  static PracticeDlrTape capture(PracticeTimebox room, int frames) {
    var p = PracticeDlrPlan.forWindow(room.tick(), frames);
    if (p.base() < room.oldest()) {
      throw new IllegalArgumentException("DLR1 warm-up not retained");
    }
    byte[] bytes = new byte[p.bytes()];
    var out = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    out.putInt(0x31524c44).putInt(p.bytes()).putInt(p.end()).putInt(p.count());
    out.putInt(p.base()).putInt(p.history()).putInt(p.warm()).putInt(0);
    for (int i = 0; i < p.history(); i++) {
      room.snapshot(p.base() + i, bytes, out.position());
      out.position(out.position() + DuelTimeline.BYTES);
    }
    var crc = new CRC32();
    byte[] state = new byte[DuelTimeline.BYTES];
    var track = ByteBuffer.allocate(frames * TRACK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    int first = p.end() - frames + 1;
    for (int t = p.base() + p.history(); t <= p.end(); t++) {
      DuelFrame row = room.row(t);
      row.write(state, 0);
      crc.reset();
      crc.update(state);
      out.putInt(row.left.state[DuelFrame.WORD]).putInt(row.right.state[DuelFrame.WORD]);
      out.putInt((int) crc.getValue()).putLong(room.elapsed(t));
      if (t >= first) {
        project(track, row);
      }
    }
    crc.reset();
    crc.update(bytes, 0, 28);
    crc.update(bytes, 32, bytes.length - 32);
    out.putInt(28, (int) crc.getValue());
    return new PracticeDlrTape(first, p.end(), bytes, track.array());
  }

  private static void project(ByteBuffer buffer, DuelFrame row) {
    buffer
        .putDouble(row.left.x)
        .putDouble(row.left.z)
        .putDouble(row.right.x)
        .putDouble(row.right.z);
    buffer.putInt(row.left.state[DuelFrame.HP]).putInt(row.right.state[DuelFrame.HP]);
  }

  public double[] at(int index) {
    if (index < 0 || index > (long) last - first) {
      throw new IllegalArgumentException("ghost frame outside its own recording");
    }
    var p =
        ByteBuffer.wrap(projection, index * TRACK_BYTES, TRACK_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
    return new double[] {
      p.getDouble(), p.getDouble(), p.getDouble(), p.getDouble(), p.getInt(), p.getInt()
    };
  }
}
