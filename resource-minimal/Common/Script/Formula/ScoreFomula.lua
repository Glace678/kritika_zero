
function CalculateScore(avgChainkill,avgMultikill)
	return avgChainkill * 5 + avgMultikill * 50
end

function CalculateBonusExp(teamRank, player)
--[[
	local personalScores = split(combinedPersonalScores, "|")
	
	-- NOTE: personalScoresTable 은 (index, (serial, dps, numOfSpecialAttackSuccess)) 로 구성됨
	local personalScoresTable = {}
	for i, v in ipairs(personalScores) do
		table.insert(personalScoresTable, split(v, "`"))
	end
	
	-- TODO: 아래 for loop 에서 보너스 측정에 teamRank, dps, numOfSpecialAttackSuccess 등을 적절히 이용하는 공식 구성.
	for i, v in ipairs(personalScoresTable) do
		-- v.score = 1.0 + tonumber(v[2]) / 10 + tonumber(v[3]) / 3
		v.score = 1.5
	end
	
	for i, v in ipairs(personalScoresTable) do
		v.rank = 0
		for j, w in ipairs(personalScoresTable) do
			if v.score > w.score then
				v.rank = v.rank + 1
			end
		end
	end
	
	local tableSize = table.getn(personalScoresTable)
	for i, v in ipairs(personalScoresTable) do
		v.rank = tableSize - v.rank
	end
	
	local retStr = ""
	
	for i, v in ipairs(personalScoresTable) do
		if i == 1 then
			retStr = v[1] .. "`" .. v.rank .. "`" .. v.score
		else
			retStr = retStr .. "|" .. v[1] .. "`" .. v.rank .. "`" .. v.score
		end
	end
	
	return retStr
--]]
	
	return 1.0;
	
end
