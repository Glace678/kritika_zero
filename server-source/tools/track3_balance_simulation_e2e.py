"""Track 3: canonical input audit, deterministic production-policy simulation and ordinary
loopback play. Never edits the seed, contacts a game service or asserts Windows visual coverage."""
from __future__ import annotations
import argparse, collections, json, math, os, re, sqlite3, struct, subprocess, xml.etree.ElementTree as ET
from pathlib import Path
from concurrency_e2e import Runner
from gameplay_e2e import wstr,find_java
from local_qa import LocalServer

ROOT=Path(__file__).resolve().parents[1]
BANDS=((1,15),(16,35),(36,55),(56,75))
def val(node,path,default=''):
    x=node.find(path); return default if x is None else x.get('value',default)
def ints(txt): return [int(v) for v in re.findall(r'\d+',str(txt))]
def intervals(levels):
    groups=[]
    for x in sorted(levels):
        if groups and groups[-1][1]+1==x:groups[-1][1]=x
        else:groups.append([x,x])
    return groups
def vectors(jar,db):
    cp=os.pathsep.join(map(str,[jar,*sorted((ROOT.parent/'app/lib').glob('*.jar'))]))
    out=subprocess.check_output([find_java(),'-Xms256m','-Xmx768m','-cp',cp,'org.jfzr.balance.WorldBalanceAudit',
                                 str(db),str(ROOT.parent/'config.properties')],text=True)
    boss={}; xp={}
    for line in out.splitlines():
        z=line.split('\t');tag=z.pop(0)
        if tag=='BOSS':
            boss.update(zip(('samples','wearable','wearable_nonforced','guarantees','longest_dry','high_wearable','configured_guarantee','configured_own_pct'),map(int,z)))
        elif tag=='GLOBAL':cap,launcher,classes,main_pct,side_pct=map(int,z)
        elif tag=='CHECKS':boss['guaranteed_class_level_pairs'],boss['storage_threshold_cases']=map(int,z)
        elif tag=='GRADE':boss.setdefault('grades',{})[z[0]]=int(z[1])
        elif tag=='DIFF':boss.setdefault('by_difficulty',{})[z[0]]=dict(zip(('samples','wearable','high_wearable'),map(int,z[1:])))
        elif tag=='XP':
            level,required,*awards=map(int,z);xp[level]=(required,dict(zip(range(-5,4),awards)))
    assert len(xp)==cap and boss['samples']==sum(boss['grades'].values())==1000
    s=boss['wearable_nonforced']/(boss['samples']-boss['guarantees'])
    assert abs(s-boss['configured_own_pct']/100)<.06 and 0<boss['longest_dry']<boss['configured_guarantee'] and boss['guarantees']>0
    assert boss['guaranteed_class_level_pairs']==cap*classes and boss['storage_threshold_cases']>=8
    boss.update(nonforced_wearable_ratio=s,all_creatable_classes_checked=classes)
    return xp,boss,(cap,launcher,main_pct,side_pct)

def audit(jar,db,resource):
    xp,boss,(cap,launcher,mainpct,sidepct)=vectors(jar,db)
    c=sqlite3.connect(db.resolve().as_uri()+'?mode=ro&immutable=1',uri=True);c.execute('PRAGMA temp_store=MEMORY')
    try:
        data=resource/'Common/Database'
        xmlxp=[int(x.get('value')) for x in ET.parse(data/'ExpTable.xml').getroot().findall('.//ExpTable/item')]
        assert all(xmlxp[n-1]==v[0] for n,v in xp.items())
        drop_rules=len(ET.parse(data/'Item/DropRules.xml').getroot().findall('./ItemDropRule/item'))
        rule_refs=len(ET.parse(data/'DropRuleInfos.xml').getroot().findall('./ItemDropRuleInfos/item'))
        classes=[z[0] for z in c.execute("SELECT DISTINCT Id FROM ClassInfo WHERE lower(IsCreateableClass) IN ('1','true') ORDER BY Id")]
        base_rewards=dict(c.execute('SELECT level,exp FROM quest_reward_by_level')); by=collections.defaultdict(list)
        qcount=collections.Counter();restricted=collections.Counter();rules={}
        for qid,cat,lvl,body in c.execute("SELECT quest_id,category,level,definition_xml FROM quest_rule_definition WHERE category IN ('MAIN','SUB','SIDE') ORDER BY quest_id"):
            node=ET.fromstring(body);qcount[cat]+=1
            gate=ints(val(node,'AcceptCondition/Level')); lower=max(1,lvl,gate[0] if gate else 1)
            if lower>cap:continue
            allowed={k.get('value') for k in node.findall('AcceptCondition/Classes/item')}
            restricted['class_limited']+=bool(allowed);restricted['with_predecessors']+=bool(node.findall('AcceptCondition/PrecedingQuests/item'))
            raw=base_rewards.get(lvl,0)+int(val(node,'CompleteReward/BonusExp','0'))
            rate=float(val(node,'CompleteReward/ExpRate','0'))
            if rate>0:raw=math.floor(xp[lower][0]*rate)
            getset=lambda path:{x.get('value') for x in node.findall(path+'/item') if x.get('value')}
            rules[qid]=(getset('AcceptCondition/PrecedingQuests'),getset('AcceptCondition/PrecedingQuestsTypeOr'),getset('AcceptCondition/InacceptableQuests'),gate[1] if len(gate)>1 else cap)
            for cl in classes:
                if not allowed or cl in allowed:by[(cl,lower,cat)].append((qid,launcher*raw))
        # Generous, per-level main-quest ceiling: count every permitted quest once, even conflicting branches.
        # Not an assertion that a human can complete them all or that kills/prior surplus contribute zero in-game.
        gaps={};detail=[]
        for l in range(1,cap):
            req=xp[l][0]; y=[]
            for cl in classes:
                amounts=by[(cl,l,'MAIN')];y.append(sum(e[1] for e in amounts))
                if y[-1]<req:gaps.setdefault(cl,[]).append(l)
            detail.append({'level':l,'required':req,'main_xp_min':min(y),'main_xp_max':max(y),'classes_below':sum(v<req for v in y)})
        stages=[]
        for id,lv,bnd,src in c.execute("SELECT Id,CAST(Level AS INTEGER),RecommandLevel,src_file FROM StageInfo WHERE StageType='STAGE' ORDER BY row_id"):
            if not re.fullmatch(r'Ep\d\dStage[0-9A-F]{2}|Rg07(?:Stage\d\d|_St\d\d)|Rg0[89]_St\d\d(?:_Tier1)?',id):continue
            ob=ints(bnd)
            if len(ob)!=2 or not lv or ob[0]>cap:continue
            if any(s[0]==id for s in stages):continue
            # A normal on-level route estimate, not proof of availability/weapon/quest unlock at that time.
            if '_Tier1' in id and not (id.startswith('Rg09_') and lv>=cap-1):continue
            stages.append((id,lv,*ob,src))
        stages.sort(key=lambda x:(x[2],x[1],x[0]))
        npcs={};named={}
        for name,race,ign,ai,hp,give in c.execute('SELECT Id,RaceId,Ignorable,AiScript,HpGaugeLine,GiveExpWhenDie FROM Npc ORDER BY row_id'):
            npcs.setdefault(name,(race!='Destructibleobject' and str(ign).lower() not in ('true','1') and ai not in ('AI_Object',) and (ai!='AI_Dummy' or bool(hp)) and str(give).lower()!='false'))
        for name,base in c.execute('SELECT Id,BaseNpcId FROM NamedNpc ORDER BY row_id'):named.setdefault(name,base)
        spawns=collections.Counter()
        for source,mob in c.execute("SELECT src_file,NpcId FROM PopInfo WHERE NpcId IS NOT NULL AND _parent_type='Apple::Sdb::Sector'"):
            if npcs.get(mob,npcs.get(named.get(mob),False)):spawns[source]+=1
        def simulate(cl,allow_quest):
            # Accumulated surplus carries; never grant levels just to satisfy a gate. A stage is visited at most twice.
            level=1;xpbar=0;done=[];blocked=[];used=set();segment=collections.Counter();seenq=set()
            def grant(a):
                nonlocal level,xpbar
                xpbar+=a
                while level<cap and xpbar>=xp[level][0]:xpbar-=xp[level][0];level+=1
                if level==cap:xpbar=min(xpbar,xp[level][0])
            def pay_known_main():
                if not allow_quest:return
                # At most one currently affordable route-compatible quest per visit. Pick the lowest
                # unclaimed canonical reward at this gate; zero-reward quests still get their configured supplement.
                for ql in range(max(1,level-2),level+1):
                    for qid,amount in by[(cl,ql,'MAIN')]:
                        prev,alt,exclude,upper=rules[qid]
                        if qid not in seenq and level<=upper and prev<=seenq and (not alt or alt&seenq) and not exclude&seenq:
                            seenq.add(qid);grant(amount);grant(min(xp[ql][0],xp[level][0])*mainpct//100);return
            for stage,sl,lo,hi,source in stages:
                if level>=cap:break
                if level<lo:blocked.append([stage,level,lo]);continue
                if level>max(hi,sl)+1:continue
                k=spawns[source]
                if k<1:continue # unsurveyed wave-only maps are not invented as sources of XP
                for visit in (1,2):
                    start=level;used.add(stage)
                    for _ in range(k):
                        grant(xp[level][1][max(-5,min(3,sl-level))])
                        if level==cap:break
                    pay_known_main()
                    upper=min(cap,hi,lo+2)
                    if sl>=4 and level>=sl-1 and lo-1<=level<upper:
                        rem=xp[level][0]-xpbar;credit=(rem+1)//2 if visit==1 else rem
                        grant(math.ceil(credit/launcher)*launcher)
                    done.append([stage,visit,k,start,level]);segment[next((f'{a}-{b}' for a,b in BANDS if a<=start<=b),'other')]+=1
                    if level>=cap or level>=hi or (hi==lo and level>lo):break
            return {'modeled_main_submissions':len(seenq),'end_level':level,'clears':len(done),'distinct_stages':len(used),'by_band':dict(segment),'max_visits':max((x[1] for x in done),default=0),'missed_recommended_stages':len(blocked)}
        traces={cl:simulate(cl,True) for cl in classes};control=simulate(classes[0],False)
        assert all(t['end_level']==cap and t['max_visits']<=2 for t in traces.values()),traces
        return {'no_quest_sensitivity_control':control,'level_cap':cap,'xp_xml_rows':len(xmlxp),'launcher_xp_multiplier':launcher,'route_stage_definitions':len(stages),
                'all_stage_rows':c.execute("SELECT COUNT(*) FROM StageInfo WHERE StageType='STAGE'").fetchone()[0],
                'active_quest_definitions':dict(qcount),'quest_filters':dict(restricted),'drop_rule_rows':drop_rules,'drop_reference_groups':rule_refs,
                'main_quest_only_all_class_gap_intervals':intervals([d['level'] for d in detail if d['classes_below']==len(classes)]),
                'per_class_quest_gap_intervals':{cl:intervals(gaps.get(cl,[])) for cl in classes},'per_level_main_quest_ceiling':detail,
                'route_model':traces,'boss_simulation':boss,'assumptions':'quest-only upper bounds ignore prerequisites; route model enforces class, level, prior/OR/exclusion gates but not every item/NPC objective; normal static placements only, no extra waves; no licence or full-playthrough claim'}
    finally:c.close()

def live(z):
    out={}; args=(z.jar,z.db,z.resource_root,z.work_dir)
    with LocalServer(*args) as s:
        r=Runner(s,307);r.visible_loot=set();picked=[]
        def query(sql,*args):return s.query(sql,args)
        def wallet():return query('SELECT a.cash_point,a.bound_cash_point FROM account a JOIN game_character ch ON ch.account_id=a.id WHERE ch.id=?',r.cid)[0]
        def grab(stage,sector):
            for serial in sorted(r.visible_loot):
                r.g.send(0x825B,struct.pack('<I',serial));body,_=r.g.until(0xC8AD)
                assert struct.unpack_from('<II',body)==(serial,0)
                assert query("SELECT COUNT(*) FROM monster_ground_loot WHERE id=? AND character_id=? AND state<>'GROUND'",serial-0x60000000,r.cid)==[(1,)]
                picked.append(serial)
        try:
            assert r.login()==(True,'Ep01Stage01')
            start=query('SELECT level FROM game_character WHERE id=?',r.cid)[0][0]
            r.after_sector=grab;r.dungeon('Ep01Stage01',True)
            lvl=query('SELECT level FROM game_character WHERE id=?',r.cid)[0][0]
            earned=query('SELECT cash,bound FROM solo_clear_income WHERE character_id=?',r.cid)
            assert start==1 and lvl>start and r.settlements==1 and picked and earned and all(i>0 for i in earned[0])
            before=wallet()
            row=query("""SELECT p.product_id,p.oid_product,p.price_point,p.product_type,p.item_id,p.item_count,p.product_name,p.category_id
              FROM solo_track3_catalog_v1 p JOIN cash_product raw ON raw.id=p.id
              WHERE p.on_shelf=1 AND raw.on_shelf=0 AND p.solo_offer=1 AND p.usable_class=0
              AND p.price_point<=? AND p.category='CONSUME' AND COALESCE(p.is_new,0)=0 AND p.category_id IN (SELECT id FROM cash_shop_category) ORDER BY p.price_point,p.oid_product LIMIT 1""",before[1])[0]
            pid,oid,price,ptype,item,units,label,cat=row
            # Observe the same product/price in an ordinary paginated client listing before buying.
            ranked=query("""SELECT pos FROM (SELECT oid_product,row_number() OVER (ORDER BY featured DESC,sub_category,sort,id) AS pos
                FROM solo_track3_catalog_v1 WHERE on_shelf=1 AND category_id=? AND COALESCE(is_new,0)=0) WHERE oid_product=?""",cat,oid)[0][0]
            page_size=24;page=(ranked-1)//page_size+1
            r.g.send(0x9BE5,struct.pack('<7I',0,0,page,page_size,cat,0,0));listing,_=r.g.until(0xABE1)
            signature=struct.pack('<HI',39297,oid)+wstr(pid)+wstr(label)+struct.pack('<III',units,0,price)
            assert signature in listing, 'Product ID, localized name, stack and price not present on native page'
            quantity=lambda:query('SELECT COALESCE(sum(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?',r.cid,item)[0][0]
            n0=quantity();r.g.send(0xC30D,struct.pack('<I',oid)+wstr('')+struct.pack('<IQI',ptype,0,price))
            b,_=r.g.until(0x0591);assert struct.unpack_from('<I',b)[0]==0
            b,_=r.g.until(0xEF48);_,bound,cash=struct.unpack_from('<III',b);assert (cash,bound)==wallet()==(before[0],before[1]-price)
            sid=query("SELECT id FROM character_cash_storage WHERE character_id=? AND product_id=? AND status='STORED'",r.cid,pid)[0][0]
            r.g.send(0xB9DC,struct.pack('<QI',sid,1));b,fs=r.g.until(0x8A57)
            assert struct.unpack_from('<I',b)[0]==0 and any(o==60812 for o,_ in fs) and quantity()==n0+units
            catalog=query('SELECT COUNT(*),SUM(p.on_shelf),SUM(v.solo_offer),SUM(v.on_shelf),SUM(CASE WHEN p.on_shelf=1 AND (p.price_point!=v.price_point OR v.on_shelf!=1) THEN 1 ELSE 0 END) FROM cash_product p JOIN solo_track3_catalog_v1 v ON v.id=p.id')[0]
            assert catalog[2]>0 and catalog[1]+catalog[2]==catalog[3] and catalog[4]==0
            out=dict(fresh_levels=[start,lvl],normal_hits=r.attacks,visible_pickups=len(picked),real_card_claims=r.settlements,
                     earned_cash_and_bound=list(earned[0]),native_bound_paid=price,purchased_and_claimed_units=units,
                     catalog={'total':catalog[0],'vanilla_listed':catalog[1],'additional_verified_offers':catalog[2],'solo_listed':catalog[3],'altered_original_prices':catalog[4]},
                     per_category=[list(row) for row in query('SELECT category,count(*),sum(solo_offer),min(price_point),max(price_point) FROM solo_track3_catalog_v1 WHERE on_shelf=1 GROUP BY category ORDER BY category')])
            out['native_item_displayed_at_purchase_price']=True
            # Obtain the first main quest on this same real character, submit it, then actually kill
            # more enemies. This proves that the deferred quest bonus is not just a model input.
            assert r.login()==(False,'Ep01Village01');r.go_town();r.dungeon('Ep01Stage02')
            qid=query("SELECT i.DefaultQuest FROM ClassInfo i JOIN game_character ch ON CAST(i.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? AND length(i.DefaultQuest)>0 ORDER BY i.row_id LIMIT 1",r.cid)[0][0]
            assert query("SELECT state FROM character_quest WHERE character_id=? AND quest_id=?",r.cid,qid)==[('COMPLETABLE',)]
            selections=query("""SELECT DISTINCT q.CompleteReward_SelectableItems_key FROM Quest q
                LEFT JOIN ItemInfo it ON it.Id=q.CompleteReward_SelectableItems_key JOIN game_character c ON c.id=?
                WHERE q.Id=? AND length(q.CompleteReward_SelectableItems_key)>0 AND (COALESCE(it.EquipInfo_EquipCategory,'')=''
                OR EXISTS(SELECT 1 FROM class_equip_category ce WHERE ce.class_type=c.class_id AND ce.category=it.EquipInfo_EquipCategory))
                ORDER BY q.row_id""",r.cid,qid)
            r.g.send(0x0138,wstr(qid)+wstr(selections[0][0])+bytes([0]));r.g.drain()
            event=query("SELECT rowid FROM character_exp_event WHERE character_id=? AND source='quest' AND substr(event_key,1,?)=?",r.cid,len('quest:'+qid+':'),'quest:'+qid+':')[0][0]
            assert not query('SELECT 1 FROM solo_quest_cursor WHERE character_id=? AND last_event>=?',r.cid,event)
            r.dungeon('Ep01Stage02')
            assert query('SELECT last_event FROM solo_quest_cursor WHERE character_id=?',r.cid)==[(event,)]
            assert query("SELECT count(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",r.cid,qid)==[(1,)]
            # First subsequent reward must exceed the amount for the identical monster/level on the
            # same map/difficulty by exactly one quantized 15%-of-quest-level supplement.
            amounts=query("""SELECT source,old_level,base_amount,multiplier FROM character_exp_event WHERE character_id=? AND
                rowid>? AND source LIKE 'MONSTER:%' AND instr(event_key,':Ep01Stage02:')>0 ORDER BY rowid""",r.cid,event)
            src,pl,paid,mul=amounts[0];ql=query('SELECT level FROM quest_rule_definition WHERE quest_id=?',qid)[0][0]
            values=dict(query('SELECT level,required_exp FROM character_exp_curve WHERE level IN (?,?)',pl,min(pl,ql)))
            expected=min(values.values())*15//(100*mul)
            others=[v for source,level,v,mm in amounts[1:] if source==src and level==pl and mm==mul]
            assert expected>0 and others and all(paid-v==expected for v in others),(paid,expected,others)
            out.update(confirmed_quest_bonus_xp=expected*mul,bonus_applied_once=True,total_played_clears=r.settlements,total_played_hits=r.attacks)
            assert query('SELECT COUNT(*) FROM cash_product WHERE id IN (SELECT id FROM solo_track3_catalog_v1 WHERE solo_offer=1) AND on_shelf!=0')==[(0,)]
        finally:r.close()
        s.verify_log()
    s.verify_log()
    # A second JVM on the very same *disposable* database uses a vanilla profile. All source rows
    # and previously earned items stay intact; the disabled projection cannot be bought.
    old=os.environ.get('_JAVA_OPTIONS','')
    os.environ['_JAVA_OPTIONS']=(old+' -Dsingleplayer.rebalance.enabled=false').strip()
    try:
        vanilla=LocalServer(z.jar,z.db,z.resource_root,Path(z.work_dir)/'vanilla',clone=False);vanilla.db=s.db
        with vanilla as vs:
            rr=Runner(vs,308)
            try:
                assert rr.login()==(True,'Ep01Stage01')
                rr.g.send(0xC30D,struct.pack('<I',oid)+wstr('')+struct.pack('<IQI',ptype,0,price));reply,_=rr.g.until(0x0591)
                assert struct.unpack_from('<I',reply)[0]!=0
                assert vs.query('SELECT enabled FROM solo_runtime_policy WHERE id=1')==[(0,)]
                assert vs.query('SELECT count(*) FROM character_cash_storage WHERE character_id=? AND product_id=?',(rr.cid,pid))==[(0,)]
                assert vs.query('SELECT on_shelf FROM cash_product WHERE product_id=?',(pid,))==[(0,)]
            finally:rr.close()
            vs.verify_log()
        vs.verify_log()
    finally:
        if old:os.environ['_JAVA_OPTIONS']=old
        else:os.environ.pop('_JAVA_OPTIONS',None)
    out.update(vanilla_off_shelf_rejected=True,zero_server_errors=True)
    return out

def main():
    p=argparse.ArgumentParser(description=__doc__)
    for k in ('jar','db','resource-root','work-dir'):p.add_argument('--'+k,type=Path,required=True)
    p.add_argument('--model-only',action='store_true',help='data and deterministic policy simulation only; never a substitute for the TCP gate')
    z=p.parse_args();z.work_dir.mkdir(parents=True,exist_ok=True)
    report={'model':audit(z.jar.resolve(),z.db,z.resource_root)}
    if not z.model_only:report['local_tcp']=live(z);report['zero_server_errors']=report['local_tcp']['zero_server_errors']
    (z.work_dir/'track3-result.json').write_text(json.dumps(report,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
    print(json.dumps({k:v for k,v in report.items() if k!='model'},ensure_ascii=False))
if __name__=='__main__':main()
