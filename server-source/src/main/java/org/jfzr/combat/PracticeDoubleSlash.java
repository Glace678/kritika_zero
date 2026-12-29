// 【模块职责】仅为已经合法进入 Training02 的 F_WARRIOR 提供一项有效原版练习施法。
// 【上游入口与下游输出】SkillCast 校验角色、技能、消耗与冷却；这里返回只读原版片段与互不相连的时间窗。
// 【线程模型与不变量】每个 GameContext 构造时读取一次。网络路径只读取不可变描述；不保留进程级缓存。
// 【安全修改指南】不能把未验证职业、等级、加速状态或未知时间表扩散到普通施法；保留边界反例。
package org.jfzr.combat;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.game.VerifiedPracticeEntry;
import org.jfzr.protocol.ItemHash;
import org.jfzr.session.Session;

final class PracticeDoubleSlash {
  private static final String FLAG = "jfzr.p14.verifiedPracticeDoubleSlash";
  private static final String ENTRY_FLAG = "jfzr.p14.verifiedPracticeEntry";
  static final String SKILL = "F_DoubleSlash";
  private static final String GROUP = "F_WARRIOR";
  private static final String ARCHIVE_FLAG = "jfzr.p14.practiceNativeSdb";
  private static final String ACTION_SHA = "f8e393765a28d2d94e0c739aa58d7e9f7174d9286f3f3e8b2ee8b37a64aaf0fc";
  private static final String PROJECTILE_SHA = "9009a5e84a0811fed97c1dd72a47187ebefff9a35e42b13a0de19b48d3266763";
  private static final String SKILL_SHA = "60e24ee6ca12debc9f2b931e1dbdf25d752aa4a3c7799ace621f3292fc711093";
  private static final String CLASS_SHA = "7a141f71261b57d678b74f1cc2d458665c0cacce459b1a42029ab2a984100c09";

  record Segment(long start, long end, int rate) {}

  record Plan(List<Segment> segments) {
    Plan {
      segments = List.copyOf(segments);
    }

    int eligible(int first, long elapsed) {
      for (int idx = first; idx < segments.size(); idx++) {
        Segment segment = segments.get(idx);
        if (elapsed < segment.start()) {
          return -1;
        }
        if (elapsed < segment.end()) {
          return idx;
        }
      }
      return -1;
    }

    List<Double> rates() {
      return segments.stream().map(segment -> (double) segment.rate()).toList();
    }

    long end() {
      return segments.getLast().end();
    }
  }

  record Verified(SkillCast.Definition definition, Plan plan) {}

  record Preflight(boolean enabled, Verified result) {}

  static boolean matches(Session actor, Integer hash) {
    return hash != null && hash == ItemHash.of(SKILL) && current(actor);
  }

  static boolean current(Session actor) {
    return actor != null && actor.channel() != null && actor.channel().isActive() && actor.identityFrameSent()
        && actor.playerSerial() > 0 && VerifiedPracticeEntry.currentPose(actor) != null;
  }

  static Preflight prepare(org.jfzr.data.Database db, Path resources) {
    if (!Boolean.getBoolean(FLAG) || !Boolean.getBoolean(ENTRY_FLAG) || !db.solo().enabled()) {
      return new Preflight(false, null);
    }
    try {
      Verified verified = compile(resources);
      org.slf4j.LoggerFactory.getLogger(PracticeDoubleSlash.class).info("Verified practice skill source ready");
      return new Preflight(true, verified);
    } catch (Exception missing) {
      org.slf4j.LoggerFactory.getLogger(PracticeDoubleSlash.class)
          .warn("Verified practice skill source unavailable: {}", missing.getClass().getSimpleName());
      return new Preflight(true, null);
    }
  }

  private static Verified compile(Path resources) throws Exception {
    Path database = resources.resolve("Common/Database").toRealPath();
    Path skill = database.resolve("Skill/F_Warrior.xml");
    Path role = database.resolve("Class/F_Warrior.xml");
    require(digest(skill, 2_000_000).equals(SKILL_SHA) && digest(role, 2_000_000).equals(CLASS_SHA));
    SkillCast.Definition definition = readDefinition(skill);
    Path nativeRoot = Path.of(System.getProperty(ARCHIVE_FLAG, "")).toAbsolutePath().normalize();
    require(nativeRoot.equals(nativeRoot.toRealPath()));
    require(archivesMatch(nativeRoot));
    var bytes = BlessingSdb.read(nativeRoot, "ActionList", GROUP + SKILL);
    var shots = NativeLaunchSdb.direct(bytes, SKILL);
    require(shots.size() == 2);
    Segment first = segment(nativeRoot, shots.get(SKILL + "_A"), SKILL + "_A", 75);
    Segment second = segment(nativeRoot, shots.get(SKILL + "_AA"), SKILL + "_AA", 125);
    require(first.start() == 216_000_000L && first.end() == 416_000_000L
        && second.start() == 733_000_000L && second.end() == 833_000_000L);
    require(archivesMatch(nativeRoot) && digest(skill, 2_000_000).equals(SKILL_SHA)
        && digest(role, 2_000_000).equals(CLASS_SHA));
    return new Verified(definition, new Plan(List.of(first, second)));
  }

  private static SkillCast.Definition readDefinition(Path skill) throws Exception {
    var list = CombatXml.child(CombatXml.load(skill), "Skills");
    var matches = CombatXml.children(list, "item").stream()
        .filter(item -> SKILL.equals(CombatXml.val(item, "Id"))).toList();
    require(matches.size() == 1);
    var item = matches.getFirst();
    require(GROUP.equals(CombatXml.val(item, "OwnerClassType"))
        && "ACTIVE".equals(CombatXml.val(item, "SkillType"))
        && "false".equals(CombatXml.val(item, "NeedTarget")));
    var definition = RegisteredSkillCatalog.definition(item, SKILL);
    var expected = new SkillCast.Definition(SKILL, 25, 2, 600, 74, .06, 3, "NONE", "SLASH");
    require(expected.equals(definition));
    return definition;
  }

  private static boolean archivesMatch(Path source) throws Exception {
    return digest(source.resolve("ActionList.db"), 260_000_000).equals(ACTION_SHA)
        && digest(source.resolve("ProjectileList.db"), 45_000_000).equals(PROJECTILE_SHA);
  }

  private static Segment segment(Path root, String launch, String id, int rate) throws Exception {
    require(launch != null);
    var payload = BlessingSdb.read(root, "ProjectileList", id);
    NativeShotProfile profile = NativeShotProfile.decode(payload, ItemHash.of(id));
    NativeLaunchSdb.attack(payload, id, rate, SKILL);
    require(profile.simpleStationary() && "BOX".equals(profile.shape()) && profile.contacts() == 1);
    long start = ns(launch);
    long duration = ns(Float.toString(profile.duration()));
    require(duration > 0);
    return new Segment(start, Math.addExact(start, duration), rate);
  }

  private static long ns(String seconds) {
    return new BigDecimal(seconds).movePointRight(9).longValueExact();
  }

  private static String digest(Path path, long max) throws Exception {
    require(Files.isRegularFile(path) && path.equals(path.toRealPath()));
    long size = Files.size(path);
    require(size > 0 && size <= max);
    var sha = MessageDigest.getInstance("SHA-256");
    long read = 0;
    try (var input = Files.newInputStream(path)) {
      byte[] buffer = new byte[65536];
      for (int count; (count = input.read(buffer)) > 0;) {
        read += count;
        if (read > size) {
          throw new IOException("Practice source changed during read");
        }
        sha.update(buffer, 0, count);
      }
    }
    require(read == size);
    return HexFormat.of().formatHex(sha.digest());
  }

  private static void require(boolean accepted) {
    if (!accepted) {
      throw new IllegalArgumentException("Unverified practice skill source");
    }
  }
}
