package main

import (
	"bufio"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"time"

	"github.com/samosvalishe/free-turn-proxy/internal/session"
)

var teamsAnnouncement = regexp.MustCompile(`^TURN_ACCOUNT\|(http://127\.0\.0\.1:\d{1,5}/turn)\|([A-Za-z0-9_-]{16,128})$`)

// useTeamsTURN points the session at a VK Teams TURN helper instead of the VK account. An owner that runs the
// helper itself names it in the environment; otherwise the bundled qwdtt beside this client is started here
// (libqwdtt.so in the Android app's native library folder). The returned stop ends the helper, a no-op when it is
// not ours; the helper also ends when this client dies and its stdin closes.
func useTeamsTURN(stateDir string) (func(), error) {
	if url, key := os.Getenv("RAWLINE_TURN_ACCOUNT_URL"), os.Getenv("RAWLINE_TURN_ACCOUNT_KEY"); url != "" && key != "" {
		session.RawlineTurnURL, session.RawlineTurnKey = url, key
		return func() {}, nil
	}
	exe, err := os.Executable()
	if err != nil {
		return nil, err
	}
	name := "qwdtt"
	switch runtime.GOOS {
	case "windows":
		name += ".exe"
	case "android":
		name = "libqwdtt.so"
	}
	config, err := os.CreateTemp(stateDir, "teams-*.json")
	if err != nil {
		return nil, err
	}
	defer os.Remove(config.Name())
	_, err = config.WriteString(`{"turn_account":{"provider":"teams"}}`)
	if closeErr := config.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return nil, err
	}
	helper := exec.Command(filepath.Join(filepath.Dir(exe), name), "-turn-account-config", config.Name())
	input, err := helper.StdinPipe()
	if err != nil {
		return nil, err
	}
	output, err := helper.StdoutPipe()
	if err != nil {
		return nil, err
	}
	helper.Stderr = os.Stderr
	if err := helper.Start(); err != nil {
		return nil, errors.New("cannot start the VK Teams helper")
	}
	stop := func() {
		_, _ = io.WriteString(input, "STOP\n")
		_ = input.Close()
		done := make(chan struct{})
		go func() { _ = helper.Wait(); close(done) }()
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			_ = helper.Process.Kill()
		}
	}
	found := make(chan []string, 1)
	go func() {
		scanner := bufio.NewScanner(output)
		announced := false
		for scanner.Scan() {
			line := strings.TrimSpace(scanner.Text())
			if match := teamsAnnouncement.FindStringSubmatch(line); match != nil && !announced {
				announced = true
				found <- match[1:]
				continue
			}
			// The helper's own log (VK Teams guest calls) goes on as this client's.
			os.Stdout.WriteString(line + "\n")
		}
		if !announced {
			close(found)
		}
	}()
	select {
	case match, ok := <-found:
		if !ok {
			stop()
			return nil, errors.New("the VK Teams helper stopped")
		}
		session.RawlineTurnURL, session.RawlineTurnKey = match[0], match[1]
		return stop, nil
	case <-time.After(15 * time.Second):
		stop()
		return nil, errors.New("the VK Teams helper did not start")
	}
}
