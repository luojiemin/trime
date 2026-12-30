-- 自然码形义辅码空格一键上屏处理器
-- 仅在「双拼 2 字母 + 第 3 位辅码字母」输入下，按空格且当前首选候选为匹配该辅码的单字时，
-- 直接提交该单字并清空组字（避免双拼 2 字母后第 3 键残段留在预编辑串中）。
-- 其余情况一律返回 2 放行给 Rime 原有处理器。
local parser = require("zrm_aux_parser")

local M = {}

local function match_char(codes, ch, aux)
    local list = codes[ch]
    if not list then
        return false
    end
    for _, code in ipairs(list) do
        if code:sub(1, #aux) == aux then
            return true
        end
    end
    return false
end

function M.init(env)
    env.codes = require("zrm_aux_codes")
end

function M.func(key, env)
    local context = env.engine.context
    if key:release() or key:repr() ~= "space" then
        return 2
    end
    if not context:has_menu() or context.caret_pos ~= #context.input then
        return 2
    end
    local info = parser.parse(context.input)
    if not info then
        return 2
    end
    local cand = context:get_selected_candidate()
    if not cand or not cand.text or utf8.len(cand.text) ~= 1 then
        return 2
    end
    if not match_char(env.codes, cand.text, info.aux) then
        return 2
    end
    env.engine:commit_text(cand.text)
    context:clear()
    return 1
end

return M
