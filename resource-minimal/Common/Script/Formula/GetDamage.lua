function GetDamageFloatingByHitRating(attacker, damage)
	-- 명중수치에 따라 최소데미지 폭이 변경되도록 수정함
	local internalRandom = attacker:InternalRandom();
	local hitRating = attacker:GetFloat( "HitRating" );
	local floatingRange = attacker:GetFloat( "DamageFloatingRange" );
	
	-- 기본 보정치를 70%이상으로 잡고, 명중이 올라감에 따라 이를 보정해줌. 최고치는 0.95. 최소는 0.1
	local minDamageRate = 0.7 + ( hitRating * 0.0002 ) - floatingRange	
	if minDamageRate > 0.95 then minDamageRate = 0.95 
	elseif 0.1 > minDamageRate then minDamageRate = 0.1 end
	
	local mindamage = damage * minDamageRate
	
	damage = mindamage + ( damage  - mindamage ) * internalRandom

	return damage
end

function RequiredValuePatternArmor_Restructure(armor, level)
	local levelBaseArmor = RequiredArmorList[level]
	local denominator = armor + levelBaseArmor
	local reduceRate = 0
	if denominator > 0 then
		reduceRate = 1 - levelBaseArmor / denominator
	end
	
	return reduceRate;
end

function RequiredValuePatternArmor(armor, level)
	return RequiredValuePatternCalculate(armor, level, RequiredArmorList, Armor_BaseProbability, Armor_DeltaPerValueDiff, Armor_Min, Armor_Max);
end

function RequiredValuePatternArmorOnPvp(armor, level)
    return RequiredValuePatternCalculate(armor, level, RequiredArmorList, Armor_BaseProbability, Armor_DeltaPerValueDiff / 20, Armor_Min, Armor_Max);
end

function GetActorTeamType( actor )
	if actor:GetObjectType() == "NPC" then
		if actor:IsRequestFromPlayer() == false then
			return "NPC";
		end
	end
	return "PLAYER";
end

function IsPlayerOrNpc( objectType )
	if objectType == "PLAYER" or objectType == "NPC" then
		return true;
	end
	return false;
end

function GetDamage( attacker, attackerMaster, defender, floatTable, hitType, booleanTable, projectileInfo, attackPowerRate, attributesTable )
	if attacker:IsNil() == true or defender:IsNil() == true or projectileInfo:IsNil() == true then
		InfoOut( "parameter Pointer is null" );
		return 0;
	end
	
	local attackerType = attacker:GetObjectType();
	local defenderType = defender:GetObjectType();
	
	local newDamageFomula = false
	if attacker:HasStatus("IsDoomDesert") and attacker:GetInt("IsDoomDesert") ~= 0 then
		newDamageFomula = true		
	elseif defender:HasStatus("IsDoomDesert") and defender:GetInt("IsDoomDesert") ~= 0 then
		newDamageFomula = true
	end
	
	if IsPlayerOrNpc( attackerType ) == false or IsPlayerOrNpc( defenderType ) == false then
		return 0;
	end
	
	local attackerTeamType = GetActorTeamType( attacker );
	local defenderTeamType = GetActorTeamType( defender );
	
	-- 1. Defender가 부서지는 오브젝트일 경우
	if defender:GetRace() == "Destructibleobject" then
		local classType = attacker:GetClassType();
		if classType == "WARRIOR" or classType == "GIGONGSA" or classType == "GLADIBERSERKER" or classType == "DOOMBLADE" then
			return 2;
		elseif classType == "MAGICGUNNER" or classType == "ICEMAGICIAN" or classType == "ARCHITECT" or classType == "DARKSTALKER" then
			return 2;
		else
			return 1;
		end
	end
	
	-- 1-1. 고정 데미지가 설정된 경우( Sdb::ProjectileInfo::FixedDamage 값 )
	if projectileInfo:GetFixedDamage() >= 0 then
		return projectileInfo:GetFixedDamage();
	end
	
	-- 2. 레벨에 따른 데미지 계산
	local attackPower = attacker:GetValidAttackPower();
	local tierAttackPower = attacker:GetTierAttackPower();
	local attackerLevel = attacker:GetLevel( true );
	local defenderLevel = defender:GetLevel( false );
	
	if defenderType == "NPC" then
		local fixedAttackPower = defender:GetFixedAttackPower();
		if fixedAttackPower > 0 then
			if defender:GetString( "DefenceState" ) == "GUARD" then
				InfoOut("%^&* _ DefenceState OKOK!!");
				return math.floor( attackPowerRate );
			else
				InfoOut("%^&* _ DefenceState NONO!!");
				return math.floor( attackPowerRate * fixedAttackPower );
			end
		end
	end
	
	local damageReduceRate = 0;
	if booleanTable[ "isPvp" ] == true then
		damageReduceRate = RequiredValuePatternArmorOnPvp( defender:GetValidArmor(), defenderLevel );
	elseif newDamageFomula == true then
		damageReduceRate = RequiredValuePatternArmor_Restructure( defender:GetValidArmor(), attackerLevel, RequiredArmorList )
	else
		damageReduceRate = RequiredValuePatternArmor( defender:GetValidArmor(), attackerLevel )
	end
	
	local adjustmentRate = GetAttackPowerAdjustmentRateByTierAttackPower();
	local totalAttackPower = attackPower + tierAttackPower * adjustmentRate;
	if booleanTable[ "isPvp" ] == true then

		pvpAttackPower = 10000;
		
		if attackPower <= pvpAttackPower then
			attackPower = pvpAttackPower;
		end
		
		attackPower = pvpAttackPower + (attackPower - pvpAttackPower) * 0.1;
	
		totalAttackPower = ( attackPower - attacker:GetBasicAttackPower() ) / 2.6 + attacker:GetBasicAttackPower() + tierAttackPower * adjustmentRate;

	end
	local averageTotalAttackPower = 1800;
	if booleanTable[ "isPvp" ] == true and totalAttackPower > averageTotalAttackPower then -- 1780 : 풋?치
		totalAttackPower = 352.37 * math.log( totalAttackPower ) - 841.21;
	end	
	
	local damage = ( 1 - damageReduceRate ) * attackPowerRate * totalAttackPower;
	damage = GetDamageFloatingByHitRating(attacker, damage)
	
-- Bleed Attack 처리
	if hasHitType( hitType, HIT_TYPE_BLEED_ATTACK ) then
		local bleedDuplicationCount = 0;
		-- 과다출혈에 대한 구현부분은 버프 레벨로 몇중첩의 출혈효과를 내는가로 구현했음
		if defender:HasBuff( "OverBleed" ) == true then
			bleedDuplicationCount = defender:GetBuffLevel( "OverBleed" );
		else
			bleedDuplicationCount = defender:GetActiveBuffDuplicationCount( "Bleed" );
		end
	
		-- BleedAtkDamageBonusRate 가 있다면 해당 배율로 아니라면 10%로 통일.
		local bleedingDamageBonus = 0;
		if projectileInfo:HasDefaultStatus( "BleedAtkDamageBonusRate" ) == true then
			bleedingDamageBonus = tonumber( projectileInfo:GetDefaultStatus( "BleedAtkDamageBonusRate" ) ) * bleedDuplicationCount;
		else
			bleedingDamageBonus = bleedDuplicationCount * 0.1;
		end
		
		damage = damage + damage * bleedingDamageBonus;
	end
	
	--Combine 데미지 계산 부분
	if projectileInfo:HasDefaultStatus("AmplificationDamageByBuff") == true then
		local AmplificationBuff = tostring(projectileInfo:GetDefaultStatus("AmplificationDamageByBuff"));
		if attacker:HasBuff(AmplificationBuff) == true then
			local combineCount = attacker:GetActiveBuffDuplicationCount(AmplificationBuff);
			local amplificationDamageAddRate = 0;
			local firstDamageAddRate = 0;
			local secendDamageAddRate = 0;
			local DamageAddRate = 0;
			if projectileInfo:HasDefaultStatus("AmplificationRate") == true then
				 DamageAddRate = tonumber(projectileInfo:GetDefaultStatus("AmplificationRate"));
			end
			if projectileInfo:HasDefaultStatus("FirstAmplificationRate") == true then
				firstDamageAddRate = tonumber(projectileInfo:GetDefaultStatus("FirstAmplificationRate"));
			end
			if projectileInfo:HasDefaultStatus("SecendAmplificationRate") == true then
				secendDamageAddRate = tonumber(projectileInfo:GetDefaultStatus("SecendAmplificationRate"));
			end
			if combineCount == 1 then
				amplificationDamageAddRate = firstDamageAddRate;
			elseif combineCount == 2 then
				amplificationDamageAddRate = firstDamageAddRate + secendDamageAddRate;
			else -- 3이상
				amplificationDamageAddRate = firstDamageAddRate + secendDamageAddRate + ( combineCount - 2 ) * DamageAddRate;
			end
			damage = damage + damage * amplificationDamageAddRate
		end
	end
		
	if booleanTable[ "isMyAttacker" ] == true then

		-- 마검사 저주를 레벨을 소모하는 공격일 경우 일정량의 대미지 증가
		-- CurseAtkDamageBonusRate를 통해 비율을 조정하며 저주 레벨에 따라 고정적인 증가값이 있다.
		if projectileInfo:HasDefaultStatus( "CurseAtk" ) == true then

			if projectileInfo:HasDefaultStatus( "CurseAtkDamageBonusRate" ) == true then
				local skillValue = 0;
				if defender:HasBuff( "DemonBlade_Curse_LV3" ) == true then
					skillValue = skillValue + 0.3;
				elseif defender:HasBuff( "DemonBlade_Curse_LV2" ) == true then
					skillValue = skillValue + 0.2;
				elseif defender:HasBuff( "DemonBlade_Curse_LV1" ) == true then
					skillValue = skillValue + 0.1;
				end
				
				if skillValue > 0 then -- 타겟이 저주에 걸려 있는 경우에만 추가데미지를 준다.
					local skillLevel = attacker:GetSkillLevel( "GammaBlade" );
					if skillLevel > 0 then
						skillValue = skillValue + ( skillLevel - 1 ) * 0.03;
					end
					
					local curseAtkDamageBonusRate = tonumber( projectileInfo:GetDefaultStatus( "CurseAtkDamageBonusRate" ) );
					curseAtkDamageBonusRate = curseAtkDamageBonusRate + skillValue;
					damage = damage + damage * curseAtkDamageBonusRate;
				end
			end
		end
	end

	-- 천랑주 신규 액티브 스킬 대미지 증가 부분, 통로는 마검사와 동일한 곳을 사용한다.
	if projectileInfo:HasDefaultStatus( "Zinogre_Charge" ) == true then
		if projectileInfo:GetDefaultStatus( "Zinogre_Charge" ) == "true" then
			local chargeAtkDamageBonusRate = 0;
			if attacker:HasBuff( "Buff_ZinogreForWolf" ) == true then
				local duplicationCount = attacker:GetActiveBuffDuplicationCount( "Buff_ZinogreForWolf" );
				chargeAtkDamageBonusRate = duplicationCount * 0.1;
			end
			damage = damage + damage * chargeAtkDamageBonusRate;
		end
	end

	-- pvp에서는 속강은 깔끔하게 제거 2.22버전에서 현재 속성강화레벨이 100을 뛰어넘으면서 데미지 뻥튀기가 심하다.
	if booleanTable[ "isPvp" ] == false then
		-- 원소 속성 저항력 처리
		local elementalAttributesStr = attributesTable[ "elementalAttributes" ];
		if elementalAttributesStr ~= nil and elementalAttributesStr ~= "" then
			local elementalAttributes = split(elementalAttributesStr, " ");
			local elementalAttributesCount = table.maxn(elementalAttributes);
			for index = 1, elementalAttributesCount do
				local elementalAttribute = elementalAttributes[index];
				local enchantLevel = 0;
				
				-- 1. 각 속성 추가 데미지
				if attackerTeamType == "PLAYER" then
					local elementalHash = "ElementalEnchant" .. elementalAttribute .. "Level";
					enchantLevel = attacker:GetInt( elementalHash ); -- 플레이어의 각 속성 강화 레벨을 받아옴. 1~15
				elseif attackerTeamType == "NPC" then
					enchantLevel = attacker:GetInt( "ElementalEnchantLevel" ); -- 몬스터는 등급별로 정해진 레벨이 있음
				end
				
				-- 원소 속성 1당 데미지 증가율 0.3%
				local bonusDamageRate = 0.003;
				if attacker:HasStatus( "ElementalEnchantDamageBonus" ) == true then
					-- 조경식실장님 : 최대치는 0.1로 해주세요.
					bonusDamageRate = math.min( attacker:GetFloat( "ElementalEnchantDamageBonus" ), 0.1 );
				end
				-- 2. 각 속성 저항력 적용
				local elementalAttributeResist = defender:GetInt( "Resist_" .. elementalAttribute );
				
				local elementalDamage = damage * ( enchantLevel - elementalAttributeResist ) * bonusDamageRate
				if elementalDamage < 0 then
					elementalDamage = 0;
				end
				
				damage = damage + elementalDamage

			end -- for, index
		end

		-- 2. 물리 속성 처리
		local physicalAttributesStr = attributesTable[ "physicalAttributes" ];
		if physicalAttributesStr ~= nil and physicalAttributesStr ~= "" then
			local physicalAttributes =  split(physicalAttributesStr, " ");
			local physicalAttributesCount = table.maxn(physicalAttributes);
			for index = 1, physicalAttributesCount do
				local physicalLevel = 0
				local physicalAttribute = physicalAttributes[index];
				-- SMASH / PIERCE / SLASH
				if defenderType == "NPC" then
					local physicalHash = "PhysicalEnchant" .. physicalAttribute .. "Level"
					-- 플레이어의 물리속성 수치값을 받아옴
					physicalLevel = attacker:GetInt( physicalHash )
				end

				-- 물리속성의 저항력 계산.
				local physicalAttributeResist = defender:GetInt( "Resist_" .. physicalAttribute );
				
				-- 물리속성 1당 데미지 증가율 3%
				local physicalAttributeDamageRate = 0.003
				
				physicalDamage = damage * (physicalLevel - physicalAttributeResist) * physicalAttributeDamageRate

				if physicalDamage < 0 then
					physicalDamage = 0
				end
				
				damage = damage + physicalDamage
			end -- for, index
		end
	end
	
	-- 데미지를 +-하는 경우가 있으니, 미리 데미지 보정을 한다
	damage = damage * DAMAGE_REVISION_RATE;
	
	if attackerTeamType == "PLAYER" then
		-- 공격자가 플레이어인 경우
		-- 일반적인 데미지 증가율 곱해주고...
		local damagePlusRate = attacker:GetFloat( "DamagePlusRate" );
		if booleanTable[ "isPvp" ] == true then
			damagePlusRate = damagePlusRate / 8.0;
		end
		damage = damage * ( 1 + damagePlusRate );
		
		if defenderTeamType == "PLAYER" then
			local damageMinusRate = defender:GetFloat( "DamageMinusRate" );
			local damageMinus = defender:GetInt64( "DamageMinus" );
			if booleanTable[ "isPvp" ] == true then
				damageMinusRate = damageMinusRate / 10.0;
			end
			-- 공격, 방어 모두 플레이어인 경우
			damage = damage * ( 1 - damageMinusRate );
			
			-- % 계산을 먼저하고 +-를 해준다
			-- 일반적인 데미지 감소
			damage = damage - damageMinus;
		else
			-- 공격은 플레이어, 방어는 몬스터인 경우
			-- 각인이 추가되면서 몬스터도 DamageMinusRate 가 적용될 수 있도록 수정되었음.
			local damageMinusRate = defender:GetFloat( "DamageMinusRate" );
			if math.abs( damageMinusRate ) > DBL_EPSILON then
				damage = damage * ( 1 - damageMinusRate );
			end
			
			local rank = "";
			if defenderType == "NPC" then
				rank = defender:GetRank();
			end
			
			-- 몬스터 등급에 따른 추가 데미지
			if rank == "ELITE" or rank == "NAMED" or rank == "CHAMPION" then
				local damagePlusRateToSuperiorMonster = attacker:GetFloat( "DamagePlusRateToSuperiorMonster" );
				local damagePlusToSuperiorMonster = attacker:GetInt( "DamagePlusToSuperiorMonster" );
				-- 상급 몬스터에게 입히는 피해량 증가
				damage = damage * ( 1 + damagePlusRateToSuperiorMonster ) + damagePlusToSuperiorMonster;
			elseif rank == "BOSS" then
				local damagePlusRateToBossMonster = attacker:GetFloat( "DamagePlusRateToBossMonster" );
				local damagePlusToBossMonster = attacker:GetInt( "DamagePlusToBossMonster" );
				-- 보스 몬스터에게 입히는 피해량 증가
				damage = damage * ( 1 + damagePlusRateToBossMonster ) + damagePlusToBossMonster;
			end
		end
		
		local damagePlus = attacker:GetInt64( "DamagePlus" );
		-- 일반적인 데미지 증가
		damage = damage + damagePlus;
		
		-- Reflect
		if projectileInfo:IsReflectDamage() == true then
			local reflectDamage = attacker:GetInt64( "ReflectDamage" );
			local reflectDamageRate = attacker:GetFloat( "ReflectDamageRate" );
			damage = damage + reflectDamage * ( 1 + reflectDamageRate );
		end
		
		if booleanTable[ "isHitSuperArmor" ] == true then
			damage = damage * ( 1 + floatTable[ "damagePlusRateToSuperArmor" ] );
		end
		if booleanTable[ "isCounterAttack" ] == true then
			damage = damage * ( 1 + floatTable[ "damagePlusRateForCounter" ] );
		end
	else
		-- 공격자가 몬스터인 경우
		if defenderTeamType == "PLAYER" then
			-- 공격은 몬스터, 방어는 플레이어인 경우
			-- 우선 일반적인 데미지 감소시키기 적용
			local damageMinusRate = defender:GetFloat( "DamageMinusRate" );

			local rank = "";
			if attackerType == "NPC" then
				rank = attacker:GetRank();
			end

			if rank == "NORMAL" then
				-- NORMAL 등급 NPC에겐 초월력 패널티를 받지 않는다. (DamageMinusRate는 이미 패널티가 적용된 상태)
				damageMinusRate = damageMinusRate + defender:GetFloat( "OverPowerPenaltyRate" );
			end

			if booleanTable[ "isPvp" ] == true then
				damageMinusRate = damageMinusRate / 2;
			end

			damage = damage * ( 1 - damageMinusRate );

			if rank == "ELITE" or rank == "NAMED" or rank == "CHAMPION" then
				local damageMinusRateFromSuperiorMonster = defender:GetFloat( "DamageMinusRateFromSuperiorMonster" );
				local damageMinusFromSuperiorMonster = defender:GetInt64( "DamageMinusFromSuperiorMonster" );
				-- 상급 몬스터에게 입는 피해량 감소
				damage = damage * ( 1 - damageMinusRateFromSuperiorMonster ) - damageMinusFromSuperiorMonster;
			elseif rank == "BOSS" then
				local damageMinusRateFromBossMonster = defender:GetFloat( "DamageMinusRateFromBossMonster" );
				local damageMinusFromBossMonster = defender:GetInt64( "DamageMinusFromBossMonster" );
				-- 보스 몬스터에게 입는 피해량 감소
				damage = damage * ( 1 - damageMinusRateFromBossMonster ) - damageMinusFromBossMonster;
			end
			
			local damageMinus = defender:GetInt64( "DamageMinus" );			
			
			if newDamageFomula == true then
				-- 방어력의 1%가 타격당 데미지 감소DamageMinus 에 추가된다
				local damageMinusFromArmor = 0.01
				damageMinus = damageMinus + ( defender:GetValidArmor() * damageMinusFromArmor )
			end
			
			damage = damage - damageMinus;
		else
			-- 공격, 방어 모두 몬스터인 경우, 따로 계산 하지 말자
		end
	end
	
	if booleanTable[ "isPvp" ] == true then
		if attacker:HasStatus( "SuperModeDamagePlusRate" ) == true then
			local plusRate = attacker:GetFloat( "SuperModeDamagePlusRate" );
			damage = damage * plusRate;
		end
	end
	
	-- pvp를 위한 데미지 보정. 데미지가 너무 크면 플레이어간에 전투가 너무 빨리 끝나기 때문에 줄여주는 것
	if attackerTeamType == "PLAYER" and defenderTeamType == "PLAYER" then
		damage = damage / attackerLevel * 1.75; 
	end
	
	-- 광전사가 RageMode 일 경우
	if defender:HasStatus( "PlayerRageModeValue" ) == true then
		local rageModeValue = defender:GetFloat( "PlayerRageModeValue" );
		
		-- 값이 있을 경우에만 증가
		if rageModeValue > 0 then
			damage = damage * rageModeValue;
		end
	end
	
	-- IceShield의 데미지 감소 기능
	if defenderType == "PLAYER" then
		local remainArmor = defender:GetInt64( "IceShield_RemainArmor" );
		
		if math.floor( damage ) < 1 then
			damage = 1;
		elseif remainArmor >= ( math.floor( damage ) - 1 ) then
			-- 데미지가 감당 가능한 정도일 때
			remainArmor = remainArmor - ( math.floor( damage ) - 1 );
			damage = 1;
			defender:SetInt64( "IceShield_RemainArmor", remainArmor );
		else
			-- 데미지가 감소시킬 수 없는 정도일 때
			damage = damage - remainArmor;
			defender:SetInt64( "IceShield_RemainArmor", 0 );
		end
	end
	
	local damageRate = 1;
	if projectileInfo:IsAlwaysCritical() == true or VerifyCriticalRating( attacker, defender ) == true then	
		hitType = hitType + HIT_TYPE_CRITICAL;
		damageRate = damageRate + GetCriticalDamageRate( attacker, defender ) - 1;
	end
	
	if hasHitType( hitType, HIT_TYPE_BACK_ATTACK ) == true then
		damageRate = damageRate + GetBackAttackDamageRate( attacker, defender ) - 1;
	end
	
	if hasHitType( hitType, HIT_TYPE_DAMAGE_REDUCE ) == true then
		damageRate = damageRate * 0.1;
	end
	
	damage = damage * damageRate;
	
	-- 데미지가 1보다 작으면 1로 보정. 0 데미지는 없게 한다.
	if damage < 1 then
		damage = 1;
	end
	
	if defenderType == "PLAYER" then
		if defender:GetString( "DefenceState" ) == "REFLECT" then
			local reflectDmg = defender:GetInt64( "ReflectDamage" );
			defender:SetInt64( "ReflectDamage", reflectDmg + math.floor( damage ) );
		end
	end
	if defender:GetString( "DefenceState" ) == "GUARD" then
		damage = damage * 0.01;
	end	
	
	return math.floor( damage );

end