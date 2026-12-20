// tsnode: the desktop app's built-in Tailscale component.
//
// It prints JSON lines on stdout: {"type":"listening","port":N} once, then
// {"type":"status",...} every 2 seconds. Commands come as JSON lines on stdin:
// {"cmd":"login"} or {"cmd":"logout"}.
//
// Connections: the desktop app connects to 127.0.0.1:<port>, sends one line
// "100.x.y.z:47801\n", and from then on the bytes go to that tailnet address.
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"net"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/homeavpros/ava-cinema-remote-programming/tailscale/common"
)

var outMu sync.Mutex

func emit(v any) {
	b, _ := json.Marshal(v)
	outMu.Lock()
	fmt.Println(string(b))
	outMu.Unlock()
}

func main() {
	dir := flag.String("dir", "", "state folder")
	hostname := flag.String("hostname", "ava-desktop", "name on the tailnet")
	flag.Parse()
	if *dir == "" {
		fmt.Fprintln(os.Stderr, "--dir is required")
		os.Exit(2)
	}

	node := &common.Node{}
	if err := node.Start(*dir, *hostname); err != nil {
		emit(map[string]any{"type": "status", "state": "Error", "error": err.Error()})
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	emit(map[string]any{"type": "listening", "port": ln.Addr().(*net.TCPAddr).Port})

	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go handle(node, c)
		}
	}()

	go func() {
		for {
			st := node.Status()
			emit(struct {
				Type string `json:"type"`
				common.Status
			}{"status", st})
			time.Sleep(2 * time.Second)
		}
	}()

	// Commands from the desktop app; exit when it closes stdin (app quit)
	sc := bufio.NewScanner(os.Stdin)
	for sc.Scan() {
		var cmd struct {
			Cmd string `json:"cmd"`
		}
		if json.Unmarshal(sc.Bytes(), &cmd) != nil {
			continue
		}
		switch cmd.Cmd {
		case "login":
			go node.Login()
		case "logout":
			go node.Logout()
		}
	}
	node.Close()
}

func handle(node *common.Node, c net.Conn) {
	c.SetReadDeadline(time.Now().Add(10 * time.Second))
	r := bufio.NewReader(c)
	line, err := r.ReadString('\n')
	if err != nil {
		c.Close()
		return
	}
	c.SetReadDeadline(time.Time{})
	addr := strings.TrimSpace(line)
	host, _, err := net.SplitHostPort(addr)
	// Only tailnet addresses (100.64.0.0/10 or fd7a:115c:a1e0::/48)
	ip := net.ParseIP(host)
	if err != nil || ip == nil || !(isCGNAT(ip) || strings.HasPrefix(strings.ToLower(host), "fd7a:115c:a1e0:")) {
		c.Close()
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	remote, err := node.Dial(ctx, addr)
	cancel()
	if err != nil {
		c.Close()
		return
	}
	// Anything the app already sent after the address line
	if n := r.Buffered(); n > 0 {
		b, _ := r.Peek(n)
		remote.Write(b)
	}
	common.Pipe(c, remote)
}

func isCGNAT(ip net.IP) bool {
	v4 := ip.To4()
	return v4 != nil && v4[0] == 100 && v4[1]&0xC0 == 64
}
