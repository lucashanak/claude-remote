// Package lane is what the writers into a tmux session share (batch B7): the turn to write into it, and the list of
// crd's own paste buffers. in.once and the terminal use the same ones.
package lane

import (
	"crypto/rand"
	"encoding/hex"
	"slices"
	"sync"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// Lanes gives turns: one writer per session, in the order they came. The key is the session itself, never its name: a
// session may be renamed while somebody writes.
type Lanes struct {
	mu   sync.Mutex
	wait map[tmuxgate.SessionKey][]chan struct{} // present = taken; the ones waiting, first come first
}

// Shared and Buffers are those of the daemon.
var (
	Shared = &Lanes{}
	Bufs   = &Buffers{}
)

// Acquire waits for the turn, at most d. release gives it back and may be called again.
func (l *Lanes) Acquire(k tmuxgate.SessionKey, d time.Duration) (release func(), ok bool) {
	l.mu.Lock()
	if l.wait == nil {
		l.wait = map[tmuxgate.SessionKey][]chan struct{}{}
	}
	if q, taken := l.wait[k]; taken {
		turn := make(chan struct{})
		l.wait[k] = append(q, turn)
		l.mu.Unlock()
		t := time.NewTimer(d)
		defer t.Stop()
		select {
		case <-turn:
		case <-t.C:
			l.mu.Lock()
			if i := slices.Index(l.wait[k], turn); i >= 0 {
				l.wait[k] = slices.Delete(l.wait[k], i, i+1)
				l.mu.Unlock()
				return nil, false
			}
			l.mu.Unlock() // the turn came at the same moment
		}
	} else {
		l.wait[k] = nil
		l.mu.Unlock()
	}
	var once sync.Once
	return func() { once.Do(func() { l.next(k) }) }, true
}

func (l *Lanes) next(k tmuxgate.SessionKey) {
	l.mu.Lock()
	defer l.mu.Unlock()
	q := l.wait[k]
	if len(q) == 0 {
		delete(l.wait, k)
		return
	}
	l.wait[k] = q[1:]
	close(q[0])
}

// Tmux is what Buffers needs of the gate.
type Tmux interface {
	Guard() (inode string, err error)
	Buffers() ([]string, error)
	DeleteBuffer(buf string) error
}

// Buffers are the crp-in-* buffers this daemon uses now.
type Buffers struct {
	mu      sync.Mutex
	own     map[string]bool
	cleanMu sync.Mutex
	cleaned bool
}

// New names a buffer; Drop forgets it.
func (b *Buffers) New() string {
	var r [8]byte
	_, _ = rand.Read(r[:])
	name := tmuxgate.BufPrefix + hex.EncodeToString(r[:])
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.own == nil {
		b.own = map[string]bool{}
	}
	b.own[name] = true
	return name
}

// Drop forgets a buffer that is gone.
func (b *Buffers) Drop(name string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	delete(b.own, name)
}

// Lost forgets a buffer that may still be in tmux: the next Clean deletes it.
func (b *Buffers) Lost(name string) {
	b.Drop(name)
	b.cleanMu.Lock()
	defer b.cleanMu.Unlock()
	b.cleaned = false
}

// Clean deletes the buffers that are not in use, those of a crashed daemon and the lost ones: once, as soon as tmux
// answers behind the socket guard.
func (b *Buffers) Clean(tm Tmux) {
	b.cleanMu.Lock()
	defer b.cleanMu.Unlock()
	if b.cleaned {
		return
	}
	if _, err := tm.Guard(); err != nil {
		return
	}
	bufs, err := tm.Buffers()
	if err != nil {
		return
	}
	b.cleaned = true
	for _, name := range bufs {
		b.mu.Lock()
		own := b.own[name]
		b.mu.Unlock()
		if !own && tm.DeleteBuffer(name) == tmuxgate.ErrTimeout {
			b.cleaned = false
			return // it stands still; the next call goes on
		}
	}
}
