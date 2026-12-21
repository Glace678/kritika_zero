// 【模块职责】把单房间教学状态转换为可记录、可显示的有限快照。
// 【上下游】房间所有者调用；输出带单位、模式和来源的只读 JSON 数据结构。
// 【线程模型与不变量】不保存账号或原版协议；上一次快照不受下一拍修改。
// 【修改指南】把教学 HP 和原版动作引用分列，不能写成已观察到真实游戏伤害。
package org.jfzr.feature.dojo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class DojoSnapshot {
  private DojoSnapshot() {}

  static Map<String, Object> read(SparringRoom r) {
    var out = new LinkedHashMap<String, Object>();
    out.put("scope", "isolated owner-thread dojo, not a live original game session");
    out.put("mode", r.mode.name());
    out.put("tick", r.tick);
    out.put("step_ns", SparringRoom.STEP_NANOS);
    out.put("level", r.level);
    out.put("practice_player_hp", r.player.hp);
    out.put("wall", r.space.hasWall());
    out.put("player_guard", r.player.guard);
    out.put("player_evading", r.player.side != 0);
    out.put("player_position", SparringRoom.point(r.player.at));
    out.put("player_velocity", SparringRoom.point(r.player.velocity));
    out.put("completed_dodge_samples", r.player.habits.size());
    out.put("completed_dodge_bias", r.player.habits.bias());
    out.put("practice_stun_until", r.player.stunUntil);
    out.put("peak_attack_tokens", r.peakTokens);
    if (Double.isFinite(r.minimumGap)) {
      out.put("minimum_surface_gap", r.minimumGap);
    }
    var mobs = new ArrayList<Map<String, Object>>();
    for (var m : r.mobs) {
      mobs.add(mob(m));
    }
    out.put("npcs", List.copyOf(mobs));
    out.put("events", List.copyOf(r.history));
    out.put("original_frame_windows_verified", 0);
    return Map.copyOf(out);
  }

  private static Map<String, Object> mob(TieredMonsterBrain m) {
    var out = new LinkedHashMap<String, Object>();
    out.put("serial", m.serial);
    out.put("native_id", m.profile.id());
    out.put("native_source", m.profile.source());
    out.put("role", m.role.name());
    out.put("position", SparringRoom.point(m.at));
    out.put("observed_radius", m.profile.radius());
    out.put("observed_height", m.profile.height());
    out.put("first_seen_tick", m.firstSeen);
    out.put("reaction_ticks", m.policy.reaction());
    out.put("practice_hp", m.health);
    out.put("stagger_until", m.staggerUntil);
    if (m.plan != null) {
      out.put("warning_due_tick", m.plan.due());
      out.put("warning_aim", SparringRoom.point(m.plan.aim()));
    }
    return Map.copyOf(out);
  }
}
