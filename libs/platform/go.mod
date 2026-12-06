module seatflow/libs/platform

go 1.23

require seatflow/libs/events v0.0.0

replace seatflow/libs/events => ../events

require github.com/santhosh-tekuri/jsonschema/v5 v5.3.1 // indirect
