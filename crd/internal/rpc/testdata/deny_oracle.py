"""Oracle for the deny_scan differential test (dodatek 1 A9): gen.py's deny_scan over a batch of inputs.

    python3 -I -B deny_oracle.py <path of gen.py>   < lines "<tag hex> <cmd hex>"   > lines "<rule hex>" ("-" = allowed)

Inputs and rules travel as hex of their bytes; bytes that are not UTF-8 become lone surrogates (surrogateescape), so a
byte string Go generates reaches gen.py as the same characters and comes back as the same bytes. gen.py is loaded with
importlib and no bytecode is written (protocol/ stays untouched, no __pycache__)."""
import importlib.util
import sys

sys.dont_write_bytecode = True


def main():
    spec = importlib.util.spec_from_file_location("crp_golden_gen", sys.argv[1])
    gen = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(gen)
    out = []
    for line in sys.stdin.buffer.read().decode("ascii").splitlines():
        th, ch = (line.split(" ") + [""])[:2]
        tag = bytes.fromhex(th).decode("utf-8", "surrogateescape")
        cmd = bytes.fromhex(ch).decode("utf-8", "surrogateescape")
        r = gen.deny_scan(tag, cmd)
        out.append("-" if r is None else r.encode("utf-8", "surrogateescape").hex())
    sys.stdout.write("\n".join(out) + "\n")


if __name__ == "__main__":
    main()
