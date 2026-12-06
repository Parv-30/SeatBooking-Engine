-- KEYS[1..n]=hold:{S}:<seat>
-- ARGV[1]=holdId whose key may be replaced ("" = none)
-- ARGV[2+3(i-1)]=marker JSON  ARGV[3+3(i-1)]=marker h ("booking:<id>")  ARGV[4+3(i-1)]=ttl ms (0 = no expiry)
-- Writes the owner marker on a seat key ONLY when the key is absent, already
-- carries this booking's marker, or still names the booking's own hold. A key
-- owned by anybody else (another hold, another booking's marker) is left alone,
-- so a late repair can never overwrite a newer owner. Returns the number written.
local holdId = ARGV[1]
local written = 0
for i = 1, #KEYS do
  local base = 2 + (i - 1) * 3
  local val, h, ttl = ARGV[base], ARGV[base + 1], tonumber(ARGV[base + 2])
  local cur = redis.call('GET', KEYS[i])
  local ok = false
  if not cur then
    ok = true
  else
    local good, d = pcall(cjson.decode, cur)
    if good and type(d) == 'table' and (d.h == h or (holdId ~= '' and d.h == holdId)) then ok = true end
  end
  if ok then
    if ttl and ttl > 0 then
      redis.call('SET', KEYS[i], val, 'PX', ttl)
    else
      redis.call('SET', KEYS[i], val)
    end
    written = written + 1
  end
end
return written
