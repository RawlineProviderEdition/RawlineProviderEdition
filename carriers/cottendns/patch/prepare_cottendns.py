"""CottenDNS fix not upstream yet; run inside its checkout, stops when the source has changed.

A look at stream 0's ping left the stream selected when a waiting reset was picked instead: the ping then went out
under the number of the stream being reset, and the reset itself stayed in the queue."""
from pathlib import Path

file = Path('internal/client/dispatcher.go')
text = file.read_bytes().decode()
old = '\t\t\tselectedID = -1\n\t\t\tpeekedOK = true\n'
newline = '\r\n' if '\r\n' in text else '\n'
text = text.replace('\r\n', '\n')
assert text.count(old) == 1, 'the patched code has changed'
file.write_bytes(text.replace(old, old + '\t\t\tselected = nil\n').replace('\n', newline).encode())
file.with_name('dispatcher_ping_test.go').write_bytes(Path(__file__).with_name('dispatcher_ping_test.go').read_bytes())
