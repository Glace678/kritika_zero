// 【模块职责】编码 P9 端点的复合二进制字段与列表。
// 【上游入口与下游输出】Phase9Replies、Phase9MarketPayloads 调用；部分登录奖励数据从账号卡片表读取。
// 【线程模型与不变量】只读和编码，不领取或提交对应业务；列表查询有行数约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增对象先核实类型标签和字段顺序，不用相似向量名替代。

package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;
import static org.jfzr.protocol.Phase9Wire.wide;
import static org.jfzr.feature.Phase9Endgame.require;

/**
 * Local Tier-2 binary shape encoders. A vector label in the combined audit is sometimes the generic
 * object overload. Only the concrete binary writer next to that field is used.
 */
final class Phase9Payloads {
  private Phase9Payloads() {}

  static PacketWriter group(PacketWriter packetWriter, String key, boolean map, int count) {
    return packetWriter
        .fieldTag(key)
        .u16(map ? Phase8EconomyCodec.MAP_TAG : Phase8EconomyCodec.ARRAY_TAG)
        .u32(count);
  }

  static PacketWriter time(PacketWriter packetWriter, String key, long micros) {
    return packetWriter.fieldTag(key).fieldTag("Apple::DateTime").u64(micros);
  }

  static long micros(long seconds) {
    return seconds <= 0 || seconds == Long.MAX_VALUE
        ? 0
        : LoginProtocolCodec.appleMicroseconds(
            java.time.LocalDateTime.ofEpochSecond(seconds, 0, java.time.ZoneOffset.UTC));
  }

  static PacketWriter object(PacketWriter packetWriter, String key, String type) {
    return packetWriter.fieldTag(key).fieldTag("Apple::" + type);
  }

  private record Card(String key, int count, int level) {}

  static void cards(Phase9Endgame phase9Endgame, PacketWriter packetWriter, boolean success)
      throws SQLException {
    List<Card> records = success ? readCards(phase9Endgame) : List.of();
    group(packetWriter, "Cards", true, records.size());
    int i = 0;
    for (var card : records) {
      wide(packetWriter, card.key())
          .fieldTag("item_second_" + i++)
          .fieldTag("pair")
          .u32(card.count())
          .u32(card.level());
    }
  }

  private static List<Card> readCards(Phase9Endgame game) throws SQLException {
    var records = new ArrayList<Card>();
    try (var connection = game.db.open();
        var query = connection.prepareStatement(
            "SELECT card_id,count,level FROM account_login_card"
                + " WHERE account_id=(SELECT account_id FROM game_character WHERE id=?) ORDER BY card_id LIMIT 256")) {
      query.setLong(1, game.who);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          records.add(new Card(rows.getString(1), rows.getInt(2), rows.getInt(3)));
        }
      }
    }
    return records;
  }

  private record Redraw(long id, int hash, long until, int count) {}

  static void redrawn(
      Phase9Endgame phase9Endgame, PacketWriter packetWriter, String key, boolean success)
      throws SQLException {
    List<Redraw> rows = success ? readRedrawn(phase9Endgame) : List.of();
    group(packetWriter, key, false, rows.size());
    int i = 0;
    for (var redraw : rows) {
      object(packetWriter, "item_" + i++, "RedrawCardCollectionCardInfo")
          .u64(redraw.id())
          .u32(redraw.hash());
      time(packetWriter, "ExpirationTime", redraw.until()).u32(redraw.count());
    }
  }

  private static List<Redraw> readRedrawn(Phase9Endgame game) throws SQLException {
    var records = new ArrayList<Redraw>();
    try (var connection = game.db.open();
        var query = connection.prepareStatement(
            "SELECT oid_card,card_hash,expiration_time,redraw_count"
                + " FROM account_login_redraw_card WHERE account_id=(SELECT account_id FROM game_character WHERE id=?)"
                + " ORDER BY oid_card LIMIT 64")) {
      query.setLong(1, game.who);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          records.add(new Redraw(rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getInt(4)));
        }
      }
    }
    return records;
  }

  private static void soul(
      PacketWriter packetWriter, String label, Phase9ResponseData.Soul inputSoul) {
    object(packetWriter, label, "Soul");
    // Binary branch: only SoulHash for a missing entry. SoulId is a GFx-only field.
    if (inputSoul == null) {
      packetWriter.u32(0);
      return;
    }
    int hash = ItemHash.of(inputSoul.kind());
    require(hash != 0);
    packetWriter.u32(hash).u64(inputSoul.id()).u64(inputSoul.owner()).u32(inputSoul.level());
    group(packetWriter, "IdentifiedOptions", false, 0)
        .u8(inputSoul.identified() ? 1 : 0)
        .u8(inputSoul.equipped() ? 1 : 0);
  }

  private static void list(
      PacketWriter packetWriter, String label, List<Phase9ResponseData.Soul> rows) {
    group(packetWriter, label, false, rows.size());
    int index = 0;
    for (var currentSoul : rows) {
      soul(packetWriter, "item_" + index++, currentSoul);
    }
  }

  static void souls(PacketWriter packetWriter, int op, Phase9ResponseData data) {
    switch (op) {
      case 0x24FC -> {
        group(packetWriter, "AddSouls", true, data.added.size());
        int index = 0;
        for (var currentSoul : data.added) {
          soul(packetWriter.u32(data.group), "item_second_" + index++, currentSoul);
        }

        list(packetWriter, "DeleteSouls", data.deleted);
      }
      case 0x3913 -> {
        list(packetWriter, "DeleteSouls", data.deleted);
        packetWriter.u32(data.deleted.size());
      }
      case 0x4496 -> list(packetWriter, "AddSouls", data.added);
      case 0x632F -> list(packetWriter, "IdentifiedSouls", data.added);
      case 0x0BA8, 0x4C4B, 0x9D6A -> {
        soul(packetWriter, "Soul", data.added.isEmpty() ? null : data.added.getFirst());
        if (op == 0x0BA8) {
          packetWriter.u32(data.points);
        }
      }
      default -> throw new IllegalArgumentException("soul reply");
    }
  }

  static void cubes(PacketWriter packetWriter, int selected, Phase9ResponseData data) {
    // Cube position is the vector offset; carry unoccupied earlier slots explicitly.
    int n = data.cubes.isEmpty() ? 0 : data.cubes.getLast().index() + 1;
    group(packetWriter, "Infos", false, n);
    int entry = 0;
    for (int i = 0; i < n; i++) {
      var record = data.cubes.get(entry);
      boolean present = record.index() == i;
      if (present) {
        entry++;
      }

      object(packetWriter, "item_" + i, "PowerOfChaosInfo").u32(present ? record.grade() : 0);
      boolean active = present && !record.stat().isEmpty();
      group(packetWriter, "Status", false, active ? 1 : 0);
      if (active) {
        wide(object(packetWriter, "item_0", "CubeStatusInfo").u32(record.grade()), record.stat())
            .f32(record.value());
      }
    }
    packetWriter.u32(selected);
  }

  static void change(PacketWriter packetWriter, int id, Phase9ResponseData data) {
    object(packetWriter.u32(id), "NewForce", "Force");
    group(packetWriter, "IncreaseStatuses", true, data.currentForce.size());
    for (var currentEntry : data.currentForce.entrySet()) {
      wide(packetWriter, currentEntry.getKey()).f32(currentEntry.getValue());
    }

    group(packetWriter, "TempIncreaseStatuses", true, data.forceOptions.size());
    for (var localEntry : data.forceOptions.entrySet()) {
      wide(packetWriter, localEntry.getKey()).f32(localEntry.getValue());
    }

    packetWriter.u8(data.forceSaved ? 1 : 0);
  }

  static void explore(PacketWriter packetWriter, int op, int status, Phase9ResponseData data) {
    var pet = data.pet;
    object(packetWriter.u32(op == 0xCCEF ? 0 : 1).u32(status), "Info", "PetExplorationInfo");
    packetWriter
        .u64(pet == null ? 0 : pet.serial())
        .u32(pet == null ? 0 : ItemHash.of(pet.id()))
        .u32(pet == null ? 0 : pet.level());
    time(packetWriter, "CompleteTime", pet == null ? 0 : micros(pet.ready()))
        .u8(pet != null && pet.repeat() ? 1 : 0);
    // The solo ledger grants essence and gold, not inventory instances. Do not emit phantom
    // Apple::Items.
    group(packetWriter, "Rewards", false, 0);
    group(packetWriter, "SpecialRewards", false, 0);
  }
}
