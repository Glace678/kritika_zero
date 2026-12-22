-- Offline Lua 5.1 cross-check: native price, enhancement quote, repair input, and salvage recipe.
-- Currency is game gold. No pricing quote is mistaken for the default Solo enhancement fee.
-- The source chunks receive a small pure namespace, not io/os/debug/package/load/dofile.
local formula_root = assert(arg[1], "formula directory required")
local script_names = {
    "PriceTable.lua",
    "GetPrice.lua",
    "GetDisassembleFee.lua",
    "GetDisassembleOutputId.lua",
    "Enhance.lua",
    "HowMuchGold.lua"
}
local random_value = 0.0
local random_calls = 0
local environment = {
    math = { floor = math.floor, max = math.max, min = math.min },
    string = { find = string.find, lower = string.lower, upper = string.upper },
    tonumber = tonumber,
    tostring = tostring,
    Random = function ()
        random_calls = random_calls + 1
        return random_value
    end
}

local function load_catalog()
    for _, script_name in ipairs(script_names) do
        local script = assert(io.open(formula_root .. "/" .. script_name, "rb"))
        local source_text = script:read("*a")
        script:close()
        if source_text:sub(1, 3) == "\239\187\191" then
            source_text = source_text:sub(4)
        end
        local chunk
        if _VERSION == "Lua 5.1" then
            chunk = assert(loadstring(source_text, script_name))
            setfenv(chunk, environment)
        else
            chunk = assert(load(source_text, script_name, "t", environment))
        end
        chunk()
    end
end

local function equip_sample(item_level, grade, enhancement)
    local item = {}
    function item:GetLevel()
        return item_level
    end
    function item:GetGrade()
        return grade
    end
    function item:GetEnhanceLevel()
        return enhancement
    end
    function item:GetEquipPart()
        return 1
    end
    return item
end

local function report_item(item_id, item_level, grade)
    local price = environment.GetSellPrice(item_level, grade, "EQUIPMENT")
    local fee = environment.GetDisassembleFee(item_id, item_level, grade)
    local reported_price = string.format("%.17g", price)
    print("ITEM", item_id, reported_price, math.floor(math.max(1, fee)))
    for enhancement = 0, 14 do
        local item = equip_sample(item_level, grade, enhancement)
        print("FEE", item_id, enhancement, string.format("%.17g", environment.GetEnhanceFee(item)))
    end
end

local function report_salvage(item_id, item_level, grade, cutoff)
    local test_uniforms = { 0, cutoff - 1e-12, cutoff, cutoff + 1e-12, 0.999999999999 }
    for _, uniform in ipairs(test_uniforms) do
        random_value = uniform
        random_calls = 0
        local key = environment.GetDisassembleOutputId(item_id, item_level, grade, "EQUIPMENT_TAB", "MAIN_WEAPON")
        print("RECIPE", item_id, string.format("%.17g", uniform), key, random_calls)
    end
end

load_catalog()
for line in io.lines() do
    local item_id, level, grade, cutoff = line:match("^([%w_]+)\t(%d+)\t([%w_]+)\t([%d.]+)$")
    assert(item_id, "expected item, level, grade, cutoff")
    report_item(item_id, tonumber(level), grade)
    report_salvage(item_id, tonumber(level), grade, tonumber(cutoff))
end
