package main

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"unsafe"
)

var errInputCanceled = errors.New("private input canceled")

type promptInput struct {
	*bufio.Reader
	terminal *os.File
}

func newPromptInput(in io.Reader) *promptInput {
	if p, ok := in.(*promptInput); ok {
		return p
	}
	f, _ := in.(*os.File)
	return &promptInput{bufio.NewReaderSize(in, 4096), f}
}
func isTerminalInput(in io.Reader) bool {
	p := newPromptInput(in)
	if p.terminal == nil {
		return false
	}
	var old syscall.Termios
	_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, p.terminal.Fd(), syscall.TCGETS, uintptr(unsafe.Pointer(&old)))
	return errno == 0
}

func readLine(reader *bufio.Reader) (string, error) {
	b, prefix, e := reader.ReadLine()
	if e != nil || prefix || len(b) > 2048 {
		return "", errors.New("input canceled or too long; no secret was printed")
	}
	return strings.TrimSpace(string(b)), nil
}

// Only the current terminal's echo flag is changed, restored even on error.
// No shell, stty command or global phone/system configuration is involved.
func privateLine(in io.Reader, out io.Writer, prompt string) (string, error) {
	p := newPromptInput(in)
	f := p.terminal
	if f != nil {
		var old syscall.Termios
		_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), syscall.TCGETS, uintptr(unsafe.Pointer(&old)))
		if errno == 0 {
			next := old
			next.Lflag &^= syscall.ECHO
			_, _, errno = syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), syscall.TCSETS, uintptr(unsafe.Pointer(&next)))
			if errno != 0 {
				return "", errors.New("cannot mask terminal input; use a private --invitation-file")
			}
			defer func() {
				syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), syscall.TCSETS, uintptr(unsafe.Pointer(&old)))
				fmt.Fprintln(out)
			}()
			signals := make(chan os.Signal, 1)
			signal.Notify(signals, os.Interrupt, syscall.SIGTERM)
			defer signal.Stop(signals)
			fmt.Fprintln(out, prompt)
			type result struct {
				value string
				err   error
			}
			done := make(chan result, 1)
			go func() { value, e := readLine(p.Reader); done <- result{value, e} }()
			select {
			case <-signals:
				return "", errInputCanceled
			case result := <-done:
				return result.value, result.err
			}
		}
	}
	fmt.Fprintln(out, prompt)
	return readLine(p.Reader)
}
