-- time_translator.lua
-- 一键插入当前时间（本项目扩展）。
--
-- 触发关键字由 schema 的 time_translator/prefix 配置，默认 time。
-- 候选顺序即规格里的三种形态：
--   1) YYYY-MM-DD HH:mm    默认
--   2) YYYY-MM-DD          纯日期
--   3) YYYY-MM-DD HH:mm:ss 带秒
--
-- 注意：rime 的 lua 模块必须以 `return M` 结尾，否则模块不会被注册，
-- 翻译器会静默失效（rime-ice 的每个 lua 脚本都是这么写的）。
--
-- 工具栏的 [时间] 按钮走 Kotlin 侧 commitText，长按切换形态由 UI 层处理。

local M = {}

local function yield_cand(seg, text, comment)
    local cand = Candidate('', seg.start, seg._end, text, comment or '')
    cand.quality = 100
    yield(cand)
end

function M.init(env)
    local config = env.engine.schema.config
    env.name_space = env.name_space:gsub('^*', '')
    M.prefix = config:get_string(env.name_space .. '/prefix') or 'time'
end

function M.func(input, seg, env)
    if input ~= M.prefix then
        return
    end

    local now = os.time()

    -- 默认形态：日期 + 时:分
    yield_cand(seg, os.date('%Y-%m-%d %H:%M', now), '日期时间')
    -- 纯日期
    yield_cand(seg, os.date('%Y-%m-%d', now), '纯日期')
    -- 带秒
    yield_cand(seg, os.date('%Y-%m-%d %H:%M:%S', now), '带秒')
end

return M
