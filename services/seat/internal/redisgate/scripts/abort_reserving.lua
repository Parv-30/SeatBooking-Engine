-- KEYS[1]=sf:gen KEYS[2]=uhold:{S}:<user> KEYS[3]=holdrec:{S}:<holdId> KEYS[4..]=hold:{S}:<seat>
-- ARGV[1]=expectedGen ARGV[2]=userId ARGV[3]=holdId ARGV[4]=unused ARGV[5]=nowMs ARGV[6..]=seatIds
-- RESERVING only: same cleanup as release.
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
-- cleanup deletes ONLY keys that still name this hold.
local function cleanup()
  for i = 1, n do
    local v = redis.call('GET', KEYS[3 + i])
    if v and cjson.decode(v).h == ARGV[3] then redis.call('DEL', KEYS[3 + i]) end
  end
  redis.call('DEL', KEYS[3])
  if redis.call('GET', KEYS[2]) == ARGV[3] then redis.call('DEL', KEYS[2]) end
end
if state ~= 'RESERVING' then return fail('BAD_STATE') end
cleanup()
return cjson.encode({ok = true})
