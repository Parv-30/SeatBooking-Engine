-- KEYS[1]=idem:{S}:<user>:<key>
-- ARGV[1]=nonce ARGV[2]=status ARGV[3]=response JSON (kept verbatim) ARGV[4]=ttlMs
-- Replaces our own placeholder with the final record; a no-op when the
-- placeholder expired or belongs to another request.
local v = redis.call('GET', KEYS[1])
if not v then return 0 end
local rec = cjson.decode(v)
if rec.n ~= ARGV[1] then return 0 end
redis.call('SET', KEYS[1], '{"h":' .. cjson.encode(rec.h) .. ',"s":' .. ARGV[2] .. ',"r":' .. ARGV[3] .. '}', 'PX', ARGV[4])
return 1
