
function HowMuchGold(actor)

	local goldToGive = actor:GetInt("Gold");

	-- rank 관련 차이는 이미 적용되어 있으므로, 여기서 따로 하면 안된다.

	-- +- 20% 의 오차 만들어내자
	goldToGive = goldToGive * (1 + (Random() - 0.5) * 0.4)

	return math.floor(goldToGive);

end
