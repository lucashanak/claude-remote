package input_test

import (
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/input/inputtest"
	"github.com/lucashanak/claude-remote/crd/internal/lane"
)

// An input that waits for its turn while its device is revoked writes nothing; one of the socket, whose connection is
// merely gone, still goes out as before.
func TestRevokedWhileItWaitsForItsTurn(t *testing.T) {
	for _, net := range []bool{true, false} {
		f := inputtest.New()
		h, a := f.Handler(), inputtest.NewConn("A")
		if net {
			a.Gone = make(chan struct{})
		}
		turns := &lane.Lanes{}
		h.Share(turns, &lane.Buffers{})
		ref, _, _ := f.FirstPane("s")
		free, _ := turns.Acquire(ref.Session, time.Second) // somebody at a terminal writes
		h.In(a, inputtest.IN("s", 1, exp(f, 10*time.Second), "odebrany\r"))
		time.Sleep(300 * time.Millisecond)
		if net {
			close(a.Gone)
		}
		h.Gone(a)
		free()
		want := "applied"
		if net {
			want = "refused:" + crp.EInExpired
		}
		if got := inputtest.Result(a.Ack(t)); got != want {
			t.Fatalf("net=%v: %s, want %s", net, got, want)
		}
		f.Lock()
		sent, typed := strings.Join(f.Sent, " "), strings.Contains(stepsText(f), "paste-buffer")
		f.Unlock()
		if typed == net || (sent == "") != net {
			t.Fatalf("net=%v: sent %q, pasted %v", net, sent, typed)
		}
	}
}

// Half a text in the box would be worse: what has begun is finished.
func TestRevokedAfterThePasteIsFinished(t *testing.T) {
	f := inputtest.New()
	h, a := f.Handler(), inputtest.NewConn("A")
	a.Gone = make(chan struct{})
	f.On = func(name string) {
		if name == "paste" {
			close(a.Gone)
		}
	}
	h.In(a, inputtest.IN("s", 1, exp(f, 10*time.Second), "rozepsany\r"))
	if got := inputtest.Result(a.Ack(t)); got != "applied" {
		t.Fatal(got)
	}
}

func stepsText(f *inputtest.Fake) string {
	var b strings.Builder
	for _, s := range f.Steps {
		b.WriteString(strings.Join(s.Tmux, " ") + "\n")
	}
	return b.String()
}
