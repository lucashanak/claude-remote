package daemon

import (
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// rpc exec (spec §6) lives in package rpc, which imports daemon; it registers its handler here like the streams do
// (Register), so the daemon serves RPC only when the handler is linked in (cli imports rpc for that side effect).

// RPCConn is what the rpc handler sees of a connection.
type RPCConn interface {
	ID() string
	Send(f crp.Frame)
	Done() <-chan struct{}
	// PreludeEnv is the environment the shim forwarded in its prelude (spec §2.2, §6.4), kept per connection.
	PreludeEnv() map[string]string
	// Dev is the device: from the network the one the key is listed under, on the socket what HELLO said.
	Dev() string
}

// RPCHandler serves the RPC frames of every connection.
type RPCHandler interface {
	// Exec handles one RPC frame (always answered by RPCRES, unless the connection ends first). An error is a
	// connection error (the caller closes the connection with BYE E_PROTO).
	Exec(c RPCConn, f crp.Frame) error
	// Gone: c is closed; its running children are ended (TERM to the group, 1 s, KILL).
	Gone(c RPCConn)
	// Stop ends every running child (TERM to the group, 1 s, KILL) and returns when they are reaped; RPCs that
	// arrive meanwhile get no answer (the connection is about to get BYE E_SHUTDOWN or E_OFF, dodatek 1 A6).
	// Resume undoes it (crd.off removed).
	Stop()
	Resume()
	Heartbeat() time.Time
	Stats(func(k, v string))
}

// RPCEnv is what the handler gets at start.
type RPCEnv struct {
	Paths Paths
	Log   *Logger
	User  string // passwd name of this uid (USER, LOGNAME of the children)
	// TmuxPid is host.tmuxPid now (a pid the signalling function never signals); ok=false when unknown.
	TmuxPid func() (int64, bool)
}

// RPCFactory builds the handler at start (after the streams, before the listener).
type RPCFactory func(env *RPCEnv) (RPCHandler, error)

var rpcFactory RPCFactory

// RegisterRPC sets the rpc handler factory (from init of package rpc).
func RegisterRPC(f RPCFactory) { rpcFactory = f }

// passwdUser is field 1 of this uid's passwd line ("" when it cannot be read).
func passwdUser() string {
	x, err := passwdEntry()
	if err != nil {
		return ""
	}
	return x[0]
}

// PreludeEnv implements RPCConn.
func (c *conn) PreludeEnv() map[string]string { return c.env }

// Dev implements RPCConn.
func (c *conn) Dev() string { return c.dev }
