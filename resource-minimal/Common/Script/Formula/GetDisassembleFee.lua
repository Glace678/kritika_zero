function GetDisassembleFee(inputItemId, inputItemLevel, grade)	

	if string.find(inputItemId, "Event_Halloween_TreasureBox_") ~= nil then

        if string.find(inputItemId, "15_1") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 290;
        elseif string.find(inputItemId, "15_2") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 414;
        elseif string.find(inputItemId, "15_3") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 592;
        elseif string.find(inputItemId, "15_4") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 846;
        elseif string.find(inputItemId, "15_5") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 1208;
        elseif string.find(inputItemId, "30_1") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 580;
        elseif string.find(inputItemId, "30_2") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 828;
        elseif string.find(inputItemId, "30_3") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 1182;
        elseif string.find(inputItemId, "30_4") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 1690;
        elseif string.find(inputItemId, "30_5") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 2414;
        elseif string.find(inputItemId, "40_1") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 772;
        elseif string.find(inputItemId, "40_2") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 1104;
        elseif string.find(inputItemId, "40_3") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 1576;
        elseif string.find(inputItemId, "40_4") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 2252;
        elseif string.find(inputItemId, "40_5") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 3218;
        elseif string.find(inputItemId, "50_1") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 966;
        elseif string.find(inputItemId, "50_2") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 1380;
        elseif string.find(inputItemId, "50_3") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 1970;
        elseif string.find(inputItemId, "50_4") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 2816;
        elseif string.find(inputItemId, "50_5") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 4022;
        elseif string.find(inputItemId, "60_1") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 2318;
        elseif string.find(inputItemId, "60_2") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 3312;
        elseif string.find(inputItemId, "60_3") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 4730;
        elseif string.find(inputItemId, "60_4") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 6756;
        elseif string.find(inputItemId, "60_5") ~= nil then
            return GetSellPrice(1, "LOW", "COMMON")* 9652;
        end
	elseif string.find(inputItemId, "Treasure_Rg07") ~= nil then
		return 6000;

	elseif string.find(inputItemId, "TreasureBox") ~= nil then
		return GetSellPrice(inputItemLevel, grade, "COMMON")* 10;

	elseif string.find(inputItemId, "StageBox_RgEx_St07") ~= nil then
		return GetSellPrice(inputItemLevel, grade, "COMMON")* 10;

	elseif string.find(inputItemId, "CraftGamble") ~= nil then
		return GetSellPrice(inputItemLevel, grade, "COMMON");
	
	elseif string.find(inputItemId, "GoldGamble") ~= nil then
		return 10;
		
	elseif string.find(inputItemId, "LottoGamble") ~= nil then
		return 10;
		
	elseif string.find(inputItemId, "MedalGamble") ~= nil then
		return 10;

	elseif string.find(inputItemId, "CraftGamble") ~= nil then
		return GetSellPrice(inputItemLevel, grade, "COMMON");
	end
	
	local disassembleFee = GetSellPrice(inputItemLevel, grade, "EQUIPMENT") / 1.2 * ItemPriceRateByGrade[grade] / ItemPriceRateByGrade["LEGENDARY"] * 0.3;
	
	-- 분쇄비용이 1골드보다 작을 경우 1골드로 보정
	disassembleFee = math.max( 1, disassembleFee );
	
	return disassembleFee
end