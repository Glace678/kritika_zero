package org.jfzr.protocol;

public final class StartStageResponseBuilder {
  private StartStageResponseBuilder() {
  }

  public static byte[] build(String var0, int var1) {
    PacketWriter var2 = new PacketWriter();
    var2.fieldTag("StageName");
    var2.bytes(RoleListBuilder.wstr(var0 == null ? "" : var0));
    var2.fieldTag("Difficulty");
    var2.u32((long)var1);
    return var2.toByteArray();
  }
}
