//go:build integration

package hold_test

import (
	"context"
	"testing"
	"time"

	"seatflow/libs/events"
	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/hold"
	"seatflow/services/seat/internal/outbox"
)

func TestOutboxEventsWriteSchemaValidHoldEvents(t *testing.T) {
	pool := dbtest.Pool(t)
	ev := hold.NewAsyncEvents(pool, outbox.New(), hold.AsyncEventsConfig{FlushInterval: 10 * time.Millisecond})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { ev.Run(ctx); close(done) }()
	if err := ev.SeatHeld(ctx, hold.SeatHeld{ShowID: "show-h", HoldID: "h1", UserID: "u1", SeatIDs: []string{"A1", "A2"},
		ShowVersion: 2, Generation: 1, Counter: 7, ExpiresAt: time.Now().Add(5 * time.Minute)}); err != nil {
		t.Fatal(err)
	}
	if err := ev.SeatHoldReleased(ctx, hold.SeatHoldReleased{ShowID: "show-h", HoldID: "h1", UserID: "u1", Reason: "RELEASED", Generation: 1}); err != nil {
		t.Fatal(err)
	}
	cancel() // graceful shutdown flushes the queue
	<-done
	rows, err := pool.Query(context.Background(), `SELECT topic, key, aggregate_seq, body FROM outbox ORDER BY id`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	want := []string{"SeatHeld", "SeatHoldReleased"}
	i := 0
	for rows.Next() {
		var topic, key string
		var seq int64
		var body []byte
		if err := rows.Scan(&topic, &key, &seq, &body); err != nil {
			t.Fatal(err)
		}
		env, err := events.Parse(body)
		if err != nil || env.Type != want[i] || topic != "seat.events" || key != "show-h" || seq != int64(i+1) {
			t.Fatalf("row %d: %+v topic=%s key=%s seq=%d err=%v", i, env.Type, topic, key, seq, err)
		}
		i++
	}
	if i != 2 {
		t.Fatalf("got %d rows, want 2", i)
	}
}
