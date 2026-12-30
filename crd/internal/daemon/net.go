package daemon

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"os"
	"strings"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/netin"
)

// The network entry in the daemon. Package netin decides who gets in and when; from the magic on a connection it lets
// in is the same as one from the socket (converse). A paired device has the rights of the owner of this account.
//
// What differs: dev is the one the list gives to the key, there is no prelude (an rpc child gets the unit's
// environment, with a UTF-8 locale), the connections count against netin's own limit and never against the socket's, and netin may end the
// connection at any time (a revoked device, crd-net.off).

// netQueueBudget bounds the writer queues of all connections from the network together, inside the host's budget: a
// device that does not read is closed before it costs a client of the socket anything (a test lowers it).
var netQueueBudget int64 = 16 << 20

// netLimits of the entry; zero is netin's default (a test that knocks fast lifts them).
var netLimits netin.Limits

// netStopWait bounds the wait for the entry at the end of shutdown; its connections are dead by then.
const netStopWait = 500 * time.Millisecond

// byeWait is how long a connection from the network that is over may take to hear it.
const byeWait = time.Second

// origin is where a connection came from. The zero value but for kill is the socket.
type origin struct {
	net  bool
	dev  string          // the device the key belongs to
	pin  string          // cut, for the log
	done <-chan struct{} // closed when netin gave the connection up; nil for the socket
	kill func()          // closes the connection at once, without waiting for a write that hangs
}

// end closes nc after the last frame. TLS would wait 5 s to say so to a peer that does not read.
func (o origin) end(nc net.Conn) {
	if o.net {
		t := time.AfterFunc(byeWait, o.kill)
		defer t.Stop()
	}
	nc.Close()
}

// killSoon gives the last BYE of a connection from the network byeWait to get out, also behind a write that hangs.
func (o origin) killSoon() {
	if o.net {
		time.AfterFunc(byeWait, o.kill)
	}
}

// logged is what conn-open and conn-close add: never the address or the name of the device.
func (o origin) logged() []any {
	if !o.net {
		return nil
	}
	return []any{"via", "net", "pin", o.pin}
}

// closed reports a closed channel (false for nil).
func closed(c <-chan struct{}) bool {
	select {
	case <-c:
		return true
	default:
		return false
	}
}

// startNet starts the entry. It opens a port only when the owner's files say so, and looks at them by itself.
func (s *Server) startNet() {
	ctx, cancel := context.WithCancel(context.Background())
	s.net = netin.New(netin.Config{Dir: s.P.CR, Handle: s.handleNet, Log: s.Log.Log, Limits: netLimits})
	ended := make(chan struct{})
	go func() {
		defer close(ended)
		_ = s.net.Run(ctx) // fails only on a wrong Config
	}()
	s.netStop = func() {
		cancel()
		select {
		case <-ended:
		case <-time.After(netStopWait):
		}
	}
}

// stopNet ends what is left of the network after the BYEs of shutdown had their time.
func (s *Server) stopNet(conns []*conn) {
	for _, c := range conns {
		if c.origin.net {
			c.origin.kill()
		}
	}
	if s.netStop != nil {
		s.netStop()
	}
}

// handleNet serves one connection of the entry, which closes it when this returns: therefore not before the writer
// ended, or the last BYE would be cut off. A client that does not read gets WriteTimeout for that.
func (s *Server) handleNet(nc *netin.Conn) {
	pin := nc.Pin
	if len(pin) > 16 {
		pin = pin[:16]
	}
	o := origin{net: true, dev: nc.Dev, pin: pin, done: nc.Done(), kill: nc.Kill}
	_ = nc.SetDeadline(time.Now().Add(HelloTimeout)) // on the socket the prelude has set one
	c := s.converse(nc, bufio.NewReaderSize(nc, 64<<10), netEnv(os.Getenv), o, func() {})
	if c == nil || !c.writing {
		return
	}
	t := time.NewTimer(s.writeTO)
	defer t.Stop()
	select {
	case <-c.wdone:
	case <-t.C:
		nc.Kill()
	}
}

// netEnv stands in for the prelude: a UTF-8 locale when the unit has none (a user manager often runs with LANG=C, and
// then sed and wc would take a letter apart). It sets the variable that decides, by the order of locale(7).
func netEnv(getenv func(string) string) map[string]string {
	name := "LANG"
	for _, k := range []string{"LC_ALL", "LC_CTYPE"} {
		if getenv(k) != "" {
			name = k
			break
		}
	}
	if v := strings.ToLower(getenv(name)); strings.Contains(v, "utf-8") || strings.Contains(v, "utf8") {
		return nil
	}
	return map[string]string{name: "C.UTF-8"}
}

// Revoked implements InputConn.
func (c *conn) Revoked() <-chan struct{} { return c.origin.done }

// watchGone ends c when netin gives it up, also while its reader is busy with a frame. It must not call closeConn: the
// clean-up of the terminals belongs to the reader's goroutine.
func (s *Server) watchGone(c *conn) {
	defer func() {
		if r := recover(); r != nil {
			s.Log.Log("CRITICAL", "panic", PanicSite(r), "conn", c.id)
		}
	}()
	select {
	case <-c.origin.done:
		c.lost()
	case <-c.done:
	}
}

// lost marks a connection netin gave up: nothing more starts for it and its writer ends.
func (c *conn) lost() {
	c.setCause("net-gone")
	c.dead.Store(true)
	c.closeDone()
	c.w.abort()
}

// unixConns counts the registered connections of the socket (s.mu held).
func (s *Server) unixConns() int {
	n := 0
	for _, c := range s.conns {
		if !c.origin.net {
			n++
		}
	}
	return n
}

// netQueues counts the connections from the network that have something queued.
func (s *Server) netQueues() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := 0
	for _, c := range s.conns {
		if c.origin.net && c.w.queued() > 0 {
			n++
		}
	}
	return n
}

// shedNet closes connections from the network while their queues are over their budget: of those that hold more than an
// equal share of it the longest stalled first.
func (s *Server) shedNet() { s.shed("net", s.netQueued, netQueueBudget, true) }

func (s *Server) netQueued() int64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := 0
	for _, c := range s.conns {
		if c.origin.net {
			n += c.w.queued()
		}
	}
	return int64(n)
}

// netStats adds the entry to the stats line. The age of its heartbeat is shown here only: a stuck entry is no reason
// to restart the daemon under the clients of the socket (Healthy).
func (s *Server) netStats(b *strings.Builder) {
	if s.net == nil {
		return
	}
	st, open, beat := s.net.Status(), 0, int64(-1) // -1: it has not looked yet
	if at := s.net.Heartbeat(); at.UnixNano() > 0 {
		beat = int64(time.Since(at).Seconds())
	}
	if st.Open {
		open = 1
	}
	fmt.Fprintf(b, " net_open=%d net_conns=%d net_throttled=%d net_beat_s=%d", open, st.Known, st.Throttled, beat)
}
