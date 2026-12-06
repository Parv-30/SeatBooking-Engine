-- Live seat feed publisher. Display only: no hold or reserve decision reads
-- feedver or the channel.
-- KEYS[1]=feedver:{S} KEYS[2]=feed:{S}
-- ARGV: groups of 3 = seatId, state, expiresAt (state RESYNC means "re-fetch the
-- snapshot": seatId and expiresAt are ignored).
-- INCR and PUBLISH run in one script, so for one show the versions arrive on the
-- channel strictly in increasing order, whatever the number of publishers.
-- Returns the last version issued.
local last = 0
local n = #ARGV
local i = 1
while i + 2 <= n do
  local v = redis.call('INCR', KEYS[1])
  local msg
  if ARGV[i + 1] == 'RESYNC' then
    msg = {feedVersion = v, resync = true}
  else
    msg = {feedVersion = v, seatId = ARGV[i], state = ARGV[i + 1]}
    if ARGV[i + 2] ~= '' then msg.expiresAt = ARGV[i + 2] end
  end
  redis.call('PUBLISH', KEYS[2], cjson.encode(msg))
  last = v
  i = i + 3
end
return last
