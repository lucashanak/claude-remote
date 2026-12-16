package stream

// The tests of the windows (crd021_test.go and older) were written against a connection cap of 16 MiB: they move
// several pieces per watch and check the per-watch window, the retired windows and the flusher. They keep that cap;
// the production value and its one exception have their own tests (txcap022_test.go), which set it themselves.
func init() { txConnCap = 16 << 20 }
