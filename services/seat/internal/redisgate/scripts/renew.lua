-- KEYS[1]=sf:gen KEYS[2]=uhold:{S}:<user> KEYS[3]=holdrec:{S}:<holdId> KEYS[4..]=hold:{S}:<seat>
-- ARGV[1]=expectedGen ARGV[2]=userId ARGV[3]=holdId ARGV[4]=ms (ttl or until) ARGV[5]=nowMs ARGV[6..]=seatIds
local function fail(code) return cjson.encode({ok = false, err = code}) end
local gen = redis.call('GET', KEYS[1])
if (not gen) or gen ~= ARGV[1] then return fail('STALE_GENERATION') end
local rec = redis.call('HMGET', KEYS[3], 'userId', 'generation', 'seats', 'state', 'renewals')
if not rec[1] then return fail('HOLD_NOT_FOUND') end
if rec[1] ~= ARGV[2] then return fail('NOT_OWNER') end
if rec[2] ~= ARGV[1] then return fail('STALE_GENERATION') end
local n = #ARGV - 5
if n < 1 or rec[3] ~= table.concat(ARGV, ',', 6) then return fail('HOLD_MISMATCH') end
local state = rec[4]
-- ownsAll: every seat key must still name this hold.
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
-- expire sets one absolute-or-relative TTL on every key of the hold.
local function pexpireAll(ms)
  for i = 1, n do redis.call('PEXPIRE', KEYS[3 + i], ms) end
  redis.call('PEXPIRE', KEYS[3], ms)
  redis.call('PEXPIRE', KEYS[2], ms)
end
-- HELD only, one renewal: extend every key, mark renewals=1.
if state ~= 'HELD' then return fail('BAD_STATE') end
if rec[5] ~= '0' then return fail('RENEW_LIMIT') end
if not ownsAll() then return fail('HOLD_LOST') end
local ttl = tonumber(ARGV[4])
pexpireAll(ttl)
redis.call('HSET', KEYS[3], 'renewals', '1', 'expiresAt', tostring(tonumber(ARGV[5]) + ttl))
return cjson.encode({ok = true})
