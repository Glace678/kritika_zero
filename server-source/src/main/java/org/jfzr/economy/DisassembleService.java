package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;

/** Executes an all-or-nothing command for the authenticated role. ID and recipe never come from a client. */
public final class DisassembleService {
    public record Slot(int tab,int index) {}
    public record Result(long wallet,int fee,List<Slot> removed,List<FeatureDb.InventoryChange> grants){}
    private static final Pattern RANGE=Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
    private record Input(long id,String key,int fee,Slot slot){}
    private final Database db;
    private final SalvageFormulas formulas;
    private final RandomGenerator rng;
    public DisassembleService(Database db,SalvageFormulas formulas,RandomGenerator rng){this.db=db;this.formulas=formulas;this.rng=rng;}
    public Result execute(long owner,List<Slot> selection)throws Exception{
        if(owner<=0||selection==null||selection.isEmpty()||selection.size()>32)throw new IllegalArgumentException("Invalid salvage selection");
        List<Slot> slots=List.copyOf(selection);
        if(new HashSet<>(slots).size()!=slots.size())throw new IllegalArgumentException("Duplicate salvage slot");
        return EconomyTransaction.write(db,c->{
            List<Input> inputs=new ArrayList<>();Map<String,Integer> rewards=new LinkedHashMap<>();int fee=0;
            for(Slot slot:slots){
                if(slot.tab()<0||slot.index()<0)throw new IllegalArgumentException("Invalid bag slot");
                var input=read(c,owner,slot);fee=Math.addExact(fee,input.fee);inputs.add(input);
                try(var q=c.prepareStatement("""
                    SELECT o.ItemId,o.QuantityRange FROM ItemDisassemblyInfo i JOIN DisassemblyOutput o
                       ON CAST(o._parent_row_id AS INTEGER)=i.row_id AND o._parent_table='ItemDisassemblyInfo'
                    WHERE i.Id=? ORDER BY CAST(o._ordinal AS INTEGER),o.row_id""")){
                    q.setString(1,input.key);try(var r=q.executeQuery()){int n=0;while(r.next()){
                        var range=RANGE.matcher(r.getString(2));if(!range.matches())throw new IllegalArgumentException("Unrecognized salvage quantity");
                        int lo=Integer.parseInt(range.group(1)),hi=Integer.parseInt(range.group(2));
                        if(lo<0||hi<lo||hi>10000)throw new IllegalArgumentException("Invalid salvage range");
                        int qty=lo==hi?lo:rng.nextInt(lo,hi+1);if(qty>0)rewards.merge(r.getString(1),qty,Math::addExact);n++;
                    }if(n==0)throw new IllegalArgumentException("Unmapped salvage recipe");}
                }
            }
            if(db.solo().enabled())rewards.merge("Event_Bind_EnhanceStone",slots.size(),Math::addExact);
            long wallet=EconomyTransaction.gold(c,owner,-(long)fee);
            for(Input i:inputs){
                if(EconomyTransaction.change(c,"DELETE FROM character_inventory WHERE id=? AND character_id=? AND equipped=0 AND stack_count=1 AND NOT EXISTS(SELECT 1 FROM character_equipment e WHERE e.instance_id=character_inventory.id)",i.id,owner)!=1)throw new IllegalArgumentException("Item no longer in bag");
                EconomyTransaction.change(c,"DELETE FROM equipment_instance_status WHERE instance_id=?",i.id);
                EconomyTransaction.change(c,"DELETE FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?",i.id,owner);
            }
            List<FeatureDb.InventoryChange> grants=new ArrayList<>();for(var r:rewards.entrySet())grants.addAll(RewardInventory.give(c,owner,r.getKey(),r.getValue()));
            return new Result(wallet,fee,slots,List.copyOf(grants));
        });
    }
    private Input read(Connection c,long owner,Slot slot)throws SQLException{
        try(var q=c.prepareStatement("""
            SELECT v.id,v.item_id,i.ItemLevel,i.Grade,i.InventoryTab,i.EquipInfo_EquipPart,i.Disassemblable
            FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
            WHERE v.character_id=? AND v.equipped=0 AND v.stack_count=1 AND v.tab=? AND v.slot_index=?""")){
            q.setLong(1,owner);q.setInt(2,slot.tab);q.setInt(3,slot.index);try(var r=q.executeQuery()){
                if(!r.next()||!"true".equalsIgnoreCase(r.getString(7))||!"EQUIPMENT_TAB".equals(r.getString(5))||r.getString(6)==null||r.getString(6).isBlank())throw new IllegalArgumentException("Not an eligible bag equipment");
                if(org.jfzr.feature.p5.P5FeatureService.isItemLocked(c,owner,r.getLong(1)))throw new IllegalArgumentException("Locked item cannot be disassembled");
                var v=formulas.quote(r.getString(2),r.getInt(3),r.getString(4),r.getString(5),r.getString(6),rng);
                var in=new Input(r.getLong(1),v.outputKey(),v.fee(),slot);if(r.next())throw new IllegalArgumentException("Ambiguous occupied slot");return in;
            }
        }
    }
}
