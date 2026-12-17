package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"strings"
)

// runTurnAccountServer serves a bound account's TURN, or VK Teams', on loopback until STOP or stdin closes:
// to WDTT Plus and CSQTT on Android, which starts those clients itself, and to FreeTurn on both (freeturn/teams.go).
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
