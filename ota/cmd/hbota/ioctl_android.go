package main

import (
	"os"
	"syscall"
	"time"
	"unsafe"
)

func ioctl(f *os.File, req uintptr, arg *int32) error {
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), req, uintptr(unsafe.Pointer(arg))); e != 0 {
		return e
	}
	return nil
}

// sleepWithAlarm wakes the phone from suspend when the time is up. time.Sleep stops counting while it is suspended.
func sleepWithAlarm(d time.Duration) error {
	const clockBoottimeAlarm = 9
	fd, _, e := syscall.Syscall(syscall.SYS_TIMERFD_CREATE, clockBoottimeAlarm, syscall.O_CLOEXEC, 0)
	if e != 0 {
		return os.NewSyscallError("timerfd_create", e)
	}
	defer syscall.Close(int(fd))
	spec := [2]syscall.Timespec{1: syscall.NsecToTimespec(int64(d))} // no interval
	if _, _, e := syscall.Syscall6(syscall.SYS_TIMERFD_SETTIME, fd, 0, uintptr(unsafe.Pointer(&spec)), 0, 0, 0); e != 0 {
		return os.NewSyscallError("timerfd_settime", e)
	}
	var b [8]byte
	for {
		if _, err := syscall.Read(int(fd), b[:]); err != syscall.EINTR {
			return err
		}
	}
}
