-- 2014. 09. 22 컨텐츠파트
-- 튜토리얼을 완료할 때 마다 호출되는 스크립트이다.
-- 완료된 튜토리얼 Id를 tutorialId 인자로 사용한다.

-- 오브젝트 SummonBox_ClassMaster 에게 완료된 튜토리얼 ID를 기억시키고, 해당 값을 바탕으로
-- 튜토리얼을 진행하는 NPC의 액션이 변경되도록 구현

function OnSendTutorial(tutorialId, stage, actor)
	if tutorialId == "Ep01Stage01_001" or
	tutorialId == "Ep01Stage01_002" or
	tutorialId == "Ep01Stage01_003" or
	tutorialId == "Ep01Stage01_004" or
	tutorialId == "Ep01Stage01_005" or
	tutorialId == "Ep01Stage01_006" or
	tutorialId == "Ep01Stage01_201" or
	tutorialId == "Ep01Stage01_202" or
	tutorialId == "Ep01Stage02_101" or
	tutorialId == "Ep01Stage02_102" or
	-- MONK 전용 튜토리얼 정보
	tutorialId == "MonkTutorial_001" or
	tutorialId == "MonkTutorial_002" or
	tutorialId == "MonkTutorial_003" or
	tutorialId == "MonkTutorial_004" or
	tutorialId == "MonkTutorial_005" or
	tutorialId == "MonkTutorial_006" or
	tutorialId == "MonkTutorial_007" or
	tutorialId == "MonkTutorial_008" then
		InfoOut("!@#$_________ OnSendTutorial TutorilId " .. tutorialId)
	else
		return
	end

	local allActorSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ENEMY", false, true)
	local allActorSerials = split(allActorSerialStrings, "|")
	local allActorCount = table.maxn(allActorSerials)
	for index = 1, allActorCount do
		local tempNpcActor = stage:GetActor(allActorSerials[index]);
		if tempNpcActor:IsNil() then return; end
		local actorId = tempNpcActor:GetId()
		if actorId == "SummonBox_ClassMaster" then
			tempNpcActor:SetString(tutorialId, "true")
			return
		end
	end
end