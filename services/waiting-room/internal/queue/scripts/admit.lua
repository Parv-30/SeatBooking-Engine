-- admit.lua: one scheduler tick for one show, fenced by the leader lock.
-- Leadership check, stale/max-age reaping, pop, heartbeat check and lease
-- write all happen in this single script, so a user is never admitted twice
-- and never lost between the pop and the lease write, and a deposed leader
-- can do nothing (it is told NOLEADER).
-- KEYS: 1 leader, 2 q, 3 hb
-- ARGV: 1 owner, 2 leaderTtlMs, 3 prefix ("wr:{S}:"), 4 batch, 5 hbTtlMs,
--       6 maxAgeUs, 7 cooldownMs, 8 leaseTtlMs, 9 leaseTtlSec, 10.. one jti per slot
-- Reply: {'NOLEADER'} | {'OK', reaped, queueSize, user1, jti1, iat1, exp1, ...}
local owner = ARGV[1]
local cur = redis.call('GET', KEYS[1])
if cur == false then
  redis.call('SET', KEYS[1], owner, 'PX', tonumber(ARGV[2]))
elseif cur == owner then
  redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]))
else
  return {'NOLEADER'}
end

local t = redis.call('TIME')
local now_s = tonumber(t[1])
local now_us = now_s * 1000000 + tonumber(t[2])
local now_ms = math.floor(now_us / 1000)
local prefix = ARGV[3]
local batch = tonumber(ARGV[4])
local hbCut = now_ms - tonumber(ARGV[5])
local ageCut = now_us - tonumber(ARGV[6])
local cdMs = tonumber(ARGV[7])
local leaseMs = tonumber(ARGV[8])
local leaseSec = tonumber(ARGV[9])

local reaped = 0
local function drop(user)
  redis.call('ZREM', KEYS[3], user)
  if redis.call('ZREM', KEYS[2], user) == 1 then
    redis.call('SET', prefix .. 'cd:' .. user, '1', 'PX', cdMs)
    reaped = reaped + 1
  end
end

local stale = redis.call('ZRANGEBYSCORE', KEYS[3], '-inf', '(' .. string.format('%.0f', hbCut), 'LIMIT', 0, 500)
for _, u in ipairs(stale) do drop(u) end
local old = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', '(' .. string.format('%.0f', ageCut), 'LIMIT', 0, 500)
for _, u in ipairs(old) do drop(u) end

local out = {'OK', 0, 0}
local admitted = 0
local scanned = 0
while admitted < batch and scanned < batch + 500 do
  local p = redis.call('ZPOPMIN', KEYS[2], 1)
  if #p == 0 then break end
  scanned = scanned + 1
  local user, score = p[1], tonumber(p[2])
  local hb = redis.call('ZSCORE', KEYS[3], user)
  if hb == false or tonumber(hb) < hbCut or score < ageCut then
    redis.call('ZREM', KEYS[3], user)
    redis.call('SET', prefix .. 'cd:' .. user, '1', 'PX', cdMs)
    reaped = reaped + 1
  else
    redis.call('ZREM', KEYS[3], user)
    local lk = prefix .. 'lease:' .. user
    if redis.call('EXISTS', lk) == 0 then
      local jti = ARGV[10 + admitted]
      redis.call('SET', lk, cjson.encode({jti = jti, iat = now_s, exp = now_s + leaseSec}), 'PX', leaseMs)
      out[#out + 1] = user
      out[#out + 1] = jti
      out[#out + 1] = now_s
      out[#out + 1] = now_s + leaseSec
      admitted = admitted + 1
    end
  end
end
out[2] = reaped
out[3] = redis.call('ZCARD', KEYS[2])
return out
