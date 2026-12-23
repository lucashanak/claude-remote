package daemon

import (
	"errors"
	"strconv"
	"strings"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// The bulk cap (batch B7): how many bytes of bulk one connection may have sent and the client not acknowledged, summed
// over everything bulk on it. A short frame waits behind that many bytes on a slow link, whatever its class in the
// writer. tx is the only bulk stream today; a later one (files) counts into the same sum, it gets no cap of its own.
const (
	DefaultBulkCap = 3 * crp.Piece // what crd 0.2.2 measured for tx; also the most BulkCapEnv may ask for
	MinBulkCap     = crp.Piece     // one piece always goes, so less would promise what the daemon does not keep
	// BulkCapEnv (KiB, in crd.env, read at start) lowers the cap. Without it the daemon behaves as before the variable.
	BulkCapEnv = "CRD_BULK_CAP_KB"
)

var errBulkCap = errors.New("not a whole number of KiB from " + strconv.Itoa(MinBulkCap>>10) + " to " + strconv.Itoa(DefaultBulkCap>>10))

// bulkCap is the cap BulkCapEnv asks for; 0 = unset, or refused with an error: the default stands.
func bulkCap(getenv func(string) string) (int64, error) {
	v := getenv(BulkCapEnv)
	if v == "" {
		return 0, nil
	}
	kb, err := strconv.Atoi(v)
	if err != nil || kb < MinBulkCap>>10 || kb > DefaultBulkCap>>10 {
		return 0, errBulkCap
	}
	return int64(kb) << 10, nil
}

// ignoredEnv is the names of the CRD_ variables of environ that production does not read: all but BulkCapEnv.
func ignoredEnv(environ []string) (names []string) {
	for _, kv := range environ {
		if name, _, _ := strings.Cut(kv, "="); strings.HasPrefix(name, "CRD_") && name != BulkCapEnv {
			names = append(names, name)
		}
	}
	return names
}
