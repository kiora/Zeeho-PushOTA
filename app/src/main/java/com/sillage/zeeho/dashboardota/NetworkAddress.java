package com.sillage.zeeho.dashboardota;

import java.net.*;
import java.util.*;

public final class NetworkAddress {
    private NetworkAddress() {}

    public static String sourceFor(String host) {
        try {
            InetAddress target = InetAddress.getByName(host);
            byte[] dst = target.getAddress();
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface nic = all.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                for (InterfaceAddress ia : nic.getInterfaceAddresses()) {
                    byte[] src = ia.getAddress().getAddress();
                    int prefix = ia.getNetworkPrefixLength();
                    if (src.length != 4 || dst.length != 4 || prefix < 8 || prefix > 30) continue;
                    boolean same = true;
                    for (int bit = 0; bit < prefix; bit++)
                        if (((src[bit / 8] ^ dst[bit / 8]) & (1 << (7 - bit % 8))) != 0) { same = false; break; }
                    if (same && !ia.getAddress().equals(target)) return ia.getAddress().getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }
    public static String requirePrivateIpv4(String text) {
        String[] parts = text.trim().split("\\.", -1);
        if (parts.length != 4) throw new IllegalArgumentException("请输入仪表的局域网 IPv4 地址");
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("[0-9]{1,3}")) throw new IllegalArgumentException("IP 地址格式错误");
            n[i] = Integer.parseInt(parts[i]);
            if (n[i] > 255) throw new IllegalArgumentException("IP 地址超出范围");
        }
        if (!(n[0] == 10 || n[0] == 192 && n[1] == 168 || n[0] == 172 && n[1] >= 16 && n[1] <= 31)
                || n[3] == 0 || n[3] == 255) throw new IllegalArgumentException("请使用仪表的局域网设备地址");
        return n[0] + "." + n[1] + "." + n[2] + "." + n[3];
    }
}
