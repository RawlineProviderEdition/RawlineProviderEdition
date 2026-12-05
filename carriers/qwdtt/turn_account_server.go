package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"strings"
)

// runTurnAccountServer is the phone's stand-in for the desktop bridge that runs WDTT Plus: Android starts the
// WDTT Plus client itself, so this helper serves it the bound account's TURN on loopback until STOP or stdin closes.
func runTurnAccountServer(path string) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	var config struct {
		TurnAccount *turnAccount `json:"turn_account"`
	}
	if err := json.Unmarshal(data, &config); err != nil || !config.TurnAccount.valid() {
		return fmt.Errorf("invalid bound account")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	address, key, err := serveAccountTURN(ctx, newAccountLeaser(*config.TurnAccount))
	if err != nil {
		return err
	}
	fmt.Printf("TURN_ACCOUNT|%s|%s\n", address, key)
	input := bufio.NewScanner(os.Stdin)
	for input.Scan() {
		if strings.TrimSpace(input.Text()) == "STOP" {
			break
		}
	}
	return nil
}
