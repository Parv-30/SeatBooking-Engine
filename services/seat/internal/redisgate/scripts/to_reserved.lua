-- KEYS[1]=sf:gen KEYS[2]=uhold:{S}:<user> KEYS[3]=holdrec:{S}:<holdId> KEYS[4..]=hold:{S}:<seat>
-- ARGV[1]=expectedGen ARGV[2]=userId ARGV[3]=holdId ARGV[4]=untilMs (absolute unix ms) ARGV[5]=nowMs ARGV[6..]=seatIds
-- RESERVING -> RESERVED, every key expiring at the reservation deadline.
local function fail(code) return cjson.encode({ok = false, err = code}) end
local gen = redis.call('GET', KEYS[1])
if (not gen) or gen ~= ARGV[1] then return fail('STALE_GENERATION') end
local at = tonumber(ARGV[4])
local t = redis.call('TIME')
if (not at) or at <= tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) then return fail('BAD_ARGS') end
local rec = redis.call('HMGET', KEYS[3], 'userId', 'generation', 'seats', 'state', 'renewals')
if not rec[1] then return fail('HOLD_NOT_FOUND') end
if rec[1] ~= ARGV[2] then return fail('NOT_OWNER') end
if rec[2] ~= ARGV[1] then return fail('STALE_GENERATION') end
local n = #ARGV - 5
if n < 1 or rec[3] ~= table.concat(ARGV, ',', 6) then return fail('HOLD_MISMATCH') end
local state = rec[4]
-- ownsAll: every seat key and the user's uhold must still name this hold.
local function ownsAll()
  for i = 1, n do
    local v = redis.call('GET', KEYS[3 + i])
    if not v then return false end
    if cjson.decode(v).h ~= ARGV[3] then return false end
  end
  return redis.call('GET', KEYS[2]) == ARGV[3]
end
if state ~= 'RESERVING' then return fail('BAD_STATE') end
if not ownsAll() then return fail('HOLD_LOST') end
for i = 1, n do redis.call('PEXPIREAT', KEYS[3 + i], at) end
redis.call('PEXPIREAT', KEYS[3], at)
redis.call('PEXPIREAT', KEYS[2], at)
redis.call('HSET', KEYS[3], 'state', 'RESERVED', 'expiresAt', ARGV[4])
return cjson.encode({ok = true})
