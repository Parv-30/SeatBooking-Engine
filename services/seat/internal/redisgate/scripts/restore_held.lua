-- KEYS[1]=sf:gen KEYS[2]=uhold:{S}:<user> KEYS[3]=holdrec:{S}:<holdId> KEYS[4..]=hold:{S}:<seat>
-- ARGV[1]=expectedGen ARGV[2]=userId ARGV[3]=holdId ARGV[4]=unused ARGV[5]=nowMs ARGV[6]=attempt ARGV[7..]=seatIds
-- RESERVING -> HELD for the attempt that did to_reserving.lua, back to the original
-- expiry (never extended, renewals untouched). A hold past that expiry is removed.
local function fail(code) return cjson.encode({ok = false, err = code}) end
local gen = redis.call('GET', KEYS[1])
if (not gen) or gen ~= ARGV[1] then return fail('STALE_GENERATION') end
local rec = redis.call('HMGET', KEYS[3], 'userId', 'generation', 'seats')
if not rec[1] then return fail('HOLD_NOT_FOUND') end
if rec[1] ~= ARGV[2] then return fail('NOT_OWNER') end
if rec[2] ~= ARGV[1] then return fail('STALE_GENERATION') end
local n = #ARGV - 6
if n < 1 or rec[3] ~= table.concat(ARGV, ',', 7) then return fail('HOLD_MISMATCH') end
-- ownsAll: every seat key and the user's uhold must still name this hold.
local function ownsAll()
  for i = 1, n do
    local v = redis.call('GET', KEYS[3 + i])
    if not v then return false end
    if cjson.decode(v).h ~= ARGV[3] then return false end
  end
  return redis.call('GET', KEYS[2]) == ARGV[3]
end
-- cleanup deletes ONLY keys that still name this hold.
local function cleanup()
  for i = 1, n do
    local v = redis.call('GET', KEYS[3 + i])
    if v and cjson.decode(v).h == ARGV[3] then redis.call('DEL', KEYS[3 + i]) end
  end
  redis.call('DEL', KEYS[3])
  if redis.call('GET', KEYS[2]) == ARGV[3] then redis.call('DEL', KEYS[2]) end
end
local s = redis.call('HMGET', KEYS[3], 'state', 'attempt', 'heldUntilMs', 'heldExpiresAt')
if s[1] ~= 'RESERVING' then return fail('BAD_STATE') end
if s[2] ~= ARGV[6] then return fail('NOT_ATTEMPT') end
if not ownsAll() then return fail('HOLD_LOST') end
local at = tonumber(s[3])
local t = redis.call('TIME')
if at <= tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) then
  cleanup()
  return fail('EXPIRED')
end
for i = 1, n do redis.call('PEXPIREAT', KEYS[3 + i], at) end
redis.call('PEXPIREAT', KEYS[3], at)
redis.call('PEXPIREAT', KEYS[2], at)
redis.call('HSET', KEYS[3], 'state', 'HELD', 'expiresAt', s[4])
redis.call('HDEL', KEYS[3], 'attempt', 'heldUntilMs', 'heldExpiresAt')
return cjson.encode({ok = true})
