"""Phase 3, offline: an independent Lua-subset oracle and a loopback-only gameplay fixture."""
from __future__ import annotations
import ast
import collections
import json
import math
import operator
import re
from pathlib import Path

# Only the syntax used by the shipped numeric formula functions is accepted. No
# eval, translation to Python source, OS/library loading, or arbitrary attribute lookup.
TOKEN = re.compile(r'''(?P<skip>\s+|--\[\[.*?\]\]|--[^\n]*)|(?P<str>"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')|(?P<num>(?:\d+\.\d*|\.\d+|\d+)(?:[eE][+-]?\d+)?)|(?P<id>[A-Za-z_]\w*)|(?P<op>\.\.|~=|<=|>=|==|[=+\-*/%<>()\[\],;.:{}#^])''', re.S)
OPS={'or':1,'and':2,'==':3,'~=':3,'<':3,'>':3,'<=':3,'>=':3,'..':4,'+':5,'-':5,'*':6,'/':6,'%':6,'^':8}
BIN={'+':operator.add,'-':operator.sub,'*':operator.mul,'/':operator.truediv,'%':operator.mod,'^':operator.pow,
     '==':operator.eq,'~=':operator.ne,'<':operator.lt,'>':operator.gt,'<=':operator.le,'>=':operator.ge,'..':lambda a,b:str(a)+str(b)}
def truth(x): return x is not False and x is not None

class FunctionReader:
    def __init__(self, source):
        self.tokens=[]; off=0
        while off<len(source):
            m=TOKEN.match(source,off)
            if not m: raise ValueError("Unsupported formula token: "+repr(source[off:off+24]))
            if m.lastgroup!='skip': self.tokens.append(m[0])
            off=m.end()
        self.i=0
    def peek(self): return self.tokens[self.i] if self.i<len(self.tokens) else ''
    def pop(self,expected=None):
        t=self.peek()
        if not t or expected is not None and t!=expected: raise ValueError(f"Expected {expected!r}, got {t!r} at token {self.i}")
        self.i+=1;return t
    def eat(self,s):
        if self.peek()!=s:return False
        self.i+=1;return True
    def args(self):
        self.pop('(');a=[]
        if not self.eat(')'):
            a.append(self.expr())
            while self.eat(','):a.append(self.expr())
            self.pop(')')
        return a
    def expr(self,minimum=0):
        t=self.pop()
        if t in ('not','-','#'): v=('un',t,self.expr(7))
        elif t=='(':v=self.expr();self.pop(')')
        elif t in ('true','false','nil'):v=('const',{'true':True,'false':False,'nil':None}[t])
        elif t[:1] in ("'",'"'):v=('const',ast.literal_eval(t))
        elif re.match(r'[\d.]',t):v=('const',float(t) if re.search('[.eE]',t) else int(t))
        elif t=='{': self.pop('}');v=('const',{})
        elif re.fullmatch(r'[A-Za-z_]\w*',t):v=('var',t)
        else: raise ValueError(f"Unsupported expression {t!r}")
        while True:
            if self.eat('['): key=self.expr();self.pop(']');v=('get',v,key)
            elif self.eat('.'):v=('get',v,('const',self.pop()))
            elif self.eat(':'):key=self.pop();v=('call',('get',v,('const',key)),self.args())
            elif self.peek()=='(':v=('call',v,self.args())
            elif (op:=self.peek()) in OPS and OPS[op]>=minimum:
                self.pop();v=('bin',op,v,self.expr(OPS[op]+(op not in ('^','..'))))
            else:return v
    def block(self):
        out=[]
        while (k:=self.peek()) and k not in ('end','elseif','else'):
            if self.eat(';'):continue
            if self.eat('if'):
                branches=[]
                while True:
                    cond=self.expr();self.pop('then');branches.append((cond,self.block()))
                    if not self.eat('elseif'):break
                otherwise=self.block() if self.eat('else') else [];self.pop('end');out.append(('if',branches,otherwise))
            elif self.eat('for'):
                name=self.pop();self.pop('=');a=self.expr();self.pop(',');b=self.expr();step=self.expr() if self.eat(',') else ('const',1)
                self.pop('do');body=self.block();self.pop('end');out.append(('for',name,a,b,step,body))
            elif self.eat('return'):
                out.append(('return',None if self.peek() in ('end','elseif','else',';') else self.expr()))
            else:
                local=self.eat('local');lhs=self.expr()
                if self.eat('='):out.append(('set',lhs,self.expr()))
                elif local:out.append(('set',lhs,('const',None)))
                else:out.append(('eval',lhs))
        return out

class Returned(Exception):pass
class FormulaVM:
    NAMES={'GetNpcStatus','VerifyHitType','RequiredValuePatternCalculate','VerifyHitRating','VerifyEvadeRating','VerifyCriticalRating',
           'GetCriticalDamageRate','GetBackAttackDamageRate','GetDamage','GetDamageFloatingByHitRating',
           'RequiredValuePatternArmor','RequiredValuePatternArmor_Restructure','RequiredValuePatternArmorOnPvp',
           'GetActorTeamType','IsPlayerOrNpc','hasHitType'}
    def __init__(self,root):
        self.env={'math':{'abs':abs,'min':min,'max':max,'floor':math.floor,'log':math.log},'table':{'maxn':lambda t:max(t,default=0)},
            'split':lambda s,sep:dict(enumerate(s.split(sep),1)),'ContainedInTable':lambda xs,x:x in xs,
            'DAMAGE_REVISION_RATE':1,'DBL_EPSILON':1e-10,'ATTACKPOWERBONUS_CLOSE_NORMAL':1,'InfoOut':lambda *a:None,
            'HIT_TYPE_BLEED_ATTACK':1,'HIT_TYPE_CRITICAL':2,'HIT_TYPE_BACK_ATTACK':4,'HIT_TYPE_DAMAGE_REDUCE':8,
            'GetShieldState':lambda a:a['GetString']('ShieldState'),'GuardProcess':lambda *_:None,
            'GetAttackPowerAdjustmentRateByTierAttackPower':lambda:1,'tonumber':float,'tostring':str}
        def read(n):return (root/'Common/Script/Formula'/(n+'.lua')).read_bytes().decode('latin-1').replace('\r\n','\n')
        num=r'(-?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)'
        for key,idx,val in re.findall(r'(?m)^\s*(\w+)(?:\[(\d+)\])?\s*=\s*'+num+r'\s*;',read('RequiredValueTable')):
            if idx:self.env.setdefault(key,{})[int(idx)]=float(val)
            else:self.env[key]=float(val)
        npc={};self.env['NpcStatus']=npc
        for stat,role,idx,field,val in re.findall(r'NpcStatus\["(\w+)"\](?:\[(?:"(\w+)"|(\d+))\])?(?:\.(\w+))?\s*=\s*'+num+r'\s*;',read('NpcStatus')):
            path=[stat]+([role] if role else [])+([int(idx)] if idx else [])+([field] if field else [])
            dst=npc
            for key in path[:-1]:dst=dst.setdefault(key,{})
            dst[path[-1]]=float(val)
        self.env['NpcStatusWithTableData']=re.findall(r'"(\w+)"',re.search(r'local NpcStatusWithTableData\s*=\s*\{(.*?)\}',read('UpdateStatus'),re.S)[1])
        for file in ('UpdateStatus','VerifyHit','GetCriticalDamageRate','GetBackAttackDamageRate','GetDamage'):
            text=read(file)
            for m in re.finditer(r'(?ms)^function\s+(\w+)\s*\(([^)]*)\)(.*?)(?=^function\s+|\Z)',text):
                name,params,body=m.groups()
                if name not in self.NAMES:continue
                # Ignore file-level declarations after the function's terminal unindented end.
                end=re.search(r'(?m)^end\b',body)
                if not end:raise ValueError(name+' has no terminator')
                reader=FunctionReader(body[:end.end()]);code=reader.block();reader.pop('end')
                names=[s.strip() for s in params.split(',') if s.strip()]
                def run(*args,names=names,code=code):
                    e=collections.ChainMap(dict(zip(names,args)),self.env)
                    try:self.execute(code,e)
                    except Returned as ret:return ret.args[0]
                self.env[name]=run
        missing=self.NAMES-self.env.keys()
        if missing:raise ValueError(f'Missing source functions: {missing}')
    def value(self,x,e):
        k,*a=x
        if k=='const':return a[0]
        if k=='var':return e[a[0]]
        if k=='un':
            v=self.value(a[1],e);return not truth(v) if a[0]=='not' else -v if a[0]=='-' else len(v)
        if k=='get':return self.value(a[0],e).get(self.value(a[1],e))
        if k=='call':return self.value(a[0],e)(*(self.value(v,e) for v in a[1]))
        op,l,r=a;lhs=self.value(l,e)
        if op=='and':return self.value(r,e) if truth(lhs) else lhs
        if op=='or':return lhs if truth(lhs) else self.value(r,e)
        return BIN[op](lhs,self.value(r,e))
    def execute(self,body,e):
        for k,*a in body:
            if k=='return':raise Returned(None if a[0] is None else self.value(a[0],e))
            if k=='if':
                sub=next((b for c,b in a[0] if truth(self.value(c,e))),a[1]);self.execute(sub,e)
            elif k=='for':
                name,lo,hi,step,sub=a;l,h,d=(int(self.value(x,e)) for x in (lo,hi,step))
                for i in range(l,h+(1 if d>0 else -1),d):e[name]=i;self.execute(sub,e)
            elif k=='set':
                lhs,rhs=a;v=self.value(rhs,e)
                if lhs[0]=='var':e[lhs[1]]=v
                else:self.value(lhs[1],e)[self.value(lhs[2],e)]=v
            elif k=='eval':self.value(a[0],e)

def actor(kind,stats,spread,level=5):
    # Explicit host bindings, not formula implementations. Lua numeric getters default to zero.
    draws=iter([spread,.5]);val=lambda k:stats.get(k,0)
    return dict(IsNil=lambda:False,GetObjectType=lambda:kind,GetTeam=lambda:kind,GetRank=lambda:stats.get('rank','NORMAL'),
                GetRace=lambda:'Human',IsRequestFromPlayer=lambda:False,GetLevel=lambda *_:level,GetHp=lambda:100,
                GetValidArmor=lambda:val('Armor'),GetValidAttackPower=lambda:val('AttackPower'),GetTierAttackPower=lambda:val('TierAttackPower'),
                GetFixedAttackPower=lambda:0,SetInt64=stats.__setitem__,SetInt=stats.__setitem__,SetString=stats.__setitem__,
                HasBuff=lambda _:False,HasStatus=stats.__contains__,GetString=lambda k:stats.get(k,''),
                InternalRandom=lambda:next(draws,.5),GetSerial=lambda:42,GetFloat=val,GetInt=lambda k:int(val(k)),GetInt64=lambda k:int(val(k)))
def projectile():
    return dict(GetBoolean=lambda _:False,GetString=lambda _: '',IsNil=lambda:False,GetFixedDamage=lambda:-1,HasDefaultStatus=lambda _:False,HasStatus=lambda _:False,
                IsReflectDamage=lambda:False,IsAlwaysCritical=lambda:False)
def legacy_python(root):
    vm=FormulaVM(root).env;out=[]
    def dmg(a,d,back):return vm['GetDamage'](a,a,d,{},4 if back else 0,{'isPvp':False},projectile(),1,{})
    for power in (25,125,350):
        for cr in (False,True):
            for ba in (False,True):
                for spread in (0,.5,1):
                    a=actor('PLAYER',dict(AttackPower=power,HitRating=130,CriticalRating=100000 if cr else 0,BackAtkDmgRate=1.5,CriticalDamageRate=1.5),spread)
                    out.append('D '+str(dmg(a,actor('NPC',dict(Armor=180),spread),ba)))
    for rank in ('NORMAL','NAMED','BOSS'):
        for armor in (0,180,700):
            for cr in (False,True):
                for spread in (0,.5,1):
                    a=actor('NPC',dict(rank=rank,AttackPower=190,HitRating=200,CriticalRating=100000 if cr else 0,CriticalDamageRate=1.5),spread)
                    d=actor('PLAYER',dict(Armor=armor,DamageMinusRate=.08,DamageMinus=2,DamageMinusRateFromSuperiorMonster=.05,
                         DamageMinusRateFromBossMonster=.03,OverPowerPenaltyRate=.02),spread)
                    out.append('R '+str(dmg(a,d,False)))
    for lv in (1,5,20):
        for rank in ('NORMAL','NAMED','BOSS'):
            for stat in ('MaxHp','AttackPower','Armor','HitRating','EvadeCriticalRating'):
                out.append('N '+str(vm['GetNpcStatus'](stat,lv,rank,'WARRIOR','NORMAL')))
    return out

# One TSV row is input to three independent evaluators: Java, pure Python reading
# the Lua functions, and (where installed) the unmodified native C Lua functions.
ELEMENTS=('Fire','Ice','Elec','Dark')
RANKS=('NORMAL','ELITE','NAMED','BOSS')
def vectors():
    import random
    rng=random.Random(0xA99E)
    rows=[]
    for i in range(640):
        rows.append((i,rng.randint(1,75),rng.randint(1,75),RANKS[(i//4)%4],ELEMENTS[i%4],rng.randint(25,4300),
            rng.randint(0,850),rng.randint(1,850),rng.randint(0,550),rng.randint(0,90),rng.randint(0,85),
            (0,100000)[(i//8)%2],int(i%3==0),int(i%5==0),int(i%7==0),int(i%11==0),
            rng.randint(0,1000)/1000,rng.randint(10,800)/100,int(i%13==0)))
    return rows

JAVA_MATRIX=r'''
package org.jfzr.combat;
import java.nio.file.*;import java.util.*;
public class Phase3Vectors {
 public static void main(String[] cmd)throws Exception{
  var t=FormulaTables.load(Path.of(cmd[0]));var e=new DamageFormulaEngine(t);
  var plan=ChaosTower.plan(Path.of(cmd[0]));
  if(plan.level()!=75||plan.pool().size()!=21||!plan.floors().keySet().equals(Set.of(4,109,1009))||plan.floors().values().stream().anyMatch(floors->floors.size()!=20))throw new AssertionError("tower XML tiers");
  var def=SkillCast.load(Path.of(cmd[0])).get(org.jfzr.protocol.ItemHash.of("F_HundredKick"));
  if(def==null||def.hits()!=3||def.rateAt(1)!=2.82||def.rateAt(2)!=3.34)throw new AssertionError("native skill growth");
  var front=new EncounterGeometry.Pose(0,0,0,1);
  if(!EncounterGeometry.behind(new EncounterGeometry.Pose(0,-20,0,1),front)||EncounterGeometry.behind(new EncounterGeometry.Pose(0,20,0,-1),front)||EncounterGeometry.behind(null,front))throw new AssertionError("server geometry");
  for(var row:Files.readAllLines(Path.of(cmd[1]))){
   String[] x=row.split("\\t");int i=Integer.parseInt(x[0]),al=Integer.parseInt(x[1]),dl=Integer.parseInt(x[2]);
   var a0=new HashMap<String,Double>();String element=x[4];
   a0.put("AttackPower",Double.valueOf(x[5]));a0.put("HitRating",Double.valueOf(x[7]));
   a0.put("ElementalEnchant"+element+"Level",Double.valueOf(x[9]));a0.put("CriticalRating",Double.valueOf(x[11]));
   a0.put("BackAtkDmgRate",1.6);a0.put("CriticalDamageRate",1.65);a0.put("DamagePlusRateToSuperArmor",.13);
   a0.put("DamagePlusRateForCounter",.17);a0.put("DamagePlusRateToSuperiorMonster",.02);a0.put("DamagePlusToBossMonster",8d);
   var status=new CombatModifiers();if("1".equals(x[18]))status.put("fixture",Map.of("AttackPower",58d),2);
   var a=new DamageFormulaEngine.Actor(al,true,"PLAYER",status.apply(a0,1));
   var d=new DamageFormulaEngine.Actor(dl,false,x[3],Map.of("Armor",Double.valueOf(x[6]),"Resist_"+element,Double.valueOf(x[10]),"EvadeRating",Double.valueOf(x[8])));
   boolean contact=e.canContact("1".equals(x[15])?"UNHITABLE":"","STAND","","ALL","");
   var atk=new DamageFormulaEngine.Attack(Double.parseDouble(x[17]),"1".equals(x[12]),false,element,"",x[13].equals("1"),x[14].equals("1"),false);
   var damage=contact?e.roll(a,d,atk,Double.parseDouble(x[16]),.5).amount():0;
   if(status.apply(a0,2).get("AttackPower").doubleValue()!=a0.get("AttackPower").doubleValue())throw new AssertionError("buff leaked");
   System.out.println(i+" "+damage+" "+e.hitChance(a,d)+" "+(contact?1:0));
  }
 }
}
'''
def python_matrix(vm,rows):
    env=vm.env;out=[];proj=projectile()
    for i,al,dl,rank,el,power,armor,hit,ev,ench,res,crit,back,sa,counter,immune,spread,pwr,buff in rows:
        av=dict(AttackPower=power+58*buff,HitRating=hit,CriticalRating=crit,BackAtkDmgRate=1.6,CriticalDamageRate=1.65,
                DamagePlusRateToSuperiorMonster=.02,DamagePlusToBossMonster=8);av['ElementalEnchant'+el+'Level']=ench
        dv=dict(Armor=armor,rank=rank,EvadeRating=ev,ShieldState='UNHITABLE' if immune else '',Stance='STAND')
        dv['Resist_'+el]=res;a=actor('PLAYER',av,spread,al);d=actor('NPC',dv,spread,dl)
        a['GetBoolean']=d['GetBoolean']=lambda _:False
        contact=env['VerifyHitType'](a,proj,d,{},bool(back)) and env['VerifyHitRating'](a,proj,d,{})
        floats={'damagePlusRateToSuperArmor':.13,'damagePlusRateForCounter':.17}
        flags={'isPvp':False,'isHitSuperArmor':bool(sa),'isCounterAttack':bool(counter)}
        amount=env['GetDamage'](a,a,d,floats,4 if back else 0,flags,proj,pwr,{'elementalAttributes':el}) if contact else 0
        def rating(k,v,l):
            return env['RequiredValuePatternCalculate'](v,l,env['Required'+k+'List'],*(env[k+s] for s in ('_BaseProbability','_DeltaPerValueDiff','_Min','_Max')))
        out.append((i,amount,rating('HitRating',hit,dl)-rating('EvadeRating',ev,al),int(contact)))
    return out

def native_matrix(root,path):
    from track1_combat_e2e import LUA,lua_reference
    h=LUA.split('local out={}')[0].replace('return 5 end','return stats.level or 5 end')
    h=h.replace('HasStatus=function() return false end,GetString=function() return "" end',
        'HasStatus=function(_,k) return stats[k]~=nil end,GetString=function(_,k) return stats[k] or "" end, GetBoolean=function()return false end,GetSerial=function() return 42 end,SetInt=function(_,k,v) stats[k]=v end,SetString=function(_,k,v)stats[k]=v end')
    h+='PATH='+json.dumps(str(path),ensure_ascii=False)+r'''
function split(s,sep) local r={} for tok in s:gmatch("%S+") do table.insert(r,tok) end return r end
table.maxn=function(t) return #t end
function GetShieldState(a) return a:GetString("ShieldState") end
function GuardProcess() end
proj.HasStatus=function() return false end;proj.GetBoolean=function()return false end;proj.GetString=function()return "" end
local out={}; for line in io.lines(PATH) do
 local x={} for v in line:gmatch("[^\t]+") do table.insert(x,tonumber(v) or v) end
 local i,al,dl,rank,el=x[1],x[2],x[3],x[4],x[5]
 local av={level=al,AttackPower=x[6]+58*x[19],HitRating=x[8],CriticalRating=x[12],BackAtkDmgRate=1.6,CriticalDamageRate=1.65,
     DamagePlusRateToSuperiorMonster=.02,DamagePlusToBossMonster=8};av["ElementalEnchant"..el.."Level"]=x[10]
 local dv={level=dl,Armor=x[7],rank=rank,EvadeRating=x[9],ShieldState=x[16]==1 and "UNHITABLE" or "",Stance="STAND"};dv["Resist_"..el]=x[11]
 local a,d=actor("PLAYER",av,x[17]),actor("NPC",dv,x[17])
 local contact=VerifyHitType(a,proj,d,{},x[13]==1) and VerifyHitRating(a,proj,d,{})
 local vals={damagePlusRateToSuperArmor=.13,damagePlusRateForCounter=.17}
 local flags={isPvp=false,isHitSuperArmor=x[14]==1,isCounterAttack=x[15]==1}
 local amt=contact and GetDamage(a,a,d,vals,x[13]==1 and 4 or 0,flags,proj,x[18],{elementalAttributes=el}) or 0
 local hit=RequiredValuePatternCalculate(x[8],dl,RequiredHitRatingList,HitRating_BaseProbability,HitRating_DeltaPerValueDiff,HitRating_Min,HitRating_Max)
 local ev=RequiredValuePatternCalculate(x[9],al,RequiredEvadeRatingList,EvadeRating_BaseProbability,EvadeRating_DeltaPerValueDiff,EvadeRating_Min,EvadeRating_Max)
 table.insert(out,string.format("%d %d %.17g %d",i,amt,hit-ev,contact and 1 or 0))
end
return table.concat(out,"\n")'''
    result=lua_reference(root,h)
    return [tuple(map(float,r.split())) for r in result] if result is not None else None

def matrix(jar,root,out):
    import os,shutil,subprocess
    out.mkdir(parents=True,exist_ok=False);root=root.resolve();out=out.resolve()
    rows=vectors();path=out/'inputs.tsv';path.write_text(''.join('\t'.join(map(str,row))+'\n' for row in rows),encoding='ascii')
    src=out/'Phase3Vectors.java';src.write_text(JAVA_MATRIX,encoding='ascii')
    slf4j=next((Path(__file__).resolve().parents[2]/'app/lib').glob('slf4j-api-*.jar'))
    cp=os.pathsep.join(map(str,(jar.resolve(),slf4j)));where=shutil.which('javac')
    compiler=[where] if where else ['java','-jar',os.environ['ECJ_JAR']]
    subprocess.run([*compiler,'--release','21','-cp',cp,'-d',str(out),str(src)],check=True)
    run=subprocess.check_output(['java','-cp',str(out)+os.pathsep+cp,'org.jfzr.combat.Phase3Vectors',str(root),str(path)],text=True)
    java=[tuple(map(float,line.split())) for line in run.splitlines()]
    py=python_matrix(FormulaVM(root),rows);native=native_matrix(root,path)
    assert len(java)==len(py)==len(rows)>=500
    if native is not None:
        assert len(native)==len(py)
        for a,b in zip(py,native):assert a==b,(a,b,'original C Lua vs portable VM')
    error=max(abs(x-y) for a,b in zip(java,py) for x,y in zip(a,b));assert error<=1e-7,error
    return {'formula_vectors':len(rows),'absolute_max_error':error,'original_c_lua_verified':native is not None,
            'portable_source_interpreter':True,'verified_contact_rejections':sum(not r[3] for r in py)}


def gameplay(s):
    from track1_combat_e2e import Journey
    from gameplay_e2e import item_hash,op_hash16,build_hit,read_wstr,wstr,parse_spawn_npcs,build_start_stage
    import sqlite3,struct,time
    roles=[];stage='ChaosTower_Rank';skill='F_HundredKick';out={}
    from xml.etree import ElementTree as ET
    cfg=ET.parse(s.root/'Common/Database/ChaosTowerInfo_CN.xml').find('ChaosTowerInfo')
    templates={(item_hash(i.find('key').get('value')),i.find('value').get('value')) for i in cfg.findall('CandidateStageInfos/item')}
    awards={v.find('key').get('value'):{a.find('key').get('value'):int(a.find('value').get('value')) for a in v.findall('value/item')} for v in cfg.findall('RewardTable/item')}
    ending={int(t.find('key').get('value')):awards[t.findall('value/item')[-1].find('value/RewardId').get('value')] for t in cfg.findall('FloorInfos/item')}
    def verified_template(body):
        sector=read_wstr(body)[0];source=struct.unpack_from('<I',body,len(body)-4)[0]
        assert (source,sector) in templates,('unknown physical map',source,sector)
        return sector
    def tcp_enter(r,restart=False,tier=4):
        r.g.send(0xD20F,build_start_stage(stage,difficulty=tier,first_entry=False,restart=restart))
        body,frames=r.g.until(0x8D99,timeout=20);first=read_wstr(body,4)[0]
        change,_=r.g.until(0x9A08);assert verified_template(change)==first and struct.unpack_from('<I',body)[0]==item_hash(stage)
        role_sector[r.cid]=first
        return load_floor(r,True)
    def load_floor(r,first=False):
        r.g.send(0xFE97,struct.pack('<I',30));_,frames=r.g.until(0x9F65 if first else 0x7B86)
        r.g.send(0x8D5C,bytes(16));_,tail=r.g.until(0x15F7,timeout=20);frames+=tail
        r.observe(frames)
        spawns=parse_spawn_npcs(frames)
        assert spawns and all(n[0]=='wave' and n[-1] and n[3]==n[4]>0 for n in spawns),(role_sector,r.cid,spawns)
        return spawns
    def hit(r,serial,old):
        r.g.send(0xA6B8,build_hit(serial,r.serial,1));b,_=r.g.until(0xE776)
        who,hp=struct.unpack_from('<IQ',b);assert who==serial and 0<=hp<old,(who,serial,hp,old)
        return hp,old-hp
    def status_mp(r,timeout=8):
        until=time.monotonic()+timeout
        while time.monotonic()<until:
            b,_=r.g.until(8730,timeout=max(1,until-time.monotonic()))
            if len(b)<12:continue
            who,f,a,n=struct.unpack_from('<IHHI',b)
            if who==r.serial and (f,a)==(18230,52878) and len(b)==12+12*n:
                m=dict(struct.iter_unpack('<Id',b[12:]))
                if item_hash('mp') in m:return m[item_hash('mp')]
        raise AssertionError('missing authoritative MP status')
    def cast(r):
        body=struct.pack('<IHHIHf',item_hash(skill),op_hash16('Param'),op_hash16('associative_array'),0,0,0.)
        r.g.send(0xA99E,body)
    def learn(r,n):
        r.g.send(63728,struct.pack('<I',item_hash(skill)));b,_=r.g.until(16799)
        assert struct.unpack_from('<I',b)[0]==0 and s.query('select level from character_skill where character_id=? and skill_id=?',(r.cid,skill))==[(n,)]
    def setup(r,power=False):
        # Isolated role fixture: progression level and SP, NOT a new production pathway.
        # A tower-sized test weapon avoids trillions of repeated ordinary hits. All damage,
        # deaths, wave advancement, gate checks and settlement still traverse the real TCP path.
        with sqlite3.connect(s.db,isolation_level=None) as c:
            c.execute('BEGIN IMMEDIATE')
            try:
                c.execute('update game_character set level=75 where id=?',(r.cid,))
                c.execute('insert into character_progression(character_id,skill_points) values(?,999) on conflict(character_id) do update set skill_points=excluded.skill_points',(r.cid,))
                if power:
                    instance=c.execute("select instance_id from character_equipment where character_id=? and slot='MAIN_WEAPON'",(r.cid,)).fetchone()
                    assert instance and instance[0] is not None,('no fixture weapon',r.cid)
                    c.execute("insert or replace into equipment_instance_status(instance_id,kind,status_key,value,source) values(?,'STATUS','DamagePlus',?,'isolated-phase3-qa')",(instance[0],1e16))
                c.execute('COMMIT')
            except BaseException:c.execute('ROLLBACK');raise
    role_sector={}
    try:
        small=Journey(s,7811,28,1);roles.append(small);big=Journey(s,7812,28,1);roles.append(big)
        setup(small);setup(big,True)
        small.login();big.login();before=tcp_enter(small);current=tcp_enter(big)
        serial=before[0][1];hp=before[0][4]
        assert not s.query('select 1 from character_skill where character_id=? and skill_id=?',(small.cid,skill))
        cast(small);hp,ordinary=hit(small,serial,hp)
        learn(small,1);cast(small);mp1=status_mp(small)
        maxmp=small.received_stats[item_hash('maxmp')];cost=math.ceil(maxmp*.093)
        assert mp1>=0 and cost>0,(maxmp,mp1)
        # Use all three valid segments, then try a second cast during its three/four second cooldown.
        damage=[]
        for _ in range(3):hp,v=hit(small,serial,hp);damage.append(v)
        cast(small);hp,throttled=hit(small,serial,hp)
        assert sum(damage)>ordinary*2 and throttled<=max(damage),(ordinary,damage,throttled)
        learn(small,2);time.sleep(4.1)
        cast(small);mp2=status_mp(small);assert mp1-mp2==cost,(mp1,mp2,cost)
        for _ in range(3):hp,v=hit(small,serial,hp)
        out['learned_skill']={'id':skill,'ordinary':ordinary,'learned_segments':damage,'cooldown_hit':throttled,
             'level2_last_segment':v,'mp_cost':cost,'mp_after_casts':[mp1,mp2]}
        old_ids={n[1] for n in current}
        # A gate request before a real clear must not advance the level.
        big.g.send(0xD753,wstr('Warp01'));assert not any(o==0x9A08 for o,_ in big.g.drain())
        current=tcp_enter(big,True);assert old_ids.isdisjoint(n[1] for n in current)
        # Restarting one session must not clear another session's live HP/skill window.
        hp,v=hit(small,serial,hp);assert v>0;out['restart_and_parallel_room_isolation']=True
        runs={};card_reply=op_hash16('dfaaf8a1f9b84f14172a64c8eb308760')
        for trial,tier in enumerate((4,109,1009),1):
            if trial>1:current=tcp_enter(big,tier=tier)
            opening=big.rx[0xBA2A]
            counts=[];unique=set()
            for floor in range(1,21):
                deadline=time.monotonic()+30;queue=list(current);kills=0;goal=0xBA2A if floor==20 else 0x43D1
                while True:
                    while queue:
                        _,who,_,mh,hp0,name=queue.pop(0)
                        assert who not in unique;unique.add(who)
                        while hp0>0:hp0,_=hit(big,who,hp0)
                        kills+=1
                    while True:
                        assert time.monotonic()<deadline,(tier,floor,"no earned completion")
                        op,b=big.g.read(timeout=max(.2,deadline-time.monotonic()))
                        if op==goal:break
                        if op==0x6D54:
                            sp=parse_spawn_npcs([(op,b)]);queue.extend(sp);break
                    if op==goal:break
                counts.append(kills)
                if floor in (5,10,15,19):big.g.send(0x82C2,b'')
                if floor<20:
                    big.g.send(0xD753,wstr('Warp01'));body,_=big.g.until(0x9A08);role_sector[big.cid]=verified_template(body)
                    current=load_floor(big)
            assert len(counts)==20 and all(counts) and big.rx[0xBA2A]==opening+1
            wire_score=struct.unpack_from('<I',b,8)[0]
            db_score=s.query("select score from solo_run_performance where character_id=? order by rowid desc limit 1",(big.cid,))[0][0]
            assert wire_score==db_score,(tier,"displayed score vs persisted solo_run_performance mismatch",wire_score,db_score)
            big.g.send(0xA6B8,build_hit(who,big.serial,1));big.g.drain()
            assert big.rx[0xBA2A]==opening+1
            assert s.query("select count(*) from character_stage_clear where character_id=? and stage_id=?",(big.cid,stage))==[(trial,)]
            expected=ending[tier]
            def inventory(item):return s.query("select coalesce(sum(stack_count),0) from character_inventory where character_id=? and item_id=?",(big.cid,item))[0][0]
            balances={item:inventory(item) for item in expected}
            big.g.send(6941,struct.pack('<I',1));receipt,_=big.g.until(card_reply,timeout=15)
            big.g.send(6941,struct.pack('<I',1));duplicate,_=big.g.until(card_reply,timeout=15)
            assert receipt==duplicate and s.query("select count(*) from stage_settlement_receipt where character_id=?",(big.cid,))==[(trial,)]
            for item,q in expected.items():assert inventory(item)-balances[item]==q,(tier,item,q,balances[item],inventory(item))
            assert not s.query("select run_id from character_stage_clear where character_id=? and stage_id=?",(small.cid,stage))
            runs[tier]={'floors':len(counts),'kills_per_floor':counts,'terminal_score':wire_score,'configured_terminal_items':expected}
            big.g.send(0x943F);big.g.until(0x2B67);big.go_town()
        out.update(tower_floors_per_tier=20,tower_floors_cleared=60,tiers=runs,final_settlement_opcode='0xBA2A',
                   one_persistent_clear_and_reward_receipt_per_tier=True,server_template_stage_and_sector_verified=True)
        return out
    finally:
        for r in roles:r.close()

def main():
    import argparse
    from local_qa import LocalServer
    p=argparse.ArgumentParser(description=__doc__)
    for k in ('jar','db','resource-root','work-dir'):p.add_argument('--'+k,required=True,type=Path)
    args=p.parse_args();work=args.work_dir.resolve()
    if work.exists():raise FileExistsError('use a fresh QA output directory')
    work.mkdir(parents=True);out=matrix(args.jar,args.resource_root,work/'formula')
    with LocalServer(args.jar,args.db,args.resource_root,work/'server') as s:out.update(gameplay(s))
    s.verify_log();out['zero_server_errors']=True
    (work/'p3-skill-tower.json').write_text(json.dumps(out,indent=2)+'\n',encoding='utf8');print(json.dumps(out))
if __name__=='__main__':main()

