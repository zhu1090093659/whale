//go:build linux

package relay

import (
	"net"
	"syscall"
	"unsafe"
)

func enableSTUNPacketInfo(conn *net.UDPConn) error {
	raw, err := conn.SyscallConn()
	if err != nil {
		return err
	}
	var controlErr error
	if err := raw.Control(func(fd uintptr) {
		if err := syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IP, syscall.IP_PKTINFO, 1); err != nil {
			controlErr = err
			return
		}
		_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IPV6, syscall.IPV6_PKTINFO, 1)
	}); err != nil {
		return err
	}
	return controlErr
}

func readSTUNPacket(conn *net.UDPConn, buf []byte) (int, *net.UDPAddr, net.IP, error) {
	if err := enableSTUNPacketInfo(conn); err != nil {
		return 0, nil, nil, err
	}
	oob := make([]byte, 128)
	n, oobn, _, addr, err := conn.ReadMsgUDP(buf, oob)
	if err != nil {
		return 0, nil, nil, err
	}
	var destination net.IP
	messages, err := syscall.ParseSocketControlMessage(oob[:oobn])
	if err == nil {
		for _, message := range messages {
			switch message.Header.Level {
			case syscall.IPPROTO_IP:
				if message.Header.Type == syscall.IP_PKTINFO && len(message.Data) >= 12 {
					destination = net.IP(append(net.IP(nil), message.Data[4:8]...))
				}
			case syscall.IPPROTO_IPV6:
				if message.Header.Type == syscall.IPV6_PKTINFO && len(message.Data) >= 20 {
					destination = net.IP(append(net.IP(nil), message.Data[:16]...))
				}
			}
		}
	}
	return n, addr, destination, nil
}

func writeSTUNPacket(conn *net.UDPConn, pkt []byte, addr *net.UDPAddr, destination net.IP) error {
	if destination == nil || destination.IsUnspecified() {
		_, err := conn.WriteToUDP(pkt, addr)
		return err
	}
	if ipv4 := destination.To4(); ipv4 != nil {
		oob := make([]byte, syscall.CmsgSpace(12))
		header := (*syscall.Cmsghdr)(unsafe.Pointer(&oob[0]))
		header.Level = syscall.IPPROTO_IP
		header.Type = syscall.IP_PKTINFO
		header.Len = uint64(syscall.CmsgLen(12))
		copy(oob[syscall.CmsgLen(0)+4:syscall.CmsgLen(0)+8], ipv4)
		_, _, err := conn.WriteMsgUDP(pkt, oob, addr)
		return err
	}
	if ipv6 := destination.To16(); ipv6 != nil {
		oob := make([]byte, syscall.CmsgSpace(20))
		header := (*syscall.Cmsghdr)(unsafe.Pointer(&oob[0]))
		header.Level = syscall.IPPROTO_IPV6
		header.Type = syscall.IPV6_PKTINFO
		header.Len = uint64(syscall.CmsgLen(20))
		copy(oob[syscall.CmsgLen(0):syscall.CmsgLen(0)+16], ipv6)
		_, _, err := conn.WriteMsgUDP(pkt, oob, addr)
		return err
	}
	_, err := conn.WriteToUDP(pkt, addr)
	return err
}
