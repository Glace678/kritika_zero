package org.jfzr.protocol;

public final class FramePrivacy {
  private FramePrivacy() {}
  public static boolean sensitive(int op) { return op == 28971 || op == 22454 || op == 28780 || op == 46725; }
  public static String preview(int op, byte[] data) {
    if (sensitive(op)) return "[redacted]";
    if (!Boolean.getBoolean("jfzr.diagnostics.frames")) return "[disabled]";
    return org.jfzr.util.Hex.toHex(data,0,Math.min(data.length,96));
  }
}
