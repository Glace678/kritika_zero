"""Real local-wire systems smoke; all changes occur in a fresh clone. No direct DB mutation."""
import argparse,json,math,sqlite3,struct
from pathlib import Path
from concurrency_e2e import Runner
from gameplay_e2e import build_hit,item_hash,wstr,op_hash16
from local_qa import LocalServer
from p4_feature_completion_e2e import signed
from town_qa import normal_buy_sell,earned_enhance,upgrade_owned_skill
from check_client_formulas import verify
def assert_revived_bundle(body, owner, restored_hp):
    serial,field,container,count=struct.unpack_from('<IHHI',body)
    assert (serial,field,container)==(owner,18230,52878) and len(body)==12+12*count
    statuses=dict(struct.iter_unpack('<Id',body[12:]))
    assert len(statuses)==count
    hp,mp=statuses[item_hash('hp')],statuses[item_hash('mp')]
    assert math.isfinite(hp) and hp>0 and int(hp)==restored_hp
    assert math.isfinite(mp) and mp>=0
    return hp,mp

def main():
    a=argparse.ArgumentParser(description=__doc__)
    for k in ('jar','db','resource-root','work-dir','client-overlay'):a.add_argument('--'+k,required=True)
    z=a.parse_args(); report={'matching_actual_client_formulas':verify(Path(z.jar).resolve(),z.client_overlay)}
    with LocalServer(z.jar,z.db,z.resource_root,z.work_dir) as s:
        r=Runner(s,12)
        def wallet():
            return tuple(s.query('SELECT a.cash_point,a.bound_cash_point,ch.gold FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.id=?',(r.cid,))[0])
        try:
            assert r.login()==(True,'Ep01Stage01');before=wallet()
            def death_revive(i):
                if i!=0:return
                targets=[npc for npc in r.current_spawns if npc[1]>0 and r.hostile(npc[5] or r.popids('Ep01Stage01','Sector01').get(npc[2],''))]
                assert targets
                hostile=targets[0][1];death=False;prev=None
                # Normal, modest NPC hits. No direct assignment of HP or a forced death notification.
                for j in range(300):
                    r.g.send(0xA6B8,build_hit(r.serial,hostile,35));body,frames=r.g.until(0xE776)
                    serial,hp=struct.unpack_from('<IQ',body)
                    assert serial==r.serial and (prev is None or hp<prev)
                    prev=hp
                    if hp==0:
                        if not any(o==0xA00E for o,_ in frames):r.g.until(0xA00E)
                        death=True;break
                assert death
                b=wstr(r.name)+bytes([1,0,0]);r.g.send(0xBF61,b)
                reply,_=r.g.until(0x4B14);assert struct.unpack_from('<I',reply)[0]==0
                hpbody,_=r.g.until(0xE776);owner,restored_hp=struct.unpack_from('<IQ',hpbody)
                assert owner==r.serial and restored_hp>0
                bundle,_=r.g.until(8730)
                hp,mp=assert_revived_bundle(bundle,owner,restored_hp)
                report['published_revive_status']={'owner_matched':True,'hp':hp,'mp':mp}
                # An already living character's follow-up normal click must not consume an extra stone.
                r.g.send(0xBF61,b);r.g.drain()
                count=s.query("SELECT COUNT(*) FROM solo_revive_history WHERE character_id=? AND source='RUN_ALLOWANCE'",(r.cid,))[0][0]
                assert count==1;report['native_death_hp_mp_revive']=True
            def replay_reward():
                now=wallet()
                r.g.send(6941,struct.pack('<I',1));r.g.until(op_hash16('dfaaf8a1f9b84f14172a64c8eb308760'))
                assert wallet()==now;report['settlement_replay_did_not_double_credit']=True
            r.after_claim=replay_reward
            r.dungeon('Ep01Stage01',True,death_revive)
            cash,bound,gold=wallet();earned=s.query('SELECT cash,bound,gold FROM solo_clear_income WHERE character_id=?',(r.cid,));assert len(earned)==1
            ec,eb,eg=earned[0];assert cash-before[0]==ec and bound-before[1]==eb and eg>0
            m=s.query('SELECT kills,deaths,score,tier FROM solo_run_performance WHERE character_id=?',(r.cid,))[0]
            assert m[0]>0 and m[1]==1 and m[2]>0;report['earned_wallet']={'cash':ec,'bound':eb,'gold':eg,'kills':m[0],'deaths':m[1],'score':m[2],'tier':m[3]}
            r.equip(2);report['native_unequip_reequip']=True
            normal_buy_sell(r,report)
            earned_enhance(r,report)
            # Native self-purchase: the server must debit earned CASH and deposit one exact item into this role's storage.
            product,oid,price,ptype=s.query("SELECT product_id,oid_product,price_point,product_type FROM cash_product WHERE on_shelf=1 AND is_cash_usable=1 AND product_type=1 AND usable_class=0 AND item_row_id>0 AND price_point>0 AND price_point<=? ORDER BY oid_product LIMIT 1",(wallet()[0],))[0]
            cb=wallet()
            r.g.send(0xC30D,struct.pack('<I',oid)+wstr('')+struct.pack('<IQI',ptype,0,price));b,_=r.g.until(0x0591);assert struct.unpack_from('<I',b)[0]==0
            assert wallet()[0]==cb[0]-price and wallet()[1]==cb[1] and s.query("SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND product_id=? AND status='STORED'",(r.cid,product))[0][0]==1
            report['earned_cash_checkout']={'cost':price,'debited_once':True,'delivered_to_own_storage':True}
            # Normal native action: bind an actually learned skill (not a made-up skill hash) and observe its own acknowledgment.
            skill=s.query("SELECT cs.skill_id FROM character_skill cs JOIN Skill i ON i.Id=cs.skill_id AND i.SkillType='ACTIVE' WHERE cs.character_id=? AND cs.level>0 ORDER BY cs.skill_id LIMIT 1",(r.cid,))[0][0]
            signed(r.g,0xFEDA,struct.pack('<I',5)+wstr(skill)+struct.pack('<Hi',0,1))
            for _ in range(4):
                delta,_=r.g.until(6267)
                if struct.unpack_from('<I',delta)[0]==5:break
            else:raise AssertionError('no destination delta for the learned skill')
            upgrade_owned_skill(r,report)
            expected=s.query('SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id=?',(r.cid,skill));assert expected==[(5,)]
            r.login();assert wallet()[0:2]==(cb[0]-price,cb[1]) and s.query('SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id=?',(r.cid,skill))==[(5,)]
            report['learned_skill_rebind_persists_on_reconnect']=True
            s.verify_log();report['zero_server_errors']=True
        finally:r.close()
    print(json.dumps(report));(Path(z.work_dir)/'systems-result.json').write_text(json.dumps(report,indent=2)+'\n')
if __name__=='__main__':main()
