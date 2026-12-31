// Command netpeer is the other end of the app's NetCarrierIntegrationTest: crd's network entry (package netin) over a
// directory of the test, with a small talker in the place of the daemon, and beside it a stand-in of a Cloudflare tunnel
// with a tcp:// service. It is never shipped and listens on 127.0.0.1 only.
//
//	netpeer <dir> <addr of the entry>
//
// <dir> is the stand-in of ~/.claude-remote; it must hold the file `netpeer-test`, so the real one is never served. The
// test writes the files of the contract into it. Events go to stdout, one JSON object a line; commands come on stdin
// (`release`, `say <text>`, `status`, `tunnel cut|close|freeze`); the end of stdin ends the program.
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/netin"
)

var (
	outMu sync.Mutex
	out   = json.NewEncoder(os.Stdout)
)

// event reports one event of the test's world.
func event(ev string, kv ...any) {
	m := map[string]any{"ev": ev}
	for i := 0; i+1 < len(kv); i += 2 {
		m[kv[i].(string)] = kv[i+1]
	}
	outMu.Lock()
	defer outMu.Unlock()
	_ = out.Encode(m)
}

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "netpeer:", err)
		os.Exit(1)
	}
}

func run() error {
	if len(os.Args) != 3 {
		return fmt.Errorf("usage: netpeer <dir> <addr>")
	}
	dir, addr := os.Args[1], os.Args[2]
	if _, err := os.Lstat(filepath.Join(dir, "netpeer-test")); err != nil {
		return fmt.Errorf("not a directory of the test: %w", err)
	}
	tun, err := newTunnel(addr)
	if err != nil {
		return err
	}
	event("tunnel", "addr", tun.addr())

	t := newTalker()
	many := netin.Rate{PerSecond: 1e6, Burst: 1e6} // the tests knock fast, all from 127.0.0.1
	srv := netin.New(netin.Config{Dir: dir, Handle: t.handle, Log: func(ev string, kv ...any) {
		event("log", append([]any{"line", ev}, kv...)...)
	}, Limits: netin.Limits{PerAddr: many, Total: many}})
	ctx, stop := context.WithCancel(context.Background())
	defer stop()
	done := make(chan error, 1)
	go func() { done <- srv.Run(ctx) }()

	in := bufio.NewScanner(os.Stdin)
	for in.Scan() {
		verb, arg, _ := strings.Cut(in.Text(), " ")
		switch verb {
		case "release":
			t.release()
		case "say":
			t.say(arg + "\n")
		case "status":
			st := srv.Status()
			event("status", "open", st.Open, "why", st.Why, "unknown", st.Unknown, "known", st.Known, "devices", st.Devices)
		case "tunnel":
			event("tunnel-"+arg, "sessions", tun.all(arg))
		default:
			return fmt.Errorf("unknown command %q", verb)
		}
	}
	stop()
	t.release()
	tun.all("cut")
	select {
	case err := <-done:
		return err
	case <-time.After(5 * time.Second):
		return fmt.Errorf("netin did not end")
	}
}
