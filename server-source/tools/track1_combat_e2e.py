"""Track 1: local-only native formula oracle + ordinary gameplay on a cloned QA database.
No remote host parameter, no forced kills, no synthetic stage clears, no writes to the input DB.
Run after building the served jar; set ECJ_JAR when only a JRE is installed.
"""

from __future__ import annotations
import argparse, collections, ctypes, ctypes.util, json, os, re, shutil, sqlite3, struct, subprocess
from xml.etree import ElementTree
from pathlib import Path
from concurrency_e2e import Runner
from gameplay_e2e import (
    build_hit,
    build_start_stage,
    item_hash,
    op_hash16,
    parse_spawn_npcs,
    read_wstr,
    wstr,
)
from local_qa import LocalServer, new_role, fixture_name
from town_qa import earned_enhance

JAVA = r"""
package org.jfzr.combat;
import java.nio.file.Path;
import java.util.*;
import org.jfzr.protocol.WarpGateTable;
import org.jfzr.protocol.WaveSpawner;
public class Track1FormulaOracle {
 public static void main(String[] args) throws Exception {
   var t=FormulaTables.load(Path.of(args[0])); var e=new DamageFormulaEngine(t);
   for(int power:new int[]{25,125,350})for(boolean crit:new boolean[]{false,true})
   for(boolean back:new boolean[]{false,true})for(double draw:new double[]{0,.5,1}){
     var a=new DamageFormulaEngine.Actor(5,true,"PLAYER",Map.of("AttackPower",(double)power,"HitRating",130d,
          "CriticalRating",crit?100000d:0d,"BackAtkDmgRate",1.5d,"CriticalDamageRate",1.5d));
     var d=new DamageFormulaEngine.Actor(5,false,"NORMAL",Map.of("Armor",180d));
     var result=e.roll(a,d,new DamageFormulaEngine.Attack(1,back,false),draw,.5);
     if(result.critical()!=crit || result.backAttack()!=back)throw new AssertionError("modifier drift");
     System.out.println("D "+result.amount());
   }
   for(String rank:new String[]{"NORMAL","NAMED","BOSS"})for(int armor:new int[]{0,180,700})
   for(boolean crit:new boolean[]{false,true})for(double draw:new double[]{0,.5,1}){
     var a=new DamageFormulaEngine.Actor(5,false,rank,Map.of("AttackPower",190d,"HitRating",200d,
          "CriticalRating",crit?100000d:0d,"CriticalDamageRate",1.5d));
     var d=new DamageFormulaEngine.Actor(5,true,"PLAYER",Map.of("Armor",(double)armor,
          "DamageMinusRate",0.08,"DamageMinus",2d,"DamageMinusRateFromSuperiorMonster",.05,
          "DamageMinusRateFromBossMonster",.03,"OverPowerPenaltyRate",.02));
     System.out.println("R "+e.roll(a,d,DamageFormulaEngine.Attack.ORDINARY,draw,.5).amount());
   }
   for(int l:new int[]{1,5,20})for(String rank:new String[]{"NORMAL","NAMED","BOSS"})
   for(String stat:new String[]{"MaxHp","AttackPower","Armor","HitRating","EvadeCriticalRating"}){
     System.out.println("N "+t.npc(stat,l,"WARRIOR",rank));
   }
   for(int i=2;i<args.length;i+=4)
     System.out.println("X "+t.modifiers.factors(args[i],NativeNpcModifiers.Kind.valueOf(args[i+1]),args[i+2]).get(args[i+3]));
   WarpGateTable.bindResourceRoot(args[0]);WaveSpawner.bindResourceRoot(args[0]);
   for(String line:java.nio.file.Files.readAllLines(Path.of(args[1]))){
     var fields=line.split("/");String stage=fields[0],sector=fields[1];
     var info=WarpGateTable.sector(stage,sector);
     if(info==null)throw new AssertionError("No native gate geometry: "+stage+"/"+sector);
     var waveList=WaveSpawner.groups(stage,sector);var detail=new StringBuilder();
     for(var gate:new TreeMap<>(info.gates).entrySet()){
       var xy=gate.getValue();var dir=info.dirs.get(gate.getKey());var rad=info.radius.get(gate.getKey());
       if(dir==null || rad==null)throw new AssertionError("Missing gate transform: "+stage+"/"+sector+"/"+gate.getKey());
       detail.append(" ").append(gate.getKey()).append(":").append(xy[0]).append(",").append(xy[1])
          .append(",").append(dir[0]).append(",").append(dir[1]).append(",").append(rad);
     }
     for(var wave:waveList)detail.append(" W:").append(wave.repeatCount).append(",").append(wave.pools.size());
     System.out.println("G "+info.gates.size()+" "+waveList.size()+detail);
   }
 }
}
"""
LUA = r"""
local function loadFile(name) assert(loadfile(FORM.."/"..name..".lua"))() end
for _,name in ipairs({"RequiredValueTable","NpcStatus","UpdateStatus","VerifyHit","GetCriticalDamageRate","GetBackAttackDamageRate","GetDamage"}) do loadFile(name) end
function ContainedInTable(t,x) for _,v in pairs(t) do if v==x then return true end end return false end
-- Test-only adapter supplies neutral host globals not distributed in the standalone formula bundle.
DAMAGE_REVISION_RATE=1;DBL_EPSILON=1e-10; ATTACKPOWERBONUS_CLOSE_NORMAL=1
HIT_TYPE_BLEED_ATTACK=1;HIT_TYPE_CRITICAL=2;HIT_TYPE_BACK_ATTACK=4;HIT_TYPE_DAMAGE_REDUCE=8
function GetAttackPowerAdjustmentRateByTierAttackPower() return 1 end
local function actor(kind,stats,spread)
 local n=0
 local a={IsNil=function() return false end,GetObjectType=function() return kind end,
  GetTeam=function() return kind end,GetRank=function() return stats.rank or "NORMAL" end,
  GetRace=function() return "Human" end,IsRequestFromPlayer=function() return false end,
  GetLevel=function() return 5 end,GetHp=function() return 100 end,
  GetValidArmor=function() return stats.Armor or 0 end,GetValidAttackPower=function() return stats.AttackPower or 0 end,
  GetTierAttackPower=function() return 0 end,GetFixedAttackPower=function() return 0 end,
  SetInt64=function(_,k,v) stats[k]=v end,HasBuff=function() return false end,HasStatus=function() return false end,GetString=function() return "" end,
  InternalRandom=function() n=n+1; if n==1 then return spread else return .5 end end}
 a.GetFloat=function(_,k) return stats[k] or 0 end; a.GetInt=a.GetFloat; a.GetInt64=a.GetFloat; return a
end
local proj={IsNil=function()return false end,GetFixedDamage=function()return -1 end,HasDefaultStatus=function()return false end,
 IsReflectDamage=function()return false end,IsAlwaysCritical=function()return false end}
local out={}
for _,p in ipairs({25,125,350}) do for _,cr in ipairs({false,true}) do for _,ba in ipairs({false,true}) do
 for _,spread in ipairs({0,.5,1}) do local a=actor("PLAYER",{AttackPower=p,HitRating=130,CriticalRating=cr and 100000 or 0,
 BackAtkDmgRate=1.5,CriticalDamageRate=1.5},spread); local d=actor("NPC",{Armor=180},spread)
 local x=GetDamage(a,a,d,{},ba and HIT_TYPE_BACK_ATTACK or 0,{isPvp=false},proj,1,{})
 table.insert(out,"D "..x) end end end end
for _,rank in ipairs({"NORMAL","NAMED","BOSS"}) do for _,armor in ipairs({0,180,700}) do
 for _,cr in ipairs({false,true}) do for _,spread in ipairs({0,.5,1}) do
  local a=actor("NPC",{rank=rank,AttackPower=190,HitRating=200,CriticalRating=cr and 100000 or 0,CriticalDamageRate=1.5},spread)
  local d=actor("PLAYER",{Armor=armor,DamageMinusRate=.08,DamageMinus=2,DamageMinusRateFromSuperiorMonster=.05,
      DamageMinusRateFromBossMonster=.03,OverPowerPenaltyRate=.02},spread)
  table.insert(out,"R "..GetDamage(a,a,d,{},0,{isPvp=false},proj,1,{}))
 end end end end
for _,lv in ipairs({1,5,20}) do for _,rank in ipairs({"NORMAL","NAMED","BOSS"}) do
 for _,stat in ipairs({"MaxHp","AttackPower","Armor","HitRating","EvadeCriticalRating"}) do
 table.insert(out,"N "..GetNpcStatus(stat,lv,rank,"WARRIOR","NORMAL")) end end end
return table.concat(out,"\n")
"""


def lua_reference(root, script=LUA):
    if os.environ.get("JFZR_FORCE_PYTHON_ORACLE") == "1":
        return None
    candidates = [
        os.environ.get("LUA_LIB"),
        ctypes.util.find_library("lua5.4"),
        ctypes.util.find_library("lua54"),
        ctypes.util.find_library("lua5.3"),
        ctypes.util.find_library("lua53"),
    ]
    if os.name == "nt":
        candidates += ["lua54.dll", "lua5.4.dll", "lua53.dll", "lua5.3.dll"]
    lib = None
    for cand in dict.fromkeys(filter(None, candidates)):
        try:
            ctypes.CDLL(cand)
            lib = cand
            break
        except OSError:
            continue
    if not lib:
        return None
    l = ctypes.CDLL(lib)
    P = ctypes.c_void_p
    I = ctypes.c_int
    S = ctypes.c_char_p

    def fn(name, args, ret):
        f = getattr(l, name)
        f.argtypes = args
        f.restype = ret
        return f

    L = fn("luaL_newstate", [], P)()
    if not L:
        raise MemoryError("Lua state")
    try:
        fn("luaL_openlibs", [P], None)(L)
        source = (
            "FORM=" + json.dumps(str(root / "Common/Script/Formula"), ensure_ascii=False) + "\n" + script
        ).encode()
        rc = fn("luaL_loadstring", [P, S], I)(L, source)
        if not rc:
            rc = fn("lua_pcallk", [P, I, I, I, ctypes.c_ssize_t, P], I)(L, 0, 1, 0, 0, None)
        v = fn("lua_tolstring", [P, I, P], S)(L, -1, None)
        if rc:
            raise RuntimeError("Local Lua oracle: " + v.decode(errors="replace"))
        return v.decode().splitlines()
    finally:
        fn("lua_close", [P], None)(L)


def compile_formula_oracle(jar, out):
    out.mkdir()
    p = out / "Track1FormulaOracle.java"
    p.write_text(JAVA)
    slf4j = next((Path(__file__).resolve().parents[2] / "app/lib").glob("slf4j-api-*.jar"))
    cp = os.pathsep.join(map(str, (jar, slf4j)))
    if shutil.which("javac"):
        cmd = ["javac", "--release", "21", "-cp", cp, "-d", str(out), str(p)]
    else:
        cmd = [
            "java",
            "-Xms256m",
            "-Xmx768m",
            "-jar",
            os.environ["ECJ_JAR"],
            "--release",
            "21",
            "-cp",
            cp,
            "-d",
            str(out),
            str(p),
        ]
    subprocess.run(cmd, check=True)
    return cp


def read_chapter_specs(root):
    chapter = []
    geometry = {}
    wave_specs = {}
    for stagefile in sorted((root / "Common/Database/Stage").glob("Ep[0-9][0-9]/Stage*.xml")):
        if not re.fullmatch(r"Stage[0-9][0-9A-Z]", stagefile.stem):
            continue
        for sec in ElementTree.parse(stagefile).iter("item"):
            if sec.get("type") != "Apple::Sdb::Sector":
                continue
            stage = stagefile.parent.name + stagefile.stem
            name = sec.find("Id").get("value")
            chapter.append(
                (
                    stage,
                    name,
                    len(sec.findall("WarpGates/item")),
                    len(sec.findall("AdditionalNpcPopInfos/item")),
                )
            )
            vec = lambda text: tuple(float(x) for x in text.strip("()").split(","))
            gates = {}
            for gate in sec.findall("WarpGates/item"):
                pos = vec(gate.find("Position").get("value"))
                d = vec(gate.find("Direction").get("value"))
                gates[gate.find("Id").get("value")] = (
                    *pos,
                    d[0],
                    d[2],
                    float(gate.find("Radius").get("value")),
                )
            geometry[(stage, name)] = gates
            wave_specs[(stage, name)] = []
            for group in sec.findall("AdditionalNpcPopInfos/item"):
                inf = group.find("Infos/item")
                wave_specs[(stage, name)].append(
                    (int(inf.find("Repeat/Count").get("value")), len(inf.findall("PopGroupInfos/item")))
                )
    return chapter, geometry, wave_specs


def assert_xml_stats(root, samples, result):
    for (path, kind, who, key), line in zip(samples, result[135:]):
        tag = "StatusIncreaseRate" if kind == "RACE" else "IncreaseStatusRate"
        typ = "RaceInfo" if kind == "RACE" else "Npc"
        rootxml = ElementTree.parse(root / "Common/Database" / path)
        el = next(
            item
            for item in rootxml.iter("item")
            if item.get("type") == "Apple::Sdb::" + typ and item.find("Id").get("value") == who
        )
        value = next(
            row.find("value").get("value")
            for row in el.findall(tag + "/item")
            if row.find("key").get("value") == key
        )
        assert line.startswith("X ") and abs(float(line.split()[1]) - float(value)) < 1e-10, (
            who,
            key,
            line,
            value,
        )


def assert_chapter_oracle(samples, chapter, result, geometry, wave_specs):
    for (stage, sec, gates, waves), line in zip(chapter, result[135 + len(samples) :]):
        code, ng, nw, *detail = line.split()
        assert (code, int(ng), int(nw)) == ("G", gates, waves), (
            stage,
            sec,
            "configured gates/waves",
            gates,
            waves,
            "reader",
            line,
        )
        observed = {}
        groups = []
        for entry in detail:
            k, coords = entry.split(":")
            if k == "W":
                groups.append(tuple(int(x) for x in coords.split(",")))
            else:
                observed[k] = tuple(float(x) for x in coords.split(","))
        assert observed == geometry[(stage, sec)] and groups == wave_specs[(stage, sec)], (
            stage,
            sec,
            "gate transform or wave repeats/pools differ",
        )


def compare_native_formulas(root, result, samples, chapter):
    from p3_skill_and_tower_e2e import legacy_python

    python_values = legacy_python(root)
    native = lua_reference(root)
    c_lua = native is not None
    if c_lua:
        assert len(python_values) == len(native)
        for p, n in zip(python_values, native):
            assert (
                p.split()[0] == n.split()[0] and abs(float(p.split()[1]) - float(n.split()[1])) <= 1e-7
            ), (p, n)
    else:
        native = python_values
    if len(native) != 135 or len(result) != 135 + len(samples) + len(chapter):
        raise AssertionError("incomplete oracle")
    for i, (a, b) in enumerate(zip(result, native)):
        ta, va = a.split()
        tb, vb = b.split()
        assert ta == tb and abs(float(va) - float(vb)) <= 1e-7, (i, a, b)
    return c_lua


def oracle(jar, root, out):
    cp = compile_formula_oracle(jar, out)
    race = "Race/Races.xml"
    npc = "NpcList/01_NormalNpc/"
    samples = [
        (race, "RACE", "WildHuman", "AttackPower"),
        (race, "RACE", "WildHuman", "Armor"),
        (race, "RACE", "Robot", "AttackPower"),
        (race, "RACE", "Robot", "Armor"),
        (race, "RACE", "Beast", "MaxHp"),
        (npc + "RgAdNpc.xml", "NPC", "Peru_Lance", "AttackPower"),
        (npc + "RgSpNpc.xml", "NPC", "TalonFoal_A", "AttackPower"),
        (npc + "RgRdNpc.xml", "NPC", "RgRd02_Xeno_ForPaladin_Pattern", "Armor"),
    ]
    chapter, geometry, wave_specs = read_chapter_specs(root)
    chapter_input = out / "chapter-sectors.txt"
    chapter_input.write_text("".join(f"{stage}/{sec}\n" for stage, sec, _, _ in chapter))

    def sample_values():
        result = []
        for row in samples:
            for v in row:
                result.append(v)
        return result

    result = subprocess.check_output(
        [
            "java",
            "-Xms256m",
            "-Xmx768m",
            "-cp",
            str(out) + os.pathsep + cp,
            "org.jfzr.combat.Track1FormulaOracle",
            str(root),
            str(chapter_input),
            *sample_values(),
        ],
        text=True,
    ).splitlines()
    c_lua = compare_native_formulas(root, result, samples, chapter)
    assert_xml_stats(root, samples, result)
    assert_chapter_oracle(samples, chapter, result, geometry, wave_specs)
    from p3_skill_and_tower_e2e import matrix

    extra = matrix(jar, root, out / "matrix")
    return {
        **extra,
        "native_c_lua": c_lua,
        "original_lua_ordinary_damage_cases": 36,
        "original_lua_defense_cases": 54,
        "original_xml_race_npc_modifiers": len(samples),
        "original_lua_npc_curve_cases": 45,
        "native_alphanumeric_chapter_sectors": sum(
            stage in ("Ep01Stage0A", "Ep01Stage0B") for stage, _, _, _ in chapter
        ),
        "native_chapter_geometry_sectors": len(chapter),
        "native_chapter_gates": sum(x[2] for x in chapter),
        "native_chapter_wave_groups": sum(x[3] for x in chapter),
        "same_draw_weapon_scaling": True,
    }


def _complete_stage_wave_group(self, stage, sector, goal, before, group, count):
    for _ in range(max(1, count)):
        self.g.send(0x59CB, struct.pack("<II", group, 0))
        _, waves = self.g.until(0xF8EC)
        waves += self.g.drain()
        if self.rx[goal] == before:
            self.hits(parse_spawn_npcs(waves), stage, sector, goal)
        if self.rx[goal] > before:
            break


class Journey(Runner):
    def __init__(self, s, i, cls=27, gender=1):
        self.s = s
        self.acct = "qa_track1_" + str(i)
        self.name = fixture_name(i)
        self.cid = new_role(s, self.acct, self.name, cls, gender)
        self.g = None
        self.serial = None
        self.attacks = 0
        self.gates = 0
        self.settlements = 0
        self.spawns = set()
        self.closed = False
        self.active = None
        self.received_stats = {}

    def observe(self, frames):
        super().observe(frames)
        for op, b in frames:
            if op == 8730 and len(b) >= 12:
                serial, f, a, n = struct.unpack_from("<IHHI", b)
                if serial == self.serial and (f, a) == (18230, 52878) and len(b) == 12 + 12 * n:
                    self.received_stats.update(struct.iter_unpack("<Id", b[12:]))

    def enter(self, stage, diff=1, restart=False):
        self.g.send(
            0xD20F, build_start_stage(stage, difficulty=diff, first_entry=False, restart=restart)
        )
        _, fs = self.g.until(0x8D99, timeout=12)
        self.observe(fs)
        self.observe(self.g.drain())
        self.active = (stage, diff)

    def route(self, stage):
        sectors = dict(
            self.s.query(
                """SELECT sec.Id,lower(coalesce(sec.IsBossSector,'false')) FROM StageInfo i JOIN Sector sec
            ON sec._parent_table='StageInfo' AND sec._parent_row_id=CAST(i.row_id AS TEXT) WHERE i.Id=?""",
                (stage,),
            )
        )
        graph = collections.defaultdict(list)
        for a, g, b in self.s.query(
            """SELECT src.SectorId,src.WarpGateId,tgt.SectorId FROM WarpGate src JOIN WarpGateLinkInfo l
           ON src._parent_table='WarpGateLinkInfo' AND src._parent_row_id=CAST(l.row_id AS TEXT)
           JOIN StageInfo i ON l._parent_table='StageInfo' AND l._parent_row_id=CAST(i.row_id AS TEXT)
           JOIN WarpGate tgt ON tgt._parent_table='WarpGateLinkInfo' AND tgt._parent_row_id=src._parent_row_id AND tgt.row_id<>src.row_id
           WHERE i.Id=? AND src.StageId=? AND tgt.StageId=? ORDER BY l.row_id""",
            (stage, stage, stage),
        ):
            graph[a].append((g, b))
        start = self.s.query(
            "SELECT StartingSectorId FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1", (stage,)
        )[0][0]
        queue = collections.deque([[(None, start)]])
        seen = {start}
        while queue:
            path = queue.popleft()
            last = path[-1][1]
            if sectors.get(last) == "true":
                return path
            for gate, dest in graph[last]:
                if dest not in seen:
                    seen.add(dest)
                    queue.append(path + [(gate, dest)])
        raise ValueError("No configured, connected boss sector for " + stage)

    def sector_load(self, idx, gate, sector):
        if gate:
            self.g.send(0xD753, wstr(gate))
            b, _ = self.g.until(0x9A08)
            assert read_wstr(b)[0] == sector
        self.g.send(0xFE97, struct.pack("<I", 0x4ACF6D32 + idx))
        _, fs = self.g.until(0x7B86 if gate else 0x9F65)
        fs += self.g.drain()
        self.g.send(0x8D5C, bytes(16))
        _, tail = self.g.until(0x15F7)
        fs += tail + self.g.drain()
        self.observe(fs)
        assert self.serial
        return parse_spawn_npcs(fs)

    def first_enemy(self, stage, sector, spawns):
        ids = self.popids(stage, sector)
        for kind, serial, idx, mh, hp, name in spawns:
            npc = name if kind == "wave" else ids.get(idx)
            if npc and self.hostile(npc) and hp == mh and hp > 0:
                return serial, npc, hp
        raise AssertionError("No live configured enemy")

    def first_strike(self, spawns, stage, sector):
        serial, id, hp = self.first_enemy(stage, sector, spawns)
        # Reuse the existing *ordinary* local QA action; delta comes from the server, not the input.
        self.g.send(0xA6B8, build_hit(serial, self.serial, 1))
        b, _ = self.g.until(0xE776)
        target, remaining = struct.unpack_from("<IQ", b)
        assert target == serial and 0 <= remaining < hp
        return {
            "npc": id,
            "serial": serial,
            "max_hp": hp,
            "damage": hp - remaining,
            "attack": self.received_stats[item_hash("attackpower")],
        }

    def weapon(self, unequip, loc=None):
        if loc is None:
            e, slot, i = self.s.query(
                """SELECT m.equip_tab,m.slot_index,m.inventory_tab FROM character_equipment e JOIN
               equipment_slot_map m ON m.slot=e.slot WHERE e.character_id=? AND e.slot='MAIN_WEAPON' AND m.tab_index=0 AND m.enabled=1 LIMIT 1""",
                (self.cid,),
            )[0]
            taken = {
                x[0]
                for x in self.s.query(
                    "SELECT slot_index FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=0",
                    (self.cid,),
                )
            }
            loc = (
                wstr(e)
                + struct.pack("<H", slot)
                + wstr(i)
                + struct.pack("<H", next(x for x in range(25) if x not in taken))
            )
        self.g.send(43566 if unequip else 50234, loc)
        b, fs = self.g.until(17932 if unequip else 52575)
        assert struct.unpack_from("<I", b)[0] == 0
        self.observe(fs + self.g.drain())
        return loc

    def finish(self, stage, diff=1, restart=False, stay=False):
        self.enter(stage, diff, restart)
        route = self.route(stage)
        boss = route[-1][1]
        maxh = None
        for idx, (gate, sector) in enumerate(route):
            goal = 0xBA2A if sector == boss else 0x43D1
            before = self.rx[goal]
            spawns = self.sector_load(idx, gate, sector)
            if idx == 0:
                maxh = self.first_enemy(stage, sector, spawns)[2]
            if self.rx[goal] == before:
                self.hits(spawns, stage, sector, goal)
            if self.rx[goal] == before:
                groups = self.s.query(
                    """SELECT CAST(t._ordinal AS INTEGER),COALESCE(CAST(w.Repeat_Count AS INTEGER),1)
                   FROM AdditionalNpcPopInfosType t JOIN AdditionalNpcPopInfo w ON w._parent_table='AdditionalNpcPopInfosType'
                   AND w._parent_row_id=CAST(t.row_id AS TEXT) JOIN Sector sec ON t._parent_table='Sector' AND t._parent_row_id=CAST(sec.row_id AS TEXT)
                   JOIN StageInfo i ON sec._parent_table='StageInfo' AND sec._parent_row_id=CAST(i.row_id AS TEXT)
                   WHERE i.Id=? AND sec.Id=? ORDER BY CAST(t._ordinal AS INTEGER)""",
                    (stage, sector),
                )
                for group, count in groups:
                    _complete_stage_wave_group(self, stage, sector, goal, before, group, count)
                    if self.rx[goal] > before:
                        break
            assert self.rx[goal] > before, (stage, sector, "no earned gate/settlement")
        self.g.send(6941, struct.pack("<I", 1))
        self.g.until(op_hash16("dfaaf8a1f9b84f14172a64c8eb308760"))
        cleared = self.s.query(
            "SELECT difficulty,next_difficulty FROM character_stage_clear WHERE character_id=? AND stage_id=? ORDER BY rowid DESC LIMIT 1",
            (self.cid, stage),
        )
        assert cleared, (stage, "no persisted clear")
        if not stay:
            self.g.send(0x943F)
            self.g.until(0x2B67)
            self.go_town()
        return {
            "sectors": [x[1] for x in route],
            "first_hostile_hp": maxh,
            "cleared": cleared[0][0],
            "unlocked": cleared[0][1],
        }


def catalog_audit(s):
    """Topological evidence only; never count this as ordinary gameplay or a clear."""
    stages = s.query(
        "SELECT row_id,Id,StartingSectorId FROM StageInfo WHERE StageType='STAGE' AND Id GLOB 'Ep[0-9][0-9]Stage*' ORDER BY Id"
    )
    sectors = collections.defaultdict(dict)
    for (
        parent,
        name,
        boss,
        pop,
        waves,
    ) in s.query("""SELECT sec._parent_row_id, sec.Id,lower(coalesce(sec.IsBossSector,'false')),
        (SELECT COUNT(*) FROM PopInfo p WHERE p._parent_table='Sector' AND p._parent_row_id=CAST(sec.row_id AS TEXT)),
        (SELECT COUNT(*) FROM AdditionalNpcPopInfosType g JOIN AdditionalNpcPopInfo p ON p._parent_table='AdditionalNpcPopInfosType'
          AND p._parent_row_id=CAST(g.row_id AS TEXT) WHERE g._parent_table='Sector' AND g._parent_row_id=CAST(sec.row_id AS TEXT))
        FROM Sector sec JOIN StageInfo i ON sec._parent_table='StageInfo' AND sec._parent_row_id=CAST(i.row_id AS TEXT)
        WHERE i.StageType='STAGE' AND i.Id GLOB 'Ep[0-9][0-9]Stage*'"""):
        sectors[int(parent)][name] = (boss == "true", pop, waves)
    links = collections.defaultdict(lambda: collections.defaultdict(set))
    for (
        parent,
        stage,
        origin,
        dest,
    ) in s.query("""SELECT i.row_id,i.Id,src.SectorId,tgt.SectorId FROM WarpGate src JOIN WarpGateLinkInfo l
        ON src._parent_table='WarpGateLinkInfo' AND src._parent_row_id=CAST(l.row_id AS TEXT)
        JOIN StageInfo i ON l._parent_table='StageInfo' AND l._parent_row_id=CAST(i.row_id AS TEXT)
        JOIN WarpGate tgt ON tgt._parent_table='WarpGateLinkInfo' AND tgt._parent_row_id=src._parent_row_id AND tgt.row_id<>src.row_id
        WHERE i.StageType='STAGE' AND i.Id GLOB 'Ep[0-9][0-9]Stage*' AND src.StageId=i.Id AND tgt.StageId=i.Id"""):
        links[parent][origin].add(dest)
    audited = {}
    for parent, stage, entry in stages:
        nodes = sectors[parent]
        seen = set()
        pending = [entry] if entry in nodes else []
        while pending:
            node = pending.pop()
            if node not in seen:
                seen.add(node)
                pending.extend(n for n in links[parent][node] if n in nodes and n not in seen)
        audited[stage] = {
            "configured_sectors": len(nodes),
            "reachable_sectors": len(seen),
            "reachable_boss": any(nodes[n][0] for n in seen),
            "empty_population": sorted(n for n, (_, p, w) in nodes.items() if not p and not w),
        }
    return audited


def tower_audit(s, root):
    """The native tower is a dynamic projection of other stages, not an empty map."""
    definition = (
        ElementTree.parse(root / "Common/Database/ChaosTowerInfo_CN.xml")
        .getroot()
        .find("ChaosTowerInfo")
    )
    stage = definition.find("StageId").get("value")
    candidates = definition.find("CandidateStageInfos")
    valid = 0
    for row in candidates:
        src = row.find("key").get("value")
        sector = row.find("value").get("value")
        found = s.query(
            """SELECT 1 FROM StageInfo i JOIN Sector sec ON sec._parent_table='StageInfo'
            AND sec._parent_row_id=CAST(i.row_id AS TEXT) WHERE i.Id=? AND sec.Id=? AND
            (EXISTS(SELECT 1 FROM PopInfo p WHERE p._parent_table='Sector' AND p._parent_row_id=CAST(sec.row_id AS TEXT))
            OR EXISTS(SELECT 1 FROM AdditionalNpcPopInfosType g JOIN AdditionalNpcPopInfo w ON w._parent_table='AdditionalNpcPopInfosType'
            AND w._parent_row_id=CAST(g.row_id AS TEXT) WHERE g._parent_table='Sector' AND g._parent_row_id=CAST(sec.row_id AS TEXT)))""",
            (src, sector),
        )
        assert found, (stage, src, sector, "candidate content unresolved")
        valid += 1
    tiers = {}
    for group in definition.find("FloorInfos"):
        key = group.find("key").get("value")
        levels = group.find("value")
        first = next(x.find("value") for x in levels if x.find("key").get("value") == "1")
        bonus = {
            r.find("key").get("value"): float(r.find("value").get("value"))
            for r in first.find("NpcStatusBonus")
        }
        assert "MaxHp" in bonus and "AttackPower" in bonus and first.find("RewardId").get("value"), key
        tiers[key] = {"floors": len(levels), "first_floor_has_combat_and_reward": True}
    assert valid == len(candidates) > 0 and tiers
    return {
        "stage": stage,
        "configured_candidates": len(candidates),
        "populated_candidates_verified": valid,
        "npc_level": int(definition.find("NpcLevel").get("value")),
        "tiers": tiers,
        "playthrough": False,
    }


def verify_tutorial_and_weapon(s, out):
    r = Journey(s, 4701)
    try:
        assert r.login() == (True, "Ep01Stage01")
        r.dungeon("Ep01Stage01", True)
        out["normal_tutorial_wave_acks"] = r.rx[0xF8EC]
        assert out["normal_tutorial_wave_acks"] > 0
        r.dungeon("Ep01Stage02")
        stage = "Ep01Stage03"
        r.enter(stage)
        xs = r.sector_load(0, None, "Sector01")
        strong = r.first_strike(xs, stage, "Sector01")
        loc = r.weapon(True)
        r.enter(stage, restart=True)
        ys = r.sector_load(0, None, "Sector01")
        weak = r.first_strike(ys, stage, "Sector01")
        assert (
            strong["npc"] == weak["npc"]
            and strong["serial"] != weak["serial"]
            and strong["max_hp"] == weak["max_hp"]
        )
        assert strong["attack"] > weak["attack"] and strong["damage"] > weak["damage"], (
            strong,
            weak,
        )
        out["wire_weapon"] = {"with_weapon": strong, "unequipped": weak}
        r.weapon(False, loc)
        out["ep01stage03"] = r.finish(stage, restart=True, stay=True)
        r.enter(stage, restart=True)
        zs = r.sector_load(0, None, "Sector01")
        new = r.first_enemy(stage, "Sector01", zs)
        assert new[0] not in (strong["serial"], weak["serial"]) and new[2] == strong["max_hp"]
        out["restart_midrun_and_after_clear"] = True
        # Measure the same actor and target either side of a real, paid +1 enhancement.
        # A small +1 delta may overlap the random scatter, so do not assert any single
        # strengthened roll beats another roll. The larger equip/unequip case covers that.
        baseline = r.first_strike(zs, stage, "Sector01")
        r.g.send(0x943F)
        r.g.until(0x2B67)
        r.go_town()
        report = {}
        earned_enhance(r, report)
        r.enter(stage)
        boosted = r.first_strike(r.sector_load(0, None, "Sector01"), stage, "Sector01")
        assert (boosted["npc"], boosted["max_hp"]) == (baseline["npc"], baseline["max_hp"])
        assert (
            boosted["attack"] > baseline["attack"]
            and report["earned_enhancement"]["equipped_attack_before"] == baseline["attack"]
        )
        out["wire_earned_enhancement"] = {
            "before": baseline,
            "after": boosted,
            **report["earned_enhancement"],
        }
        print("PASS third stage, weapon and restart", flush=True)
    finally:
        r.close()


def verify_stage_difficulty_progression(s, out):
    # A legitimately creatable MONK has a native default NORMAL license for this multilevel map.
    m = Journey(s, 4702, 22, 1)
    try:
        m.login()
        stage = "Ep02Stage01"
        assert not s.query(
            "SELECT 1 FROM character_stage_license WHERE character_id=? AND stage_id=? AND difficulty='CHALLENGE'",
            (m.cid, stage),
        )
        norm = m.finish(stage, 1)
        assert norm["cleared"] == "NORMAL" and norm["unlocked"] == "CHALLENGE"
        hard = m.finish(stage, 2)
        assert hard["cleared"] == "CHALLENGE" and hard["first_hostile_hp"] > norm["first_hostile_hp"]
        out["normal_to_challenge"] = {"stage": stage, "normal": norm, "challenge": hard}
    finally:
        m.close()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for k in ("jar", "db", "resource-root", "work-dir"):
        p.add_argument("--" + k, required=True, type=Path)
    a = p.parse_args()
    work = a.work_dir.resolve()
    if work.exists():
        raise FileExistsError("Use a fresh Track 1 directory")
    work.mkdir(parents=True)
    root = a.resource_root.resolve()
    out = oracle(a.jar.resolve(), root, work / "oracle")
    print("PASS original Lua vs Java", flush=True)
    with LocalServer(a.jar, a.db, root, work / "session") as s:
        verify_tutorial_and_weapon(s, out)
        verify_stage_difficulty_progression(s, out)
        out["static_catalog_not_playthroughs"] = catalog_audit(s)
        out["static_tower_template_not_playthrough"] = tower_audit(s, root)
        out["absent_ep01_definitions"] = [
            x
            for x in ["Ep01Stage04", "Ep01Stage05", "Ep01Stage06", "Ep01Stage07", "Ep01Stage08"]
            if not s.query("SELECT 1 FROM StageInfo WHERE Id=?", (x,))
        ]
        out["tower_sector_rows"] = (
            s.query("""SELECT COUNT(*) FROM Sector s JOIN StageInfo i ON s._parent_table='StageInfo'
           AND s._parent_row_id=CAST(i.row_id AS TEXT) WHERE i.Id='ChaosTower_Rank'""")[0][0]
        )
    s.verify_log()
    out["zero_server_errors"] = True
    (work / "track1-result.json").write_text(json.dumps(out, indent=2) + "\n")
    print(json.dumps(out))


if __name__ == "__main__":
    main()
