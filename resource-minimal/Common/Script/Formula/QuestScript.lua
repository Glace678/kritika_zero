-- 2014. 05. 08 캐릭터파트
-- Quest를 받거나 클리어 했을때 스크립트를 호출하기 위한 스크립트이다.
-- QuestId_ACCEPTED 해당 퀘스트를 수주 했을때 발생 할 스크립트
-- QuestId_COMPLETED 해당 퀘스트를 완료 했을때 발생 할 스크립트

function Class_Change_Warrior_001_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Warrior_001_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_Warrior_002_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Warrior_002_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_Warrior_003_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Warrior_003_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_Thief_001_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Thief_001_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_Thief_002_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Thief_002_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_Thief_003_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Thief_003_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_Magicgunner_001_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Magicgunner_001_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_Magicgunner_002_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Magicgunner_002_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_Magicgunner_003_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Magicgunner_003_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_SCYTHE_001_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_SCYTHE_001_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBox" then
			
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "SummonTraining");
		end
	end -- for, index
end

function Class_Change_SCYTHE_002_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_SCYTHE_002_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBox" then
			
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "SummonTraining");
		end
	end -- for, index
end

function Class_Change_SCYTHE_003_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_SCYTHE_003_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end	
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBox" then
			
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "SummonTraining");
		end
	end -- for, index
end

function Class_Change_Nobleria_001_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Nobleria_001_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
				
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBox" then
			
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "SummonTraining");
		end
	end -- for, index
end

function Class_Change_Nobleria_002_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Nobleria_002_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBox" then
			
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "SummonTraining");
		end
	end -- for, index
end

function Class_Change_Nobleria_003_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_Nobleria_003_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBox" then
			
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "SummonTraining");
		end
	end -- for, index
end

function Class_Change_MONK_001_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_MONK_001_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBoxClearCheck" then
			
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "MonkClassChange_DelayStand");
		end
	end -- for, index
end

function Class_Change_MONK_002_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_MONK_002_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBoxClearCheck" then
			
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "MonkClassChange_DelayStand");
		end
	end -- for, index
end

function Class_Change_MONK_003_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_MONK_003_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do	
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
		-- 모든 npcID 중에 선택된 npcID와 동일 하다면
		if tempNpcActor:GetId() == "TrainingBoxClearCheck" then
			-- 액션을 실행한다.
			stage:ChangeAction(allNpcSerials[index], "MonkClassChange_DelayStand");
		end
	end -- for, index
end

function Class_Change_F_Warrior_001_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_F_Warrior_001_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function Class_Change_F_Warrior_002_Uh_COMPLETED(stage, actor)
	InfoOut("Class_Change_F_Warrior_002_Uh_COMPLETED");
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do		
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "TrainingBox" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SummonTraining");
			end
	end -- for, index
end

function CN_Event_Jumping_01_COMPLETED(stage, actor)
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
				
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
					
		-- 선택된 npc의 수 만큼 반복한다.
		for selectedIndex = 1, allNpcCount do
				
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "Event_Jumping_Quest" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "Event_Jumping_Quest");
			end
		end -- for, selectedIndex
	end -- for, index
end

function CN_Event_Jumping_02_COMPLETED(stage, actor)
	local allNpcSerialStrings = actor:GetUnitsByTeam("ALL_OBJECT_TYPE", "ALL", false, true)
	local allNpcSerials = split(allNpcSerialStrings, "|")
	local allNpcCount = table.maxn(allNpcSerials)
	--모든 NPC 수 만큼 반복한다.
	for index = 1, allNpcCount do
				
		local tempNpcActor = stage:GetActor(allNpcSerials[index]);
		if tempNpcActor:IsNil() then return; end
					
		-- 선택된 npc의 수 만큼 반복한다.
		for selectedIndex = 1, allNpcCount do
				
			-- 모든 npcID 중에 선택된 npcID와 동일 하다면
			if tempNpcActor:GetId() == "Event_Jumping_StageClear" then
				
				-- 액션을 실행한다.
				stage:ChangeAction(allNpcSerials[index], "SelfDestroy");
			end
		end -- for, selectedIndex
	end -- for, index
end