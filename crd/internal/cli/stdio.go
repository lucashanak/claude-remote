package cli

import (
	"errors"
	"io"
	"net"
	"os"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/client"
	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
)

func init() { Register("--stdio", runStdio) }

// runStdio is the shim (spec §2.2): it never starts the daemon or a unit and creates nothing; it answers
// E_OFF/E_DAEMON_DOWN itself and otherwise relays bytes both ways until either side closes.
func runStdio(_ []string, stdout, _ io.Writer) int {
	refuse := func(code, msg string) int {
		b, err := crp.Encode(daemon.Bye(code, msg))
		if err != nil {
			return 1
		}
		_, _ = stdout.Write(append([]byte(crp.Magic), b...))
		return 0
	}
	p, err := daemon.ResolveClient(os.Getenv)
	if err != nil {
		return refuse(crp.EDaemonDown, err.Error())
	}
	if _, err := os.Stat(p.Off); err == nil {
		return refuse(crp.EOff, daemon.MsgOff)
	}
	c, err := net.DialTimeout("unix", p.Sock, 2*time.Second)
	if err != nil {
		return refuse(crp.EDaemonDown, "daemon socket does not answer")
	}
	defer c.Close()
	if _, err := c.Write(client.Prelude(os.Environ())); err != nil {
		return refuse(crp.EDaemonDown, "daemon socket does not answer")
	}
	// stdin EOF (the exec channel's EOF, or `printf … | crd --stdio`) half-closes the socket and the daemon's answer
	// is still relayed until it closes, at most shimDrain later (review K-F9).
	in, out, stuck := make(chan struct{}), make(chan struct{}), make(chan struct{})
	go func() {
		if err := relayStdin(c, stdinOf(), shimWriteDeadline); isTimeout(err) {
			close(stuck) // the daemon does not read: this shim ends, so sshd's session (a MaxSessions slot) does too
			return
		}
		if uc, ok := c.(*net.UnixConn); ok {
			_ = uc.CloseWrite()
		}
		close(in)
	}()
	go func() { _, _ = io.Copy(stdout, c); close(out) }()
	select {
	case <-stuck:
		return 1
	case <-out:
	case <-in:
		select {
		case <-out:
		case <-time.After(shimDrain):
		}
	}
	return 0
}

// shimWriteDeadline is how long a write to the daemon's socket may make no progress before the shim gives up (crd 0.2.1,
// V2-4): a daemon that stopped reading would hold the shim, and with it an sshd session, until the app's connection
// dies (the client's `shim-held`, without a limit). The deadline moves after every write that went through, so a slow
// but live daemon never trips it. A variable only for the tests.
var shimWriteDeadline = 30 * time.Second

// stdinOf is the shim's stdin; the tests put their own reader here.
var stdinOf = func() io.Reader { return os.Stdin }

// relayStdin copies in to c; before each write the write deadline is set d ahead, so it is d without progress, not d
// for the whole stream (io.Copy with one deadline would cut a long transfer that goes on steadily). It returns nil at
// the end of in, the error of the write that failed or timed out, or the read error of in.
func relayStdin(c net.Conn, in io.Reader, d time.Duration) error {
	buf := make([]byte, 32<<10)
	for {
		n, rerr := in.Read(buf)
		if n > 0 {
			if err := c.SetWriteDeadline(time.Now().Add(d)); err != nil {
				return err
			}
			if _, err := c.Write(buf[:n]); err != nil {
				return err
			}
		}
		if rerr != nil {
			if rerr == io.EOF {
				return nil
			}
			return rerr
		}
	}
}

func isTimeout(err error) bool {
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}

// shimDrain bounds how long the shim relays the daemon's answer after its stdin ended.
const shimDrain = 10 * time.Second
