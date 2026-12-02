"""Let Rawline route the IKE socket through its existing underlay."""
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess


MODULE = "github.com/bclswl0827/govpn"


def patch_govpn(work, modfile=None, cwd=None):
    go = os.environ.get("GOCMD", "go")
    flags = [f"-modfile={modfile.as_posix()}"] if modfile else []
    info = json.loads(subprocess.check_output([go, "mod", "download", *flags, "-json", f"{MODULE}@v0.4.3"], text=True, cwd=cwd))
    target = (work / "govpn").resolve()
    if target.exists():
        shutil.rmtree(target, onerror=lambda remove, path, _: (os.chmod(path, stat.S_IWRITE), remove(path)))
    shutil.copytree(info["Dir"], target, copy_function=shutil.copyfile)
    for protocol, receiver, remote, probe in [
        ("ikev2", "client", "ikeAddr", "outboundIPv4"),
        ("l2tp", "c", "remote", "outboundIP"),
    ]:
        types = target / "protocols" / protocol / "types.go"
        text = types.read_text(encoding="utf-8")
        text = text.replace('import (\n', 'import (\n\t"context"\n', 1)
        text = text.replace("type Config struct {\n", "type Config struct {\n"
                            "\tOpenUnderlay func(context.Context, *net.UDPAddr) (*net.UDPConn, net.IP, error)\n", 1)
        types.write_text(text, encoding="utf-8", newline="\n")
        client = types.with_name("client.go")
        text = client.read_text(encoding="utf-8")
        original = (f"\tlocalIP, err := {probe}(settings.{remote})\n"
                    "\tif err != nil {\n\t\treturn nil, err\n\t}\n"
                    '\tconn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero})\n')
        replacement = (f"\tvar localIP net.IP\n\tvar conn *net.UDPConn\n"
                       f"\tif {receiver}.Config.OpenUnderlay != nil {{\n"
                       f"\t\tconn, localIP, err = {receiver}.Config.OpenUnderlay(ctx, settings.{remote})\n"
                       "\t} else {\n" + original.replace("\n\t", "\n\t\t").replace("localIP, err :=", "localIP, err =")
                       .replace("conn, err :=", "conn, err =").replace("\tlocalIP", "\t\tlocalIP", 1) + "\t}\n")
        if text.count(original) != 1:
            raise ValueError(f"{protocol} underlay changed upstream")
        client.write_text(text.replace(original, replacement), encoding="utf-8", newline="\n")
    subprocess.check_call([go, "mod", "edit", f"-replace={MODULE}={target.as_posix()}", *([str(modfile)] if modfile else [])], cwd=cwd)
