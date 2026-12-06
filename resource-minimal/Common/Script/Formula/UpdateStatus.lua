-- player가 가진 모든 status의 종류
local PlayerStatusList = { "AttackPower", "HitRating", 	"EvadeRating", 	"MaxHp", 	"MaxMp", 	"HpRegenerateSpeed", 	"MpRegenerateSpeed", 	"Armor", 	"MoveSpeed", 	"AttackSpeed", 	"Resist_Fire", 	"Resist_Ice", 	"Resist_Poison", 	"Resist_Elec", 	"Resist_Dark", "CriticalRating", 	"EvadeCriticalRating", 	"DamageFloatingRange", "MaxAp", "ApRegenerateSpeed" };
-- npc가 가진 모든 status의 종류
local NpcStatusList = { "AttackPower", 	"HitRating", 	"EvadeRating", 	"MaxHp", 	"HpRegenerateSpeed", 	"MpRegenerateSpeed", 	"Armor", 	"MoveSpeed", 	"AttackSpeed", 	"Resist_Fire", 	"Resist_Ice", 	"Resist_Poison", 	"Resist_Elec", 	"Resist_Dark", 	"CriticalRating", 	"EvadeCriticalRating", 	"DamageFloatingRange", "Gold", "Exp" };
-- 레벨별 데이터가 있는 npc의 status 종류 설정
local NpcStatusWithTableData = { "AttackPower", "HitRating", "EvadeRating", "Armor", "Exp", "EvadeCriticalRating" }
-- float 값인 status는 따로 처리
local hasFloatStatusList = { "AttackSpeed", "MoveSpeed", "DamageFloatingRange", "Aggression", "HpRegenerateSpeed", "MpRegenerateSpeed", "ApRegenerateSpeed", "CriticalRating", "EvadeCriticalRating" }

function GetPlayerStatus(className,statusName,level)
	if PlayerStatus[className] == nil then
		className = "DEFAULT";
	end
	local value = PlayerStatus[className][statusName].Basis;
	value = value + ( PlayerStatus[className][statusName].Increment * (level -1) )
	return value
end

function CalculatePlayerStatus(actor)
	local level = actor:GetLevel()
	local class = actor:GetClassType()

	for index, value in pairs(PlayerStatusList) do
		local stat = GetPlayerStatus(class,value,level)

		if value == "MaxHp" then
			actor:SetMaxHp( stat )
		elseif value == "MaxMp" then
			actor:SetMaxMp( stat )
		elseif ContainedInTable(hasFloatStatusList, value) == true then
			actor:SetFloat(value, stat )
		else
			actor:SetInt(value, stat )
		end
	end

	-- 플레이어와 몬스터 공통으로 초기화 되어야 하는 스탯들
	CommonStatusInit(actor);
	
	-- 플레이어에게만 초기화 되어야 하는 스탯들
	actor:SetFloat("Ap", 0);
	actor:SetFloat("ApRegenDelay_passedTime", 0.0);
	actor:SetInt("AttackerSerialSlot", 0);
	actor:SetBoolean("CanApDash", true);
	actor:SetBoolean("CanApRegen", true);
	actor:SetBoolean("CanDefend", true);
	actor:SetBoolean("CanUse_DefendCounterAttack", true);
	actor:SetFloat("GroggyDamageRate", 1); -- 보스의 그로기를 얼마나 잘 유발할 것인가..
	actor:SetBoolean("IsStealth", false);
	actor:SetInt("LastMovedTargetSerial", -1);
	actor:SetBoolean("SelectedTargetPlayerSerial", false);
	actor:SetFloat("SpecialAttackActivateProbability", 0.2);
	
	actor:SetInt("WeaponElemental_Fire", 0);
	actor:SetInt("WeaponElemental_Ice", 0);
	actor:SetInt("WeaponElemental_Elec", 0);
	actor:SetInt("WeaponElemental_Poison", 0);
	actor:SetInt("WeaponElemental_Dark", 0);
	
	-- 입히는 데미지 증가 관련
	actor:SetFloat("DamagePlusRate", 0);
	actor:SetInt64("DamagePlus", 0);
	
	actor:SetFloat("DamagePlusRateToSuperiorMonster", 0);
	actor:SetFloat("DamagePlusRateToBossMonster", 0);
	actor:SetFloat("DamagePlusToSuperiorMonster", 0);
	actor:SetFloat("DamagePlusToBossMonster", 0);
	
	actor:SetFloat("BackAtkDmgRate", 1.5);
	
	-- 입는 데미지 감소 관련
	actor:SetFloat("DamageMinusRate", 0);
	actor:SetInt64("DamageMinus", 0);
	
	actor:SetFloat("DamageMinusRateFromSuperiorMonster", 0);
	actor:SetFloat("DamageMinusRateFromBossMonster", 0);
	actor:SetInt64("DamageMinusFromSuperiorMonster", 0);
	actor:SetInt64("DamageMinusFromBossMonster", 0);
	
	-- 크리티컬 데미지 관련
	actor:SetFloat("CriticalDamageRatePlusToMonster", 0);
	actor:SetFloat("CriticalDamageRatePlusToSuperiorMonster", 0);
	actor:SetFloat("CriticalDamageRatePlusToBossMonster", 0);
	actor:SetFloat("CriticalDamageRateMinusFromMonster", 0);
	actor:SetFloat("CriticalDamageRatePlusToBleedMonster", 0);
	
	actor:SetFloat("CriticalBonusRate", 0);
	
	-- MP 흡수
	actor:SetInt("PlusMpWhenHit", 0);
	actor:SetFloat("PlusMpRateWhenHit", 0);
	
	-- 티어 공격력
	actor:SetInt("TierAttackPower", 0);
	
	-- PVP 슈퍼모드 공격력 
	actor:SetInt("SuperModeDamagePlusRate", 1.0);
	
	-- 광전사 각성을 위한 임시 status 나중에 삭제 처리 예정)
	actor:SetInt("MaxRage", 100);
	actor:SetFloat("HpAdjustedRate", 0);	
end

function InitializePlayer(actor)
	-- 스테이지를 시작할 때 플레이어를 초기화 시켜준다.
	local classType = actor:GetClassType();
	-- 뇌쇄나찰의 경우 스테이지에 입장하면서 현재 자세를 유린태세로 초기화 시켜준다.
	if classType == "F_SCYTHE_03" then
		actor:SetString("Scythe03Stance", "Kinetic");
	end
end


function GetNpcStatus(statusName, level, rank, classType, stageDifficulty)
	local value
	
	if ContainedInTable(NpcStatusWithTableData, statusName) == true then
		value = NpcStatus[statusName][level]
		
	elseif statusName == "MaxHp" then
		value = NpcStatus[statusName][level].Basis;
		-- folken
		-- 오브젝트 소환시 deltaLevel 에 의해서 마이너스 레벨이 설정될 경우 nil 이 나오게 된다.
		-- 이를 처리하기 위한 예외 코드
		-- 클라쪽 수정 완료시 제거할 것.
		if value == nil or value == 0 then
			value = 1;
		end
	else
		value = NpcStatus[statusName].Basis
		value = value + ( NpcStatus[statusName].Increment * (level -1) )
	end
	
	if value == nil then
		MessageBox("can't get status... Status : " .. statusName .. ", Level : " .. level .. ", Rank : " .. rank .. ", ClassType : " .. classType);
		value = 0;
	end
	
	value = value * NpcStatus[statusName][classType];

    if statusName == "MaxHp" then
	
		if ( rank == "ELITE" ) then
            value = value * NpcStatus[statusName][level].EliteRate
        elseif ( rank == "NAMED" ) then
            value = value * NpcStatus[statusName][level].NamedRate
        elseif ( rank == "CHAMPION" ) then
            value = value * NpcStatus[statusName][level].ChampionRate
        elseif ( rank == "BOSS" ) then
            value = value * NpcStatus[statusName][level].BossRate
        end
	
    else 
		
		if statusName == "AttackSpeed" and rank ~= "BOSS" then
	
			local bonus = 1;
		
			if classType == "ARCHER" or classType == "WIZARD" then
				bonus = ATTACKSPEEDBONUS_LONG_NORMAL;
				if stageDifficulty == "CHALLENGE" or stageDifficulty == "UBERCHALLENGE" then
					bonus = ATTACKSPEEDBONUS_LONG_CHALLENGE;
				elseif stageDifficulty == "MASTER" or stageDifficulty == "UBERMASTER" then
					bonus = ATTACKSPEEDBONUS_LONG_MASTER;
				elseif stageDifficulty == "HELL" or stageDifficulty == "UBERHELL" then
					bonus = ATTACKSPEEDBONUS_LONG_HELL;
				end
			else
				bonus = ATTACKSPEEDBONUS_CLOSE_NORMAL;
				if stageDifficulty == "CHALLENGE" or stageDifficulty == "UBERCHALLENGE" then
					bonus = ATTACKSPEEDBONUS_CLOSE_CHALLENGE;
				elseif stageDifficulty == "MASTER" or stageDifficulty == "UBERMASTER" then
					bonus = ATTACKSPEEDBONUS_CLOSE_MASTER;
				elseif stageDifficulty == "HELL" or stageDifficulty == "UBERHELL" then
					bonus = ATTACKSPEEDBONUS_CLOSE_HELL;
				end
			end
			
			value = value * bonus;
			
		elseif statusName == "AttackPower" and rank ~= "BOSS" then
			-- 공격력은 난이도별 설정에서 해주고 있어서 중복임
			-- 전사인 몬스터에게만 보너스를 주기 위한 장치
			local bonus = ATTACKPOWERBONUS_CLOSE_NORMAL;
		
			if classType == "WARRIOR" then
				if stageDifficulty == "CHALLENGE" or stageDifficulty == "UBERCHALLENGE" then
					bonus = ATTACKPOWERBONUS_CLOSE_CHALLENGE;
				elseif stageDifficulty == "MASTER" or stageDifficulty == "UBERMASTER" then
					bonus = ATTACKPOWERBONUS_CLOSE_MASTER;
				elseif stageDifficulty == "HELL" or stageDifficulty == "UBERHELL" then
					bonus = ATTACKPOWERBONUS_CLOSE_HELL;
				end
			end
			
			value = value * bonus;
		end
	
        if ( rank == "ELITE" ) then
            value = value * NpcStatus[statusName].EliteRate
        elseif ( rank == "NAMED" ) then
            value = value * NpcStatus[statusName].NamedRate
        elseif ( rank == "CHAMPION" ) then
            value = value * NpcStatus[statusName].ChampionRate
        elseif ( rank == "BOSS" ) then
            value = value * NpcStatus[statusName].BossRate
        end
	end
		
	return value
end

function CalculateNpcStatus(actor, stageDifficulty)
	local level = actor:GetLevel();
	local rank = actor:GetRank();
	local classType = actor:GetClassType();
	for index, value in pairs(NpcStatusList) do
		local stat = GetNpcStatus(value,level,rank,classType, stageDifficulty)

			if value == "MaxHp" then
				if actor:GetRace() == "Destructibleobject" then
					-- 원래는 여기서 원하는 체력 횟수를 읽어와야 하는데, 초기화 순서가 여기 후에 defaultStatus를 읽어오기 떄문에
					-- Destructibleobject_hp 를 얻어올 수 없다. 그래서 그냥 임시로 99를 넣어주고, 처음 타격이 이루어지는 순간에 99 대신 진짜 체력을 넣어준다.
				actor:SetMaxHp( 99 );
			elseif actor:HasStatus("HasLittleHp") == true and actor:GetString("HasLittleHp") == "true" then
					-- 일부 체력이 확 적어야 하는 몬스터를 위한 장치
						-- 적은 체력을 가져야 하는 몬스터는 해당 몬스터가 가져야 하는 체력의 25퍼센트만 가진다
				-- 이거 뭐지... 적용안됨 확인 요망
				actor:SetMaxHp( stat * 0.25 );
				actor:SetInt64("MaxAAP", stat);
			else
				actor:SetMaxHp( stat );
				actor:SetInt64("MaxAAP", stat);
			end
		elseif value == "MaxMp" then
			actor:SetMaxMp( stat )
		elseif value == "Exp" then
		
			-- 파괴 가능 오브젝트는 경험치 안주게 처리
			if actor:GetRace() == "Destructibleobject" then
				actor:SetInt(value, 0);
			else
				actor:SetInt(value, stat);
			end
			
		elseif ContainedInTable(hasFloatStatusList, value) == true then
			actor:SetFloat(value, stat )
		else
			actor:SetInt(value, stat )
		end
	end

	-- 플레이어와 몬스터 공통으로 초기화 되어야 하는 스탯들
	CommonStatusInit(actor);
		
    -- 몬스터에게만 초기화 되어야 하는 스탯들
	actor:SetFloat("AiDelayTimeBonus", 0);
	actor:SetFloat("AiPassedTime", 0.0);
	actor:SetBoolean("Armed", true);
	actor:SetBoolean("BuffSuperArmor", false);
	actor:SetBoolean("ChampionSuperArmor", false);
	actor:SetFloat("enduranceBonusForChain", 0);
	actor:SetFloat("FallingSpeed", 1.0);
	actor:SetBoolean("freezing", false);
	actor:SetBoolean("Guarded", false);
	actor:SetFloat("HitRatingProbabilityBonus", 0.0);
	actor:SetBoolean("IsBoss", false);
	actor:SetBoolean("IsCatchedByAttacker", false);
	actor:SetBoolean("IsCounterAttack", false);
	actor:SetBoolean("IsParalysedByThunderBrake", false); -- 마법사 보스 E키 활성화
	actor:SetBoolean("JustBecomeEndurance", false);

	-- 아머 게이지
	actor:SetInt64("MaxAAP", 100);
	actor:SetInt64("AAP", 0);
	
	-- 속성 공격이 얼마만큼의 보너스 데미지를 줄 것인지 결정
	if ( rank == "NORMAL" ) then		
		actor:SetInt("ElementalEnchantLevel", 10);
	elseif ( rank == "ELITE" ) then
		actor:SetInt("ElementalEnchantLevel", 20);
	elseif ( rank == "NAMED" ) then
		actor:SetInt("ElementalEnchantLevel", 20);
	elseif ( rank == "CHAMPION" ) then
		actor:SetInt("ElementalEnchantLevel", 20);
	elseif ( rank == "BOSS" ) then
		actor:SetInt("ElementalEnchantLevel", 40);
	end
	
end

function CalculateProjectileStatus(actor)
    actor:SetFloat("MoveSpeed", 1);
    actor:SetFloat("AttackSpeed", 1);
    actor:SetFloat("MoveSpeed", 1);
	actor:SetBoolean("IsFreezed", false);
end


function UpdateStatus(actor, stageDifficulty)
	local objectType = actor:GetObjectType()

	if objectType == "PLAYER" then
		CalculatePlayerStatus(actor)
	elseif objectType == "NPC" then
		CalculateNpcStatus(actor, stageDifficulty)
    elseif objectType == "PROJECTILE" then
		CalculateProjectileStatus(actor)
	end
end

function GetFundamentalStat(classType, level)
	local result = {};
	for index, value in pairs(PlayerStatusList) do
		local stat = GetPlayerStatus(classType,value,level)
		result[ index ] = {};
		result[ index ][ 0 ] = value;
		result[ index ][ 1 ] = stat;
	end	
	return result;
end

-- 캐릭터 자체 공격력을 가져오는 기능
function GetBasicAttackPower(classType, level)
	local result = 1;
	result = GetPlayerStatus(classType,"AttackPower",level);
	return result;
end

-- 플레이어와 몬스터에 공통으로 status 초기화 해주기
function CommonStatusInit(actor)

	actor:SetInt("BoundComboNum", 0);
	actor:SetInt64("ComboDamage", 0);
	actor:SetFloat("ComboDuration", 0);
	actor:SetInt("HitRecoverySpeedDeltaSerial", 0);
	actor:SetFloat("BackAttackDamageBonusRate", 0);
	actor:SetString("DefenceState", "NONE");
	actor:SetBoolean("DoNotDeadAction", false);
	actor:SetBoolean("DuringHitMove", false);
	actor:SetFloat("EvadeRatingProbabilityBonus", 0);
	actor:SetFloat("HitFreezeDurationBonusRate", 1);
	actor:SetFloat("HitFreezeSpeedBonusRate", 1);
	actor:SetFloat("HitRecovery", 1.0);
	actor:SetFloat("HitRecoverySpeed", 1.0);
	actor:SetFloat("InstantDeathRateBonus", 0);
	actor:SetBoolean("IsDefending", false);
	actor:SetBoolean("IsFreezed", false);
	actor:SetBoolean("IsHitBySpecialAttack", false);
	actor:SetBoolean("IsHitByUltraSkill", false);
	actor:SetFloat("MoveToTargetHomingDefaultDistance", 5);
	actor:SetFloat("OnGotHit_DamageReduceRate", 0);
	actor:SetFloat("ReduceAttackerHitRatingProbability", 0);
	actor:SetFloat("ReduceDefenderEvadeRatingProbability", 0);
	actor:SetBoolean("ResurrectionSickness", false);
	actor:SetFloat("RiseSpeed", 1);
	actor:SetFloat("FallingSpeed", 1.0);
	actor:SetInt("ShieldState_Unhitable", 0);
	actor:SetInt("ShieldState_Superarmor", 0);
	actor:SetInt("ShieldState_NoHitAction", 0);
	actor:SetInt("ShieldState_IgnoreShieldCrash", 0);
	actor:SetString("Stance", "STAND");
	actor:SetBoolean("SuperArmor", false);
	actor:SetBoolean("UltraInvincible", false);

	actor:SetFloat("DamageFloatingRangeBonus", 0);
	actor:SetString("AttackElementalAttribute", "NONE");
	
	actor:SetBoolean("EXTRA_SHILED_UNHITABLE", false);
	
	-- 크리티컬 기본 데미지율은 1.5
	actor:SetFloat("CriticalDamageRate", 1.5);

	actor:SetInt("Resist_SLASH", 0);
	actor:SetInt("Resist_SMASH", 0);
	actor:SetInt("Resist_PIERCE", 0);
	
	actor:SetFloat("DamageBonusRate_SuperArmor", 0);
	actor:SetFloat("DamageBonusRate_Count", 0);
	actor:SetFloat("DamageBonusRate_Down", 0);
	actor:SetFloat("DamageBonusRate_Air", 0);
	actor:SetFloat("DamageBonusRate_Stand", 0);
	
	-- 잡기시 SetStatusDelta :Speed 에 대한 Serial들
	actor:SetInt("CatchstatusSerial01", 0);
	actor:SetInt("CatchstatusSerial02", 0);
	actor:SetInt("CatchstatusSerial03", 0);	
	actor:SetInt("CatchstatusSerial04", 0);		
	
	-- graze 확률 보너스
	actor:SetFloat("MinusGrazeRate", 0);
	
end

