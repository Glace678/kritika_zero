#!/usr/bin/env python3
"""Normal encrypted loopback play with an explicitly enabled, disposable solo-feedback profile."""

import argparse
import json
import os
from pathlib import Path
import struct
import time
from concurrency_e2e import Runner
from gameplay_e2e import build_hit, item_hash, op_hash16, read_wstr
from local_qa import LocalServer


class Observer(Runner):
    def __init__(self, server):
        super().__init__(server, 619)
        self.numeric = {}
        self.flags = {}
        self.broken = {}
        self.recovered = {}
        self.feedback = 0
        self.dead_targets = set()

    def hits(self, npcs, stage, sector, goal):
        # Preparatory normal play may genuinely kill a low-HP enemy; never send a hit to its stale serial.
        return super().hits([n for n in npcs if n[1] not in self.dead_targets], stage, sector, goal)

    def observe(self, frames):
        super().observe(frames)
        for opcode, body in frames:
            if opcode not in (8730, 27309) or len(body) < 12:
                continue
            actor, tag, kind, count = struct.unpack_from("<IHHI", body)
            if tag != op_hash16("StatusBundle") or kind != 52878 or count > 128:
                continue
            values = {}
            offset = 12
            for unused in range(count):
                key = struct.unpack_from("<I", body, offset)[0]
                offset += 4
                if opcode == 8730:
                    value = struct.unpack_from("<d", body, offset)[0]
                    offset += 8
                else:
                    value, offset = read_wstr(body, offset)
                values[key] = value
            if opcode == 27309:
                assert body[offset] in (0, 1)
                offset += 1
            assert len(body) - offset in (0, 3)
            if opcode == 8730 and item_hash("CurrentToughnessGauge") in values:
                self.numeric[actor] = values
                self.feedback += 1
            if opcode == 27309 and item_hash("IsOnToughnessGauge") in values:
                previous = self.flags.get(actor)
                value = values[item_hash("IsOnToughnessGauge")]
                if value == "false":
                    self.broken.setdefault(actor, time.monotonic())
                if previous == "false" and value == "true":
                    self.recovered[actor] = time.monotonic()
                self.flags[actor] = value
                self.feedback += 1


def select_normal_target(role, selected, sector):
    if selected:
        return
    ids = role.popids("Ep01Stage01", "Sector0" + str(sector + 1))
    choices = [
        x for x in role.current_spawns if x[4] > 0 and role.hostile(x[5] or ids.get(x[2], ""))
    ]
    for choice in sorted(choices, key=lambda x: x[4], reverse=True):
        target = choice[1]
        hp = choice[4]
        for unused in range(20):
            role.g.send(0xA6B8, build_hit(target, role.serial, 1))
            body, _ = role.g.until(0xE776)
            actor, hp = struct.unpack_from("<IQ", body)
            assert actor == target, "HP belongs to a different actor"
            role.g.drain()
            if hp == 0:
                role.dead_targets.add(target)
                break
            if target in role.broken:
                break
        if hp == 0:
            continue
        assert target in role.broken, "native status feedback did not show a break"
        deadline = time.monotonic() + 5
        while target not in role.recovered and time.monotonic() < deadline:
            role.g.drain()
        assert target in role.recovered, (
            "timer did not restore armor without another attack"
        )
        assert role.recovered[target] >= role.broken[target]
        values = role.numeric[target]
        assert (
            values[item_hash("CurrentToughnessGauge")]
            == values[item_hash("MaxToughnessGauge")]
        )
        selected.append(target)
        return




def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ("jar", "db", "resource-root", "work-dir"):
        p.add_argument("--" + name, required=True)
    args = p.parse_args()
    old = os.environ.get("_JAVA_OPTIONS", "")
    os.environ["_JAVA_OPTIONS"] = old + " -Djfzr.toughness.enabled=true"
    result = {}
    try:
        with LocalServer(args.jar, args.db, args.resource_root, args.work_dir) as server:
            r = Observer(server)
            try:
                assert r.login() == (True, "Ep01Stage01")
                selected = []

                r.dungeon("Ep01Stage01", True, on_sector=lambda sector: select_normal_target(r, selected, sector))
                assert selected, "no surviving normal target was available for the timer proof"
                server.verify_log()
                result = {
                    "loopback_only": True,
                    "ordinary_tutorial_clear": True,
                    "status_frames_observed": r.feedback,
                    "broken_then_timer_recovered": len(selected) == 1 and selected[0] in r.recovered,
                    "zero_server_errors": True,
                    "windows_visual_verified": False,
                }
            finally:
                r.close()
    finally:
        if old:
            os.environ["_JAVA_OPTIONS"] = old
        else:
            os.environ.pop("_JAVA_OPTIONS", None)
    (Path(args.work_dir) / "toughness-e2e-result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result))


if __name__ == "__main__":
    main()
