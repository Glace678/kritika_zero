function GetBackAttackDamageRate(attacker, defender)
	local attackerType = attacker:GetObjectType();
	local defenderType = defender:GetObjectType();	
    local backAtkDmgRate = attacker:GetFloat("BackAtkDmgRate");
	
	-- PVP 에서는 1.2배로 고정
	if attackerType == "PLAYER" and defenderType == "PLAYER" then
		backAtkDmgRate = 1.2;
	end
	
	return backAtkDmgRate;
end