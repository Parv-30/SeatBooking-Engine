module seatflow/loadtest

go 1.25.0

require seatflow/libs/platform v0.0.0

require github.com/golang-jwt/jwt/v5 v5.4.0 // indirect

replace seatflow/libs/platform => ../libs/platform

replace seatflow/libs/events => ../libs/events
