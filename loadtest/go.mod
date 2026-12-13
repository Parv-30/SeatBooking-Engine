module seatflow/loadtest

go 1.26.0

require seatflow/libs/platform v0.0.0

require (
	github.com/cespare/xxhash/v2 v2.3.0 // indirect
	github.com/golang-jwt/jwt/v5 v5.4.0 // indirect
	go.opentelemetry.io/otel v1.48.0 // indirect
	go.opentelemetry.io/otel/trace v1.48.0 // indirect
)

replace seatflow/libs/platform => ../libs/platform

replace seatflow/libs/events => ../libs/events
