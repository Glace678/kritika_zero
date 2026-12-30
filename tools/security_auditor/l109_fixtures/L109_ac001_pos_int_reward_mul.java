// Synthetic L109 fixture: AC-001 positive (32-bit unchecked reward multiplication and addition)
public final class L109_ac001_pos_int_reward_mul {
  public int claimFloorReward(int floor) {
    if (floor <= 0) {
      return 0;
    }
    int gold = 100 * floor;
    int shards = 2 + floor;
    return gold + shards;
  }
}
