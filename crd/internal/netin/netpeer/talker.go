package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"sync"
	"syscall"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/netin"
)

// talker stands in for the daemon. After the magic the client's first line says what the connection is for:
//
//	echo        send back what comes
//	duplex <n>  send pattern(n, 'S') while n bytes are read, then `ok <sha256 of what came>`
//	hold        read nothing until `release`, then to the end
//	sip         read one byte, then nothing until `release`, then to the end: what TLS holds decoded meanwhile is the test
//	flood       write until it fails, read nothing
type talker struct {
	mu   sync.Mutex
	last int
	live map[int]*netin.Conn
	gate chan struct{}
}

func newTalker() *talker { return &talker{live: map[int]*netin.Conn{}, gate: make(chan struct{})} }

func (t *talker) release() {
	t.mu.Lock()
	defer t.mu.Unlock()
	close(t.gate)
	t.gate = make(chan struct{})
}

// say writes to every live connection, as the daemon's BYE would.
func (t *talker) say(text string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for id, c := range t.live {
		_, err := io.WriteString(c, text)
		event("said", "id", id, "err", class(err))
	}
}

func (t *talker) handle(c *netin.Conn) {
	t.mu.Lock()
	t.last++
	id, gate := t.last, t.gate
	t.live[id] = c
	t.mu.Unlock()
	event("conn", "id", id, "dev", c.Dev, "pin", c.Pin)
	mode, n, err := t.talk(c, id, gate)
	t.mu.Lock()
	delete(t.live, id)
	t.mu.Unlock()
	killed := false
	select {
	case <-c.Done():
		killed = true
	default:
	}
	event("end", "id", id, "mode", mode, "bytes", n, "err", class(err), "done", killed)
}

func (t *talker) talk(c *netin.Conn, id int, gate chan struct{}) (mode string, n int64, err error) {
	if _, err = io.WriteString(c, crp.Magic); err != nil {
		return "", 0, err
	}
	r := bufio.NewReaderSize(c, 16<<10)
	line, err := r.ReadString('\n')
	if err != nil {
		return "", 0, err
	}
	mode, arg, _ := strings.Cut(strings.TrimSuffix(line, "\n"), " ")
	event("mode", "id", id, "mode", mode)
	switch mode {
	case "echo":
		n, err = io.Copy(struct{ io.Writer }{c}, r)
	case "duplex":
		n, err = duplex(c, r, arg)
	case "hold":
		<-gate
		n, err = io.Copy(io.Discard, r)
	case "sip":
		if _, err = io.ReadFull(c, make([]byte, 1)); err != nil {
			return mode, 0, err
		}
		event("sipped", "id", id, "buffered", r.Buffered())
		<-gate
		n, err = io.Copy(io.Discard, struct{ io.Reader }{c})
	case "flood":
		b := bytes.Repeat([]byte{'f'}, 16<<10)
		for err == nil {
			var k int
			k, err = c.Write(b)
			n += int64(k)
		}
	default:
		err = errors.New("unknown mode")
	}
	return mode, n, err
}

func duplex(c io.Writer, r io.Reader, arg string) (int64, error) {
	var size int
	if _, err := fmt.Sscan(arg, &size); err != nil {
		return 0, err
	}
	wrote := make(chan error, 1)
	go func() { _, err := c.Write(pattern(size, 'S')); wrote <- err }()
	sum := sha256.New()
	n, err := io.CopyN(sum, r, int64(size))
	if err = errors.Join(err, <-wrote); err != nil {
		return n, err
	}
	if _, err = io.WriteString(c, "ok "+hex.EncodeToString(sum.Sum(nil))+"\n"); err != nil {
		return n, err
	}
	m, err := io.Copy(io.Discard, r)
	return n + m, err
}

// pattern has no short period, so a lost, doubled or swapped piece shows. The Kotlin side makes the same.
func pattern(n int, salt byte) []byte {
	b := make([]byte, n)
	for i := range b {
		b[i] = byte(i*31) ^ byte(i>>8*7) ^ byte(i>>16*13) ^ salt
	}
	return b
}

// class names an error without its text.
func class(err error) string {
	switch {
	case err == nil, errors.Is(err, io.EOF):
		return "eof"
	case errors.Is(err, os.ErrClosed), strings.Contains(err.Error(), "use of closed"):
		return "killed"
	case errors.Is(err, syscall.ECONNRESET):
		return "reset"
	case errors.Is(err, syscall.EPIPE):
		return "pipe"
	case errors.Is(err, io.ErrUnexpectedEOF):
		return "cut"
	}
	return "other: " + err.Error()
}
