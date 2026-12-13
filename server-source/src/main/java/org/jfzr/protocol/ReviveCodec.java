package org.jfzr.protocol;

/** Layout in the supplied dated Windows client. User and the trailing date are success-only. */
public final class ReviveCodec {
  public static final int REQUEST = 0xBF61, RESULT = 0x4B14, PLAYER_DEAD = 0xA00E;

  private ReviveCodec() {}

  public record Request(String target, boolean instant, boolean event, boolean worldBoss) {}

  public static Request read(byte[] payload) {
    if (payload == null || payload.length < 7) {
      return null;
    }

    int n = (payload[0] & 255) | ((payload[1] & 255) << 8), end = 2 + 2 * n;
    if (n < 1
        || n > 65
        || end + 3 > payload.length
        || (payload.length != end + 3 && payload.length != end + 6)
        || payload[end - 1] != 0
        || payload[end - 2] != 0) {
      return null;
    }

    String name = new String(payload, 2, 2 * (n - 1), java.nio.charset.StandardCharsets.UTF_16LE);
    if (name.isBlank() || name.indexOf(0) >= 0) {
      return null;
    }

    for (int i = end; i < end + 3; i++) {
      if (payload[i] != 0 && payload[i] != 1) {
        return null;
      }
    }

    return new Request(name, payload[end] != 0, payload[end + 1] != 0, payload[end + 2] != 0);
  }

  public static byte[] success(String target, String user, int remaining) {
    if (target == null || user == null || remaining < 0) {
      throw new IllegalArgumentException("invalid successful revive state");
    }

    return new PacketWriter()
        .u32(0)
        .bytes(RoleListBuilder.wstr(target))
        .f32(0)
        .bytes(RoleListBuilder.wstr(user))
        .u32(remaining)
        .fieldTag("BlockExpiration")
        .u16(30425)
        .u64(0)
        .toByteArray();
  }

  public static byte[] dead(int serial) {
    return new PacketWriter().u32(Integer.toUnsignedLong(serial)).toByteArray();
  }
}
