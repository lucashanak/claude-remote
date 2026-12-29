// Package crp is the CRP/1 codec: frame layout (spec §3.1), the canonical header writer, the receiver rules of
// §3.2, the message types of §3.3 and the error codes of §3.5. It has no I/O of its own beyond io.Reader framing.
//
// Headers are written by the canonical writer in canon.go only. encoding/json is used for parsing (Decoder with
// UseNumber); its Marshal/Encoder escape '<', '>', '&' and U+2028 and MUST NOT write a header (spec §3.1). The
// crdlint gate fails CI on any json.Marshal, json.MarshalIndent or json.NewEncoder in this package.
package crp

// Wire constants (spec §2.2, §2.6, §3.1).
const (
	Magic             = "\x89CRP\r\n\x1a\n"
	JunkLimit         = 65536    // bytes a client skips before the magic (§2.2)
	DefaultMaxFrame   = 1 << 20  // value of the length field (§2.6)
	MinMaxFrame       = 65536    // HELLO below this is refused (§2.6)
	HardMaxFrame      = 16 << 20 // §2.6
	PreNegotiationMax = 65536    // first frame of each direction (§3.2)
	MaxWelcome        = 32768    // WELCOME MUST be <= 32 KiB (§2.3)
	Piece             = 49152    // max blob bytes of one TX/TOUT/RPCPART/RPCRES (§2.6)
	FlagBlob          = 0x01
	maxSafeInt        = 1 << 53 // integers within 53 bits (§3.1); gen.py accepts |v| <= 2^53
)

// Type is the frame type byte.
type Type byte

// CRP/1 core types (spec §3.3).
const (
	HELLO   Type = 0x01
	WELCOME Type = 0x02
	BYE     Type = 0x03
	PING    Type = 0x04
	PONG    Type = 0x05
	ERR     Type = 0x06
	STATE   Type = 0x07
	SUB     Type = 0x10
	UNSUB   Type = 0x11
	ACK     Type = 0x12
	EV      Type = 0x20
	SNAP    Type = 0x21
	TX      Type = 0x22
	TOUT    Type = 0x30
	TSTATE  Type = 0x31
	TSIZE   Type = 0x32
	IN      Type = 0x40
	INACK   Type = 0x41
	INSKIP  Type = 0x42
	RPC     Type = 0x50
	RPCRES  Type = 0x51
	RPCPART Type = 0x52
	TIN     Type = 0x43
	TINACK  Type = 0x44
)

// Dir is one direction of a connection.
type Dir int

const (
	C2S Dir = iota // client -> daemon
	S2C            // daemon -> client
)

func (d Dir) String() string {
	if d == C2S {
		return "c2s"
	}
	return "s2c"
}

// ParseDir maps "c2s"/"s2c" to a Dir.
func ParseDir(s string) (Dir, bool) {
	switch s {
	case "c2s":
		return C2S, true
	case "s2c":
		return S2C, true
	}
	return 0, false
}

type typeInfo struct {
	name     string
	c2s, s2c bool
	blob     bool     // a blob is allowed (§3.3 blob column is not "—")
	required []string // required header keys (§3.3 bold)
}

var types = map[Type]typeInfo{
	HELLO:   {"HELLO", true, false, false, []string{"proto", "dev", "link", "att", "ie", "app", "feats", "maxFrame"}},
	WELCOME: {"WELCOME", false, true, false, []string{"proto", "conn", "srv", "feats", "maxFrame", "now", "host", "streams", "inGen"}},
	BYE:     {"BYE", true, true, false, []string{"code"}},
	PING:    {"PING", true, true, false, []string{"t"}},
	PONG:    {"PONG", true, true, false, []string{"t"}},
	ERR:     {"ERR", false, true, false, []string{"code", "re"}},
	STATE:   {"STATE", true, false, false, []string{"fg"}},
	SUB:     {"SUB", true, false, false, []string{"st"}},
	UNSUB:   {"UNSUB", true, false, false, []string{"st"}},
	ACK:     {"ACK", true, false, false, []string{"acks"}},
	EV:      {"EV", false, true, true, []string{"st", "ep", "seq"}},
	SNAP:    {"SNAP", false, true, false, []string{"st", "ep", "seq", "from", "reason"}},
	TX:      {"TX", false, true, true, []string{"wid", "u", "f", "o", "enc"}},
	TOUT:    {"TOUT", false, true, true, []string{"sid"}}, // and tseq (term), or gen and o (term.pty)
	TSTATE:  {"TSTATE", false, true, false, []string{"sid", "state"}},
	TSIZE:   {"TSIZE", true, false, false, []string{"sid", "cols", "rows"}},
	IN:      {"IN", true, false, true, []string{"sid", "iseq", "exp"}},
	INACK:   {"INACK", false, true, false, []string{"sid", "iseq", "st"}},
	INSKIP:  {"INSKIP", true, false, false, []string{"sid", "to"}},
	TIN:     {"TIN", true, false, true, []string{"sid", "gen", "n", "k", "exp"}},
	TINACK:  {"TINACK", false, true, false, []string{"sid", "gen", "from", "n", "st"}},
	RPC:     {"RPC", true, false, true, []string{"id", "m", "tag", "cmd", "ms"}},
	RPCRES:  {"RPCRES", false, true, true, []string{"id", "ok"}},
	RPCPART: {"RPCPART", false, true, true, []string{"id", "part"}},
}

// Name returns the type name ("" for unknown types).
func (t Type) Name() string { return types[t].name }

// Known reports whether t is a CRP/1 core type.
func (t Type) Known() bool { _, ok := types[t]; return ok }

// TypeByName maps a name like "WELCOME" to its code.
func TypeByName(name string) (Type, bool) {
	for t, ti := range types {
		if ti.name == name {
			return t, true
		}
	}
	return 0, false
}

// Typed top-level header keys (spec §3.2, gen.py INT_FIELDS/STR_FIELDS/BOOL_FIELDS).
var intFields = set("hi", "at", "seq", "iseq", "tseq", "f", "o", "t", "maxFrame", "cols", "rows", "part", "att", "id", "ms",
	"to", "from", "now", "pingMs", "retryMs", "min", "max", "exp", "gen", "n")
var strFields = set("st", "ep", "sid", "dev", "link", "ie", "code", "re", "tag", "cmd", "m", "wid", "u", "enc", "reason",
	"state", "app", "srv", "conn", "inGen", "owner", "via", "orig", "rule", "msg", "k", "marker", "see", "saw", "sum")

// resume has no type here: in HELLO it is an object.
var boolFields = set("fg", "ok", "last", "more", "reset", "redraw", "active", "painted", "quiet", "renew")

func set(xs ...string) map[string]bool {
	m := make(map[string]bool, len(xs))
	for _, x := range xs {
		m[x] = true
	}
	return m
}

// Error codes (spec §3.5).
const (
	EFrame       = "E_FRAME"
	EProto       = "E_PROTO"
	EVersion     = "E_VERSION"
	ENoDaemon    = "E_NO_DAEMON"
	EDaemonDown  = "E_DAEMON_DOWN"
	EOff         = "E_OFF"
	Superseded   = "SUPERSEDED"
	Stale        = "STALE"
	EShutdown    = "E_SHUTDOWN"
	ETmuxSocket  = "E_TMUX_SOCKET"
	ENotActive   = "E_NOT_ACTIVE"
	ENoSession   = "E_NO_SESSION"
	EInUnsupport = "E_IN_UNSUPPORTED"
	// RPC (spec §3.5, §6.1, vector 40); E_BUSY is also transient for IN and, by erratum, a connection refusal
	// (BYE{E_BUSY, retryMs}) and a refused SUB (ERR re:"SUB").
	EDenied  = "E_DENIED"
	EBusy    = "E_BUSY"
	EOutput  = "E_OUTPUT"
	ETimeout = "E_TIMEOUT"
	// EExpired: a write of FeatRpcCmd came behind its `exp`; nothing was started (vector 68)
	EExpired = "E_EXPIRED"
	// Input of FeatInOnce (vectors 46-50). refused: not one byte went into the pane (with it also E_IN_UNSUPPORTED,
	// E_NO_SESSION, E_TMUX_SOCKET, E_BUSY, E_OFF, E_SHUTDOWN).
	EInSize    = "E_IN_SIZE"
	EInUTF8    = "E_IN_UTF8"
	EInExpired = "E_IN_EXPIRED"
	EPaneCmd   = "E_PANE_CMD"
	EPaneMode  = "E_PANE_MODE"
	EDialog    = "E_DIALOG"
	EDraft     = "E_DRAFT"
	ENoPrompt  = "E_NO_PROMPT"
	// unknown: writing began and the result is not certain.
	EInStayed  = "E_IN_STAYED"  // Enter went out, the text was not seen leaving the input box
	EInPartial = "E_IN_PARTIAL" // a write failed or the check before Enter did not hold; no further key is sent
)

// Feature in.once (batch B6): one IN is one whole message or one Escape, at most once, never resent.
const (
	FeatInOnce = "in.once"
	MaxInBlob  = 32768 // the Enter included; over it refused E_IN_SIZE
)

// FeatRpcCmd: the small commands of the app over `rpc exec` (batch B7, vectors 65-69), offered only together with rpc.exec.
const FeatRpcCmd = "rpc.cmd"

// Feature term.pty (batch B7, vectors 51-64): the terminal of a tab, one subscription = one gen.
const (
	FeatTermPty = "term.pty"
	MaxTermBlob = 16384 // of one TIN or TOUT
	MaxTermOwed = 4096  // TINs of one gen without a TINACK; the client sends no more, over it E_PROTO

	// TSTATE refused, next to E_NO_SESSION, E_TMUX_SOCKET, E_OFF, E_SHUTDOWN and E_BUSY.
	ETermTmux  = "E_TERM_TMUX"
	ETermImage = "E_TERM_IMAGE"
	ETermFault = "E_TERM_FAULT"
	// TINACK refused, next to E_PANE_MODE, E_BUSY, the E_IN_* and the codes that end the gen; unknown is E_TIMEOUT or
	// E_IN_PARTIAL.
	ETermLocked = "E_TERM_LOCKED"
	ETermSeen   = "E_TERM_SEEN" // of FeatTermSee
	ETermScroll = "E_TERM_SCROLL"
	ETermPane   = "E_TERM_PANE"
	ETermHalt   = "E_TERM_HALT"
	ETermGen    = "E_TERM_GEN"
)

// FeatTermSee (vectors 70, 71), offered only together with term.pty: TIN.see of a k or p says what the client's display showed
// when the user typed it. It goes in only while the screen of the pane still shows that, else refused E_TERM_SEEN.
const (
	FeatTermSee = "term.see"
	SeeBox      = "box"    // Claude's input box
	SeeNone     = "none"   // neither the box nor a dialog
	SeeDialog   = "dialog" // the dialog TIN.sum is of, with the rows of TIN.saw
	SeePart     = "part"   // the same of a dialog whose top edge is out of sight: what is on the screen of it
)

// TIN.saw are rows of a dialog, each its words (ASCII letters and digits) with one space between: so many bytes and rows at most. tmux
// takes them in one format, and that has a limit of its own.
const (
	MaxTermSaw     = 1024
	MaxTermSawRows = 16
)

// INACK.st of in.once; TINACK.st of term.pty is one of the first three.
const (
	InApplied = "applied"
	InRefused = "refused"
	InUnknown = "unknown"
	InDup     = "dup"
)

// ProtoError is a receiver-rule violation; Code is E_FRAME, E_PROTO or E_NO_DAEMON.
type ProtoError struct {
	Code string
	Msg  string
}

func (e *ProtoError) Error() string { return e.Code + ": " + e.Msg }

func perr(code, msg string) *ProtoError { return &ProtoError{Code: code, Msg: msg} }
