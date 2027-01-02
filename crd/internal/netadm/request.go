package netadm

import (
	"bytes"
	"io"
	"regexp"
	"slices"
	"strings"
	"time"
	"unicode"

	"github.com/lucashanak/claude-remote/crd/internal/netin"
)

const (
	maxInput = 4096
	maxName  = 128
)

// request is the input of pair.
type request struct{ pin, dev, name, replace string }

// readRequest reads the input up to its line `end` and nothing behind it: the channel may stay open. Input that has
// not come to its end within limit from start is worth nothing, however good the lines that came.
func readRequest(r io.Reader, start time.Time, limit time.Duration) (request, error) {
	type result struct {
		lines []string
		err   error
	}
	got := make(chan result, 1)
	go func() {
		defer func() {
			if recover() != nil {
				got <- result{err: refuse("io")}
			}
		}()
		lines, err := readLines(r)
		got <- result{lines, err}
	}()
	t := time.NewTimer(time.Until(start.Add(limit)))
	defer t.Stop()
	select {
	case <-t.C: // the reader is left behind; the process ends
		return request{}, refuse("incomplete")
	case g := <-got:
		if time.Since(start) >= limit { // a process that was stopped may find both ready
			return request{}, refuse("incomplete")
		}
		if g.err != nil {
			return request{}, g.err
		}
		return parseRequest(g.lines)
	}
}

// readLines returns the five or six lines of the input.
func readLines(r io.Reader) ([]string, error) {
	buf := make([]byte, 0, maxInput)
	var lines []string
	from := 0
	for {
		for {
			i := bytes.IndexByte(buf[from:], '\n')
			if i < 0 {
				break
			}
			lines = append(lines, string(buf[from:from+i]))
			from += i + 1
			if len(lines) == 6 || len(lines) == 5 && !strings.HasPrefix(lines[4], "replace ") {
				return lines, nil
			}
		}
		if len(buf) == cap(buf) {
			// full without an end; only more input makes it too long
			if n, _ := io.ReadFull(r, make([]byte, 1)); n == 0 {
				return nil, refuse("incomplete")
			}
			return nil, refuse("bad-input")
		}
		n, err := r.Read(buf[len(buf):cap(buf)])
		buf = buf[:len(buf)+n]
		if n == 0 && err != nil {
			return nil, refuse("incomplete")
		}
	}
}

var pinRe = regexp.MustCompile(`^[0-9a-f]{64}$`)

func parseRequest(lines []string) (request, error) {
	q := request{pin: lines[1], dev: lines[2], name: lines[3]}
	if len(lines) == 6 {
		q.replace = strings.TrimPrefix(lines[4], "replace ")
	}
	if lines[0] != "crd-pair 1" || lines[len(lines)-1] != "end" || len(lines) == 6 && !pinRe.MatchString(q.replace) ||
		!fits(q.pin, q.dev, "x") {
		return request{}, refuse("bad-input")
	}
	if len(q.name) > maxName || q.name != strings.TrimSpace(q.name) || strings.ContainsFunc(q.name, hidden) ||
		!strings.ContainsFunc(q.name, visible) ||
		!fits(q.pin, q.dev, q.name) {
		return request{}, refuse("bad-name")
	}
	return q, nil
}

// fits asks netin itself whether the fields make one good line of the list.
func fits(pin, dev, name string) bool {
	list, ok := netin.ParseDevices([]byte(pin + " " + dev + " 1 " + name))
	return ok && len(list) == 1 && list[0] == netin.Device{Pin: pin, Dev: dev, Added: 1, Name: name}
}

// hidden: format characters and line separators. They turn the writing direction or cannot be seen, so one device could
// pass for another. netin lets them through, so a list edited by hand may hold them.
func hidden(r rune) bool { return unicode.In(r, unicode.Cf, unicode.Zl, unicode.Zp) }

// blank are the letters and symbols that show nothing.
var blank = []rune{0x115F, 0x1160, 0x2800, 0x3164, 0xFFA0, 0x1D159}

func visible(r rune) bool {
	return unicode.In(r, unicode.L, unicode.N, unicode.P, unicode.S) && !slices.Contains(blank, r)
}

func shown(name string) string {
	return strings.Map(func(r rune) rune {
		if hidden(r) {
			return unicode.ReplacementChar
		}
		return r
	}, name)
}
