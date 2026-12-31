public class L109Ac003Neg01ServerRecalc {
    public void onAttack(CombatTarget target, AttackRequest req, int serverAtk) {
        int serverDamage = calculateDamage(serverAtk, target.getDefense());
        int safeDmg = Math.min(serverDamage, 5000);
        target.applyDamage(safeDmg);
    }
}
