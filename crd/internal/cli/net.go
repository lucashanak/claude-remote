package cli

import (
	"io"
	"os"

	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/netadm"
)

func init() { Register("net", runNet) }

// runNet is the management of the network entry (docs/crd.md "crd net"). It works on the files alone: the daemon need
// not run and is not asked.
func runNet(args []string, stdout, _ io.Writer) int {
	p, err := daemon.ResolveClient(os.Getenv)
	if err != nil {
		return netadm.Refuse("no-home", stdout)
	}
	return netadm.Run(p.CR, args, stdinOf(), stdout)
}
