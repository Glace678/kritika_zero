// 【模块职责】专项回归验证城镇木桩 DPS 多库隔离、安全清零、线上场景/增量校验及怪物波次竞速榜分页与搜索。
// 【上游入口与下游输出】通过 P12WaveRouter 派发 0x140C / 0xC215 / 0xE252 报文，验证 P12CombatStageService 与 StageLobbyStateStore。
// 【线程模型与不变量】独立临时 SQLite 库单线程执行，退出时关闭批写引擎、清理 DB 缓存并删除临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】只读前置依赖（本边界内不越界修改）：StageG12LifecycleBridge 的 SYNC_BATCH_LIMIT=128 懒同步截断与启发式造数、p12_wire_schemas.tsv 中 0xE252 S2C 映射。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class VillageDpsAndMonsterWaveRegression {
  private static int assertions;

  private VillageDpsAndMonsterWaveRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("城镇木桩与波次榜回归失败: " + label);
    }
  }

  private static Session makeOfflineSession(int charId, String name) {
    Session session = new Session("vdps-off-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Session makeOnlineSession(EmbeddedChannel channel, int charId, String name) {
    Session session = new Session("vdps-on-" + charId, channel, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "派发成功 op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(sink.size() == 1, "单条回包 op=0x" + Integer.toHexString(opcode));
    byte[] replyBody = sink.get(0).body();
    if (StageRankingStore.supportsStageRank(opcode)) {
      return decodeRankReply(schema, replyBody);
    }
    return P12BinaryWireCodec.decodeReply(schema, replyBody);
  }

  private static Map<String, Object> decodeRankReply(
      P12BinaryWireCodec.RouteSchema schema, byte[] body) {
    PacketReader reader = new PacketReader(body);
    LinkedHashMap<String, Object> decoded = new LinkedHashMap<>();
    for (P12BinaryWireCodec.FieldSpec field : schema.fields()) {
      decoded.put(field.name(), readRankField(field, reader));
    }
    check(reader.remaining() == 0, "波次榜回包无尾部残留字节");
    return decoded;
  }

  private static Object readRankField(P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    return switch (field.type()) {
      case "bool" -> reader.u8() != 0;
      case "u8", "i8" -> reader.u8();
      case "u16", "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      case "u64", "i64" -> reader.u64();
      case "wstring" -> readWideString(reader);
      case "date_time" -> {
        check(reader.u16() == field.tag16(), "date_time tag");
        check(reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "date_time type");
        yield reader.u64();
      }
      case "struct_hdr" -> {
        check(reader.u16() == field.tag16(), "struct tag");
        check(reader.u16() == field.type16(), "struct type");
        yield field.tag16() + ":" + field.type16();
      }
      case "array" -> readMonsterWaveArray(field, reader);
      default -> throw new IllegalArgumentException("不支持的测试字段类型: " + field.type());
    };
  }

  private static List<Map<String, Object>> readMonsterWaveArray(
      P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    check(reader.u16() == field.tag16(), "array tag");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array type");
    int count = (int) reader.u32();
    List<Map<String, Object>> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "波次榜条目 tag");
      check(reader.u16() == StageRankingStore.MONSTER_WAVE_RANK_ELEM_TYPE16, "波次榜条目 type16");
      LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
      entry.put("RankNumber", reader.u32());
      entry.put("OidPlayer", reader.u64());
      entry.put("PlayerId", readWideString(reader));
      entry.put("Level", reader.u32());
      entry.put("AttackPowerForSecond", reader.u64());
      entry.put("Point", reader.u32());
      entry.put("IsOvercome", reader.u8() != 0);
      items.add(entry);
    }
    return items;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= reader.remaining(), "合法 wstring 长度");
    byte[] raw = reader.bytes(codeUnits * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "wstring 以 NUL 结尾");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> asRankList(Map<String, Object> map, String key) {
    return (List<Map<String, Object>>) map.get(key);
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static int asInt(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static void verifyMultiDbIsolation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-vdps-iso-");
    Path pathA = dir.resolve("dbA.db");
    Path pathB = dir.resolve("dbB.db");
    Database dbA = new Database(pathA.toString());
    Database dbB = new Database(pathB.toString());
    try {
      P12WaveStateDao daoA = new P12WaveStateDao(dbA);
      P12WaveStateDao daoB = new P12WaveStateDao(dbB);
      Session heroA = makeOfflineSession(801, "IsoHeroA");
      Session heroB = makeOfflineSession(801, "IsoHeroB");

      dispatchAndDecode(
          dbA, heroA, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(77777L).toByteArray());
      check(P12CombatStageService.peakVillageDps(daoA, 801) == 77777L, "dbA 峰值落库 77777");
      check(P12CombatStageService.currentVillageDps(daoA, 801) == 77777L, "dbA 实时值落库 77777");
      check(P12CombatStageService.peakVillageDps(daoB, 801) == 0L, "dbB 同 characterId 不受 dbA 污染");
      check(P12CombatStageService.currentVillageDps(daoB, 801) == 0L, "dbB 实时值保持 0");

      dispatchAndDecode(
          dbB, heroB, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(33333L).toByteArray());
      check(P12CombatStageService.peakVillageDps(801) == 33333L, "兼容静态 peakVillageDps 绑定最近活跃 dbB");
      check(P12CombatStageService.peakVillageDps(daoA, 801) == 77777L, "dbA 峰值不受 dbB 覆盖");
      check(P12CombatStageService.peakVillageDps(daoB, 801) == 33333L, "dbB 峰值独立为 33333");

      P12CombatStageService.resetVillageDpsPeak(dbB);
      check(P12CombatStageService.peakVillageDps(daoA, 801) == 77777L, "驱逐 dbB 缓存不影响 dbA");
      P12CombatStageService.resetVillageDpsPeak(daoA, 801);
      check(P12CombatStageService.peakVillageDps(daoA, 801) == 0L, "显式 resetVillageDpsPeak 清零 dbA 峰值");
      check(P12CombatStageService.currentVillageDps(daoA, 801) == 0L, "显式 resetVillageDpsPeak 同步清零实时值");
    } finally {
      cleanupDb(dbA, pathA);
      cleanupDb(dbB, pathB);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyVillageDpsResetAndOnlineGuards(Database db, P12WaveStateDao dao) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = makeOnlineSession(channel, 802, "TownDummyHero");
      online.currentStage("Ep01Village01");

      Map<String, Object> first = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(50000L).toByteArray());
      check(asLong(first, "Value") == 50000L
          && P12CombatStageService.currentVillageDps(dao, 802) == 50000L
          && P12CombatStageService.peakVillageDps(dao, 802) == 50000L,
          "城镇木桩首次上报同时更新实时值与历史峰值");

      Map<String, Object> lower = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(30000L).toByteArray());
      check(asLong(lower, "Value") == 30000L
          && P12CombatStageService.currentVillageDps(dao, 802) == 30000L
          && P12CombatStageService.peakVillageDps(dao, 802) == 50000L,
          "较低木桩实时值解耦落库且不降低历史峰值");

      Map<String, Object> zeroReset = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(0L).toByteArray());
      check(asLong(zeroReset, "Value") == 0L
          && P12CombatStageService.currentVillageDps(dao, 802) == 0L
          && P12CombatStageService.peakVillageDps(dao, 802) == 50000L,
          "发送 0L 安全清零当前会话木桩统计且保留历史峰值");

      Map<String, Object> afterReset = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(42000L).toByteArray());
      check(asLong(afterReset, "Value") == 42000L
          && P12CombatStageService.currentVillageDps(dao, 802) == 42000L
          && P12CombatStageService.peakVillageDps(dao, 802) == 50000L,
          "清零后可重新累计木桩会话 DPS");

      P12CombatStageService.resetVillageDpsSession(dao, 802);
      check(P12CombatStageService.currentVillageDps(dao, 802) == 0L
          && P12CombatStageService.peakVillageDps(dao, 802) == 50000L,
          "专用 resetVillageDpsSession 入口清零会话值且保留历史峰值");

      long spike = StageLobbyStateStore.MAX_ONLINE_VILLAGE_DPS_DELTA + 1L;
      Map<String, Object> spikeReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(spike).toByteArray());
      check(asLong(spikeReply, "Value") == 50000L
          && P12CombatStageService.currentVillageDps(dao, 802) == 0L
          && P12CombatStageService.peakVillageDps(dao, 802) == 50000L,
          "线上单步异常增量被拒且不污染峰值");

      verifyNonTownRejection(db, dao, online);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNonTownRejection(Database db, P12WaveStateDao dao, Session online) {
    String[] blockedScenes = {
      null, "", "   ", "Ep01Stage01", "Arena_Village01", "MonsterWave_Town01",
      "Pvp_Lobby01", "Raid_Town01", "ChaosTower_Lobby01", "Bad Town;drop"
    };
    for (String scene : blockedScenes) {
      online.currentStage(scene);
      Map<String, Object> reply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(88000L).toByteArray());
      check(asLong(reply, "Value") == 50000L
          && P12CombatStageService.peakVillageDps(dao, 802) == 50000L
          && P12CombatStageService.currentVillageDps(dao, 802) == 0L,
          "非城镇场景发送 0x140C 被拒: " + scene);
    }
    online.currentStage("Ep01Stage01");
    Map<String, Object> dungeonZero = dispatchAndDecode(
        db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(0L).toByteArray());
    check(asLong(dungeonZero, "Value") == 50000L, "副本内发送 0L 被拒并返回历史峰值");
  }

  private static void verifyMonsterWavePaginationAndSearch(Database db, P12WaveStateDao dao) {
    check(StageRankingStore.recordMonsterWaveClear(dao, 901, "WaveTieA", 1, 70, 25, 20000, 60000L, 50000L, true), "seed 901");
    check(StageRankingStore.recordMonsterWaveClear(dao, 902, "WaveTieB", 2, 70, 25, 20000, 60000L, 50000L, true), "seed 902 tie");
    check(StageRankingStore.recordMonsterWaveClear(dao, 903, "WaveThird", 3, 69, 25, 20000, 65000L, 48000L, true), "seed 903");
    check(StageRankingStore.recordMonsterWaveClear(dao, 904, "WaveFourth", 4, 68, 22, 18000, 55000L, 45000L, false), "seed 904");
    check(StageRankingStore.recordMonsterWaveClear(dao, 905, "WaveFifth", 5, 67, 20, 16000, 50000L, 42000L, false), "seed 905");

    Session third = makeOfflineSession(903, "WaveThird");
    Session unranked = makeOfflineSession(999, "WaveUnranked");

    Map<String, Object> page1 = dispatchAndDecode(
        db, third, P12CombatStageService.OP_MONSTER_WAVE_RANK, new PacketWriter().u32(1).u32(2).toByteArray());
    List<Map<String, Object>> list1 = asRankList(page1, "Top100RankList");
    check(asLong(page1, "TotalRankCount") == 5L && asLong(page1, "PageIndex") == 1L
        && asLong(page1, "PageCount") == 3L && asLong(page1, "RankNumber") == 3L,
        "0xC215 第 1 页分页元信息与自身并列后排名正确");
    check(list1.size() == 2 && asLong(list1.get(0), "RankNumber") == 1L
        && asLong(list1.get(1), "RankNumber") == 1L
        && "WaveTieA".equals(list1.get(0).get("PlayerId"))
        && "WaveTieB".equals(list1.get(1).get("PlayerId")),
        "0xC215 第 1 页并列第 1 名正确");

    Map<String, Object> page2 = dispatchAndDecode(
        db, third, P12CombatStageService.OP_MONSTER_WAVE_RANK, new PacketWriter().u32(2).u32(2).toByteArray());
    List<Map<String, Object>> list2 = asRankList(page2, "Top100RankList");
    check(asLong(page2, "PageIndex") == 2L && list2.size() == 2
        && asLong(list2.get(0), "RankNumber") == 3L && "WaveThird".equals(list2.get(0).get("PlayerId"))
        && asLong(list2.get(1), "RankNumber") == 4L && "WaveFourth".equals(list2.get(1).get("PlayerId")),
        "0xC215 第 2 页跳过并列第 2 名返回第 3、4 名");

    Map<String, Object> page3 = dispatchAndDecode(
        db, unranked, P12CombatStageService.OP_MONSTER_WAVE_RANK, new PacketWriter().u32(3).u32(2).toByteArray());
    List<Map<String, Object>> list3 = asRankList(page3, "Top100RankList");
    check(asLong(page3, "PageIndex") == 3L && asLong(page3, "RankNumber") == 0L
        && Boolean.FALSE.equals(page3.get("IsMyRank"))
        && list3.size() == 1 && asLong(list3.get(0), "RankNumber") == 5L,
        "0xC215 第 3 页与未上榜玩家 RankNumber=0 正确");

    Map<String, Object> searchTie = dispatchAndDecode(
        db, third, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("WaveTieB"));
    check(asInt(searchTie, "Result") == 0 && asLong(searchTie, "RankNumber") == 1L
        && "WaveTieB".equals(searchTie.get("PlayerId")) && Boolean.FALSE.equals(searchTie.get("IsMyRank")),
        "0xE252 精确搜索并列第 1 名 WaveTieB 正确");

    Map<String, Object> searchSelf = dispatchAndDecode(
        db, third, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("WaveThird"));
    check(asInt(searchSelf, "Result") == 0 && asLong(searchSelf, "RankNumber") == 3L
        && "WaveThird".equals(searchSelf.get("PlayerId")) && Boolean.TRUE.equals(searchSelf.get("IsMyRank")),
        "0xE252 精确搜索自身 WaveThird 返回 RankNumber=3 IsMyRank=true");

    Map<String, Object> searchMiss = dispatchAndDecode(
        db, unranked, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("NoSuchWavePlayer"));
    check(asInt(searchMiss, "Result") == 1 && asLong(searchMiss, "RankNumber") == 0L
        && asRankList(searchMiss, "Top100RankList").isEmpty(),
        "0xE252 搜索未上榜玩家返回 Result=1 RankNumber=0 且列表为空");
  }

  private static void cleanupDb(Database db, Path dbPath) throws Exception {
    P12CombatStageService.resetVillageDpsPeak(db);
    P12WaveRouter.shutdownBatchEngine(db);
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    verifyMultiDbIsolation();
    Path dir = Files.createTempDirectory("jfzr-vdps-mw-");
    Path dbPath = dir.resolve("vdps-mw.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyVillageDpsResetAndOnlineGuards(db, dao);
      verifyMonsterWavePaginationAndSearch(db, dao);
      System.out.println("{\"villageDpsAndMonsterWaveAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      cleanupDb(db, dbPath);
      Files.deleteIfExists(dir);
    }
  }
}
