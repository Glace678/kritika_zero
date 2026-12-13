package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Compact C2S field dictionary transcribed from the owner's tier2 v2 layouts.
 * Counts are bounded before allocation; typed containers follow Phase8EconomyCodec.
 * I=int32, L=int64, H=uint16, B=flag, W=terminated wide, S=counted narrow.
 */
public final class Phase9Wire {
    private Phase9Wire() { }
    public record Shape(int opcode, String system, String name, String format, int response) { }
    private static final Map<Integer,Shape> INDEX = new LinkedHashMap<>();
    private static void add(int op,String system,String name,String format,int response) {
        if (INDEX.put(op,new Shape(op,system,name,format,response))!=null)
            throw new IllegalStateException("duplicate P9 opcode");
    }
    static {
        add(0x544F,"Collection","CardLevelUp","WI",0xEFE9);
        add(0xE292,"Collection","ChangeAppearance","B",0x7E74);
        add(0x70F6,"Collection","CheckAppearanceChangeSlotExpired","",0x3E7F);
        add(0x24FC,"Collection","CombineSoul","M",0xE795);
        add(0x1CDC,"Collection","DecisionAllCard","I",0xEBB3);
        add(0x9077,"Collection","DecisionCard","L",0x59CC);
        add(0xF3B8,"Collection","DisassembleAllCard","I",0x9E36);
        add(0x9510,"Collection","DisassembleCard","WI",0x7D12);
        add(0x3913,"Collection","DisassembleSoul","O",0xF340);
        add(0x2267,"Collection","EnhanceCrestItem","TW",0x6AE5);
        add(0x0BA8,"Collection","EnhanceSoul","L",0xE932);
        add(0x4C4B,"Collection","EquipSoul","L",0x1AD1);
        add(0xAA10,"Collection","GrowthCrest","WII",0x1AA4);
        add(0x70E6,"Collection","GrowthResetCrest","W",0xAD16);
        add(0x632F,"Collection","IdentifySoul","OB",0xF460);
        add(0x7151,"Collection","MakeCard","WI",0x1DF1);
        add(0xB7E4,"Collection","MakeCrestItem","WIWI",0x2F0B);
        add(0x135B,"Collection","MakeRandomCard","WI",0x9888);
        add(0x12A6,"Collection","MarkingItemCollection","WB",0x16D2);
        add(0xB5E2,"Collection","RedrawCard","L",0xC5C5);
        add(0xE9F1,"Collection","RegisterAppearanceChangeSlot","WI",0x73DA);
        add(0x31E4,"Collection","RegisterAppearanceChangeSlotByUseItem","I",0xE5EA);
        add(0xE990,"Collection","RegisterItemCollection","WWWWII",0x39E2);
        add(0x38E8,"Collection","RequestNpcSummonCollectionReward","BW",0xCBDD);
        add(0x9D6A,"Collection","UnequipSoul","L",0x1460);
        add(0x9631,"Collection","UseAppearanceChangeItem","I",0xC085);
        add(0x4FBB,"Collection","UseCardItem","II",0x6FF0);
        add(0x5B01,"Collection","UseCrestItem","I",0x7B99);
        add(0x4496,"Collection","UseSoulStone","II",0xD47C);
        add(0x402B,"Fishing","CancelFishing","",0x4F35);
        add(0xCB98,"Fishing","CancelPrepareFishing","",0x5D21);
        add(0x1893,"Fishing","CatchingFish","",0x92AD);
        add(0x5A69,"Fishing","PrepareFishing","",0x99D6);
        add(0x3C1B,"Fishing","StartFishing","XIB",0x7899);
        add(0xD652,"Force","ActiveCube","IIB",0x1306);
        add(0x1192,"Force","ChangeForce","II",0xE3FD);
        add(0x389B,"Force","EnhanceTolerance","I",0xAE3A);
        add(0xE6AA,"Force","SaveForce","I",0x0000);
        add(0x1259,"Force","UnlockForce","I",0xA342);
        add(0x3356,"Market","BuyProduct","LH",0x5380);
        add(0x7373,"Market","RegisterProduct","SIILII",0x2887);
        add(0xB1CA,"Market","RequestBuyProductInfo","I",0x2FAA);
        add(0x3894,"Market","RequestMyProductList","",0x930F);
        add(0x5D37,"Market","RequestProductInfo","II",0x6D87);
        add(0x4498,"Market","RequestProductList","IISIIIIISIAB",0x004F);
        add(0x9E6C,"Market","UnregisterProduct","L",0xE8AD);
        add(0x54C1,"Petition","CompletePetExplore","IP",0x9FD5);
        add(0xDF8A,"Petition","DeletePetStorage","LB",0x911E);
        add(0xCCEF,"Petition","ExplorePet","IIB",0x9FD5);
        add(0xC50F,"Petition","RequestSendPetition","WWI",0x48CE);
        add(0xFCA0,"Plant","GetCollectionReward","I",0xBBD2);
        add(0xB4D4,"Plant","GiveFood","FI",0xAC03);
        add(0x4C03,"Plant","RecieveReward","I",0x044B);
        add(0xC84E,"Plant","Remove","I",0x4D7B);
        add(0xF077,"Plant","Revive","III",0xB928);
        add(0x848B,"Plant","SummonObject","W",0x9EDB);
        add(0x0C24,"Plant","UnsummonObject","I",0x4D7B);
    }
    public static Collection<Shape> shapes(){ return List.copyOf(INDEX.values()); }
    public static boolean supports(int op){ return INDEX.containsKey(op); }
    public record Trace(int tab,int slot,int count) { }
    public record Request(Shape shape,List<Object> fields) {
        public int i(int n){return (Integer)fields.get(n);}
        public long oid(int n){return (Long)fields.get(n);}
        public String text(int n){return (String)fields.get(n);}
        @SuppressWarnings("unchecked")
        public <T> List<T> list(int n){return (List<T>)fields.get(n);}
        @SuppressWarnings("unchecked")
        public <K,V> Map<K,V> map(int n){return (Map<K,V>)fields.get(n);}
    }
    private static void valid(boolean b) {
        if(!b) throw new IllegalArgumentException("invalid Tier2 wire field");
    }
    public static Request decode(Packet packet) {
        return parse(packet.opcode(),NativeRequestEnvelope.payload(packet,0,16384));
    }
    public static Request parse(int op,byte[] bytes) {
        Shape shape=INDEX.get(op);
        valid(shape!=null && bytes.length<=16384);
        var r=new PacketReader(bytes);
        var fields=new ArrayList<Object>();
        try {
            for(char c:shape.format.toCharArray()) {
                switch(c) {
                    case 'I' -> fields.add((int)r.u32());
                    case 'L' -> fields.add(r.u64());
                    case 'H' -> fields.add(r.u16());
                    case 'B' -> { int b=r.u8();valid(b<=1);fields.add(b); }
                    case 'W' -> fields.add(QuestCodec.readString(r));
                    case 'S' -> {
                        int n=r.u16();valid(n<=1024 && n<=r.remaining());
                        var s=new String(r.bytes(n),StandardCharsets.UTF_8);
                        valid(s.indexOf(0)<0 && !s.contains("\ufffd"));fields.add(s);
                    }
                    default -> fields.add(container(r,c));
                }
            }
        } catch(IndexOutOfBoundsException e){throw new IllegalArgumentException("truncated Tier2 packet",e);}
        valid(r.remaining()==0);
        return new Request(shape,List.copyOf(fields));
    }
    private static String tag(char c) {
        return switch(c) {
            case 'O','M' -> "OidSouls";
            case 'T' -> "TraceInfos";
            case 'F' -> "FoodItemInfos";
            case 'A' -> "OptionList";
            case 'P' -> "Slots";
            case 'X' -> "BaitSlotIndex";
            default -> throw new IllegalArgumentException();
        };
    }
    private static int containerType(char c){
        return "MAP".indexOf(c)>=0?Phase8EconomyCodec.MAP_TAG:Phase8EconomyCodec.ARRAY_TAG;
    }
    private static String traceType(char c) {
        return "Apple::Protocol::ToServer::"+(c=='T'?"CollectionSystem::EnhanceCrestItem::TraceInfo":
                "PlantSystem::GiveFood::FoodItemInfo");
    }
    private static int count(PacketReader r,String name,int type) {
        valid(r.u16()==OpcodeHash.hash16(name) && r.u16()==type);
        long n=r.u32();valid(n<=64);return (int)n;
    }
    private static List<Long> ids(PacketReader r,int n) {
        var set=new LinkedHashSet<Long>();
        for(int i=0;i<n;i++){long v=r.u64();valid(v>0 && set.add(v));}
        return List.copyOf(set);
    }
    private static Object container(PacketReader r,char c) {
        int n=count(r,tag(c),containerType(c));
        if(c=='O')return ids(r,n);
        if(c=='X'){
            var slots=new LinkedHashSet<Integer>();
            for(int i=0;i<n;i++){int s=(int)r.u32();valid(s>=0 && slots.add(s));}
            return List.copyOf(slots);
        }
        if(c=='F'||c=='T'){
            var items=new ArrayList<Trace>();
            for(int i=0;i<n;i++){
                valid(r.u16()==OpcodeHash.hash16("item_"+i) && r.u16()==OpcodeHash.hash16(traceType(c)));
                var t=new Trace((int)r.u32(),(int)r.u32(),(int)r.u32());
                valid(t.tab>=0 && t.slot>=0 && t.count>0 && t.count<=9999);
                items.add(t);
            }
            return List.copyOf(items);
        }
        var map=new LinkedHashMap<Object,Object>();
        for(int i=0;i<n;i++){
            if(c=='A'){
                String k=QuestCodec.readString(r);float v=Float.intBitsToFloat((int)r.u32());
                valid(Float.isFinite(v) && map.put(k,v)==null);
            } else {
                int k=(int)r.u32();Object value=c=='P'?(int)r.u32():
                        ids(r,count(r,"item_second_"+i,Phase8EconomyCodec.ARRAY_TAG));
                valid(map.put(k,value)==null);
            }
        }
        return Collections.unmodifiableMap(map);
    }
    public static PacketWriter wide(PacketWriter out,String s){
        valid(s.length()<512 && s.indexOf(0)<0);
        return out.u16(s.length()+1).bytes(s.getBytes(StandardCharsets.UTF_16LE)).u16(0);
    }
    public static byte[] encode(Request req) {
        var w=new PacketWriter();int i=0;
        for(char c:req.shape.format.toCharArray()){
            switch(c){
                case 'I' -> w.u32(req.i(i));
                case 'H' -> w.u16(req.i(i));
                case 'B' -> w.u8(req.i(i));
                case 'L' -> w.u64(req.oid(i));
                case 'W' -> wide(w,req.text(i));
                case 'S' -> w.lenPrefixedUtf8(req.text(i));
                default -> writeContainer(w,c,req,i);
            }
            i++;
        }
        byte[] buf=w.toByteArray();
        valid(parse(req.shape.opcode,buf).equals(req));
        return buf;
    }
    private static void writeContainer(PacketWriter w,char c,Request req,int i) {
        w.fieldTag(tag(c)).u16(containerType(c));
        if("MAP".indexOf(c)>=0){
            var pairs=req.map(i);w.u32(pairs.size());int index=0;
            for(var e:pairs.entrySet()){
                if(c=='A'){wide(w,(String)e.getKey()).f32((Float)e.getValue());continue;}
                w.u32((Integer)e.getKey());
                if(c=='P')w.u32((Integer)e.getValue());
                else{
                    List<?> v=(List<?>)e.getValue();
                    w.fieldTag("item_second_"+index++).u16(Phase8EconomyCodec.ARRAY_TAG).u32(v.size());
                    for(Object id:v)w.u64((Long)id);
                }
            }
        } else {
            var list=req.list(i);w.u32(list.size());int j=0;
            for(Object obj:list){
                if(c=='X')w.u32((Integer)obj);
                else if(c=='O')w.u64((Long)obj);
                else {
                    Trace t=(Trace)obj;
                    w.fieldTag("item_"+j++).fieldTag(traceType(c)).u32(t.tab).u32(t.slot).u32(t.count);
                }
            }
        }
    }
}
