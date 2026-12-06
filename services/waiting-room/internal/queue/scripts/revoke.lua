-- revoke.lua: service-side revocation (abandon or completed booking).
-- KEYS: 1 lease:<user>
-- ARGV: 1 revokedPrefix ("wr:{S}:revoked:"), 2 graceMs
-- Reply: {1, jti} when a live lease was revoked, {0} when there was none.
local lease = redis.call('GET', KEYS[1])
if not lease then return {0} end
local l = cjson.decode(lease)
local ttl = redis.call('PTTL', KEYS[1])
if ttl < 0 then ttl = 0 end
redis.call('SET', ARGV[1] .. l.jti, '1', 'PX', ttl + tonumber(ARGV[2]))
redis.call('DEL', KEYS[1])
return {1, l.jti}
