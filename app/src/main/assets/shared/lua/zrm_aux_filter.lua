-- 自然码形义辅码 Lua 过滤器（单 abc 段方案，兼容原生候选菜单）
-- 仅在「双拼 2 字母 + 第 3 位辅码字母」共 3 字母输入时筛选辅码前缀匹配的单字；
-- 其余输入完全透传（无辅码双拼词组/多音节句与未带辅码输入均保持原行为）。
-- 若当前批次候选中没有匹配的单字则回退输出全部原候选，保证不出现空候选列表。
local parser = require("zrm_aux_parser")

local M = {}

function M.init(env)
    env.codes = require("zrm_aux_codes")
end

function M.tags_match(seg, env)
    if not seg:has_tag("abc") then
        return false
    end
    local raw = env.engine.context.input or ""
    return parser.parse(raw) ~= nil
end

local function match_char(env, ch, aux)
    local codes = env.codes[ch]
    if not codes then
        return false
    end
    for _, code in ipairs(codes) do
        if code:sub(1, #aux) == aux then
            return true
        end
    end
    return false
end

function M.func(input, env)
    local raw = env.engine.context.input or ""
    local info = parser.parse(raw)
    if not info then
        for cand in input:iter() do
            yield(cand)
        end
        return
    end

    local all = {}
    for cand in input:iter() do
        all[#all + 1] = cand
    end

    local matched = {}
    for _, cand in ipairs(all) do
        local text = cand.text
        if text and utf8.len(text) == 1 and match_char(env, text, info.aux) then
            matched[#matched + 1] = cand
        end
    end

    if #matched > 0 then
        for _, cand in ipairs(matched) do
            yield(cand)
        end
    else
        for _, cand in ipairs(all) do
            yield(cand)
        end
    end
end

return M
