/* 【模块职责】用实际 CN XML 与微型合成断言逐条核对世界领主静态目录和安全的不开赛视图。
 * 【上游入口与下游输出】读取指定真实资源根，输出独立实现可复查的语义行和原始时间。
 * 【线程模型与不变量】单进程顺序核对；所有负例使用内存生成的文档，不写入原件或真实库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不要删除重复或异常证据；不将合成配置、静态赛程当真实运行记录。
 */

package org.jfzr.world.zenithboss;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

public final class WorldBossCatalogRegression {
  private final WorldBossCatalog original;
  private final List<String> rows = new ArrayList<>();

  private WorldBossCatalogRegression(WorldBossCatalog original) {
    this.original = original;
  }

  public static void main(String[] args) throws Exception {
    long started = System.nanoTime();
    var catalog = WorldBossCatalog.load(Path.of(args[0])).orElseThrow();
    long load = System.nanoTime() - started;
    var checker = new WorldBossCatalogRegression(catalog);
    checker.original();
    checker.windows();
    int rejected = negatives();
    checker.documents(Path.of(args[1]));
    System.out.println("BOSS_CATALOG pid=" + ProcessHandle.current().pid() + " load_ns=" + load
        + " rows=" + checker.rows.size() + " negatives=" + rejected
        + " duplicate_tiers=" + catalog.duplicateTiers());
  }

  static void need(boolean ok, String context) {
    if (!ok) {
      throw new AssertionError(context);
    }
  }

  private void original() {
    need(original.enabled() && original.slots().size() == 1, "CN-only slot not loaded");
    need(original.encounters().size() == 4 && original.health().size() == 20, "Wrong boss or HP levels");
    need(original.health().get(1) == 110000000000000L && original.health().get(20) == 1000000000000000L,
        "HP was not a long");
    need(original.items().size() == 83 && original.tiers().size() == 20 && original.duplicateTiers() == 1,
        "Lost row, alias, or important identical repeat");
    need(original.tiers().get(11).equals(original.tiers().get(13)), "Duplicate range not normalized");
    need(original.tiers().get(11).damage().size() == 5 && original.tiers().get(11).rank().size() == 6,
        "World boss reward fields not all parsed");
  }

  private void windows() {
    var start = Instant.parse("2026-12-19T13:45:00Z");
    var before = WorldBossQueries.readView(Optional.of(original), start.minusNanos(1));
    var first = WorldBossQueries.readView(Optional.of(original), start);
    var last = WorldBossQueries.readView(Optional.of(original), start.plusSeconds(300).minusNanos(1));
    var after = WorldBossQueries.readView(Optional.of(original), start.plusSeconds(300));
    need(before.disposition() == WorldBossQueries.Disposition.UNSCHEDULED, "Window opened early");
    need(first.disposition() == WorldBossQueries.Disposition.SCHEDULED_NOT_AUTHORIZED,
        "Schedule was treated as owned activity");
    need(first.equals(last), "Window was not half-open");
    need(after.disposition() == WorldBossQueries.Disposition.UNSCHEDULED, "Window failed to expire");
    need(first.schedule().orElseThrow().minimumMembers() == 1, "Authored minimum was changed");
    need(before.schedule().orElseThrow().starts().equals(start), "Upcoming date or China calendar differs");
    need(after.schedule().orElseThrow().starts().equals(start.plusSeconds(604_800)), "Wrong next-week selection");
    var utc = original.scheduledWindow(start, ZoneOffset.UTC).orElseThrow();
    need(utc.starts().equals(start.plusSeconds(8 * 3600L)), "Explicit zone ignored");
    var missing = WorldBossQueries.readView(Optional.empty(), start);
    need(missing.disposition() == WorldBossQueries.Disposition.NO_CATALOG,
        "Missing catalog opened an activity");
    var other = parse(fixture().replace("value='true'", "value='false'"));
    need(other.scheduledWindow(start, ZoneOffset.UTC).isEmpty(), "Disabled schedule was advertised");
  }

  private void documents(Path output) throws Exception {
    add("source", original.sourceSha256(), original.enabled(), original.duplicateTiers());
    add("options", original.divideFactor(), original.elemental(), original.physical(), original.updateInterval());
    for (var slot : original.slots()) {
      add("slot", slot.day(), slot.start(), slot.seconds(), slot.minimumMembers());
    }
    for (var encounter : original.encounters().values()) {
      add("boss", encounter.index(), encounter.stage(), encounter.npc());
    }
    original.health().forEach((key, hp) -> add("hp", key, hp));
    original.items().forEach((key, item) -> add("item", key, item.id(), item.quantity()));
    for (var level : new TreeSet<>(original.tiers().keySet())) {
      var tier = original.tiers().get(level);
      if (tier.level().first() == level) {
        tier(tier);
      }
    }
    rows.sort(String::compareTo);
    Files.write(output, rows, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
  }

  private void tier(WorldBossCatalog.Rewards tier) {
    var lv = tier.level();
    add("tier", lv.first(), lv.last(), tier.finish());
    tier.damage().forEach((key, id) -> keyed("damage", lv, key, id));
    tier.guild().forEach((key, id) -> keyed("guild", lv, key, id));
    tier.rank().forEach(band -> ranged("rank", lv, band));
    tier.percentile().forEach(band -> ranged("percentile", lv, band));
  }

  private void keyed(String kind, WorldBossCatalog.Range level, int key, String id) {
    add(kind, level.first(), level.last(), key, id);
  }

  private void ranged(String kind, WorldBossCatalog.Range level, WorldBossCatalog.RankBand band) {
    add(kind, level.first(), level.last(), band.range().first(), band.range().last(), band.reward());
  }

  private void add(String name, Object... values) {
    var row = new StringBuilder(name);
    for (Object value : values) {
      row.append('\t').append(value);
    }
    rows.add(row.toString());
  }

  private static int negatives() {
    String xml = fixture();
    var valid = parse(xml);
    need(valid.tiers().size() == 1 && valid.health().get(1) == Long.MAX_VALUE, "Synthetic long HP truncated");
    var changes = Map.ofEntries(
        Map.entry("value='true'", "value='maybe'"),
        Map.entry("value='300'", "value='0'"),
        Map.entry("value='(21,45)'", "value='(24,00)'"),
        Map.entry("value='9223372036854775807'", "value='9223372036854775808'"),
        Map.entry("value='200'", "value='0'"),
        Map.entry("<PhysicalBonusRate value='1'/>", "<PhysicalBonusRate value='NaN'/>"),
        Map.entry("<FinishRewardId value='Finish'/>", "<FinishRewardId value='NoSuchReward'/>"),
        Map.entry("<Range value='(1,1)'/>", "<Range value='(1,2)'/>"),
        Map.entry("value='Tuesday'", "value='Wednesday'"),
        Map.entry("<UpdateInterval value='1'/>", "<UpdateInterval value='-1'/>"),
        Map.entry("<HpPerLevel>", "<HpPerLevel><item><key value='1'/><value value='5'/></item>"),
        Map.entry("<allm>", "<!DOCTYPE allm [<!ELEMENT allm ANY>]><allm>"),
        Map.entry("</RewardItems>", "<item><key value='Other'/><value/></item></RewardItems>"));
    int count = 0;
    for (var delta : changes.entrySet()) {
      need(xml.contains(delta.getKey()), "Unapplied intervention");
      reject(xml.replace(delta.getKey(), delta.getValue()));
      count++;
    }
    return count;
  }

  private static void reject(String input) {
    try {
      parse(input);
      throw new AssertionError("Invalid world boss input accepted");
    } catch (IllegalArgumentException expected) {
      need(expected.getMessage() != null, "Missing input failure reason");
    }
  }

  private static WorldBossCatalog parse(String xml) {
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static String fixture() {
    return """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='synthetic'/><Cautions value='synthetic'/><StageId value='Synthetic_Stage'/>
            <NpcId value='Synthetic_Npc'/><BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='9223372036854775807'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='Finish'/>
            <DamageRewards><item><key value='0'/><value value='Finish'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='Finish'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='Finish'/></item>
            </PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='Finish'/></item>
            </PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems><item><key value='Finish'/><value><key value='Synthetic_Item'/><value value='1'/></value>
          </item></RewardItems>
        </WorldBossInfo></allm>
        """;
  }

  static WorldBossCatalog buildPercentileCatalog(String percentBandsXml) {
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList>
            <item><key value='0'/><value>
              <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
              <BackImagePath value=''/><BossImagePath value=''/>
            </value></item>
            <item><key value='1'/><value>
              <Name value='s2'/><Cautions value='s2'/><StageId value='S2'/><NpcId value='N2'/>
              <BackImagePath value=''/><BossImagePath value=''/>
            </value></item>
          </BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='FinishR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='FinishR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards>
              %s
            </PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='Pct10'/><value><key value='Item_Pct10'/><value value='5'/></value></item>
            <item><key value='Pct50'/><value><key value='Item_Pct50'/><value value='3'/></value></item>
            <item><key value='Pct100'/><value><key value='Item_Pct100'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(percentBandsXml);
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
  }
}
