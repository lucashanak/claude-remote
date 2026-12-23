package daemon

import (
	"slices"
	"testing"
)

// B7: crd.env may only lower the cap, down to one piece; anything else is refused and the default stands.
func TestBulkCapFromTheEnvironment(t *testing.T) {
	for _, c := range []struct {
		v    string
		want int64
		bad  bool
	}{
		{"", 0, false}, {"48", 48 << 10, false}, {"96", 96 << 10, false}, {"144", 144 << 10, false},
		{"47", 0, true}, {"145", 0, true}, {"0", 0, true}, {"-48", 0, true}, {"48k", 0, true}, {" 48", 0, true}, {"off", 0, true},
		{"99999999999999999999", 0, true},
	} {
		got, err := bulkCap(func(k string) string {
			if k != "CRD_BULK_CAP_KB" {
				t.Fatalf("read %q", k)
			}
			return c.v
		})
		if got != c.want || (err != nil) != c.bad {
			t.Errorf("%q: %d, %v; want %d, refused %v", c.v, got, err, c.want, c.bad)
		}
	}
}

// Production reads the one variable and names every other CRD_ variable as ignored.
func TestOnlyTheBulkCapIsReadInProduction(t *testing.T) {
	got := ignoredEnv([]string{"HOME=/h", "CRD_BULK_CAP_KB=48", "CRD_TEST_WRITE_MS=5", "CRD_BULK_CAP_KB2=1", "XCRD_A=1"})
	if want := []string{"CRD_TEST_WRITE_MS", "CRD_BULK_CAP_KB2"}; !slices.Equal(got, want) {
		t.Fatalf("ignored %v, want %v", got, want)
	}
}
