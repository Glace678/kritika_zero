// 【模块职责】把已穿戴物品投影为衣橱展示槽位。
// 【上游入口与下游输出】角色选择与外观界面消费只读衣橱结果。
// 【线程模型与不变量】只从现有装备快照读取，绝不改变穿戴状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对空槽和已穿戴物品的外观记录顺序。
// Display-only equipped wardrobe projection.
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.RoleListBuilder.Wardrobe;

final class RoleWardrobeView {
  private RoleWardrobeView() {}

  @SuppressWarnings("unchecked")
  static byte[] withWardrobe(
      org.jfzr.game.GameContext ctx,
      java.util.Map<String, Wardrobe> known,
      int op,
      byte[] original) {
    // Restream only server-built typed packets. Never search/replace byte substrings or infer an
    // owner.
    if (op == 56648) {
      return withWardrobeLocations(known, original);
    }
    if (op == 48117 || op == 16326) {
      return withWardrobeRoleFields(ctx, known, op, original);
    }
    return withWardrobeSceneFields(ctx, known, op, original);
  }

  private static byte[] withWardrobeLocations(
      java.util.Map<String, Wardrobe> known, byte[] original) {
    var reader = new PacketReader(original);
    String account = QuestCodec.readString(reader), name = QuestCodec.readString(reader);
    var wardrobe = known.get(name);
    if (wardrobe == null) {
      return original;
    }

    if (reader.u16() != 16780 || reader.u16() != 52878) {
      throw new IllegalStateException("Unknown equipment locations");
    }

    int count = Math.toIntExact(reader.u32());
    var all = new java.util.ArrayList<EquipmentBuilder.Location>();
    for (int n = 0; n < count; n++) {
      if (reader.u16() != OpcodeHash.hash16("item_first_" + n) || reader.u16() != 45978) {
        throw new IllegalStateException("Unknown equipment location tag");
      }

      int kind = (int) reader.u32();
      if (reader.u16() != 22612 || reader.u16() != 45978) {
        throw new IllegalStateException("Unknown equipment location pair");
      }

      all.add(
          new EquipmentBuilder.Location(
              kind, (int) reader.u32(), (int) reader.u32(), reader.u64()));
    }
    if (reader.remaining() != 0) {
      throw new IllegalStateException("Unexpected equipment location trailing bytes");
    }

    for (var worn : wardrobe.items()) {
      all.add(new EquipmentBuilder.Location(1, worn.tab(), worn.slot(), worn.serial()));
    }

    return EquipmentBuilder.buildLocations(account, name, all);
  }

  @SuppressWarnings("unchecked")
  private static byte[] withWardrobeRoleFields(
      org.jfzr.game.GameContext ctx,
      java.util.Map<String, Wardrobe> known,
      int op,
      byte[] original) {
    var reader = new PacketReader(original);
    QuestCodec.readString(reader);
    String name = QuestCodec.readString(reader);
    var currentWardrobe = known.get(name);
    if (currentWardrobe == null) {
      return original;
    }

    var vals = new java.util.HashMap<>(RolePartialNativeCodec.decode(op, original).values());
    if (op == 48117) {
      var groups = (List<java.util.Map<String, Object>>) vals.get("EquipItems");
      var palettes =
          org.jfzr.feature.AvatarDyes.palettes(
              ctx.database(),
              currentWardrobe.items().stream()
                  .map(org.jfzr.feature.Phase3Gear.Worn::instance)
                  .toList());
      for (var currentWorn : currentWardrobe.items()) {
        var entries =
            (List<java.util.Map<String, Object>>) groups.get(currentWorn.tab()).get("Value");
        var definition =
            InventoryItemBusiness.inventory(
                new org.jfzr.feature.FeatureDb.InvRow(
                    currentWorn.instance(),
                    -1,
                    currentWorn.tab() == 3 ? 6 : 4,
                    currentWorn.row(),
                    currentWorn.id(),
                    1,
                    true,
                    null),
                1);
        definition.put(
            "Serial",
            currentWorn
                .serial()); // preserve exact instance serial (lo/hi), not its inventory row id
        definition.put(
            "DyePartColors",
            palettes.getOrDefault(currentWorn.instance(), java.util.Map.of()).entrySet().stream()
                .map(entry -> java.util.Map.of("Key", entry.getKey(), "Value", entry.getValue()))
                .toList());
        entries.set(currentWorn.slot(), java.util.Map.of("Item", definition));
      }
    } else {
      vals.put(
          "VisibleAvatar",
          org.jfzr.feature.WearPreferences.avatar(ctx.database(), currentWardrobe.character()));
    }
    return RolePartialNativeCodec.encode(op, vals);
  }

  @SuppressWarnings("unchecked")
  private static byte[] withWardrobeSceneFields(
      org.jfzr.game.GameContext ctx,
      java.util.Map<String, Wardrobe> known,
      int op,
      byte[] original) {
    var decoded =
        op == 7641
            ? RoleScenePlayerNativeCodec.decode(original)
            : RoleOtherPlayerNativeCodec.decode(original);
    var vals = new java.util.HashMap<>(decoded.values());
    var player = (java.util.Map<String, Object>) vals.get("Player");
    var localWardrobe = known.get((String) player.get("ActorId"));
    if (localWardrobe == null) {
      return original;
    }

    var all =
        new java.util.ArrayList<>(
            (List<java.util.Map<String, Object>>) vals.get("MinimumEquipRenderInfos"));
    var palettes =
        org.jfzr.feature.AvatarDyes.palettes(
            ctx.database(),
            localWardrobe.items().stream().map(org.jfzr.feature.Phase3Gear.Worn::instance).toList());
    var givenNames =
        localWardrobe.items().isEmpty()
            ? java.util.Map.<Long, String>of()
            : loadWardrobeGivenNames(ctx, localWardrobe.character());
    for (var localWorn : localWardrobe.items()) {
      var lookup = new java.util.HashMap<String, Object>();
      lookup.put("ItemId", localWorn.id());
      lookup.put("OptionId", "");
      lookup.put("EnhanceLevel", localWorn.enhance());
      lookup.put("Durability", localWorn.durability());
      lookup.put("IsVisible", localWorn.visible() ? 1 : 0);
      lookup.put("IsBroken", localWorn.durability() <= 0 ? 1 : 0);
      lookup.put("GradeId", localWorn.grade());
      lookup.put("GivenName", givenNames.getOrDefault(localWorn.serial(), ""));
      lookup.put("PetInfoId", localWorn.pet());
      lookup.put("PetExp", 0);
      var channels = palettes.getOrDefault(localWorn.instance(), java.util.Map.of());
      var colors = wardrobeColors(ctx, channels);
      lookup.put("ChannelColors", colors);
      all.add(
          java.util.Map.of(
              "Key",
              java.util.Map.of("Tab", localWorn.tab(), "Slot", localWorn.slot()),
              "Value",
              lookup));
    }
    vals.put("MinimumEquipRenderInfos", all);
    return op == 7641
        ? RoleScenePlayerNativeCodec.encode(vals)
        : RoleOtherPlayerNativeCodec.encode(vals);
  }

  private static java.util.Map<Long, String> loadWardrobeGivenNames(
      org.jfzr.game.GameContext ctx, long characterId) {
    if (ctx == null || ctx.database() == null || characterId <= 0L) {
      return java.util.Map.of();
    }
    try (var connection = ctx.database().open()) {
      return org.jfzr.feature.P12TownConvenienceService.loadEquipGivenNames(
          connection, characterId);
    } catch (java.sql.SQLException sqlFailure) {
      throw new IllegalStateException("Read wardrobe given names failed", sqlFailure);
    }
  }

  private static java.util.List<java.util.Map<String, Float>> wardrobeColors(
      org.jfzr.game.GameContext ctx, java.util.Map<Integer, Integer> channels) {
    var colors = new java.util.ArrayList<java.util.Map<String, Float>>();
    var catalog = org.jfzr.feature.SoloGuildProgress.catalog(ctx.database());
    int max = channels.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
    for (int channel = 0; channel <= max; channel++) {
      var rgba = catalog.colors.get(channels.getOrDefault(channel, 0));
      if (rgba == null) {
        throw new IllegalStateException("Missing dye color");
      }
      colors.add(
          java.util.Map.of("R", rgba.get(0), "G", rgba.get(1), "B", rgba.get(2), "A", rgba.get(3)));
    }
    return colors;
  }
}
