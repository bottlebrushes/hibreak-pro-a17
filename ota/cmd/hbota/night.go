package main

import "time"

// The phone installs between these times of day.
const nightStart, nightEnd = 2 * time.Hour, 5 * time.Hour

// nightWait returns how long after the given time of day the next night starts, or 0 if it is night.
func nightWait(now time.Duration) time.Duration {
	switch {
	case now < nightStart:
		return nightStart - now
	case now < nightEnd:
		return 0
	}
	return 24*time.Hour + nightStart - now
}
