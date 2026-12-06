function GetIncreaseLightEnhanceSuccessRate(item, catalyst)
	-- Lua 에서 사용하는 Item 객체를 1.1 부터 새로 작성.
	-- 필요한 Item 관련 인터페이스가 있을 때 알려주세요~
	return 0.2;
end

function GetEnhanceFee(item)

	local lv = item:GetLevel();	
	local enhanceLevel = item:GetEnhanceLevel();
	local grade = item:GetGrade();
	local gradeFactor = 1;
	local parts = item:GetEquipPart();
	
	if grade == "LOW" then
		gradeFactor = 1;
		artifact_grade = 1;
		pet_grade = 1;
	elseif grade == "MIDDLE" then
		gradeFactor = 1.2;
		artifact_grade = 1;
		pet_grade = 1;
	elseif grade == "HIGH" then
		gradeFactor = 1.5;
		artifact_grade = 1.5;
		pet_grade = 1;
	elseif grade == "RARE" then
		gradeFactor = 2.0;
		artifact_grade = 2.0;
		pet_grade = 2;
	elseif grade == "RARE1" then
		gradeFactor = 2.1;
	elseif grade == "RARE2" then
		gradeFactor = 2.3;
	elseif grade == "RARE3" then
		gradeFactor = 2.5;
	elseif grade == "LEGENDARY" then
		gradeFactor = 2.5;
		artifact_grade = 2.5;
		pet_grade = 4;
	else
		gradeFactor = 2.5;
		artifact_grade = 5;	
		pet_grade = 8;
	end

	local result = 1;
	local artifact_baseFee = 16000;
	local artifact_enhance = 1;
	
	-- 신규 아티팩트 강화 시 적용되는 강화 비용 설정. 구 아티팩트는 적용되지 않음.
	-- parts 15 : 아티팩트 / 17 : 카탈라피스
	if (parts == 15 or parts == 17 or parts == 21) and lv > 69 then
		if enhanceLevel == 1 then artifact_enhance = 1.2;
		elseif enhanceLevel == 2 then  artifact_enhance = 1.4;
		elseif enhanceLevel == 3 then  artifact_enhance = 1.5;
		elseif enhanceLevel == 4 then  artifact_enhance = 1.7;
		elseif enhanceLevel == 5 then  artifact_enhance = 1.9;
		elseif enhanceLevel == 6 then  artifact_enhance = 2.0;
		elseif enhanceLevel == 7 then  artifact_enhance = 2.1;
		elseif enhanceLevel == 8 then  artifact_enhance = 2.2;
		elseif enhanceLevel == 9 then  artifact_enhance = 2.4;
		elseif enhanceLevel == 10 then  artifact_enhance = 2.6;
		elseif enhanceLevel == 11 then  artifact_enhance = 2.7;
		elseif enhanceLevel == 12 then  artifact_enhance = 3.7;
		elseif enhanceLevel == 13 then  artifact_enhance = 4.9;
		elseif enhanceLevel == 14 then  artifact_enhance = 6.1;
		elseif enhanceLevel == 15 then  artifact_enhance = 7.3;
		elseif enhanceLevel == 16 then  artifact_enhance = 9.5;
		elseif enhanceLevel == 17 then  artifact_enhance = 11.7;
		elseif enhanceLevel == 18 then  artifact_enhance = 13.9;
		elseif enhanceLevel == 19 then  artifact_enhance = 16.1;
		elseif enhanceLevel == 20 then  artifact_enhance = 18.3;
		elseif enhanceLevel == 21 then  artifact_enhance = 20.5;
		elseif enhanceLevel == 22 then  artifact_enhance = 22.7;
		elseif enhanceLevel == 23 then  artifact_enhance = 24.9;
		elseif enhanceLevel == 24 then  artifact_enhance = 27;
		end
		result = artifact_baseFee * artifact_grade * artifact_enhance;
	elseif parts == 27 or parts == 28 or parts == 29 or parts == 30 or parts == 31 or parts == 32 then
		result = (8000 + 2000 * (enhanceLevel+1)) * pet_grade;
	else	
		-- 신화 강화룰 개편으로 인하여 전설 장비 강화비용과 동일하게 처리. 히스토리를 위해 코드는 주석 처리
		-- if grade == "MYTH" then
		-- result = GetSellPrice(lv, grade, "EQUIPMENT" ) / 1.2 * ItemPriceRateByGrade[grade] * (enhanceLevel/3 + 1) * 30;		
		-- else
		result = GetSellPrice(lv, grade, "EQUIPMENT" ) / 1.2 * ItemPriceRateByGrade[grade] / ItemPriceRateByGrade["LEGENDARY"] * (enhanceLevel * enhanceLevel * enhanceLevel / 5 + 10) * 0.8 * 0.95 * 0.8 * 0.5;		
		-- end
	end
	-- 일반 아이템의 가격을 올려줬지만, 강화 비용은 그대로 유지하기 위한 장치. 무조건 전설의 가격으로 판매 되기 때문
	return result;

	--return 30;
	--return enhanceLevel * 200 + lightEnhanceLevel * 400;
end

function GetLightEnhanceFee(item)
	return 400;
	--return enhanceLevel * 200 + lightEnhanceLevel * 800;
end

