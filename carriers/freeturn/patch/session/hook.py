"""Let buildProvider return Rawline's VK Teams TURN helper (rawline_turn.go) before it reads the VK links."""
import sys
from pathlib import Path

path = Path(sys.argv[1])
source = path.read_text(encoding="utf-8")
if "rawlineTurnProvider" not in source:
    anchor = "\tswitch cfg.Provider.Name {\n\tcase config.ProviderWorkspace:"
    assert source.count(anchor) == 1, "FreeTurn buildProvider changed"
    source = source.replace(anchor, "\tif p := rawlineTurnProvider(cfg); p != nil {\n\t\treturn p, nil, nil\n\t}\n" + anchor, 1)
    path.write_text(source, encoding="utf-8", newline="\n")
