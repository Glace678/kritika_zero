package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ActorEquipmentStatusSync {
  private static final Logger log = LoggerFactory.getLogger(ActorEquipmentStatusSync.class);

  private ActorEquipmentStatusSync() {
  }

  public static void afterPacket(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 7641) {
      var1.actorStatusPublishedRevision(null);
      var1.actorStatusValues(Map.of());
    } else if (var2.opcode() == 19427 && var1.playerSerial() != 0 && var1.characterId() > 0 && var1.equipmentSnapshot() != null) {
      publish(var0, var1);
    } else if (var2.opcode() == 5623 || var2.opcode() == 31622) {
      publish(var0, var1, true);
    }
  }

  public static void publish(GameContext var0, Session var1) {
    publish(var0, var1, false);
  }

  private static void publish(GameContext var0, Session var1, boolean var2) {
    if (var1.characterId() > 0 && var1.playerSerial() != 0 && var1.equipmentSnapshot() != null) {
      CharacterDao.Character var3 = var0.characters().findById((long)var1.characterId());
      if (var3 != null && var1.equipmentSnapshot().characterId() == var3.id()) {
        PlayerStatusCalculator.Result var4 = var0.playerStatuses().calculate(var0.classCodeOf(var3.classId()), var3.level(), var1.equipmentSnapshot());
        if (var2 || !var4.revision().equals(var1.actorStatusPublishedRevision())) {
          TreeMap var5 = new TreeMap<>(var4.values());

          for (String var7 : var1.actorStatusValues().keySet()) {
            var5.putIfAbsent(var7, 0.0);
          }

          Map var9 = var1.actorStatusValues();
          var1.actorStatusValues(Map.copyOf(var5));

          try {
            var0.sendRaw(var1, new Packet(8730, StatusBundleCodec.build(var1.playerSerial(), var5)));
          } catch (RuntimeException var8) {
            var1.actorStatusValues(var9);
            throw var8;
          }

          var1.actorStatusPublishedRevision(var4.revision());
          Double var10 = (Double)var5.get("MaxHp");
          if (var10 != null && Double.isFinite(var10) && var10 > 0.0) {
            var1.combatPlayerHp(var1.combatPlayerHp() < 0.0 ? var10 : Math.min(var1.combatPlayerHp(), var10));
          }

          log.info(
            "[ActorStatus] character={} serial={} AttackPower={} AttackSpeed={} revision={}",
            new Object[]{var3.id(), var1.playerSerial(), var5.get("AttackPower"), var5.get("AttackSpeed"), var4.revision()}
          );
        }
      }
    }
  }

  public static Packet rewriteCapturedStatus(Session var0, Packet var1) {
    if (var1.opcode() == 8730 && !var0.actorStatusValues().isEmpty()) {
      StatusBundleCodec.Bundle var2 = StatusBundleCodec.parse(var1.body());
      if (var2.serial() != var0.playerSerial()) {
        return var1;
      } else {
        LinkedHashMap var3 = new LinkedHashMap();
        var0.actorStatusValues().forEach((var1x, var2x) -> var3.put(StatusBundleCodec.statusKey(var1x), var2x));
        LinkedHashMap var4 = new LinkedHashMap<>(var2.values());
        var4.replaceAll((var1x, var2x) -> (Double)var3.getOrDefault(var1x, var2x));
        return new Packet(var1.opcode(), StatusBundleCodec.encode(new StatusBundleCodec.Bundle(var2.serial(), var4)));
      }
    } else {
      return var1;
    }
  }
}
