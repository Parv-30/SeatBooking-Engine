-- deactivate.lua: drop a show from the scheduler registry iff its queue is
-- empty, atomically (a concurrent join either lands before this script and
-- keeps the show registered, or re-registers it afterwards).
-- KEYS: 1 registry SET, 2 q   ARGV: 1 showId
-- Single-Redis only: the registry key is global (not in the show's hash slot).
if redis.call('ZCARD', KEYS[2]) == 0 then return redis.call('SREM', KEYS[1], ARGV[1]) end
return 0
