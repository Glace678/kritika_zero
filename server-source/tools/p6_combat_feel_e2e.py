#!/usr/bin/env python3
"""Native ordinary solo play checks numeric/string feedback, recovery and isolation; loopback only."""
import argparse, json, math, struct, time
from pathlib import Path
from concurrency_e2e import Runner
from phase4_toughness_e2e import Observer
from gameplay_e2e import build_hit, item_hash
from local_qa import LocalServer
class Gate(Observer):
    def __init__(self,server):
        # Do not rely on a fixed historical QA character, or alter any account in the source snapshot.
        seq=next(i for i in range(790,990) if not server.query("SELECT 1 FROM account WHERE login=?",("qa_session_"+str(i),)))
        Runner.__init__(self,server,seq)
        self.numeric={};self.flags={};self.broken={};self.recovered={};self.feedback=0;self.dead_targets=set()
        self.observed_bounds=0
    def observe(self,frames):
        Observer.observe(self,frames)
        for values in self.numeric.values():
            maximum=values[item_hash("MaxToughnessGauge")];current=values[item_hash("CurrentToughnessGauge")]
            assert math.isfinite(maximum) and 0<=current<=maximum,"illegal gauge range"
            self.observed_bounds+=1
def run(args):
    with LocalServer(args.jar,args.db,args.resource_root,args.work_dir) as host:
        r=Gate(host);evidence=[]
        try:
            assert r.login()==(True,"Ep01Stage01")
            def play(sector):
                if evidence:return
                ids=r.popids("Ep01Stage01","Sector0"+str(sector+1))
                choices=[row for row in r.current_spawns if row[4]>0 and r.hostile(row[5] or ids.get(row[2],""))]
                for row in sorted(choices,key=lambda item:-item[4]):
                    serial=row[1];hp=row[4];count=0
                    for unused in range(24):
                        r.g.send(0xA6B8,build_hit(serial,r.serial,1))
                        b,_=r.g.until(0xE776);owner,hp=struct.unpack_from("<IQ",b);assert owner==serial
                        r.g.drain();count+=1
                        if not hp:r.dead_targets.add(serial);break
                        if serial in r.broken:break
                    if not hp:continue
                    assert serial in r.broken
                    end=time.monotonic()+8
                    while serial not in r.recovered and time.monotonic()<end:r.g.drain()
                    assert serial in r.recovered and r.recovered[serial]>=r.broken[serial]
                    values=r.numeric[serial]
                    assert values[item_hash("MaxToughnessGauge")]==values[item_hash("CurrentToughnessGauge")]
                    evidence.append({"normal_hits_to_break":count,"time_to_armor_return_ms":
                        round((r.recovered[serial]-r.broken[serial])*1000),"full_gauge_after_timer":True});return
            r.dungeon("Ep01Stage01",True,on_sector=play)
            assert len(evidence)==1 and r.settlements>=1 and r.observed_bounds>0
            assert r.login()==(False,"Ep01Village01")
            host.verify_log()
            result={"encrypted_loopback":True,"ordinary_dungeon_clear":True,"relogin_to_town":True,
                    "status_frames":r.feedback,"normal_play_observation":evidence[0],"zero_server_errors":True}
            (Path(args.work_dir)/"p6-combat-result.json").write_text(json.dumps(result,indent=2)+"\n")
            print(json.dumps(result))
        finally:r.close()
if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    for n in ("jar","db","resource-root","work-dir"):p.add_argument("--"+n,required=True)
    run(p.parse_args())
