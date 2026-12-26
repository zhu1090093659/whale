//go:build !linux

package relay

import "net"

func readSTUNPacket(conn *net.UDPConn, buf []byte) (int, *net.UDPAddr, net.IP, error) {
	n, addr, err := conn.ReadFromUDP(buf)
	return n, addr, nil, err
}

func writeSTUNPacket(conn *net.UDPConn, pkt []byte, addr *net.UDPAddr, _ net.IP) error {
	_, err := conn.WriteToUDP(pkt, addr)
	return err
}
