package mobile

import "testing"

func TestWarpRegistrationRequiresLiveInstance(t *testing.T) {
	for _, current := range []*Instance{nil, {}, {started: true, closed: true}} {
		if _, err := current.WarpRegister(&WarpRegisterRequest{TunnelType: "wireguard"}); err == nil {
			t.Fatal("registration must not fall back to a direct request")
		}
	}
	if _, err := WarpRegisterThrough(nil, &TestRequest{CoreConfig: "{"}, &WarpRegisterRequest{TunnelType: "wireguard"}); err == nil {
		t.Fatal("a server that does not start must not be passed over")
	}
}
