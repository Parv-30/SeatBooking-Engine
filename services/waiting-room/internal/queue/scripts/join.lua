-- join.lua: one atomic join. Server time only (Redis TIME); the caller never
-- supplies a timestamp or a priority.
-- KEYS: 1 q, 2 hb, 3 lease:<user>, 4 cd:<user>, 5 rl:<user>, 6 seq, 7 wr:active
-- ARGV: 1 user, 2 rateLimit, 3 maxLen, 4 showId
-- The show is registered in wr:active in this same script, so a queued entry
-- can never exist without the scheduler knowing about the show (no crash
-- window between the ZADD and a separate SADD). wr:active is global: single
-- Redis only, like deactivate.lua.
-- Reply: {code, ...}
--   {'RATE'}  {'ADMITTED', leaseJSON}  {'COOLDOWN', pttlMs}  {'FULL'}
--   {'OK', position(1-based), queueSize, added(0|1)}
local t = redis.call('TIME')
local now_us = tonumber(t[1]) * 1000000 + tonumber(t[2])
local now_ms = math.floor(now_us / 1000)
local user = ARGV[1]

-- Known limit: a fixed one-second window (INCR + PEXPIRE) can let up to twice
-- the configured rate through across a window boundary. Acceptable for an
-- abuse brake; the gateway rate limiter is the real throttle.
local n = redis.call('INCR', KEYS[5])
if n == 1 then redis.call('PEXPIRE', KEYS[5], 1000) end
if n > tonumber(ARGV[2]) then return {'RATE'} end

local lease = redis.call('GET', KEYS[3])
if lease then return {'ADMITTED', lease} end

local added = 0
if redis.call('ZSCORE', KEYS[1], user) == false then
  local cd = redis.call('PTTL', KEYS[4])
  if cd > 0 then return {'COOLDOWN', cd} end
  if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then return {'FULL'} end
  -- strictly increasing score: FIFO is total even within one microsecond
  local last = tonumber(redis.call('GET', KEYS[6]) or '0')
  if now_us <= last then now_us = last + 1 end
  redis.call('SET', KEYS[6], string.format('%.0f', now_us))
  redis.call('ZADD', KEYS[1], 'NX', string.format('%.0f', now_us), user)
  added = 1
end
redis.call('ZADD', KEYS[2], string.format('%.0f', now_ms), user)
redis.call('SADD', KEYS[7], ARGV[4])
return {'OK', redis.call('ZRANK', KEYS[1], user) + 1, redis.call('ZCARD', KEYS[1]), added}
