"""Rawline's qwdtt for Android: without the desktop MRTT bridge, with the TURN helper for WDTT Plus."""
import re
import shutil
import sys
from pathlib import Path

qwdtt = Path(sys.argv[1])
root = Path(__file__).resolve().parent.parent
# MRTT runs as its own libmrtt.so here: the desktop's packet bridge for it has no Android side.
for file in qwdtt.glob("mrtt_*.go"):
    file.unlink()
main = qwdtt / "main.go"
s = main.read_text(encoding="utf-8")
s = re.sub(r"\tif len\(os\.Args\) == [23] && [^\n]*-mrtt-[^\n]*\{\n(?:\t\t[^\n]*\n)*?\t\}\n", "", s)
assert "mrtt" not in s.lower(), "qwdtt main.go still names MRTT"
# WDTT Plus runs on its own here: a helper mode serves it the bound account's TURN.
for name in ("turn_account_server.go", "turn_account_server_test.go"):
    shutil.copy(root / "carriers/qwdtt" / name, qwdtt / name)
if "-turn-account-config" not in s:
    old = '\tif len(os.Args) == 3 && os.Args[1] == "-csqtt-config" {'
    assert s.count(old) == 1, "qwdtt main.go dispatch changed"
    s = s.replace(old, '\tif len(os.Args) == 3 && os.Args[1] == "-turn-account-config" {\n\t\tif err := runTurnAccountServer(os.Args[2]); err != nil {\n'
                  '\t\t\tlog.Printf("[TURN] %v", err)\n\t\t\tos.Exit(1)\n\t\t}\n\t\treturn\n\t}\n' + old)
main.write_text(s, encoding="utf-8", newline="\n")
