package daemon

import "github.com/lucashanak/claude-remote/crd/internal/crp"

// in.once (batch B6) lives in package input, which imports daemon and registers its handler here, like rpc.

// InputConn is what the input handler sees of a connection.
type InputConn interface {
	ID() string
	Send(f crp.Frame)
	// Revoked is closed when the network entry gave the connection up (a device taken off the list), nil on the
	// socket. An input that has not begun to write by then must not begin.
	Revoked() <-chan struct{}
}

// InputHandler serves the IN frames of every connection.
type InputHandler interface {
	// Start runs once, on its own goroutine, when the daemon serves.
	Start()
	// In checks and queues one IN frame; it never waits for tmux. The answer is one INACK.
	In(c InputConn, f crp.Frame)
	// Gone: c is closed; its inputs that have not started are dropped.
	Gone(c InputConn)
	// Refuse refuses new and waiting inputs with code (E_SHUTDOWN, E_OFF) and returns at once. Stop does the same and
	// returns when the running ones ended, after 3 s at the latest; their INACKs are queued by then. Resume undoes
	// both (crd.off removed).
	Refuse(code string)
	Stop(code string)
	Resume()
	Stats(func(k, v string))
}

// InputEnv is what the handler gets at start.
type InputEnv struct {
	Paths Paths
	Log   *Logger
}

// InputFactory builds the handler at start.
type InputFactory func(env *InputEnv) (InputHandler, error)

var inputFactory InputFactory

// RegisterInput sets the input handler factory (from init of package input).
func RegisterInput(f InputFactory) { inputFactory = f }
