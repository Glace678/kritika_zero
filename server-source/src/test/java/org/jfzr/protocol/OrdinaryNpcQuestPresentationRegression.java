// 【职责】验证自有普通怪物和任务展示值的构造、编码、回读及拒收。
// 【输入输出】自造普通 NPC 记录、任务快照及自有练习时间轴；输出原新编码摘要。
// 【不变量】生命、序号、状态顺序、变化计数和拒绝原因必须保持一致。
// 【复核】只核查本机自有组件，不宣称原版客户端或在线游戏验证。
package org.jfzr.protocol;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.pvp.arena.PracticeTimebox;

public final class OrdinaryNpcQuestPresentationRegression {
  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private static void rejected(Runnable operation, String reason) {
    try {
      operation.run();
    } catch (IllegalArgumentException failure) {
      require(reason.equals(failure.getMessage()), "ordinary rejection differs: " + failure);
      return;
    }
    throw new AssertionError("accepted invalid ordinary value");
  }

  private static void npc(MessageDigest digest) {
    var actor = NpcSpawnCodec.wave("OwnedNpc", "Spawn", 100, 20, 1, 2, 0, 1, 0, 1200, 1, 1, 1);
    byte[] explicit = NpcSpawnCodec.encode(actor);
    require(actor.equals(NpcSpawnCodec.decodeCreateNpc(explicit).value()), "explicit actor");
    digest.update(explicit);
    Map<Integer, Double> states = new LinkedHashMap<>();
    states.put(8, 14.0);
    states.put(2, 9.0);
    var buffs = NpcSpawnCodec.Buffs.empty();
    var indexed = new NpcSpawnCodec.CreatePopInfoNpc(3, 100, 9, 12, -1, 1200, 700, null, buffs, states);
    states.clear();
    require(indexed.statusBundle().size() == 2, "status snapshot immutability");
    byte[] initial = NpcSpawnCodec.encode(indexed);
    var decoded = NpcSpawnCodec.decodeCreatePopInfoNpc(initial);
    require(indexed.equals(decoded.value()), "indexed actor");
    require(Arrays.equals(initial, NpcSpawnCodec.encode(decoded.value())), "indexed wire");
    digest.update(initial);
    rejected(() -> new NpcSpawnCodec.Vec2(Float.NaN, 1), "Nonfinite vector");
    rejected(() -> new NpcSpawnCodec.Vec3(1, 1, Float.POSITIVE_INFINITY), "Nonfinite vector");
    rejected(() -> new NpcSpawnCodec.BuffInstance("Bad\u0000", 1, 1, 1, 1, 1, 1, 1, 1),
        "Invalid wire string");
    rejected(() -> new NpcSpawnCodec.CreatePopInfoNpc(3, 100, 9, 12, 1, 1200, 700, null, buffs, Map.of()),
        "Scale condition does not match MiscIndex");
    rejected(() -> new NpcSpawnCodec.CreatePopInfoNpc(3, 100, 9, 12, -1, 1200, 700, null, buffs,
        Map.of(1, Double.NaN)), "Invalid status bundle");
  }

  private static void quest(MessageDigest digest) {
    var first = new QuestDao.Objective("KillNpc", "OwnedA", 10, 4, "");
    var second = new QuestDao.Objective("KillNpc", "OwnedB", 3, 0, "");
    var active = new QuestDao.Active("OwnedQuest", "ACCEPTED", List.of(first, second));
    byte[] one = QuestCodec.genericNpcProgress("OwnedPlayer", active, List.of(first));
    byte[] two = QuestCodec.genericNpcProgress("OwnedPlayer", active, List.of(first, second));
    byte[] reversed = QuestCodec.genericNpcProgress("OwnedPlayer", active, List.of(second, first));
    require(two.length > one.length && !Arrays.equals(two, reversed), "ordered objective changes");
    for (byte[] bytes : List.of(one, two, reversed)) {
      digest.update(bytes);
    }
    rejected(() -> QuestCodec.genericNpcProgress("OwnedPlayer", active, List.of()),
        "Missing changed NPC condition");
    var outside = new QuestDao.Objective("KillNpc", "OwnedC", 1, 0, "");
    rejected(() -> QuestCodec.genericNpcProgress("OwnedPlayer", active, List.of(outside)),
        "Changed NPC objective does not match active snapshot");
  }

  private static void practice() {
    PracticeTimebox practice = new PracticeTimebox();
    require(practice.tick() == 0 && practice.oldest() == 0 && practice.generation() == 0,
        "new own practice timeline");
    for (int index = 0; index < 64; index++) {
      require(practice.step(0, 0), "ordinary practice frame");
    }
    require(practice.tick() == 64 && practice.oldest() == 0, "retained ordinary practice frames");
  }

  public static void main(String[] args) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    npc(digest);
    quest(digest);
    practice();
    System.out.println("OWNED_NPC_QUEST_PRESENTATION regular-and-refused "
        + HexFormat.of().formatHex(digest.digest()));
  }
}
