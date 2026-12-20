// Package common runs a Tailscale node inside our apps (no separate Tailscale app needed).
package common

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
	"sync"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/tsnet"
)

const CompanionPort = 47801

type Peer struct {
	Name   string `json:"name"`
	DNS    string `json:"dns"`
	IP     string `json:"ip"`
	Online bool   `json:"online"`
	OS     string `json:"os"`
}

type Status struct {
	State   string `json:"state"`   // NeedsLogin, Starting, Running, Stopped, Error
	AuthURL string `json:"authURL"` // open this to sign in
	Name    string `json:"name"`    // this device's name on the tailnet
	IP      string `json:"ip"`
	Tailnet string `json:"tailnet"`
	User    string `json:"user"`
	Error   string `json:"error,omitempty"`
	Peers   []Peer `json:"peers"`
}

type Node struct {
	mu       sync.Mutex
	starting bool
	srv      *tsnet.Server
	lc      *local.Client
	lastErr string
	asked   time.Time
}

func init() {
	// Don't upload logs to Tailscale's log service
	os.Setenv("TS_NO_LOGS_NO_SUPPORT", "true")
}

// Start brings the node up. dir keeps the login so it survives restarts.
// The lock isn't held while Tailscale starts, so Status() never waits on it.
func (n *Node) Start(dir, hostname string) error {
	n.mu.Lock()
	if n.srv != nil || n.starting {
		n.mu.Unlock()
		return nil
	}
	n.starting = true
	n.mu.Unlock()
	defer func() { n.mu.Lock(); n.starting = false; n.mu.Unlock() }()
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	s := &tsnet.Server{
		Dir:      dir,
		Hostname: hostname,
		Logf:     func(string, ...any) {},
		UserLogf: func(string, ...any) {},
	}
	if err := s.Start(); err != nil {
		n.mu.Lock()
		n.lastErr = err.Error()
		n.mu.Unlock()
		return err
	}
	lc, err := s.LocalClient()
	if err != nil {
		s.Close()
		n.mu.Lock()
		n.lastErr = err.Error()
		n.mu.Unlock()
		return err
	}
	n.mu.Lock()
	n.srv, n.lc = s, lc
	n.mu.Unlock()
	return nil
}

func (n *Node) Close() {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.srv != nil {
		n.srv.Close()
		n.srv, n.lc = nil, nil
	}
}

// Login asks Tailscale for a sign-in link (shows up in Status().AuthURL).
func (n *Node) Login() error {
	n.mu.Lock()
	lc := n.lc
	n.mu.Unlock()
	if lc == nil {
		return fmt.Errorf("not started")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	return lc.StartLoginInteractive(ctx)
}

func (n *Node) Logout() error {
	n.mu.Lock()
	lc := n.lc
	n.mu.Unlock()
	if lc == nil {
		return fmt.Errorf("not started")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	return lc.Logout(ctx)
}

func (n *Node) Status() Status {
	n.mu.Lock()
	lc := n.lc
	lastErr := n.lastErr
	n.mu.Unlock()
	if lc == nil {
		if lastErr != "" {
			return Status{State: "Error", Error: lastErr}
		}
		n.mu.Lock()
		starting := n.starting
		n.mu.Unlock()
		if starting {
			return Status{State: "Starting"}
		}
		return Status{State: "Stopped"}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil {
		return Status{State: "Error", Error: err.Error()}
	}
	out := Status{State: st.BackendState, AuthURL: st.AuthURL}
	// Ask for a sign-in link automatically when one is needed
	if st.BackendState == "NeedsLogin" && st.AuthURL == "" && time.Since(n.asked) > 30*time.Second {
		n.asked = time.Now()
		go n.Login()
	}
	if st.CurrentTailnet != nil {
		out.Tailnet = st.CurrentTailnet.Name
	}
	if st.Self != nil {
		out.Name = st.Self.HostName
		if len(st.Self.TailscaleIPs) > 0 {
			out.IP = st.Self.TailscaleIPs[0].String()
		}
		if u, ok := st.User[st.Self.UserID]; ok {
			out.User = u.LoginName
		}
	}
	for _, p := range st.Peer {
		ip := ""
		for _, a := range p.TailscaleIPs {
			if a.Is4() {
				ip = a.String()
				break
			}
		}
		if ip == "" && len(p.TailscaleIPs) > 0 {
			ip = p.TailscaleIPs[0].String()
		}
		out.Peers = append(out.Peers, Peer{
			Name: p.HostName, DNS: strings.TrimSuffix(p.DNSName, "."), IP: ip, Online: p.Online, OS: p.OS,
		})
	}
	return out
}

func (n *Node) StatusJSON() string {
	b, _ := json.Marshal(n.Status())
	return string(b)
}

func (n *Node) Dial(ctx context.Context, addr string) (net.Conn, error) {
	n.mu.Lock()
	s := n.srv
	n.mu.Unlock()
	if s == nil {
		return nil, fmt.Errorf("not started")
	}
	return s.Dial(ctx, "tcp", addr)
}

// Serve accepts tailnet connections on port and forwards them to 127.0.0.1:localPort.
func (n *Node) Serve(port, localPort int) error {
	n.mu.Lock()
	s := n.srv
	n.mu.Unlock()
	if s == nil {
		return fmt.Errorf("not started")
	}
	ln, err := s.Listen("tcp", fmt.Sprintf(":%d", port))
	if err != nil {
		return err
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				local, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", localPort), 5*time.Second)
				if err != nil {
					c.Close()
					return
				}
				Pipe(c, local)
			}(c)
		}
	}()
	return nil
}

// Pipe copies both ways until either side closes.
func Pipe(a, b net.Conn) {
	done := make(chan struct{}, 2)
	go func() { io.Copy(a, b); done <- struct{}{} }()
	go func() { io.Copy(b, a); done <- struct{}{} }()
	<-done
	a.Close()
	b.Close()
}
