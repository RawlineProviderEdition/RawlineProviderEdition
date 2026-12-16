"""Adds Rawline's VK Teams provider ("vkteams") to a pinned olcRTC source. Idempotent.

VK Teams calls run on the OK Calls platform of VK Calls, so the vkcalls engine carries them: vkteams.go is the
guest login, vkteams_engine.go the two things the engine must do differently there (the client type the call
service gave, and the media flags a VK Teams call accepts).

Usage: hook.py <olcrtc source root>
"""
import shutil
import sys
from pathlib import Path

root = Path(sys.argv[1])
here = Path(__file__).resolve().parent
shutil.copy(here / "vkteams.go", root / "internal/auth/vkcalls/vkteams.go")
shutil.copy(here / "vkteams_engine.go", root / "internal/engine/vkcalls/vkteams_engine.go")


def patch(relative, old, new, done):
    path = root / relative
    s = path.read_text(encoding="utf-8")
    if done in s:
        return
    assert s.count(old) == 1, relative + " changed upstream"
    path.write_text(s.replace(old, new), encoding="utf-8", newline="\n")


patch("internal/engine/builtin/builtin.go",
      '\tregister("vkcalls", authVKCalls.New())\n',
      '\tregister("vkcalls", authVKCalls.New())\n\tregister("vkteams", authVKCalls.NewTeams())\n',
      'register("vkteams"')
# The join endpoint of a VK Teams call names its client type; VK's carry none.
patch("internal/engine/vkcalls/signaling.go",
      '\tq.Set("clientType", "VK")\n',
      '\tif q.Get("clientType") == "" {\n\t\tq.Set("clientType", "VK")\n\t}\n',
      'q.Get("clientType") == ""')
patch("internal/engine/vkcalls/vkcalls.go",
      '''		"mediaSettings": map[string]any{"isAudioEnabled": false, "isVideoEnabled": false,
			"isScreenSharingEnabled": false, "isFastScreenSharingEnabled": false,
			"isAudioSharingEnabled": false, "isAnimojiEnabled": true},
''',
      '''		"mediaSettings": rawlineMediaSettings(s.endpoint),
''',
      'rawlineMediaSettings(s.endpoint)')
# The upstream registry test lists every provider by name.
test = root / "pkg/olcrtc/client/defaults_test.go"
if test.exists():
    s = test.read_text(encoding="utf-8")
    if '"vkcalls", "vkteams"' not in s:
        assert s.count('"vkcalls", "wbstream"') == 2, "defaults_test.go changed upstream"
        test.write_text(s.replace('"vkcalls", "wbstream"', '"vkcalls", "vkteams", "wbstream"'), encoding="utf-8", newline="\n")
