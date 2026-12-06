package main

import (
	"reflect"
	"testing"
)

func TestCompare(t *testing.T) {
	pgConfirmed := PGSeat{ShowID: "s", SeatID: "A1", BookingID: "b1", Status: "CONFIRMED", HoldID: "h1", Live: true}
	pgPending := PGSeat{ShowID: "s", SeatID: "A2", BookingID: "b2", Status: "PENDING_PAYMENT", HoldID: "h2", Live: true}
	pgExpired := PGSeat{ShowID: "s", SeatID: "A3", BookingID: "b3", Status: "PENDING_PAYMENT", HoldID: "h3", Live: false}

	tests := []struct {
		name string
		pg   []PGSeat
		rd   []RedisSeat
		want []string // kinds, in report order
	}{
		{"empty", nil, nil, nil},
		{"marker names the booking", []PGSeat{pgConfirmed}, []RedisSeat{{"s", "A1", "booking:b1", ""}}, nil},
		{"reservation hold names the booking", []PGSeat{pgPending}, []RedisSeat{{"s", "A2", "h2", "RESERVED"}}, nil},
		{"marker of another booking", []PGSeat{pgConfirmed}, []RedisSeat{{"s", "A1", "booking:other", ""}}, []string{KindNamesOtherBooking}},
		{"hold of another user", []PGSeat{pgPending}, []RedisSeat{{"s", "A2", "someone-elses-hold", "HELD"}}, []string{KindNamesOtherBooking}},
		{"hold id without a reservation row never matches", []PGSeat{{ShowID: "s", SeatID: "A1", BookingID: "b1", Status: "CONFIRMED", Live: true}},
			[]RedisSeat{{"s", "A1", "", ""}}, []string{KindNamesOtherBooking}},
		{"live reservation missing in redis", []PGSeat{pgConfirmed}, nil, []string{KindMissingOwner}},
		{"expired pending reservation missing in redis is the sweeper's job", []PGSeat{pgExpired}, nil, nil},
		{"orphan marker", nil, []RedisSeat{{"s", "B1", "booking:gone", ""}}, []string{KindOrphanMarker}},
		{"orphan reserved hold", nil, []RedisSeat{{"s", "B2", "h9", "RESERVED"}}, []string{KindOrphanReserved}},
		{"plain HELD hold without postgres row is normal", nil, []RedisSeat{{"s", "B3", "h8", "HELD"}}, nil},
		{"RESERVING hold without postgres row is transient", nil, []RedisSeat{{"s", "B4", "h7", "RESERVING"}}, nil},
		{"same seat id in another show does not match", []PGSeat{pgConfirmed}, []RedisSeat{{"other", "A1", "booking:b1", ""}}, []string{KindMissingOwner, KindOrphanMarker}},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			var got []string
			for _, d := range Compare(tt.pg, tt.rd) {
				got = append(got, d.Kind)
			}
			if !reflect.DeepEqual(got, tt.want) {
				t.Fatalf("got %v, want %v", got, tt.want)
			}
		})
	}
}
