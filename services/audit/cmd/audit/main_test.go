package main

import (
	"testing"

	"github.com/prometheus/client_golang/prometheus/testutil"

	"seatflow/services/audit/internal/chain"
	"seatflow/services/audit/internal/store"
)

func TestCountBusinessEvents(t *testing.T) {
	m := newMetrics()
	// Every type a dashboard panel shows exists from the start, so increase() sees the first one.
	if got := testutil.CollectAndCount(m.business, "audit_business_events_total"); got != len(panelTypes) {
		t.Fatalf("series at start = %d, want %d", got, len(panelTypes))
	}
	m.count([]store.Appended{
		{Kind: chain.EVENT, Type: "BookingConfirmed"},
		{Kind: chain.EVENT, Type: "SeatHeld"},
		{Kind: chain.GAP},
		{Kind: chain.CONFLICT, Type: "BookingConfirmed"}, // a second claim on a sequence number is not a business event
	})
	for typ, want := range map[string]float64{"BookingConfirmed": 1, "SeatHeld": 1, "BookingCreated": 0} {
		if got := testutil.ToFloat64(m.business.WithLabelValues(typ)); got != want {
			t.Errorf("%s = %v, want %v", typ, got, want)
		}
	}
	if got := testutil.ToFloat64(m.appended.WithLabelValues("GAP")); got != 1 {
		t.Errorf("appended GAP = %v", got)
	}
}
