package org.jfzr.feature;

import java.util.List;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ConsumableUseService {
  private static final Logger log = LoggerFactory.getLogger(ConsumableUseService.class);

  private ConsumableUseService() {
  }

  public static void use(GameContext var0, Session var1, Packet var2) {
    ConsumableUseDao.Outcome var3;
    try {
      ConsumableUseCodec.Request var4 = ConsumableUseCodec.request(var2.body());
      if (var1.characterId() <= 0) {
        throw new IllegalArgumentException("No selected character");
      }

      var3 = new ConsumableUseDao(var0.database()).use((long)var1.characterId(), var4.tab(), var4.slot(), var1.villageEntry(), var1.combatPlayerHp() == 0.0);
      log.info(
        "[consumable-use] char={} tab={} slot={} code={} effect={} detail={}",
        new Object[]{var1.characterId(), var4.tab(), var4.slot(), var3.code(), var3.effect(), var3.detail()}
      );
    } catch (RuntimeException var6) {
      log.warn("[consumable-use] rejected: {}", var6.getMessage());
      var3 = new ConsumableUseDao.Outcome("INVALID_DATA", "", null, 0, List.of(), "");
    }

    if (var3.ok()) {
      var0.sendPacket(var1, new Packet(60812, ConsumableUseCodec.used(var3.before(), var3.remaining())));

      for (FeatureDb.InventoryChange var5 : var3.rewards()) {
        var0.sendPacket(var1, new Packet(60812, BackpackSender.buildAcquired(var5)));
      }

      if (var3.effect().equals("ACTIVE_TITLE")) {
        QuestAuxiliarySync.publish(var0, var1);
      }
    }

    var0.sendPacket(var1, new Packet(14117, ConsumableUseCodec.reply(var0, var1, var3)));
    if (!var3.ok() && (var3.code().startsWith("UNSUPPORTED") || var3.code().startsWith("UNVERIFIED") || var3.code().equals("UNKNOWN_RESOURCES"))) {
      var0.sendPacket(
        var1,
        new Packet(
          3695,
          RoleListBuilder.wstr(
            "\u8be5\u6d88\u8017\u54c1\u7684\u7279\u6b8a\u4f7f\u7528\u6d41\u7a0b\u5c1a\u672a\u652f\u6301\uff0c\u7269\u54c1\u5df2\u4fdd\u7559\u3002"
          )
        )
      );
    }
  }
}
