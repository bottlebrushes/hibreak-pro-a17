package main

import (
	"testing"
	"time"
)

func TestNightWait(t *testing.T) {
	at := func(h, m int) time.Duration { return time.Duration(h)*time.Hour + time.Duration(m)*time.Minute }
	for _, c := range [][2]time.Duration{
		{at(0, 0), at(2, 0)}, {at(1, 59), at(0, 1)}, {at(2, 0), 0}, {at(4, 59), 0}, {at(5, 0), at(21, 0)}, {at(23, 30), at(2, 30)},
	} {
		if got := nightWait(c[0]); got != c[1] {
			t.Errorf("at %v: wait %v, want %v", c[0], got, c[1])
		}
	}
}
