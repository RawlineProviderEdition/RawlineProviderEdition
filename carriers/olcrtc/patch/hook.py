"""Adds to a pinned olcRTC source the one thing Rawline needs beyond it. Idempotent.

olcRTC has its own VK Teams provider ("vkteams") since v0.18.0, which joins an existing call. rawline_create.go lets
a server also make the call itself ("mode: gen"), so a deployment needs no invite from the user.

Usage: hook.py <olcrtc source root>
"""
import shutil
import sys
from pathlib import Path

root = Path(sys.argv[1])
target = root / "internal/auth/vkteams"
assert (target / "vkteams.go").is_file(), "olcRTC has no vkteams provider"
shutil.copy(Path(__file__).resolve().parent / "rawline_create.go", target / "rawline_create.go")
