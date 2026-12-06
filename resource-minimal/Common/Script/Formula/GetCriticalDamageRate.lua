
function GetCriticalDamageRate(attacker, defender)

	local criticalDamageRate = attacker:GetFloat("CriticalDamageRate");
	
	local attackerType = attacker:GetObjectType();
	local defenderType = defender:GetObjectType();
	local attackerTeam = attacker:GetTeam();

	if attackerType == "PLAYER" or attackerTeam == "PLAYER" or attackerTeam == "BLUE" or attackerTeam == "RED" then
		-- 공격자가 플레이어, 플레이어 팀 일 때
	
		if defenderType == "PLAYER" then
			-- 방어자가 플레이어 일 때. PVP 상태
			-- 기본치를  1.2 배로 보정
			criticalDamageRate = 1.2;
			-- 크리티컬 대미지 증가 옵션은 일반 스테이지의 1/3 로 보정된다. 
			-- 그 외의 상급몬스터, 보스몬스터 옵션은 일단 적용시키지 않는다. 
			-- 차후 반응에 따라서 각각 1/9 씩으로 전부 적용하는 것도 방법일 듯 하다. 
			local criticalDamageRatePlusToMonster = attacker:GetFloat("CriticalDamageRatePlusToMonster") / 3;
			criticalDamageRate = criticalDamageRate + criticalDamageRatePlusToMonster;
		else
			-- 방어자가 몬스터 일 때
			local rank = defender:GetRank();
			
			-- 출혈 상태의 적을 공격했을 때 크리 피해증가
			if defender:HasBuff("Bleed") == true or defender:HasBuff("OverBleed") == true then
			    criticalDamageRate = criticalDamageRate + attacker:GetFloat("CriticalDamageRatePlusToBleedMonster");
			end
			-- 출혈 상태의 적을 귀영베기 패시브 액션을 배웠을 때 출혈 중첩당 크리 피해 1% 증가.
			-- 과다출혈에 대한 구현부분은 버프 레벨로 몇중첩의 출혈효과를 내는가로 구현했음
			if attacker:HasStatus("WolfClaw_Critical") == true and attacker:GetString("WolfClaw_Critical") == "true" then
			    if defender:HasBuff("Bleed") == true or defender:HasBuff("OverBleed") == true then
					if defender:HasBuff("OverBleed") == true then
						local bleedDuplicationCount = defender:GetBuffLevel("OverBleed")
					else
						local bleedDuplicationCount = defender:GetActiveBuffDuplicationCount("Bleed")
					end
                    criticalDamageRate = criticalDamageRate + criticalDamageRate * bleedDuplicationCount * 0.01;
                end
			end
			
			-- 일반적으로 몬스터에게 크리 피해 올리는 옵션 적용
			criticalDamageRate = criticalDamageRate + attacker:GetFloat("CriticalDamageRatePlusToMonster");
			
			if rank == "ELITE" or rank == "NAMED" or rank == "CHAMPION" then
				-- 방어자가 상급 몬스터 일 때, 상급 몬스터에게만 크리 피해 올리는 옵션 적용
				criticalDamageRate = criticalDamageRate + attacker:GetFloat("CriticalDamageRatePlusToSuperiorMonster");
			elseif rank == "BOSS" then
				-- 방어자가 보스 일 때, 보스 몬스터에게만 크리 피해 올리는 옵션 적용
				criticalDamageRate = criticalDamageRate + attacker:GetFloat("CriticalDamageRatePlusToBossMonster");
			end
		
		end
	
	else
		-- 공격자가 몬스터 일 때		
		if defenderType == "PLAYER" then
			-- 방어자가 플레이어 일 때, 몬스터의 크리티컬 데미지율을 줄여주는 옵션 적용
			-- PVP 에서도 일단 그대로 적용
			criticalDamageRate = criticalDamageRate - defender:GetFloat("CriticalDamageRateMinusFromMonster");
			
		else
			-- 방어자가 몬스터 일 때. 몬스터가 몬스터 때릴 때인데.. 아무 처리 안해줌
			
		end
	
	end
	
	-- 안전장치
	if criticalDamageRate < 1 then
		criticalDamageRate = 1;
	elseif criticalDamageRate > 25 then
		criticalDamageRate = 25;
	end
	
	
	return criticalDamageRate;
end




