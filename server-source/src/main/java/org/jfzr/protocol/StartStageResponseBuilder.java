package org.jfzr.protocol;

public final class StartStageResponseBuilder {
  private StartStageResponseBuilder() {}

  public static byte[] build(String buildKey, int buildIndex) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.fieldTag("StageName");
    packetWriter.bytes(RoleListBuilder.wstr(buildKey == null ? "" : buildKey));
    packetWriter.fieldTag("Difficulty");
    packetWriter.u32((long) buildIndex);
    return packetWriter.toByteArray();
  }
}
