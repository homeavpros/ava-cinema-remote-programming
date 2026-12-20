// Package tsmobile is the companion app's built-in Tailscale (bound to Java with gomobile).
package tsmobile

import (
	"encoding/json"
	"net"
	"os"
	"runtime/debug"
	"sync"
	"time"

	"tailscale.com/net/netmon"

	"github.com/homeavpros/ava-cinema-remote-programming/tailscale/common"
)

var (
	node    = &common.Node{}
	serveMu sync.Mutex
	serving bool
)

// --- Android doesn't let apps read network interfaces the usual way, so the
// app passes them in (JSON) and we hand them to Tailscale. ---

type ifaceJSON struct {
	Name     string   `json:"name"`
	Index    int      `json:"index"`
	MTU      int      `json:"mtu"`
	Up       bool     `json:"up"`
	Loopback bool     `json:"loopback"`
	Bcast    bool     `json:"broadcast"`
	Mcast    bool     `json:"multicast"`
	P2P      bool     `json:"p2p"`
	Addrs    []string `json:"addrs"` // "192.168.1.5/24"
}

var (
	ifMu   sync.Mutex
	ifList []netmon.Interface
)

func init() {
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		ifMu.Lock()
		defer ifMu.Unlock()
		return append([]netmon.Interface(nil), ifList...), nil
	})
}

// SetInterfaces updates the network interface list (call on start and when the network changes).
func SetInterfaces(js string) {
	var in []ifaceJSON
	if json.Unmarshal([]byte(js), &in) != nil {
		return
	}
	var out []netmon.Interface
	for _, i := range in {
		var flags net.Flags
		if i.Up {
			flags |= net.FlagUp | net.FlagRunning
		}
		if i.Loopback {
			flags |= net.FlagLoopback
		}
		if i.Bcast {
			flags |= net.FlagBroadcast
		}
		if i.Mcast {
			flags |= net.FlagMulticast
		}
		if i.P2P {
			flags |= net.FlagPointToPoint
		}
		ni := &net.Interface{Index: i.Index, MTU: i.MTU, Name: i.Name, Flags: flags}
		var addrs []net.Addr
		for _, a := range i.Addrs {
			if ip, n, err := net.ParseCIDR(a); err == nil {
				addrs = append(addrs, &net.IPNet{IP: ip, Mask: n.Mask})
			}
		}
		out = append(out, netmon.Interface{Interface: ni, AltAddrs: addrs})
	}
	ifMu.Lock()
	ifList = out
	ifMu.Unlock()
}

// Start joins the tailnet and forwards tailnet port 47801 to the companion's local server.
func Start(dir, hostname string, localPort int) error {
	if err := node.Start(dir, hostname); err != nil {
		return err
	}
	serveMu.Lock()
	defer serveMu.Unlock()
	if serving {
		return nil
	}
	if err := node.Serve(common.CompanionPort, localPort); err != nil {
		return err
	}
	serving = true
	return nil
}

func Stop() {
	serveMu.Lock()
	serving = false
	serveMu.Unlock()
	node.Close()
}
func Login() error      { return node.Login() }
func Logout() error     { return node.Logout() }
func Status() string    { return node.StatusJSON() }

// StartInBackground starts Tailscale without blocking, writes the status as JSON
// to statusPath every 2 seconds, and saves any crash report to crashPath.
// The Android app runs this in its own process, so a crash can't close the app.
func StartInBackground(dir, hostname string, localPort int, statusPath, crashPath string) {
	if f, err := os.OpenFile(crashPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600); err == nil {
		debug.SetCrashOutput(f, debug.CrashOptions{})
	}
	go func() {
		if err := Start(dir, hostname, localPort); err != nil {
			writeStatus(statusPath, `{"state":"Error","error":`+quote(err.Error())+`}`)
		}
	}()
	go func() {
		for {
			writeStatus(statusPath, Status())
			time.Sleep(2 * time.Second)
		}
	}()
}

func quote(s string) string { b, _ := json.Marshal(s); return string(b) }

func writeStatus(path, js string) {
	tmp := path + ".tmp"
	if os.WriteFile(tmp, []byte(js), 0o600) == nil {
		os.Rename(tmp, path)
	}
}
