"""Offline Track 2 acceptance. Starts a fresh loopback server; never opens an existing save for writing."""

import argparse
import ctypes as C
import ctypes.util
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import xml.etree.ElementTree as ET
from concurrency_e2e import Runner
from gameplay_e2e import SER, find_java, item_hash, op_hash16, wstr
from local_qa import LocalServer
from track2_economy_e2e import list_headers, read_local_mail

JAVA = r"""
package org.jfzr.economy;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;

public class Phase3Fixture {
  static void ok(boolean b){if(!b)throw new AssertionError("fixture invariant failed");}
  static long first(Connection c,String sql,Object...args)throws Exception{
    try(var q=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);try(var r=q.executeQuery()){ok(r.next());return r.getLong(1);}}
  }
  interface Job {boolean run()throws Exception;}
  static int race(Job job)throws Exception{
    var gate=new CyclicBarrier(4);var executor=Executors.newFixedThreadPool(4);List<Future<Boolean>> fs=new ArrayList<>();
    try{for(int i=0;i<4;i++)fs.add(executor.submit(()->{gate.await(10,TimeUnit.SECONDS);try{return job.run();}catch(IllegalArgumentException rejected){return false;}}));
      int n=0;for(var f:fs)if(f.get(25,TimeUnit.SECONDS))n++;return n;}finally{executor.shutdownNow();}
  }
  public static void main(String[] args)throws Exception{
    Path file=Path.of(args[0]).toRealPath(),root=Path.of(args[1]).toRealPath();
    if(!file.getFileName().toString().equals("test-only.db")||Files.isSymbolicLink(Path.of(args[0])))throw new IllegalArgumentException("private QA copy required");
    long owner=Long.parseLong(args[2]);var d=new Database(file.toString(),SoloBalance.from(new Properties()));String mode=args[3];
    try(var c=d.open()){ok(first(c,"SELECT count(*) FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.id=? AND a.login='qa_session_8802'",owner)==1);}
    switch(mode){
      case "seed"->EconomyTransaction.write(d,c->{
        // Top up only the difference AFTER salvage; the starting materials from the actual drop remain part of the recipe.
        for(int j=4;j<args.length;j+=2){String id=args[j];int total=Integer.parseInt(args[j+1]);long have=RewardInventory.count(c,owner,id);if(have<total)RewardInventory.give(c,owner,id,(int)(total-have));}
        EconomyTransaction.change(c,"UPDATE game_character SET gold=max(gold,1200000) WHERE id=?",owner);return null;});
      case "level"->EconomyTransaction.write(d,c->{EconomyTransaction.change(c,"UPDATE game_character SET level=45 WHERE id=?",owner);return null;});
      case "salvage"->{var s=new DisassembleService(d,new SalvageFormulas(root),new Random(417));
        int tab=Integer.parseInt(args[4]),slot=Integer.parseInt(args[5]);var r=s.execute(owner,List.of(new DisassembleService.Slot(tab,slot)));
        ok(r.removed().size()==1&&!r.grants().isEmpty());for(var g:r.grants())System.out.println("grant="+g.item().itemId()+":"+g.added());}
      case "identify","reforge"->{var svc=new RepairAndOptionService(d,root);long id=Long.parseLong(args[4]);Long catalyst=mode.equals("reforge")?Long.valueOf(args[5]):null;
        var r=svc.identify(owner,id,catalyst,4447L);ok(!r.rolls().isEmpty());System.out.println("slots="+r.rolls().size());}
      case "panel"->{long target=Long.parseLong(args[4]);String cls;int level;
        try(var c=d.open();var q=c.prepareStatement("SELECT ci.Id,ch.level FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1")){
            q.setLong(1,owner);try(var r=q.executeQuery()){ok(r.next());cls=r.getString(1);level=r.getInt(2);}}
        var eq=new org.jfzr.data.dao.EquipmentDao(d,root.toString()).snapshot(owner);
        var head=eq.items().stream().filter(x->x.inventoryId()==target).findFirst().orElseThrow();
        var without=new org.jfzr.data.dao.EquipmentSnapshot(owner,eq.items().stream().filter(x->x.inventoryId()!=target).toList(),"qa-without-target",eq.slotIndices());
        var calc=new org.jfzr.game.PlayerStatusCalculator(d,root.toString());var live=calc.calculate(cls,level,eq).values();var bare=calc.calculate(cls,level,without).values();
        int changed=0;
        try(var c=d.open();var q=c.prepareStatement("SELECT status_key,value FROM equipment_instance_status WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify'")){
            q.setLong(1,target);try(var r=q.executeQuery()){while(r.next()){
                String key=r.getString(1);double value=r.getDouble(2);ok(head.status().containsKey(key)&&head.status().get(key)==(float)value);
                ok(live.containsKey(key));if(!Objects.equals(live.get(key),bare.get(key)))changed++;
                System.out.println("panel="+key+":"+live.get(key));
            }}}
        ok(changed>0);}
      case "wear"->{var svc=new RepairAndOptionService(d,root);svc.wear(owner,Long.parseLong(args[4]),RepairAndOptionService.Wear.ARMOR_HIT);}
      case "repairRace"->{var svc=new RepairAndOptionService(d,root);long id=Long.parseLong(args[4]);ok(race(()->!svc.repair(owner,id).repaired().isEmpty())==1);}
      case "mailRace"->{var s=new MailService(d);long id=Long.parseLong(args[4]);ok(race(()->{s.claim(owner,id);return true;})==1);}
      case "negative"->{
        var book=new CraftingService(d,root);String npc="Ep01VillageCraft_Tony";int recipe=3150;
        long wallet=EconomyTransaction.write(d,c->{long saved=EconomyTransaction.wallet(c,owner);EconomyTransaction.gold(c,owner,-saved);return saved;});
        try{try{book.craft(owner,npc,recipe,1,0);throw new AssertionError("Craft spent absent gold");}catch(IllegalArgumentException denied){}
          try(var c=d.open()){ok(EconomyTransaction.wallet(c,owner)==0);}
        }finally{EconomyTransaction.write(d,c->{EconomyTransaction.gold(c,owner,wallet);return null;});}
        var minted=EconomyTransaction.write(d,c->{int tab=Math.toIntExact(first(c,"SELECT tab_value FROM inventory_tab_map WHERE code='EQUIPMENT_TAB'"));
          int free=org.jfzr.data.dao.InventoryCapacityDao.capacity(c,owner,tab)-Math.toIntExact(first(c,"SELECT COUNT(*) FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0 AND slot_index>=0",owner,tab));
          ok(free>=0);var ids=new ArrayList<Long>();if(free>0)for(var change:RewardInventory.give(c,owner,"Eq_KS_001",free))ids.add(change.item().id());return ids;});
        try{try{book.craft(owner,npc,recipe,1,0);throw new AssertionError("Craft ignored full equipment bag");}catch(RewardInventory.Full denied){}
          try(var c=d.open()){ok(EconomyTransaction.wallet(c,owner)==wallet);}
        }finally{EconomyTransaction.write(d,c->{for(long id:minted)ok(EconomyTransaction.change(c,"DELETE FROM character_inventory WHERE id=? AND character_id=? AND item_id='Eq_KS_001' AND equipped=0",id,owner)==1);return null;});}}
      case "sellRace"->{int tab=Integer.parseInt(args[4]),slot=Integer.parseInt(args[5]),all=Integer.parseInt(args[6]);
        var gear=new org.jfzr.data.dao.EquipmentDao(d,root.toString());org.jfzr.protocol.InventoryItemBusiness.bind(d,gear);
        ok(race(()->{org.jfzr.game.TownShopSync.sell(d,owner,"Ep01VillageMerchant_Tanguri",tab,slot,all);return true;})==1);}
      case "buyRace"->{var s=new BuyBackService(d);long t=Long.parseLong(args[4]);ok(race(()->{s.restore(owner,"Ep01VillageMerchant_Tanguri",t);return true;})==1);}
      case "craftRace"->{var svc=new CraftingService(d,root);String input="material_Lapisium_Shard";
        EconomyTransaction.write(d,c->{long n=RewardInventory.count(c,owner,input);if(n>0)RewardInventory.remove(c,owner,input,Math.toIntExact(n));
          var row=RewardInventory.give(c,owner,input,100).get(0).item();
          // Force an input stack boundary in the disposable fixture and preserve total quantity.
          int slot=0;while(first(c,"SELECT count(*) FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0",owner,row.tab(),slot)!=0)slot++;
          ok(EconomyTransaction.change(c,"UPDATE character_inventory SET stack_count=43 WHERE id=?",row.id())==1);
          EconomyTransaction.change(c,"INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,grade,durability,stack_count,equipped,tab) SELECT character_id,?,?,(SELECT MAX(item_serial)+1 FROM character_inventory),item_id,item_row_id,grade,durability,57,0,tab FROM character_inventory WHERE id=?",org.jfzr.util.SlotKey.of(slot),slot,row.id());return null;});
        long before;try(var c=d.open()){before=RewardInventory.count(c,owner,"material_Lapisium");}
        ok(race(()->{svc.craft(owner,"Ep01VillageCraft_Tony",3100,1,0);return true;})==1);
        try(var c=d.open()){ok(RewardInventory.count(c,owner,input)==0&&RewardInventory.count(c,owner,"material_Lapisium")==before+1);}
        System.out.println("recipes="+svc.recipeCount());System.out.println("catalog_sha256="+svc.auditSha256());}
      case "quotes"->{var s=new RepairAndOptionService(d,root);try(var input=new Scanner(System.in)){
        while(input.hasNextLine()){String[] v=input.nextLine().split(" ");System.out.println("fee="+s.repairFee(new RepairAndOptionService.Gear(0,"","",v[1],Integer.parseInt(v[0]),Double.parseDouble(v[2]),Double.parseDouble(v[3]),null)));}}}
      default->throw new IllegalArgumentException("Unknown QA operation");
    }
  }
}
"""


def build_helper(work, jar):
    src = work / "Phase3Fixture.java"
    src.write_text(JAVA, encoding="utf-8")
    cp = os.pathsep.join([str(jar), *[str(p) for p in sorted((SER / "app/lib").glob("*.jar"))]])
    javac = shutil.which("javac")
    compiler = (
        [javac, "--release", "21"]
        if javac
        else [find_java(), "-jar", os.environ["ECJ_JAR"], "-21", "-nowarn"]
    )
    subprocess.run([*compiler, "-encoding", "UTF-8", "-cp", cp, "-d", str(work), str(src)], check=True)
    return [
        find_java(),
        "-Xmx512m",
        "-cp",
        os.pathsep.join((str(work), cp)),
        "org.jfzr.economy.Phase3Fixture",
    ]


def audit_catalog(root, query):
    dbroot = root / "Common/Database"
    records = []
    keys = set()
    referenced = set()
    shops = set()

    def val(e, k, default=None):
        node = e.find(k)
        if node is None and default is not None:
            return default
        return node.attrib["value"]

    def ints(value):
        return ":".join(str(int(p)) for p in value.strip("()").split(","))

    for include in ET.parse(dbroot / "ShopInfoList.xml").findall("./ShopInfoList/item"):
        rel = include.attrib["value"]
        assert rel.startswith("/Database/")
        for shop in ET.parse(dbroot / rel[len("/Database/") :]).findall("./ShopInfos/item"):
            for entry in shop.findall("CraftItems/item"):
                code = val(shop, "Id")
                rid = int(val(entry, "key"))
                assert (code, rid) not in keys
                keys.add((code, rid))
                shops.add(code)
                v = entry.find("value")
                out = val(v, "OutputItemId")
                mats = [(val(m, "key"), int(val(m, "value"))) for m in v.findall("RequiredItems/item")]
                assert mats and len(dict(mats)) == len(mats) and all(n > 0 for _, n in mats)
                linked = [out, *dict(mats)]
                assert all(linked)
                referenced.update(linked)
                records.append(
                    "\t".join(
                        [
                            code,
                            str(rid),
                            out,
                            str(int(val(v, "OutputItemStackCount"))),
                            str(int(val(v, "RequiredGold", "0"))),
                            ints(val(v, "RequiredLevelRange")),
                            ints(val(v, "RequiredTierAttackPowerRange")),
                            ",".join(f"{id}:{n}" for id, n in sorted(mats)),
                        ]
                    )
                )
    ids = {
        r[0]
        for r in query(
            "SELECT DISTINCT i.Id FROM ItemInfo i JOIN inventory_tab_map t ON t.code=i.InventoryTab WHERE t.code<>'PENDING'"
        )
    }
    assert referenced <= ids and len(shops) == 15 and len(records) == 1626
    h = hashlib.sha256("".join(x + "\n" for x in sorted(records)).encode()).hexdigest()
    return len(records), h


def reference_fees(root, vectors):
    # Independent Python interpretation of the installed GetSellPrice and PriceTable, checked by native Lua if available.
    fs = root / "Common/Script/Formula"
    table = (fs / "PriceTable.lua").read_text(encoding="latin1")
    eq = {int(k): float(v) for k, v in re.findall(r"EquipmentPrice\[(\d+)\]\s*=\s*([\d.]+)", table)}
    grade = dict(
        (k, float(v)) for k, v in re.findall(r'ItemPriceRateByGrade\["(\w+)"\]\s*=\s*([\d.]+)', table)
    )
    sale = (fs / "GetPrice.lua").read_text(encoding="latin1")
    assert re.search(r'price\s*=\s*price\s*\*\s*ItemPriceRateByGrade\["LEGENDARY"\]\s*\*\s*1\.2', sale)
    assert re.search(r'if itemLevel < 65 or itemGrade == "RARE"', sale)
    rate = float(
        ET.parse(root / "Common/Database/GeneralInfo_CN.xml")
        .find(".//RepairFeeRateOfEquipmentPrice")
        .get("value")
    )
    py = [
        math.ceil(
            (1 if lv < 65 or gr == "RARE" else math.floor(eq[lv] * grade["LEGENDARY"] * 1.2))
            * rate
            * ((maximum - cur) / maximum)
        )
        for lv, gr, maximum, cur in vectors
    ]
    lib = ctypes.util.find_library("lua5.4") or ctypes.util.find_library("lua5.3")
    if not lib:
        return py, False
    lua = C.CDLL(lib)
    ptr = C.c_void_p

    def sig(fn, restype, *args):
        f = getattr(lua, fn)
        f.restype = restype
        f.argtypes = args
        return f

    new = sig("luaL_newstate", ptr)
    openlibs = sig("luaL_openlibs", None, ptr)
    do = sig("luaL_loadstring", C.c_int, ptr, C.c_char_p)
    run = sig("lua_pcallk", C.c_int, ptr, C.c_int, C.c_int, C.c_int, C.c_ssize_t, ptr)
    integer = sig("lua_tointegerx", C.c_longlong, ptr, C.c_int, ptr)
    pop = sig("lua_settop", None, ptr, C.c_int)
    close = sig("lua_close", None, ptr)
    state = new()
    openlibs(state)
    try:
        for name in ("PriceTable.lua", "GetPrice.lua"):
            assert do(state, (fs / name).read_bytes()) == 0 and run(state, 0, 0, 0, 0, None) == 0
        for i, (lv, gr, maximum, cur) in enumerate(vectors):
            code = f'return math.ceil(GetSellPrice({lv},"{gr}","EQUIPMENT")*{rate}*(({maximum}-{cur})/{maximum}))'
            assert (
                do(state, code.encode()) == 0
                and run(state, 0, 1, 0, 0, None) == 0
                and integer(state, -1, None) == py[i]
            )
            pop(state, 0)
    finally:
        close(state)
    return py, True


def salvage_earned_equipment(r, q, run, by_id, user):
    r.visible_loot = set()

    def pickup(stage, sector):
        for serial in sorted(r.visible_loot):
            r.g.send(0x825B, struct.pack("<I", serial))
            b, _ = r.g.until(0xC8AD)
            assert struct.unpack_from("<II", b) == (serial, 0)

    r.after_sector = pickup
    old = {x[0] for x in q("SELECT id FROM character_inventory WHERE character_id=?", user)}
    r.dungeon("Ep01Stage01", True)

    def candidates():
        return [
            x
            for x in q(
                "SELECT v.id,v.tab,v.slot_index FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id WHERE v.character_id=? AND v.equipped=0 AND i.Disassemblable='true' AND i.InventoryTab='EQUIPMENT_TAB' ORDER BY v.id",
                user,
            )
            if x[0] not in old
        ]

    if not candidates():
        r.dungeon("Ep01Stage02")
    assert candidates(), "No actual earned salvageable equipment; not substituting a fixture"
    drop, tab, slot = candidates()[0]
    lines = run("salvage", tab, slot)
    assert not by_id(drop)
    grants = {x.split("=", 1)[1].rsplit(":", 1)[0] for x in lines if x.startswith("grant=")}
    return grants


def check_earned_recipe(root, r, q, run, qty, wallet, user, grants, report):
    # Read the actual recipe. Every minted shortfall is expressly a fixture, not a dungeon drop.
    val = lambda e, k: e.find(k).get("value")
    book = ET.parse(root / "Common/Database/NpcList/22_FixedNpc/ShopInfo_Cont_CN.xml")
    npc = "Ep01VillageCraft_Tony"
    shop = next(e for e in book.findall(".//ShopInfos/item") if val(e, "Id") == npc)
    craftid = 3150
    ac = next(e for e in shop.findall("CraftItems/item") if int(val(e, "key")) == craftid)
    mats = {val(e, "key"): int(val(e, "value")) for e in ac.findall("value/RequiredItems/item")}
    out = val(ac, "value/OutputItemId")
    fee = int(val(ac, "value/RequiredGold"))
    assert grants & mats.keys(), "Salvage did not contribute an ingredient in this recipe"
    run("seed", *(x for pair in mats.items() for x in pair))
    stock = {m: qty(m) for m in mats}
    gold0 = wallet()
    n0 = qty(out)

    # The source proves two native wide strings and one uint32, not a client-supplied output template.
    def craft(n):
        r.g.send(0xE4E4, wstr(npc) + wstr(str(craftid)) + struct.pack("<I", n))

    run("negative")
    assert wallet() == gold0 and stock == {m: qty(m) for m in mats} and qty(out) == n0
    craft(2)
    r.g.until(3695)
    assert wallet() == gold0 and stock == {m: qty(m) for m in mats} and qty(out) == n0
    craft(1)
    r.g.until(60812)
    r.g.drain()
    assert (
        wallet() == gold0 - fee
        and all(stock[m] - qty(m) == v for m, v in mats.items())
        and qty(out) == n0 + 1
    )
    target = q(
        "SELECT v.id,v.durability,CAST(i.EquipInfo_MaxDurability AS REAL),v.grade,i.Grade FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id WHERE v.character_id=? AND v.item_id=? ORDER BY v.id DESC",
        user,
        out,
    )[0]
    iid = target[0]
    assert target[1] == target[2] > 0 and target[3] == target[4]
    report["earned_salvage_to_tcp_craft"] = {
        "recipe": craftid,
        "shared_ingredients": sorted(grants & mats.keys()),
        "fee": fee,
        "shortfalls": "explicit synthetic top-up",
    }
    return target, iid, val


def check_milestone_letter(r, wallet, qty):
    # First letter is earned at level 3 before the high-level equipment fixture.
    letter = list_headers(r.g)[0]
    mid = letter[0]
    read_local_mail(r.g, mid)
    w = wallet()
    n = qty(letter[4])
    r.g.send(0x3096, struct.pack("<QB", mid, 1))

    def receipt(op, id):
        payload, _ = r.g.until(op)
        assert struct.unpack("<IQHHQ", payload) == (
            0,
            id,
            op_hash16("BlockExpiration"),
            30425,
            0,
        )

    receipt(0x074C, mid)
    assert wallet() == w + letter[3] and qty(letter[4]) == n + 1
    r.g.send(0x3096, struct.pack("<QB", mid, 1))
    r.g.until(3695)
    assert wallet() == w + letter[3] and qty(letter[4]) == n + 1
    r.g.send(0x28F6, struct.pack("<QB", mid, 1))
    receipt(0xE0D1, mid)
    assert not list_headers(r.g)


def check_identification(root, r, run, wallet, qty, by_id, q, user, target, report, iid, val):
    # Identify costs and native restrictions come from the resource file.
    costs = ET.parse(root / "Common/Database/Item/IdentifyUnsealCostInfo.xml")
    cost = next(
        e
        for e in costs.findall(".//IdentifyCost/item")
        if val(e, "Grade") == target[3]
        and (lambda ab: ab[0] <= 45 <= ab[1])(
            [int(v) for v in val(e, "LevelRange").strip("()").split(",")]
        )
    )
    im = {val(x, "key"): int(val(x, "value")) for x in cost.findall("Materials/item")}
    run("seed", *(x for pair in dict(im, Cash_Reidentify_A=2).items() for x in pair))
    w = wallet()
    ip = {m: qty(m) for m in im}
    itab, ipos = by_id(iid)[0][:2]
    r.g.send(0x2845, struct.pack("<IHB", itab, ipos, 1))
    r.g.until(3695)
    assert wallet() == w
    ident = struct.pack("<IHB", itab, ipos, 0)
    r.g.send(0x2845, ident)
    body, _ = r.g.until(0x9B5E)
    assert struct.unpack("<IHHQ", body) == (0, op_hash16("BlockExpiration"), 30425, 0)
    assert w - wallet() == int(val(cost, "Gold")) and all(
        ip[m] - qty(m) == v for m, v in im.items()
    )

    def opts():
        return q(
            "SELECT status_key,value FROM equipment_instance_status WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' ORDER BY status_key",
            iid,
        )

    first = opts()
    assert first
    gold = wallet()
    mcheck = {m: qty(m) for m in im}
    r.g.send(0x2845, ident)
    r.g.until(3695)
    assert wallet() == gold and mcheck == {m: qty(m) for m in im} and opts() == first
    catalyst = q(
        "SELECT id FROM character_inventory WHERE character_id=? AND item_id='Cash_Reidentify_A' AND equipped=0 ORDER BY id",
        user,
    )[0][0]
    cn = qty("Cash_Reidentify_A")
    run("reforge", iid, catalyst)
    assert opts() and qty("Cash_Reidentify_A") == cn - 1
    second_roll = opts()
    cat2 = q(
        "SELECT id FROM character_inventory WHERE character_id=? AND item_id='Cash_Reidentify_A' AND equipped=0 ORDER BY id",
        user,
    )[0][0]
    run("reforge", iid, cat2)
    assert opts() == second_roll and qty("Cash_Reidentify_A") == cn - 2
    report["identical_reforge_seed_reproduced"] = True


def check_rolled_panel_and_repair(r, run, q, by_id, iid, root, wallet, target, report):
    run("level")
    assert r.login() == (False, "Ep01Village01")
    r.go_town()
    eqtab, es, it = q(
        "SELECT equip_tab,slot_index,inventory_tab FROM equipment_slot_map WHERE slot='HEAD' AND tab_index=0 AND enabled=1"
    )[0]
    itab, slot, *_ = by_id(iid)[0]
    loc = wstr(eqtab) + struct.pack("<H", es) + wstr(it) + struct.pack("<H", slot)
    r.g.send(50234, loc)
    body, frames = r.g.until(52575)
    assert struct.unpack_from("<I", body)[0] == 0 and by_id(iid)[0][4] == 1
    packet = next(payload for op, payload in reversed(frames) if op == 8730)
    serial, field, kind, num = struct.unpack_from("<IHHI", packet)
    assert serial and field == 18230 and kind == 52878 and len(packet) == 12 + 12 * num
    decoded = dict(struct.iter_unpack("<Id", packet[12:]))
    expected = {}
    for line in run("panel", iid):
        if line.startswith("panel="):
            key, val = line[6:].rsplit(":", 1)
            expected[key] = float(val)
    assert expected and all(decoded[item_hash(key.lower())] == v for key, v in expected.items())
    report["rolled_panel_fields_verified"] = len(expected)
    run("wear", iid)
    damaged = by_id(iid)[0][2]
    assert 0 <= damaged < target[2]
    reference, native = reference_fees(root, [(45, target[3], target[2], damaged)])
    w = wallet()
    r.g.send(0xD1E1, b"\x01")
    body, _ = r.g.until(0x176E)
    assert body == bytes(4) and by_id(iid)[0][2] == target[2] and w - wallet() == reference[0]
    run("wear", iid)
    w = wallet()
    run("repairRace", iid)
    assert w - wallet() == reference[0] and by_id(iid)[0][2] == target[2]


def check_redemption_and_buyback(r, run, wallet, qty, q, user):
    # Mail and buyback contention: four workers, one redemption. The sale itself is real TCP.
    second = list_headers(r.g)[0]
    w = wallet()
    n = qty(second[4])
    run("mailRace", second[0])
    assert wallet() == w + second[3] and qty(second[4]) > n
    run("seed", "ep_1_manapotion_1", 2)
    potion = "ep_1_manapotion_1"
    n = qty(potion)
    w = wallet()
    tab, slot = q(
        "SELECT tab,slot_index FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0 ORDER BY id LIMIT 1",
        user,
        potion,
    )[0]

    def sell():
        r.g.send(
            0xBE87, struct.pack("<IIII", item_hash("Ep01VillageMerchant_Tanguri"), tab, slot, 1)
        )
        snap, _ = r.g.until(0x1561)
        r.g.until(0x8A17)
        return snap

    snap = sell()
    from gameplay_e2e import read_wstr

    acct, pos = read_wstr(snap)
    role, pos = read_wstr(snap, pos)
    assert acct == r.acct and role == r.name
    assert struct.unpack_from("<HHI", snap, pos) == (op_hash16("RebuyItems"), 14652, 1)
    pos += 8
    assert struct.unpack_from("<HHHHHI", snap, pos) == (
        op_hash16("item_0"),
        op_hash16("Apple::PlayerInfo::RebuyInfo"),
        op_hash16("Item"),
        op_hash16("Apple::Item"),
        0,
        item_hash(potion),
    )
    nativeprice = struct.unpack_from("<I", snap, len(snap) - 4)[0]
    assert nativeprice == wallet() - w
    r.g.send(0xBF00, struct.pack("<II", 0, 0))
    ack, _ = r.g.until(0xBF00)
    assert ack == bytes(8)
    assert qty(potion) == n and wallet() == w
    r.g.send(0xBF00, bytes(8))
    r.g.until(3695)
    assert qty(potion) == n and wallet() == w
    tab, slot = q(
        "SELECT tab,slot_index FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0 ORDER BY id LIMIT 1",
        user,
        potion,
    )[0]
    sell()
    sale = q(
        "SELECT id,sold_for FROM track2_merchant_sale WHERE owner=? AND item_id=? ORDER BY id DESC LIMIT 1",
        user,
        potion,
    )[0]
    assert qty(potion) == n - 1 and wallet() == w + sale[1]
    run("buyRace", sale[0])
    assert qty(potion) == n and wallet() == w
    return potion, n, w


def check_stack_sale_and_restore(q, user, potion, run, qty, n, wallet, w):
    owned = q(
        "SELECT tab,slot_index,stack_count FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0 ORDER BY id LIMIT 1",
        user,
        potion,
    )[0]
    run("sellRace", *owned)
    t, paid = q(
        "SELECT id,sold_for FROM track2_merchant_sale WHERE owner=? AND item_id=? ORDER BY id DESC LIMIT 1",
        user,
        potion,
    )[0]
    assert qty(potion) == n - owned[2] and wallet() == w + paid
    run("buyRace", t)
    assert qty(potion) == n and wallet() == w


def audit_economy_and_summarize(root, q, run, user, report):
    number, fingerprint = audit_catalog(root, q)
    catalog = run("craftRace")
    assert "recipes=" + str(number) in catalog and "catalog_sha256=" + fingerprint in catalog
    report["recipe_audit_sha256"] = fingerprint
    assert not q(
        "SELECT id FROM character_inventory WHERE character_id=? AND stack_count<=0", user
    )
    assert not q(
        "SELECT item_serial,item_serial_hi FROM character_inventory WHERE character_id=? AND item_serial<>0 GROUP BY item_serial,item_serial_hi HAVING count(*)>1",
        user,
    )

    def wear_vectors():
        result = []
        for lvl in [1, 10, 45, 64, 65, 70, 75]:
            for grade in ["LOW", "HIGH", "RARE", "LEGENDARY", "MYTH"]:
                for cur in [0, 11.25, 25, 49.8, 50]:
                    result.append((lvl, grade, 50, cur))
        return result

    vectors = wear_vectors()
    ref, native = reference_fees(root, vectors)
    lines = run("quotes", stdin="".join("%s %s %s %s\n" % v for v in vectors))
    assert [int(x[4:]) for x in lines if x.startswith("fee=")] == ref
    report.update(
        tcp=[
            "dungeon, pickup",
            "craft",
            "claim, delete",
            "identify",
            "equip rolled item",
            "repair worn",
            "sell",
            "rebuy",
        ],
        service=[
            "salvage",
            "standard reidentify",
            "concurrent craft, sell, restore, claim, repair",
        ],
        recipe_audit=1626,
        repair_vectors=len(ref),
        native_price_lua=native,
        level_fixture=45,
        zero_server_errors=True,
    )


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ("jar", "db", "resource-root", "work-dir"):
        p.add_argument("--" + name, type=Path, required=True)
    a = p.parse_args()
    work = a.work_dir.resolve()
    work.mkdir(parents=True, exist_ok=True)
    root = a.resource_root.resolve()
    jar = a.jar.resolve()
    helper = build_helper(work, jar)
    report = {}
    with LocalServer(jar, a.db, root, work) as s:
        r = Runner(s, 8802)
        try:
            assert r.login() == (True, "Ep01Stage01")
            q = lambda sql, *args: s.query(sql, args)
            user = r.cid

            def run(mode, *args, stdin=None):
                return subprocess.check_output(
                    [*helper, str(s.db), str(root), str(user), mode, *map(str, args)],
                    input=stdin,
                    text=True,
                    encoding="utf-8",
                    cwd=work,
                ).splitlines()

            def qty(item):
                return q(
                    "SELECT COALESCE(sum(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0",
                    user,
                    item,
                )[0][0]

            def wallet():
                return q("SELECT gold FROM game_character WHERE id=?", user)[0][0]

            def by_id(instance):
                return q(
                    "SELECT tab,slot_index,durability,stack_count,equipped,item_serial FROM character_inventory WHERE character_id=? AND id=?",
                    user,
                    instance,
                )

            grants = salvage_earned_equipment(r, q, run, by_id, user)
            target, iid, val = check_earned_recipe(root, r, q, run, qty, wallet, user, grants, report)
            check_milestone_letter(r, wallet, qty)
            check_identification(root, r, run, wallet, qty, by_id, q, user, target, report, iid, val)
            check_rolled_panel_and_repair(r, run, q, by_id, iid, root, wallet, target, report)
            potion, n, w = check_redemption_and_buyback(r, run, wallet, qty, q, user)
            check_stack_sale_and_restore(q, user, potion, run, qty, n, wallet, w)
            audit_economy_and_summarize(root, q, run, user, report)
        finally:
            r.close()
    s.verify_log()
    print(json.dumps(report, ensure_ascii=False))


if __name__ == "__main__":
    main()
