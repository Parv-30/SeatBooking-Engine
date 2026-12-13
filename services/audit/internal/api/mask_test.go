package api_test

import (
	"bytes"
	"encoding/json"
	"testing"

	"seatflow/services/audit/internal/api"
	"seatflow/services/audit/internal/store"
)

const customer = "3f2a1c9e-1111-2222-3333-444455556666"

func row(role, userID, canonical string) store.Row {
	return store.Row{ID: 1, Producer: "booking", AggregateID: "b1", ChainIndex: 1, Kind: "EVENT", Seq: 1, SeqTo: 1,
		Type: "BookingCreated", ActorRole: role, UserID: userID, Canonical: canonical}
}

func masked(t *testing.T, items ...any) string {
	t.Helper()
	body, err := json.Marshal(items)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(body, []byte("444455556666")) {
		t.Fatalf("not masked: %s", body)
	}
	return string(body)
}

func TestCustomerIdentifiersAreMasked(t *testing.T) {
	item := api.Mask(row("customer", customer,
		`{"actor":{"id":"`+customer+`","role":"customer"},"payload":{"userId":"`+customer+`","note":"`+customer+`"}}`))
	masked(t, item)
	if item.Actor.ID != "3f2a1c9e****" {
		t.Fatalf("actor = %+v", item.Actor)
	}
}

// An id can hide anywhere: inside a longer string, in a list, in a column copied from the content.
func TestIdentifiersAreMaskedWhereverTheyAppear(t *testing.T) {
	r := row("customer", customer,
		`{"actor":{"id":"`+customer+`","role":"customer"},"correlationId":"`+customer+`","causationId":"x-`+customer+`",`+
			`"payload":{"keys":["booking:`+customer+`"],"actorId":"`+customer+`","`+customer+`":1}}`)
	r.AggregateID = customer
	masked(t, api.Mask(r))
}

// The userId key is masked even when nothing in the row says it is a customer's, and an id one row names
// is masked in every row of the answer.
func TestUserIDKeyAndIdentifiersOfOtherRows(t *testing.T) {
	named := row("system", "", `{"actor":{"id":"seat","role":"system"},"payload":{"userId":"`+customer+`"}}`)
	other := row("system", "", `{"actor":{"id":"seat","role":"system"},"payload":{"requestedBy":"`+customer+`"}}`)
	items := api.MaskAll([]store.Row{other, named})
	masked(t, items[0], items[1])
}

func TestStaffIdsAndOtherContentStayReadable(t *testing.T) {
	item := api.Mask(row("admin", "",
		`{"actor":{"id":"`+customer+`","role":"admin"},"correlationId":"c1","payload":{"amountPaise":1234567890123456789}}`))
	if item.Actor.ID != customer || item.CorrelationID != "c1" || string(item.Payload) != `{"amountPaise":1234567890123456789}` {
		t.Fatalf("item = %+v payload %s", item, item.Payload)
	}
	// A short customer id is not given away by its own prefix.
	if got := api.Mask(row("customer", "u1", `{"actor":{"id":"u1","role":"customer"},"payload":{}}`)).Actor.ID; got != "****" {
		t.Fatalf("short id masked as %q", got)
	}
}

func TestGapRowsHaveNoActorOrPayload(t *testing.T) {
	r := row("", "", `{"aggregateId":"b1","fromSeq":2,"producer":"booking","toSeq":3,"type":"GAP"}`)
	r.Kind, r.Type, r.Seq, r.SeqTo = "GAP", "GAP", 2, 3
	item := api.Mask(r)
	if item.Actor != nil || item.Payload != nil || item.EventID != "" || item.Seq != 2 || item.SeqTo != 3 {
		t.Fatalf("item = %+v", item)
	}
}
