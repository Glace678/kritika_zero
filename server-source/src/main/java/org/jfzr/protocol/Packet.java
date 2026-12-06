package org.jfzr.protocol;

public record Packet(int opcode, byte[] body) {
  public static final int UNKNOWN_OPCODE = -1;

  public int bodyLength() {
    return this.body == null ? 0 : this.body.length;
  }

  public String opcodeHex() {
    return this.opcode == -1 ? "?" : String.format("0x%04X", this.opcode);
  }
}
