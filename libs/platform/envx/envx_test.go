package envx

import (
	"context"
	"encoding/json"
	"testing"

	"seatflow/libs/events"
	"seatflow/libs/platform/logx"
)

func TestNew(t *testing.T) {
	ctx := logx.With(context.Background(), "trace-1", "corr-1")
	tests := []struct {
		name    string
		actor   Actor
		payload any
		wantErr bool
	}{
		{"valid", Actor{ID: "u1", Role: "customer"}, map[string]any{"seatIds": []string{"A1"}}, false},
		{"system actor", Actor{ID: "seat", Role: "system"}, struct{ X int }{1}, false},
		{"unknown role", Actor{ID: "u1", Role: "root"}, map[string]any{}, true},
		{"empty actor id", Actor{ID: "", Role: "customer"}, map[string]any{}, true},
		{"non-object payload", Actor{ID: "u1", Role: "customer"}, []int{1}, true},
		{"bad type", Actor{ID: "u1", Role: "customer"}, map[string]any{"seatIds": []string{"A1"}}, true},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			typ := "SeatHeld"
			if tc.name == "bad type" {
				typ = "seat_held"
			}
			env, err := New("seat", typ, "show-1", 3, tc.actor, ctx, tc.payload)
			if (err != nil) != tc.wantErr {
				t.Fatalf("err=%v wantErr=%v", err, tc.wantErr)
			}
			if tc.wantErr {
				return
			}
			raw, _ := json.Marshal(env)
			if _, err := events.Parse(raw); err != nil {
				t.Fatalf("does not validate: %v", err)
			}
			if env.CausationID != env.CorrelationID {
				t.Fatalf("causationId %q must default to correlationId %q", env.CausationID, env.CorrelationID)
			}
			if env.TraceID != "trace-1" || env.CorrelationID != "corr-1" || env.AggregateSeq != 3 || env.Version != 1 {
				t.Fatalf("env=%+v", env)
			}
		})
	}
}

func TestNewWithoutContextIDsGeneratesThem(t *testing.T) {
	env, err := New("seat", "SeatHeld", "s", 0, Actor{ID: "x", Role: "system"}, context.Background(), map[string]any{})
	if err != nil {
		t.Fatal(err)
	}
	if env.TraceID == "" || env.CorrelationID == "" || env.CausationID == "" {
		t.Fatalf("%+v", env)
	}
}
