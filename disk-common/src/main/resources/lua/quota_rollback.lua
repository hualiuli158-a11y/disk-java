-- 回滚分布式预扣配额（上传失败或最终事务回滚时调用，防减成负数）
-- KEYS[1]: 用户已用配额 key
-- ARGV[1]: 回滚字节数
local used = redis.call('GET', KEYS[1])
if not used then
    return 0
end

local nextVal = tonumber(used) - tonumber(ARGV[1])
if nextVal < 0 then
    nextVal = 0
end
redis.call('SET', KEYS[1], nextVal)
return nextVal
