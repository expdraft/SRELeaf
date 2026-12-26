-- Post-response token settlement for sliding window TPM accounting.
-- Appends completion tokens to the same ZSET without incrementing RPM.
-- KEYS[1]: rate limit ZSET key
-- ARGV[1]: nowMs
-- ARGV[2]: windowMs
-- ARGV[3]: completionTokens
-- ARGV[4]: requestId

local key = KEYS[1]
local nowMs = tonumber(ARGV[1])
local windowMs = tonumber(ARGV[2])
local completionTokens = tonumber(ARGV[3]) or 0
local requestId = ARGV[4]

if completionTokens <= 0 then
    return 0
end

local windowStart = nowMs - windowMs
redis.call('ZREMRANGEBYSCORE', key, '-inf', windowStart)

local member = tostring(nowMs) .. '-settle-' .. requestId .. ':' .. tostring(completionTokens)
redis.call('ZADD', key, nowMs, member)
redis.call('PEXPIRE', key, windowMs + 5000)

return 1
