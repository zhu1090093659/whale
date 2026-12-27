package relay

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"
)

const (
	natClientLANIP = "10.241.1.2"
	natClientCIDR  = "10.241.1.0/24"
	natHostLANIP   = "10.242.1.2"
	natHostCIDR    = "10.242.1.0/24"
	natClientWANIP = "198.51.100.2"
	natRendezvousC = "198.51.100.1"
	natHostWANIP   = "203.0.113.2"
	natRendezvousH = "203.0.113.1"
)

func TestNATNamespaceIntegration(t *testing.T) {
	if os.Getenv("WHALE_NAT_TEST") != "1" {
		t.Skip("set WHALE_NAT_TEST=1 to run Linux NAT topology integration test")
	}
	if runtime.GOOS != "linux" {
		t.Skip("NAT topology integration test requires Linux netns/iptables")
	}
	if !natHasNetAdmin() {
		t.Skip("NAT topology integration test requires root or CAP_NET_ADMIN")
	}
	ipBin, err := exec.LookPath("ip")
	if err != nil {
		t.Fatalf("ip binary required: %v", err)
	}
	iptablesBin, err := exec.LookPath("iptables")
	if err != nil {
		t.Fatalf("iptables binary required: %v", err)
	}

	suffix := fmt.Sprintf("%04x", (os.Getpid()+int(time.Now().UnixNano()))&0xffff)
	nsClient := "wcn" + suffix
	nsHost := "whn" + suffix
	nsRend := "wrv" + suffix
	namespaces := []string{nsClient, nsHost, nsRend}
	rootLinks := []string{"wca" + suffix, "wra" + suffix, "whb" + suffix, "wrb" + suffix}

	type helperProc struct {
		cmd     *exec.Cmd
		waitCh  chan error
		stopOne sync.Once
	}
	var procsMu sync.Mutex
	var procs []*helperProc

	stopHelper := func(p *helperProc) {
		p.stopOne.Do(func() {
			_ = p.cmd.Process.Signal(syscall.SIGTERM)
			select {
			case <-p.waitCh:
			case <-time.After(3 * time.Second):
				_ = p.cmd.Process.Kill()
				<-p.waitCh
			}
		})
	}

	cleanupOnce := sync.Once{}
	cleanup := func() {
		cleanupOnce.Do(func() {
			procsMu.Lock()
			owned := append([]*helperProc(nil), procs...)
			procsMu.Unlock()
			for _, p := range owned {
				stopHelper(p)
			}
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			defer cancel()
			for _, ns := range []string{nsClient, nsHost} {
				_ = natOuterCommand(ctx, ipBin, "netns", "exec", ns, iptablesBin, "-t", "nat", "-F").Run()
			}
			for _, ns := range namespaces {
				_ = natOuterCommand(ctx, ipBin, "netns", "del", ns).Run()
			}
			for _, link := range rootLinks {
				_ = natOuterCommand(ctx, ipBin, "link", "del", link).Run()
			}
			if out, err := natOuterCommand(ctx, ipBin, "netns", "list").CombinedOutput(); err == nil {
				for _, ns := range namespaces {
					for _, line := range strings.Split(string(out), "\n") {
						fields := strings.Fields(line)
						if len(fields) > 0 && fields[0] == ns {
							t.Errorf("network namespace %s was not cleaned up", ns)
						}
					}
				}
			}
		})
	}
	t.Cleanup(cleanup)

	natMustRun(t, ipBin, "netns", "add", nsClient)
	natMustRun(t, ipBin, "netns", "add", nsHost)
	natMustRun(t, ipBin, "netns", "add", nsRend)
	natMustRun(t, ipBin, "link", "add", rootLinks[0], "type", "veth", "peer", "name", rootLinks[1])
	natMustRun(t, ipBin, "link", "add", rootLinks[2], "type", "veth", "peer", "name", rootLinks[3])
	natMustRun(t, ipBin, "link", "set", rootLinks[0], "netns", nsClient)
	natMustRun(t, ipBin, "link", "set", rootLinks[1], "netns", nsRend)
	natMustRun(t, ipBin, "link", "set", rootLinks[2], "netns", nsHost)
	natMustRun(t, ipBin, "link", "set", rootLinks[3], "netns", nsRend)

	natNSRun(t, ipBin, nsClient, "link", "set", rootLinks[0], "name", "cwan0")
	natNSRun(t, ipBin, nsRend, "link", "set", rootLinks[1], "name", "crv0")
	natNSRun(t, ipBin, nsHost, "link", "set", rootLinks[2], "name", "hwan0")
	natNSRun(t, ipBin, nsRend, "link", "set", rootLinks[3], "name", "hrv0")

	for _, ns := range namespaces {
		natNSRun(t, ipBin, ns, "link", "set", "lo", "up")
		natNSExec(t, ipBin, ns, "sh", "-c", "echo 0 > /proc/sys/net/ipv4/conf/all/rp_filter; echo 0 > /proc/sys/net/ipv4/conf/default/rp_filter; echo 1 > /proc/sys/net/ipv4/ip_forward")
	}
	natNSRun(t, ipBin, nsClient, "addr", "add", natClientWANIP+"/30", "dev", "cwan0")
	natNSRun(t, ipBin, nsClient, "addr", "add", natClientLANIP+"/32", "dev", "lo")
	natNSRun(t, ipBin, nsClient, "link", "set", "cwan0", "up")
	natNSRun(t, ipBin, nsClient, "route", "add", "default", "via", natRendezvousC, "dev", "cwan0")
	natNSExec(t, ipBin, nsClient, "sh", "-c", "echo 0 > /proc/sys/net/ipv4/conf/cwan0/rp_filter")

	natNSRun(t, ipBin, nsRend, "addr", "add", natRendezvousC+"/30", "dev", "crv0")
	natNSRun(t, ipBin, nsRend, "link", "set", "crv0", "up")
	natNSRun(t, ipBin, nsRend, "addr", "add", natRendezvousH+"/30", "dev", "hrv0")
	natNSRun(t, ipBin, nsRend, "link", "set", "hrv0", "up")
	natNSExec(t, ipBin, nsRend, "sh", "-c", "echo 0 > /proc/sys/net/ipv4/conf/crv0/rp_filter; echo 0 > /proc/sys/net/ipv4/conf/hrv0/rp_filter")

	natNSRun(t, ipBin, nsHost, "addr", "add", natHostWANIP+"/30", "dev", "hwan0")
	natNSRun(t, ipBin, nsHost, "addr", "add", natHostLANIP+"/32", "dev", "lo")
	natNSRun(t, ipBin, nsHost, "link", "set", "hwan0", "up")
	natNSRun(t, ipBin, nsHost, "route", "add", "default", "via", natRendezvousH, "dev", "hwan0")
	natNSExec(t, ipBin, nsHost, "sh", "-c", "echo 0 > /proc/sys/net/ipv4/conf/hwan0/rp_filter")

	natNSExec(t, ipBin, nsClient, iptablesBin, "-t", "nat", "-A", "POSTROUTING", "-s", natClientCIDR, "-o", "cwan0", "-j", "MASQUERADE")
	natNSExec(t, ipBin, nsHost, iptablesBin, "-t", "nat", "-A", "POSTROUTING", "-s", natHostCIDR, "-o", "hwan0", "-j", "MASQUERADE")
	for _, ns := range namespaces {
		natNSExec(t, ipBin, ns, iptablesBin, "-P", "FORWARD", "ACCEPT")
		natNSExec(t, ipBin, ns, iptablesBin, "-P", "INPUT", "ACCEPT")
		natNSExec(t, ipBin, ns, iptablesBin, "-P", "OUTPUT", "ACCEPT")
	}

	startServer := func(ns, role string) int {
		t.Helper()
		cmd, err := natHelperCommand(context.Background(), ns, []string{"WHALE_NAT_HELPER_ROLE=" + role})
		if err != nil {
			t.Fatalf("prepare %s helper: %v", role, err)
		}
		stdout, err := cmd.StdoutPipe()
		if err != nil {
			t.Fatalf("stdout pipe: %v", err)
		}
		cmd.Stderr = os.Stderr
		if err := cmd.Start(); err != nil {
			t.Fatalf("start %s helper: %v", role, err)
		}
		p := &helperProc{cmd: cmd, waitCh: make(chan error, 1)}
		go func() { p.waitCh <- cmd.Wait() }()
		procsMu.Lock()
		procs = append(procs, p)
		procsMu.Unlock()

		type lineResult struct {
			line string
			err  error
		}
		lineCh := make(chan lineResult, 1)
		br := bufio.NewReader(stdout)
		go func() {
			line, err := br.ReadString('\n')
			lineCh <- lineResult{line: line, err: err}
		}()
		var line string
		select {
		case res := <-lineCh:
			if res.err != nil {
				t.Fatalf("%s helper did not report port: %v", role, res.err)
			}
			line = strings.TrimSpace(res.line)
		case <-time.After(10 * time.Second):
			t.Fatalf("%s helper timed out reporting port", role)
		}
		go func() { _, _ = io.Copy(io.Discard, br) }()
		fields := strings.Fields(line)
		if len(fields) != 2 || fields[0] != "PORT" {
			t.Fatalf("unexpected %s helper banner %q", role, line)
		}
		port, err := strconv.Atoi(fields[1])
		if err != nil || port <= 0 {
			t.Fatalf("invalid %s helper port %q", role, fields[1])
		}
		return port
	}

	stunPort := startServer(nsRend, "stun")
	obsPort := startServer(nsHost, "observer")
	stunTarget := net.JoinHostPort(natRendezvousC, strconv.Itoa(stunPort))

	querySTUN := func(ns, bindIP string) (string, int) {
		t.Helper()
		out := natRunOnceHelper(t, ns, []string{
			"WHALE_NAT_HELPER_ROLE=stun-client",
			"WHALE_NAT_BIND_IP=" + bindIP,
			"WHALE_NAT_TARGET=" + stunTarget,
		})
		fields := strings.Fields(natOutputLine(out, "MAPPED "))
		if len(fields) != 3 || fields[0] != "MAPPED" {
			t.Fatalf("unexpected STUN client output %q", out)
		}
		port, err := strconv.Atoi(fields[2])
		if err != nil {
			t.Fatalf("parse mapped port from %q: %v", out, err)
		}
		return fields[1], port
	}

	clientMappedIP, clientMappedPort := querySTUN(nsClient, natClientLANIP)
	if clientMappedIP != natClientWANIP || clientMappedPort <= 0 {
		t.Fatalf("client STUN XOR mapped = %s:%d, want NAT WAN %s and non-zero mapped port", clientMappedIP, clientMappedPort, natClientWANIP)
	}
	hostMappedIP, hostMappedPort := querySTUN(nsHost, natHostLANIP)
	if hostMappedIP != natHostWANIP || hostMappedPort <= 0 {
		t.Fatalf("host STUN XOR mapped = %s:%d, want NAT WAN %s and non-zero mapped port", hostMappedIP, hostMappedPort, natHostWANIP)
	}
	t.Logf("STUN XOR mapped addresses verified: client=%s:%d host=%s:%d", clientMappedIP, clientMappedPort, hostMappedIP, hostMappedPort)

	tcpTarget := net.JoinHostPort(natHostWANIP, strconv.Itoa(obsPort))
	start := time.Now()
	preOut := natRunOnceHelper(t, nsClient, []string{
		"WHALE_NAT_HELPER_ROLE=tcp-probe",
		"WHALE_NAT_BIND_IP=" + natClientLANIP,
		"WHALE_NAT_TARGET=" + tcpTarget,
	})
	if elapsed := time.Since(start); elapsed >= 8*time.Second {
		t.Fatalf("unmapped inbound TCP probe was not bounded: took %v", elapsed)
	}
	preLine := natOutputLine(preOut, "DIAL_ERROR ", "DIAL_SUCCESS")
	if !strings.HasPrefix(preLine, "DIAL_ERROR ") {
		t.Fatalf("expected bounded failure without NAT mapping, got %q", preOut)
	}
	t.Logf("unmapped inbound TCP failed bounded (%v): %s", time.Since(start), preOut)

	natNSExec(t, ipBin, nsHost, iptablesBin, "-t", "nat", "-A", "PREROUTING", "-i", "hwan0", "-p", "tcp", "-d", natHostWANIP, "--dport", strconv.Itoa(obsPort), "-j", "DNAT", "--to-destination", net.JoinHostPort(natHostLANIP, strconv.Itoa(obsPort)))
	postOut := natRunOnceHelper(t, nsClient, []string{
		"WHALE_NAT_HELPER_ROLE=tcp-probe",
		"WHALE_NAT_BIND_IP=" + natClientLANIP,
		"WHALE_NAT_TARGET=" + tcpTarget,
		"WHALE_NAT_READ_OBSERVED=1",
	})
	postFields := strings.Fields(natOutputLine(postOut, "OBSERVED ", "DIAL_ERROR "))
	if len(postFields) != 4 || postFields[0] != "OBSERVED" || postFields[1] != "tcp" {
		t.Fatalf("expected TCP observer response through DNAT, got %q", postOut)
	}
	observedPort, err := strconv.Atoi(postFields[3])
	if err != nil || observedPort <= 0 {
		t.Fatalf("invalid observed port in %q", postOut)
	}
	if postFields[2] != natClientWANIP {
		t.Fatalf("TCP observer saw source IP %s, want client NAT WAN IP %s", postFields[2], natClientWANIP)
	}
	t.Logf("explicit DNAT TCP observer reachability verified: %s", postOut)
	cleanup()
}

func TestNATNamespaceHelper(t *testing.T) {
	role := os.Getenv("WHALE_NAT_HELPER_ROLE")
	if role == "" {
		t.Skip("namespace helper subprocess entrypoint")
	}
	switch role {
	case "stun":
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		srv, err := ListenSTUN(ctx, "0.0.0.0:0", STUNServerConfig{})
		if err != nil {
			t.Fatalf("ListenSTUN: %v", err)
		}
		defer srv.Close()
		fmt.Printf("PORT %d\n", srv.Addr().(*net.UDPAddr).Port)
		natWaitHelperSignal()
	case "observer":
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		obs, err := ListenTCPObserver(ctx, natHostLANIP+":0", TCPObserverConfig{})
		if err != nil {
			t.Fatalf("ListenTCPObserver: %v", err)
		}
		defer obs.Close()
		fmt.Printf("PORT %d\n", obs.Addr().(*net.TCPAddr).Port)
		natWaitHelperSignal()
	case "stun-client":
		bindIP := os.Getenv("WHALE_NAT_BIND_IP")
		target, err := net.ResolveUDPAddr("udp4", os.Getenv("WHALE_NAT_TARGET"))
		if err != nil {
			t.Fatalf("resolve STUN target: %v", err)
		}
		conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP(bindIP), Port: 0})
		if err != nil {
			t.Fatalf("bind STUN client on %s: %v", bindIP, err)
		}
		defer conn.Close()
		var tx [12]byte
		for i := range tx {
			tx[i] = byte(0x31 + i*7)
		}
		req := BuildSTUNBindingRequest(tx)
		deadline := time.Now().Add(3 * time.Second)
		buf := make([]byte, 2048)
		for {
			remaining := time.Until(deadline)
			if remaining <= 0 {
				t.Fatalf("read STUN binding response: i/o timeout")
			}
			if _, err := conn.WriteToUDP(req, target); err != nil {
				t.Fatalf("send STUN binding request: %v", err)
			}
			wait := remaining
			if wait > 500*time.Millisecond {
				wait = 500 * time.Millisecond
			}
			_ = conn.SetReadDeadline(time.Now().Add(wait))
			n, _, err := conn.ReadFromUDP(buf)
			if err != nil {
				var ne net.Error
				if errors.As(err, &ne) && ne.Timeout() {
					continue
				}
				t.Fatalf("read STUN binding response: %v", err)
			}
			ap, err := ParseSTUNXORMapped(buf[:n], tx)
			if err != nil {
				t.Fatalf("ParseSTUNXORMapped: %v", err)
			}
			fmt.Printf("MAPPED %s %d\n", ap.Addr().String(), ap.Port())
			return
		}
	case "tcp-probe":
		d := net.Dialer{
			Timeout:   2500 * time.Millisecond,
			LocalAddr: &net.TCPAddr{IP: net.ParseIP(os.Getenv("WHALE_NAT_BIND_IP")), Port: 0},
		}
		conn, err := d.Dial("tcp", os.Getenv("WHALE_NAT_TARGET"))
		if err != nil {
			msg := strings.Join(strings.Fields(err.Error()), " ")
			fmt.Printf("DIAL_ERROR %s\n", msg)
			return
		}
		defer conn.Close()
		if os.Getenv("WHALE_NAT_READ_OBSERVED") != "1" {
			fmt.Println("DIAL_SUCCESS")
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
		var ep ObservedEndpoint
		if err := json.NewDecoder(conn).Decode(&ep); err != nil {
			t.Fatalf("decode TCP observer response: %v", err)
		}
		fmt.Printf("OBSERVED %s %s %d\n", ep.Transport, ep.Observed.IP, ep.Observed.Port)
	default:
		t.Fatalf("unknown WHALE_NAT_HELPER_ROLE %q", role)
	}
}

func natWaitHelperSignal() {
	ch := make(chan os.Signal, 1)
	signal.Notify(ch, syscall.SIGTERM, syscall.SIGINT)
	defer signal.Stop(ch)
	select {
	case <-ch:
	case <-time.After(45 * time.Second):
	}
}

func natHasNetAdmin() bool {
	if os.Geteuid() == 0 {
		return true
	}
	data, err := os.ReadFile("/proc/self/status")
	if err != nil {
		return false
	}
	for _, line := range strings.Split(string(data), "\n") {
		if strings.HasPrefix(line, "CapEff:") {
			fields := strings.Fields(line)
			if len(fields) != 2 {
				return false
			}
			v, err := strconv.ParseUint(fields[1], 16, 64)
			return err == nil && v&(1<<12) != 0
		}
	}
	return false
}

func natOuterCommand(ctx context.Context, name string, args ...string) *exec.Cmd {
	if os.Geteuid() != 0 {
		sudoArgs := append([]string{"-n", name}, args...)
		return exec.CommandContext(ctx, "sudo", sudoArgs...)
	}
	return exec.CommandContext(ctx, name, args...)
}

func natRunCtx(ctx context.Context, name string, args ...string) ([]byte, error) {
	cmd := natOuterCommand(ctx, name, args...)
	out, err := cmd.CombinedOutput()
	if err != nil {
		return out, fmt.Errorf("%s %s: %w: %s", name, strings.Join(args, " "), err, strings.TrimSpace(string(out)))
	}
	return out, nil
}

func natMustRun(t *testing.T, name string, args ...string) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if _, err := natRunCtx(ctx, name, args...); err != nil {
		t.Fatal(err)
	}
}

func natNSRun(t *testing.T, ipBin, ns string, args ...string) {
	t.Helper()
	all := append([]string{"-n", ns}, args...)
	natMustRun(t, ipBin, all...)
}

func natNSExec(t *testing.T, ipBin, ns string, args ...string) {
	t.Helper()
	all := append([]string{"netns", "exec", ns}, args...)
	natMustRun(t, ipBin, all...)
}

func natHelperCommand(ctx context.Context, ns string, env []string) (*exec.Cmd, error) {
	exe, err := os.Executable()
	if err != nil {
		return nil, err
	}
	ipBin, err := exec.LookPath("ip")
	if err != nil {
		return nil, err
	}
	args := []string{"netns", "exec", ns, "env"}
	args = append(args, env...)
	args = append(args, exe, "-test.run=^TestNATNamespaceHelper$", "-test.timeout=60s")
	return natOuterCommand(ctx, ipBin, args...), nil
}

func natRunOnceHelper(t *testing.T, ns string, env []string) string {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	cmd, err := natHelperCommand(ctx, ns, env)
	if err != nil {
		t.Fatal(err)
	}
	out, err := cmd.CombinedOutput()
	if ctx.Err() != nil {
		t.Fatalf("namespace helper in %s exceeded bounded deadline: %s", ns, strings.TrimSpace(string(out)))
	}
	if err != nil {
		var exitErr *exec.ExitError
		if errors.As(err, &exitErr) {
			t.Fatalf("namespace helper in %s failed: %v output=%s", ns, err, strings.TrimSpace(string(out)))
		}
		t.Fatal(err)
	}
	return strings.TrimSpace(string(out))
}

func natOutputLine(out string, prefixes ...string) string {
	for _, line := range strings.Split(out, "\n") {
		line = strings.TrimSpace(line)
		for _, prefix := range prefixes {
			if strings.HasPrefix(line, prefix) {
				return line
			}
		}
	}
	return ""
}
