module seatflow/services/waiting-room

go 1.25.0

require (
	github.com/google/uuid v1.6.0
	github.com/redis/go-redis/v9 v9.7.3
	seatflow/libs/platform v0.0.0
)

require (
	github.com/cespare/xxhash/v2 v2.3.0 // indirect
	github.com/dgryski/go-rendezvous v0.0.0-20200823014737-9f7001d12a5f // indirect
	github.com/golang-jwt/jwt/v5 v5.4.0 // indirect
)

replace seatflow/libs/platform => ../../libs/platform

replace seatflow/libs/events => ../../libs/events
