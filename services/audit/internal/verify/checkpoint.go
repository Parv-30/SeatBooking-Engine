package verify

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/services/audit/internal/chain"
)

// The checkpoint file holds one signed JSON object per line. It lives outside the database, so that
// someone who can rewrite a whole chain there, hashes included, still cannot make it match. What it
// cannot show: changes to rows added since the last checkpoint, and lines cut from the end of the file.

// Head is the last row of one chain.
type Head struct {
	Producer    string `json:"producer"`
	AggregateID string `json:"aggregateId"`
	ChainIndex  int64  `json:"chainIndex"`
	Hash        string `json:"hash"`
}

// Checkpoint is one line of the file.
type Checkpoint struct {
	N         int64     `json:"n"` // 1, 2, 3, ...
	At        time.Time `json:"at"`
	Prev      string    `json:"prev"`                // signature of the previous line, "" for the first
	Heads     []Head    `json:"heads"`               // only chains that moved since the previous checkpoint
	Signature string    `json:"signature,omitempty"` // base64 Ed25519 over chain.Canonical of the object without it
}

// signed is the bytes a checkpoint's signature covers.
func signed(c Checkpoint) ([]byte, error) {
	c.Signature = ""
	raw, err := json.Marshal(c)
	if err != nil {
		return nil, err
	}
	return chain.Canonical(raw)
}

type file struct {
	verified []Checkpoint // the lines that are really ours
	breaks   []Break
	last     Checkpoint // the last readable line, signed or not: the next one follows it
	size     int64      // up to and including the last newline
	partial  bool       // bytes follow it: an append that never finished
}

func readFile(path string, pub ed25519.PublicKey) (file, error) {
	var f file
	data, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return f, nil
	}
	if err != nil {
		return f, fmt.Errorf("verify: checkpoint file: %w", err)
	}
	f.size = int64(bytes.LastIndexByte(data, '\n') + 1)
	f.partial = f.size < int64(len(data))
	wantN, wantPrev, synced := int64(1), "", true
	for i, line := range bytes.SplitAfter(data[:f.size], []byte("\n")) {
		if len(line) == 0 {
			continue
		}
		bad := func(reason string) {
			f.breaks = append(f.breaks, Break{AggregateID: "checkpoint file", ChainIndex: int64(i + 1), Reason: reason})
		}
		var c Checkpoint
		if json.Unmarshal(line, &c) != nil {
			bad(ReasonSignature)
			synced = false // what the next line should follow is unknown
			continue
		}
		msg, err := signed(c)
		if err != nil {
			return f, fmt.Errorf("verify: checkpoint file: %w", err)
		}
		sig, err := base64.StdEncoding.DecodeString(c.Signature)
		switch {
		case err != nil || !ed25519.Verify(pub, msg, sig):
			bad(ReasonSignature)
		default:
			f.verified = append(f.verified, c)
			if synced && (c.N != wantN || c.Prev != wantPrev) {
				bad(ReasonSequence)
			}
		}
		wantN, wantPrev, synced = c.N+1, c.Signature, true
		f.last = c
	}
	return f, nil
}

// LoadCheckpoints returns the lines signed with our key and what is wrong with the file. A missing file
// is empty; an unterminated last line is an append in progress and is ignored.
func LoadCheckpoints(path string, pub ed25519.PublicKey) ([]Checkpoint, []Break, error) {
	f, err := readFile(path, pub)
	return f.verified, f.breaks, err
}

// WriteCheckpoint signs the head of every chain that moved since the file last listed it and appends
// them as one line. It returns how many there were and writes nothing when there are none.
func WriteCheckpoint(ctx context.Context, pool *pgxpool.Pool, path string, priv ed25519.PrivateKey) (int, error) {
	return writeHeads(ctx, path, priv, func(ctx context.Context) ([]Head, error) {
		rows, err := pool.Query(ctx, `SELECT DISTINCT ON (producer, aggregate_id)
				producer, aggregate_id, chain_index, event_hash
			FROM audit_event ORDER BY producer, aggregate_id, chain_index DESC`)
		if err != nil {
			return nil, err
		}
		return pgx.CollectRows(rows, pgx.RowToStructByPos[Head])
	})
}

func writeHeads(ctx context.Context, path string, priv ed25519.PrivateKey, heads func(context.Context) ([]Head, error)) (int, error) {
	// The service and /audit -checkpoint can run at once.
	unlock, err := lock(ctx, path+".lock")
	if err != nil {
		return 0, fmt.Errorf("verify: checkpoint: %w", err)
	}
	defer unlock()
	pub, ok := priv.Public().(ed25519.PublicKey)
	if !ok {
		return 0, errors.New("verify: checkpoint: not an Ed25519 key")
	}
	f, err := readFile(path, pub)
	if err != nil {
		return 0, err
	}
	listed := map[[2]string]Head{}
	for _, c := range f.verified {
		for _, h := range c.Heads {
			listed[[2]string{h.Producer, h.AggregateID}] = h
		}
	}
	// Read under the lock, so a later line never lists an older head than an earlier one.
	current, err := heads(ctx)
	if err != nil {
		return 0, fmt.Errorf("verify: checkpoint: %w", err)
	}
	c := Checkpoint{N: f.last.N + 1, At: time.Now().UTC(), Prev: f.last.Signature}
	for _, h := range current {
		if listed[[2]string{h.Producer, h.AggregateID}] != h {
			c.Heads = append(c.Heads, h)
		}
	}
	if len(c.Heads) == 0 {
		return 0, nil
	}
	msg, err := signed(c)
	if err != nil {
		return 0, fmt.Errorf("verify: checkpoint: %w", err)
	}
	c.Signature = base64.StdEncoding.EncodeToString(ed25519.Sign(priv, msg))
	line, err := json.Marshal(c)
	if err != nil {
		return 0, fmt.Errorf("verify: checkpoint: %w", err)
	}
	if f.partial {
		if err := os.Truncate(path, f.size); err != nil {
			return 0, fmt.Errorf("verify: checkpoint: %w", err)
		}
	}
	if err := appendSync(path, append(line, '\n')); err != nil {
		return 0, fmt.Errorf("verify: checkpoint: %w", err)
	}
	return len(c.Heads), nil
}

func appendSync(path string, data []byte) (err error) {
	f, err := os.OpenFile(path, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, f.Close()) }()
	if _, err := f.Write(data); err != nil {
		return err
	}
	return f.Sync()
}

// staleLock is how old a lock must be to count as left by a writer that died.
const staleLock = time.Minute

func lock(ctx context.Context, path string) (func(), error) {
	for {
		f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
		if err == nil {
			_ = f.Close()
			return func() { _ = os.Remove(path) }, nil
		}
		if !errors.Is(err, fs.ErrExist) {
			return nil, err
		}
		if info, err := os.Stat(path); err == nil && time.Since(info.ModTime()) > staleLock {
			_ = os.Remove(path)
			continue
		}
		select {
		case <-ctx.Done():
			return nil, fmt.Errorf("another checkpoint is being written (%s): %w", path, ctx.Err())
		case <-time.After(50 * time.Millisecond):
		}
	}
}
