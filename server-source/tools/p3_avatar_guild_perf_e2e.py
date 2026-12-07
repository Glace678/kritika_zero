"""Phase 3, Track 4: read-only seed, unique loopback ports, fresh test-only WAL per run."""
import argparse
import json
import sqlite3
import struct
import time
from pathlib import Path
from benchmark_server import summary
from concurrency_e2e import Runner
from gameplay_e2e import build_hit, parse_spawn_npcs, item_hash
from local_qa import LocalServer, fixture_name, new_role, rss_kib, select_role, village
from track4_promotion_and_perf_e2e import first_sector


def benchmark(s, rounds=40, hits=5):
    """First-sector handshake ends at the matching 0x15F7: no quiet/drain time included."""
    assert rounds >= 30 and rounds * hits >= 200
    catalog=type("Catalog",(),{"s":s})()
    permitted={idx for idx,npc in Runner.popids(catalog,"Ep01Stage01","Sector01").items()
               if Runner.hostile(catalog,npc)}
    timing,loading,rss=[],[],[]
    for n in range(rounds):
        account,name="qa_p3_t4_benchmark_"+str(n),fixture_name(4011+n)
        new_role(s,account,name)
        g,_=s.login(account)
        try:
            burst=select_role(g,name); first,stage=village(g)
            assert first and stage=="Ep01Stage01",(first,stage)
            frames,ms=first_sector(g,stage,True); loading.append(ms)
            owner=next(struct.unpack_from("<I",body,4)[0] for op,body in reversed(burst+frames) if op==0x1dd9)
            live=[x for x in parse_spawn_npcs(frames) if x[0]=="pop" and x[2] in permitted and x[3]>hits and x[1]>0]
            assert len(live)>=hits,("Not enough distinct live hostiles",len(live))
            for i in range(hits):
                victim=live[i][1]
                start=time.perf_counter_ns()
                g.send(0xA6B8,build_hit(victim,owner,1)); b,_=g.until(0xE776,timeout=10)
                elapsed=(time.perf_counter_ns()-start)/1e6
                assert struct.unpack_from("<I",b)[0]==victim
                timing.append(elapsed)
            rss.append(rss_kib(s.proc.pid))
        finally: g.close()
    return {"handshake":summary(loading),"hit":summary(timing),"jvm_rss_kib_last":rss[-1],
            "jvm_rss_kib_peak_sample":max(rss),"clients":1,"rounds":rounds}


def features(s):
    from gameplay_e2e import wstr,op_hash16
    r=Runner(s,4220);cid=r.cid
    assert s.seed!=s.db and s.db.name=="test-only.db"
    def setup(sql,args=()):
        # Test fixture only. Real network operations below never write via a test backdoor.
        with sqlite3.connect(s.db,timeout=20) as c:
            c.execute("BEGIN IMMEDIATE");c.execute(sql,args)
    def scalar(sql,args=()):return s.query(sql,args)[0][0]
    def answer(op,body,reply):
        r.g.send(op,body);b,frames=r.g.until(reply,timeout=45)
        assert struct.unpack_from("<I",b)[0]==0,(hex(op),b[:8].hex())
        return frames
    def wear(tab,slot,bag,bag_slot,equip=True):
        body=wstr(tab)+struct.pack("<H",slot)+wstr(bag)+struct.pack("<H",bag_slot)
        return answer(50234 if equip else 43566,body,52575 if equip else 17932)
    def listtag(key,tag,count):return struct.pack("<HHI",op_hash16(key),tag,count)
    def set_visible(tab,slot,value):
        body=listtag("VisibleInfos",52878,1)+struct.pack("<i",tab)+listtag("item_second_0",52878,1)+struct.pack("<iB",slot,value)
        r.g.send(0x3F91,body);r.g.until(16326)
    def tint(tab,slot,channel,color):
        body=listtag("DyeAvatarInfos",14652,1)+struct.pack("<HHIi",op_hash16("item_0"),op_hash16("Apple::Protocol::ToServer::ItemTransformSystem::DyeAvatar::DyeAvatarInfo"),tab,slot)+listtag("DyeChannelInfos",52878,1)+struct.pack("<ii",channel,color)
        return answer(0xB566,body,0xE237)
    try:
        assert r.login()==(True,"Ep01Stage01");r.dungeon("Ep01Stage01",True)
        earned=s.query("SELECT cash,bound,gold FROM solo_clear_income WHERE character_id=?",(cid,));assert len(earned)==1 and earned[0][0]>0
        r.login();acct=scalar("SELECT account_id FROM game_character WHERE id=?",(cid,))
        before=scalar("SELECT cash_point+bound_cash_point FROM account WHERE id=?",(acct,))
        rows=s.query("""SELECT c.oid_product,c.product_type,c.product_id,i.Id,c.price_point,i.EquipInfo_EquipPart,i.Grade,i.EquipInfo_MaxDurability
              FROM solo_track3_catalog_v1 c JOIN ItemInfo i ON i.row_id=c.item_row_id JOIN ClassInfo cl ON cl.ClassType='27'
              WHERE c.on_shelf=1 AND c.is_cash_usable=1 AND c.usable_class=0 AND c.product_type=1 AND c.item_count=1 AND i.Dyeable='true'
              AND i.Grade<>'RARE' AND i.EquipInfo_EquipPart IN ('UPPER','LOWER','HAND','FOOT','HEAD') AND i.EquipInfo_Status_key IS NOT NULL
              AND instr('|'||cl.EquipCategories||'|','|'||i.EquipInfo_EquipCategory||'|')>0 AND c.price_point>0 AND c.price_point<=?
              ORDER BY c.price_point,c.oid_product LIMIT 1""",(before,));assert rows,("No affordable class-compatible dyeable product",before)
        oid,ptype,product,item,price,part,grade,dur=rows[0];slot={"UPPER":4,"LOWER":7,"HAND":3,"FOOT":6,"HEAD":1}[part]
        answer(0xC30D,struct.pack("<I",oid)+wstr("")+struct.pack("<IQI",ptype,0,price),0x0591)
        assert scalar("SELECT cash_point+bound_cash_point FROM account WHERE id=?",(acct,))==before-price
        order=scalar("SELECT id FROM character_cash_storage WHERE character_id=? AND product_id=? AND status='STORED'",(cid,product))
        answer(0xB9DC,struct.pack("<QI",order,1),35415)
        inv,bs,actualgrade,actualdur=s.query("SELECT id,slot_index,grade,durability FROM character_inventory WHERE character_id=? AND item_id=? AND tab=4 AND equipped=0",(cid,item))[0]
        assert actualgrade==grade and float(actualdur)==float(dur)
        wear("AVATAR",slot,"AVATAR_TAB",bs)
        assert s.query("SELECT instance,visible FROM p3_worn WHERE character_id=? AND tab=1 AND slot=?",(cid,slot))==[(inv,1)]
        set_visible(1,slot,0);assert scalar("SELECT visible FROM p3_worn WHERE instance=?",(inv,))==0
        # Purchased dye points are covered by the existing service; isolate exactly one basic palette purchase here.
        price_d=int(scalar("SELECT RequiredDyePoint FROM AvatarDyePaletteInfo WHERE IsNormal='true' LIMIT 1"))
        setup("INSERT INTO account_dye_point VALUES(?,?) ON CONFLICT(account_id) DO UPDATE SET points=excluded.points",(acct,price_d))
        tint(1,slot,0,1);assert scalar("SELECT color FROM p3_dye WHERE instance=? AND channel=0",(inv,))==1
        tint(1,slot,0,1);assert scalar("SELECT points FROM account_dye_point WHERE account_id=?",(acct,))==0
        set_visible(1,slot,1)
        # A genuine catalog pet: fixture supplies one native pet-package output, never a live host or synthetic item ID.
        row,pid,pg,pd=s.query("""SELECT row_id,Id,Grade,EquipInfo_MaxDurability FROM ItemInfo WHERE InventoryTab='PET_TAB'
                  AND EquipInfo_EquipPart='PET' AND coalesce(EquipInfo_PetInfoId,'')<>'' AND EquipInfo_Status_key IS NOT NULL ORDER BY row_id LIMIT 1""")[0]
        setup("""INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)
                 VALUES(?,1,0,?,0,?,?,?,coalesce(?,100),1,0,6)""",(cid,scalar("select max(item_serial)+1 from character_inventory"),pid,row,pg,pd))
        wear("PET",0,"PET_TAB",0);assert scalar("SELECT count(*) FROM p3_worn WHERE character_id=? AND tab=3",(cid,))==1
        # Start at a real admissible guild level with the catalog creation fee. Do not simulate a guild packet.
        r.close();minlv=int(scalar("SELECT value FROM guild_rule WHERE key='GuildCreatableLevel'"));fee=int(scalar("SELECT value FROM guild_rule WHERE key='CostToCreateGuild'"))
        setup("UPDATE game_character SET level=max(level,?), gold=max(gold,?) WHERE id=?",(minlv,fee,cid));r.g=None;r.login()
        guild="本地单人公会";answer(4224,wstr(guild)+wstr(""),10184);answer(42501,b"",21060)
        gid=scalar("SELECT id FROM game_guild WHERE guild_id=? AND novice=0",(guild,))
        # Close to a real threshold, then earn the remainder through once-per-day login credit on a new connection.
        target=scalar("SELECT threshold FROM p3_guild_level WHERE level=2")
        setup("INSERT INTO p3_guild_xp(gid,xp) VALUES(?,?) ON CONFLICT(gid) DO UPDATE SET xp=excluded.xp",(gid,target-1))
        setup("DELETE FROM p3_guild_attendance WHERE cid=?",(cid,))
        r.login();assert scalar("SELECT level FROM game_guild WHERE id=?",(gid,))>=2
        xp=scalar("SELECT xp FROM p3_guild_xp WHERE gid=?",(gid,));r.login();assert scalar("SELECT xp FROM p3_guild_xp WHERE gid=?",(gid,))==xp
        assert scalar("SELECT COUNT(*) FROM guild_member WHERE guild_id=?",(gid,))==1
        # Login select-role sends actual equipment groups and scene rendering, not the old BASIC-only template.
        r.close();r.g,_=s.login(r.acct);selected=select_role(r.g,r.name);village(r.g);selected+=r.g.drain()
        assert any(op==48117 and wstr(item) not in b and struct.pack("<I",item_hash(item)) in b for op,b in selected)
        assert any(op==7641 and wstr(item) in b and wstr(pid) in b for op,b in selected)
        wear("PET",0,"PET_TAB",0,False);wear("AVATAR",slot,"AVATAR_TAB",bs,False)
        assert not s.query("SELECT instance FROM p3_worn WHERE character_id=?",(cid,))
        return {"earned_cash":earned[0][0],"checkout_cost":price,"avatar_instance_persisted":True,"visibility_dye_replay":True,
                "pet_equip_recall":True,"guild_members":1,"guild_level":2,"relogin_rendered_inventory_and_scene":True}
    finally:r.close()


def main():
    p=argparse.ArgumentParser(description=__doc__)
    for k in ("jar","db","resource-root","work-dir"):p.add_argument("--"+k,required=True)
    p.add_argument("--benchmark-only",action="store_true",help="Identical measurement path for baseline and candidate")
    p.add_argument("--features-only",action="store_true",help="Diagnostic functional mode, excluding timing")
    a=p.parse_args()
    with LocalServer(a.jar,a.db,a.resource_root,a.work_dir) as s:
        report={} if a.features_only else benchmark(s)
        if not a.benchmark_only:
            report["features"]=features(s)
        s.verify_log()
        print(json.dumps({**report,"zero_server_errors":True},indent=2),flush=True)


if __name__=="__main__":main()
