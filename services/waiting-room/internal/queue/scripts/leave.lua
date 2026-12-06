-- leave.lua: remove the caller's own entry; an admitted caller's lease is
-- revoked so the token stops working at Seat.
-- KEYS: 1 q, 2 hb, 3 lease:<user>, 4 cd:<user>
-- ARGV: 1 user, 2 cooldownMs, 3 revokedPrefix, 4 revokeGraceMs
-- Reply: {'LEFT'} (was queued) | {'REVOKED'} (was admitted) | {'NONE'}
local user = ARGV[1]
local lease = redis.call('GET', KEYS[3])
if lease then
  local l = cjson.decode(lease)
  local ttl = redis.call('PTTL', KEYS[3])
  if ttl < 0 then ttl = 0 end
  redis.call('SET', ARGV[3] .. l.jti, '1', 'PX', ttl + tonumber(ARGV[4]))
  redis.call('DEL', KEYS[3])
  return {'REVOKED'}
end
local removed = redis.call('ZREM', KEYS[1], user)
redis.call('ZREM', KEYS[2], user)
if removed == 1 then
  redis.call('SET', KEYS[4], '1', 'PX', tonumber(ARGV[2]))
  return {'LEFT'}
end
return {'NONE'}
