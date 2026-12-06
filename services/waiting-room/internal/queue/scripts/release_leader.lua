-- release_leader.lua: give up leadership only if we still own it.
-- KEYS: 1 leader   ARGV: 1 owner
if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
return 0
