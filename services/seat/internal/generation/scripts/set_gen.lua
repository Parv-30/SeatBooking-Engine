-- Monotonic publish of the generation: set sf:gen only when it is missing or
-- lower than ARGV[1]. Returns the value now stored (as a string), so a caller
-- whose generation was superseded by a concurrent bump can tell.
local cur = redis.call('GET', KEYS[1])
if (not cur) or (tonumber(cur) == nil) or (tonumber(cur) < tonumber(ARGV[1])) then
  redis.call('SET', KEYS[1], ARGV[1])
  return ARGV[1]
end
return cur
