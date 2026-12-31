// 【模块职责】以普通自有场景位置、角色列表和技能栏字节验证扁平重构。
// 【上游与输出】独立Session和固定种子合成普通包体，实际生产方法返回值及状态逐项校验。
// 【不变量】玩家串号与场景匹配、无效坐标拒绝、原字节及列表顺序均不改。
// 【修改指南】只测自有组件；无母本、无真实账号、无原版客户端或网络登入。
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SplittableRandom;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class OrdinaryVillageRoleSlotRegression {
  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static Session actor() {
    var session = new Session("owned-ordinary-village", null, Stage.GAME);
    session.characterId(42);
    session.playerSerial(700);
    session.currentStage("OwnedVillage");
    session.combatSector("OwnedSector");
    session.villageEntry(true);
    session.identityFrameSent(true);
    return session;
  }

  private static Packet move(int serial, float x, float y, float z) {
    return new Packet(43186, ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(serial).putFloat(x).putFloat(y).putFloat(z).putInt(0).array());
  }

  private static void position(Session session, float x, float y, float z) {
    require(Arrays.equals(session.scenePosition(), new float[]{x, y, z}), "wrong ordinary scene coordinates");
  }

  private static void village() {
    var session = actor();
    VillageReturnSync.notePosition(session, move(999, 7, 8, 9));
    require(session.scenePosition() == null, "other serial ignored");
    VillageReturnSync.notePosition(session, move(700, 12.5f, -4.75f, 3.25f));
    position(session, 12.5f, -4.75f, 3.25f);
    var first = VillageReturnSync.departure(session);
    require(first != null && first.characterId() == 42 && first.village().equals("OwnedVillage")
        && first.sector().equals("OwnedSector"), "ordinary departure owner and scene");
    VillageReturnSync.notePosition(session, new Packet(43186, new byte[]{1, 2}));
    VillageReturnSync.notePosition(session, move(700, Float.NaN, 2, 3));
    position(session, 12.5f, -4.75f, 3.25f);
    VillageReturnSync.notePosition(session, move(700, 13.5f, -4.0f, 3.25f));
    VillageReturnSync.enterGate(session);
    VillageReturnSync.notePosition(session, move(700, 6.0f, 7.0f, 8.0f));
    position(session, 6, 7, 8);
    require(first.equals(VillageReturnSync.departure(session)), "gate origin preserved");
    session.pendingVillageReturn(first);
    require(Arrays.equals(first.position(), VillageReturnSync.destination(session, 42))
        && VillageReturnSync.destination(session, 43) == null, "same owner destination only");
    session.combatSector("OtherSector");
    require(VillageReturnSync.departure(session) == null
        && VillageReturnSync.destination(session, 42) == null, "other sector does not inherit return");
  }

  private static void villageGuards() {
    var actors = new ArrayList<Session>();
    var hidden = actor();
    hidden.villageEntry(false);
    actors.add(hidden);
    var noIdentity = actor();
    noIdentity.identityFrameSent(false);
    actors.add(noIdentity);
    var noRole = actor();
    noRole.characterId(0);
    actors.add(noRole);
    var noSerial = actor();
    noSerial.playerSerial(0);
    actors.add(noSerial);
    var noStage = actor();
    noStage.currentStage(null);
    actors.add(noStage);
    var noSector = actor();
    noSector.combatSector(null);
    actors.add(noSector);
    for (var session : actors) {
      VillageReturnSync.notePosition(session, move(700, 1, 2, 3));
      require(session.scenePosition() == null, "ordinary state guard unchanged");
    }
    VillageReturnSync.notePosition(null, move(700, 1, 2, 3));
    var unknown = actor();
    VillageReturnSync.notePosition(unknown, new Packet(1, new byte[20]));
    require(unknown.scenePosition() == null, "unsupported packet ignored");
    System.out.println("ORDINARY_VILLAGE_POSITION_AND_RETURN exact positive and guards");
  }

  private static void write(DataOutputStream out, byte[] raw) throws Exception {
    out.writeInt(raw == null ? -1 : raw.length);
    if (raw != null) {
      out.write(raw);
    }
  }

  private static void roster(DataOutputStream out) throws Exception {
    var rng = new SplittableRandom(348);
    write(out, RoleRosterFields.normalizeDeletedDateTime(null, 0L));
    write(out, RoleRosterFields.markDeletedOracle(null, 0L));
    for (int index = 0; index < 1200; index++) {
      byte[] payload = new byte[index % 193];
      rng.nextBytes(payload);
      if (payload.length >= 24) {
        int tag = rng.nextInt(payload.length - 11);
        payload[tag] = 24;
        payload[tag + 1] = -92;
        int identity = rng.nextInt(payload.length - 11);
        payload[identity] = -25;
        payload[identity + 1] = -29;
      }
      byte[] first = payload.clone();
      byte[] second = payload.clone();
      require(RoleRosterFields.normalizeDeletedDateTime(first, index % 7) == first
          && RoleRosterFields.markDeletedOracle(second, index % 19) == second, "in-place role display");
      write(out, first);
      write(out, second);
    }
    for (int level : new int[]{0, 1, 14, 15, 75, 150}) {
      byte[] header = concatenate(RoleTextFields.wstr("OwnedA"), RoleTextFields.wstr("OwnedR"),
          new byte[28], RoleTextFields.wstr("Ep01Village01"), RoleTextFields.wstr("Ep02Village01"));
      write(out, RoleRosterFields.setLevelInDetail(header, "OwnedA", "OwnedR", level));
      write(out, RoleRosterFields.setGoldInDetail(header.clone(), 987654321L + level));
      write(out, RoleRosterFields.buildSyncProgress("Owned", level));
    }
  }

  private static byte[] concatenate(byte[]... parts) {
    var output = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      output.writeBytes(part);
    }
    return output.toByteArray();
  }

  private static byte[] le(int... values) {
    var result = ByteBuffer.allocate(4 * values.length).order(ByteOrder.LITTLE_ENDIAN);
    for (int value : values) {
      result.putInt(value);
    }
    return result.array();
  }

  private static byte[] skillPayload() {
    return concatenate(RoleTextFields.wstr("OwnedA"), RoleTextFields.wstr("OwnedR"),
        le(960240040, 17, 29, 1), le(1, 1418908786), RoleTextFields.wstr("SKILL"),
        RoleTextFields.wstr("OwnedOriginal"), le(11, 22, 33, 44, 55, 66));
  }

  private static void slots(DataOutputStream out) throws Exception {
    byte[] payload = skillPayload();
    byte[] original = payload.clone();
    write(out, SkillSlotBuilder.build(null, List.of()));
    write(out, SkillSlotBuilder.build(payload, null));
    write(out, SkillSlotBuilder.build(new byte[7], List.of("none")));
    write(out, SkillSlotBuilder.buildBySlotMap(payload, new LinkedHashMap<>(), null, null));
    for (int size : new int[]{0, 1, 2, 12, 64, 130}) {
      var entries = new ArrayList<String>();
      var map = new LinkedHashMap<Integer, String>();
      for (int index = 0; index < size; index++) {
        String name = index % 7 == 0 ? "自有技能_" + index : "OwnedSkill_" + index;
        entries.add(name);
        map.put(7 + index * 3, name);
      }
      write(out, SkillSlotBuilder.build(payload, entries));
      write(out, SkillSlotBuilder.build(payload, entries, "NewA", "NewR"));
      write(out, SkillSlotBuilder.buildBySlotMap(payload, map, null, "NewR"));
    }
    require(Arrays.equals(original, payload), "skill source bytes untouched");
  }

  public static void main(String[] args) throws Exception {
    village();
    villageGuards();
    var digest = MessageDigest.getInstance("SHA-256");
    try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      roster(out);
      slots(out);
    }
    System.out.println("ORDINARY_ROLE_SLOT_FULL_SHA " + HexFormat.of().formatHex(digest.digest()));
  }
}
