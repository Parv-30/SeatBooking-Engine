-- KEYS[1]=sf:gen KEYS[2]=uhold:{S}:<user> KEYS[3]=holdrec:{S}:<holdId> KEYS[4..]=hold:{S}:<seat>
-- ARGV[1]=expectedGen ARGV[2]=userId ARGV[3]=holdId ARGV[4]=ttlMs ARGV[5]=nowMs ARGV[6]=attempt ARGV[7..]=seatIds
-- HELD -> RESERVING, every key's TTL set to the reserving TTL. The attempt id and the
-- hold's original expiry are stored for restore_held.lua.
local function fail(code) return cjson.encode({ok = false, err = code}) end
local gen = redis.call('GET', KEYS[1])
if (not gen) or gen ~= ARGV[1] then return fail('STALE_GENERATION') end
local ttl = tonumber(ARGV[4])
if (not ttl) or ttl <= 0 then return fail('BAD_ARGS') end
local rec = redis.call('HMGET', KEYS[3], 'userId', 'generation', 'seats', 'state', 'renewals', 'expiresAt')
if not rec[1] then return fail('HOLD_NOT_FOUND') end
if rec[1] ~= ARGV[2] then return fail('NOT_OWNER') end
if rec[2] ~= ARGV[1] then return fail('STALE_GENERATION') end
local n = #ARGV - 6
if n < 1 or rec[3] ~= table.concat(ARGV, ',', 7) then return fail('HOLD_MISMATCH') end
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
local function pexpireAll(ms)
  for i = 1, n do redis.call('PEXPIRE', KEYS[3 + i], ms) end
  redis.call('PEXPIRE', KEYS[3], ms)
  redis.call('PEXPIRE', KEYS[2], ms)
end
-- A client re-send of this very command (the attempt id is new per call): the first
-- send did the work. Write nothing, or the reserving TTL would pass for the original.
if state == 'RESERVING' and redis.call('HGET', KEYS[3], 'attempt') == ARGV[6] and ownsAll() then
  return cjson.encode({ok = true})
end
if state ~= 'HELD' then return fail('BAD_STATE') end
if not ownsAll() then return fail('HOLD_LOST') end
local pttl = redis.call('PTTL', KEYS[3])
if pttl <= 0 then return fail('HOLD_LOST') end
local t = redis.call('TIME')
local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
redis.call('HSET', KEYS[3], 'attempt', ARGV[6],
  'heldUntilMs', string.format('%d', nowMs + pttl), 'heldExpiresAt', rec[6])
pexpireAll(ttl)
redis.call('HSET', KEYS[3], 'state', 'RESERVING', 'expiresAt', tostring(tonumber(ARGV[5]) + ttl))
return cjson.encode({ok = true})
