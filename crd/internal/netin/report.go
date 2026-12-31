package netin

import (
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

// reporter hands lines to Config.Log from a goroutine of its own, so that a log that hangs (a full disk, the daemon's
// lock) never holds up the watcher. What a peer can cause is summed: at most one line per class in every logEvery.
type reporter struct {
	log   func(ev string, kv ...any)
	every time.Duration
	lines chan []any // ev, then the pairs

	mu   sync.Mutex
	sums map[class]*tally
}

// class is one kind of summed event: net-reject with the reason, net-panic with the part of the code.
type class struct{ ev, name string }

type tally struct {
	n    int
	last string // detail of the last one: the cut pin, the place of the panic
	at   time.Time
}

func newReporter(log func(string, ...any)) *reporter {
	if log == nil {
		log = func(string, ...any) {}
	}
	return &reporter{log: log, every: logEvery, lines: make(chan []any, 64), sums: map[class]*tally{}}
}

// emit writes one line. A log that panics loses that line and no other.
func (r *reporter) emit(ev string, kv ...any) {
	defer func() { _ = recover() }()
	r.log(ev, kv...)
}

// line queues one line; with a full queue it is dropped.
func (r *reporter) line(ev string, kv ...any) {
	select {
	case r.lines <- append([]any{ev}, kv...):
	default:
	}
}

func (r *reporter) add(c class, detail string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	t := r.sums[c]
	if t == nil {
		t = &tally{}
		r.sums[c] = t
	}
	t.n++
	t.last = detail
}

func (r *reporter) reject(reason, pin string) { r.add(class{"net-reject", reason}, shortPin(pin)) }

// panicked counts a recovered panic by its place in the code; its text may hold what the peer sent.
func (r *reporter) panicked(where string) { r.add(class{"net-panic", where}, panicSite()) }

// flush writes the classes whose turn has come.
func (r *reporter) flush(now time.Time) {
	var due [][]any
	r.mu.Lock()
	for c, t := range r.sums {
		if t.n == 0 || now.Sub(t.at) < r.every {
			continue
		}
		name, detail := "class", "pin"
		if c.ev == "net-panic" {
			name, detail = "in", "at"
		}
		l := []any{c.ev, name, c.name, "n", t.n}
		if t.last != "" {
			l = append(l, detail, t.last)
		}
		due = append(due, l)
		t.n, t.last, t.at = 0, "", now
	}
	r.mu.Unlock()
	for _, l := range due {
		r.emit(l[0].(string), l[1:]...)
	}
}

// run writes until stop is closed and everything queued before that is out.
func (r *reporter) run(stop <-chan struct{}) {
	t := time.NewTicker(tick)
	defer t.Stop()
	for {
		select {
		case l := <-r.lines:
			r.emit(l[0].(string), l[1:]...)
		case <-t.C:
			r.flush(time.Now())
		case <-stop:
			for {
				select {
				case l := <-r.lines:
					r.emit(l[0].(string), l[1:]...)
				default:
					r.flush(time.Now())
					return
				}
			}
		}
	}
}

func shortPin(pin string) string {
	if len(pin) > 16 {
		return pin[:16]
	}
	return pin
}

func panicSite() string {
	pc := make([]uintptr, 32)
	frames := runtime.CallersFrames(pc[:runtime.Callers(2, pc)])
	seen := false
	for {
		f, more := frames.Next()
		if strings.HasPrefix(f.Function, "runtime.") {
			seen = seen || f.Function == "runtime.gopanic"
		} else if seen {
			return f.Function + ":" + strconv.Itoa(f.Line)
		}
		if !more {
			return "?"
		}
	}
}
