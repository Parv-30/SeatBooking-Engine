-- KEYS[1]=sf:gen KEYS[2]=layout:{S} KEYS[3]=ctr:{S} KEYS[4]=uhold:{S}:<user> KEYS[5]=holdrec:{S}:<holdId>
-- KEYS[6..]=hold:{S}:<seat> (same order as ARGV seat ids)
-- ARGV[1]=expectedGen ARGV[2]=userId ARGV[3]=holdId ARGV[4]=ttlMs ARGV[5]=nowMs
-- ARGV[6]=maxSeats ARGV[7]=showVersion ARGV[8..]=seatIds
local function fail(code, seats)
  return cjson.encode({ok = false, err = code, seats = seats})
end
local gen = redis.call('GET', KEYS[1])
if (not gen) or gen ~= ARGV[1] then return fail('STALE_GENERATION') end
local ttlArg = tonumber(ARGV[4])
if (not ttlArg) or ttlArg <= 0 then return fail('BAD_ARGS') end
if redis.call('EXISTS', KEYS[2]) == 0 then return fail('LAYOUT_NOT_LOADED') end
local n = #ARGV - 7
if n < 1 or n > tonumber(ARGV[6]) then return fail('CAP_EXCEEDED') end
local seen = {}
for i = 1, n do
  local s = ARGV[7 + i]
  if seen[s] then return fail('DUPLICATE_SEAT') end
  seen[s] = true
  if redis.call('SISMEMBER', KEYS[2], s) == 0 then return fail('UNKNOWN_SEAT') end
end
if redis.call('EXISTS', KEYS[4]) == 1 then return fail('ACTIVE_HOLD_EXISTS') end
local failed = {}
for i = 1, n do
  if redis.call('EXISTS', KEYS[5 + i]) == 1 then failed[#failed + 1] = ARGV[7 + i] end
end
if #failed > 0 then return fail('SEAT_HELD', failed) end
-- all checks passed: write (no early return below this line)
local val = cjson.encode({h = ARGV[3], u = ARGV[2]})
local ttl = tonumber(ARGV[4])
for i = 1, n do redis.call('SET', KEYS[5 + i], val, 'PX', ttl) end
local ctr = redis.call('INCR', KEYS[3])
redis.call('HSET', KEYS[5], 'userId', ARGV[2], 'showVersion', ARGV[7], 'seats', table.concat(ARGV, ',', 8),
  'createdAt', ARGV[5], 'expiresAt', tostring(tonumber(ARGV[5]) + ttl), 'generation', ARGV[1],
  'state', 'HELD', 'renewals', '0', 'counter', tostring(ctr))
redis.call('PEXPIRE', KEYS[5], ttl)
redis.call('SET', KEYS[4], ARGV[3], 'PX', ttl)
return cjson.encode({ok = true, counter = ctr})
