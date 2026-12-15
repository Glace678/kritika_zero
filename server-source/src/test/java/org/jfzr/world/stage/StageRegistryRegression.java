/*
 * 【模块职责】对照 SQL 的直挂/分组旧查询、连续注册索引、塔投影与 0xF704 位置回查，不替代在线增援校验。
 * 【上游入口与下游输出】UniversalStageRegression 驱动全库；StageRoomIntegrationRegression 驱动独立空档房间。
 * 【线程模型与不变量】只读声明和合成会话；不写掉落、不开塔结算、不将投影进度当作玩家真实通关。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不同触发顺序、缺高度与未命中均须保留，禁止猜测坐标或默认权重。
 */
package org.jfzr.world.stage;

import static org.jfzr.world.stage.UniversalStageRegression.require;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.function.BiConsumer;
import org.jfzr.combat.ChaosTower;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;

final class StageRegistryRegression {
  private StageRegistryRegression() {}

  static void run(UniversalStageCatalog catalog, Connection db, BiConsumer<String, Integer> count)
      throws Exception {
    int actors = 0;
    int registered = 0;
    int direct = 0;
    int nested = 0;
    for (var stage : catalog.records()) {
      if (catalog.ambiguousIds().contains(stage.id())) {
        require(stage.sectors().values().stream().allMatch(area -> area.triggers().isEmpty()),
            "ambiguous stage with waves cannot be indexed by name");
        count.accept("legacy_ambiguous_empty", stage.sectors().size());
        continue;
      }
      for (var area : stage.sectors().values()) {
        var groups = SdbSectorReader.waveGroups(db, stage.id(), area.id());
        require(groups.size() == area.triggers().size(),
            "missing legacy trigger " + stage.id() + "/" + area.id());
        int flat = direct(db, stage.id(), area.id());
        require(flat <= groups.size(), "unexpected direct rows");
        direct += flat;
        nested += groups.size() - flat;
        actors += compare(stage.id(), area, groups);
        registered++;
      }
    }
    count.accept("legacy_registered_sectors", registered);
    count.accept("legacy_direct_infos", direct);
    count.accept("legacy_grouped_infos", nested);
    count.accept("legacy_wave_registry", actors);
    count.accept("legacy_wave_index_frames", actors);
  }

  private static int direct(Connection db, String stage, String sector) throws Exception {
    long row = SdbSectorReader.sectorRowId(db, stage, sector);
    require(row >= 0, "missing registry sector");
    String sql = "SELECT count(*) FROM AdditionalNpcPopInfo WHERE _parent_table='Sector' AND _parent_row_id=?";
    try (var statement = db.prepareStatement(sql)) {
      statement.setString(1, Long.toString(row));
      try (var result = statement.executeQuery()) {
        require(result.next(), "missing direct group total");
        return result.getInt(1);
      }
    }
  }

  private static int compare(
      String stage, StageGraph.Sector area, List<SdbSectorReader.WaveGroup> groups) {
    var actual = groups.iterator();
    int index = area.initial().size();
    for (var expected : area.triggers().values()) {
      var row = actual.next();
      require(row.triggerIndex() == expected.key().group() && row.infoIndex() == expected.key().info()
          && row.repeatCount() == expected.repeats(), "wrong group/info/repeat in " + stage);
      var delay = new java.math.BigDecimal(row.repeatInterval()).movePointRight(9).longValueExact();
      var destroyed = row.triggerNpcId() == null ? "" : row.triggerNpcId().strip();
      require(delay == expected.intervalNanos() && destroyed.equals(expected.condition().destroyed()),
          "changed trigger condition in " + stage);
      var entries = row.entries().iterator();
      for (var pool : expected.pools()) {
        for (var actor : pool.population()) {
          var entry = entries.next();
          require(entry.registryIndex() == index && actor.npc().equals(entry.npcId())
              && actor.sourcePosition().equals(entry.position()) && entry.rate() == pool.weight(),
              "registry index, actor, position or weight drift in " + stage);
          indexed(index++);
        }
      }
      require(!entries.hasNext(), "unexpected legacy actor");
    }
    require(!actual.hasNext(), "unexpected legacy group");
    return index - area.initial().size();
  }

  private static void indexed(int index) {
    int serial = index + 1;
    var frame = StageBusinessFrames.buildPopPacket(index, serial, 42);
    var decoded = NpcSpawnCodec.decodeCreatePopInfoNpc(frame.body()).value();
    require(frame.opcode() == 0xF704 && decoded.index() == index && decoded.serial() == serial
        && decoded.stageMasterSerial() == 42, "legacy 0xF704 index not preserved");
  }

  static void room(GameContext context, Session session) throws Exception {
    indexedLocation(context, session, "RgEx_Village04", "Sector01");
    indexedLocation(context, session, "Ep01Stage01", "Sector03");
    var root = Path.of(context.config().resourceRoot());
    var tower = ChaosTower.plan(root);
    int waveCandidates = 0;
    for (var source : tower.pool()) {
      var area = context.stageInfos().catalog().sector(source.stage(), source.sector());
      require(area != null, "missing tower source");
      if (!area.triggers().isEmpty()) {
        waveCandidates++;
      }
    }
    int routes = 0;
    int actors = 0;
    int waves = 0;
    for (int tier : new java.util.TreeSet<>(tower.floors().keySet())) {
      var route = ChaosTower.create(context.database(), root, tier, new Random(127L + tier));
      for (int floor = 1; floor <= tower.floors().get(tier).size(); floor++) {
        require(route.number() == floor && tower.pool().contains(route.source()), "wrong tower branch");
        session.leaveStageRoom();
        session.currentStage(ChaosTower.ID);
        session.combatSector(route.source().sector());
        var serials = new HashSet<Integer>();
        require(route.spawn(session, true).isEmpty(), "wave before initial actors");
        actors += decoded(session, route.spawn(session, false), serials);
        require(route.spawn(session, false).isEmpty(), "initial wave replay");
        while (route.hasWave()) {
          actors += decoded(session, route.spawn(session, true), serials);
          waves++;
        }
        var area = context.stageInfos().catalog().sector(route.source().stage(), route.source().sector());
        require(!route.advance("missing_test_gate"), "invented tower gate");
        if (!route.last()) {
          require(!area.gates().isEmpty() && route.advance(area.gates().keySet().iterator().next()),
              "tower projected gate rejected");
        }
        routes++;
      }
    }
    System.out.println("TOWER_PROJECTION candidates=" + tower.pool().size() + " wave_sources=" + waveCandidates
        + " tiers=" + tower.floors().size() + " floors=" + routes + " actors=" + actors + " waves=" + waves
        + " combat=false settlement=false");
  }

  private static int decoded(Session session, List<Packet> frames, HashSet<Integer> serials) {
    require(!frames.isEmpty(), "empty projected group");
    for (var packet : frames) {
      var row = NpcSpawnCodec.decodeCreateNpc(packet.body()).value();
      require(packet.opcode() == 0x6D54 && row.serial() > 0 && serials.add(row.serial())
          && row.ownerSerial() == session.playerSerial() && row.npcId().equals(session.questNpcId(row.serial())),
          "projected tower actor identity");
    }
    return frames.size();
  }

  private static void indexedLocation(
      GameContext context, Session session, String stage, String sector) throws Exception {
    session.leaveStageRoom();
    session.currentStage(stage);
    session.combatSector(sector);
    var area = context.stageInfos().catalog().sector(stage, sector);
    var trigger = area.triggers().values().iterator().next();
    var actor = trigger.pools().getFirst().population().getFirst();
    int ordinal = area.initial().size();
    int serial = session.stageRoom().combat().baseSerial(ordinal);
    var frame = StageBusinessFrames.buildPopPacket(ordinal, serial, session.playerSerial());
    MonsterLootSync.noteSpawn(context, session, frame);
    require(actor.npc().equals(session.questNpcId(serial)), "legacy actor ID not registered");
    float[] point = session.lootPosition(serial);
    if (area.centerY() != null) {
      require(point != null && point[0] == (float) actor.position().x() && point[1] == area.centerY().floatValue()
          && point[2] == (float) actor.position().z(), "legacy actor position");
    } else {
      require(point == null, "missing native height was invented");
    }
    System.out.println("INDEXED_F704 stage=" + stage + " sector=" + sector + " index=" + ordinal
        + " actor_verified=true position_verified=" + (point != null)
        + " center_y_present=" + (area.centerY() != null));
  }
}
