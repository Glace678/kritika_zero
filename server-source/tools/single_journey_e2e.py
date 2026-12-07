"""Fresh owner, ordinary actions, real loopback server, read-only database assertions."""
import argparse,json,struct,time
from pathlib import Path
from concurrency_e2e import Runner
from gameplay_e2e import wstr
from local_qa import LocalServer

def main():
 p=argparse.ArgumentParser(description=__doc__)
 for name in ('jar','db','resource-root','work-dir'):p.add_argument('--'+name,required=True)
 a=p.parse_args();out={}
 with LocalServer(a.jar,a.db,a.resource_root,a.work_dir) as s:
  r=Runner(s,417);r.visible_loot=set();drops=[]
  def query(sql,*args):return s.query(sql,args)
  def state(q):
   rows=query('SELECT state FROM character_quest WHERE character_id=? AND quest_id=?',r.cid,q)
   return rows[0][0] if rows else None
  def wallet():return query('SELECT gold,level,exp FROM game_character WHERE id=?',r.cid)[0]
  def pick(stage,sector):
   for ser in sorted(r.visible_loot):
    r.g.send(0x825B,struct.pack('<I',ser));b,_=r.g.until(0xC8AD)
    actual,code=struct.unpack_from('<II',b);assert ser==actual and code==0
    rows=query('SELECT state FROM monster_ground_loot WHERE id=? AND character_id=? AND sector_id=?',ser-0x60000000,r.cid,sector)
    assert rows and rows[0][0]!='GROUND'
    drops.append((stage,sector))
  r.after_sector=pick
  try:
   assert r.login()==(True,'Ep01Stage01')
   starting=wallet();assert starting[1]==1
   firstquest=query('SELECT i.DefaultQuest FROM ClassInfo i JOIN game_character c ON c.class_id=CAST(i.ClassType AS INTEGER) WHERE c.id=? AND length(i.DefaultQuest)>0 ORDER BY i.row_id LIMIT 1',r.cid)[0][0]
   pre=state(firstquest);r.dungeon('Ep01Stage01',True)
   assert wallet()[1]>=3 and state(firstquest) in ('ACCEPTED','COMPLETABLE')
   assert r.login()==(False,'Ep01Village01');r.go_town();r.dungeon('Ep01Stage02')
   assert state(firstquest)=='COMPLETABLE' and drops
   selections=query('SELECT DISTINCT q.CompleteReward_SelectableItems_key FROM Quest q LEFT JOIN ItemInfo it ON it.Id=q.CompleteReward_SelectableItems_key JOIN game_character c ON c.id=? WHERE q.Id=? AND length(q.CompleteReward_SelectableItems_key)>0 AND (COALESCE(it.EquipInfo_EquipCategory,\'\')=\'\' OR EXISTS(SELECT 1 FROM class_equip_category ce WHERE ce.class_type=c.class_id AND ce.category=it.EquipInfo_EquipCategory)) ORDER BY q.row_id',r.cid,firstquest)
   assert selections
   r.g.send(0x0138,wstr(firstquest)+wstr(selections[0][0])+bytes([0]));r.g.drain()
   history=query('SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?',r.cid,firstquest)[0][0];assert history==1
   side='Information_Mentor_001'
   for phase,op in [('accept',1202),('give_up',141),('reaccept',1202)]:
    r.g.send(op,wstr(side));r.g.drain()
    st=state(side)
    if phase=='give_up':assert st not in ('ACCEPTED','COMPLETABLE')
    else:assert st in ('ACCEPTED','COMPLETABLE')
   summary=lambda:query('SELECT stage_id,chosen_index,clear_rank FROM stage_settlement_run WHERE character_id=? AND chosen_index IS NOT NULL ORDER BY stage_id',r.cid)
   stages=summary();assert [row[0] for row in stages]==['Ep01Stage01','Ep01Stage02'] and all(row[2] for row in stages)
   assert len(query('SELECT 1 FROM solo_run_performance WHERE character_id=? AND kills>0 AND score>0',r.cid))==2
   before=wallet();assert r.login()==(False,'Ep01Village01') and wallet()==before and summary()==stages
   assert state(side) in ('ACCEPTED','COMPLETABLE')
   s.verify_log();out={'fresh_role_started_level':starting[1],'class_default_quest_initial_state':pre,'class_default_quest_unlocked_naturally':True,'first_main_quest_submitted_once':True,'side_quest_accept_abandon_reaccept':True,'stages':[row[0] for row in stages],'ranks':[row[2] for row in stages],'normal_hits':r.attacks,'doors':r.gates,'settlements':r.settlements,'client_visible_pickups':len(drops),'end_level':before[1],'reconnect_and_own_saves':True,'zero_server_errors':True}
  finally:r.close()
 print(json.dumps(out));(Path(a.work_dir)/'e2e-result.json').write_text(json.dumps(out,indent=2)+'\n')
if __name__=='__main__':main()
