package org.jfzr.protocol;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.ConsumableUseDao$Resources;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ConsumableResourceSync {
  private static final Logger log = LoggerFactory.getLogger(ConsumableResourceSync.class);
  private static final Map<Session, Double> mana = Collections.synchronizedMap(new WeakHashMap<>());

  private ConsumableResourceSync() {
  }

  public static void afterPacket(GameContext var0, Session var1, Packet var2) {
    if (var1.characterId() > 0 && var1.playerSerial() != 0) {
      try {
        if (var2.opcode() == 7641) {
          CharacterDao.Character var3 = var0.characters().findById((long)var1.characterId());
          if (var3 == null) {
            return;
          }

          int var4 = ActorClassCodec.levelOffset(var2.body(), var0.classCodeOf(var3.classId()));
          long var5 = new PacketReader(var2.body(), var4 + 11).u64();
          int var7 = (int)new PacketReader(var2.body(), var4 + 28).u32();
          var1.combatPlayerHp((double)var5);
          mana.put(var1, (double)var7);
        } else if (var2.opcode() == 8730) {
          StatusBundleCodec.Bundle var9 = StatusBundleCodec.parse(var2.body());
          if (var9.serial() != var1.playerSerial()) {
            return;
          }

          Double var11 = var9.values().get(StatusBundleCodec.statusKey("Hp"));
          Double var12 = var9.values().get(StatusBundleCodec.statusKey("Mp"));
          if (var11 != null) {
            var1.combatPlayerHp(var11);
          }

          if (var12 != null) {
            mana.put(var1, var12);
          }
        } else if (var2.opcode() == 59254 && var2.body().length >= 12) {
          PacketReader var10 = new PacketReader(var2.body());
          if (var10.u32() == Integer.toUnsignedLong(var1.playerSerial())) {
            var1.combatPlayerHp((double)var10.u64());
          }
        }
      } catch (RuntimeException var8) {
        if (var2.opcode() == 7641) {
          var1.combatPlayerHp(-1.0);
          mana.remove(var1);
        }

        log.warn("[consumable-resource] Unobserved resource layout opcode={}: {}", Integer.toHexString(var2.opcode()), var8.getMessage());
      }
    }
  }

  public static ConsumableUseDao$Resources current(GameContext var0, Session var1) {
    CharacterDao.Character var2 = var0.characters().findById((long)var1.characterId());
    if (var2 == null) {
      return null;
    } else {
      EquipmentSnapshot var3 = var1.equipmentSnapshot() == null ? var0.equipment().snapshot(var2.id()) : var1.equipmentSnapshot();
      Map<String, Double> var4 = var0.playerStatuses().calculate(var0.classCodeOf(var2.classId()), var2.level(), var3).values();
      return new ConsumableUseDao$Resources(
        var1.combatPlayerHp(), mana.getOrDefault(var1, -1.0), var4.getOrDefault("MaxHp", 0.0), var4.getOrDefault("MaxMp", 0.0)
      );
    }
  }

  public static void publish(GameContext var0, Session var1, ConsumableUseDao$Resources var2) {
    var1.combatPlayerHp(var2.hp());
    mana.put(var1, var2.mp());
    var0.sendRaw(var1, new Packet(59254, CombatHandler.buildChangeHpResult(var1.playerSerial(), var2.hp(), false, true, 0)));
    var0.sendRaw(var1, new Packet(8730, StatusBundleCodec.build(var1.playerSerial(), Map.of("Hp", var2.hp(), "Mp", var2.mp()))));
  }
}
