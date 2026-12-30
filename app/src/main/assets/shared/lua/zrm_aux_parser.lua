-- 自然码形义辅码输入解析（供 filter 使用）
-- 直接单键辅码模式：1 个双拼音节（2 位字母）+ 1 位形义辅码字母，共 3 个小写字母，如 nir
-- 输入达到 4 位（完整双音节词组）或 2 位（未带辅码）时不进入辅码筛选。
local M = {}

function M.parse(raw)
    if not raw or raw == "" then
        return nil
    end
    if raw:match("^%l%l%l$") then
        return {
            prefix_end = 2,
            aux = raw:sub(3, 3),
        }
    end
    return nil
end

return M
