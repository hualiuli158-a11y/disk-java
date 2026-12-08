-- 释放分布式上传并发名额（防减成负数）
-- KEYS[1]: 用户并发计数 key
-- KEYS[2]: 全局并发计数 key
local function safeDecr(key)
    local cur = tonumber(redis.call('GET', key) or '0')
    if cur <= 1 then
        redis.call('DEL', key)
    else
        redis.call('DECR', key)
    end
end

safeDecr(KEYS[1])
safeDecr(KEYS[2])
return 1
