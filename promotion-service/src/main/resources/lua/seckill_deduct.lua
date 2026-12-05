-- 秒杀预扣脚本：时间窗 / 库存 / 限购三重校验 + 原子扣减
-- KEYS[1] = prs:seckill:item:{activityId}:{productId}   (Hash: beginTime/endTime/stock/limitPerUser)
-- KEYS[2] = prs:seckill:user:{activityId}:{productId}   (Hash: field=userId, value=已购数量)
-- ARGV[1] = userId, ARGV[2] = quantity
-- 返回值：0-预扣成功 1-活动未预热 2-活动未开始 3-活动已结束 4-已售罄 5-超出限购
--
-- 与 receive_coupon.lua 的关键差异：限购采用「先读后判」，
-- 超限时不再递增计数，避免用户多刷几次后计数被永久刷高而再也无法参与。

if redis.call('exists', KEYS[1]) == 0 then
    return 1
end

local now = tonumber(redis.call('time')[1])
local beginTime = tonumber(redis.call('hget', KEYS[1], 'beginTime'))
local endTime = tonumber(redis.call('hget', KEYS[1], 'endTime'))

if beginTime == nil or now < beginTime then
    return 2
end
if endTime == nil or now > endTime then
    return 3
end

local quantity = tonumber(ARGV[2])
local stock = tonumber(redis.call('hget', KEYS[1], 'stock'))
if stock == nil or stock < quantity then
    return 4
end

-- 限购校验：先读后判，超限不递增
local limit = tonumber(redis.call('hget', KEYS[1], 'limitPerUser'))
local bought = tonumber(redis.call('hget', KEYS[2], ARGV[1]) or '0')
if limit == nil or bought + quantity > limit then
    return 5
end

-- 全部校验通过，原子扣减库存并累加用户已购数量
redis.call('hset', KEYS[2], ARGV[1], bought + quantity)
redis.call('hincrby', KEYS[1], 'stock', -quantity)

return 0
