package hold

import (
	"context"

	"seatflow/services/seat/internal/layout"
)

// LayoutShows adapts layout.Store plus the Redis gate to the Shows interface.
type LayoutShows struct {
	Store *layout.Store
	Gate  layout.RedisLayout
}

// State implements Shows.
func (l LayoutShows) State(ctx context.Context, showID string) (layout.ShowState, error) {
	return l.Store.State(ctx, showID)
}

// EnsureLoaded implements Shows.
func (l LayoutShows) EnsureLoaded(ctx context.Context, showID string) error {
	return l.Store.EnsureLoaded(ctx, l.Gate, showID)
}
