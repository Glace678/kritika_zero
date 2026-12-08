package org.jfzr.feature;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.Map.Entry;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuickSlotDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.QuickSlotBuilder;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SkillActions {
  private static final Logger log = LoggerFactory.getLogger(SkillActions.class);
  private final GameContext ctx;

  public SkillActions(GameContext var1) {
    this.ctx = var1;
  }

  public boolean onPacket(Session var1, Packet var2) {
    if (SkillResetSync.handle(this.ctx,var1,var2)) return true;
    if (var2.opcode() == 65242) {
      this.quickSlot(var1, var2);
      return true;
    } else if (var2.opcode() != 63728 && var2.opcode() != 62357) {
      return false;
    } else {
      int var3 = 0;
      ArrayList var4 = new ArrayList();

      try {
        SkillActionCodec.Request var5 = SkillActionCodec.read(var2.opcode(), var2.body());
        var3 = var5.tab();
        var5.targets().forEach(var1x -> var4.add(var1x.hash()));
        CharacterDao.Character var13 = this.ctx.characters().findById((long)var1.characterId());
        if (var13 == null) {
          throw new IllegalArgumentException("No selected character");
        }

        SkillLearningDao.Change var14 = new SkillLearningDao(this.ctx.database()).learn(var13.id(), var5);
        SkillInstanceDao var8 = new SkillInstanceDao(this.ctx.database());

        for (Entry var10 : var14.levels().entrySet()) {
          Map var11 = var8.value(var13.id(), (String)var10.getKey(), (Integer)var10.getValue());
          this.ctx
            .sendPacket(
              var1,
              new Packet(
                6821,
                ActorInventoryNativeCodec.encode(
                  6821,
                  Map.of(
                    "ActorSerial",
                    Integer.toUnsignedLong(var1.playerSerial()),
                    "Skills",
                    List.of(Map.of("Value", var11)),
                    "RemovedEventOptionSerials",
                    List.of(),
                    "IsLearnSkill",
                    1L,
                    "SkillTabIndex",
                    (long)var3
                  )
                )
              )
            );
        }

        this.ctx.sendRaw(var1, new Packet(9317, ProgressionSync.playerInfo(var13.name(), 2, (long)var14.newSp(), (long)var14.oldSp(), 0)));
        this.ctx.sendPacket(var1, new Packet(16799, SkillActionCodec.result(0, var4, var3)));
        log.info("[skill-learn] char={} levels={} SP {} -> {}", new Object[]{var13.id(), var14.levels(), var14.oldSp(), var14.newSp()});
      } catch (RuntimeException var12) {
        int var6 = var12 instanceof SkillLearningDao.Rejected var7 ? var7.result : 4;
        log.warn("[skill-learn] char={} rejected: {}", var1.characterId(), var12.getMessage());
        this.ctx.sendPacket(var1, new Packet(16799, SkillActionCodec.result(var6, var4, Math.max(0, Math.min(65535, var3)))));
      }

      return true;
    }
  }

  private void quickSlot(Session var1, Packet var2) {
    try {
      if (!WearSync.selected(this.ctx, var1)) throw new IllegalArgumentException("No owned character");
      var payload = org.jfzr.protocol.NativeRequestEnvelope.payload(var2, 14, 266);
      PacketReader var3 = new PacketReader(payload);
      int var4 = (int)var3.u32();
      String var5 = QuestCodec.readString(var3);
      int var6 = var3.u16();
      int var7 = (int)var3.u32();
      if (var3.remaining() != 0 || var6 != 0 || var4 < 0 || var4 > 32 || var7 < -1 || var7 > 1) {
        throw new IllegalArgumentException("Invalid SetQuickSlot payload");
      }

      QuickSlotDao var8 = new QuickSlotDao(this.ctx.database());
      Map var9 = var8.entries((long)var1.characterId());
      var8.set((long)var1.characterId(), var4, var6, var7, var5);
      Map var10 = var8.entries((long)var1.characterId());
      TreeSet var11 = new TreeSet();
      var11.addAll(var9.keySet());
      var11.addAll(var10.keySet());
      if (var4 > 0) {
        var11.add(var4);
      }

      for (int var13 : (java.lang.Iterable<Integer>)(java.lang.Iterable<?>)(var11)) {
        if (var13 == var4 || !Objects.equals(var9.get(var13), var10.get(var13))) {
          QuickSlotDao.Entry var14 = (QuickSlotDao.Entry)var10.get(var13);
          this.ctx
            .sendPacket(var1, new Packet(6267, QuickSlotBuilder.build(var13, var14 == null ? "SKILL" : var14.type(), var14 == null ? "" : var14.command())));
        }
      }
    } catch (RuntimeException var15) {
      if (!(var15 instanceof IllegalArgumentException) && !(var15 instanceof IndexOutOfBoundsException)) throw var15;
      log.debug("[quick-slot] Rejected selector for an authenticated character");
    }
  }
}
