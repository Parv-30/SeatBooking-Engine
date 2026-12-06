-- status.lua: position or lease; every call is also the heartbeat.
-- KEYS: 1 q, 2 hb, 3 lease:<user>
-- ARGV: 1 user
-- Reply: {'ADMITTED', leaseJSON} | {'NONE'} | {'QUEUED', position, queueSize}
local lease = redis.call('GET', KEYS[3])
if lease then return {'ADMITTED', lease} end
local rank = redis.call('ZRANK', KEYS[1], ARGV[1])
if rank == false then return {'NONE'} end
local t = redis.call('TIME')
local now_ms = math.floor((tonumber(t[1]) * 1000000 + tonumber(t[2])) / 1000)
redis.call('ZADD', KEYS[2], string.format('%.0f', now_ms), ARGV[1])
return {'QUEUED', rank + 1, redis.call('ZCARD', KEYS[1])}
