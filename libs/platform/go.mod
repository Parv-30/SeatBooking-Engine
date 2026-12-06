module seatflow/libs/platform

go 1.25.0

require (
	github.com/golang-jwt/jwt/v5 v5.4.0
	seatflow/libs/events v0.0.0
)

replace seatflow/libs/events => ../events

require github.com/santhosh-tekuri/jsonschema/v5 v5.3.1 // indirect
