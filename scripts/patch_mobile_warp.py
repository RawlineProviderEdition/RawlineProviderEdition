"""Route WARP registration through the live core without opening a local proxy port."""
import shutil
import sys
from pathlib import Path
from patch_mobile_obfs import replace_once

ROOT = Path(__file__).resolve().parents[1]


def patch(core: Path):
    mobile = core / "mobile/warp.go"
    replace_once(mobile, '\t"context"', '\t"context"\n\t"net"')
    signature = 'func WarpRegister(request *WarpRegisterRequest) (*WarpIdentity, error) {'
    replace_once(mobile, signature, signature + '\n\treturn warpRegister(context.Background(), request, nil)\n}\n\nfunc warpRegister(parent context.Context, request *WarpRegisterRequest, dial func(context.Context, string, string) (net.Conn, error)) (*WarpIdentity, error) {')
    replace_once(mobile, '\tapiHosts []string\n}', '\tapiHosts []string\n\tstop     warpStop\n}')
    replace_once(mobile, '\thosts := warp.HostCount(request.apiHosts)', '\tparent, stop := request.cancellable(parent)\n\tdefer stop()\n\thosts := warp.HostCount(request.apiHosts)')
    replace_once(mobile, 'context.WithTimeout(context.Background(), warpRegisterTimeout', 'context.WithTimeout(parent, warpRegisterTimeout')
    replace_once(mobile, 'warp.Register(ctx, request.TunnelType, request.Proxy, request.apiHosts, warp.TLSFragmentOptions{', 'warp.RegisterWithDialer(ctx, request.TunnelType, request.Proxy, request.apiHosts, dial, warp.TLSFragmentOptions{')
    shutil.copyfile(ROOT / "core-patches/mobile/warp_current.go", core / "mobile/warp_current.go")
    shutil.copyfile(ROOT / "core-patches/mobile/warp_current_test.go", core / "mobile/warp_current_test.go")


if __name__ == "__main__":
    patch(Path(sys.argv[1]))
