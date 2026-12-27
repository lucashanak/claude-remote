package term

import (
	"errors"
	"os"
	"strconv"
	"syscall"
	"time"
	"unsafe"

	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// ioctl is the one raw system call of crd; crdlint knows this place and these three requests.
func ioctl(f *os.File, req uintptr, arg unsafe.Pointer) error {
	switch req {
	case syscall.TIOCSPTLCK, syscall.TIOCGPTN, syscall.TIOCSWINSZ:
	default:
		return syscall.EINVAL
	}
	rc, err := f.SyscallConn()
	if err != nil {
		return err
	}
	var e syscall.Errno
	if err := rc.Control(func(fd uintptr) { _, _, e = syscall.Syscall(syscall.SYS_IOCTL, fd, req, uintptr(arg)) }); err != nil {
		return err
	}
	if e != 0 {
		return e
	}
	return nil
}

// ptyClient is a tmux client on a PTY of its own.
type ptyClient struct {
	*os.File // the master
	tty      string
	proc     *tmuxgate.Attached
}

var errPTY = errors.New("no pty")

// openClient starts a tmux client of the session id ($N).
func openClient(g *tmuxgate.Gate, id string, cols, rows int, ignoreSize bool) (Client, error) {
	m, err := os.OpenFile("/dev/ptmx", os.O_RDWR|syscall.O_NOCTTY|syscall.O_CLOEXEC, 0)
	if err != nil {
		return nil, errPTY
	}
	c := &ptyClient{File: m}
	var unlock, n int32
	if ioctl(m, syscall.TIOCSPTLCK, unsafe.Pointer(&unlock)) != nil || ioctl(m, syscall.TIOCGPTN, unsafe.Pointer(&n)) != nil {
		m.Close()
		return nil, errPTY
	}
	c.tty = "/dev/pts/" + strconv.Itoa(int(n))
	pts, err := os.OpenFile(c.tty, os.O_RDWR|syscall.O_NOCTTY|syscall.O_CLOEXEC, 0)
	if err != nil || c.SetSize(cols, rows) != nil {
		m.Close()
		return nil, errPTY
	}
	defer pts.Close()
	if c.proc, err = g.Attach(id, pts, ignoreSize); err != nil {
		m.Close()
		return nil, err
	}
	return c, nil
}

func (c *ptyClient) TTY() string  { return c.tty }
func (c *ptyClient) Pid() int64   { return c.proc.Pid() }
func (c *ptyClient) Winch() error { return c.proc.Winch() }
func (c *ptyClient) Wait()        { c.proc.Wait() }

func (c *ptyClient) SetSize(cols, rows int) error {
	ws := [4]uint16{uint16(rows), uint16(cols)}
	return ioctl(c.File, syscall.TIOCSWINSZ, unsafe.Pointer(&ws))
}

// Drained waits, at most d, until tmux has read what was written: the next key comes by another way.
func (c *ptyClient) Drained(d time.Duration) {
	fd, err := syscall.Open(c.tty, syscall.O_RDONLY|syscall.O_NOCTTY|syscall.O_CLOEXEC|syscall.O_NONBLOCK, 0)
	if err != nil {
		return
	}
	defer syscall.Close(fd)
	ep, err := syscall.EpollCreate1(syscall.EPOLL_CLOEXEC)
	if err != nil {
		return
	}
	defer syscall.Close(ep)
	if syscall.EpollCtl(ep, syscall.EPOLL_CTL_ADD, fd, &syscall.EpollEvent{Events: syscall.EPOLLIN}) != nil {
		return
	}
	var ev [1]syscall.EpollEvent
	for until := time.Now().Add(d); time.Now().Before(until); time.Sleep(200 * time.Microsecond) {
		if n, err := syscall.EpollWait(ep, ev[:], 0); n == 0 && err == nil {
			return
		}
	}
}
