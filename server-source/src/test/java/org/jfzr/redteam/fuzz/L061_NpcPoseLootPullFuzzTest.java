// 【模块职责】只读实弹复现 c76e293b7 上 TownServiceRouter -> StageCombatCoordinator.applyNpcPositionSample 拉怪吸物绕过，并压测 L061_NpcPoseLootPullGuard 边界与零误杀。
// 【上游入口与下游输出】调用真实 StageCombatState.observeMotion、MonsterLootSync.notePosition 与 L061_NpcPoseLootPullGuard，输出断言统计与 PASS/FAIL 退出码。
// 【线程模型与不变量】单线程离线隔离 SQLite 与会话状态，不改动生产数据；结束后恢复 NpcClassifier 绑定并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_NpcPoseLootPullGuard 或 StageCombatCoordinator.applyNpcPositionSample 后须复跑本类。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L061_NpcPoseLootPullGuard;
import org.jfzr.session.Session;

public final class L061_NpcPoseLootPullFuzzTest {
  private static final int PLAYER_SERIAL = 1001;
  private static final int NPC_SERIAL = 6001;
  private static final int OP_WAVE_SPAWN = 27988;
  private static final int OP_POSITION_SYNC_1E82 = 7810;
  private static final int OP_SIMPLE_MOVE_A8B2 = 43186;
  private static int assertions = 0;

  private L061_NpcPoseLootPullFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l061-pose-pull-fuzz-");
    Database db = new Database(tempDir.resolve("l061_pose_pull.db").toString());
    try {
      seedHostileNpcMetadata(db);
      case1ReproduceBaseline4094And20StepBypass();
      case2GuardBlocks4094PullAnd20StepDrag();
      case3GuardBlocksMalformedBoundsAndUnanchored();
      case4GuardAcceptsLegitimateComboKnockback();
      case5EdgeCasesSectorWaveSessionAndSerialReuse();
      case6RandomizedFuzz300Rounds();
      System.out.println(
          "ALL L061_NpcPoseLootPullFuzzTest CHECKS PASSED (assertions=" + assertions + ")");
    } finally {
      NpcClassifier.bindDatabase(null);
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static void case1ReproduceBaseline4094And20StepBypass() {
    Session s4094 = newCombatSession("l061-base-4094", 101, "run-base-1", "Sector01");
    spawnHostileNpcInSessionRoom(s4094, NPC_SERIAL, 3000f, 5f, 3000f);
    Packet pull1E82 = packet1E82(NPC_SERIAL, 105f, 5f, 105f);
    replayTownNotePositionOrder(s4094, pull1E82);
    checkPos(
        s4094.lootPosition(NPC_SERIAL),
        105f,
        5f,
        105f,
        "基线 0x1E82 单步 4094 单位拉怪应覆写 session.lootPosition 且 MonsterLootSync 未回滚");

    Session sA8B2 = newCombatSession("l061-base-a8b2", 102, "run-base-2", "Sector01");
    spawnHostileNpcInSessionRoom(sA8B2, NPC_SERIAL, 3000f, 5f, 3000f);
    replayTownNotePositionOrder(sA8B2, packetA8B2(NPC_SERIAL, 105f, 5f, 105f));
    checkPos(
        sA8B2.lootPosition(NPC_SERIAL),
        105f,
        5f,
        105f,
        "基线 0xA8B2 单步 4094 单位拉怪应覆写 session.lootPosition");

    Session s20 = newCombatSession("l061-base-20step", 103, "run-base-3", "Sector01");
    spawnHostileNpcInSessionRoom(s20, NPC_SERIAL, 5000f, 0f, 5000f);
    for (int step = 1; step <= 20; step++) {
      float nextX = 5000f - step * 240f;
      replayTownNotePositionOrder(s20, packet1E82(NPC_SERIAL, nextX, 0f, 5000f));
    }
    checkPos(
        s20.lootPosition(NPC_SERIAL),
        200f,
        0f,
        5000f,
        "基线 20 步渐进拉怪 (4800 单位) 应绕过 1200 漂移上限并覆写至 (200,0,5000)");
    System.out.println("  [OK] Case 1: 基线单步 4094 单位与 20 步渐进拉怪绕过实弹复现成功");
  }

  private static void case2GuardBlocks4094PullAnd20StepDrag() {
    Session s1 = newCombatSession("l061-guard-4094", 201, "run-g1", "Sector01");
    check(
        L061_NpcPoseLootPullGuard.recordSpawnAnchor(s1, NPC_SERIAL, new float[] {3000f, 5f, 3000f}),
        "注册初始刷怪锚点必须成功");

    List<LootPositionCodec.Position> p1E82 =
        LootPositionCodec.read(OP_POSITION_SYNC_1E82, packet1E82(NPC_SERIAL, 105f, 5f, 105f).body());
    boolean ok1E82 =
        L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s1, p1E82.get(0).serial(), s1.lootPosition(NPC_SERIAL), p1E82.get(0).vector());
    check(!ok1E82, "胶囊必须拦截 0x1E82 单步 4094 单位拉怪");
    checkPos(s1.lootPosition(NPC_SERIAL), 3000f, 5f, 3000f, "拦截后落点必须保持 (3000,5,3000)");

    List<LootPositionCodec.Position> pA8B2 =
        LootPositionCodec.read(OP_SIMPLE_MOVE_A8B2, packetA8B2(NPC_SERIAL, 105f, 5f, 105f).body());
    boolean okA8B2 =
        L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s1, pA8B2.get(0).serial(), s1.lootPosition(NPC_SERIAL), pA8B2.get(0).vector());
    check(!okA8B2, "胶囊必须拦截 0xA8B2 单步 4094 单位拉怪");
    checkPos(L061_NpcPoseLootPullGuard.spawnAnchor(s1, NPC_SERIAL), 3000f, 5f, 3000f, "锚点不可漂移");

    Session s2 = newCombatSession("l061-guard-20step", 202, "run-g2", "Sector01");
    L061_NpcPoseLootPullGuard.recordSpawnAnchor(s2, NPC_SERIAL, new float[] {5000f, 0f, 5000f});
    int accepted = 0;
    for (int step = 1; step <= 20; step++) {
      float nextX = 5000f - step * 240f;
      if (L061_NpcPoseLootPullGuard.acceptNpcLootPose(
          s2, NPC_SERIAL, s2.lootPosition(NPC_SERIAL), new float[] {nextX, 0f, 5000f})) {
        accepted++;
      }
    }
    check(accepted == 5, "20 步 x 240 单位渐进拉怪仅可放行前 5 步 (1200 上限)，实际=" + accepted);
    checkPos(s2.lootPosition(NPC_SERIAL), 3800f, 0f, 5000f, "渐进拉怪最终落点必须停在 3800");

    check(
        !L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s2, NPC_SERIAL, s2.lootPosition(NPC_SERIAL), new float[] {3800f, 251f, 5000f}),
        "单步垂直位移 > 250 必须被拒绝");
    check(
        L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s2, NPC_SERIAL, s2.lootPosition(NPC_SERIAL), new float[] {3800f, 200f, 5000f}),
        "单步垂直 200 在限值内应放行");
    check(
        !L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s2, NPC_SERIAL, s2.lootPosition(NPC_SERIAL), new float[] {3800f, 301f, 5000f}),
        "累计垂直漂移 > 300 必须被拒绝");
    System.out.println("  [OK] Case 2: 胶囊 100% 拦截 4094 单步拉怪、20 步渐进拉怪与垂直超限");
  }

  private static void case3GuardBlocksMalformedBoundsAndUnanchored() {
    Session s = newCombatSession("l061-guard-bounds", 301, "run-g3", "Sector01");
    L061_NpcPoseLootPullGuard.recordSpawnAnchor(s, NPC_SERIAL, new float[] {1000f, 10f, 1000f});

    float[][] badVectors = {
      null,
      new float[] {1000f, 10f},
      new float[] {1000f, 10f, 1000f, 0f},
      new float[] {Float.NaN, 10f, 1000f},
      new float[] {1000f, Float.POSITIVE_INFINITY, 1000f},
      new float[] {1000f, 10f, Float.NEGATIVE_INFINITY},
      new float[] {(float) L061_NpcPoseLootPullGuard.MAX_WORLD_COORD + 1f, 10f, 1000f},
      new float[] {-(float) L061_NpcPoseLootPullGuard.MAX_WORLD_COORD - 1f, 10f, 1000f},
      new float[] {1000f, 10_001f, 1000f},
      new float[] {1000f, -10_001f, 1000f}
    };
    for (float[] bad : badVectors) {
      boolean ok =
          L061_NpcPoseLootPullGuard.acceptNpcLootPose(s, NPC_SERIAL, s.lootPosition(NPC_SERIAL), bad);
      check(!ok, "非法/非有限/越界坐标必须被拒绝: " + Arrays.toString(bad));
    }
    checkPos(s.lootPosition(NPC_SERIAL), 1000f, 10f, 1000f, "非法上报后必须保留原权威落点");
    checkPos(
        L061_NpcPoseLootPullGuard.spawnAnchor(s, NPC_SERIAL),
        1000f,
        10f,
        1000f,
        "非法上报后必须保留原权威锚点");

    int unanchoredSerial = 9999;
    check(
        !L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s, unanchoredSerial, null, new float[] {50f, 0f, 50f}),
        "未锚定 NPC 上报必须 fail-closed 拒绝");
    check(s.lootPosition(unanchoredSerial) == null, "未锚定 NPC 被拒后不可写入 lootPosition");
    check(
        !L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            null, NPC_SERIAL, new float[] {0f, 0f, 0f}, new float[] {1f, 0f, 1f}),
        "null session 必须拒绝");
    check(
        !L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s, 0, new float[] {0f, 0f, 0f}, new float[] {1f, 0f, 1f}),
        "serial=0 必须拒绝");
    System.out.println("  [OK] Case 3: NaN/Infinity/世界坐标越界/畸形数组/未锚定 NPC 100% 拦截");
  }

  private static void case4GuardAcceptsLegitimateComboKnockback() {
    Session s = newCombatSession("l061-guard-combo", 401, "run-g4", "Sector01");
    L061_NpcPoseLootPullGuard.recordSpawnAnchor(s, NPC_SERIAL, new float[] {2000f, 0f, 2000f});

    float[][] comboTrajectory = {
      {2140f, 45f, 2060f},
      {2290f, 120f, 2110f},
      {2460f, 210f, 2180f},
      {2620f, 280f, 2240f},
      {2780f, 150f, 2310f},
      {2900f, 0f, 2360f}
    };
    for (float[] step : comboTrajectory) {
      boolean ok =
          L061_NpcPoseLootPullGuard.acceptNpcLootPose(
              s, NPC_SERIAL, s.lootPosition(NPC_SERIAL), step);
      check(ok, "合法连招浮空击退必须 100% 放行: " + Arrays.toString(step));
      checkPos(s.lootPosition(NPC_SERIAL), step[0], step[1], step[2], "合法击退后落点应同步推进");
    }
    checkPos(
        L061_NpcPoseLootPullGuard.spawnAnchor(s, NPC_SERIAL),
        2000f,
        0f,
        2000f,
        "合法连招期间出生锚点不可被漂移");

    Session sEdge = newCombatSession("l061-guard-exact-edge", 402, "run-g4b", "Sector01");
    L061_NpcPoseLootPullGuard.recordSpawnAnchor(sEdge, NPC_SERIAL, new float[] {0f, 0f, 0f});
    check(
        L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            sEdge, NPC_SERIAL, sEdge.lootPosition(NPC_SERIAL), new float[] {350f, 250f, 0f}),
        "精确贴近单步上限 (350H, 250V) 必须放行");
    System.out.println("  [OK] Case 4: 合法连招浮空击退与精确边界值 100% 放行，零误杀");
  }

  private static void case5EdgeCasesSectorWaveSessionAndSerialReuse() {
    Session s = newCombatSession("l061-edge", 501, "run-g5", "Sector01");
    L061_NpcPoseLootPullGuard.recordSpawnAnchor(s, NPC_SERIAL, new float[] {1000f, 0f, 1000f});

    // 同扇区新波次复用同一 serial：先 resetWave，再在远处刷新怪首帧
    L061_NpcPoseLootPullGuard.resetWave(s);
    check(L061_NpcPoseLootPullGuard.spawnAnchor(s, NPC_SERIAL) == null, "波次重置后旧锚点必须清空");
    check(
        L061_NpcPoseLootPullGuard.recordSpawnAnchor(s, NPC_SERIAL, new float[] {9000f, 0f, 9000f}),
        "新波次复用同一 serial 在 (9000,0,9000) 刷怪必须成功");
    check(
        L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s, NPC_SERIAL, s.lootPosition(NPC_SERIAL), new float[] {9100f, 0f, 9050f}),
        "新波次复用 serial 后合法首帧移动不可误判瞬移");

    // 跨扇区切换自动清理旧锚点
    s.combatSector("Sector02");
    s.resetQuestActors();
    check(L061_NpcPoseLootPullGuard.spawnAnchor(s, NPC_SERIAL) == null, "跨扇区切换必须自动清理旧锚点");
    check(
        !L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s, NPC_SERIAL, null, new float[] {9120f, 0f, 9050f}),
        "跨扇区后未重新锚定必须拒绝");
    s.lootPosition(NPC_SERIAL, new float[] {400f, 0f, 400f});
    check(
        L061_NpcPoseLootPullGuard.acceptNpcLootPose(
            s, NPC_SERIAL, s.lootPosition(NPC_SERIAL), new float[] {500f, 0f, 420f}),
        "跨扇区新怪落地后由 previous 自动锚定并放行合法移动");

    // 单怪死亡清理与整会话清理
    L061_NpcPoseLootPullGuard.clearNpcAnchor(s, NPC_SERIAL);
    check(L061_NpcPoseLootPullGuard.spawnAnchor(s, NPC_SERIAL) == null, "单怪清理后锚点应移除");
    L061_NpcPoseLootPullGuard.recordSpawnAnchor(s, NPC_SERIAL, new float[] {500f, 0f, 500f});
    L061_NpcPoseLootPullGuard.clearSession(s);
    check(L061_NpcPoseLootPullGuard.spawnAnchor(s, NPC_SERIAL) == null, "会话清理后锚点应清空");
    System.out.println("  [OK] Case 5: 跨扇区、波次重置、单怪清理与 serial 复用零误杀验证通过");
  }

  private static void case6RandomizedFuzz300Rounds() {
    Random rng = new Random(20270061L);
    Session attackSession = newCombatSession("l061-fuzz-atk", 601, "run-f1", "Sector01");
    L061_NpcPoseLootPullGuard.recordSpawnAnchor(
        attackSession, NPC_SERIAL, new float[] {5000f, 0f, 5000f});
    for (int i = 0; i < 200; i++) {
      float[] candidate = randomMaliciousCandidate(rng, i);
      boolean accepted =
          L061_NpcPoseLootPullGuard.acceptNpcLootPose(
              attackSession, NPC_SERIAL, attackSession.lootPosition(NPC_SERIAL), candidate);
      check(!accepted, "第 " + i + " 轮随机恶意拉怪/畸形坐标必须 100% 拦截");
    }
    checkPos(
        attackSession.lootPosition(NPC_SERIAL), 5000f, 0f, 5000f, "200 轮恶意 Fuzz 后落点零漂移");

    Session benignSession = newCombatSession("l061-fuzz-ok", 602, "run-f2", "Sector01");
    for (int i = 0; i < 100; i++) {
      L061_NpcPoseLootPullGuard.resetWave(benignSession);
      float ax = rng.nextFloat() * 10_000f - 5_000f;
      float ay = rng.nextFloat() * 200f - 100f;
      float az = rng.nextFloat() * 10_000f - 5_000f;
      L061_NpcPoseLootPullGuard.recordSpawnAnchor(
          benignSession, NPC_SERIAL, new float[] {ax, ay, az});
      double angle = rng.nextDouble() * Math.PI * 2.0;
      double dist = rng.nextDouble() * 340.0;
      float dy = (float) ((rng.nextDouble() * 2.0 - 1.0) * 240.0);
      float[] next = {
        (float) (ax + Math.cos(angle) * dist), ay + dy, (float) (az + Math.sin(angle) * dist)
      };
      boolean ok =
          L061_NpcPoseLootPullGuard.acceptNpcLootPose(
              benignSession, NPC_SERIAL, benignSession.lootPosition(NPC_SERIAL), next);
      check(ok, "第 " + i + " 轮合法击退 Fuzz 必须 100% 放行");
    }
    System.out.println("  [OK] Case 6: 200 轮恶意 Fuzz 100% 拦截 + 100 轮合法击退 Fuzz 100% 放行");
  }

  private static float[] randomMaliciousCandidate(Random rng, int round) {
    int mode = round % 4;
    if (mode == 0) {
      return new float[] {rng.nextFloat() * 1500f - 500f, 0f, rng.nextFloat() * 1500f - 500f};
    }
    if (mode == 1) {
      return new float[] {5000f, 260f + rng.nextFloat() * 500f, 5000f};
    }
    if (mode == 2) {
      return new float[] {Float.NaN, rng.nextFloat(), 5000f};
    }
    return new float[] {100_001f + rng.nextFloat() * 50_000f, 0f, 5000f};
  }

  private static void replayTownNotePositionOrder(Session session, Packet packet) {
    // 严格按 TownServiceRouter.java:L65-L82 顺序执行：先 combat().observeMotion，再 MonsterLootSync.notePosition
    session.stageRoom().combat().observeMotion(session, packet);
    MonsterLootSync.notePosition(session, packet);
  }

  private static Session newCombatSession(String id, int charId, String runId, String sectorId) {
    Session session = new Session(id, null, null);
    session.characterId(charId);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.currentStage("Stage01");
    session.dungeonRunId(runId);
    session.combatSector(sectorId);
    session.scenePosition(new float[] {100f, 5f, 100f});
    return session;
  }

  private static void spawnHostileNpcInSessionRoom(
      Session session, int npcSerial, float x, float y, float z) {
    StageCombatState room = session.stageRoom().combat();
    room.noteFrame(session, 1, OP_WAVE_SPAWN, waveSpawnBody(npcSerial, x, z));
    room.monsterHp(npcSerial, 10_000.0);
    session.lootPosition(npcSerial, new float[] {x, y, z});
  }

  private static byte[] waveSpawnBody(int serial, float x, float z) {
    PacketWriter writer = new PacketWriter();
    for (int i = 0; i < 4; i++) {
      writer.bytes(RoleListBuilder.wstr("Mob1"));
    }
    writer.u32(serial);
    for (int i = 0; i < 12; i++) {
      writer.u32(0);
    }
    writer.u32(Float.floatToRawIntBits(x));
    writer.u32(Float.floatToRawIntBits(z));
    for (int i = 0; i < 4; i++) {
      writer.u32(0);
    }
    return writer.toByteArray();
  }

  private static Packet packet1E82(int serial, float x, float y, float z) {
    PacketWriter writer = new PacketWriter();
    writer.u16(OpcodeHash.hash16("SyncList"))
        .u16(52878)
        .u32(1)
        .u32(serial)
        .u16(OpcodeHash.hash16("item_second_0"))
        .u16(5073)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z));
    for (int i = 0; i < 5; i++) {
      writer.u32(Float.floatToRawIntBits(0f));
    }
    writer.u8(0).u8(0);
    return new Packet(OP_POSITION_SYNC_1E82, writer.toByteArray());
  }

  private static Packet packetA8B2(int serial, float x, float y, float z) {
    PacketWriter writer = new PacketWriter();
    writer.u32(serial)
        .u32(Float.floatToRawIntBits(x))
        .u32(Float.floatToRawIntBits(y))
        .u32(Float.floatToRawIntBits(z))
        .u32(0);
    return new Packet(OP_SIMPLE_MOVE_A8B2, writer.toByteArray());
  }

  private static void seedHostileNpcMetadata(Database db) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS Npc("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT,"
              + " Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
      st.execute(
          "INSERT INTO Npc(row_id, Id, RaceId, Ignorable, AiScript, HpGaugeLine)"
              + " VALUES(1, 'Mob1', 'MONSTER', 'false', 'AI_Mob', '1')");
    }
    NpcClassifier.bindDatabase(db);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void checkPos(float[] actual, float x, float y, float z, String message) {
    check(
        actual != null
            && actual.length >= 3
            && Math.abs(actual[0] - x) < 1e-3f
            && Math.abs(actual[1] - y) < 1e-3f
            && Math.abs(actual[2] - z) < 1e-3f,
        message + " (actual=" + Arrays.toString(actual) + ")");
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
