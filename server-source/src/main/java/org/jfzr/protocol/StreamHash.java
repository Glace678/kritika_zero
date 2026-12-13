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
