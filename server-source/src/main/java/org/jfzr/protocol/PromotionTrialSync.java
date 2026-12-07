package org.jfzr.protocol;

import java.util.Arrays;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PromotionTrialSync {
  private PromotionTrialSync() {
  }

  public static PromotionTrialSync.Request read(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    int var2 = (int)var1.u32();
    int var3 = (int)var1.u32();
    String var4 = QuestCodec.readString(var1);
    float var5 = f32(var1);
    float var6 = f32(var1);
    float var7 = f32(var1);
    float var8 = f32(var1);
    float var9 = f32(var1);
    float var10 = f32(var1);
    String var11 = QuestCodec.readString(var1);
    int var12 = bool(var1);
    int var13 = bool(var1);
    int var14 = bool(var1);
    int var15 = bool(var1);
    int var16 = bool(var1);
    String var17 = QuestCodec.readString(var1);
    long var18 = var1.u32();
    if (var1.remaining() != 3) {
      throw new IllegalArgumentException("Unexpected CreateNpcByClient length");
    } else {
      return new PromotionTrialSync.Request(var2, var3, var4, var5, var6, var7, var8, var9, var10, var11, var12, var13, var14, var15, var16, var17, var18);
    }
  }

  public static void createNpc(GameContext var0, Session var1, byte[] var2) {
    Logger var3 = LoggerFactory.getLogger(PromotionTrialSync.class);

    try {
      PromotionTrialSync.Request var4 = read(var2);
      String var5 = var1.questNpcId(var4.master());
      if (var1.villageEntry() || !new CharacterPromotionDao(var0.database()).summonAllowed(var1.currentStage(), var5, var4.npc())) {
        var3.warn("[promotion] Reject scripted NPC stage={} master={} npc={}", new Object[]{var1.currentStage(), var5, var4.npc()});
        return;
      }

      String var6 = var4.master() + ":" + var4.request() + ":" + var4.npc();
      if (var1.trialSummon(var6) != null) {
        return;
      }

      int var7 = var1.stageRoom().combat().nextWaveSerial();
      byte[] var8 = build(var4, var7, var1.playerSerial());
      var0.sendPacket(var1, new Packet(27988, var8));
      // This normal CreateNpc (unlike CreatePopInfoNpc) has no source PopInfo row.
      // Register this trainer only after the stage/mentor allow-list succeeds, so ordinary
      // quest acceptance and delivery can both resolve the actor actually sent to this role.
      var1.questNpc(var7,var4.npc());
      var1.trialSummon(var6, var7);
      var3.info("[promotion] Phase2 trainer created stage={} mentor={} npc={} serial={}", new Object[]{var1.currentStage(), var5, var4.npc(), var7});
    } catch (RuntimeException var9) {
      var3.warn("[promotion] Invalid scripted NPC request: {}", var9.getMessage());
    }
  }

  public static byte[] build(PromotionTrialSync.Request var0, int var1, int var2) {
    byte[] var3 = WaveSpawner.buildCreateNpc(var0.npc(), var0.action(), var1, var2, var0.x(), var0.z(), var0.dx(), var0.dy(), var0.dz(), 0L, 1.0F, 1.0F, 1.0F);
    PacketReader var4 = new PacketReader(var3);

    for (int var5 = 0; var5 < 4; var5++) {
      QuestCodec.readString(var4);
    }

    int var7 = var4.position();
    byte[] var6 = Arrays.copyOfRange(var3, var7, var3.length);
    put32(var6, 4, var0.master());
    put32(var6, 8, var0.request());
    var6[84] = (byte)var0.drop();
    var6[85] = (byte)var0.exp();
    var6[86] = 1;
    var6[87] = 0;
    var6[89] = (byte)var0.controllable();
    var6[90] = (byte)var0.object();
    var6[92] = (byte)var0.unaffected();
    var6[94] = 1;
    return new PacketWriter()
      .bytes(RoleListBuilder.wstr(var0.npc()))
      .bytes(RoleListBuilder.wstr(var0.team()))
      .bytes(RoleListBuilder.wstr(var0.action()))
      .bytes(RoleListBuilder.wstr(""))
      .bytes(var6)
      .toByteArray();
  }

  private static float f32(PacketReader var0) {
    float var1 = Float.intBitsToFloat((int)var0.u32());
    if (!Float.isFinite(var1)) {
      throw new IllegalArgumentException("Non-finite NPC vector");
    } else {
      return var1;
    }
  }

  private static int bool(PacketReader var0) {
    int var1 = var0.u8();
    if (var1 > 1) {
      throw new IllegalArgumentException("Invalid NPC flag");
    } else {
      return var1;
    }
  }

  private static void put32(byte[] var0, int var1, int var2) {
    for (int var3 = 0; var3 < 4; var3++) {
      var0[var1 + var3] = (byte)(var2 >>> 8 * var3);
    }
  }

  public static record Request(
    int master,
    int request,
    String npc,
    float x,
    float y,
    float z,
    float dx,
    float dy,
    float dz,
    String team,
    int controllable,
    int drop,
    int exp,
    int object,
    int unaffected,
    String action,
    long type
  ) {
  }
}
