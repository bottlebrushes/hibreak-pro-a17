//go:build !android

package main

var phoneCommands map[string]func([]string) error
