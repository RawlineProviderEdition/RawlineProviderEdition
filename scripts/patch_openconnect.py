"""Pass the server's query string to OpenConnect authentication."""
import json
import os
import shutil
import stat
import subprocess


def patch_openconnect(work, modfile=None, cwd=None):
    module = "github.com/sagernet/sing-openconnect"
    go = os.environ.get("GOCMD", "go")
    flags = [f"-modfile={modfile.as_posix()}"] if modfile else []
    info = json.loads(subprocess.check_output(
        [go, "mod", "download", *flags, "-json", module], text=True, cwd=cwd))
    target = (work / "sing-openconnect").resolve()
    if target.exists():
        shutil.rmtree(target, onerror=lambda remove, path, _: (os.chmod(path, stat.S_IWRITE), remove(path)))
    shutil.copytree(info["Dir"], target, copy_function=shutil.copyfile)
    parser = target / "http_client.go"
    text = parser.read_text(encoding="utf-8")
    before = 'if serverURL.RawQuery != "" || serverURL.Fragment != "" {\n\t\treturn nil, E.New("server must not contain a query or fragment")'
    after = 'if strings.Contains(server, "#") {\n\t\treturn nil, E.New("server must not contain a fragment")'
    if text.count(before) != 1:
        raise ValueError("OpenConnect URL validation changed upstream")
    parser.write_text(text.replace(before, after), encoding="utf-8", newline="\n")
    subprocess.check_call([go, "mod", "edit", f"-replace={module}={target.as_posix()}",
                           *([str(modfile)] if modfile else [])], cwd=cwd)
