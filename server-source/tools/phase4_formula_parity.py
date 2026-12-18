#!/usr/bin/env python3
"""Compare selected native Lua 5.1 tables/helpers with the live Java balance engine.

【模块职责】区分原公式的载入、调用、实际比对与仍未支持的功能。
【上游入口与下游输出】读取本机原 Lua 和同轮 JAR，返回样本计数、覆盖和独立拒绝对照。
【线程模型与不变量】隔离短命 Lua/JVM；不读取玩家库，不往原始脚本写入。
【安全修改指南（供人类与轻量 AI 阅读）】先跑本目录回归；测试公式不应当替代生产实现。
"""

import argparse
import json
import math
from hashlib import file_digest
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

local function shallow(source)
  local result = {}
  for key, value in pairs(source) do result[key] = value end
  return result
end

assert(_VERSION == "Lua 5.1", "requires Lua 5.1")
local env = {math=shallow(math), string=shallow(string), table=shallow(table),
             type=type, tonumber=tonumber, tostring=tostring, assert=assert,
             ipairs=ipairs, pairs=pairs, next=next, unpack=unpack, select=select}
local f = assert(io.open(out_path, "wb"))
local providers = {}
local loaded = 0

local function names(data)
  table.sort(data)
  return table.concat(data, ",")
end

for _, name in ipairs(scripts) do
  local fn, err = loadfile(formula_dir .. "/" .. name)
  assert(fn, "Lua 5.1 loadfile failed for " .. name .. ": " .. tostring(err))
  local before = shallow(env)
  local ok = pcall(setfenv(fn, env))
  local functions, declarations = {}, {}
  for key, value in pairs(env) do
    if before[key] ~= value and ok then
      if type(value) == "function" then
        providers[key] = name
        functions[#functions + 1] = key
      elseif type(value) == "table" then
        declarations[#declarations + 1] = key
      end
    end
  end
  if not ok then
    for key in pairs(env) do env[key] = nil end
    for key, value in pairs(before) do env[key] = value end
  end
  f:write(string.format("SCRIPT\t%s\t%s\t%s\t%s\n", name, ok and "initialized" or "initializer_error",
    names(functions), names(declarations)))
  loaded = loaded + 1
end

local RequiredArmorList, NpcStatus = assert(env.RequiredArmorList), assert(env.NpcStatus)
f:write(string.format("LOADED\t%d\n", loaded))
local calls = {}
local function track(name, owner)
  assert(providers[name] == owner, "native formula from unexpected script: " .. name)
  local entry = env[name]
  calls[name] = 0
  env[name] = function(...)
    calls[name] = calls[name] + 1
    return entry(...)
  end
end
track("RequiredValuePatternCalculate", "VerifyHit.lua")
track("RequiredValuePatternArmor", "GetDamage.lua")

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

-- Independent original Lua functions, paired against the production FormulaTables methods.
local levels = {1, 9, 14, 15, 29, 30, 44, 45, 59, 60, 64, 65, 69, 70, 74, 75}
for _, kind in ipairs({"HitRating", "EvadeRating", "CriticalRating", "EvadeCriticalRating", "Armor"}) do
  local thresholds = assert(env["Required" .. kind .. "List"])
  local base = assert(env[kind .. "_BaseProbability"])
  local slope = assert(env[kind .. "_DeltaPerValueDiff"])
  local floor, limit = assert(env[kind .. "_Min"]), assert(env[kind .. "_Max"])
  for _, level in ipairs(levels) do
    local required = assert(thresholds[level])
    local edge = math.max(0, required * (1 + (limit - base) / slope))
    local seen = {}
    for _, rating in ipairs({0, required * .5, required - .25, required, required + .25,
                             required * 1.5, math.max(0, edge - .125), edge, edge + .125, required * 25}) do
      local serial = string.format("%.17g", rating)
      -- A flat or saturated branch may share a boundary with a regular node.
      if not seen[serial] then
        seen[serial] = true
        local chance
        if kind == "Armor" then
          chance = env.RequiredValuePatternArmor(rating, level)
        else
          chance = env.RequiredValuePatternCalculate(rating, level, thresholds, base, slope, floor, limit)
        end
        f:write(string.format("NATIVE_RATING\t%s\t%d\t%s\t%.17g\n", kind, level, serial, chance))
      end
    end
  end
end

-- Reuse native-authored knots that were NOT in the legacy 8-level grid.
local legacy = {[1]=true, [10]=true, [15]=true, [30]=true, [45]=true, [60]=true, [70]=true, [75]=true}
local roles = {"WARRIOR", "THIEF", "WIZARD", "ARCHER"}
local ranks = {{id="NORMAL"}, {id="ELITE", field="EliteRate"}, {id="NAMED", field="NamedRate"},
               {id="CHAMPION", field="ChampionRate"}, {id="BOSS", field="BossRate"}}
local hp = assert(NpcStatus.MaxHp)
for _, role in ipairs(roles) do
  for level = 1, 75 do
    if not legacy[level] then
      local node = assert(hp[level])
      for _, rank in ipairs(ranks) do
        local factor = rank.field and assert(node[rank.field]) or 1
        local expected = assert(hp[role]) * assert(node.Basis) * factor
        f:write(string.format("NATIVE_HP\t%d\t%s\t%s\t%.17g\n", level, role, rank.id, expected))
      end
    end
  end
end
for _, name in ipairs({"RequiredValuePatternCalculate", "RequiredValuePatternArmor"}) do
  f:write(string.format("CALLS\t%s\t%s\t%d\n", providers[name], name, calls[name]))
end
f:close()

-- Same single real helper invocation, with just one declared synthetic input varied.
-- The wrong row is delivered to the same Java harness independently of the pass counters.
local fixture = assert(io.open(arg[3], "wb"))
local kind, level = "HitRating", 65
local input = assert(env.RequiredHitRatingList[level])
local expected = env.RequiredValuePatternCalculate(input, level, env.RequiredHitRatingList,
  env.HitRating_BaseProbability + .125, env.HitRating_DeltaPerValueDiff, env.HitRating_Min, env.HitRating_Max)
fixture:write(string.format("NATIVE_RATING\t%s\t%d\t%.17g\t%.17g\n", kind, level, input, expected))
fixture:close()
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
    int nativeRating = 0;
    int nativeHp = 0;
    double maxAbsErr = 0.0;
    var identities = new HashSet<String>();
    boolean control = args.length == 3 && args[2].equals("control");
    for (String line : Files.readAllLines(tsv)) {
      if (line.isBlank()) continue;
      String[] c = line.split("\t");
      switch (c[0]) {
        case "SCRIPT", "CALLS" -> { continue; }
        case "NATIVE_RATING" -> {
          String key = String.join(":", c[0], c[1], c[2], c[3]);
          if (!identities.add(key)) throw new AssertionError("Duplicate case " + key);
          double original = Double.parseDouble(c[4]);
          double observed = tables.rating(c[1], Double.parseDouble(c[3]), Integer.parseInt(c[2]));
          maxAbsErr = Math.max(maxAbsErr, same(original, observed, 1e-10, key));
          nativeRating++;
        }
        case "NATIVE_HP" -> {
          String key = String.join(":", c[0], c[1], c[2], c[3]);
          if (!identities.add(key)) throw new AssertionError("Duplicate case " + key);
          double original = Double.parseDouble(c[4]);
          double observed = tables.npc("MaxHp", Integer.parseInt(c[1]), c[2], c[3]);
          double deviation = same(original, observed, Math.max(1.0, Math.abs(original)) * 1e-9, key);
          maxAbsErr = Math.max(maxAbsErr, deviation);
          nativeHp++;
        }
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
    if (control) throw new AssertionError("Negative control unexpectedly matched");
    if (loadedScripts != 19 || nativeRating == 0 || nativeHp == 0) {
      throw new AssertionError("Missing native formula coverage");
    }
    System.out.printf(
        "{\"lua51_scripts_loaded\":%d,\"legacy_checks\":%d,\"native_rating_vectors\":%d,"
        + "\"native_npc_hp_vectors\":%d,\"max_abs_error\":%.3e}%n",
        loadedScripts, checked, nativeRating, nativeHp, maxAbsErr);
  }

  private static double same(double expected, double observed, double epsilon, String key) {
    if (!Double.isFinite(expected) || !Double.isFinite(observed) || Math.abs(expected - observed) > epsilon) {
      throw new AssertionError(key + " differs: expected=" + expected + " observed=" + observed);
    }
    return Math.abs(expected - observed);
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


def file_sha(path):
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def script_ledger(lines, directory, result):
    scripts = {}
    calls = {}
    counts = {}
    ratings = {}
    keys = set()
    for row in lines:
        label, *fields = row.split("\t")
        if label == "SCRIPT":
            name, init, functions, tables = fields
            if name in scripts or init not in {"initialized", "initializer_error"}:
                raise ValueError("Repeated/invalid script provenance")
            scripts[name] = dict(compiled=True, chunk_invoked=True, initializer=init,
                                 functions=functions.split(",") if functions else [],
                                 tables=tables.split(",") if tables else [], actual_calls={}, checked={})
        elif label == "CALLS":
            owner, function, count = fields
            if (owner, function) in calls or int(count) < 1:
                raise ValueError("Repeated or empty callback proof")
            calls[owner, function] = int(count)
        elif label != "LOADED":
            record_input(label, fields, keys, counts, ratings)
    if len(scripts) != result["lua51_scripts_loaded"] or len(scripts) != 19:
        raise ValueError("Incomplete Lua census")
    for (owner, function), count in calls.items():
        if function not in scripts[owner]["functions"]:
            raise ValueError("Callback owner not attested by loader")
        scripts[owner]["actual_calls"][function] = count
    annotate(scripts, counts, ratings, result)
    for name, row in scripts.items():
        row["source_sha256"] = file_sha(directory / name)
        row["functions_not_called"] = sorted(set(row["functions"]) - row["actual_calls"].keys())
        row["tables_not_checked"] = sorted(set(row["tables"]) - row["checked"].keys())
    return scripts, counts


def record_input(label, fields, keys, counts, ratings):
    case = label, tuple(fields[:-2] if label == "P4_CRIT" else fields[:-1])
    if case in keys:
        raise ValueError("Repeated comparison inputs")
    keys.add(case)
    counts[label] = counts.get(label, 0) + 1
    if label == "NATIVE_RATING":
        ratings[fields[0]] = ratings.get(fields[0], 0) + 1


def annotate(scripts, counts, ratings, result):
    native_ratings = counts["NATIVE_RATING"]
    wrapped = scripts["GetDamage.lua"]["actual_calls"]["RequiredValuePatternArmor"]
    direct = scripts["VerifyHit.lua"]["actual_calls"]["RequiredValuePatternCalculate"]
    if direct != native_ratings or not 0 < wrapped < native_ratings:
        raise ValueError("Formula invocation counts do not match actual rating rows")
    if native_ratings != result["native_rating_vectors"] or counts["NATIVE_HP"] != result["native_npc_hp_vectors"]:
        raise ValueError("Native comparison count mismatch")
    scripts["VerifyHit.lua"]["checked"]["RequiredValuePatternCalculate"] = dict(
        direct_vectors=direct - wrapped, indirect_via_armor=wrapped)
    scripts["GetDamage.lua"]["checked"]["RequiredValuePatternArmor"] = dict(direct_vectors=wrapped)
    tables = scripts["RequiredValueTable.lua"]["checked"]
    categories = {"HitRating", "EvadeRating", "CriticalRating", "EvadeCriticalRating", "Armor"}
    if set(ratings) != categories or sum(ratings.values()) != native_ratings or ratings["Armor"] != wrapped:
        raise ValueError("Unknown native table coverage")
    for kind, observed in ratings.items():
        tables[f"Required{kind}List"] = dict(vectors=observed, scope="rating helper inputs, not whole table")
    tables["RequiredArmorList"]["legacy_direct_values"] = counts["ARMOR_BASIS"]
    scripts["NpcStatus.lua"]["checked"]["NpcStatus"] = dict(
        max_hp_compositions=counts["NATIVE_HP"] + counts["NPC_HP"],
        scope="MaxHp, four roles/five ranks/levels 1–75, not other stats")


def java_run(java, cp, work, resource, vectors, control=False):
    run = [str(java), "--enable-native-access=ALL-UNNAMED", "-cp", os.pathsep.join([str(work), cp]),
           "ParityRunner", str(resource.resolve()), str(vectors)]
    if control:
        run.append("control")
    return subprocess.run(run, text=True, capture_output=True, timeout=60)


def reject_expected(result):
    if result.returncode != 1 or "NATIVE_RATING:HitRating:65:" not in result.stderr:
        raise ValueError("Negative fixture did not trip expected comparison")
    if " differs: expected=" not in result.stderr:
        raise ValueError("Negative fixture failed for an unrelated reason")


def parity(args, work):
    javac = find_javac()
    java = javac.with_name("java.exe" if os.name == "nt" else "java")
    cp = os.pathsep.join([str(args.jar.resolve()), str(ROOT.parent / "app/lib/*")])
    harness, tsv, fixture = work / "parity.lua", work / "vectors.tsv", work / "negative.tsv"
    jfile = work / "ParityRunner.java"
    source = args.resource.resolve() / "Common/Script/Formula"
    harness.write_text(LUA_PARITY_HARNESS, encoding="utf-8")
    subprocess.run([str(args.lua.resolve()), str(harness), str(source), str(tsv), str(fixture)],
                   check=True, timeout=45)
    jfile.write_text(JAVA_VERIFIER, encoding="utf-8")
    subprocess.run([str(javac), "--release", "21", "-encoding", "UTF-8", "-cp", cp, "-d", str(work), str(jfile)],
                   check=True, timeout=120)
    result = java_run(java, cp, work, args.resource, tsv)
    if result.returncode:
        raise ValueError(f"ParityRunner failed ({result.returncode}): {result.stderr[-1200:]}")
    native = json.loads(result.stdout.strip())
    scripts, input_counts = script_ledger(tsv.read_text(encoding="utf-8").splitlines(), source, native)
    reject_expected(java_run(java, cp, work, args.resource, fixture, control=True))
    native.update(pid=os.getpid(), jar_sha256=file_sha(args.jar), lua_executable_sha256=file_sha(args.lua),
                  scripts=scripts, distinct_inputs_by_category=input_counts, vectors_sha256=file_sha(tsv),
                  legacy_exact_checks=native["legacy_checks"] - input_counts["DMG_VEC"],
                  legacy_vanilla_positive_only=input_counts["DMG_VEC"], negative_fixture_sha256=file_sha(fixture),
                  negative_fixture="HitRating_BaseProbability changed by +0.125 for one synthetic input; rejected",
                  scope="selected helpers and tables only; not 19-script behavioral equivalence")
    return native


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--resource", type=Path, required=True)
    p.add_argument("--jar", type=Path, required=True)
    p.add_argument("--lua", type=Path, required=True)
    p.add_argument("--receipt", type=Path)
    args = p.parse_args()
    with tempfile.TemporaryDirectory(prefix="p4-parity-", ignore_cleanup_errors=True) as temp:
        result = parity(args, Path(temp))
    if args.receipt is not None:
        with args.receipt.open("x", encoding="utf-8") as stream:
            json.dump(result, stream, sort_keys=True, indent=2)
            stream.write("\n")
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
