function GetSellPrice(itemLevel, itemGrade, priceCategory )
	-- 상점에 파는 가격

	local price = 1;

	if priceCategory == "EQUIPMENT" then

		price = EquipmentPrice[itemLevel];
		-- 등급에 따른 차별. 현재는 등급구별 없이 모두 3배 적용 중
		price = price * ItemPriceRateByGrade["LEGENDARY"] * 1.2;		
		
		-- 저레벨 작업장 대처		
		if itemLevel < 65 or itemGrade == "RARE" then
			-- 한국은 65레벨 미만은 정상가의 20%만 적용
			--price = price * 0.2;
		
			-- 중국은 65레벨 미만은 1골드 처리
			 price = 1
		end
	else

		price = CommonItemPrice[itemLevel];

	end

	price = math.floor(price);

	return price;
end
