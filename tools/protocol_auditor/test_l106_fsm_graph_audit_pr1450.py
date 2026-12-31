# 【模块职责】验证 l106_fsm_graph_audit_pr1450 对 V3 城镇清图回包、V8 进图锁黑洞与正例 0x1B1D 的检测。
# 【上游入口与下游输出】通过 unittest/pytest 驱动真实仓库基线与临时目录合成 Java 样本。
# 【线程模型与不变量】所有合成样本写入 TemporaryDirectory，只读扫描真实源码，零副作用。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增审计规则时须同步补充漏洞正反例与修复自消用例。
from __future__ import annotations

from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l106_fsm_graph_audit_pr1450 as auditor  # noqa: E402

REPO_JAVA_ROOT = Path(__file__).resolve().parents[2] / "server-source/src/main/java/org/jfzr"

SAFE_STAGE_LIFECYCLE = """
package org.jfzr.handler;
final class StageLifecycleRouter {
  private static final Set<Session> ENTRY_IN_PROGRESS = Collections.synchronizedSet(new HashSet<>());
  static void clearEntryInProgress(Session clientSession) {
    if (clientSession != null) {
      ENTRY_IN_PROGRESS.remove(clientSession);
    }
  }
  static void onStageEnterMid(GameHandler game, Session clientSession, Packet packet) {
    if (!ENTRY_IN_PROGRESS.add(clientSession)) {
      return;
    }
    boolean entered = false;
    try {
      entered = true;
    } finally {
      if (!entered) {
        ENTRY_IN_PROGRESS.remove(clientSession);
      }
    }
  }
  static void onReturnVillage(GameHandler game, Session clientSession, Packet packet) {
    clearEntryInProgress(clientSession);
  }
}
"""

SAFE_STAGE_LOAD = """
package org.jfzr.handler;
final class StageLoadRouter {
  static void onStageLoadRequest(GameHandler game, Session clientSession, Packet packet) {
    StageLifecycleRouter.clearEntryInProgress(clientSession);
  }
  static void onStageLoaded(GameHandler game, Session clientSession, Packet packet) {
    StageLifecycleRouter.clearEntryInProgress(clientSession);
  }
}
"""

SAFE_ROLE_SELECTION = """
package org.jfzr.handler;
final class RoleSelection {
  static void onSelectPlayer(GameHandler game, Session clientSession, Packet packet) {
    if (clientSession.characterId() > 0) {
      SessionGatewayRouter.unbindActiveCharacter(game, clientSession);
    }
  }
}
"""

SAFE_GATEWAY = """
package org.jfzr.handler;
final class SessionGatewayRouter {
  static void unbindActiveCharacter(GameHandler game, Session session) {
    StageLifecycleRouter.clearEntryInProgress(session);
  }
}
"""

BUGGY_GATEWAY = """
package org.jfzr.handler;
final class SessionGatewayRouter {
  static void detachCharacterRuntime(GameHandler game, Session session, boolean persist) {
    session.leaveStageRoom();
  }
  static void unbindActiveCharacter(GameHandler game, Session session) {
    detachCharacterRuntime(game, session, true);
    SessionSelectionSync.reset(session);
  }
}
"""

SAFE_LOADING_GATE = """
package org.jfzr.protocol;
public final class LoadingGate {
  public void discard(String key) {
    StageLifecycleRouter.clearEntryInProgress(session);
  }
  public boolean isOpen() {
    this.discard("load window expired");
    return false;
  }
}
"""

BUGGY_LOADING_GATE = """
package org.jfzr.protocol;
public final class LoadingGate {
  public void discard(String key) {
    this.windowOpen = false;
  }
  public boolean isOpen() {
    this.discard("load window expired");
    return false;
  }
}
"""

BUGGY_STAGE_CLEAR = """
package org.jfzr.handler;
final class StageClearRewards {
  static void handle(GameHandler game, Session clientSession, Packet packet) {
    String stageId = clientSession.currentStage();
    byte[] ackBody = packet.body();
    if (!clientSession.villageEntry() && stageId != null && !stageId.isBlank()) {
      ackBody = settleDungeonClear(game, clientSession, stageId, ackBody);
      if (ackBody == null) {
        return;
      }
    }
    game.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, ackBody));
  }
}
"""

FIXED_STAGE_CLEAR_EARLY_RETURN = """
package org.jfzr.handler;
final class StageClearRewards {
  static void handle(GameHandler game, Session clientSession, Packet packet) {
    if (clientSession.villageEntry()) {
      return;
    }
    byte[] ackBody = settleDungeonClear(game, clientSession, clientSession.currentStage(), packet.body());
    if (ackBody == null) {
      return;
    }
    game.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, ackBody));
  }
}
"""

FIXED_STAGE_CLEAR_SCOPED_SEND = """
package org.jfzr.handler;
final class StageClearRewards {
  static void handle(GameHandler game, Session clientSession, Packet packet) {
    String stageId = clientSession.currentStage();
    if (!clientSession.villageEntry() && stageId != null && !stageId.isBlank()) {
      byte[] ackBody = settleDungeonClear(game, clientSession, stageId, packet.body());
      if (ackBody == null) {
        return;
      }
      game.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, ackBody));
    }
  }
}
"""

SAFE_SETTLEMENT_SYNC = """
package org.jfzr.game;
public final class StageSettlementSync {
  public void claim(Session session, byte[] payload) {
    if (!scene(session) || session.dungeonRunId() == null) {
      return;
    }
    context.sendPacket(session, new Packet(StageSettlementCodec.REWARD, payload));
  }
  private boolean scene(Session clientSession) {
    return clientSession.characterId() > 0 && !clientSession.villageEntry();
  }
}
"""


def write_fixture(root: Path, overrides: dict[str, str] | None = None) -> Path:
    files = {
        "handler/StageLifecycleRouter.java": SAFE_STAGE_LIFECYCLE,
        "handler/StageLoadRouter.java": SAFE_STAGE_LOAD,
        "handler/RoleSelection.java": SAFE_ROLE_SELECTION,
        "handler/SessionGatewayRouter.java": SAFE_GATEWAY,
        "protocol/LoadingGate.java": SAFE_LOADING_GATE,
        "handler/StageClearRewards.java": FIXED_STAGE_CLEAR_EARLY_RETURN,
        "game/StageSettlementSync.java": SAFE_SETTLEMENT_SYNC,
    }
    if overrides:
        files.update(overrides)
    for rel_path, content in files.items():
        target = root / rel_path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
    return root


class L106FsmGraphAuditTest(unittest.TestCase):
    def test_real_repository_detects_v3_v8_timeout_and_clears_fixed_v8_unbind(self) -> None:
        report = auditor.audit_repository(REPO_JAVA_ROOT)
        finding_ids = {item["id"] for item in report["findings"]}
        self.assertIn("V3", finding_ids)
        # V8 (unbindActiveCharacter) is fixed via detachCharacterRuntime -> clearSessionEntryState -> clearEntryInProgress
        self.assertNotIn("V8", finding_ids)
        self.assertIn("V8_TIMEOUT", finding_ids)
        self.assertNotIn("CTRL_0x1B1D_REGRESSION", finding_ids)

        controls = {item["id"]: item for item in report["positive_controls"]}
        self.assertEqual(controls["CTRL_0x1B1D"]["status"], "SAFE")
        self.assertEqual(controls["CTRL_0x1B1D"]["opcode"], "0x1B1D")

        rollback_sites = [s for s in report["lock_sites"] if s["kind"] == "rollback_only"]
        self.assertTrue(any(s["method"] == "onStageEnterMid" for s in rollback_sites))
        self.assertIn("clearEntryInProgress", report["helper_methods"])
        self.assertIn("clearSessionEntryState", report["transitive_helper_methods"])
        self.assertIn("detachCharacterRuntime", report["transitive_helper_methods"])
        self.assertIn("unbindActiveCharacter", report["transitive_helper_methods"])

        out_edges = {e["opcode"]: e["clears_lock"] for e in report["stage_loading_out_edges"]}
        self.assertTrue(out_edges["0xFE97/0x9033"])
        self.assertTrue(out_edges["0x943F"])
        self.assertTrue(out_edges["0x8CAF/unbindActiveCharacter"])
        self.assertFalse(out_edges["LoadingGate.timeout"])

        self.assertIn('color="#D32F2F"', report["dot"])
        self.assertIn("ILLEGAL: 0x3BBF echoes 0x2245 ACK", report["dot"])
        self.assertNotIn("BLACKHOLE: 0x8CAF unbindActiveCharacter leaks ENTRY_IN_PROGRESS", report["dot"])
        self.assertIn("stroke:#D32F2F", report["mermaid"])

    def test_synthetic_transitive_detach_clears_v8(self) -> None:
        transitive_lifecycle = SAFE_STAGE_LIFECYCLE.replace(
            "static void onReturnVillage",
            "static void clearSessionEntryState(Session s) { clearEntryInProgress(s); }\n  static void onReturnVillage",
        )
        transitive_gateway = """
package org.jfzr.handler;
final class SessionGatewayRouter {
  static void detachCharacterRuntime(GameHandler game, Session session, boolean persist) {
    StageLifecycleRouter.clearSessionEntryState(session);
  }
  static void unbindActiveCharacter(GameHandler game, Session session) {
    detachCharacterRuntime(game, session, true);
  }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = write_fixture(
                Path(tmp),
                {
                    "handler/StageLifecycleRouter.java": transitive_lifecycle,
                    "handler/SessionGatewayRouter.java": transitive_gateway,
                },
            )
            report = auditor.audit_repository(root)
        self.assertEqual(report["findings"], [])
        out_edges = {e["opcode"]: e["clears_lock"] for e in report["stage_loading_out_edges"]}
        self.assertTrue(out_edges["0x8CAF/unbindActiveCharacter"])

    def test_synthetic_v3_town_clear_ack_red_marked_with_shortest_path(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = write_fixture(Path(tmp), {"handler/StageClearRewards.java": BUGGY_STAGE_CLEAR})
            report = auditor.audit_repository(root)

        finding_ids = [item["id"] for item in report["findings"]]
        self.assertEqual(finding_ids, ["V3"])

        chain = report["shortest_paths"]["V3"]
        states = [chain[0]["src"]] + [step["dst"] for step in chain]
        self.assertEqual(states, ["LOBBY", "TOWN", "SETTLING"])
        self.assertEqual(chain[-1]["opcode"], "0x3BBF")
        self.assertIn("ILLEGAL: 0x3BBF echoes 0x2245 ACK", report["dot"])
        self.assertIn("SHORTEST_PATH[V3]: LOBBY -> TOWN -> SETTLING", report["dot"])
        self.assertIn("SHORTEST_PATH[V3]: LOBBY -> TOWN -> SETTLING", report["mermaid"])
        self.assertIn("stroke:#D32F2F", report["mermaid"])

    def test_synthetic_v8_unbind_lock_blackhole_red_marked_with_shortest_path(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = write_fixture(Path(tmp), {"handler/SessionGatewayRouter.java": BUGGY_GATEWAY})
            report = auditor.audit_repository(root)

        finding_ids = [item["id"] for item in report["findings"]]
        self.assertEqual(finding_ids, ["V8"])

        chain = report["shortest_paths"]["V8"]
        states = [chain[0]["src"]] + [step["dst"] for step in chain]
        self.assertEqual(states, ["LOBBY", "TOWN", "STAGE_LOADING", "LOBBY", "BLACKHOLE"])
        self.assertEqual(chain[-2]["opcode"], "0x8CAF")
        self.assertEqual(chain[-1]["opcode"], "0xD20F")
        self.assertIn("BLACKHOLE [shape=doubleoctagon", report["dot"])
        self.assertIn("SHORTEST_PATH[V8]: LOBBY -> TOWN -> STAGE_LOADING -> LOBBY -> BLACKHOLE", report["dot"])
        self.assertIn("class BLACKHOLE blackhole;", report["mermaid"])

    def test_synthetic_all_fixed_clears_all_alerts_automatically(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = write_fixture(Path(tmp))
            report = auditor.audit_repository(root)

        self.assertEqual(report["findings"], [])
        self.assertEqual(report["shortest_paths"], {})
        self.assertEqual(report["positive_controls"][0]["status"], "SAFE")
        self.assertNotIn('color="#D32F2F"', report["dot"])
        self.assertNotIn("stroke:#D32F2F", report["mermaid"])

    def test_scoped_send_fix_for_stage_clear_clears_v3(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = write_fixture(
                Path(tmp),
                {
                    "handler/StageClearRewards.java": FIXED_STAGE_CLEAR_SCOPED_SEND,
                    "protocol/LoadingGate.java": BUGGY_LOADING_GATE,
                },
            )
            report = auditor.audit_repository(root)

        finding_ids = [item["id"] for item in report["findings"]]
        self.assertEqual(finding_ids, ["V8_TIMEOUT"])
        self.assertNotIn("V3", finding_ids)

    def test_positive_control_0x1b1d_detects_guard_regression(self) -> None:
        broken_sync = """
package org.jfzr.game;
public final class StageSettlementSync {
  public void claim(Session session, byte[] payload) {
    context.sendPacket(session, new Packet(StageSettlementCodec.REWARD, payload));
  }
  private boolean scene(Session clientSession) {
    return clientSession.characterId() > 0 && !clientSession.villageEntry();
  }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = write_fixture(Path(tmp), {"game/StageSettlementSync.java": broken_sync})
            report = auditor.audit_repository(root)

        self.assertEqual(report["positive_controls"][0]["status"], "VIOLATION")
        self.assertIn("CTRL_0x1B1D_REGRESSION", {item["id"] for item in report["findings"]})


if __name__ == "__main__":
    unittest.main()
