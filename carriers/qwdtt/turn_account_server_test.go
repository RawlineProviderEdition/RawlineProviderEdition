package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestTurnAccountServerRefusesAConfigWithoutAnAccount(t *testing.T) {
	dir := t.TempDir()
	for name, body := range map[string]string{"empty": `{}`, "broken": `{`, "tokenless": `{"turn_account":{"provider":"vk"}}`} {
		path := filepath.Join(dir, name+".json")
		if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := runTurnAccountServer(path); err == nil {
			t.Fatalf("%s: started without a bound account", name)
		}
	}
	if err := runTurnAccountServer(filepath.Join(dir, "missing.json")); err == nil {
		t.Fatal("started without a config")
	}
}
