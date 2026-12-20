package store

import (
	"context"
	"errors"
	"slices"
	"testing"
	"testing/synctest"
	"time"
)

func TestMediaCleanupRetriesIndependently(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := openTestStore(t)
		s.db.SetMaxOpenConns(1)
		ctx := t.Context()
		_, err := s.db.Exec(`INSERT INTO session_cleanup VALUES
            ('first','A','x','1','aaa'),('second','B','y','2','bbb'),('third','B','z','3',NULL)`)
		requireOK(t, err)
		var calls []string
		failure := errors.New("temporary failure")
		queue := s.MediaCleanup(func(call context.Context, room, alias string) error {
			// One connection suffices. The pending-row cursor must be closed.
			requireOK(t, s.db.PingContext(call))
			calls = append(calls, room+alias)
			if room == "A" {
				return failure
			}
			return nil
		})
		pending, _, err := queue.Drain(ctx)
		if !errors.Is(err, failure) || pending != 1 || !slices.Equal(calls, []string{"Aaaa", "Bbbb"}) {
			t.Fatal("first pass", calls, pending, err)
		}
		time.Sleep(time.Second)
		pending, age, err := queue.Drain(ctx)
		if !errors.Is(err, failure) || pending != 1 || age != time.Second || len(calls) != 2 {
			t.Fatal("retry backoff", calls, pending, age, err)
		}
		failure = nil
		time.Sleep(4 * time.Second)
		pending, age, err = queue.Drain(ctx)
		requireOK(t, err)
		if pending != 0 || age != 0 || !slices.Equal(calls, []string{"Aaaa", "Bbbb", "Aaaa"}) {
			t.Fatal("recovery", calls, pending, age)
		}
	})
}

func TestMediaCleanupTimeoutAndRestart(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := openTestStore(t)
		ctx := t.Context()
		_, err := s.db.Exec(`INSERT INTO session_cleanup VALUES
            ('a','room','x','1','slow'),('b','room','y','2','ready')`)
		requireOK(t, err)
		queue := s.MediaCleanup(func(call context.Context, _, alias string) error {
			if alias == "slow" {
				<-call.Done()
				return call.Err()
			}
			return nil
		})
		work, cancel := context.WithTimeout(ctx, 2*time.Second)
		defer cancel()
		pending, _, err := queue.Drain(work)
		if !errors.Is(err, context.DeadlineExceeded) || work.Err() != nil || pending != 1 {
			t.Fatal("slow job consumed the batch deadline", pending, err)
		}
		requireOK(t, s.Close())
		reopened, err := Open(ctx, s.Path())
		requireOK(t, err)
		defer reopened.Close()
		var retried []string
		restarted := reopened.MediaCleanup(func(_ context.Context, _, alias string) error {
			retried = append(retried, alias)
			return nil
		})
		pending, _, err = restarted.Drain(ctx)
		requireOK(t, err)
		if pending != 0 || !slices.Equal(retried, []string{"slow"}) {
			t.Fatal("restart did not finish only the outstanding removal", pending, retried)
		}
	})
}
