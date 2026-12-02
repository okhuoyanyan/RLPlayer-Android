package org.rlplayer.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class RemoteModeDiscovery {
    private static final String SERVICE = "urn:rlplayer-org:service:MobileRemote:1";
    private static final int ATTEMPT_MS = 550;
    private static final int DISCOVERY_MS = 1800;

    static List<RemoteModeController.Endpoint> scan(Context context) throws Exception {
        byte[] request = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n"
                + "MAN: \"ssdp:discover\"\r\nMX: 1\r\nST: " + SERVICE + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        var wifi = context.getApplicationContext().getSystemService(WifiManager.class);
        WifiManager.MulticastLock lock = wifi == null ? null : wifi.createMulticastLock("RLPlayer PC discovery");
        List<DatagramSocket> sockets = new ArrayList<>();
        try {
            try { if (lock != null) lock.acquire(); }
            catch (SecurityException unavailable) {
                // Ethernet and unicast replies can still work without the Wi-Fi lock.
            }
            var connectivity = context.getSystemService(ConnectivityManager.class);
            for (Network network : lanNetworks(connectivity)) {
                LinkProperties link = connectivity.getLinkProperties(network);
                if (link == null || link.getInterfaceName() == null) continue;
                try {
                    NetworkInterface nic = NetworkInterface.getByName(link.getInterfaceName());
                    if (nic != null) sockets.add(socket(network, nic));
                } catch (IOException changed) {
                    // Another Wi-Fi or Ethernet interface may still be usable.
                }
            }
            if (sockets.isEmpty()) sockets.add(new DatagramSocket());
            DatagramPacket query = new DatagramPacket(request, request.length,
                    InetAddress.getByName("239.255.255.250"), 1900);
            return collect(sockets, query);
        } finally {
            for (DatagramSocket socket : sockets) socket.close();
            if (lock != null && lock.isHeld()) lock.release();
        }
    }

    static List<RemoteModeController.Endpoint> collect(List<DatagramSocket> sockets, DatagramPacket query)
            throws IOException, InterruptedException {
        Map<String, RemoteModeController.Endpoint> found = new LinkedHashMap<>();
        List<DatagramSocket> available = new ArrayList<>(sockets);
        long start = now(), until = start + DISCOVERY_MS, nextSend = start + ATTEMPT_MS;
        send(available, query);
        byte[] payload = new byte[2048];
        while (!available.isEmpty() && found.size() < 12 && now() < until) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (now() >= nextSend) {
                try { send(available, query); }
                catch (IOException failure) { if (found.isEmpty()) throw failure; }
                nextSend = Long.MAX_VALUE;
            }
            for (var iterator = available.iterator(); iterator.hasNext();) {
                DatagramSocket socket = iterator.next();
                DatagramPacket response = new DatagramPacket(payload, payload.length);
                try {
                    socket.setSoTimeout((int) Math.max(1, Math.min(45, until - now())));
                    socket.receive(response);
                } catch (SocketTimeoutException waiting) {
                    continue;
                } catch (IOException lost) {
                    iterator.remove();
                    if (available.isEmpty() && found.isEmpty()) throw lost;
                    continue;
                }
                RemoteModeController.Endpoint endpoint = parse(new String(payload, 0, response.getLength(),
                        StandardCharsets.US_ASCII), response.getAddress().getHostAddress());
                if (endpoint != null) found.putIfAbsent(endpoint.computerId + "|" + endpoint.address, endpoint);
                if (found.size() >= 12) break;
            }
        }
        return new ArrayList<>(found.values());
    }

    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    private static List<Network> lanNetworks(ConnectivityManager connectivity) {
        List<Network> networks = new ArrayList<>();
        if (connectivity == null) return networks;
        Network active = connectivity.getActiveNetwork();
        for (Network network : connectivity.getAllNetworks()) {
            NetworkCapabilities capability = connectivity.getNetworkCapabilities(network);
            if (capability == null || capability.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || !(capability.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || capability.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue;
            if (network.equals(active)) networks.add(0, network);
            else networks.add(network);
        }
        return networks;
    }

    private static DatagramSocket socket(Network network, NetworkInterface nic) throws IOException {
        MulticastSocket socket = new MulticastSocket(null);
        try {
            network.bindSocket(socket);
            socket.bind(new InetSocketAddress(0));
            socket.setNetworkInterface(nic);
            socket.setTimeToLive(1);
            return socket;
        } catch (IOException failure) {
            socket.close();
            throw failure;
        }
    }

    private static void send(List<DatagramSocket> sockets, DatagramPacket query) throws IOException {
        IOException failure = null;
        boolean sent = false;
        for (DatagramSocket socket : sockets) {
            try { socket.send(query); sent = true; }
            catch (IOException unreachable) { failure = unreachable; }
        }
        if (!sent && failure != null) throw failure;
    }

    static Network localNetwork(Context context, String origin) {
        String host = URI.create(origin).getHost();
        if (host == null || !host.matches("[0-9.]+") || host.startsWith("127.")) return null;
        var connectivity = context.getSystemService(ConnectivityManager.class);
        try {
            InetAddress destination = InetAddress.getByName(host);
            Network best = null;
            int prefix = -1;
            for (Network network : lanNetworks(connectivity)) {
                LinkProperties link = connectivity.getLinkProperties(network);
                if (link == null) continue;
                for (var address : link.getLinkAddresses()) {
                    if (!(address.getAddress() instanceof Inet4Address) || address.getPrefixLength() <= prefix) continue;
                    if (new IpPrefix(address.getAddress(), address.getPrefixLength()).contains(destination)) {
                        best = network;
                        prefix = address.getPrefixLength();
                    }
                }
            }
            return best;
        } catch (IOException invalid) { return null; }
    }

    static RemoteModeController.Endpoint parse(String reply, String sender) {
        String[] lines = reply.split("\\r?\\n");
        if (lines.length == 0 || !lines[0].matches("HTTP/1\\.[01] 200(?: .*)?")) return null;
        String type = "", location = "", identity = "", name = "";
        for (String line : lines) {
            int sep = line.indexOf(':');
            if (sep <= 0) continue;
            String key = line.substring(0, sep), value = line.substring(sep + 1).trim();
            if ("ST".equalsIgnoreCase(key)) type = value;
            if ("LOCATION".equalsIgnoreCase(key)) location = value;
            if ("X-RLPlayer-Id".equalsIgnoreCase(key) && value.matches("[0-9a-f]{64}")) identity = value;
            if ("X-RLPlayer-Name".equalsIgnoreCase(key) && value.matches("[A-Za-z0-9 -]{1,32}")) name = value;
        }
        if (!SERVICE.equalsIgnoreCase(type)) return null;
        try {
            URI uri = URI.create(location);
            if (!sender.equals(uri.getHost()) || !(RemoteModeTransport.API + "/hello").equals(uri.getRawPath())
                    || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getFragment() != null) return null;
            String origin = RemoteModeTransport.address(uri.getScheme() + "://" + uri.getRawAuthority());
            return new RemoteModeController.Endpoint(origin, name.isEmpty() ? "RLPlayer · " + uri.getRawAuthority() : name,
                    false, identity);
        } catch (IllegalArgumentException invalid) { return null; }
    }
}
