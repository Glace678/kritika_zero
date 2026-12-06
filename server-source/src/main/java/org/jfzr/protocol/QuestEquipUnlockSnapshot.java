package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class QuestEquipUnlockSnapshot {
  private QuestEquipUnlockSnapshot() {
  }

  public static Packet rewrite(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() != 15724) {
      return var2;
    } else {
      PacketReader var3 = new PacketReader(var2.body());
      String var4 = QuestCodec.readString(var3);
      String var5 = QuestCodec.readString(var3);
      CharacterDao.Character var6 = var0.characters().findByLoginAndName(var4, var5);
      if (var6 == null) {
        return var2;
      } else {
        Map var7 = new QuestAuxiliaryDao(var0.database()).unlocked(var6.id());
        byte[] var8 = merge(var2.body(), var7.values());
        QuestAuxiliarySync.restoredUnlocks(var1, var6.id(), var7.keySet());
        return new Packet(var2.opcode(), var8);
      }
    }
  }

  public static byte[] merge(byte[] var0, Collection<Integer> var1) {
    QuestEquipUnlockSnapshot.Span var2 = span(var0);
    LinkedHashMap<Integer, List<Integer>> var3 = new LinkedHashMap<>();
    var2.values().forEach((var1x, var2x) -> var3.put(var1x, new ArrayList<>(var2x)));
    if (!var1.isEmpty()) {
      List var4 = var3.computeIfAbsent(Integer.valueOf(0), var0x -> new ArrayList());

      for (int var6 : var1) {
        if (var6 < 0 || var6 > 65535) {
          throw new IllegalArgumentException("Invalid unlocked equipment slot");
        }

        if (!var4.contains(var6)) {
          var4.add(var6);
        }
      }
    }

    return var3.equals(var2.values())
      ? var0
      : new PacketWriter()
        .bytes(Arrays.copyOfRange(var0, 0, var2.start()))
        .bytes(encode(var3))
        .bytes(Arrays.copyOfRange(var0, var2.end(), var0.length))
        .toByteArray();
  }

  public static Map<Integer, List<Integer>> read(byte[] var0) {
    return span(var0).values();
  }

  public static int fieldOffset(byte[] var0) {
    return span(var0).start();
  }

  public static int fieldEnd(byte[] var0) {
    return span(var0).end();
  }

  public static byte[] encode(Map<Integer, ? extends List<Integer>> var0) {
    PacketWriter var1 = new PacketWriter().fieldTag("UnlockedEquipSlotList").fieldTag("associative_array").u32((long)var0.size());
    int var2 = 0;

    for (Entry var4 : var0.entrySet()) {
      var1.u32((long)((Integer)var4.getKey()).intValue()).fieldTag("item_second_" + var2++).fieldTag("array").u32((long)((List)var4.getValue()).size());

      for (int var6 : (java.lang.Iterable<Integer>)(java.lang.Iterable<?>)((List)var4.getValue())) {
        var1.u32((long)var6);
      }
    }

    return var1.toByteArray();
  }

  private static QuestEquipUnlockSnapshot.Span span(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    QuestCodec.readString(var1);
    QuestCodec.readString(var1);
    tag(var1, "DynamicInfo");
    tag(var1, "Apple::DynamicPlayerInfo");
    QuestEquipUnlockSnapshot.Span var2 = null;

    for (int var3 = var1.position(); var3 + 12 <= var0.length; var3++) {
      PacketReader var4 = new PacketReader(var0, var3);
      if (var4.u16() == OpcodeHash.hash16("UnlockedEquipSlotList") && var4.u16() == OpcodeHash.hash16("associative_array")) {
        try {
          long var5 = var4.u32();
          if (var5 <= 4096L && var5 * 12L <= (long)var4.remaining()) {
            LinkedHashMap var7 = new LinkedHashMap();

            for (int var8 = 0; (long)var8 < var5; var8++) {
              int var9 = (int)var4.u32();
              tag(var4, "item_second_" + var8);
              tag(var4, "array");
              long var10 = var4.u32();
              if (var10 > 4096L || var10 * 4L > (long)var4.remaining()) {
                throw new IllegalArgumentException("Invalid unlock vector");
              }

              ArrayList var12 = new ArrayList();

              for (int var13 = 0; (long)var13 < var10; var13++) {
                var12.add((int)var4.u32());
              }

              if (var7.putIfAbsent(var9, List.copyOf(var12)) != null) {
                throw new IllegalArgumentException("Duplicate unlock tab");
              }
            }

            int var15 = var4.position();
            tag(var4, "PartyIntrusionProbabilites");
            tag(var4, "associative_array");
            if (var2 != null) {
              throw new IllegalStateException("Ambiguous typed equipment-unlock map");
            }

            var2 = new QuestEquipUnlockSnapshot.Span(var3, var15, Collections.unmodifiableMap(var7));
          }
        } catch (IndexOutOfBoundsException | IllegalArgumentException var14) {
        }
      }
    }

    if (var2 == null) {
      throw new IllegalArgumentException("Missing typed equipment-unlock map");
    } else {
      return var2;
    }
  }

  private static void tag(PacketReader var0, String var1) {
    if (var0.u16() != OpcodeHash.hash16(var1)) {
      throw new IllegalArgumentException("Unexpected unlock snapshot field: " + var1);
    }
  }

  private static record Span(int start, int end, Map<Integer, List<Integer>> values) {
  }
}
