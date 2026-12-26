-- Dual-dimension sliding window rate limiter (RPM + TPM) using Redis ZSET.
-- KEYS[1]: rate limit ZSET key
-- ARGV[1]: nowMs (current epoch milliseconds)
-- ARGV[2]: windowMs (sliding window duration in milliseconds)
-- ARGV[3]: maxRpm (max requests in window; <= 0 disables RPM check)
-- ARGV[4]: maxTpm (max tokens in window; <= 0 disables TPM check)
-- ARGV[5]: estimatedTokens (prompt tokens to pre-deduct for this request)
-- ARGV[6]: requestId (unique request identifier)
--
-- Member format:
--   Pre-deduct entry (counts for RPM + TPM): <timestamp>-<requestId>:<tokens>
--   Post-settle entry (counts for TPM only): <timestamp>-settle-<requestId>:<tokens>
--
-- Returns: {allowed (1|0), dimension ("OK"|"RPM"|"TPM"), retryAfterMs, currentRpm, currentTpm}

local key = KEYS[1]
local nowMs = tonumber(ARGV[1])
local windowMs = tonumber(ARGV[2])
local maxRpm = tonumber(ARGV[3]) or 0
local maxTpm = tonumber(ARGV[4]) or 0
local reqTokens = tonumber(ARGV[5]) or 0
local requestId = ARGV[6]

if reqTokens < 0 then
    reqTokens = 0
end

local windowStart = nowMs - windowMs
redis.call('ZREMRANGEBYSCORE', key, '-inf', windowStart)

local entries = redis.call('ZRANGE', key, 0, -1, 'WITHSCORES')
local currentRpm = 0
local currentTpm = 0
local oldestRequestScore = nil

for i = 1, #entries, 2 do
    local member = entries[i]
    local score = tonumber(entries[i + 1])
    local isSettle = string.find(member, '^%d+%-settle%-') ~= nil
    if not isSettle then
        currentRpm = currentRpm + 1
        if oldestRequestScore == nil then
            oldestRequestScore = score
        end
    end
    local tokStr = string.match(member, ':(%d+)$')
    if tokStr ~= nil then
        currentTpm = currentTpm + tonumber(tokStr)
    end
end

if maxRpm > 0 and (currentRpm + 1) > maxRpm then
    local retryAfterMs = windowMs
    if oldestRequestScore ~= nil then
        retryAfterMs = math.max(1, (oldestRequestScore + windowMs) - nowMs)
    end
    return {0, 'RPM', retryAfterMs, currentRpm, currentTpm}
end

if maxTpm > 0 and (currentTpm + reqTokens) > maxTpm then
    local retryAfterMs = windowMs
    if reqTokens <= maxTpm then
        local neededToFree = (currentTpm + reqTokens) - maxTpm
        local freed = 0
        for i = 1, #entries, 2 do
            local member = entries[i]
            local score = tonumber(entries[i + 1])
            local tokStr = string.match(member, ':(%d+)$')
            local tok = tokStr ~= nil and tonumber(tokStr) or 0
            freed = freed + tok
            if freed >= neededToFree then
                retryAfterMs = math.max(1, (score + windowMs) - nowMs)
                break
            end
        end
    end
    return {0, 'TPM', retryAfterMs, currentRpm, currentTpm}
end

local member = tostring(nowMs) .. '-' .. requestId .. ':' .. tostring(reqTokens)
redis.call('ZADD', key, nowMs, member)
redis.call('PEXPIRE', key, windowMs + 5000)

return {1, 'OK', 0, currentRpm + 1, currentTpm + reqTokens}
