package org.jfzr.protocol;

public final class FramePrivacy {
  private FramePrivacy() {}

  public static boolean sensitive(int op) {
    return switch (op) {
      case 28971, 22454, 28780, 46725, 0x80ea, 0xf969, 0x0867, 0x9ccc, 0xcb66, 0x3096, 0x28f6 ->
          true;
      default -> false;
    };
  }

  public static String preview(int op, byte[] data) {
    if (sensitive(op)) {
      return "[redacted]";
    }

    if (!Boolean.getBoolean("jfzr.diagnostics.frames")) {
      return "[disabled]";
    }

    return org.jfzr.util.Hex.toHex(data, 0, Math.min(data.length, 96));
  }
}
