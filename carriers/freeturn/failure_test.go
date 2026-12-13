package main

import (
	"errors"
	"fmt"
	"strings"
	"testing"

	"github.com/samosvalishe/free-turn-proxy/internal/provider"
	"github.com/samosvalishe/free-turn-proxy/internal/provider/vk"
)

func TestExpiredVKSessionOnFirstLine(t *testing.T) {
	err := fmt.Errorf("%w: connect to TURN server: %w", errors.New("udprelay: fatal error"), vk.ErrSessionExpired)
	first, detail, _ := strings.Cut(sessionFailure(err), "\n")
	if first != "VK_SESSION_EXPIRED" {
		t.Fatalf("unexpected first line: %q", first)
	}
	if detail != err.Error() {
		t.Fatalf("lost original error: %q", detail)
	}
}

func TestOtherSessionFailuresUnchanged(t *testing.T) {
	for _, err := range []error{provider.ErrFatalNoStreams, vk.ErrSessionRequired, errors.New("connection refused")} {
		if got := sessionFailure(err); got != err.Error() {
			t.Errorf("got %q, want %q", got, err)
		}
	}
}
