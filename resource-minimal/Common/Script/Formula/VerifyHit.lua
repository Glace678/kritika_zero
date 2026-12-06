


function VerifyHitType(attacker, attackProjectile, defender, stage, isBackattack)
	-- 해당 코드는 무적핵 검증용 코드입니다.
	-- 해당 코드는 이 함수의 제일 윗단에 있어야 합니다. 작업자 : 안승호B
	if attackProjectile:GetBoolean( "IsPetEffectTableChecker" ) == true or defender:GetBoolean( "IsPetEffectTableChecker" ) == true then
		if attackProjectile:GetOwnerSerial() == defender:GetSerial() then
			attackProjectile:SetSdbProjectile( "PetEffectTableEndChecker" );
			return true;
		end
		return false;
	end
   
    if attackProjectile:HasStatus("IgnoreVerifyHitActorSerials") == true then
		local defenderSerial = defender:GetSerial();
		if HasIgnoreActorSerial(attackProjectile, defenderSerial) == true then
			return false;
		end
    end
	
	if attackProjectile:HasStatus("IgnoreObject") == true
	and attackProjectile:GetBoolean("IgnoreObject") == true then
		if defender:GetRace() == "Destructibleobject" then
			return false;
		end
	end
	
	if attackProjectile:HasStatus("IgnoreDeadActor") == true
	and attackProjectile:GetBoolean("IgnoreDeadActor") == true then
		if defender:GetHp() <= 0 then
			return false;
		end
	end
	
    -- 시공간술사 : timeCompression 스킬의 판정히트를 걸린 status로 체크하기 위해서 구현한 것.
    if attackProjectile:HasStatus("HitTargetStatusId") == true and attackProjectile:HasStatus("HitTargetStatusValue") == true then
        local hitTargetStatusId = attackProjectile:GetString("HitTargetStatusId");
        local hitTargetStatusValue = attackProjectile:GetString("HitTargetStatusValue");
        
        if defender:HasStatus(hitTargetStatusId) == false 
            or defender:GetString(hitTargetStatusId) ~= hitTargetStatusValue then
            return false;            
        end
    end
	
	-- 원거리 공격 관련 처리
	if attackProjectile:HasStatus("IsRangeAtk") == true and attackProjectile:GetBoolean("IsRangeAtk") == true then
		
		if defender:HasStatus("DestroyRangeAttack") == true then
			local destroyProjectile = defender:GetInt("DestroyRangeAttack");
			if destroyProjectile > 0 then
				attackProjectile:SetBoolean("IsDestroy", true);
			end
		end
		
		-- 원거리 공격 무시에 관한 장치
		if defender:HasStatus("IgnoreRangeAttack") == true then
			local ignoreRangeAttack = defender:GetInt("IgnoreRangeAttack");
			if ignoreRangeAttack > 0 then
				IgnoreRangeAttack(defender, attackProjectile);
				return false;
			end
		end
		
	end
	
	-- 그림자술사의 DetachShadow 스킬로 떼어진 그림자와 본체가 동시에 타격당하지 않게 하기 위한 장치
	if defender:HasStatus("DarkStalker_DetachShadowMasterSerial") == true then
		local masterSerial = defender:GetInt("DarkStalker_DetachShadowMasterSerial");
		local masterActor = stage:GetActor(masterSerial);
		if masterActor:IsNil() then return; end
		if GetShieldState(masterActor) == "UNHITABLE" then
			return false;
		end
		AddIgnoreActorSerial(attackProjectile, masterSerial);
	elseif defender:HasStatus("DarkStalker_DetachShadowChildSerial") == true
	and defender:GetInt("DarkStalker_DetachShadowChildSerial") ~= -1 then
		AddIgnoreActorSerial(attackProjectile, defender:GetInt("DarkStalker_DetachShadowChildSerial"));
	end
	
	-- 시공탄환 타겟팅 된 적만 타격하도록 로직 구현	
	if (attackProjectile:HasStatus("OnlyHitChasingActor") == true and attackProjectile:GetBoolean("OnlyHitChasingActor") == true)
	and attackProjectile:HasStatus("ChasingActorSerial") == true then	    
	    if defender:GetSerial() ~= attackProjectile:GetInt("ChasingActorSerial") then
	        return false;
	    end
	end
	
	-- EX폭탄마 걸린 대상만 타격되도록 구현 
	if attackProjectile:HasStatus("OnlyHitSerial") == true then	    
	    if defender:GetSerial() ~= attackProjectile:GetInt("OnlyHitSerial") then
	        return;
	    end
	end
	
	if attackProjectile:HasStatus("HitWhenDefenderHasBuff") == true then
		local BuffId = attackProjectile:GetString("HitWhenDefenderHasBuff");
		if defender:HasBuff(BuffId) == false then
			return false;
		end
	end	
	
	if attackProjectile:HasStatus("HitWhenDefenderHasManualStatus") == true and attackProjectile:GetBoolean("HitWhenDefenderHasManualStatus") == true then
		local manualStatusId = attackProjectile:GetString("ManualStatusId");
		local manualStatusValue = attackProjectile:GetString("ManualStatusValue");
		if defender:HasStatus(manualStatusId) == true then
			local defenderStatusValue = defender:GetString(manualStatusId);
			if defenderStatusValue ~= manualStatusValue then
				return false;
			end
		else
			return false;
		end
	end
	
	-- 특정 Status를 가지고 있는 Defender는 히트하지 않도록 함
	if attackProjectile:HasStatus("NoHitWhenDefenderHasManualStatus") == true and attackProjectile:GetBoolean("NoHitWhenDefenderHasManualStatus") == true then
		local noManualStatusId = attackProjectile:GetString("NoHitManualStatusId");
		local noManualStatusValue = attackProjectile:GetString("NoHitManualStatusValue");
		
		if defender:HasStatus(noManualStatusId) == true then
			local defenderNoManualStatusId = defender:GetString(noManualStatusId);
			if defenderNoManualStatusId == noManualStatusValue then
				return false;
			end
		end
	end

	local shieldState = GetShieldState(defender);
	local defenceState = defender:GetString("DefenceState");
	local atkEffectToDefenceState = attackProjectile:GetString("AtkEffectToDefenceState");
	local atkLevel = attackProjectile:GetString("AtkLevel");
	local stance = defender:GetString("Stance");
	
	if shieldState == "UNHITABLE" then
		return false;
	elseif defenceState == "CATCHED" and atkEffectToDefenceState == "CATCH" then
		-- 이미 잡혀 있는 대상은 잡을 수 없다
		return false;
	elseif atkLevel == "ALL" then
	elseif atkLevel == "HIGH" then
		if stance == "DOWN" then return false; end
	elseif atkLevel == "MIDDLE" then
		if stance == "AIR" then return false; end
	elseif atkLevel == "MIDDLEONLY" then
		if stance == "AIR" or stance == "DOWN" then return false; end
	elseif atkLevel == "HIGHONLY" then
		if stance == "STAND" or stance == "DOWN" then return false; end
	elseif atkLevel == "LOWONLY" then
		if stance == "STAND" or stance == "AIR" then return false; end
	elseif atkLevel == "CATCHONLY" then
		if defenceState ~= "CATCHED" then return false; end
	elseif atkLevel == "NONE" then
		return false;
	--elseif atkLevel == "" then
	--	return false;	
	end
	
	-- 처리 순서 문제 때문에 JustGuardSucess만 여기서 처리한다.
	GuardProcess(stage, attacker, defender, attackProjectile, true, isBackattack);
	
	return true;
end

function IgnoreRangeAttack(defender, attackProjectile)

	local defenderSerial = defender:GetSerial();
	
	AddIgnoreActorSerial(attackProjectile, defenderSerial);
	
	if defender:HasStatus("IgnoreRangeAttackGuardAction") == true then
		local guardAction = defender:GetString("IgnoreRangeAttackGuardAction");
		if guardAction ~= "" then
			stage:ChangeAction(defenderSerial, guardAction);
		end
	end
	
	if defender:HasStatus("IgnoreRangeAttackAttachEffect") == true then
		local attachEffect = defender:GetString("IgnoreRangeAttackAttachEffect");
		if attachEffect ~= "" then
			GetClient():AttachEffect(defenderSerial, attachEffect);
		end
	end
	
end

function AddIgnoreActorSerial(attackProjectile, serial)
	if attackProjectile:HasStatus("IgnoreVerifyHitActorSerials") == true then
		if HasIgnoreActorSerial(attackProjectile, serial) == false then
			local IgnoreVerifyHitActorSerials = attackProjectile:GetString("IgnoreVerifyHitActorSerials");
			attackProjectile:SetString("IgnoreVerifyHitActorSerials", IgnoreVerifyHitActorSerials .. " " .. serial);
		end
	else
		attackProjectile:SetString("IgnoreVerifyHitActorSerials", serial);
	end
end

function HasIgnoreActorSerial(attackProjectile, serial)
	local tempFlag = false;
	local IgnoreVerifyHitActorSerials = attackProjectile:GetString("IgnoreVerifyHitActorSerials");
	local IgnoreVerifyHitActorSerialTable = split(IgnoreVerifyHitActorSerials, " ");
	local IgnoreVerifyHitActorSerialCount = table.maxn(IgnoreVerifyHitActorSerialTable);
	for index = 1, IgnoreVerifyHitActorSerialCount do
		if serial .. "" == IgnoreVerifyHitActorSerialTable[index] then
			tempFlag = true;
		end
	end
	return tempFlag;
end

function VerifyHitRating(attacker, attackProjectile, defender, stage)
	if attacker:IsNil() or defender:IsNil() or attackProjectile:IsNil() then
		return false;
	end

    defender:SetInt("LastAttackedSerial", attacker:GetSerial());
	
	-- 공격을 성공한 경우 액션 분기를 하기 위해 설정하는 값
	attacker:SetString("AttackSuccess", "true");
	
	local attackerLevel = attacker:GetLevel(true);
	local defenderLevel = defender:GetLevel(true);
	
	local hitProbability = RequiredValuePatternCalculate(attacker:GetInt("HitRating"), defenderLevel, RequiredHitRatingList, HitRating_BaseProbability, HitRating_DeltaPerValueDiff, HitRating_Min, HitRating_Max);
	local evadeProbability = RequiredValuePatternCalculate(defender:GetInt("EvadeRating"), attackerLevel, RequiredEvadeRatingList, EvadeRating_BaseProbability, EvadeRating_DeltaPerValueDiff, EvadeRating_Min, EvadeRating_Max);
		
	local probability = hitProbability - (evadeProbability + defender:GetFloat("EvadeRatingProbabilityBonus") - attacker:GetFloat("ReduceDefenderEvadeRatingProbability"));
	
	-- Graze 확률이 줄어든다는 것은.. 명중 확률이 오른다는 것이다.
	probability = probability + attacker:GetFloat("MinusGrazeRate");
	
	--[[
	-- 레벨 보정. 5렙 초과부터는 감소 시킨다
	local levelDiff = math.abs(attackerLevel - defenderLevel);
	
	if levelDiff > 5 then
		-- 5를 넘는 차이마다 1렙당 10퍼센트씩  제대로 맞을 확률을 올림. 빗맞을 확률을 감소 시키는 것
		probability = probability + (levelDiff - 5) * 0.1;
	end
	--]]
	
	local result = true;
	
	-- 더이상 graze 가 발생하지 않음. result 는 true로 반환됨
	-- local result = false;
 	-- if attacker:InternalRandom() <= probability then
		-- result = true;
	-- end
	
	-- 체력이 0 이하인 경우는 무조건 명중한 것으로 한다. UI에 굳이 지저분하게 보여줄 필요가 없기 때문
	if defender:GetHp() <= 0 then
		result = true;
	end
	
	-- 만약 PVP면.. graze 뜨지 않는다.
	if attacker:GetObjectType() == "PLAYER" and defender:GetObjectType() == "PLAYER"  then
		result = true;
	end
	
	--[[
	-- 시공간술사 : 시공의 반역자 버프에 의한 회피 보너스 구현
	-- 시공의 반역자 버프가 피격자에게 걸려 있고, 위상의 뒤틀림 버프가 공격자에게 걸려 있을 경우, 보너스 회피율 보정을 피격자에게 추가해준다. 
	if attacker:HasBuff("TwistedPhase") == true and defender:HasBuff("TraitorOfDemesion") == true then
	    if defender:HasStatus("TraitorOfDemesionEvadeBonusRate") == true then
	        local traitorOfDemesionEvadeBonusRate = defender:GetFloat("TraitorOfDemesionEvadeBonusRate");
	        probability = probability + traitorOfDemesionEvadeBonusRate;
	    end
	end
	--]]	
	
	-- 회피 실패시 방어자에게 맞은 횟수 하나 올려준다.
	-- 이게 가능한 이유는 스테이지 들어갈 때 플레이어의 스탯을 초기화 하는 방법이 존재하기 때문(어차피 몬스터는 상관 없다)
	defender:SetInt("HitCount", defender:GetInt("HitCount") + 1);	
	
	-- 샤텐스플리터의 그림자가 피격 당했을때 본체가 공중에 있다면 공중피격으로 판단하기 위하여 defender를 본체로 바꾼다
	if defender:HasStatus("DarkStalker_DetachShadowMasterSerial") == true then
		local masterSerial = defender:GetInt("DarkStalker_DetachShadowMasterSerial");
		defender = stage:GetActor(masterSerial);
		
		if defender:IsNil() == true then
			return;
		end
	end
	
	-- 마검사 저주를 레벨을 소모하는 공격일 경우 일정량의 대미지 증가
	-- CurseAtkDamageBonusRate를 통해 비율을 조정하며 저주 레벨에 따라 고정적인 증가값이 있다.
	--[[ 대미지 증가는 getDamage 클라 코드로 이전됨.
	if attackProjectile:HasStatus("CurseAtk") == true and attackProjectile:GetString("CurseAtk") == "true" then
		if defender:HasBuff("DemonBlade_Curse_LV1") == true or defender:HasBuff("DemonBlade_Curse_LV2") == true or defender:HasBuff("DemonBlade_Curse_LV3") == true then
			local defenderSerial = defender:GetSerial();
			local skillValue = 0;
			local skillLevel = stage:GetSkillLevel(attacker:GetSerial(), "GammaBlade");
			
			if skillLevel > 1 then
				skillLevel = skillLevel - 1;
				skillValue = 0.03 * skillLevel;	
			end
			
			if defender:HasBuff("DemonBlade_Curse_LV1") == true then
				local deltaValue = 0.1 + skillValue;
				local curseAtkDamageBonusRate = attackProjectile:GetFloat("CurseAtkDamageBonusRate")
				defender:SetFloat("CurseAtkDamageBonusRate", deltaValue * curseAtkDamageBonusRate);
			end

			if defender:HasBuff("DemonBlade_Curse_LV2") == true then
				local deltaValue = 0.2 + skillValue;
				local curseAtkDamageBonusRate = attackProjectile:GetFloat("CurseAtkDamageBonusRate")
				defender:SetFloat("CurseAtkDamageBonusRate", deltaValue * curseAtkDamageBonusRate);
			end

			if defender:HasBuff("DemonBlade_Curse_LV3") == true then
				local deltaValue = 0.3 + skillValue;
				local curseAtkDamageBonusRate = attackProjectile:GetFloat("CurseAtkDamageBonusRate")
				defender:SetFloat("CurseAtkDamageBonusRate", deltaValue * curseAtkDamageBonusRate);
			end
			stage:CleanupBuffByCategory(defenderSerial, "GammaBlade")
		end
	end
	]]--
	
	--천랑주 신규 액티브 스킬 대미지 증가 부분, 통로는 마검사와 동일한 곳을 사용한다.
	--[[ 대미지 증가는 getDamage 클라 코드로 이전됨.
	if attackProjectile:HasStatus("Zinogre_Charge") == true and attackProjectile:GetString("Zinogre_Charge") == "true" then
	
		if attacker:HasBuff("Buff_ZinogreForWolf") == true then
			local isDeBuffDuplicationCount = attacker:GetActiveBuffDuplicationCount("Buff_ZinogreForWolf")
			local chargeAtkDamageBonusRate = isDeBuffDuplicationCount * 0.1;
			defender:SetFloat("CurseAtkDamageBonusRate", chargeAtkDamageBonusRate);
		end
		
		if attacker:HasBuff("ZinogreOverChargeForWolf") == true then
			local chargeAtkDamageBonusRate = 0.1;
			defender:SetFloat("CurseAtkDamageBonusRate", chargeAtkDamageBonusRate);
		end
	end
	]]--
	
	return result;
end

function VerifyEvadeRating(attacker, attackProjectile, defender, stage)
	return false;
end

function VerifyCriticalRating(attacker, defender)

	if attacker:IsNil() or defender:IsNil() then
		return false;
	end
	
    local attackerType = attacker:GetObjectType();
    local defenderType = defender:GetObjectType();

	local attackerLevel = attacker:GetLevel(true);
	local defenderLevel = defender:GetLevel(true);
	
	local criProbability = RequiredValuePatternCalculate(attacker:GetInt("CriticalRating"), defenderLevel, RequiredCriticalRatingList, CriticalRating_BaseProbability, CriticalRating_DeltaPerValueDiff, CriticalRating_Min, CriticalRating_Max);
	local evadeCriProbability = RequiredValuePatternCalculate(defender:GetInt("EvadeCriticalRating"), attackerLevel, RequiredEvadeCriticalRatingList, EvadeCriticalRating_BaseProbability, EvadeCriticalRating_DeltaPerValueDiff, EvadeCriticalRating_Min, EvadeCriticalRating_Max);
	local probability = criProbability - evadeCriProbability + attacker:GetFloat("CriticalBonusRate");
		
	--  PVP 에서는 기본치를 1/4로 감소시킨다 
	-- EvadeCriticalRating : 사실상 무의미한 수치. 제대로 사용하지 않는다고 한다.
	if attackerType == "PLAYER" and defenderType == "PLAYER" then
	    probability = probability / 4;
	end
	-- 값이 true일 때, 항상 크리티컬이 발생한다.
	if attacker:HasStatus("SideCharacter1_Critical") == true and attacker:GetString("SideCharacter1_Critical") == "true" then
		return true;
	end
    -- 상대가 출혈 상태일 때 공격자가 특정 정보를 가지고 있다면 항상 크리티컬이 발생한다.
    if defender:HasBuff("Bleed") == true or defender:HasBuff("OverBleed") == true then
        if attacker:HasStatus("IsBleedCritical") == true and attacker:GetString("IsBleedCritical") == "true" then
            return true;
        end
    end
    -- 상대가 출혈 상태일 때 중첩수에 따라 크리티컬 확률이 1% 상승한다.
	-- 과다출혈에 대한 구현부분은 버프 레벨로 몇중첩의 출혈효과를 내는가로 구현했음
    if defender:HasBuff("Bleed") == true or defender:HasBuff("OverBleed") == true then
        if attacker:HasStatus("ShadowComboAttack_Critical") == true and attacker:GetString("ShadowComboAttack_Critical") == "true" then
			if defender:HasBuff("OverBleed") == true then
				local bleedDuplicationCount = defender:GetBuffLevel("OverBleed") 
			else
				local bleedDuplicationCount = defender:GetActiveBuffDuplicationCount("Bleed")
			end
            probability = probability + bleedDuplicationCount * 0.01;
        end
    end
	
	-- 만약 PVP면.. 확률을 10분의 1 해준다.
	if attacker:GetObjectType() == "PLAYER" and defender:GetObjectType() == "PLAYER"  then
		probability = probability * 0.1;
	end

	if probability > 1 then
		probability = 1;
	elseif probability < 0 then
		probability = 0;
	end
	
	-- 체력이 0 이하인 경우는 크리티컬이 터지지 않도록 한다. UI에 굳이 지저분하게 보여줄 필요가 없기 때문
	if defender:GetHp() <= 0 then
		return false;
	end
	
	return ( attacker:InternalRandom() <= probability )

end

function VerifyEvadeCriticalRating(attacker, defender)

	--[[
	if attacker:IsNil() or attackProjectile:IsNil() or defender:IsNil() then
		return false;
	end

	local evadeRating = defender:GetInt("EvadeCriticalRating")

	local probability = RequiredValuePatternCalculate(defender:GetInt("EvadeCriticalRating"), attacker:GetLevel(), RequiredEvadeCriticalRatingList, EvadeCriticalRating_BaseProbability, EvadeCriticalRating_DeltaPerValueDiff, EvadeCriticalRating_Min, EvadeCriticalRating_Max);

	return ( attacker:Random() <= probability )
	--]]
	return false;
end

function RequiredValuePatternCalculate(doerStatus, targetLevel, requiredValueList, baseProbability, deltaPerValue, min, max)

    if targetLevel == 0 then
        MessageBox("RequiredValuePatternCalculate에서 targetLevel이 0으로 넘어왔습니다");
    end

	local requiredValue = requiredValueList[targetLevel]
	--local diff = doerStatus - requiredValue
	--local diff = doerStatus / requiredValue
	local diff = (doerStatus - requiredValue) / requiredValue

	local probability = baseProbability + ( diff * deltaPerValue )

	if min ~= nil and max ~= nil then
		if probability > max then probability = max end
		if probability < min then probability = min end
	end
		
	return probability;

end
-- verifyBuff 는 부하로 인하여 클라이언트 쪽으로 코드가 전환됨.

function VerifyBuff(buff, stage, target, caster)
    
    -- 광전사 버프 무시 스킬 루틴 start
    if buff:GetBuffType() == "CURSE" then
        -- 매드러쉬용
        if target:HasStatus("PlayerRageModeValue") == true and target:GetFloat("PlayerRageModeValue") > 0 and target:GetClassType() == "GLADIBERSERKER" then
            return false;
        end
        -- 프렌지용
        if target:HasStatus("PlayerFrenzyMode") == true and target:GetString("PlayerFrenzyMode") == "true" then
            return false;
        end
    end    
    -- 광전사 버프 무시 스킬 루틴 end

	if target:GetRace() == "Destructibleobject" then
		return false;
	end


	InfoOut("________ [VerifyBuff] Target : " .. target:GetSerial() .. ", BuffId : " .. buff:GetId())
	InfoOut("________CasterSerial : " .. caster:GetSerial() .. ", level : " .. buff:GetLevel() .. ", duplicationCount : ".. buff:GetDuplicationCount())	
    local SuccessRate = buff:GetProbability();
    InfoOut("________ SuccessRate : " ..SuccessRate)
    local buffSuccessRate = 0;
    if caster:HasStatus("BuffSuccessRate") == true then
        buffSuccessRate = caster:GetInt("BuffSuccessRate");
        InfoOut("________BuffSuccessRate true : " ..buffSuccessRate)
    end
    InfoOut("________BuffSuccessRate: " ..buffSuccessRate)
    SuccessRate = SuccessRate * 100 + buffSuccessRate;
    InfoOut("________ LastSuccessRate: " ..SuccessRate)
    if SuccessRate >= math.floor(Random() * 100) then
	    return true;
	else
	    return false;
	end
		
    -- return true;
end

-- 대미지 계산이 일어난 후에 처리할 것들을 넣어둔 곳
-- 출혈 중첩이나 저주 중첩 공격력 증가 쪽은 여기에 설정하면 안된다.
-- [hitType]해당 판정이 어떤 공격정보를 포함하고 있는지 나타낸다.(int값으로 넘어온다.)
-- 1	: NORMAL
-- 2	: CRITICAL
-- 4	: BACK_ATTACK
-- 8	: BLEED_ATTACK
-- 16	: WEAK_PHYSICAL_ATTRIBUTE
-- 32	: WEAK_ELEMENTAL_ATTRIBUTE
-- 64	: DAMAGE_REDUCE
-- 128	: CATALAPIS
function OnProjectileHitTarget(stage, attacker, defender, projectile, hitType)

	-- 상호작용 게이지(TG, Thoughness Gauge), 해당 값을 사용할 경우, TG데미지는 특정 NPC에게 전달한다.
	if defender:HasStatus("TG_DamageToNpcId") then
	
		-- *********************************************************
		-- 공격 판정 여부 확인
		-- *********************************************************
		if projectile:GetString("ChangeHp") == ""
		or projectile:GetString("ChangeHp") == "false" then
			
			-- TG감소 전용 판정이라면 TG 감소 가능
			if projectile:HasStatus("TG_ProjectileDamage") then
				
			else
				-- 공격 판정이 아니면 TG 감소 불가능
				return;
			end
		end
	
		-- 전체 NPC 리스트에서 특정 NPC를 찾는다.
		local allNpcList = defender:GetUnitsByTeam("NPC", "ALL", false);
		local allNpcSerials = split(allNpcList, "|");
		local allNpcCount = table.maxn(allNpcSerials);		
		for index = 1, allNpcCount do
			local target = stage:GetActor(allNpcSerials[index]);
			if target:GetId() ~= defender:GetString("TG_DamageToNpcId") then
				return;
			end
			-- 특정NCP가 TG를 사용하는지 체크한다.
			if target:IsNil() == true
			or target:HasStatus("UseThoughnessGauge") == false
			or target:GetBoolean("UseThoughnessGauge") == false
			or target:GetBoolean("IsOnToughnessGauge") == false then
				return; 
			end
			
			-- 백어택을 통한 스킬 데미지는 무시한다.
			if defender:HasStatus("TG_IgnoreBackAtkDmg") and defender:GetBoolean("TG_IgnoreBackAtkDmg") == true then
				if hasHitType(hitType, 4) then
					return;
				end
			end
			
			-- 특정NCP의 회복 주기를 멈추게 한다. 
			target:SetString("TGRegenFlagByHit", "false");
			target:SetFloat("PassedTime_TGRegenStart", 0);
						
			local tgSkillDmg = projectile:GetAttackPowerRate(); -- 계산된 스킬 공격력 배율 ( Skill + Action + Projectile )
			
			-- TG 고정 데미지가 존재하면 해당 TG데미지만큼만 소모된다.
			if projectile:HasStatus("TG_ProjectileDamage") == true then
				tgSkillDmg = projectile:GetFloat("TG_ProjectileDamage");
			else
				-- TG 데미지 비율 변경
				if defender:HasStatus("TG_AddDamageRate") then 
					local addDamageRate = defender:GetFloat("TG_AddDamageRate");
					tgSkillDmg = tgSkillDmg * (1 + addDamageRate);
				end
			end
			
			-- 특정NCP의 TG를 감소시킨다.
			local curTG = target:GetFloat("CurrentToughnessGauge");
			if curTG > 0 then
				
				local resultTG = curTG - tgSkillDmg;
				if resultTG <= 0 then resultTG = 0; end
				target:SetFloat("CurrentToughnessGauge", resultTG );
				-- TG가 0 이하면 파괴상태로 변경한다.
				if resultTG <= 0 then
					target:SetBoolean("IsOnToughnessGauge", false );
				end	
			end			
		end
	
	end
		
	-- 상호작용 게이지(TG, Thoughness Gauge), Defender가 사용하는지 확인한다.
	if defender:HasStatus("UseThoughnessGauge") == true and defender:GetBoolean("UseThoughnessGauge") == true then
		local tgSkillDmg = 0.01;
		
		-- *********************************************************
		-- 공격 판정 여부 확인
		-- *********************************************************
		if projectile:GetString("ChangeHp") == ""
		or projectile:GetString("ChangeHp") == "false" then
			
			-- TG감소 전용 판정이라면 TG 감소 가능
			if projectile:HasStatus("TG_ProjectileDamage") then
				
			else
				-- 공격 판정이 아니면 TG 감소 불가능
				return;
			end
		end
		
		-- TG 고정 데미지가 존재하면 해당 TG데미지만큼만 소모된다.
		if projectile:HasStatus("TG_ProjectileDamage") == true then
			tgSkillDmg = projectile:GetFloat("TG_ProjectileDamage");
		else
			-- TG 고정 데미지가 없으면, PC의 스킬 데미지를 계산한다.
			local temp_projectileId = projectile:GetId();
			tgSkillDmg = projectile:GetAttackPowerRate(); -- 계산된 스킬 공격력 배율 ( Skill + Action + Projectile )	
			-- *******************************************
			-- 1. 원소속성에 따른 데미지 비율 변경
			-- *******************************************
			local projectileElemental = projectile:GetString("ElementalAttribute");
			
			if defender:HasStatus("TG_ElementalDmgRate_DARK") == true and projectileElemental == "DARK" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_ElementalDmgRate_DARK");
			end
			
			if defender:HasStatus("TG_ElementalDmgRate_ICE") == true and projectileElemental == "ICE" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_ElementalDmgRate_ICE");
			end
			
			if defender:HasStatus("TG_ElementalDmgRate_FIRE") == true and projectileElemental == "FIRE" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_ElementalDmgRate_FIRE");
			end
			
			if defender:HasStatus("TG_ElementalDmgRate_POISON") == true and projectileElemental == "POISON" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_ElementalDmgRate_POISON");
			end
			
			if defender:HasStatus("TG_ElementalDmgRate_ELEC") == true and projectileElemental == "ELEC" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_ElementalDmgRate_ELEC");
			end

			-- *******************************************
			-- 2. 공격유형에 따른 데미지 비율 변경
			-- *******************************************
			local projectilePhysical = projectile:GetString("PhysicalAttribute");
			
			if defender:HasStatus("TG_PhysicalDmgRate_SLASH") == true and projectilePhysical == "SLASH" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_PhysicalDmgRate_SLASH");
			end
			if defender:HasStatus("TG_PhysicalDmgRate_SMASH") == true and projectilePhysical == "SMASH" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_PhysicalDmgRate_SMASH");
			end
			if defender:HasStatus("TG_PhysicalDmgRate_PIERCE") == true and projectilePhysical == "PIERCE" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_PhysicalDmgRate_PIERCE");
			end
			
			-- *******************************************
			-- 3. TG 스킬 데미지 보정 
			-- *******************************************			
			-- 3-1. TG 방어력 설정 ( 스킬 데미지에서 해당 값 만큼 제외한다. )
			if defender:HasStatus("TG_SetArmor") == true and defender:GetFloat("TG_SetArmor") > 0 then
				
				if projectile:HasStatus("TG_ProjectileDamage") == true then
					tgSkillDmg = projectile:GetFloat("TG_ProjectileDamage");	
					tgSkillDmg = tgSkillDmg - defender:GetFloat("TG_SetArmor");	

				else tgSkillDmg = tgSkillDmg - defender:GetFloat("TG_SetArmor");	
				end
				if tgSkillDmg <= 0 then tgSkillDmg = 0.1 end
			end
		
			-- 3-2. TG 약한 데미지 무시 ( 스킬 데미지가 해당 값 이하일 경우, TG 감소시키지 않는다. )
			if defender:HasStatus("TG_SetIgnoreLessDmg") == true and defender:GetFloat("TG_SetIgnoreLessDmg") > 0 then
				if tgSkillDmg <= defender:GetFloat("TG_SetIgnoreLessDmg") then
					tgSkillDmg = 0;
				end
			end	
			
			-- 3-3. TG 감소 최대치 ( 스킬 데미지가 해당 값 이상이면, 해당 값만큼만 감소시킨다. )
			if defender:HasStatus("TG_SetMaxDmg") == true and defender:GetFloat("TG_SetMaxDmg") > 0 then
				if tgSkillDmg >= defender:GetFloat("TG_SetMaxDmg") then
					tgSkillDmg = defender:GetFloat("TG_SetMaxDmg");
				end
			end
			-- *******************************************
			-- 4. 슈퍼 아머 파괴기 사용 시, 데미지 보정
			-- *******************************************
			local projectileSuperArmorCrash = projectile:GetString("AtkEffectToShieldState");
			
			if defender:HasStatus("TG_SuperArmorCrashRate") == true and projectileSuperArmorCrash == "SUPERARMOR_CRASH" then	
				tgSkillDmg = tgSkillDmg * defender:GetFloat("TG_SuperArmorCrashRate");
			end
		end
		
		-- TG가 작동상태일 때, 게이지 감소처리
		if defender:HasStatus("IsOnToughnessGauge") and defender:GetBoolean("IsOnToughnessGauge") == true then
			-- TG가 무적 상태가 아니면 TG를 감소처리한다.
			if defender:GetBoolean("TGUnhitable") == false then
				
				-- 백어택을 통한 스킬 데미지는 무시한다.
				if defender:HasStatus("TG_IgnoreBackAtkDmg") and defender:GetBoolean("TG_IgnoreBackAtkDmg") == true then
					if hasHitType(hitType, 4) then
						return;
					end
				end
				
				-- 피격 시, 회복 주기를 멈추게 한다. 
				defender:SetString("TGRegenFlagByHit", "false");
				defender:SetFloat("PassedTime_TGRegenStart", 0);
			
				-- 1. 피격 시, TG 감소
				local curTG = defender:GetFloat("CurrentToughnessGauge");
				if curTG > 0 then
					local resultTG = curTG - tgSkillDmg;
					if resultTG <= 0 then resultTG = 0; end
					defender:SetFloat("CurrentToughnessGauge", resultTG );			
					-- 2. TG가 0 이하면 파괴상태로 변경
					if resultTG <= 0 then
						defender:SetBoolean("IsOnToughnessGauge", false );
					end	
				end					
			end
		end	
	end
		
	GuardProcess(stage, attacker, defender, projectile, false, hasHitType(hitType, 4));
	
	-- 냉기술사 버프 체크 후 스택 쌓기 구현
	if defender:HasStatus("FrostFlowerFlag") and defender:GetBoolean("FrostFlowerFlag") == true then
		if projectile:GetString("ElementalAttribute") == "ICE" then
			defender:SetInt("FrostFlowerCount", defender:GetInt("FrostFlowerCount") + 1)
		end
	end
end

function GuardProcess(stage, attacker, defender, projectile, flag, isBackattack)
    -- 겁나 반격 로직
    -- VerifyHitType 에 있었으나 동기화 문제로 이쪽으로 옮김
    -- 여기 있던 ChainCount 는 클라 처리로 변경함 
	local defenceState = defender:GetString("DefenceState");
	if defenceState == "GUARD" then
	
		local guardSuccess = false;
		local atkType = projectile:GetString("AtkType");
		local guardType = defender:GetString("GuardType");
		if guardType == "BackAtk" then
			if isBackattack ~= true then
				guardSuccess = true;
			elseif atkType == "NOHIT" then
				guardSuccess = true;
			end
		else
			-- 잡기 공격이 아니고 뒤에서 오는 공격이 아닐 경우 막는다.
			local projectileDirection = projectile:GetDirection();
			local defenderDirection = defender:GetDirection();
			local angle = GetAngleBetweenNormalVec3(defenderDirection, projectileDirection);
			local guardAngle = defender:GetFloat("GuardAngle");
			local atkEffectToDefenceState = projectile:GetString("AtkEffectToDefenceState");
			if 180 - angle <= guardAngle and atkEffectToDefenceState ~= "CATCH" then
				guardSuccess = true;
			end
		end
	
		if guardSuccess == false then --가드 실패시
			defender:SetString("DefenceState", "NONE");
		elseif guardType == "BackAtk" and atkType == "NOHIT" then
		elseif atkType == "NOHIT" and defender:HasStatus("CounterAttackFlag") and defender:GetBoolean("CounterAttackFlag") == true then
		elseif flag == false then
			-- 앞에서 공격을 맞았을 경우
			local defenderSerial = defender:GetSerial();
			local attackerRank = attacker:GetRank();
			local guardAction = defender:GetString("GuardAction");
			local bossGuardAction = defender:GetString("BossGuardAction");
			local guardEffect = defender:GetString("GuardEffect");
			
			--대상이 보스인경우 체크
			if attackerRank == "BOSS" and bossGuardAction ~= "" then
				guardAction = bossGuardAction;
			end
			
			if guardAction ~= "" then
				stage:ChangeAction(defenderSerial, guardAction);
			end
			if guardEffect ~= "" then
				GetClient():AttachEffect(defenderSerial, guardEffect);
			end
		end
		
	elseif defenceState == "BACKATK"
	and defender:HasStatus("BackAtkAction") == true
	and defender:HasStatus("BackAtkAngle") == true then
		local projectileDirection = projectile:GetDirection()
		local defenderDirection = defender:GetDirection()
		local angle = GetAngleBetweenNormalVec3(defenderDirection, projectileDirection)
		local guardAngle = defender:GetFloat("BackAtkAngle")
		if angle <= guardAngle then					
			local guardAction = defender:GetString("BackAtkAction")
			local defenderSerial = defender:GetSerial()
			stage:ChangeAction(defenderSerial, guardAction)
		end
	end
end

function GetCriticalRateForPlayerInfoUI(criticalRating, attackerLevel, attackerCriticalBonusRate)

	local criProbability = RequiredValuePatternCalculate(criticalRating, attackerLevel, RequiredCriticalRatingList, CriticalRating_BaseProbability, CriticalRating_DeltaPerValueDiff, CriticalRating_Min, CriticalRating_Max);
	local resultProbability = criProbability + attackerCriticalBonusRate;
	
	if resultProbability < 0.0 then
		resultProbability = 0.0;
	end
	
	return resultProbability;
	
end

function GetEvadeCriticalRateForPlayerInfoUI(evadeCriticalRating, defenderLevel)

	local evadeCriProbability = RequiredValuePatternCalculate(evadeCriticalRating, defenderLevel, RequiredEvadeCriticalRatingList, EvadeCriticalRating_BaseProbability, EvadeCriticalRating_DeltaPerValueDiff, EvadeCriticalRating_Min, EvadeCriticalRating_Max);

	return evadeCriProbability;
	
end

-- 특정 공격타입이 포함되어 있는지 확인하기 위해 사용한다.
function hasHitType(x, p)

	return x % (p + p) >= p;
	
end