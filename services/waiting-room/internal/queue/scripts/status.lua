-- status.lua: position or lease; every call is also the heartbeat.
-- KEYS: 1 q, 2 hb, 3 lease:<user>, 4 wr:active
-- ARGV: 1 user, 2 showId
-- A queued caller re-registers the show defensively (idempotent SADD), so even
-- an entry orphaned from the registry is picked up again by the scheduler.
-- Reply: {'ADMITTED', leaseJSON} | {'NONE'} | {'QUEUED', position, queueSize}
local lease = redis.call('GET', KEYS[3])
if lease then return {'ADMITTED', lease} end
local rank = redis.call('ZRANK', KEYS[1], ARGV[1])
if rank == false then return {'NONE'} end
local t = redis.call('TIME')
local now_ms = math.floor((tonumber(t[1]) * 1000000 + tonumber(t[2])) / 1000)
redis.call('ZADD', KEYS[2], string.format('%.0f', now_ms), ARGV[1])
redis.call('SADD', KEYS[4], ARGV[2])
return {'QUEUED', rank + 1, redis.call('ZCARD', KEYS[1])}
