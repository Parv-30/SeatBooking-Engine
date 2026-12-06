-- KEYS[1]=holdrec:{S}:<holdId> KEYS[2]=uhold:{S}:<user> KEYS[3..]=hold:{S}:<seat>
-- ARGV[1]=holdId ARGV[2]=currentShowVersion ARGV[3]='1' to remove regardless of version
-- Removes one hold only if its recorded showVersion is stale (or ARGV[3]=='1').
-- Seat/user keys are removed only when they still belong to this holdId.
local v = redis.call('HGET', KEYS[1], 'showVersion')
if not v then return 0 end
if ARGV[3] ~= '1' and tonumber(v) >= tonumber(ARGV[2]) then return 0 end
for i = 3, #KEYS do
  local raw = redis.call('GET', KEYS[i])
  if raw then
    local ok, rec = pcall(cjson.decode, raw)
    if ok and type(rec) == 'table' and rec.h == ARGV[1] then redis.call('DEL', KEYS[i]) end
  end
end
if redis.call('GET', KEYS[2]) == ARGV[1] then redis.call('DEL', KEYS[2]) end
redis.call('DEL', KEYS[1])
return 1
