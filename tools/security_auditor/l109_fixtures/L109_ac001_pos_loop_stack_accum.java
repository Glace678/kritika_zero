// Synthetic L109 fixture: AC-001 positive (unchecked loop stack accumulation)
import java.util.List;

public final class L109_ac001_pos_loop_stack_accum {
  record DropEntry(long dropId, int itemCount) {}

  public int collectDrops(List<DropEntry> drops) {
    int total = 0;
    for (DropEntry entry : drops) {
      if (entry != null && entry.itemCount() > 0) {
        total += entry.itemCount();
      }
    }
    return total;
  }
}
