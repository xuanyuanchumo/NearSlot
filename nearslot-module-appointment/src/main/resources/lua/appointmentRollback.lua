-- 回补脚本（ADR-005：反转 before/after 语义）
-- KEYS[1]=slot:stock:{slotId} KEYS[2]=slot:user:{slotId}
-- KEYS[3]=slot:trace:{slotId} KEYS[4]=staff:timeline:{techId}
-- KEYS[5]=slot:rollback:guard:{orderId}  （BL-ROLLBACK-01 幂等占位）
-- ARGV[1]=userId [2]=slotId [3]=techId [4]=startTs [5]=orderId [6]=traceId
-- ARGV[7]=operate(1=同时移除用户标记) [8]=ttlSeconds [9]=endTs [10]=capacity [11]=nowTs
local stockKey, userKey, traceKey, timelineKey, guardKey =
  KEYS[1], KEYS[2], KEYS[3], KEYS[4], KEYS[5]
local userId, slotId, techId = ARGV[1], ARGV[2], ARGV[3]
local startTs, orderId, traceId = ARGV[4], ARGV[5], ARGV[6]
local operate, ttl = tonumber(ARGV[7]), tonumber(ARGV[8])
local endTs = ARGV[9]
local capacity = tonumber(ARGV[10])
local nowTs = tonumber(ARGV[11])

-- 同 book 脚本：非确定性命令（TIME）不得出现在写操作之后。
-- 时间戳由服务端传入，脚本本身保持确定性。
local nowSec = math.floor(nowTs / 1000)

-- ============================================================
-- BL-ROLLBACK-01（P0 超卖修复）：
-- 原实现每次回补都无条件 INCR 余量，仅靠 traceId 记审计——但 traceId 每次都是新生成的，
-- 无法作为幂等键。当「延迟队列重投」「取消与超时竞态」「回补成功但后续 DB 更新失败后重试」
-- 任一场景重复触发回补时，会凭空把余量加回去，造成超卖。
-- 现改为：用 SET NX EX 以 orderId 为幂等键原子占位；占位失败说明该订单已回补过，
-- 直接返回幂等成功（code=200, duplicated=1），**不再 INCR，也不重复清理**。
-- ============================================================
local acquired = redis.call("SET", guardKey, "1", "NX", "EX", ttl)
if not acquired then
  return cjson.encode({code = 200, duplicated = 1,
    beforeQty = 0, changeQty = 0, afterQty = 0})
end

-- 清理动作先做（与余量键是否存在无关）
if operate == 1 then
  redis.call("SREM", userKey, userId)
end
-- 时间轴 member 结构与 book 一致（"slotId#endsAt"）
redis.call("ZREM", timelineKey, slotId .. "#" .. endTs)

local stock = redis.call("GET", stockKey)
local before, after
if not stock then
  if not capacity or capacity <= 0 then
    -- 兜底失败时释放幂等占位，允许后续重试
    redis.call("DEL", guardKey)
    return cjson.encode({code = 10004})
  end
  redis.call("SET", stockKey, capacity)
  before = capacity
  after = capacity
else
  before = tonumber(stock)
  local incremented = redis.call("INCR", stockKey)
  if capacity and incremented > capacity then
    redis.call("SET", stockKey, capacity)
    incremented = capacity
  end
  after = incremented
end

local entry = cjson.encode({
  logType = 2, ts = nowSec, orderId = orderId,
  traceId = traceId, userId = userId, slotId = slotId,
  beforeQty = after, changeQty = 1, afterQty = before
})
redis.call("HSET", traceKey, traceId, entry)
redis.call("EXPIRE", traceKey, ttl)

return cjson.encode({code = 200, duplicated = 0,
  beforeQty = after, changeQty = 1, afterQty = before})
