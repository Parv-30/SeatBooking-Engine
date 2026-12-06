-- KEYS[1]=idem:{S}:<user>:<key> ARGV[1]=nonce
-- Deletes the placeholder only while it is still ours (never a finished record).
local v = redis.call('GET', KEYS[1])
if not v then return 0 end
local rec = cjson.decode(v)
if rec.n ~= ARGV[1] then return 0 end
redis.call('DEL', KEYS[1])
return 1
