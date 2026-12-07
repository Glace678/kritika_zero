package org.jfzr.game;

import java.sql.Connection;
import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DungeonEntry {
  private static final Logger log = LoggerFactory.getLogger(DungeonEntry.class);

  private DungeonEntry() {
  }

  public static StageLicenseDao.Stage authorize(GameContext var0, Session var1, StartStagePacket.Result var2) {
    CharacterDao.Character var3 = var1.characterId() > 0 ? var0.characters().findById((long)var1.characterId()) : null;
    byte var4 = 15;
    String var5 = "invalid request";
    if (var3 != null && var2 != null) {
      StageLicenseDao.Stage var6 = var0.stageLicenses().stageByHash(var2.handle());
      String var7 = var0.stageLicenses().difficulty(var2.difficulty());
      if (var6 != null && var7 != null) {
        if ("VILLAGE".equals(var6.type()) && var1.villageEntry()) {
          if (!var6.id().equals(var1.currentStage()) && !var0.stageLicenses().refresh(var3.id()).stream().anyMatch(var1x -> var1x.stageId().equals(var6.id()))) {
            var0.sendPacket(
              var1,
              new Packet(3695, RoleListBuilder.wstr("\u5c1a\u672a\u89e3\u9501\u8be5\u57ce\u9547\uff0c\u6240\u9700\u7b49\u7ea7\uff1a" + var6.minimumLevel()))
            );
            var0.sendPacket(var1, new Packet(1293, StageLicenseCodec.failure(var3.name(), 9)));
            return null;
          }

          return var6;
        }

        if (!"STAGE".equals(var6.type())) {
          var5 = "not a playable dungeon";
        } else if (!var0.stageLicenses().allowed(var3.id(), var6.id(), var7)) {
          var4 = 9;
          var5 = "stage difficulty not unlocked";
        } else if (!inRange(var6.enterLevels(), var3.level())) {
          var5 = "outside configured entry level range";
        } else {
          boolean tower=org.jfzr.combat.ChaosTower.ID.equals(var6.id());
          boolean available=tower?org.jfzr.combat.ChaosTower.plan(java.nio.file.Path.of(var0.config().effectiveResourceRoot())).floors().containsKey(var2.difficulty()):hasUsableEntry(var0,var6.id());
          if (available) {
            log.info(
              "[dungeon-entry] authorized char={} hash={} stage={} difficulty={} gate={} restart={}",
              new Object[]{var3.id(), var2.handleHex(), var6.id(), var7, var2.gateName(), var2.restart()}
            );
            return var6;
          }

          var5 = "no frame binding and content not synthesizable";
        }
      } else {
        var5 = "unknown stage hash or difficulty";
      }
    }

    var0.sendPacket(var1, new Packet(1293, StageLicenseCodec.failure(var3 == null ? "" : var3.name(), var4)));
    log.warn("[dungeon-entry] rejected char={} reason={} result={}", new Object[]{var1.characterId(), var5, Integer.valueOf(var4)});
    return null;
  }

  private static boolean hasUsableEntry(GameContext var0, String var1) {
    try {
      boolean var10;
      try (Connection var2 = var0.database().open()) {
        List var3 = var0.stageInfos().sectors(var1);
        if (var3.isEmpty()) {
          return false;
        }

        for (String var5 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var3)) {
          if (!StageSegmentSynthesizer.canSynthesize(var2, var0.stageInfos(), var1, var5)) {
            log.info("[dungeon-entry] stage {} sector {} has no PopInfo content", var1, var5);
            return false;
          }
        }

        log.info("[dungeon-entry] stage {} will synthesize entry from its own PopInfo content", var1);
        var10 = true;
      }

      return var10;
    } catch (Exception var9) {
      log.warn("[dungeon-entry] synthesize check failed for {}: {}", var1, var9.getMessage());
      return false;
    }
  }

  private static boolean inRange(String var0, int var1) {
    if (var0 != null && !var0.isBlank()) {
      String var2 = var0.trim();
      if (var2.startsWith("(") && var2.endsWith(")")) {
        String[] var3 = var2.substring(1, var2.length() - 1).split(",");

        try {
          return var3.length == 2 && var1 >= Integer.parseInt(var3[0].trim()) && var1 <= Integer.parseInt(var3[1].trim());
        } catch (NumberFormatException var5) {
          return false;
        }
      } else {
        return false;
      }
    } else {
      return true;
    }
  }
}
