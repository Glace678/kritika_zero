package org.jfzr.game;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageLicenseSync {
  private static final Logger log = LoggerFactory.getLogger(StageLicenseSync.class);

  private StageLicenseSync() {
  }

  public static Packet rewrite(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 3064 && !var1.account().isBlank()) {
      PacketReader var10 = new PacketReader(var2.body());
      QuestCodec.readString(var10);
      String var4 = QuestCodec.readString(var10);
      CharacterDao.Character var5 = var0.characters().findByLoginAndName(var1.account(), var4);
      if (var5 != null) {
        List var6 = var0.stageLicenses().refresh(var5.id());
        if (var5.id() == (long)var1.characterId()) {
          LinkedHashMap var7 = new LinkedHashMap();

          for (StageLicenseDao.License var9 : (java.lang.Iterable<StageLicenseDao.License>)(java.lang.Iterable<?>)(var6)) {
            var7.put(var9.stageId(), var9.wire());
          }

          var1.stageLicenseWires(var5.id(), var7);
        }

        return new Packet(var2.opcode(), StageLicenseCodec.partial(var1.account(), var4, var6));
      }
    } else {
      if (var2.opcode() == 21494 && var1.characterId() > 0) {
        return new Packet(var2.opcode(), StageLicenseCodec.licenses(var0.stageLicenses().refresh((long)var1.characterId())));
      }

      if (var2.opcode() == 36249 && var1.currentStage() != null) {
        var tower = var1.stageRoom().combat().tower();
        int var3 = tower == null ? var0.stageInfos().effectiveStageLevel(var1.currentStage(), var1.characterId()) : tower.level();
        return new Packet(var2.opcode(), StageLicenseCodec.start(var2.body(), var1.currentStage(), var1.dungeonDifficulty(), var3));
      }
    }

    return var2;
  }

  public static void publish(GameContext var0, Session var1) {
    if (var1.characterId() > 0) {
      List var2 = var0.stageLicenses().refresh((long)var1.characterId());
      Map var3 = var1.stageLicenseCharacterId() == (long)var1.characterId() ? var1.stageLicenseWires() : Map.of();
      LinkedHashMap var4 = new LinkedHashMap();

      for (StageLicenseDao.License var6 : (java.lang.Iterable<StageLicenseDao.License>)(java.lang.Iterable<?>)(var2)) {
        var4.put(var6.stageId(), var6.wire());
        if (!Objects.equals(var3.get(var6.stageId()), var6.wire())) {
          var0.sendPacket(var1, new Packet(36990, StageLicenseCodec.changed(var6)));
        }
      }

      var1.stageLicenseWires((long)var1.characterId(), var4);
      var0.sendPacket(var1, new Packet(21494, StageLicenseCodec.licenses(var2)));
      log.info("[stage-license] char={} synchronized {} persistent stage licenses", var1.characterId(), var2.size());
    }
  }
}
