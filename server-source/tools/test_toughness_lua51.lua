-- Execute the owner's original VerifyHit callback, not a reimplementation of its math.
dofile(arg[1])
local function actor(values)
    local o={values=values}
    function o:HasStatus(k) return self.values[k]~=nil end
    function o:GetBoolean(k) return self.values[k]==true end
    function o:SetBoolean(k,v) self.values[k]=v end
    function o:GetFloat(k) return tonumber(self.values[k]) or 0 end
    function o:SetFloat(k,v) self.values[k]=v end
    function o:GetString(k) return tostring(self.values[k] or '') end
    function o:SetString(k,v) self.values[k]=v end
    function o:GetAttackPowerRate() return self.values.rate end
    function o:GetId() return 'synthetic-projectile' end
    return o
end
local f=assert(io.open(arg[2],'r'));f:read('*l');local count=0
for line in f:lines() do
    local n={};for part in line:gmatch('[^\t]+') do n[#n+1]=tonumber(part) end
    local d=actor({UseThoughnessGauge=true,IsOnToughnessGauge=true,CurrentToughnessGauge=10000,
       TG_SetArmor=n[2],TG_SetIgnoreLessDmg=n[3],TG_SetMaxDmg=n[4],TG_ElementalDmgRate_FIRE=n[5],
       TG_PhysicalDmgRate_SMASH=n[6],TG_SuperArmorCrashRate=n[7]})
    local p=actor({ChangeHp='true',rate=n[1]*100,ElementalAttribute='FIRE',PhysicalAttribute='SMASH',
       AtkEffectToShieldState='SUPERARMOR_CRASH'})
    OnProjectileHitTarget({},actor({}),d,p,1)
    local actual=10000-d:GetFloat('CurrentToughnessGauge')
    assert(math.abs(actual-n[8])<1e-8,'original Lua vs Java TG mismatch at '..count)
    count=count+1
end
f:close();assert(count==240);print('lua51_native_tg_vectors='..count)
