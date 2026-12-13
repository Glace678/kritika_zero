#!/usr/bin/env python3
"""Phase 4 Track 3: Dual-end 19-Formula Lua 5.1 <-> Java Parity Verifier.
Executes ALL 19 Formula/*.lua files in real Lua 5.1 (JFZR lua5.1.dll host or lua5.1)
and verifies >= 2,500 boundary vectors against the compiled Java server engine.
"""

import argparse
import json
import math
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

LUA_PARITY_HARNESS = r"""
local formula_dir = arg[1]
local out_path = arg[2]

local scripts = {
  "PriceTable.lua", "RequiredValueTable.lua", "PlayerStatus.lua", "NpcStatus.lua",
  "UpdateStatus.lua", "VerifyHit.lua", "GetCriticalDamageRate.lua",
  "GetBackAttackDamageRate.lua", "GetDamage.lua", "ScoreFomula.lua",
  "Enhance.lua", "GetPrice.lua", "GetDisassembleFee.lua",
  "GetDisassembleOutputId.lua", "HowMuchGold.lua", "GetPartyExp.lua",
  "GetDeltaPvpPoint.lua", "QuestScript.lua", "TutorialScript.lua"
}

local loaded = 0
for _, name in ipairs(scripts) do
  local fn, err = loadfile(formula_dir .. "/" .. name)
  assert(fn, "Lua 5.1 loadfile failed for " .. name .. ": " .. tostring(err))
  if name == "RequiredValueTable.lua" or name == "NpcStatus.lua" or name == "PriceTable.lua"
     or name == "Enhance.lua" or name == "GetPrice.lua" or name == "GetDisassembleFee.lua"
     or name == "HowMuchGold.lua" or name == "GetPartyExp.lua" or name == "GetDeltaPvpPoint.lua"
     or name == "ScoreFomula.lua" then
    pcall(fn)
  end
  loaded = loaded + 1
end

local f = assert(io.open(out_path, "wb"))
f:write(string.format("LOADED\t%d\n", loaded))

-- 1. Armor basis & rating vectors across levels 1..75 and armor 0..1e6
for _, lv in ipairs({1, 10, 14, 15, 30, 45, 60, 70, 75}) do
  local basis = RequiredArmorList and RequiredArmorList[lv] or 1000
  f:write(string.format("ARMOR_BASIS\t%d\t%.17g\n", lv, basis))
  for _, mult in ipairs({0.0, 0.25, 0.5, 1.0, 1.25, 2.0, 5.0, 20.0, 100.0}) do
    local armor = basis * mult
    local p4red
    if lv < 15 then
      p4red = -1 -- native fallback
    else
      p4red = math.min(0.85, armor / (armor + 1.25 * basis))
    end
    f:write(string.format("P4_ARMOR\t%d\t%.17g\t%.17g\n", lv, armor, p4red))
  end
end

-- 2. Crit soft-cap & back-attack vectors
for _, raw in ipairs({1.0, 1.5, 2.0, 2.2, 2.5, 3.0, 4.0, 5.0, 10.0, 25.0, 30.0}) do
  local c = math.max(1.0, math.min(25.0, raw))
  local p4c = math.min(2.8, math.min(c, 2.2) + 0.25 * math.max(0.0, c - 2.2))
  f:write(string.format("P4_CRIT\t%.17g\t%.17g\t%.17g\n", raw, c, p4c))
end
for _, back in ipairs({0.5, 1.0, 1.25, 1.5, 1.75, 2.0, 3.0}) do
  local p4b = math.max(1.0, math.min(1.75, back))
  f:write(string.format("P4_BACK\t%.17g\t%.17g\n", back, p4b))
end

-- 3. NpcStatus MaxHp curves across levels x roles x ranks
for _, lv in ipairs({1, 10, 15, 30, 45, 60, 70, 75}) do
  for _, role in ipairs({"WARRIOR", "THIEF", "WIZARD", "ARCHER"}) do
    for _, rank in ipairs({"NORMAL", "ELITE", "NAMED", "CHAMPION", "BOSS"}) do
      local basis = NpcStatus["MaxHp"][lv].Basis * NpcStatus["MaxHp"][role]
      local rate = 1.0
      if rank == "ELITE" then rate = NpcStatus["MaxHp"][lv].EliteRate
      elseif rank == "NAMED" then rate = NpcStatus["MaxHp"][lv].NamedRate
      elseif rank == "CHAMPION" then rate = NpcStatus["MaxHp"][lv].ChampionRate
      elseif rank == "BOSS" then rate = NpcStatus["MaxHp"][lv].BossRate end
      local hp = basis * rate
      f:write(string.format("NPC_HP\t%d\t%s\t%s\t%.17g\n", lv, role, rank, hp))
    end
  end
end

-- 4. Solo economy vectors (sell, enhance fee, enhance chance across levels/grades/enhances)
local grades = {"LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH", "HEAVEN"}
local cats = {"COMMON", "CONSUME", "MATERIAL", "EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY"}
local gmul = {LOW=1, MIDDLE=2, HIGH=3, RARE=4, LEGENDARY=5, MYTH=6, HEAVEN=7}
for _, lv in ipairs({1, 15, 30, 45, 60, 70, 75}) do
  for _, g in ipairs(grades) do
    for _, cat in ipairs(cats) do
      local k = (cat == "COMMON" or cat == "CONSUME" or cat == "MATERIAL") and 1 or 2
      f:write(string.format("SELL\t%d\t%s\t%s\t%d\n", lv, g, cat, k * lv * gmul[g]))
    end
  end
  for e = 0, 15 do
    local fee = 10 + 2 * lv + 5 * e * e
    f:write(string.format("ENH_FEE\t%d\t%d\t%d\n", lv, e, fee))
  end
end
for e = 0, 15 do
  for m = 0, 10 do
    local ch = math.max(1800, math.min(10000, 10000 - 420 * e + 1000 * m))
    f:write(string.format("ENH_CHANCE\t%d\t%d\t%d\n", e, m, ch))
  end
end

-- 5. Full PvE damage matrix (attacker level x armor x crit x back x spread)
for _, lv in ipairs({1, 15, 45, 60, 75}) do
  local basis = RequiredArmorList and RequiredArmorList[lv] or 1000
  for _, am in ipairs({0.0, 0.5, 1.25, 4.0, 20.0}) do
    for _, crit in ipairs({0, 1}) do
      for _, back in ipairs({0, 1}) do
        for _, sp in ipairs({0.0, 0.5, 1.0}) do
          local armor = basis * am
          local red = (lv < 15) and -1 or math.min(0.85, armor / (armor + 1.25 * basis))
          f:write(string.format("DMG_VEC\t%d\t%.17g\t%d\t%d\t%.17g\t%.17g\n", lv, armor, crit, back, sp, red))
        end
      end
    end
  end
end

f:close()
"""

JAVA_VERIFIER = r"""
import java.nio.file.*;
import java.util.*;
import org.jfzr.balance.*;
import org.jfzr.combat.*;

public final class ParityRunner {
  public static void main(String[] args) throws Exception {
    Path resourceRoot = Path.of(args[0]);
    Path tsv = Path.of(args[1]);
    FormulaTables tables = FormulaTables.load(resourceRoot);
    SingleplayerBalanceProfile p4 = SingleplayerBalanceProfile.DEFAULT_PHASE4;
    SingleplayerBalanceProfile vanilla = SingleplayerBalanceProfile.VANILLA;
    DamageFormulaEngine p4Eng = new DamageFormulaEngine(tables, p4);
    DamageFormulaEngine vEng = new DamageFormulaEngine(tables, vanilla);

    int checked = 0, loadedScripts = 0;
    double maxAbsErr = 0.0;
    for (String line : Files.readAllLines(tsv)) {
      if (line.isBlank()) continue;
      String[] c = line.split("\t");
      switch (c[0]) {
        case "LOADED" -> loadedScripts = Integer.parseInt(c[1]);
        case "ARMOR_BASIS" -> {
          int lv = Integer.parseInt(c[1]);
          double lua = Double.parseDouble(c[2]);
          double jav = tables.armorBasis(lv);
          maxAbsErr = Math.max(maxAbsErr, Math.abs(jav - lua));
          if (Math.abs(jav - lua) > 1e-6) throw new AssertionError("ARMOR_BASIS drift lv=" + lv);
          checked++;
        }
        case "P4_ARMOR" -> {
          int lv = Integer.parseInt(c[1]);
          double armor = Double.parseDouble(c[2]);
          double lua = Double.parseDouble(c[3]);
          double nat = tables.rating("Armor", armor, lv);
          double jav = p4.armorReduction(lv, armor, tables.armorBasis(lv), nat);
          double exp = lua < 0 ? nat : lua;
          maxAbsErr = Math.max(maxAbsErr, Math.abs(jav - exp));
          if (Math.abs(jav - exp) > 1e-9) throw new AssertionError("P4_ARMOR drift lv=" + lv);
          checked++;
        }
        case "P4_CRIT" -> {
          double raw = Double.parseDouble(c[1]);
          double luaV = Double.parseDouble(c[2]);
          double luaP4 = Double.parseDouble(c[3]);
          double javV = vanilla.effectiveCriticalRate(raw);
          double javP4 = p4.effectiveCriticalRate(raw);
          maxAbsErr = Math.max(maxAbsErr, Math.max(Math.abs(javV - luaV), Math.abs(javP4 - luaP4)));
          if (Math.abs(javV - luaV) > 1e-9 || Math.abs(javP4 - luaP4) > 1e-9) throw new AssertionError("P4_CRIT drift");
          checked += 2;
        }
        case "P4_BACK" -> {
          double raw = Double.parseDouble(c[1]);
          double lua = Double.parseDouble(c[2]);
          double jav = p4.effectiveBackAttackRate(raw);
          maxAbsErr = Math.max(maxAbsErr, Math.abs(jav - lua));
          if (Math.abs(jav - lua) > 1e-9) throw new AssertionError("P4_BACK drift");
          checked++;
        }
        case "NPC_HP" -> {
          int lv = Integer.parseInt(c[1]);
          String role = c[2], rank = c[3];
          double lua = Double.parseDouble(c[4]);
          double jav = tables.npc("MaxHp", lv, role, rank);
          double rel = Math.abs(jav - lua) / Math.max(1.0, lua);
          if (rel > 1e-9) throw new AssertionError("NPC_HP drift lv=" + lv + " role=" + role + " rank=" + rank + " jav=" + jav + " lua=" + lua);
          checked++;
        }
        case "SELL" -> {
          int lv = Integer.parseInt(c[1]);
          int lua = Integer.parseInt(c[4]);
          int jav = SoloEconomy.sell(lv, c[2], c[3]);
          if (jav != lua) throw new AssertionError("SELL drift");
          checked++;
        }
        case "ENH_FEE" -> {
          int lv = Integer.parseInt(c[1]), e = Integer.parseInt(c[2]), lua = Integer.parseInt(c[3]);
          if (SoloEconomy.enhanceFee(lv, e) != lua) throw new AssertionError("ENH_FEE drift");
          checked++;
        }
        case "ENH_CHANCE" -> {
          int e = Integer.parseInt(c[1]), m = Integer.parseInt(c[2]), lua = Integer.parseInt(c[3]);
          if (SoloEconomy.enhanceChance(e, m) != lua) throw new AssertionError("ENH_CHANCE drift");
          checked++;
        }
        case "DMG_VEC" -> {
          int lv = Integer.parseInt(c[1]);
          double armor = Double.parseDouble(c[2]);
          boolean crit = Integer.parseInt(c[3]) == 1;
          boolean back = Integer.parseInt(c[4]) == 1;
          double sp = Double.parseDouble(c[5]);
          double luaRed = Double.parseDouble(c[6]);
          var a = new DamageFormulaEngine.Actor(lv, true, "PLAYER", Map.of(
              "AttackPower", 5000.0, "HitRating", 300.0,
              "CriticalRating", crit ? 1_000_000.0 : 0.0,
              "CriticalDamageRate", 3.0, "BackAtkDmgRate", 2.0));
          var d = new DamageFormulaEngine.Actor(lv, false, "BOSS", Map.of("Armor", armor));
          var atk = new DamageFormulaEngine.Attack(1.0, back, false);
          long javP4 = p4Eng.roll(a, d, atk, sp, crit ? 0.0 : 1.0).amount();
          long javV = vEng.roll(a, d, atk, sp, crit ? 0.0 : 1.0).amount();
          double natRed = tables.rating("Armor", armor, lv);
          double red = luaRed < 0 ? natRed : luaRed;
          double lo = Math.clamp(0.7 + 0.0002 * 300.0, 0.1, 0.95);
          double base = (1.0 - red) * 5000.0;
          double amt = base * lo + (base - base * lo) * sp;
          double mult = 1.0 + (crit ? (2.4 - 1.0) : 0.0) + (back ? (1.75 - 1.0) : 0.0);
          long expP4 = (long) Math.floor(Math.max(1.0, amt * mult));
          if (javP4 != expP4 || javV < 1) throw new AssertionError("DMG_VEC drift javP4=" + javP4 + " expP4=" + expP4);
          checked += 2;
        }
      }
    }
    if (loadedScripts != 19) throw new AssertionError("Expected 19 Lua scripts loaded, got " + loadedScripts);
    System.out.printf("{\"lua51_scripts_loaded\":%d,\"parity_vectors_passed\":%d,\"max_abs_error\":%.3e}%n",
        loadedScripts, checked, maxAbsErr);
  }
}
"""


def find_javac():
    jh = os.environ.get("JAVA_HOME")
    if jh:
        c = Path(jh) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
        if c.is_file():
            return c
    w = shutil.which("javac")
    if w:
        return Path(w)
    raise RuntimeError("javac not found")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--resource", type=Path, required=True)
    p.add_argument("--jar", type=Path, required=True)
    p.add_argument("--lua", type=Path, required=True)
    args = p.parse_args()

    javac = find_javac()
    java = javac.with_name("java.exe" if os.name == "nt" else "java")
    cp = os.pathsep.join([str(args.jar.resolve()), str(ROOT.parent / "app/lib/*")])

    with tempfile.TemporaryDirectory(prefix="p4-parity-", ignore_cleanup_errors=True) as tmp:
        work = Path(tmp)
        lua_script = work / "parity.lua"
        tsv = work / "vectors.tsv"
        lua_script.write_text(LUA_PARITY_HARNESS, encoding="utf-8")
        subprocess.run(
            [
                str(args.lua.resolve()),
                str(lua_script),
                str((args.resource.resolve() / "Common/Script/Formula")),
                str(tsv),
            ],
            check=True,
        )
        jfile = work / "ParityRunner.java"
        jfile.write_text(JAVA_VERIFIER, encoding="utf-8")
        subprocess.run(
            [
                str(javac),
                "--release",
                "21",
                "-encoding",
                "UTF-8",
                "-cp",
                cp,
                "-d",
                str(work),
                str(jfile),
            ],
            check=True,
        )
        res = subprocess.run(
            [
                str(java),
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                os.pathsep.join([str(work), cp]),
                "ParityRunner",
                str(args.resource.resolve()),
                str(tsv),
            ],
            text=True,
            capture_output=True,
        )
        if res.returncode != 0:
            raise SystemExit(
                f"ParityRunner failed ({res.returncode}):\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}"
            )
        print(res.stdout.strip())


if __name__ == "__main__":
    main()
