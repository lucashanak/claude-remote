package lane

import (
	"errors"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

var a, b = tmuxgate.SessionKey{Pid: 1, Start: "1", ID: "$1"}, tmuxgate.SessionKey{Pid: 2, Start: "1", ID: "$1"}

// The turns come in the order of asking; another server's session of the same id is another lane.
func TestTurnsComeInOrder(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		l := &Lanes{}
		free, _ := l.Acquire(a, 0)
		if other, ok := l.Acquire(b, 0); !ok {
			t.Fatal("another session waits")
		} else {
			other()
		}
		var mu sync.Mutex
		var got []int
		for i := range 5 {
			go func() {
				r, ok := l.Acquire(a, time.Minute)
				if !ok {
					t.Error("no turn")
					return
				}
				mu.Lock()
				got = append(got, i)
				mu.Unlock()
				time.Sleep(time.Millisecond)
				r()
			}()
			synctest.Wait()
		}
		mu.Lock()
		if len(got) != 0 {
			t.Fatal("two hold one session")
		}
		mu.Unlock()
		free()
		free() // a second release gives nothing away
		time.Sleep(time.Second)
		mu.Lock()
		defer mu.Unlock()
		if !slices.Equal(got, []int{0, 1, 2, 3, 4}) {
			t.Fatal(got)
		}
		l.mu.Lock()
		defer l.mu.Unlock()
		if len(l.wait) != 0 {
			t.Fatal("lanes left", l.wait)
		}
	})
}

// One that waited long enough goes away and takes no turn from those behind it.
func TestAcquireGivesUp(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		l := &Lanes{}
		free, _ := l.Acquire(a, 0)
		at := time.Now()
		var late, done atomic.Bool
		go func() { r, ok := l.Acquire(a, 100*time.Millisecond); late.Store(ok || r != nil) }()
		synctest.Wait()
		go func() { _, ok := l.Acquire(a, time.Minute); done.Store(ok) }()
		time.Sleep(time.Second)
		if late.Load() {
			t.Fatal("got a turn that is taken")
		}
		free()
		synctest.Wait()
		if !done.Load() || time.Since(at) != time.Second {
			t.Fatal("the turn went to the one that left")
		}
	})
}

type tm struct {
	guard, list error
	del         error
	bufs        []string
	gone        []string
	asked       int
}

func (f *tm) Guard() (string, error)     { return "", f.guard }
func (f *tm) Buffers() ([]string, error) { f.asked++; return f.bufs, f.list }
func (f *tm) DeleteBuffer(n string) error {
	if f.del == nil {
		f.gone = append(f.gone, n)
	}
	return f.del
}

// Clean deletes what nobody uses, once, and only when tmux answered behind the guard.
func TestClean(t *testing.T) {
	x := &Buffers{}
	mine := x.New()
	f := &tm{guard: errors.New("no"), bufs: []string{"crp-in-0", mine}}
	x.Clean(f)
	f.guard, f.list = nil, errors.New("no")
	x.Clean(f)
	if len(f.gone) != 0 {
		t.Fatal(f.gone)
	}
	f.list, f.del = nil, tmuxgate.ErrTimeout
	x.Clean(f)
	f.del = nil
	x.Clean(f)
	if !slices.Equal(f.gone, []string{"crp-in-0"}) {
		t.Fatal(f.gone)
	}
	n := f.asked
	x.Clean(f)
	if f.asked != n {
		t.Fatal("cleans again and again")
	}
	x.Lost(mine)
	x.Clean(f)
	if !slices.Contains(f.gone, mine) {
		t.Fatal("a lost buffer stays")
	}
	if y := x.New(); y == x.New() || len(y) != len("crp-in-")+16 {
		t.Fatal(y)
	}
}
