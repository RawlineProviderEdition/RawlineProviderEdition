package vkauth

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// The lab's token goes straight to execute: login.vk.ru is never asked and no cookie leaves.
func TestUseWebTokenSkipsCookieLogin(t *testing.T) {
	user := fmt.Sprintf("%d:1", time.Now().Add(time.Hour).Unix())
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		if r.Header.Get("Cookie") != "" {
			t.Errorf("%s sent a cookie", r.URL.Path)
		}
		switch {
		case r.URL.Path == "/web_token":
			t.Error("web_token minted although the lab token was given")
		case r.URL.Path == "/execute":
			if !strings.Contains(string(body), "access_token=lab-token") {
				t.Errorf("execute without the lab token: %s", body)
			}
			_, _ = w.Write([]byte(`{"response":{"token":"ok"}}`))
		case strings.Contains(string(body), "auth.anonymLogin"):
			_, _ = w.Write([]byte(`{"session_key":"sk"}`))
		default:
			_ = json.NewEncoder(w).Encode(map[string]any{"turn_server": map[string]any{"username": user, "credential": "p", "urls": []string{"turn:1.2.3.4:3478"}}})
		}
	}))
	defer srv.Close()
	acc := newTestAccount(t, srv, AccountConfig{})
	acc.UseWebToken("lab-token")
	if creds, err := acc.JoinCall(context.Background(), "LINK", 1); err != nil || creds.Password != "p" {
		t.Fatalf("JoinCall = %+v, %v", creds, err)
	}
}
