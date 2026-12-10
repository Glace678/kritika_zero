"""Static coverage inventory of the private local emulator, not a native-compatibility certification.
Reads only versioned Java/TSV/XML definitions. No binaries, network endpoints, player records or payload captures."""
import argparse,collections,csv,io,json,re,xml.etree.ElementTree as ET
from pathlib import Path
SRC=Path(__file__).resolve().parents[1]/'src/main'
J=SRC/'java/org/jfzr/protocol';R=SRC/'resources'
def rows(path):
 for line in path.read_text().splitlines():
  if line and not line.startswith('#'):yield line.split('\t')
def emit(path,header,items):
 with path.open('w',encoding='utf-8',newline='') as f:
  w=csv.writer(f,delimiter='\t',lineterminator='\n');w.writerow(header);w.writerows(items)
def generate(dest):
 dest=Path(dest);dest.mkdir(parents=True,exist_ok=True)
 sched=list(rows(R/'server_frame_schedule.tsv'));assert len({r[0] for r in sched})==len(sched)
 scalar=collections.defaultdict(list)
 for r in rows(R/'native_scalar_schema.tsv'):scalar[int(r[0])].append(r)
 struct={int(p.get('opcode')):p for p in ET.parse(R/'native_structured_schema.xml').getroot().findall('protocol')}
 source=(J/'ServerFrameCatalog.java').read_text();focus=source[source.index('private Packet packet('):source.index('public Packet equipment(')]
 business=focus.split('else if (!NativeScalarCodec.supports')[0]
 explicit={int(n) for n in re.findall(r'\bvar2\s*==\s*([0-9]+)',business)}
 suppressed=set()
 for h in re.finditer(r'if\s*\((var2\s*==[^{}]+?)\)\s*\{\s*return null;',business):
  suppressed.update(map(int,re.findall(r'\bvar2\s*==\s*([0-9]+)',h[1])))
 partial=(J/'RolePartialNativeCodec.java').read_text();partial=partial.split('OPCODES = Set.of(',1)[1].split(');',1)[0]
 role=set(map(int,re.findall(r'\d+',partial)))
 role_src=(J/'RoleBusinessFrames.java').read_text().split('boolean supports(',1)[1].split('}',1)[0]
 role.update(map(int,re.findall(r'\d+',role_src.split('Set.of(',1)[1].split(')',1)[0])))
 audit=Path(__file__).resolve().parents[2]/'docs/local-catalog-audit'
 with (audit/'track4-policy.tsv').open(encoding='utf-8') as f:
  policy={int(x['opcode'],16):x for x in csv.DictReader(f,delimiter='\t')}
 with (audit/'native-receivers.json').open(encoding='utf-8') as f:
  evidence={int(x['opcode'],16):x for x in json.load(f)['packets'] if x['schedule_positions']}
 assert set(policy)==set(evidence) and len(policy)==61
 for op,v in evidence.items():
  assert v['callback_registrations'] and not v['unresolved_registrations']
  assert any(x['wire_identity']['native_opcode']==v['opcode'] for x in v['vtable_io'])
 omit=set(int(h,16) for h in re.search(r'TRACK4_OMIT = java.util.Set.of\((.*?)\);',source,re.S)[1].replace(' ','').replace('\n','').split(','))
 assert omit=={o for o,v in policy.items() if v['policy']=='suppress-schedule'}
 out=[];counts=collections.Counter()
 for ref,opcode,native in sched:
  op=int(opcode);sc=scalar.get(op,[]);st=struct.get(op)
  if sc:assert all(v[1]==native for v in sc)
  if st is not None:assert st.get('nativeClass')==native
  note='per-field native behavior not certified by this inventory'
  if op in policy:
   audited=evidence[op];assert int(ref) in audited['schedule_positions'] and audited['native_class']==native
   kind='Track 4 '+policy[op]['policy']
   note=policy[op]['reason']+'; reader '+audited['vtable_io'][0]['reader']+'; receiver '+audited['callback_registrations'][0]['handler']+' (see all registrations in native-receivers.json)'
  elif op in suppressed:kind='explicitly suppressed in catalog (dedicated gameplay sender may exist)'
  elif op in explicit:kind='explicit business or compatibility branch'
  elif op in role:kind='conditional selected-role snapshot; otherwise follow schema fallback'
  elif sc:kind='scalar shape; values require business review'
  elif st is not None:kind='structured absent-state shape; values require business review'
  elif op==7641 and native.endswith('::StageSystem::CreatePlayer') and any('new Packet(7641,' in p.read_text(encoding='utf-8') for p in (SRC/'java/org/jfzr/handler').rglob('*.java')):kind='dedicated actor-appearance sender outside the catalog'
  else:kind='not classified; requires manual review'
  counts[kind]+=1
  # Writer/reader presence in source metadata is NOT an independent disassembly/round-trip claim.
  out.append((ref,'0x%04X'%op,native,kind,len(sc),len(st.findall('field')) if st is not None else 0,
              'present' if any(len(v)>5 and v[5] for v in sc) or st is not None and st.get('writer') else 'unrecorded',
              'present' if any(len(v)>6 and v[6] for v in sc) or st is not None and st.get('reader') else 'unrecorded',
              note))
 emit(dest/'scheduled-frames.tsv',('reference','opcode','declared_class','catalog_route','scalar_field_rows','structured_top_fields','writer_metadata','reader_metadata','scope'),out)
 script=(J/'ClientUplinkTable.java').read_text()
 ups=re.findall(r'\bput\(\s*(\d+)\s*,\s*([01])\s*,\s*"([^"]+)"',script)
 assert ups and len(ups)==len({v[0] for v in ups})
 emit(dest/'registered-uplinks.tsv',('opcode','table_disposition','declared_name','scope'),[('0x%04X'%int(o),'record' if c=='0' else 'reply',n,'other dedicated dispatch may exist; not a full in-game trace') for o,c,n in ups])
 result={'scheduled_rows':len(sched),'unique_scheduled_opcodes':len({v[1] for v in sched}),'route_counts':dict(counts),'registered_uplink_rows':len(ups),'independent_native_field_certification':False,'track4_effect_policy_positions':sum(len(v['schedule_positions']) for v in evidence.values()),'track4_unique_verified_receivers':len(evidence),'track4_verified_native_opcode_initializers':len(evidence),'track4_callback_registration_sites':sum(len(v['callback_registrations']) for v in evidence.values()),'unresolved_secondary_registrations':sum(v['unresolved_registrations'] for v in evidence.values())}
 (dest/'summary.json').write_text(json.dumps(result,indent=2)+'\n');print(json.dumps(result))
if __name__=='__main__':
 a=argparse.ArgumentParser(description=__doc__);a.add_argument('--output-dir',required=True);generate(a.parse_args().output_dir)
