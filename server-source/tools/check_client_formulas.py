"""Run the actual supplied independent client Lua and Java implementations; no Python reimplementation."""
import ctypes as C, ctypes.util, hashlib, os, shutil, subprocess, tempfile
from pathlib import Path
from gameplay_e2e import ROOT,find_java
def verify(jar,overlay):
    root=Path(overlay)/'Resource/Common/Script/Formula'
    lib=C.CDLL(ctypes.util.find_library('lua5.4') or 'liblua5.4.so.0')
    Lptr=C.c_void_p
    def sig(n,rt,*a):f=getattr(lib,n);f.restype=rt;f.argtypes=[*a];return f
    new=sig('luaL_newstate',Lptr);openlibs=sig('luaL_openlibs',None,Lptr);close=sig('lua_close',None,Lptr)
    load=sig('luaL_loadbufferx',C.c_int,Lptr,C.c_char_p,C.c_size_t,C.c_char_p,C.c_char_p)
    call=sig('lua_pcallk',C.c_int,Lptr,C.c_int,C.c_int,C.c_int,C.c_ssize_t,Lptr)
    tostr=sig('lua_tolstring',Lptr,Lptr,C.c_int,C.POINTER(C.c_size_t))
    code=b'io=nil; os=nil; debug=nil; package=nil; require=nil; loadfile=nil; dofile=nil;\n'
    for file in ('Enhance.lua','GetPrice.lua'):code+=(root/file).read_bytes()+b'\n'
    code+=b"""local out={}
for lv=1,150 do for e=0,20 do out[#out+1]=GetEnhanceFee({GetLevel=function()return lv end,GetEnhanceLevel=function()return e end}) end end
for miss=0,10 do for e=0,20 do out[#out+1]=SoloEnhanceChanceBasisPoints(e,miss) end end
for lv=1,150 do for _,g in ipairs({'LOW','MIDDLE','HIGH','RARE','RARE1','RARE2','RARE3','LEGENDARY','MYTH','HEAVEN','HiGH','Low'}) do for _,c in ipairs({'COMMON','CONSUME','MATERIAL','EQUIPMENT','WEAPON','ARMOR','ACCESSORY','UNKNOWN'}) do out[#out+1]=GetSellPrice(lv,g,c) end end end
return table.concat(out,'\\n')..'\\n'"""
    L=new();assert L
    try:
        openlibs(L)
        rc=load(L,code,len(code),b'@owned-solo-formulas',b't')
        if not rc: rc=call(L,0,1,0,0,None)
        sz=C.c_size_t(); ptr=tostr(L,-1,C.byref(sz));data=C.string_at(ptr,sz.value) if ptr else b''
        if rc:raise RuntimeError('Local Lua formula evaluation failed: '+data[:160].decode(errors='replace'))
    finally: close(L)
    with tempfile.TemporaryDirectory() as tmp:
        src=str(ROOT/'src/test/java/BalanceVectors.java'); java=find_java()
        if (javac:=shutil.which('javac')): cmd=[javac,'--release','21','-cp',str(jar),'-d',tmp,src]
        else:cmd=[java,'-jar',os.environ['ECJ_JAR'],'-21','-cp',str(jar),'-d',tmp,src]
        subprocess.run(cmd,check=True,capture_output=True)
        expected=subprocess.check_output([java,'-cp',os.pathsep.join([str(jar),tmp]),'BalanceVectors']).replace(b'\r\n',b'\n')
    if not expected==data:raise AssertionError('Live client formula values differ from the server')
    return {'vectors':len(expected.splitlines()),'sha256':hashlib.sha256(data).hexdigest()}
