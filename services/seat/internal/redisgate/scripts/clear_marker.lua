-- KEYS[1..n]=hold:{S}:<seat>  ARGV[1..n]=owner marker ("booking:<id>") expected in the key
-- Deletes a seat key ONLY when it still carries that exact owner marker, so it can
-- never remove a live hold (holdId owner) or another booking's marker.
local cleared = 0
for i = 1, #KEYS do
  local v = redis.call('GET', KEYS[i])
  if v then
    local ok, d = pcall(cjson.decode, v)
    if ok and type(d) == 'table' and d.h == ARGV[i] then
      redis.call('DEL', KEYS[i])
      cleared = cleared + 1
    end
  end
end
return cleared
