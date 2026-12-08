-- 分布式上传并发准入限流（Redis 原子脚本，阶段 2 接入）
-- KEYS[1]: 用户并发计数 key (如 disk:upload:inflight:user:{userId})
-- KEYS[2]: 全局并发计数 key (如 disk:upload:inflight:global)
-- ARGV[1]: 单用户并发上限 (如 2)
-- ARGV[2]: 全局并发上限 (如 16)
-- ARGV[3]: 兜底过期时间秒数 (防止节点崩溃死占名额)
-- 返回: 1=准入成功, 0=单用户超限, -1=全局超限
local userLimit = tonumber(ARGV[1])
local globalLimit = tonumber(ARGV[2])
local ttl = tonumber(ARGV[3])

local userCur = tonumber(redis.call('GET', KEYS[1]) or '0')
if userCur >= userLimit then
    return 0
end

local globalCur = tonumber(redis.call('GET', KEYS[2]) or '0')
if globalCur >= globalLimit then
    return -1
end

redis.call('INCR', KEYS[1])
redis.call('EXPIRE', KEYS[1], ttl)
redis.call('INCR', KEYS[2])
redis.call('EXPIRE', KEYS[2], ttl)
return 1
