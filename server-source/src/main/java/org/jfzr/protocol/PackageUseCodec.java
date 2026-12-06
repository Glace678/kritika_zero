package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class PackageUseCodec {
  private PackageUseCodec() {
  }

  public static PackageUseCodec.Request request(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    String var2 = QuestCodec.readString(var1);
    String var3 = QuestCodec.readString(var1);
    if (var1.u16() == OpcodeHash.hash16("SelectItemIds") && var1.u16() == OpcodeHash.hash16("associative_array")) {
      long var4 = var1.u32();
      if (var4 <= 1024L && var4 * 6L <= (long)var1.remaining()) {
        LinkedHashMap var6 = new LinkedHashMap();

        for (int var7 = 0; (long)var7 < var4; var7++) {
          String var8 = QuestCodec.readString(var1);
          int var9 = (int)var1.u32();
          if (var8.isBlank() || var9 < 1 || var6.putIfAbsent(var8, var9) != null) {
            throw new IllegalArgumentException("Invalid package item selection");
          }
        }

        int var11 = (int)var1.u32();
        int var12 = (int)var1.u32();
        int var13 = var1.u16();
        int var10 = var1.u8();
        if (!var2.isBlank() && var11 >= 1 && var10 <= 1 && (var1.remaining() == 0 || var1.remaining() == 3)) {
          return new PackageUseCodec.Request(var2, var3, Map.copyOf(var6), var11, var12, var13, var10 == 1);
        } else {
          throw new IllegalArgumentException("Invalid package request tail");
        }
      } else {
        throw new IllegalArgumentException("Invalid package selection count");
      }
    } else {
      throw new IllegalArgumentException("Invalid package selection map");
    }
  }

  public static int result(String var0) {
    return switch (var0) {
      case "OK" -> 0;
      case "INVALID_SLOT" -> 1;
      case "NO_USABLE_ITEM" -> 2;
      case "UNSUPPORTED_EFFECT" -> 3;
      case "LEVEL_LIMIT" -> 5;
      case "ITEM_MISMATCH" -> 9;
      case "COOLDOWN_NOT_FINISHED" -> 11;
      case "INVALID_OPEN_COUNT" -> 19;
      default -> 24;
    };
  }

  public static byte[] reply(GameContext var0, Session var1, PackageUseCodec.Request var2, ConsumableUseDao.Outcome var3) {
    PacketWriter var4 = new PacketWriter()
      .u32((long)result(var3.code()))
      .u32((long)var1.playerSerial())
      .u32(var2 == null ? 0L : (long)ItemHash.of(var2.item()));
    List var5 = var3.rewards();
    var4.fieldTag("OutputItems").fieldTag("array").u32((long)var5.size());

    for (int var6 = 0; var6 < var5.size(); var6++) {
      FeatureDb.InventoryChange var7 = (FeatureDb.InventoryChange)var5.get(var6);
      FeatureDb.InvRow var8 = var7.item();
      var4.fieldTag("item_" + var6)
        .fieldTag("Apple::Protocol::FromServer::InventorySystem::OpenItemPackageResult::SimpleItemInfo")
        .bytes(RoleListBuilder.wstr(var8.itemId()))
        .u32((long)var7.added())
        .u32(0L)
        .fieldTag("ExpirationTime")
        .u16(30425)
        .u64(271389657600000000L);
      increaseStatuses(var4, "BaseStatus", var0.equipment().inventoryBaseStatusEntries((long)var1.characterId(), var8.id(), var8.tab()));
      increaseStatuses(var4, "IncreaseStatusList", List.of());
    }

    var4.fieldTag("FeverOutputItems")
      .fieldTag("array")
      .u32(0L)
      .u32(0L)
      .u32(0L)
      .u32(0L)
      .fieldTag("BlockExpiration")
      .u16(30425)
      .u64(0L)
      .bytes(RoleListBuilder.wstr(""))
      .u32(0L)
      .u8(0);
    return var4.toByteArray();
  }

  public static void increaseStatuses(PacketWriter var0, String var1, List<EquipmentDao.IncreaseStatus> var2) {
    var0.fieldTag(var1).fieldTag("array").u32((long)var2.size());

    for (int var3 = 0; var3 < var2.size(); var3++) {
      EquipmentDao.IncreaseStatus var4 = (EquipmentDao.IncreaseStatus)var2.get(var3);
      if (var4.id() == null
        || var4.id().isBlank()
        || var4.increaseType() == null
        || var4.increaseType().isBlank()
        || !Float.isFinite(var4.value())
        || !Float.isFinite(var4.relativeRate())) {
        throw new IllegalArgumentException("Invalid package IncreaseStatus");
      }

      var0.fieldTag("item_" + var3)
        .fieldTag("Apple::IncreaseStatus")
        .bytes(RoleListBuilder.wstr(var4.id()))
        .bytes(RoleListBuilder.wstr(var4.increaseType()))
        .f32(var4.value())
        .f32(var4.relativeRate());
    }
  }

  public static record Request(String item, String require, Map<String, Integer> selected, int count, int tab, int slot, boolean cash) {
  }
}
