-- 秒杀库存回补脚本：归还预扣库存与用户已购计数
-- KEYS[1] = prs:seckill:item:{activityId}:{productId}   (Hash)
-- KEYS[2] = prs:seckill:user:{activityId}:{productId}   (Hash)
-- KEYS[3] = prs:seckill:released:{token}                (String，幂等标记)
-- ARGV[1] = userId, ARGV[2] = quantity, ARGV[3] = 幂等标记 TTL（秒）
-- 返回值：1-本次已回补 0-此前已回补过（幂等跳过）
--
-- 幂等标记保证同一 token 只回补一次：消息重复投递、落单失败与超时取消并发触发时，
-- 库存不会被重复归还导致虚增。

if redis.call('set', KEYS[3], '1', 'NX', 'EX', tonumber(ARGV[3])) == false then
    return 0
end

-- 活动商品 key 已过期清理时直接跳过，仅归还限购计数
if redis.call('exists', KEYS[1]) == 1 then
    redis.call('hincrby', KEYS[1], 'stock', tonumber(ARGV[2]))
end

local bought = tonumber(redis.call('hget', KEYS[2], ARGV[1]) or '0')
local remain = bought - tonumber(ARGV[2])
if remain > 0 then
    redis.call('hset', KEYS[2], ARGV[1], remain)
else
    redis.call('hdel', KEYS[2], ARGV[1])
end

return 1
