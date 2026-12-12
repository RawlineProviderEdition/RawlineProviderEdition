import shutil
import sys
from pathlib import Path


def patch(core: Path):
    # The pinned sing-box now includes TrustTunnel. The shared core overlay installs its fallback.
    if not (core / "testdata/trusttunnel/race_dial.go").is_file():
        raise ValueError("Missing shared TrustTunnel fallback")
    for source in (Path(__file__).resolve().parents[1] / "core-patches" / "mobile").glob("*.go"):
        shutil.copyfile(source, core / "mobile" / source.name)
    resolver = core / "internal" / "resolve"
    resolver.mkdir(parents=True, exist_ok=True)
    for source in (Path(__file__).resolve().parents[1] / "core-patches" / "resolve").glob("*.go"):
        shutil.copyfile(source, resolver / source.name)
    geodata = core / "internal" / "providergeo"
    geodata.mkdir(parents=True, exist_ok=True)
    for source in (Path(__file__).resolve().parents[1] / "core-patches" / "providergeo").glob("*.go"):
        shutil.copyfile(source, geodata / source.name)


if __name__ == "__main__":
    patch(Path(sys.argv[1]).resolve())
