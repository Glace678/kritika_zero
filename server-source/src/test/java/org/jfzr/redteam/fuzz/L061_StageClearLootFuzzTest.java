// 【模块职责】红队复现 L061 NPC 落点拉取绕过并验证 L061_NpcLootPoseGuard 拦截率与正常移动放行率。
// 【上游入口与下游输出】直接调用 StageCombatState.observeMotion、MonsterLootSync.notePosition 与 L061_NpcLootPoseGuard，输出命令行断言结果。
// 【线程模型与不变量】单线程隔离临时资源目录与离线房间状态，不触碰真实数据库或存档，结束后恢复全局资源根并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_NpcLootPoseGuard 或 StageCombatCoordinator.refreshNpcPose 后必须运行本类确认全部断言通过。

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
import org.jfzr.redteam.guards.L061_NpcLootPoseGuard;
import org.jfzr.session.Session;

public final class L061_StageClearLootFuzzTest {
  private static final int PLAYER_SERIAL = 1001;
  private static final int NPC_SERIAL = 5001;
  private static final int OP_WAVE_SPAWN = 27988;
  private static final int OP_POSITION_SYNC_1E82 = 7810;
  private static final int OP_SIMPLE_MOVE_A8B2 = 43186;

  private L061_StageClearLootFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l061-fuzz-");
    Database db = new Database(tempDir.resolve("l061_npc.db").toString());
    try {
      seedHostileNpcMetadata(db);
      verifyUnwiredBypassReproduced();
      verifyCapsuleBlocksSinglePacketPull();
      verifyCapsuleBlocksMultiStepDragAndFuzz();
      verifyNormalCombatKnockbackAccepted();
      verifySectorResetIsolatesAnchors();
      System.out.println("ALL L061_StageClearLootFuzzTest CHECKS PASSED");
    } finally {
      NpcClassifier.bindDatabase(null);
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static void verifyUnwiredBypassReproduced() {
    Session session = newCombatSession("l061-unwired-1e82", 11, "run-unwired-1", "Sector01");
    StageCombatState room = spawnHostileNpc(session, NPC_SERIAL, 5000f, 0f, 5000f);

    Packet pull1E82 = packet1E82(NPC_SERIAL, 10f, 0f, 10f);
    room.observeMotion(session, pull1E82);
    MonsterLootSync.notePosition(session, pull1E82);
    checkPosition(
        session.lootPosition(NPC_SERIAL),
        10f,
        0f,
        10f,
        "未接线原版链路 0x1E82 应复现 (5000,0,5000) -> (10,0,10) 覆写且 MonsterLootSync 未回滚");

    Session sessionA8 = newCombatSession("l061-unwired-a8b2", 12, "run-unwired-2", "Sector01");
    StageCombatState roomA8 = spawnHostileNpc(sessionA8, NPC_SERIAL, 5000f, 0f, 5000f);
    Packet pullA8B2 = packetA8B2(NPC_SERIAL, 10f, 0f, 10f);
    roomA8.observeMotion(sessionA8, pullA8B2);
    MonsterLootSync.notePosition(sessionA8, pullA8B2);
    checkPosition(
        sessionA8.lootPosition(NPC_SERIAL),
        10f,
        0f,
        10f,
        "未接线原版链路 0xA8B2 应复现 (5000,0,5000) -> (10,0,10) 覆写");
    System.out.println("  [OK] Case 1: 未接线原版漏洞 0x1E82/0xA8B2 远距拉怪落点覆写复现成功");
  }

  private static void verifyCapsuleBlocksSinglePacketPull() {
    Session session = newCombatSession("l061-guard-single", 21, "run-guard-1", "Sector01");
    session.lootPosition(NPC_SERIAL, new float[] {5000f, 0f, 5000f});

    Packet pull1E82 = packet1E82(NPC_SERIAL, 10f, 0f, 10f);
    List<LootPositionCodec.Position> samples1E82 =
        LootPositionCodec.read(pull1E82.opcode(), pull1E82.body());
    check(samples1E82.size() == 1, "0x1E82 应解析出 1 条 NPC 坐标样本");
    boolean accepted1E82 =
        L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
            session, samples1E82.get(0).serial(), samples1E82.get(0).vector());
    check(!accepted1E82, "接入胶囊后 0x1E82 远距拉怪 (5000,0,5000)->(10,0,10) 必须被拒绝");
    checkPosition(session.lootPosition(NPC_SERIAL), 5000f, 0f, 5000f, "0x1E82 被拒后落点必须保持原锚点");

    Packet pullA8B2 = packetA8B2(NPC_SERIAL, 10f, 0f, 10f);
    List<LootPositionCodec.Position> samplesA8B2 =
        LootPositionCodec.read(pullA8B2.opcode(), pullA8B2.body());
    boolean acceptedA8B2 =
        L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
            session, samplesA8B2.get(0).serial(), samplesA8B2.get(0).vector());
    check(!acceptedA8B2, "接入胶囊后 0xA8B2 远距拉怪必须被拒绝");
    checkPosition(
        L061_NpcLootPoseGuard.spawnAnchor(session, NPC_SERIAL),
        5000f,
        0f,
        5000f,
        "出生锚点不可因非法上报发生漂移");
    System.out.println("  [OK] Case 2: 胶囊 100% 拦截 0x1E82/0xA8B2 单包远距拉怪且锚点不漂移");
  }

  private static void verifyCapsuleBlocksMultiStepDragAndFuzz() {
    Session session = newCombatSession("l061-guard-fuzz", 31, "run-guard-2", "Sector01");
    check(
        L061_NpcLootPoseGuard.recordSpawnAnchor(session, NPC_SERIAL, new float[] {5000f, 0f, 5000f}),
        "显式锚定合法出生坐标必须成功");

    int acceptedSteps = 0;
    for (int step = 1; step <= 20; step++) {
      float nextX = 5000f - step * 300f;
      if (L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
          session, NPC_SERIAL, new float[] {nextX, 0f, 5000f})) {
        acceptedSteps++;
      }
    }
    check(acceptedSteps == 4, "每步 300 单位拖拽最多放行 4 步 (1200 漂移上限)，实际=" + acceptedSteps);
    float[] afterDrag = session.lootPosition(NPC_SERIAL);
    double drift = Math.hypot((double) afterDrag[0] - 5000.0, (double) afterDrag[2] - 5000.0);
    check(drift <= L061_NpcLootPoseGuard.MAX_MONSTER_ANCHOR_DRIFT_HORIZONTAL + 1e-4,
        "多步拖拽后水平漂移不可超过 1200，实际=" + drift);

    verifyBoundaryAndMalformedRejections(session);
    verifyRandomizedRemotePullFuzz();
    System.out.println("  [OK] Case 3: 多步渐变拖拽、越界/NaN/无锚点及 200 轮随机 Fuzz 100% 拦截");
  }

  private static void verifyBoundaryAndMalformedRejections(Session session) {
    check(
        !L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
            session, NPC_SERIAL, new float[] {3800f, 251f, 5000f}),
        "单步垂直位移 > 250 必须被拒绝");
    check(
        !L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
            session, NPC_SERIAL, new float[] {Float.NaN, 0f, 5000f}),
        "NaN 坐标必须被拒绝");
    check(
        !L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
            session, NPC_SERIAL, new float[] {150_000f, 0f, 5000f}),
        "超出 FairPlayReportBridge 地图边界坐标必须被拒绝");
    check(
        !L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
            session, 9999, new float[] {10f, 0f, 10f}),
        "未锚定 NPC 坐标上报必须 fail-closed 拒绝");
  }

  private static void verifyRandomizedRemotePullFuzz() {
    Session fuzzSession = newCombatSession("l061-rand-fuzz", 32, "run-fuzz", "Sector01");
    L061_NpcLootPoseGuard.recordSpawnAnchor(fuzzSession, NPC_SERIAL, new float[] {5000f, 0f, 5000f});
    Random rng = new Random(2026061L);
    for (int i = 0; i < 200; i++) {
      float pullX = rng.nextFloat() * 1500f - 500f;
      float pullY = rng.nextFloat() * 200f - 100f;
      float pullZ = rng.nextFloat() * 1500f - 500f;
      boolean ok = L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
          fuzzSession, NPC_SERIAL, new float[] {pullX, pullY, pullZ});
      check(!ok, "第 " + i + " 轮远距拉怪 Fuzz 必须被拒绝");
    }
    checkPosition(
        fuzzSession.lootPosition(NPC_SERIAL), 5000f, 0f, 5000f, "200 轮 Fuzz 后落点必须零漂移");
  }

  private static void verifyNormalCombatKnockbackAccepted() {
    Session session = newCombatSession("l061-normal", 41, "run-normal", "Sector01");
    L061_NpcLootPoseGuard.recordSpawnAnchor(session, NPC_SERIAL, new float[] {5000f, 0f, 5000f});

    float[][] normalSteps = {
      {5120f, 30f, 5040f},
      {5240f, 80f, 5090f},
      {5360f, 120f, 5140f},
      {5450f, 60f, 5180f},
      {5500f, 0f, 5200f}
    };
    for (float[] step : normalSteps) {
      boolean ok = L061_NpcLootPoseGuard.validateAndAcceptNpcPose(session, NPC_SERIAL, step);
      check(ok, "正常击退/聚怪小步移动必须 100% 放行: " + Arrays.toString(step));
      checkPosition(session.lootPosition(NPC_SERIAL), step[0], step[1], step[2], "合法移动后落点应实时更新");
    }
    checkPosition(
        L061_NpcLootPoseGuard.spawnAnchor(session, NPC_SERIAL),
        5000f,
        0f,
        5000f,
        "正常移动期间出生锚点应保持原始出生点不变");
    System.out.println("  [OK] Case 4: 正常小步击退/聚怪 5/5 全部放行，0 误杀");
  }

  private static void verifySectorResetIsolatesAnchors() {
    Session session = newCombatSession("l061-sector-reset", 51, "run-reset", "Sector01");
    L061_NpcLootPoseGuard.recordSpawnAnchor(session, NPC_SERIAL, new float[] {5000f, 0f, 5000f});
    session.combatSector("Sector02");
    session.resetQuestActors();
    check(L061_NpcLootPoseGuard.spawnAnchor(session, NPC_SERIAL) == null, "切换扇区后旧锚点必须自动清空");
    check(
        !L061_NpcLootPoseGuard.validateAndAcceptNpcPose(
            session, NPC_SERIAL, new float[] {5050f, 0f, 5050f}),
        "切换扇区后未重新锚定的 NPC 上报必须被拒绝");
    System.out.println("  [OK] Case 5: 扇区切换自动隔离并清空旧锚点");
  }

  private static Session newCombatSession(
      String id, int charId, String runId, String sectorId) {
    Session session = new Session(id, null, null);
    session.characterId(charId);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.currentStage("Stage01");
    session.dungeonRunId(runId);
    session.combatSector(sectorId);
    session.scenePosition(new float[] {10f, 0f, 10f});
    return session;
  }

  private static StageCombatState spawnHostileNpc(
      Session session, int npcSerial, float x, float y, float z) {
    StageCombatState room = new StageCombatState();
    byte[] spawnBody = waveSpawnBody(npcSerial, x, z);
    room.noteFrame(session, 1, OP_WAVE_SPAWN, spawnBody);
    room.monsterHp(npcSerial, 10_000.0);
    session.lootPosition(npcSerial, new float[] {x, y, z});
    return room;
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
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS Npc("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT,"
              + " Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
      stmt.execute(
          "INSERT INTO Npc(row_id, Id, RaceId, Ignorable, AiScript, HpGaugeLine)"
              + " VALUES(1, 'Mob1', 'MONSTER', 'false', 'AI_Mob', '1')");
    }
    NpcClassifier.bindDatabase(db);
  }

  private static void checkPosition(
      float[] actual, float x, float y, float z, String message) {
    boolean match = actual != null
        && actual.length >= 3
        && Float.compare(actual[0], x) == 0
        && Float.compare(actual[1], y) == 0
        && Float.compare(actual[2], z) == 0;
    check(match, message + " (actual=" + Arrays.toString(actual) + ")");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L061 断言失败: " + message);
    }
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
