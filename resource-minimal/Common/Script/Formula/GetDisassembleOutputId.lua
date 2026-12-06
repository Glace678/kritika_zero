function GetDisassembleOutputId(inputItemId, inputItemLevel, grade, inventoryTab, equipPart)

	-- 만약 아바타면, 다른 함수 호출
	if inventoryTab == "AVATAR_TAB" then
		return GetAvatarDisassembleOutputId(inputItemId, inputItemLevel, grade, inventoryTab, equipPart);
	-- 펫이면, 펫 함수 호출
	elseif inventoryTab == "PET_TAB" then
		return GetPetDisassembleItem(inputItemId, inputItemLevel, grade, inventoryTab, equipPart);	
	-- 펫 장비 이면, 펫 장비 함수 호출
	elseif inventoryTab == "PET_EXTEND_TAB" then
		return GetPetEquipDisassembleItem(inputItemId, inputItemLevel, grade, inventoryTab, equipPart);		
	end
	
	local result = "";

	if inputItemId == "TreasureBox_2" then
		-- 2지역 보물 상자
		local rand = Random();
		if rand < 0.45625 then
			result = "TreasureBox_2_01";
		elseif rand < 0.728125 then
			result = "TreasureBox_2_02";
		else
			result = "TreasureBox_2_03";
		end
		
		
	elseif string.find(inputItemId, "_BindChange") ~= nil then
		-- 아이템 이름에 BindChange가 들어 있으면..		
		
		if string.find(inputItemId, "_BindChange3") ~= nil then
			result = "BindChange3";				
		elseif string.find(inputItemId, "_BindChange2") ~= nil then
			result = "BindChange2";		
		else
			result = "BindChange1";		
		end
		
	--아티팩트
	elseif string.find(inputItemId, "ARTIFACT") ~= nil then		
		local rand = Random();

		-- 중급인 경우
		if grade == "MIDDLE" then
			result = "Break_MIDDLE_Artifact_01";
			
			if rand > 1 - 0.18 then
				result = result .. "_Jackpot";
			end	
		-- 상급인 경우
		elseif grade == "HIGH" then
			result = "Break_HIGH_Artifact_01";
			
			if rand > 1 - 0.23 then
				result = result .. "_Jackpot";
			end	
		-- 희귀인 경우
		elseif grade == "RARE" then
			result = "Break_RARE_Artifact_01";

			if rand > 1 - 0.35 then
				result = result .. "_Jackpot";
			end				
		-- 전설인 경우
		elseif grade == "LEGENDARY" then
			result = "Break_LEGENDARY_Artifact_01";

			if rand > 1 - 0.12 then
				result = result .. "_Jackpot";
			end				
		-- 신화인 경우
		elseif grade == "MYTH" then
			result = "Break_MYTH_Artifact_01";

			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end	
		-- 천상인 경우
		elseif grade == "HEAVEN" then
			if string.find(inputItemId, "HEAVEN_CS") then
				result = "Break_HEAVEN_CS_Artifact_01";
				
				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end
			else
				result = "Break_HEAVEN_SUB_01";

				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end	
			end
		-- 나머진 하급 처리
		else
			result = "Break_LOW_Artifact_01";
			
			if rand > 1 - 0.15 then
				result = result .. "_Jackpot";
			end	
		end	
	-- 와펜 	
	elseif string.find(inputItemId, "Cash_Wappen_LEGENDARY") ~= nil then		
		-- 삼각형
		if string.find(inputItemId, "_Triangle") ~= nil then
			result = "Wappen_Triangle_1";
		-- 원형 인 경우
		elseif string.find(inputItemId, "_Circle") ~= nil then
			result = "Wappen_Circle_1";
		-- 사각형인 경우
		elseif string.find(inputItemId, "_Tetragon") ~= nil then
			result = "Wappen_Tetragon_1";								
		-- 오각형인 경우
		elseif string.find(inputItemId, "_Pentagon") ~= nil then
			result = "Wappen_Pentagon_1";								
		-- 육각형인 경우
		elseif string.find(inputItemId, "_Hexagon") ~= nil then
			result = "Wappen_Hexagon_1";								
		end				
		
	--펫 장비 
	elseif string.find(inputItemId, "Pet_Equipment") ~= nil then		
		-- 아쿠아마린인 경우
		if string.find(inputItemId, "_A_1004") ~= nil then
			result = "Break_Pet_Equipment_A_1004";
		-- 페리도트 인 경우
		elseif string.find(inputItemId, "_B_1004") ~= nil then
			result = "Break_Pet_Equipment_B_1004";
		-- 가넷인 경우
		elseif string.find(inputItemId, "_C_1004") ~= nil then
			result = "Break_Pet_Equipment_C_1004";								
		-- 토파즈인 경우
		elseif string.find(inputItemId, "_D_1004") ~= nil then
			result = "Break_Pet_Equipment_D_1004";								
		end
	elseif string.find(inputItemId, "Unique_RgEvent_Arena") ~= nil then
		if string.find(inputItemId, "_Bind") ~= nil then
			-- 아이템 이름에 Unique_RgEvent_Arena 와 _Bind 가 들어 있으면..			
			-- 무기는 2개
			if string.find(inputItemId, "Weapon") ~= nil then
				result = "BindChange2";
			-- 방어구는 1개
			else
				result = "BindChange1";					
			end
			
		else
			if inputItemId == "Unique_RgEvent_Arena_WA_Weapon" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_TH_Weapon" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_MA_Weapon" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_SC_Weapon" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_NO_Weapon" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_WA_UPPER" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_TH_UPPER" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_MA_UPPER" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_WA_LOWER" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_TH_LOWER" then
				result = "BasicToken";
			elseif inputItemId == "Unique_RgEvent_Arena_MA_LOWER" then
				result = "BasicToken";
				
				
			else				
				return GetDisassembleOutputByGrade(inputItemId, inputItemLevel, grade);
			end
		end		
		
		
	elseif string.find(inputItemId, "Unique_RgAd_St01") ~= nil then
		-- 아이템 이름에 Unique_RgAd_St01_가 들어 있으면.. 
		
		-- 무기는 라피시움 조각 대신 귀속 변환 연성진을
		if string.find(inputItemId, "_Bind") ~= nil and string.find(inputItemId, "Weapon") ~= nil then 			
			result = "Equipment_RgAd_St01_Weapon";
			
		-- 방어구는 기존대로 
		else
			result = "Equipment_RgAd_St01";
		end			
		
	elseif string.find(inputItemId, "Rg07_QuestStage") ~= nil then
		-- 아이템 이름에 Rg07_QuestStage가 들어 있으면...
		
		-- 전설일 경우 -> 에테라피스를 머금은 장비 -> 코르디스 장비 분쇄와 같은 결과물 획득
		if grade == "LEGENDARY" then
			result = "Special_Rg07_Stage";
			
		-- 아니면 시작형 페루마기온 장비
		else
			result = "Rg07_QuestStage";
		end
		
		local rand = Random();
			
		if rand > 0.95 then                       
			result = result .. "_Jackpot";	
		end
	
	elseif string.find(inputItemId, "Rg08_Br_") ~= nil then		
		return GetSurpressionEquipOutputId(inputItemId);
	
	elseif string.find(inputItemId, "Unique_Rg08_") ~= nil or string.find(inputItemId, "Equip_Rg08_") ~= nil then		
		return GetDoomDesertOutputId(inputItemId, grade);
	
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_Weapon02_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_Weapon02_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_Weapon02_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_SC_Weapon02_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_NO_Weapon02_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_Weapon03_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_Weapon03_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_Weapon03_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_SC_Weapon03_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_NO_Weapon03_A" then
		result = "BasicToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_Weapon01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_Weapon01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_Weapon01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_SC_Weapon01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_NO_Weapon01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_Weapon02_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_Weapon02_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_Weapon02_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_SC_Weapon02_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_NO_Weapon02_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_Weapon03_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_Weapon03_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_Weapon03_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_SC_Weapon03_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_NO_Weapon03_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_UPPER01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_UPPER01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_UPPER01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_LOWER01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_LOWER01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_LOWER01_B" then
		result = "RareToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_Weapon01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_Weapon01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_Weapon01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_SC_Weapon01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_NO_Weapon01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_Weapon02_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_Weapon02_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_Weapon02_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_SC_Weapon02_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_NO_Weapon02_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_Weapon03_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_Weapon03_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_Weapon03_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_SC_Weapon03_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_NO_Weapon03_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_UPPER01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_UPPER01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_UPPER01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_WA_LOWER01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_TH_LOWER01_C" then
		result = "LegendToken";
	elseif inputItemId == "UniqueShopping_RgEvent_Arena_MA_LOWER01_C" then
		result = "LegendToken";
		
	elseif string.find(inputItemId, "BossEquip") ~= nil then
		-- 아이템 이름에 BossEquip가 들어 있으면.. 
		return GetDisassembleBossEquip(inputItemLevel);
		
	elseif inputItemId == "Quest_Guide_Disassemble_TH_Weapon" then
		result = "Quest_Guide_Disassemble";

		
	elseif inputItemId == "TreasureBox_3" then
		-- 3지역 보물 상자
		local rand = Random();
		if rand < 0.478125 then
			result = "TreasureBox_3_01";
		elseif rand < 0.95625 then
			result = "TreasureBox_3_02";
		elseif rand < 0.978125 then
			result = "TreasureBox_3_03";
		else
			result = "TreasureBox_3_04";
		end
	
	elseif inputItemId == "TreasureBox_4_1" then
		-- 4지역 보물 상자
		local rand = Random();
		if rand < 0.302875 then
			result = "TreasureBox_4_01";
		elseif rand < 0.60575 then
			result = "TreasureBox_4_02";
		elseif rand < 0.627625 then
			result = "TreasureBox_4_03";
		elseif rand < 0.6495 then
			result = "TreasureBox_4_04";
		elseif rand < 0.708125 then
			result = "TreasureBox_4_05";
		elseif rand < 0.995375 then
			result = "TreasureBox_4_06";
		elseif rand < 0.996875 then
			result = "TreasureBox_4_07";
		elseif rand < 0.9985 then
			result = "TreasureBox_4_08";
		else
			result = "TreasureBox_4_09";
		end
		
	elseif inputItemId == "TreasureBox_5" then
		-- 5지역 보물 상자
		local rand = Random();
		if rand < 0.36925 then
			result = "TreasureBox_5_01";
		elseif rand < 0.7385 then
			result = "TreasureBox_5_02";
		elseif rand < 0.760375 then
			result = "TreasureBox_5_03";
		elseif rand < 0.78225 then
			result = "TreasureBox_5_04";
		elseif rand < 0.808625 then
			result = "TreasureBox_5_05";
		elseif rand < 0.817375 then
			result = "TreasureBox_5_06";
		elseif rand < 0.923 then
			result = "TreasureBox_5_07";
		elseif rand < 0.958125 then
			result = "TreasureBox_5_08";
		elseif rand < 0.95975 then
			result = "TreasureBox_5_09";
		elseif rand < 0.960625 then
			result = "TreasureBox_5_10";
		elseif rand < 0.995375 then
			result = "TreasureBox_5_11";
		elseif rand < 0.996875 then
			result = "TreasureBox_5_12";
		elseif rand < 0.9985 then
			result = "TreasureBox_5_13";
		else
			result = "TreasureBox_5_14";
		end

	elseif inputItemId == "TreasureBox_1a" then
		-- 1a지역 보물 상자
		local rand = Random();
		if rand < 0.407 then
			result = "TreasureBox_1a_01";
		elseif rand < 0.814 then
			result = "TreasureBox_1a_02";
		elseif rand < 0.835875 then
			result = "TreasureBox_1a_03";
		elseif rand < 0.85775 then
			result = "TreasureBox_1a_04";
		elseif rand < 0.88275 then
			result = "TreasureBox_1a_05";
		elseif rand < 0.891125 then
			result = "TreasureBox_1a_06";
		elseif rand < 0.943875 then
			result = "TreasureBox_1a_07";
		elseif rand < 0.977375 then
			result = "TreasureBox_1a_08";
		elseif rand < 0.978875 then
			result = "TreasureBox_1a_09";
		elseif rand < 0.979875 then
			result = "TreasureBox_1a_10";
		elseif rand < 0.981375 then
			result = "TreasureBox_1a_11";
		elseif rand < 0.982375 then
			result = "TreasureBox_1a_12";
		elseif rand < 0.995375 then
			result = "TreasureBox_1a_13";
		elseif rand < 0.996875 then
			result = "TreasureBox_1a_14";
		elseif rand < 0.9985 then
			result = "TreasureBox_1a_15";
		else
			result = "TreasureBox_1a_16";
		end
	
	elseif inputItemId == "TreasureBox_6" then
		-- 6지역 보물 상자
		local rand = Random();
		if rand < 0.38175 then
			result = "TreasureBox_6_01";
		elseif rand < 0.7635 then
			result = "TreasureBox_6_02";
		elseif rand < 0.785375 then
			result = "TreasureBox_6_03";
		elseif rand < 0.80725 then
			result = "TreasureBox_6_04";
		elseif rand < 0.834 then
			result = "TreasureBox_6_05";
		elseif rand < 0.846 then
			result = "TreasureBox_6_06";
		elseif rand < 0.931 then
			result = "TreasureBox_6_07";
		elseif rand < 0.975625 then
			result = "TreasureBox_6_08";
		elseif rand < 0.97875 then
			result = "TreasureBox_6_09";
		elseif rand < 0.981625 then
			result = "TreasureBox_6_10";
		elseif rand < 0.98475 then
			result = "TreasureBox_6_11";
		elseif rand < 0.9875 then
			result = "TreasureBox_6_12";
		elseif rand < 0.995375 then
			result = "TreasureBox_6_13";
		elseif rand < 0.996875 then
			result = "TreasureBox_6_14";
		elseif rand < 0.9985 then
			result = "TreasureBox_6_15";
		else
			result = "TreasureBox_6_16";
		end
	
	elseif inputItemId == "TreasureBox_5a" then
		-- 5a지역 보물 상자
		local rand = Random();
		if rand < 0.369 then
			result = "TreasureBox_5a_01";
		elseif rand < 0.738 then
			result = "TreasureBox_5a_02";
		elseif rand < 0.759875 then
			result = "TreasureBox_5a_03";
		elseif rand < 0.78175 then
			result = "TreasureBox_5a_04";
		elseif rand < 0.80725 then
			result = "TreasureBox_5a_05";
		elseif rand < 0.818625 then
			result = "TreasureBox_5a_06";
		elseif rand < 0.9305 then
			result = "TreasureBox_5a_07";
		elseif rand < 0.973125 then
			result = "TreasureBox_5a_08";
		elseif rand < 0.97625 then
			result = "TreasureBox_5a_09";
		elseif rand < 0.979 then
			result = "TreasureBox_5a_10";
		elseif rand < 0.982125 then
			result = "TreasureBox_5a_11";
		elseif rand < 0.985 then
			result = "TreasureBox_5a_12";
		elseif rand < 0.995375 then
			result = "TreasureBox_5a_13";
		elseif rand < 0.996875 then
			result = "TreasureBox_5a_14";
		elseif rand < 0.9985 then
			result = "TreasureBox_5a_15";
		else
			result = "TreasureBox_5a_16";
		end
	
	elseif inputItemId == "TreasureBox_4a" then
		-- 4a지역 보물 상자
		local rand = Random();
		if rand < 0.3285 then
			result = "TreasureBox_4a_01";
		elseif rand < 0.657 then
			result = "TreasureBox_4a_02";
		elseif rand < 0.678875 then
			result = "TreasureBox_4a_03";
		elseif rand < 0.70075 then
			result = "TreasureBox_4a_04";
		elseif rand < 0.754375 then
			result = "TreasureBox_4a_05";
		elseif rand < 0.76725 then
			result = "TreasureBox_4a_06";
		elseif rand < 0.901 then
			result = "TreasureBox_4a_07";
		elseif rand < 0.955625 then
			result = "TreasureBox_4a_08";
		elseif rand < 0.961875 then
			result = "TreasureBox_4a_09";
		elseif rand < 0.97025 then
			result = "TreasureBox_4a_10";
		elseif rand < 0.9765 then
			result = "TreasureBox_4a_11";
		elseif rand < 0.985 then
			result = "TreasureBox_4a_12";
		elseif rand < 0.995375 then
			result = "TreasureBox_4a_13";
		elseif rand < 0.996875 then
			result = "TreasureBox_4a_14";
		elseif rand < 0.9985 then
			result = "TreasureBox_4a_15";
		else
			result = "TreasureBox_4a_16";
		end
	
	elseif inputItemId == "TreasureBox_3a" then
		-- 3a지역 보물 상자
		local rand = Random();
		if rand < 0.37325 then
			result = "TreasureBox_3a_01";
		elseif rand < 0.7465 then
			result = "TreasureBox_3a_02";
		elseif rand < 0.774625 then
			result = "TreasureBox_3a_03";
		elseif rand < 0.80275 then
			result = "TreasureBox_3a_04";
		elseif rand < 0.834875 then
			result = "TreasureBox_3a_05";
		elseif rand < 0.842625 then
			result = "TreasureBox_3a_06";
		elseif rand < 0.922875 then
			result = "TreasureBox_3a_07";
		elseif rand < 0.955625 then
			result = "TreasureBox_3a_08";
		elseif rand < 0.961875 then
			result = "TreasureBox_3a_09";
		elseif rand < 0.97025 then
			result = "TreasureBox_3a_10";
		elseif rand < 0.9765 then
			result = "TreasureBox_3a_11";
		elseif rand < 0.985 then
			result = "TreasureBox_3a_12";
		elseif rand < 0.995375 then
			result = "TreasureBox_3a_13";
		elseif rand < 0.996875 then
			result = "TreasureBox_3a_14";
		elseif rand < 0.9985 then
			result = "TreasureBox_3a_15";
		else
			result = "TreasureBox_3a_16";
		end
	
	elseif inputItemId == "TreasureBox_RgEx" then
		-- 만렙지역 보물 상자
		local rand = Random();
		if rand < 0.0625 then
			result = "TreasureBox_RgEx_01";
		elseif rand < 0.2825 then
			result = "TreasureBox_RgEx_02";
		elseif rand < 0.5025 then
			result = "TreasureBox_RgEx_03";
		elseif rand < 0.7225 then
			result = "TreasureBox_RgEx_04";
		elseif rand < 0.9425 then
			result = "TreasureBox_RgEx_05";
		elseif rand < 0.95075 then
			result = "TreasureBox_RgEx_06";
		elseif rand < 0.98825 then
			result = "TreasureBox_RgEx_07";
		elseif rand < 0.996625 then
			result = "TreasureBox_RgEx_08";
		else
			result = "TreasureBox_RgEx_09";
		end	
		
	elseif inputItemId == "Treasure_Rg07"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.8 then
			result = "UniqueTreasure_Rg07_01";
		else
			result = "UniqueTreasure_Rg07_02";
		end
	
	elseif inputItemId == "TreasureBox_DailyWorldQuest" then
		-- 월드 퀘스트 보물 상자
		local rand = Random();
		if rand < 0.0625 then
			result = "TreasureBox_DailyWorldQuest_01";
		elseif rand < 0.296875 then
			result = "TreasureBox_DailyWorldQuest_02";
		elseif rand < 0.53125 then
			result = "TreasureBox_DailyWorldQuest_03";
		elseif rand < 0.765625 then
			result = "TreasureBox_DailyWorldQuest_04";
		else
			result = "TreasureBox_DailyWorldQuest_05";
		end

		
	elseif string.find(inputItemId, "TreasureBox_Ex01") ~= nil then
		-- 아이템 이름에 TreasureBox_Ex01가 들어 있으면..
		result = inputItemId;
		
		local rand = Random()
			
		if rand < 0.00005 then                       
			result = result .. "_Jackpot0005";
		elseif rand < 0.00015 then
			result = result .. "_Jackpot001";
		elseif rand < 0.00065 then
			result = result .. "_Jackpot005";
		elseif rand < 0.00165 then
			result = result .. "_Jackpot01";
		elseif rand < 0.00665 then
			result = result .. "_Jackpot05";
		elseif rand < 0.01665 then
			result = result .. "_Jackpot1";
		elseif rand < 0.07665 then
			result = result .. "_Jackpot7";
		elseif rand < 0.12665 then
			result = result .. "_Jackpot5";
		elseif rand < 0.37665 then
			result = result .. "_Jackpot25";
		elseif rand < 0.67665 then
			result = result .. "_Jackpot30";	
		end

	elseif inputItemId == "TreasureBox_7" then
		-- 코르디스(7지역) 보물상자
		local rand = Random();
		if rand < 0.273 then
			result = "TreasureBox_7_01";
		elseif rand < 0.308 then
			result = "TreasureBox_7_02";
		elseif rand < 0.336125 then
			result = "TreasureBox_7_03";
		elseif rand < 0.36425 then
			result = "TreasureBox_7_04";
		elseif rand < 0.42675 then
			result = "TreasureBox_7_05";
		elseif rand < 0.48925 then
			result = "TreasureBox_7_06";
		elseif rand < 0.5 then
			result = "TreasureBox_7_07";
		else
			result = "TreasureBox_7_08";
		end

	
	-- 카탈라피스	
	elseif string.find(inputItemId, "Catalapis") ~= nil then	
		local rand = Random();
	
		-- 하급인 경우
		if grade == "LOW" then
			result = "Break_LOW_Catalapis_01";
			
			if rand > 1 - 0.12 then
				result = result .. "_Jackpot";
			end			
		-- 중급인 경우
		elseif grade == "MIDDLE" then
			result = "Break_MIDDLE_Catalapis_01";
			
			if rand > 1 - 0.12 then
				result = result .. "_Jackpot";
			end						
		-- 상급인 경우
		elseif grade == "HIGH" then
			result = "Break_HIGH_Catalapis_01";
			
			if rand > 1 - 0.12 then
				result = result .. "_Jackpot";
			end						
		-- 희귀인 경우
		elseif grade == "RARE" then
			result = "Break_RARE_Catalapis_01";
			
			if rand > 1 - 0.12 then
				result = result .. "_Jackpot";
			end						
		-- 전설인 경우
		elseif grade == "LEGENDARY" then
			result = "Break_LEGENDARY_Catalapis_01";
			
			if rand > 1 - 0.12 then
				result = result .. "_Jackpot";
			end	
		elseif grade == "MYTH" then
			result = "Break_MYTH_Catalapis_01";
			
			if rand > 1 - 0.12 then
				result = result .. "_Jackpot";
			end	
		-- 천상인 경우
		elseif grade == "HEAVEN" then
			if string.find(inputItemId, "HEAVEN_CS") then
				result = "Break_HEAVEN_CS_Catalapis_01";
				
				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end
			else
				result = "Break_HEAVEN_SUB_01";

				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end
			end
		end

	-- 주사위	
	elseif string.find(inputItemId, "Eq_Dice") ~= nil then	
		local rand = Random();
	
		-- 하급인 경우
		if grade == "LOW" then
			result = "Break_HIGH_Dice_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end			
		-- 중급인 경우
		elseif grade == "MIDDLE" then
			result = "Break_HIGH_Dice_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end						
		-- 상급인 경우
		elseif grade == "HIGH" then
			result = "Break_HIGH_Dice_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end						
		-- 희귀인 경우
		elseif grade == "RARE" then
			result = "Break_RARE_Dice_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end						
		-- 전설인 경우
		elseif grade == "LEGENDARY" then
			result = "Break_LEGENDARY_Dice_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end
		-- 신화인 경우
		elseif grade == "MYTH" then
			result = "Break_MYTH_Dice_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end
		-- 천상인 경우
		elseif grade == "HEAVEN" then
			if string.find(inputItemId, "HEAVEN_CS") then
				result = "Break_HEAVEN_CS_Dice_01";
				
				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end
			else
				result = "Break_HEAVEN_Dice_01";

				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end		
			end
		end

	-- 허리장비
	elseif string.find(inputItemId, "Eq_Belt") ~= nil then	
		local rand = Random();
	
		-- 하급인 경우
		if grade == "LOW" then
			result = "Break_HIGH_Belt_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end			
		-- 중급인 경우
		elseif grade == "MIDDLE" then
			result = "Break_HIGH_Belt_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end						
		-- 상급인 경우
		elseif grade == "HIGH" then
			result = "Break_HIGH_Belt_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end						
		-- 희귀인 경우
		elseif grade == "RARE" then
			result = "Break_RARE_Belt_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end						
		-- 전설인 경우
		elseif grade == "LEGENDARY" then
			result = "Break_LEGENDARY_Belt_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end
		-- 신화인 경우
		elseif grade == "MYTH" then
			result = "Break_MYTH_Belt_01";
			
			if rand > 1 - 0.1 then
				result = result .. "_Jackpot";
			end
		-- 천상인 경우
		elseif grade == "HEAVEN" then
			if string.find(inputItemId, "Belt_HEAVEN_CS") then
				result = "Break_HEAVEN_CS_Belt_01";
				
				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end
			elseif string.find(inputItemId, "BeltACC_HEAVEN_CS") then
				result = "Break_HEAVEN_CS_BeltACC_01";
				
				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end
			elseif string.find(inputItemId, "BeltAcc_HEAVEN_CS") then
				result = "Break_HEAVEN_CS_BeltACC_01";
				
				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end
			else
				result = "Break_HEAVEN_Belt_01";

				if rand > 1 - 0.1 then
					result = result .. "_Jackpot";
				end
			end
		end	
	
	-- 투기장 아이템 관련
	elseif string.find(inputItemId, "Unique_RgEvent_Arena") ~= nil then
		if string.find(inputItemId, "_Bind") ~= nil then
			-- 아이템 이름에 Unique_RgEvent_Arena 와 _Bind 가 들어 있으면... -> 획득 시 귀속 속성의 대륙제패
			-- 무기는 2개
			if string.find(inputItemId, "Weapon") ~= nil then
				result = "BindChange2";
			-- 방어구는 1개
			else
				result = "BindChange1";					
			end
		-- 투기장 주화	
		else
			-- ID 맨 끝에 숫자가 붙어 있으면 대륙제패
			if string.find(inputItemId, "01") ~= nil or string.find(inputItemId, "02") ~= nil or string.find(inputItemId, "03") ~= nil then
				return GetDisassembleOutputByGrade(inputItemId, inputItemLevel, grade);			
			-- 없으면 도전자 장비
			else
				result = "BasicToken";				
			end
		end		
		
	-- 아이템 이름에 Unique_RgAd_St01_가 들어 있으면... -> 호타트 장비
	elseif string.find(inputItemId, "Unique_RgAd_St01") ~= nil then		
		-- 획득 시 귀속인 호타트 무기는 라피시움 조각 대신 귀속 변환 연성진을
		if string.find(inputItemId, "_Bind") ~= nil and string.find(inputItemId, "Weapon") ~= nil then 			
			result = "BindChange2";
			
		-- 그 외엔 일반적인 분쇄 처리 
		else
			return GetDisassembleOutputByGrade(inputItemId, inputItemLevel, grade);
		end			
		
	elseif string.find(inputItemId, "Rg07_QuestStage") ~= nil then
		-- 아이템 이름에 Rg07_QuestStage가 들어 있으면...
		
		-- 전설일 경우 -> 에테라피스를 머금은 장비 -> 코르디스 장비 분쇄와 같은 결과물 획득
		if grade == "LEGENDARY" then
			result = "Special_Rg07_Stage";
			
		-- 아니면 시작형 페루마기온 장비
		else
			result = "Rg07_QuestStage";
		end
		
		local rand = Random();
			
		if rand > 0.95 then                       
			result = result .. "_Jackpot";	
		end
		
	--스킬 강화 장비(2단 진화 장비일 경우)
	elseif string.find(inputItemId, "Unique_OneSector2") ~= nil then		
		local rand = Random();
		-- 무기인 경우
		if string.find(inputItemId, "WEAPON") ~= nil then
			if rand < 0.8 then
				result = "Break_Skill_Weapon_2A";
			else
				result = "Break_Skill_Weapon_2B";
			end
		-- 방어구인 경우
		elseif string.find(inputItemId, "HEAD") ~= nil or string.find(inputItemId, "UPPER") ~= nil or string.find(inputItemId, "LOWER") ~= nil or string.find(inputItemId, "HAND") ~= nil or string.find(inputItemId, "FOOT") ~= nil then
			if rand < 0.8 then
				result = "Break_Skill_Armor_2A";
			else
				result = "Break_Skill_Armor_2B";
			end
		-- 악세서리인 경우
		elseif string.find(inputItemId, "RING") ~= nil or string.find(inputItemId, "NECKLACE") ~= nil or string.find(inputItemId, "EARRING") ~= nil then
			if rand < 0.8 then
				result = "Break_Skill_Accessory_2A";
			else
				result = "Break_Skill_Accessory_2B";
			end
		end
	
	--스킬 강화 장비(3~7단 진화 장비일 경우)
	elseif string.find(inputItemId, "Unique_OneSector3") ~= nil or string.find(inputItemId, "UniqueDrop_OneSector3") ~= nil or string.find(inputItemId, "Unique_OneSector4") ~= nil or string.find(inputItemId, "Unique_OneSector5") ~= nil or string.find(inputItemId, "Unique_OneSector6") ~= nil or string.find(inputItemId, "Unique_OneSector7") ~= nil then
		local rand = Random();
		-- 무기인 경우
		if string.find(inputItemId, "WEAPON") ~= nil then
			if rand < 0.8 then
				result = "Break_Skill_Weapon_3A";
			else
				result = "Break_Skill_Weapon_3B";
			end
		-- 방어구인 경우
		elseif string.find(inputItemId, "HEAD") ~= nil or string.find(inputItemId, "UPPER") ~= nil or string.find(inputItemId, "LOWER") ~= nil or string.find(inputItemId, "HAND") ~= nil or string.find(inputItemId, "FOOT") ~= nil then
			if rand < 0.8 then
				result = "Break_Skill_Armor_3A";
			else
				result = "Break_Skill_Armor_3B";
			end
		-- 악세서리인 경우
		elseif string.find(inputItemId, "RING") ~= nil or string.find(inputItemId, "NECKLACE") ~= nil or string.find(inputItemId, "EARRING") ~= nil then
			if rand < 0.8 then
				result = "Break_Skill_Accessory_3A";
			else
				result = "Break_Skill_Accessory_3B";
			end
		end
	
	--껍데기 장비일 경우
	elseif string.find(inputItemId, "Unique_Defalut") ~= nil then
		local rand = Random();
		-- 무기인 경우
		if string.find(inputItemId, "WEAPON") ~= nil then
			result = "Break_Tier_Default_0A";
		-- 방어구인 경우
		elseif string.find(inputItemId, "HEAD") ~= nil or string.find(inputItemId, "UPPER") ~= nil or string.find(inputItemId, "LOWER") ~= nil or string.find(inputItemId, "HAND") ~= nil or string.find(inputItemId, "FOOT") ~= nil then
			result = "Break_Tier_Default_1A";
		-- 악세서리인 경우
		elseif string.find(inputItemId, "RING") ~= nil or string.find(inputItemId, "NECKLACE") ~= nil or string.find(inputItemId, "EARRING") ~= nil then
			result = "Break_Tier_Default_2A";
		end
	
    --2013.10.08 할로윈 이벤트 상자 구성
	elseif inputItemId == "Event_Halloween_TreasureBox_15_1"  then

		result = inputItemId;
		local rand = Random()

        if rand < 0.03 then
            result = result .. "_1";
        elseif rand < 0.08561 then
            result = result .. "_2";
        elseif rand < 0.14122 then
            result = result .. "_3";
        elseif rand < 0.19683 then
            result = result .. "_4";
        elseif rand < 0.25244 then
            result = result .. "_5";
        elseif rand < 0.30805 then
            result = result .. "_6";
        elseif rand < 0.36366 then
            result = result .. "_7";
        elseif rand < 0.41927 then
            result = result .. "_8";
        elseif rand < 0.47488 then
            result = result .. "_9";
        elseif rand < 0.53116 then
            result = result .. "_10";
        elseif rand < 0.58744 then
            result = result .. "_11";
        elseif rand < 0.64372 then
            result = result .. "_12";
        elseif rand < 0.7 then
            result = result .. "_13";
        else 
            result = result .. "_14";
        end

	elseif inputItemId == "Event_Halloween_TreasureBox_15_2"  then

		result = inputItemId;
		local rand = Random()

        if rand < 0.05312 then
            result = result .. "_1";
        elseif rand < 0.10624 then
            result = result .. "_2";
        elseif rand < 0.15936 then
            result = result .. "_3";
        elseif rand < 0.21248 then
            result = result .. "_4";
        elseif rand < 0.2656 then
            result = result .. "_5";
        elseif rand < 0.31872 then
            result = result .. "_6";
        elseif rand < 0.37184 then
            result = result .. "_7";
        elseif rand < 0.42496 then
            result = result .. "_8";
        elseif rand < 0.47872 then
            result = result .. "_9";
        elseif rand < 0.53248 then
            result = result .. "_10";
        elseif rand < 0.58624 then
            result = result .. "_11";
        elseif rand < 0.64 then
            result = result .. "_12";
        elseif rand < 0.7 then
            result = result .. "_13";
        else 
            result = result .. "_14";
        end

	elseif inputItemId == "Event_Halloween_TreasureBox_15_3"  then

		result = inputItemId;
		local rand = Random()

        if rand < 0.0498 then
            result = result .. "_1";
        elseif rand < 0.0996 then
            result = result .. "_2";
        elseif rand < 0.1494 then
            result = result .. "_3";
        elseif rand < 0.1992 then
            result = result .. "_4";
        elseif rand < 0.249 then
            result = result .. "_5";
        elseif rand < 0.2988 then
            result = result .. "_6";
        elseif rand < 0.3486 then
            result = result .. "_7";
        elseif rand < 0.3984 then
            result = result .. "_8";
        elseif rand < 0.4488 then
            result = result .. "_9";
        elseif rand < 0.4992 then
            result = result .. "_10";
        elseif rand < 0.5496 then
            result = result .. "_11";
        elseif rand < 0.6 then
            result = result .. "_12";
        elseif rand < 0.7 then
            result = result .. "_13";
        else 
            result = result .. "_14";
        end

	elseif inputItemId == "Event_Halloween_TreasureBox_15_4"  then

		result = inputItemId;
		local rand = Random()

        if rand < 0.0415 then
            result = result .. "_1";
        elseif rand < 0.083 then
            result = result .. "_2";
        elseif rand < 0.1245 then
            result = result .. "_3";
        elseif rand < 0.166 then
            result = result .. "_4";
        elseif rand < 0.2075 then
            result = result .. "_5";
        elseif rand < 0.249 then
            result = result .. "_6";
        elseif rand < 0.2905 then
            result = result .. "_7";
        elseif rand < 0.332 then
            result = result .. "_8";
        elseif rand < 0.374 then
            result = result .. "_9";
        elseif rand < 0.416 then
            result = result .. "_10";
        elseif rand < 0.458 then
            result = result .. "_11";
        elseif rand < 0.5 then
            result = result .. "_12";
        elseif rand < 0.7 then
            result = result .. "_13";
        else 
            result = result .. "_14";
        end

	elseif inputItemId == "Event_Halloween_TreasureBox_15_5"  then

		result = inputItemId;
		local rand = Random()

        if rand < 0.02075 then
            result = result .. "_1";
        elseif rand < 0.0415 then
            result = result .. "_2";
        elseif rand < 0.06225 then
            result = result .. "_3";
        elseif rand < 0.083 then
            result = result .. "_4";
        elseif rand < 0.10375 then
            result = result .. "_5";
        elseif rand < 0.1245 then
            result = result .. "_6";
        elseif rand < 0.14525 then
            result = result .. "_7";
        elseif rand < 0.166 then
            result = result .. "_8";
        elseif rand < 0.187 then
            result = result .. "_9";
        elseif rand < 0.208 then
            result = result .. "_10";
        elseif rand < 0.229 then
            result = result .. "_11";
        elseif rand < 0.25 then
            result = result .. "_12";
        else 
            result = result .. "_13";
        end

	elseif inputItemId == "Event_Halloween_TreasureBox_30_1"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00027403 then
			result = result .. "_1";
		elseif rand < 0.00054806 then
			result = result .. "_2";
		elseif rand < 0.00089914 then
			result = result .. "_3";
		elseif rand < 0.00125022 then
			result = result .. "_4";
		elseif rand < 0.0016013 then
			result = result .. "_5";
		elseif rand < 0.00218621 then
			result = result .. "_6";
		elseif rand < 0.00306391 then
			result = result .. "_7";
		elseif rand < 0.00394161 then
			result = result .. "_8";
		elseif rand < 0.00481931 then
			result = result .. "_9";
		elseif rand < 0.00569701 then
			result = result .. "_10";
		elseif rand < 0.00657471 then
			result = result .. "_11";
		elseif rand < 0.00923327 then
			result = result .. "_12";
		elseif rand < 0.01215782 then
			result = result .. "_13";
		elseif rand < 0.01566728 then
			result = result .. "_14";
		elseif rand < 0.01917674 then
			result = result .. "_15";
		elseif rand < 0.0226862 then
			result = result .. "_16";
		elseif rand < 0.02707336 then
			result = result .. "_17";
		elseif rand < 0.03146052 then
			result = result .. "_18";
		elseif rand < 0.03584768 then
			result = result .. "_19";
		elseif rand < 0.04023484 then
			result = result .. "_20";
		elseif rand < 0.044622 then
			result = result .. "_21";
		elseif rand < 0.054622 then
			result = result .. "_22";
		elseif rand < 0.06854929 then
			result = result .. "_23";
		elseif rand < 0.08380787 then
			result = result .. "_24";
		elseif rand < 0.09947515 then
			result = result .. "_25";
		elseif rand < 0.11947515 then
			result = result .. "_26";
		elseif rand < 0.14140961 then
			result = result .. "_27";
		elseif rand < 0.16334407 then
			result = result .. "_28";
		elseif rand < 0.23123718 then
			result = result .. "_29";
		elseif rand < 0.432 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_30_2"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00026176 then
			result = result .. "_1";
		elseif rand < 0.00052352 then
			result = result .. "_2";
		elseif rand < 0.00085888 then
			result = result .. "_3";
		elseif rand < 0.00119424 then
			result = result .. "_4";
		elseif rand < 0.0015296 then
			result = result .. "_5";
		elseif rand < 0.00208832 then
			result = result .. "_6";
		elseif rand < 0.00292672 then
			result = result .. "_7";
		elseif rand < 0.00376512 then
			result = result .. "_8";
		elseif rand < 0.00460352 then
			result = result .. "_9";
		elseif rand < 0.00544192 then
			result = result .. "_10";
		elseif rand < 0.00628032 then
			result = result .. "_11";
		elseif rand < 0.00881984 then
			result = result .. "_12";
		elseif rand < 0.01161344 then
			result = result .. "_13";
		elseif rand < 0.01496576 then
			result = result .. "_14";
		elseif rand < 0.01831808 then
			result = result .. "_15";
		elseif rand < 0.0216704 then
			result = result .. "_16";
		elseif rand < 0.02586112 then
			result = result .. "_17";
		elseif rand < 0.03005184 then
			result = result .. "_18";
		elseif rand < 0.03424256 then
			result = result .. "_19";
		elseif rand < 0.03843328 then
			result = result .. "_20";
		elseif rand < 0.042624 then
			result = result .. "_21";
		elseif rand < 0.05592768 then
			result = result .. "_22";
		elseif rand < 0.07050304 then
			result = result .. "_23";
		elseif rand < 0.0854688 then
			result = result .. "_24";
		elseif rand < 0.1054688 then
			result = result .. "_25";
		elseif rand < 0.12642112 then
			result = result .. "_26";
		elseif rand < 0.14737344 then
			result = result .. "_27";
		elseif rand < 0.18737344 then
			result = result .. "_28";
		elseif rand < 0.25222656 then
			result = result .. "_29";
		elseif rand < 0.444 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_30_3"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.0002454 then
			result = result .. "_1";
		elseif rand < 0.0004908 then
			result = result .. "_2";
		elseif rand < 0.0008052 then
			result = result .. "_3";
		elseif rand < 0.0011196 then
			result = result .. "_4";
		elseif rand < 0.001434 then
			result = result .. "_5";
		elseif rand < 0.0019578 then
			result = result .. "_6";
		elseif rand < 0.0027438 then
			result = result .. "_7";
		elseif rand < 0.0035298 then
			result = result .. "_8";
		elseif rand < 0.0043158 then
			result = result .. "_9";
		elseif rand < 0.0051018 then
			result = result .. "_10";
		elseif rand < 0.0058878 then
			result = result .. "_11";
		elseif rand < 0.0082686 then
			result = result .. "_12";
		elseif rand < 0.0108876 then
			result = result .. "_13";
		elseif rand < 0.0140304 then
			result = result .. "_14";
		elseif rand < 0.0171732 then
			result = result .. "_15";
		elseif rand < 0.020316 then
			result = result .. "_16";
		elseif rand < 0.0242448 then
			result = result .. "_17";
		elseif rand < 0.0281736 then
			result = result .. "_18";
		elseif rand < 0.0321024 then
			result = result .. "_19";
		elseif rand < 0.0360312 then
			result = result .. "_20";
		elseif rand < 0.03996 then
			result = result .. "_21";
		elseif rand < 0.0524322 then
			result = result .. "_22";
		elseif rand < 0.0660966 then
			result = result .. "_23";
		elseif rand < 0.080127 then
			result = result .. "_24";
		elseif rand < 0.0997698 then
			result = result .. "_25";
		elseif rand < 0.1194126 then
			result = result .. "_26";
		elseif rand < 0.1694126 then
			result = result .. "_27";
		elseif rand < 0.2194126 then
			result = result .. "_28";
		elseif rand < 0.2802124 then
			result = result .. "_29";
		elseif rand < 0.46 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_30_4"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.0002045 then
			result = result .. "_1";
		elseif rand < 0.000409 then
			result = result .. "_2";
		elseif rand < 0.000671 then
			result = result .. "_3";
		elseif rand < 0.000933 then
			result = result .. "_4";
		elseif rand < 0.001195 then
			result = result .. "_5";
		elseif rand < 0.0016315 then
			result = result .. "_6";
		elseif rand < 0.0022865 then
			result = result .. "_7";
		elseif rand < 0.0029415 then
			result = result .. "_8";
		elseif rand < 0.0035965 then
			result = result .. "_9";
		elseif rand < 0.0042515 then
			result = result .. "_10";
		elseif rand < 0.0049065 then
			result = result .. "_11";
		elseif rand < 0.0068905 then
			result = result .. "_12";
		elseif rand < 0.009073 then
			result = result .. "_13";
		elseif rand < 0.011692 then
			result = result .. "_14";
		elseif rand < 0.014311 then
			result = result .. "_15";
		elseif rand < 0.01693 then
			result = result .. "_16";
		elseif rand < 0.020204 then
			result = result .. "_17";
		elseif rand < 0.023478 then
			result = result .. "_18";
		elseif rand < 0.026752 then
			result = result .. "_19";
		elseif rand < 0.030026 then
			result = result .. "_20";
		elseif rand < 0.0333 then
			result = result .. "_21";
		elseif rand < 0.0436935 then
			result = result .. "_22";
		elseif rand < 0.0550805 then
			result = result .. "_23";
		elseif rand < 0.0667725 then
			result = result .. "_24";
		elseif rand < 0.0831415 then
			result = result .. "_25";
		elseif rand < 0.0995105 then
			result = result .. "_26";
		elseif rand < 0.150177 then
			result = result .. "_27";
		elseif rand < 0.250177 then
			result = result .. "_28";
		elseif rand < 0.350177 then
			result = result .. "_29";
		elseif rand < 0.5 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_30_5"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00010225 then
			result = result .. "_1";
		elseif rand < 0.0002045 then
			result = result .. "_2";
		elseif rand < 0.0003355 then
			result = result .. "_3";
		elseif rand < 0.0004665 then
			result = result .. "_4";
		elseif rand < 0.0005975 then
			result = result .. "_5";
		elseif rand < 0.00081575 then
			result = result .. "_6";
		elseif rand < 0.00114325 then
			result = result .. "_7";
		elseif rand < 0.00147075 then
			result = result .. "_8";
		elseif rand < 0.00179825 then
			result = result .. "_9";
		elseif rand < 0.00212575 then
			result = result .. "_10";
		elseif rand < 0.00245325 then
			result = result .. "_11";
		elseif rand < 0.00344525 then
			result = result .. "_12";
		elseif rand < 0.0045365 then
			result = result .. "_13";
		elseif rand < 0.005846 then
			result = result .. "_14";
		elseif rand < 0.0071555 then
			result = result .. "_15";
		elseif rand < 0.008465 then
			result = result .. "_16";
		elseif rand < 0.010102 then
			result = result .. "_17";
		elseif rand < 0.011739 then
			result = result .. "_18";
		elseif rand < 0.013376 then
			result = result .. "_19";
		elseif rand < 0.015013 then
			result = result .. "_20";
		elseif rand < 0.01665 then
			result = result .. "_21";
		elseif rand < 0.02184675 then
			result = result .. "_22";
		elseif rand < 0.02754025 then
			result = result .. "_23";
		elseif rand < 0.03338625 then
			result = result .. "_24";
		elseif rand < 0.04157075 then
			result = result .. "_25";
		elseif rand < 0.04975525 then
			result = result .. "_26";
		elseif rand < 0.0750885 then
			result = result .. "_27";
		elseif rand < 0.15 then
			result = result .. "_28";
		elseif rand < 0.25 then
			result = result .. "_29";
		elseif rand < 0.5 then
			result = result .. "_30";
		else
			result = result .. "_31";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_40_1"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00027403 then
			result = result .. "_1";
		elseif rand < 0.00054806 then
			result = result .. "_2";
		elseif rand < 0.00089914 then
			result = result .. "_3";
		elseif rand < 0.00125022 then
			result = result .. "_4";
		elseif rand < 0.0016013 then
			result = result .. "_5";
		elseif rand < 0.00218621 then
			result = result .. "_6";
		elseif rand < 0.00306391 then
			result = result .. "_7";
		elseif rand < 0.00394161 then
			result = result .. "_8";
		elseif rand < 0.00481931 then
			result = result .. "_9";
		elseif rand < 0.00569701 then
			result = result .. "_10";
		elseif rand < 0.00657471 then
			result = result .. "_11";
		elseif rand < 0.00923327 then
			result = result .. "_12";
		elseif rand < 0.01215782 then
			result = result .. "_13";
		elseif rand < 0.01566728 then
			result = result .. "_14";
		elseif rand < 0.01917674 then
			result = result .. "_15";
		elseif rand < 0.0226862 then
			result = result .. "_16";
		elseif rand < 0.02707336 then
			result = result .. "_17";
		elseif rand < 0.03146052 then
			result = result .. "_18";
		elseif rand < 0.03584768 then
			result = result .. "_19";
		elseif rand < 0.04023484 then
			result = result .. "_20";
		elseif rand < 0.044622 then
			result = result .. "_21";
		elseif rand < 0.054622 then
			result = result .. "_22";
		elseif rand < 0.06854929 then
			result = result .. "_23";
		elseif rand < 0.08380787 then
			result = result .. "_24";
		elseif rand < 0.09947515 then
			result = result .. "_25";
		elseif rand < 0.11947515 then
			result = result .. "_26";
		elseif rand < 0.14140961 then
			result = result .. "_27";
		elseif rand < 0.16334407 then
			result = result .. "_28";
		elseif rand < 0.23123718 then
			result = result .. "_29";
		elseif rand < 0.432 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_40_2"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00026176 then
			result = result .. "_1";
		elseif rand < 0.00052352 then
			result = result .. "_2";
		elseif rand < 0.00085888 then
			result = result .. "_3";
		elseif rand < 0.00119424 then
			result = result .. "_4";
		elseif rand < 0.0015296 then
			result = result .. "_5";
		elseif rand < 0.00208832 then
			result = result .. "_6";
		elseif rand < 0.00292672 then
			result = result .. "_7";
		elseif rand < 0.00376512 then
			result = result .. "_8";
		elseif rand < 0.00460352 then
			result = result .. "_9";
		elseif rand < 0.00544192 then
			result = result .. "_10";
		elseif rand < 0.00628032 then
			result = result .. "_11";
		elseif rand < 0.00881984 then
			result = result .. "_12";
		elseif rand < 0.01161344 then
			result = result .. "_13";
		elseif rand < 0.01496576 then
			result = result .. "_14";
		elseif rand < 0.01831808 then
			result = result .. "_15";
		elseif rand < 0.0216704 then
			result = result .. "_16";
		elseif rand < 0.02586112 then
			result = result .. "_17";
		elseif rand < 0.03005184 then
			result = result .. "_18";
		elseif rand < 0.03424256 then
			result = result .. "_19";
		elseif rand < 0.03843328 then
			result = result .. "_20";
		elseif rand < 0.042624 then
			result = result .. "_21";
		elseif rand < 0.05592768 then
			result = result .. "_22";
		elseif rand < 0.07050304 then
			result = result .. "_23";
		elseif rand < 0.0854688 then
			result = result .. "_24";
		elseif rand < 0.1054688 then
			result = result .. "_25";
		elseif rand < 0.12642112 then
			result = result .. "_26";
		elseif rand < 0.14737344 then
			result = result .. "_27";
		elseif rand < 0.18737344 then
			result = result .. "_28";
		elseif rand < 0.25222656 then
			result = result .. "_29";
		elseif rand < 0.444 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_40_3"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.0002454 then
			result = result .. "_1";
		elseif rand < 0.0004908 then
			result = result .. "_2";
		elseif rand < 0.0008052 then
			result = result .. "_3";
		elseif rand < 0.0011196 then
			result = result .. "_4";
		elseif rand < 0.001434 then
			result = result .. "_5";
		elseif rand < 0.0019578 then
			result = result .. "_6";
		elseif rand < 0.0027438 then
			result = result .. "_7";
		elseif rand < 0.0035298 then
			result = result .. "_8";
		elseif rand < 0.0043158 then
			result = result .. "_9";
		elseif rand < 0.0051018 then
			result = result .. "_10";
		elseif rand < 0.0058878 then
			result = result .. "_11";
		elseif rand < 0.0082686 then
			result = result .. "_12";
		elseif rand < 0.0108876 then
			result = result .. "_13";
		elseif rand < 0.0140304 then
			result = result .. "_14";
		elseif rand < 0.0171732 then
			result = result .. "_15";
		elseif rand < 0.020316 then
			result = result .. "_16";
		elseif rand < 0.0242448 then
			result = result .. "_17";
		elseif rand < 0.0281736 then
			result = result .. "_18";
		elseif rand < 0.0321024 then
			result = result .. "_19";
		elseif rand < 0.0360312 then
			result = result .. "_20";
		elseif rand < 0.03996 then
			result = result .. "_21";
		elseif rand < 0.0524322 then
			result = result .. "_22";
		elseif rand < 0.0660966 then
			result = result .. "_23";
		elseif rand < 0.080127 then
			result = result .. "_24";
		elseif rand < 0.0997698 then
			result = result .. "_25";
		elseif rand < 0.1194126 then
			result = result .. "_26";
		elseif rand < 0.1694126 then
			result = result .. "_27";
		elseif rand < 0.2194126 then
			result = result .. "_28";
		elseif rand < 0.2802124 then
			result = result .. "_29";
		elseif rand < 0.46 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_40_4"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.0002045 then
			result = result .. "_1";
		elseif rand < 0.000409 then
			result = result .. "_2";
		elseif rand < 0.000671 then
			result = result .. "_3";
		elseif rand < 0.000933 then
			result = result .. "_4";
		elseif rand < 0.001195 then
			result = result .. "_5";
		elseif rand < 0.0016315 then
			result = result .. "_6";
		elseif rand < 0.0022865 then
			result = result .. "_7";
		elseif rand < 0.0029415 then
			result = result .. "_8";
		elseif rand < 0.0035965 then
			result = result .. "_9";
		elseif rand < 0.0042515 then
			result = result .. "_10";
		elseif rand < 0.0049065 then
			result = result .. "_11";
		elseif rand < 0.0068905 then
			result = result .. "_12";
		elseif rand < 0.009073 then
			result = result .. "_13";
		elseif rand < 0.011692 then
			result = result .. "_14";
		elseif rand < 0.014311 then
			result = result .. "_15";
		elseif rand < 0.01693 then
			result = result .. "_16";
		elseif rand < 0.020204 then
			result = result .. "_17";
		elseif rand < 0.023478 then
			result = result .. "_18";
		elseif rand < 0.026752 then
			result = result .. "_19";
		elseif rand < 0.030026 then
			result = result .. "_20";
		elseif rand < 0.0333 then
			result = result .. "_21";
		elseif rand < 0.0436935 then
			result = result .. "_22";
		elseif rand < 0.0550805 then
			result = result .. "_23";
		elseif rand < 0.0667725 then
			result = result .. "_24";
		elseif rand < 0.0831415 then
			result = result .. "_25";
		elseif rand < 0.0995105 then
			result = result .. "_26";
		elseif rand < 0.150177 then
			result = result .. "_27";
		elseif rand < 0.250177 then
			result = result .. "_28";
		elseif rand < 0.350177 then
			result = result .. "_29";
		elseif rand < 0.5 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_40_5"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00010225 then
			result = result .. "_1";
		elseif rand < 0.0002045 then
			result = result .. "_2";
		elseif rand < 0.0003355 then
			result = result .. "_3";
		elseif rand < 0.0004665 then
			result = result .. "_4";
		elseif rand < 0.0005975 then
			result = result .. "_5";
		elseif rand < 0.00081575 then
			result = result .. "_6";
		elseif rand < 0.00114325 then
			result = result .. "_7";
		elseif rand < 0.00147075 then
			result = result .. "_8";
		elseif rand < 0.00179825 then
			result = result .. "_9";
		elseif rand < 0.00212575 then
			result = result .. "_10";
		elseif rand < 0.00245325 then
			result = result .. "_11";
		elseif rand < 0.00344525 then
			result = result .. "_12";
		elseif rand < 0.0045365 then
			result = result .. "_13";
		elseif rand < 0.005846 then
			result = result .. "_14";
		elseif rand < 0.0071555 then
			result = result .. "_15";
		elseif rand < 0.008465 then
			result = result .. "_16";
		elseif rand < 0.010102 then
			result = result .. "_17";
		elseif rand < 0.011739 then
			result = result .. "_18";
		elseif rand < 0.013376 then
			result = result .. "_19";
		elseif rand < 0.015013 then
			result = result .. "_20";
		elseif rand < 0.01665 then
			result = result .. "_21";
		elseif rand < 0.02184675 then
			result = result .. "_22";
		elseif rand < 0.02754025 then
			result = result .. "_23";
		elseif rand < 0.03338625 then
			result = result .. "_24";
		elseif rand < 0.04157075 then
			result = result .. "_25";
		elseif rand < 0.04975525 then
			result = result .. "_26";
		elseif rand < 0.0750885 then
			result = result .. "_27";
		elseif rand < 0.15 then
			result = result .. "_28";
		elseif rand < 0.25 then
			result = result .. "_29";
		elseif rand < 0.5 then
			result = result .. "_30";
		else
			result = result .. "_31";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_50_1"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00027403 then
			result = result .. "_1";
		elseif rand < 0.00054806 then
			result = result .. "_2";
		elseif rand < 0.00089914 then
			result = result .. "_3";
		elseif rand < 0.00125022 then
			result = result .. "_4";
		elseif rand < 0.0016013 then
			result = result .. "_5";
		elseif rand < 0.00218621 then
			result = result .. "_6";
		elseif rand < 0.00306391 then
			result = result .. "_7";
		elseif rand < 0.00394161 then
			result = result .. "_8";
		elseif rand < 0.00481931 then
			result = result .. "_9";
		elseif rand < 0.00569701 then
			result = result .. "_10";
		elseif rand < 0.00657471 then
			result = result .. "_11";
		elseif rand < 0.00923327 then
			result = result .. "_12";
		elseif rand < 0.01215782 then
			result = result .. "_13";
		elseif rand < 0.01566728 then
			result = result .. "_14";
		elseif rand < 0.01917674 then
			result = result .. "_15";
		elseif rand < 0.0226862 then
			result = result .. "_16";
		elseif rand < 0.02707336 then
			result = result .. "_17";
		elseif rand < 0.03146052 then
			result = result .. "_18";
		elseif rand < 0.03584768 then
			result = result .. "_19";
		elseif rand < 0.04023484 then
			result = result .. "_20";
		elseif rand < 0.044622 then
			result = result .. "_21";
		elseif rand < 0.054622 then
			result = result .. "_22";
		elseif rand < 0.06854929 then
			result = result .. "_23";
		elseif rand < 0.08380787 then
			result = result .. "_24";
		elseif rand < 0.09947515 then
			result = result .. "_25";
		elseif rand < 0.11947515 then
			result = result .. "_26";
		elseif rand < 0.14140961 then
			result = result .. "_27";
		elseif rand < 0.16334407 then
			result = result .. "_28";
		elseif rand < 0.23123718 then
			result = result .. "_29";
		elseif rand < 0.432 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_50_2"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00026176 then
			result = result .. "_1";
		elseif rand < 0.00052352 then
			result = result .. "_2";
		elseif rand < 0.00085888 then
			result = result .. "_3";
		elseif rand < 0.00119424 then
			result = result .. "_4";
		elseif rand < 0.0015296 then
			result = result .. "_5";
		elseif rand < 0.00208832 then
			result = result .. "_6";
		elseif rand < 0.00292672 then
			result = result .. "_7";
		elseif rand < 0.00376512 then
			result = result .. "_8";
		elseif rand < 0.00460352 then
			result = result .. "_9";
		elseif rand < 0.00544192 then
			result = result .. "_10";
		elseif rand < 0.00628032 then
			result = result .. "_11";
		elseif rand < 0.00881984 then
			result = result .. "_12";
		elseif rand < 0.01161344 then
			result = result .. "_13";
		elseif rand < 0.01496576 then
			result = result .. "_14";
		elseif rand < 0.01831808 then
			result = result .. "_15";
		elseif rand < 0.0216704 then
			result = result .. "_16";
		elseif rand < 0.02586112 then
			result = result .. "_17";
		elseif rand < 0.03005184 then
			result = result .. "_18";
		elseif rand < 0.03424256 then
			result = result .. "_19";
		elseif rand < 0.03843328 then
			result = result .. "_20";
		elseif rand < 0.042624 then
			result = result .. "_21";
		elseif rand < 0.05592768 then
			result = result .. "_22";
		elseif rand < 0.07050304 then
			result = result .. "_23";
		elseif rand < 0.0854688 then
			result = result .. "_24";
		elseif rand < 0.1054688 then
			result = result .. "_25";
		elseif rand < 0.12642112 then
			result = result .. "_26";
		elseif rand < 0.14737344 then
			result = result .. "_27";
		elseif rand < 0.18737344 then
			result = result .. "_28";
		elseif rand < 0.25222656 then
			result = result .. "_29";
		elseif rand < 0.444 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_50_3"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.0002454 then
			result = result .. "_1";
		elseif rand < 0.0004908 then
			result = result .. "_2";
		elseif rand < 0.0008052 then
			result = result .. "_3";
		elseif rand < 0.0011196 then
			result = result .. "_4";
		elseif rand < 0.001434 then
			result = result .. "_5";
		elseif rand < 0.0019578 then
			result = result .. "_6";
		elseif rand < 0.0027438 then
			result = result .. "_7";
		elseif rand < 0.0035298 then
			result = result .. "_8";
		elseif rand < 0.0043158 then
			result = result .. "_9";
		elseif rand < 0.0051018 then
			result = result .. "_10";
		elseif rand < 0.0058878 then
			result = result .. "_11";
		elseif rand < 0.0082686 then
			result = result .. "_12";
		elseif rand < 0.0108876 then
			result = result .. "_13";
		elseif rand < 0.0140304 then
			result = result .. "_14";
		elseif rand < 0.0171732 then
			result = result .. "_15";
		elseif rand < 0.020316 then
			result = result .. "_16";
		elseif rand < 0.0242448 then
			result = result .. "_17";
		elseif rand < 0.0281736 then
			result = result .. "_18";
		elseif rand < 0.0321024 then
			result = result .. "_19";
		elseif rand < 0.0360312 then
			result = result .. "_20";
		elseif rand < 0.03996 then
			result = result .. "_21";
		elseif rand < 0.0524322 then
			result = result .. "_22";
		elseif rand < 0.0660966 then
			result = result .. "_23";
		elseif rand < 0.080127 then
			result = result .. "_24";
		elseif rand < 0.0997698 then
			result = result .. "_25";
		elseif rand < 0.1194126 then
			result = result .. "_26";
		elseif rand < 0.1694126 then
			result = result .. "_27";
		elseif rand < 0.2194126 then
			result = result .. "_28";
		elseif rand < 0.2802124 then
			result = result .. "_29";
		elseif rand < 0.46 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_50_4"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.0002045 then
			result = result .. "_1";
		elseif rand < 0.000409 then
			result = result .. "_2";
		elseif rand < 0.000671 then
			result = result .. "_3";
		elseif rand < 0.000933 then
			result = result .. "_4";
		elseif rand < 0.001195 then
			result = result .. "_5";
		elseif rand < 0.0016315 then
			result = result .. "_6";
		elseif rand < 0.0022865 then
			result = result .. "_7";
		elseif rand < 0.0029415 then
			result = result .. "_8";
		elseif rand < 0.0035965 then
			result = result .. "_9";
		elseif rand < 0.0042515 then
			result = result .. "_10";
		elseif rand < 0.0049065 then
			result = result .. "_11";
		elseif rand < 0.0068905 then
			result = result .. "_12";
		elseif rand < 0.009073 then
			result = result .. "_13";
		elseif rand < 0.011692 then
			result = result .. "_14";
		elseif rand < 0.014311 then
			result = result .. "_15";
		elseif rand < 0.01693 then
			result = result .. "_16";
		elseif rand < 0.020204 then
			result = result .. "_17";
		elseif rand < 0.023478 then
			result = result .. "_18";
		elseif rand < 0.026752 then
			result = result .. "_19";
		elseif rand < 0.030026 then
			result = result .. "_20";
		elseif rand < 0.0333 then
			result = result .. "_21";
		elseif rand < 0.0436935 then
			result = result .. "_22";
		elseif rand < 0.0550805 then
			result = result .. "_23";
		elseif rand < 0.0667725 then
			result = result .. "_24";
		elseif rand < 0.0831415 then
			result = result .. "_25";
		elseif rand < 0.0995105 then
			result = result .. "_26";
		elseif rand < 0.150177 then
			result = result .. "_27";
		elseif rand < 0.250177 then
			result = result .. "_28";
		elseif rand < 0.350177 then
			result = result .. "_29";
		elseif rand < 0.5 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_50_5"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00010225 then
			result = result .. "_1";
		elseif rand < 0.0002045 then
			result = result .. "_2";
		elseif rand < 0.0003355 then
			result = result .. "_3";
		elseif rand < 0.0004665 then
			result = result .. "_4";
		elseif rand < 0.0005975 then
			result = result .. "_5";
		elseif rand < 0.00081575 then
			result = result .. "_6";
		elseif rand < 0.00114325 then
			result = result .. "_7";
		elseif rand < 0.00147075 then
			result = result .. "_8";
		elseif rand < 0.00179825 then
			result = result .. "_9";
		elseif rand < 0.00212575 then
			result = result .. "_10";
		elseif rand < 0.00245325 then
			result = result .. "_11";
		elseif rand < 0.00344525 then
			result = result .. "_12";
		elseif rand < 0.0045365 then
			result = result .. "_13";
		elseif rand < 0.005846 then
			result = result .. "_14";
		elseif rand < 0.0071555 then
			result = result .. "_15";
		elseif rand < 0.008465 then
			result = result .. "_16";
		elseif rand < 0.010102 then
			result = result .. "_17";
		elseif rand < 0.011739 then
			result = result .. "_18";
		elseif rand < 0.013376 then
			result = result .. "_19";
		elseif rand < 0.015013 then
			result = result .. "_20";
		elseif rand < 0.01665 then
			result = result .. "_21";
		elseif rand < 0.02184675 then
			result = result .. "_22";
		elseif rand < 0.02754025 then
			result = result .. "_23";
		elseif rand < 0.03338625 then
			result = result .. "_24";
		elseif rand < 0.04157075 then
			result = result .. "_25";
		elseif rand < 0.04975525 then
			result = result .. "_26";
		elseif rand < 0.0750885 then
			result = result .. "_27";
		elseif rand < 0.15 then
			result = result .. "_28";
		elseif rand < 0.25 then
			result = result .. "_29";
		elseif rand < 0.5 then
			result = result .. "_30";
		else
			result = result .. "_31";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_60_1"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00027403 then
			result = result .. "_1";
		elseif rand < 0.00054806 then
			result = result .. "_2";
		elseif rand < 0.00089914 then
			result = result .. "_3";
		elseif rand < 0.00125022 then
			result = result .. "_4";
		elseif rand < 0.0016013 then
			result = result .. "_5";
		elseif rand < 0.00218621 then
			result = result .. "_6";
		elseif rand < 0.00306391 then
			result = result .. "_7";
		elseif rand < 0.00394161 then
			result = result .. "_8";
		elseif rand < 0.00481931 then
			result = result .. "_9";
		elseif rand < 0.00569701 then
			result = result .. "_10";
		elseif rand < 0.00657471 then
			result = result .. "_11";
		elseif rand < 0.00923327 then
			result = result .. "_12";
		elseif rand < 0.01215782 then
			result = result .. "_13";
		elseif rand < 0.01566728 then
			result = result .. "_14";
		elseif rand < 0.01917674 then
			result = result .. "_15";
		elseif rand < 0.0226862 then
			result = result .. "_16";
		elseif rand < 0.02707336 then
			result = result .. "_17";
		elseif rand < 0.03146052 then
			result = result .. "_18";
		elseif rand < 0.03584768 then
			result = result .. "_19";
		elseif rand < 0.04023484 then
			result = result .. "_20";
		elseif rand < 0.044622 then
			result = result .. "_21";
		elseif rand < 0.054622 then
			result = result .. "_22";
		elseif rand < 0.06854929 then
			result = result .. "_23";
		elseif rand < 0.08380787 then
			result = result .. "_24";
		elseif rand < 0.09947515 then
			result = result .. "_25";
		elseif rand < 0.11947515 then
			result = result .. "_26";
		elseif rand < 0.14140961 then
			result = result .. "_27";
		elseif rand < 0.16334407 then
			result = result .. "_28";
		elseif rand < 0.23123718 then
			result = result .. "_29";
		elseif rand < 0.432 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_60_2"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00026176 then
			result = result .. "_1";
		elseif rand < 0.00052352 then
			result = result .. "_2";
		elseif rand < 0.00085888 then
			result = result .. "_3";
		elseif rand < 0.00119424 then
			result = result .. "_4";
		elseif rand < 0.0015296 then
			result = result .. "_5";
		elseif rand < 0.00208832 then
			result = result .. "_6";
		elseif rand < 0.00292672 then
			result = result .. "_7";
		elseif rand < 0.00376512 then
			result = result .. "_8";
		elseif rand < 0.00460352 then
			result = result .. "_9";
		elseif rand < 0.00544192 then
			result = result .. "_10";
		elseif rand < 0.00628032 then
			result = result .. "_11";
		elseif rand < 0.00881984 then
			result = result .. "_12";
		elseif rand < 0.01161344 then
			result = result .. "_13";
		elseif rand < 0.01496576 then
			result = result .. "_14";
		elseif rand < 0.01831808 then
			result = result .. "_15";
		elseif rand < 0.0216704 then
			result = result .. "_16";
		elseif rand < 0.02586112 then
			result = result .. "_17";
		elseif rand < 0.03005184 then
			result = result .. "_18";
		elseif rand < 0.03424256 then
			result = result .. "_19";
		elseif rand < 0.03843328 then
			result = result .. "_20";
		elseif rand < 0.042624 then
			result = result .. "_21";
		elseif rand < 0.05592768 then
			result = result .. "_22";
		elseif rand < 0.07050304 then
			result = result .. "_23";
		elseif rand < 0.0854688 then
			result = result .. "_24";
		elseif rand < 0.1054688 then
			result = result .. "_25";
		elseif rand < 0.12642112 then
			result = result .. "_26";
		elseif rand < 0.14737344 then
			result = result .. "_27";
		elseif rand < 0.18737344 then
			result = result .. "_28";
		elseif rand < 0.25222656 then
			result = result .. "_29";
		elseif rand < 0.444 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_60_3"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.0002454 then
			result = result .. "_1";
		elseif rand < 0.0004908 then
			result = result .. "_2";
		elseif rand < 0.0008052 then
			result = result .. "_3";
		elseif rand < 0.0011196 then
			result = result .. "_4";
		elseif rand < 0.001434 then
			result = result .. "_5";
		elseif rand < 0.0019578 then
			result = result .. "_6";
		elseif rand < 0.0027438 then
			result = result .. "_7";
		elseif rand < 0.0035298 then
			result = result .. "_8";
		elseif rand < 0.0043158 then
			result = result .. "_9";
		elseif rand < 0.0051018 then
			result = result .. "_10";
		elseif rand < 0.0058878 then
			result = result .. "_11";
		elseif rand < 0.0082686 then
			result = result .. "_12";
		elseif rand < 0.0108876 then
			result = result .. "_13";
		elseif rand < 0.0140304 then
			result = result .. "_14";
		elseif rand < 0.0171732 then
			result = result .. "_15";
		elseif rand < 0.020316 then
			result = result .. "_16";
		elseif rand < 0.0242448 then
			result = result .. "_17";
		elseif rand < 0.0281736 then
			result = result .. "_18";
		elseif rand < 0.0321024 then
			result = result .. "_19";
		elseif rand < 0.0360312 then
			result = result .. "_20";
		elseif rand < 0.03996 then
			result = result .. "_21";
		elseif rand < 0.0524322 then
			result = result .. "_22";
		elseif rand < 0.0660966 then
			result = result .. "_23";
		elseif rand < 0.080127 then
			result = result .. "_24";
		elseif rand < 0.0997698 then
			result = result .. "_25";
		elseif rand < 0.1194126 then
			result = result .. "_26";
		elseif rand < 0.1694126 then
			result = result .. "_27";
		elseif rand < 0.2194126 then
			result = result .. "_28";
		elseif rand < 0.2802124 then
			result = result .. "_29";
		elseif rand < 0.46 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_60_4"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.0002045 then
			result = result .. "_1";
		elseif rand < 0.000409 then
			result = result .. "_2";
		elseif rand < 0.000671 then
			result = result .. "_3";
		elseif rand < 0.000933 then
			result = result .. "_4";
		elseif rand < 0.001195 then
			result = result .. "_5";
		elseif rand < 0.0016315 then
			result = result .. "_6";
		elseif rand < 0.0022865 then
			result = result .. "_7";
		elseif rand < 0.0029415 then
			result = result .. "_8";
		elseif rand < 0.0035965 then
			result = result .. "_9";
		elseif rand < 0.0042515 then
			result = result .. "_10";
		elseif rand < 0.0049065 then
			result = result .. "_11";
		elseif rand < 0.0068905 then
			result = result .. "_12";
		elseif rand < 0.009073 then
			result = result .. "_13";
		elseif rand < 0.011692 then
			result = result .. "_14";
		elseif rand < 0.014311 then
			result = result .. "_15";
		elseif rand < 0.01693 then
			result = result .. "_16";
		elseif rand < 0.020204 then
			result = result .. "_17";
		elseif rand < 0.023478 then
			result = result .. "_18";
		elseif rand < 0.026752 then
			result = result .. "_19";
		elseif rand < 0.030026 then
			result = result .. "_20";
		elseif rand < 0.0333 then
			result = result .. "_21";
		elseif rand < 0.0436935 then
			result = result .. "_22";
		elseif rand < 0.0550805 then
			result = result .. "_23";
		elseif rand < 0.0667725 then
			result = result .. "_24";
		elseif rand < 0.0831415 then
			result = result .. "_25";
		elseif rand < 0.0995105 then
			result = result .. "_26";
		elseif rand < 0.150177 then
			result = result .. "_27";
		elseif rand < 0.250177 then
			result = result .. "_28";
		elseif rand < 0.350177 then
			result = result .. "_29";
		elseif rand < 0.5 then
			result = result .. "_30";
		elseif rand < 0.7 then
			result = result .. "_31";
		else
			result = result .. "_32";
		end

	elseif inputItemId == "Event_Halloween_TreasureBox_60_5"  then

		result = inputItemId;
		local rand = Random()

		if rand < 0.00010225 then
			result = result .. "_1";
		elseif rand < 0.0002045 then
			result = result .. "_2";
		elseif rand < 0.0003355 then
			result = result .. "_3";
		elseif rand < 0.0004665 then
			result = result .. "_4";
		elseif rand < 0.0005975 then
			result = result .. "_5";
		elseif rand < 0.00081575 then
			result = result .. "_6";
		elseif rand < 0.00114325 then
			result = result .. "_7";
		elseif rand < 0.00147075 then
			result = result .. "_8";
		elseif rand < 0.00179825 then
			result = result .. "_9";
		elseif rand < 0.00212575 then
			result = result .. "_10";
		elseif rand < 0.00245325 then
			result = result .. "_11";
		elseif rand < 0.00344525 then
			result = result .. "_12";
		elseif rand < 0.0045365 then
			result = result .. "_13";
		elseif rand < 0.005846 then
			result = result .. "_14";
		elseif rand < 0.0071555 then
			result = result .. "_15";
		elseif rand < 0.008465 then
			result = result .. "_16";
		elseif rand < 0.010102 then
			result = result .. "_17";
		elseif rand < 0.011739 then
			result = result .. "_18";
		elseif rand < 0.013376 then
			result = result .. "_19";
		elseif rand < 0.015013 then
			result = result .. "_20";
		elseif rand < 0.01665 then
			result = result .. "_21";
		elseif rand < 0.02184675 then
			result = result .. "_22";
		elseif rand < 0.02754025 then
			result = result .. "_23";
		elseif rand < 0.03338625 then
			result = result .. "_24";
		elseif rand < 0.04157075 then
			result = result .. "_25";
		elseif rand < 0.04975525 then
			result = result .. "_26";
		elseif rand < 0.0750885 then
			result = result .. "_27";
		elseif rand < 0.15 then
			result = result .. "_28";
		elseif rand < 0.25 then
			result = result .. "_29";
		elseif rand < 0.5 then
			result = result .. "_30";
		else
			result = result .. "_31";
		end

	elseif string.find(inputItemId, "TreasureBox_Ex02") ~= nil then
		-- 아이템 이름에 TreasureBox_Ex02가 들어 있으면..
		result = inputItemId;
		
		local rand = Random()
			
		if rand < 0.00005 then                       
			result = result .. "_Jackpot0005";
		elseif rand < 0.00015 then
			result = result .. "_Jackpot001";
		elseif rand < 0.00065 then
			result = result .. "_Jackpot005";
		elseif rand < 0.00165 then
			result = result .. "_Jackpot01";
		elseif rand < 0.00665 then
			result = result .. "_Jackpot05";
		elseif rand < 0.01665 then
			result = result .. "_Jackpot1";
		elseif rand < 0.12665 then
			result = result .. "_Jackpot11";
		elseif rand < 0.17665 then
			result = result .. "_Jackpot5";
		elseif rand < 0.42665 then
			result = result .. "_Jackpot25";
		elseif rand < 0.72665 then
			result = result .. "_Jackpot30";	
		end

	elseif string.find(inputItemId, "TreasureBox_Ex03") ~= nil then
		-- 아이템 이름에 TreasureBox_Ex02가 들어 있으면..
		result = inputItemId;
		
		local rand = Random()
			
		if rand < 0.00005 then                       
			result = result .. "_Jackpot0005";
		elseif rand < 0.00015 then
			result = result .. "_Jackpot001";
		elseif rand < 0.00065 then
			result = result .. "_Jackpot005";
		elseif rand < 0.00165 then
			result = result .. "_Jackpot01";
		elseif rand < 0.00665 then
			result = result .. "_Jackpot05";
		elseif rand < 0.01665 then
			result = result .. "_Jackpot1";
		elseif rand < 0.13665 then
			result = result .. "_Jackpot12";
		elseif rand < 0.18665 then
			result = result .. "_Jackpot5";
		elseif rand < 0.43665 then
			result = result .. "_Jackpot25";
		elseif rand < 0.73665 then
			result = result .. "_Jackpot30";	
		end

	elseif string.find(inputItemId, "TreasureBox") ~= nil then
		-- 아이템 이름에 TreasureBox가 들어 있으면..
		result = inputItemId;
		
		local rand = Random()
			
		if rand < 0.00005 then                       
			result = result .. "_Jackpot0005";
		elseif rand < 0.00015 then
			result = result .. "_Jackpot001";
		elseif rand < 0.00065 then
			result = result .. "_Jackpot005";
		elseif rand < 0.00165 then
			result = result .. "_Jackpot01";
		elseif rand < 0.00665 then
			result = result .. "_Jackpot05";
		elseif rand < 0.01665 then
			result = result .. "_Jackpot1";
		elseif rand < 0.04665 then
			result = result .. "_Jackpot3";
		elseif rand < 0.09665 then
			result = result .. "_Jackpot5";
		elseif rand < 0.34665 then
			result = result .. "_Jackpot25";
		elseif rand < 0.64665 then
			result = result .. "_Jackpot30";	
		end



	elseif string.find(inputItemId, "CB2EventBox") ~= nil then
		-- 아이템 이름에 CB2EventBox가 들어 있으면..
		result = inputItemId;
		
		local rand = Random()
			
		if rand < 0.05 then                       
			result = result .. "_01";
		elseif rand < 0.1 then
			result = result .. "_02";
		elseif rand < 0.2 then
			result = result .. "_03";
		elseif rand < 0.3 then
			result = result .. "_04";
		elseif rand < 0.4 then
			result = result .. "_05";
		elseif rand < 0.5 then
			result = result .. "_06";
		elseif rand < 0.6 then
			result = result .. "_07";
		elseif rand < 0.7 then
			result = result .. "_08";
		elseif rand < 0.8 then
			result = result .. "_09";
		elseif rand < 0.9 then
			result = result .. "_10";	
		end

	elseif string.find(inputItemId, "StageBox_RgEx_St07") ~= nil then
		-- 아이템 이름에 StageBox_RgEx_St07가 들어 있으면..
		result = inputItemId;
		
		local rand = Random()
			
		if rand < 0.189 then                       
			result = result .. "_01";
		elseif rand < 0.378 then
			result = result .. "_02";
		elseif rand < 0.567 then
			result = result .. "_03";
		elseif rand < 0.756 then
			result = result .. "_04";
		elseif rand < 0.766 then
			result = result .. "_05";
		elseif rand < 0.776 then
			result = result .. "_06";
		elseif rand < 0.786 then
			result = result .. "_07";
		elseif rand < 0.796 then
			result = result .. "_08";
		elseif rand < 0.806 then
			result = result .. "_09";
		elseif rand < 0.807 then
			result = result .. "_10";	
		elseif rand < 0.808 then
			result = result .. "_11";	
		elseif rand < 0.809 then
			result = result .. "_12";	
		elseif rand < 0.81 then
			result = result .. "_13";	
		elseif rand < 0.811 then
			result = result .. "_14";	
		end

	
	elseif string.find(inputItemId, "GoldGamble") ~= nil then
		-- 아이템 이름에 GoldGamble이 들어 있으면.. 상점에서 사는 골드 갬블용
		result = inputItemId;		
		local rand = Random()			
		if rand < 0.486 then                       
			result = result .. "_Win";			
		end
		
	elseif string.find(inputItemId, "LottoGamble") ~= nil then
		-- 아이템 이름에 LottoGamble이 들어 있으면.. 상점에서 사는 골드 갬블용
		result = inputItemId;		
		local rand = Random()			
		if rand < 0.18 then                       
			result = result .. "_01";		
		elseif rand < 0.198 then                       
			result = result .. "_02";				
		elseif rand < 0.1998 then                       
			result = result .. "_03";
		elseif rand < 0.19998 then                       
			result = result .. "_04";
		elseif rand < 0.199998 then                       
			result = result .. "_05";	
		end	
	
	elseif string.find(inputItemId, "MedalGamble") ~= nil then
		-- 아이템 이름에 MedalGamble이 들어 있으면.. 메달로 사는 골드갬블 보상용
		result = inputItemId;		
		local rand = Random()			
		if rand < 0.486 then                       
			result = result .. "_Win";			
		end
		
	elseif string.find(inputItemId, "CraftGamble") ~= nil then
		-- 아이템 이름에 CraftGamble이 들어 있으면.. 무기제조재료 원석 분쇄용.
		result = inputItemId;		
		local rand = Random()			
		if rand < 0.1 then                       
			result = result .. "_10";			
		elseif rand < 0.3 then                       
			result = result .. "_20";
		elseif rand < 0.6 then                       
			result = result .. "_30";	
		end
	
	-- 5지역 퀘스트 악세의 분쇄 결과물 (7지역 악세 퀘스트의 재료로 사용됨)
	elseif inputItemId == "quest_reward_equip_Information_012_New_EARRING" then
	   result = "quest_reward_equip_Information_012_New_EARRING";
	elseif inputItemId == "quest_reward_equip_Information_012_New_NECKLACE" then
	   result = "quest_reward_equip_Information_012_New_NECKLACE";
	elseif inputItemId == "quest_reward_equip_Information_012_New_RING" then
	   result = "quest_reward_equip_Information_012_New_RING";

	-- 5지역 퀘스트 악세의 분쇄 결과물 (7지역 악세 퀘스트의 재료로 사용됨)
	elseif inputItemId == "quest_reward_equip_Information_012_New_EARRING_A" then
	   result = "quest_reward_equip_Information_012_New_EARRING_A";
	elseif inputItemId == "quest_reward_equip_Information_012_New_NECKLACE_A" then
	   result = "quest_reward_equip_Information_012_New_NECKLACE_A";
	elseif inputItemId == "quest_reward_equip_Information_012_New_RING_A" then
	   result = "quest_reward_equip_Information_012_New_RING_A";

	-- 5지역 퀘스트 악세의 분쇄 결과물 (7지역 악세 퀘스트의 재료로 사용됨)
	elseif inputItemId == "quest_reward_equip_Information_012_EARRING" then
	   result = "quest_reward_equip_Information_012_EARRING";
	elseif inputItemId == "quest_reward_equip_Information_012_NECKLACE" then
	   result = "quest_reward_equip_Information_012_NECKLACE";
	elseif inputItemId == "quest_reward_equip_Information_012_RING" then
	   result = "quest_reward_equip_Information_012_RING";
	   
	-- 라피시움(녹/파/보황금 라피스 결과물) 결정으로 분쇄
	elseif inputItemId == "material_Lapisium" then
	   result = "material_Lapisium";
	elseif inputItemId == "material_GreenLapis" then
	   result = "material_GreenLapis";
	elseif inputItemId == "material_BlueLapis" then
	   result = "material_BlueLapis";
	elseif inputItemId == "material_PuppleLapis" then
	   result = "material_PuppleLapis";
	elseif inputItemId == "material_GoldLapis" then
	   result = "material_GoldLapis";
	   
	   
	
	
	
	elseif string.find(inputItemId, "Special_Rg07_Stage") ~= nil then
		-- 아이템 이름에 TreasureBox가 들어 있으면..
		result = "Special_Rg07_Stage";
		
		local rand = Random()
			
		if rand > 0.95 then                       
			result = result .. "_Jackpot";	
		end
		
	
	-- PC방 이벤트 전용 분쇄물
	elseif inputItemId == "Event_PCcafe_Gamble" then
		result = inputItemId;		
		local rand = Random()			
		if rand < 0.0001 then                       
			result = result .. "_1";			
		elseif rand < 0.001 then                       
			result = result .. "_2";
		elseif rand < 0.005 then                       
			result = result .. "_3";	
		elseif rand < 0.01 then                       
			result = result .. "_4";
		elseif rand < 0.02 then                       
			result = result .. "_5";	
		elseif rand < 0.03 then                       
			result = result .. "_6";
		elseif rand < 0.04 then                       
			result = result .. "_7";	
		elseif rand < 0.05 then                       
			result = result .. "_8";
		else
			result = result .. "_9";	
		end

	-- 텐센트 요청으로 무조건 분해할 때 대박 결과를 얻기 위한 장치 --   
	elseif inputItemId == "Disassemble_Jackpot_1" then
	   result = "Disassemble_Low_1_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_2" then
	   result = "Disassemble_Low_2_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_3" then
	   result = "Disassemble_Low_3_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_4" then
	   result = "Disassemble_Low_4_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_5" then
	   result = "Disassemble_Middle_1_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_6" then
	   result = "Disassemble_Middle_2_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_7" then
	   result = "Disassemble_Middle_3_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_8" then
	   result = "Disassemble_Middle_4_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_9" then
	   result = "Disassemble_High_1_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_10" then
	   result = "Disassemble_High_2_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_11" then
	   result = "Disassemble_High_3_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_12" then
	   result = "Disassemble_High_4_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_13" then
	   result = "Disassemble_Rare_1_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_14" then
	   result = "Disassemble_Rare_2_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_15" then
	   result = "Disassemble_Rare_3_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_16" then
	   result = "Disassemble_Rare_4_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_17" then
	   result = "Disassemble_Legendary_1_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_18" then
	   result = "Disassemble_Legendary_2_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_19" then
	   result = "Disassemble_Legendary_3_Jackpot";
	elseif inputItemId == "Disassemble_Jackpot_20" then
	   result = "Disassemble_Legendary_4_Jackpot";	
	 -- 여기까지 텐센트 전용 장치 끝 --
	
	
	elseif string.find(inputItemId, "Unique_ExLow") ~= nil then		
		local rand = Random();
		-- 하귀인 경우
		if string.find(inputItemId, "01") ~= nil or string.find(inputItemId, "02") ~= nil then
			-- 티어1
			if rand < 0.4 then
				result = "SetEquip_Coin01";
			elseif rand < 0.7 then
				result = "SetEquip_Coin01_01";
			elseif rand < 0.9 then
				result = "SetEquip_Coin01_02";
			else
				result = "SetEquip_Coin01_03";
			end			
		elseif string.find(inputItemId, "03") ~= nil or string.find(inputItemId, "04") ~= nil then			
			-- 티어2
			if rand < 0.4 then
				result = "SetEquip_Coin02";
			elseif rand < 0.7 then
				result = "SetEquip_Coin02_01";
			elseif rand < 0.9 then
				result = "SetEquip_Coin02_02";
			else
				result = "SetEquip_Coin02_03";
			end
		elseif string.find(inputItemId, "05") ~= nil or string.find(inputItemId, "06") ~= nil then		
			-- 티어3
			if rand < 0.4 then
				result = "SetEquip_Coin03";
			elseif rand < 0.7 then
				result = "SetEquip_Coin03_01";
			elseif rand < 0.9 then
				result = "SetEquip_Coin03_02";
			else
				result = "SetEquip_Coin03_03";
			end
		end
	
	elseif string.find(inputItemId, "Unique_Ex") ~= nil then		
		local rand = Random();
		-- 상귀인 경우
		if string.find(inputItemId, "WEAPON") ~= nil or string.find(inputItemId, "HAND") ~= nil then
			-- 티어1
			if rand < 0.4 then
				result = "Craft_SetEquip_Tier01";
			elseif rand < 0.7 then
				result = "Craft_SetEquip_Tier01_01";
			elseif rand < 0.9 then
				result = "Craft_SetEquip_Tier01_02";
			else
				result = "Craft_SetEquip_Tier01_03";
			end
		elseif string.find(inputItemId, "LOWER") ~= nil or string.find(inputItemId, "HEAD") ~= nil or string.find(inputItemId, "FOOT") ~= nil or string.find(inputItemId, "EARRING") ~= nil or string.find(inputItemId, "NECKLACE") ~= nil then	
			-- 티어3
			if rand < 0.4 then
				result = "Craft_SetEquip_Tier03";
			elseif rand < 0.7 then
				result = "Craft_SetEquip_Tier03_01";
			elseif rand < 0.9 then
				result = "Craft_SetEquip_Tier03_02";
			else
				result = "Craft_SetEquip_Tier03_03";
			end			
		elseif string.find(inputItemId, "RING") ~= nil or string.find(inputItemId, "UPPER") ~= nil then			
			-- 티어2
			if rand < 0.4 then
				result = "Craft_SetEquip_Tier02";
			elseif rand < 0.7 then
				result = "Craft_SetEquip_Tier02_01";
			elseif rand < 0.9 then
				result = "Craft_SetEquip_Tier02_02";
			else
				result = "Craft_SetEquip_Tier02_03";
			end
		end


	elseif string.find(inputItemId, "HardCore") ~= nil then		
		result = "HardCore_WP_Break";

	elseif string.find(inputItemId, "Equip_RgRd05") ~= nil then		
		result = "RgRd05_MYTH_71_Break";

	-- 문장서 분쇄 함수 적용
	elseif string.find(inputItemId, "CrestMaker") ~= nil then
		local rand = Random();
		result = "CrestNormal"

		if rand > 1 - 0.1 then
			if string.find(inputItemId, "_DarkElementSorcerer") ~= nil then
				result = "CrestDarkElementSorcerer"
			elseif string.find(inputItemId, "_Rachel") ~= nil then
				result = "CrestRachel"
			elseif string.find(inputItemId, "_Role_Core") ~= nil then
				result = "CrestRole_Core"
			elseif string.find(inputItemId, "_Ribelle_Hard") ~= nil then
				result = "CrestRibelle_Hard"
			elseif string.find(inputItemId, "_GuildSiege") ~= nil then
				result = "CrestGuildSiege"
			elseif string.find(inputItemId, "_Hotat_Knight") ~= nil then
				result = "CrestHotat_Knight"
			elseif string.find(inputItemId, "_PlantManager") ~= nil then
				result = "CrestPlantManager"
			elseif string.find(inputItemId, "_Kaylun") ~= nil then
				result = "CrestKaylun"
			elseif string.find(inputItemId, "_MurcuRex") ~= nil then
				result = "CrestMurcuRex"
			elseif string.find(inputItemId, "_Alki") ~= nil then
				result = "CrestAlki"
			elseif string.find(inputItemId, "_GiantStoneGolem") ~= nil then
				result = "CrestGiantStoneGolem"
			elseif string.find(inputItemId, "_Belladonna") ~= nil then
				result = "CrestBelladonna"
			elseif string.find(inputItemId, "_BossRyvius") ~= nil then
				result = "CrestBossRyvius"
			elseif string.find(inputItemId, "_GhostKnight") ~= nil then
				result = "CrestGhostKnight"
			elseif string.find(inputItemId, "_BlackWidow") ~= nil then
				result = "CrestBlackWidow"
			elseif string.find(inputItemId, "_Crocodile") ~= nil then
				result = "CrestCrocodile"
			elseif string.find(inputItemId, "_DecrepitGolem") ~= nil then
				result = "CrestDecrepitGolem"
			elseif string.find(inputItemId, "_GargoyleBoss") ~= nil then
				result = "CrestGargoyleBoss"
			elseif string.find(inputItemId, "_Xeno_Vanguard") ~= nil then
				result = "CrestXeno_Vanguard"
			elseif string.find(inputItemId, "_MegurangBoss") ~= nil then
				result = "CrestMegurangBoss"
			elseif string.find(inputItemId, "_Yacharu_Chief") ~= nil then
				result = "CrestYacharu_Chief"
			elseif string.find(inputItemId, "_Mutant_Yacharu") ~= nil then
				result = "CrestMutant_Yacharu"
			elseif string.find(inputItemId, "_Dragon") ~= nil then
				result = "CrestDragon"
			elseif string.find(inputItemId, "_Craft_Legendary") ~= nil then
				result = "CrestCraft_Legendary"
			elseif string.find(inputItemId, "_Craft_Myth") ~= nil then
				result = "CrestCraft_Myth"				
			elseif string.find(inputItemId, "_WorldBoss_L_Croc") ~= nil then
				result = "CrestWorldboss_Croc"
			elseif string.find(inputItemId, "_WorldBoss_L_BigHand") ~= nil then
				result = "CrestWorldboss_BigHand"				
			elseif string.find(inputItemId, "_SpaceDestroyer") ~= nil then
				result = "CrestSpaceDestroyer"
			elseif string.find(inputItemId, "_Tiri") ~= nil then
				result = "CrestTiri"
			elseif string.find(inputItemId, "_WorldBoss_LizardMan") ~= nil then
				result = "CrestWorldBossLizardMan"
			elseif string.find(inputItemId, "_WorldBoss_TankDroid") ~= nil then
				result = "CrestWorldBossTankDroid"
			end				
		end	

	else
		return GetDisassembleOutputByGrade(inputItemId, inputItemLevel, grade, equipPart);	
	end
	
	return result;
end


function GetDisassembleOutputByGrade(inputItemId, inputItemLevel, grade, equipPart)
	-- id로 관리하지 않는 장비류. 
	-- 아이템 등급에 따라 분쇄 결과물이 나옴

	if inputItemLevel >= 72 then
		result = "Rg09_BlueSpring";
	else
		result = "Break";
	end

	if grade == "HEAVEN" then
		if string.find(inputItemId, "75_05") then
			result = result .. "_Mystery02"
		elseif string.find(inputItemId, "75_04") then
			result = result .. "_Mystery"

			if equipPart == "MAIN_WEAPON" then
				result = result .. "_Weapon"
			elseif equipPart == "HEAD" or equipPart == "UPPER" or equipPart == "LOWER" or equipPart == "HAND" or equipPart == "FOOT" then
				result = result .. "_Armor"
			elseif equipPart == "EAR" or equipPart == "NECK" or equipPart == "FINGER" then
				result = result .. "_ACC"
			end
		else
			result = result .. "_Heaven";
		end
	elseif grade == "MYTH" then		
		if inputItemLevel >= 75 then
			result = result .. "_Myth"
		elseif string.find(inputItemId, "WP") ~= nil or string.find(inputItemId, "ACC") ~= nil then
			result = "RgRd01_MYTH_70";	
			return result;
		else
			result = "RgRd01_MYTH_70_Armor";
			return result;
		end			
	elseif grade == "MIDDLE" then
		result = result .. "_Middle";
	elseif grade == "HIGH" then
		result = result .. "_High";
	elseif grade == "RARE" or grade == "RARE1" or grade == "RARE2" or grade == "RARE3" then
		result = result .. "_Rare";
	elseif grade == "LEGENDARY" then
		result = result .. "_Legendary";
	else
		result = result .. "_Low";
	end
	
	
	if inputItemLevel >= 1 and inputItemLevel <= 4 then
		result = result .. "_1";
	elseif inputItemLevel > 4 and inputItemLevel <= 9 then
		result = result .. "_5";			   
	elseif inputItemLevel > 9 and inputItemLevel <= 14 then
		result = result .. "_10";
	elseif inputItemLevel > 14 and inputItemLevel <= 19 then
		result = result .. "_15";
	elseif inputItemLevel > 19 and inputItemLevel <= 24 then
		result = result .. "_20";		   
	elseif inputItemLevel > 24 and inputItemLevel <= 29 then
		result = result .. "_25";		   
	elseif inputItemLevel > 29 and inputItemLevel <= 34 then
		result = result .. "_30";			   
	elseif inputItemLevel > 34 and inputItemLevel <= 39 then
		result = result .. "_35";			   
	elseif inputItemLevel > 39 and inputItemLevel <= 44 then
		result = result .. "_40";
	elseif inputItemLevel > 44 and inputItemLevel <= 49 then
		result = result .. "_45";			   
	elseif inputItemLevel > 49 and inputItemLevel <= 54 then
		result = result .. "_50";		
	elseif inputItemLevel > 54 and inputItemLevel <= 59 then
		result = result .. "_55";			   
	elseif inputItemLevel > 59 and inputItemLevel <= 64 then
		result = result .. "_60";			   
	elseif inputItemLevel > 64 and inputItemLevel <= 69 then
		result = result .. "_65";			   
	elseif inputItemLevel == 70 then
		result = result .. "_70";
	else
		result = result;
	end
	
		
	if grade ~= "" then
		local rand = Random();
		if rand < 0.05 then                       
			result = result .. "_Jackpot";
		end
	end
	
	
	return result;
end



function GetAvatarDisassembleOutputId(inputItemId, inputItemLevel, grade, inventoryTab, equipPart)

	local result = "";
	
	if equipPart == "EVENT" then
		-- 일반 이벤트 아바타 분쇄의 경우

		result = "EventAvatar";

	elseif equipPart == "EVENT_WEAPON" then
		-- 무기 이벤트 아바타 분쇄의 경우

		result = "EventAvatar";
		
	elseif equipPart == "FOOTPRINT" then
		--  발자국 아바타 분쇄의 경우

		result = "EventAvatar";		

	else
		-- 이벤트 아바타 이외의 분쇄의 경우

        if string.find(string.lower(inputItemId), "rare") ~= nil then
            -- 레어 아바타 분쇄의 경우
		
            result = "RareAvatar";
			
	   elseif grade == "RARE" then
	 
			result = "RareAvatar";
			
		elseif	string.find(string.lower(inputItemId), "LEGENDARY") ~= nil then
		  -- 전설 아바타 분쇄의 경우
		     result = "LegendaryAvatar";
			 
	    elseif grade == "LEGENDARY" then
	 
			result = "LegendaryAvatar";	 
			
        elseif string.find(string.lower(inputItemId), "special") ~= nil then
            -- 특판 아바타 분쇄의 경우
		
            result = "SpecialAvatar";
		
        elseif string.find(string.lower(inputItemId), "onepiece") ~= nil then
            -- 원피스 아바타 분쇄의 경우
		
            result = "TailcostAvatar";

        else
            -- 일반 아바타인 경우
            result = "Avatar";
        end

        -- 대박 여부 결정
        local rand = Random();
			
        if rand < 0.05 then
		
            result = result .. "_Jackpot";
		
        end
	
	end

	return result;
	
end


function GetDisassembleBossEquip(inputItemLevel)
	
	result = "BossEquip_Break_Legendary";

	if inputItemLevel >= 1 and inputItemLevel <= 24 then
		result = result .. "_20";
	elseif inputItemLevel > 24 and inputItemLevel <= 29 then
		result = result .. "_25";
	elseif inputItemLevel > 29 and inputItemLevel <= 34 then
		result = result .. "_30";
	elseif inputItemLevel > 34 and inputItemLevel <= 39 then
		result = result .. "_35";
	elseif inputItemLevel > 39 and inputItemLevel <= 44 then
		result = result .. "_40";
	elseif inputItemLevel > 44 and inputItemLevel <= 49 then
		result = result .. "_45";
	elseif inputItemLevel > 49 and inputItemLevel <= 54 then
		result = result .. "_50";
	elseif inputItemLevel > 54 and inputItemLevel <= 150 then
		result = result .. "_55";	   
	end
		
	
	return result;
end

function GetDoomDesertOutputId(inputItemId, grade)
	result = "Rg08_St";
		
	local rand = Random();
			
	if string.find(inputItemId, "70_1") ~= nil then
		result = result .. "_70_1";
		
		if rand > 1 - 0.0896 then
			result = result .. "_Jackpot";
		end
	
	elseif string.find(inputItemId, "70_2") ~= nil then
		result = result .. "_70_2";
		
		if rand > 1 - 0.0896 then
			result = result .. "_Jackpot";
		end
		
	elseif string.find(inputItemId, "70_3") ~= nil then
		result = result .. "_70_3";
		
		if rand > 1 - 0.1288 then
			result = result .. "_Jackpot";
		end
		
	elseif string.find(inputItemId, "St_70_4") ~= nil or string.find(inputItemId, "Ed04") ~= nil or string.find(inputItemId, "Ed05") ~= nil then
		result = result .. "_70_4";
		
		if rand > 1 - 0.1288 then
			result = result .. "_Jackpot";
		end
		
	elseif string.find(inputItemId, "Ed03") ~= nil then
		result = result .. "_70_4_Ed03";
		
		if rand > 1 - 0.1288 then
			result = result .. "_Jackpot";
		end
	
	elseif string.find(inputItemId, "Ed01") ~= nil or string.find(inputItemId, "Ed02") ~= nil then
		result = result .. "_70_4_Ed01";
		
		if rand > 1 - 0.1288 then
			result = result .. "_Jackpot";
		end
		
	-- if string.find(inputItemId, "Growth") ~= nil then	
	else		
		result = result .. "_Growth";
		
		if rand > 1 - 0.028 then
			result = result .. "_Jackpot";
		end
	end
	
			
	return result;
end

function GetSurpressionEquipOutputId(inputItemId)
	result = "Rg08_Br_70_6";
		
	local rand = Random();
		
	if string.find(inputItemId, "_Unique") ~= nil then
		result = result .. "_Unique";		
	end
		
	if rand > 1 - 0.333333 then
		result = result .. "_Jackpot";
	end
	
	return result;
end


function GetPetDisassembleItem(inputItemId, inputItemLevel, grade, inventoryTab, equipPart)

	local result = "PetCoin";
	
	-- 기본 예외처리 목록 (등급에 안 맞게 ID가 설정된 펫은 직접 예외 처리한다)	
	-- ID에 Reward가 들어간 아이템을 한 번에 처리할 수도 있으나, 추후 해당 단어가 들어간 다른 등급의 신규 펫이 제작될 수 있으니, 하나하나 예외 처리함
	if inputItemId == "CN_PET_Reward_Dragon_Gold_01_Bind" then
		result = result .. "_Special";
	elseif inputItemId == "CN_PET_Reward_OrientalDragon_Gold_01_Bind" then
		result = result .. "_Special";
	elseif inputItemId == "CN_PET_VIP_CrownPiglet_02_Bind" then
		result = result .. "_Gacha";	
	-- 특판 펫은 판매 기간 중에 펫 코인을 2배로 획득
	-- elseif inputItemId == "PET_Special_SteampunkDragon_01_Bind" then
	--	result = result .. "_Special_Jackpot";
	
	-- 일반 처리
	else
		-- 특판용 (특판용 펫 ID에는 반드시 Special이 들어간다)
		if string.find(inputItemId, "Special") ~= nil then
			result = result .. "_Special";
		-- 가챠	(가챠용 펫 ID에는 반드시 Gacha가 들어간다)
		elseif string.find(inputItemId, "Gacha") ~= nil then
			result = result .. "_Gacha";
		-- 상시 판매 펫 (한국에선 상시 펫에 Pro가 들어가지만, 중국은 상시 펫 ID에 Cash가 들어가므로 결과물 ID는 Cash 통일함)
		elseif string.find(inputItemId, "Cash") ~= nil then
			result = result .. "_Cash";
		-- 지표방어 (중국용 지표 방어에는 Nor가 들어가지만... 어차피 비교할 필요가 없으므로... ID는 한국과 같이 Base로 통일)
		elseif string.find(inputItemId, "S" and "AW") ~= nil then
			result = result .. "_S_AW";
		elseif string.find(inputItemId, "S" and "OC") ~= nil then
			result = result .. "_S_OC";
		elseif string.find(inputItemId, "SR" and "AW") ~= nil then
			result = result .. "_SR_AW";
		elseif string.find(inputItemId, "SR" and "OC") ~= nil then
			result = result .. "_SR_OC";
		elseif string.find(inputItemId, "SSR" and "AW") ~= nil then
			result = result .. "_SSR_AW";
		elseif string.find(inputItemId, "SSR" and "OC") ~= nil then
			result = result .. "_SSR_OC";
		else
			result = result .. "_Base";	
		end
	end
	
	return result;	
end
function GetPetEquipDisassembleItem(inputItemId, inputItemLevel, grade, inventoryTab, equipPart)
	
	if grade == "HIGH" then
		result = "PET_EQ_High"
	elseif grade == "RARE" then
		result = "PET_EQ_Rare"
	elseif grade == "LEGENDARY" then
		result = "PET_EQ_Legendary"
	elseif grade == "MYTH" then
		result = "PET_EQ_Myth"
	end
		
	if grade ~= "" then
		local rand = Random();
		if rand < 0.05 then                       
			result = result .. "_Jackpot";
		end
	end

	return result;
end