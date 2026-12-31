// Shared daily-reward fixtures: ordinary claim frames, isolated wallet checks, and cleanup.
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class DailyRewardFixture {
  private DailyRewardFixture() {}

  public static Packet buildClaimPacket(int missionType, List<String> ids) {
    var writer = new PacketWriter().u32(missionType).fieldTag("CompleteIds").u16(14652).u32(ids.size());
    for (String id : ids) {
      writer.bytes(RoleListBuilder.wstr(id));
    }
    return checkedEnvelope(0xD3DA, writer.toByteArray());
  }

  public static Packet checkedEnvelope(int opcode, byte[] payload) {
    var body = ByteBuffer.allocate(payload.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    body.put(payload).put((byte) 40);
    int length = FrameCodec.HEADER_LEN + body.capacity();
    var input = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    input.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    input.put(body.array(), 0, body.position());
    int check = 0;
    for (byte data : input.array()) {
      check ^= (data & 255) << 8;
      for (int i = 0; i < 8; i++) {
        check = ((check << 1) ^ ((check & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    body.put((byte) (check >>> 8)).put((byte) check);
    return new Packet(opcode, body.array());
  }

  public static List<Packet> drain(EmbeddedChannel channel) {
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        byte[] body = new byte[length - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  public static Packet findPacket(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElse(null);
  }

  public static long readGold(Database db, long owner) throws Exception {
    try (var conn = db.open(); var st = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      st.setLong(1, owner);
      try (var rs = st.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  public static long itemCount(Database db, long owner, String itemId) throws Exception {
    try (var conn = db.open()) {
      return RewardInventory.count(conn, owner, itemId);
    }
  }

  public static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  public static void expect(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Failed assertion: " + label);
    }
  }

  public static void removeDir(Path dir) throws IOException {
    try (var walk = Files.walk(dir)) {
      for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
