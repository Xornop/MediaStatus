package nl.xornop.mediastatus;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

/**
 * Minimal mDNS responder that makes the device reachable as mediastatus.local.
 * Android's NsdManager can only advertise services, it has no public API to choose a host name.
 * If another device already uses the name, mediastatus-2.local and so on are tried.
 */
class MdnsResponder {

    static final String NAME = "mediastatus";
    // The claimed name (such as "mediastatus.local"), or null while there is none.
    static volatile String host;

    private static final int MDNS_PORT = 5353;
    private static final int TYPE_A = 1, TYPE_AAAA = 28, TYPE_NSEC = 47, TYPE_ANY = 255;
    private static final int TTL = 120, LEGACY_TTL = 10;
    private static final int NETWORK_CHECK_MS = 5000;

    private volatile boolean stopped;
    private volatile MulticastSocket socket;
    private Thread thread;

    private NetworkInterface nic;
    private Inet4Address address;
    private InetAddress group;
    private int number = 1;

    /** The network interface and IPv4 address the device is reached on. */
    static class Local {
        final NetworkInterface nic;
        final Inet4Address address;

        Local(NetworkInterface nic, Inet4Address address) {
            this.nic = nic;
            this.address = address;
        }

        /** Returns null when there is no usable network. */
        static Local find() {
            try {
                for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    // Skip VPN tunnels and Wi-Fi Direct: clients are on the normal network.
                    if (!n.isUp() || n.isLoopback() || n.isPointToPoint() || !n.supportsMulticast()
                            || n.getName().startsWith("p2p")) continue;
                    for (InetAddress a : Collections.list(n.getInetAddresses())) {
                        if (a instanceof Inet4Address) return new Local(n, (Inet4Address) a);
                    }
                }
            } catch (Exception ignored) {}
            return null;
        }
    }

    void start() {
        thread = new Thread(this::run, "mediastatus-mdns");
        thread.start();
    }

    void stop() {
        stopped = true;
        MulticastSocket s = socket;
        if (s != null) s.close();
        thread.interrupt();
    }

    private void run() {
        while (!stopped) {
            Local local = Local.find();
            if (local != null) {
                try (MulticastSocket s = new MulticastSocket(MDNS_PORT)) {
                    socket = s;
                    nic = local.nic;
                    address = local.address;
                    group = InetAddress.getByName("224.0.0.251");
                    s.setTimeToLive(255);
                    s.setNetworkInterface(nic);
                    s.joinGroup(new InetSocketAddress(group, MDNS_PORT), nic);
                    number = 1;
                    serve(s);
                } catch (Exception ignored) {
                    // Network gone or socket closed by stop(): try again below.
                }
                host = null;
            }
            try {
                if (!stopped) Thread.sleep(local == null ? NETWORK_CHECK_MS : 1000);
            } catch (InterruptedException ignored) {}
        }
    }

    /** Claims a name and answers queries until the network changes. */
    private void serve(MulticastSocket s) throws IOException {
        claim(s);
        long nextCheck = now() + NETWORK_CHECK_MS;
        while (!stopped) {
            if (now() >= nextCheck) {
                if (networkChanged()) return;
                nextCheck = now() + NETWORK_CHECK_MS;
            }
            DatagramPacket p = receive(s, nextCheck);
            if (p == null) continue;
            Message m = Message.parse(p, host);
            if (m == null) continue;
            if (!m.response) {
                answer(s, p, m);
            } else if (conflicts(m)) {
                // Two devices took the name at the same moment: the highest address keeps it.
                if (toLong(address.getAddress()) > toLong(m.address)) {
                    announce(s);
                } else {
                    number++;
                    claim(s);
                }
            }
        }
    }

    private boolean networkChanged() {
        Local l = Local.find();
        return l == null || !l.address.equals(address) || l.nic.getIndex() != nic.getIndex();
    }

    /** Finds a name nobody answers for, starting at the current number, and announces it. */
    private void claim(MulticastSocket s) throws IOException {
        host = null;
        String name = name();
        for (int probe = 0; probe < 3; probe++) {
            send(s, query(name), group, MDNS_PORT);
            long end = now() + 250;
            DatagramPacket p;
            while ((p = receive(s, end)) != null) {
                Message m = Message.parse(p, name);
                if (m != null && m.response && conflicts(m)) {
                    number++;
                    name = name();
                    probe = -1; // start over with the next name
                    break;
                }
            }
        }
        host = name;
        announce(s);
    }

    private String name() {
        return NAME + (number == 1 ? "" : "-" + number) + ".local";
    }

    /** True if the message says our name belongs to an address that isn't ours. */
    private boolean conflicts(Message m) {
        if (m.address == null) return false;
        try {
            // Our own packets come back to us, so any address of this device is fine.
            return NetworkInterface.getByInetAddress(InetAddress.getByAddress(m.address)) == null;
        } catch (IOException e) {
            return false;
        }
    }

    private void announce(MulticastSocket s) throws IOException {
        send(s, response(0, 0, false, TTL), group, MDNS_PORT);
    }

    private void answer(MulticastSocket s, DatagramPacket p, Message m) throws IOException {
        if (m.queryType == 0) return;
        if (p.getPort() == MDNS_PORT) {
            send(s, response(0, 0, m.queryType == TYPE_AAAA, TTL), group, MDNS_PORT);
        } else {
            // Simple resolver that expects a normal DNS reply sent directly to it.
            send(s, response(m.id, m.queryType, m.queryType == TYPE_AAAA, LEGACY_TTL),
                    p.getAddress(), p.getPort());
        }
    }

    private static long toLong(byte[] ipv4) {
        long v = 0;
        for (byte b : ipv4) v = v << 8 | (b & 0xff);
        return v;
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    /** Returns null when nothing arrived before the deadline. */
    private static DatagramPacket receive(MulticastSocket s, long deadline) throws IOException {
        long wait = deadline - now();
        if (wait <= 0) return null;
        s.setSoTimeout((int) wait);
        DatagramPacket p = new DatagramPacket(new byte[9000], 9000);
        try {
            s.receive(p);
            return p;
        } catch (SocketTimeoutException e) {
            return null;
        }
    }

    private static void send(MulticastSocket s, byte[] data, InetAddress to, int port) throws IOException {
        s.send(new DatagramPacket(data, data.length, to, port));
    }

    private static byte[] query(String name) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        header(out, 0, 0, 1, 0, 0);
        question(out, name, TYPE_ANY);
        return bytes.toByteArray();
    }

    /**
     * @param legacyType the query type to repeat in a direct reply, or 0 for a multicast reply
     * @param noAddress  true to only say that there is no address of the requested type (IPv6)
     */
    private byte[] response(int id, int legacyType, boolean noAddress, int ttl) throws IOException {
        boolean legacy = legacyType != 0;
        int cls = legacy ? 1 : 0x8001; // 0x8000: replace older cached addresses
        String name = host;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        header(out, id, 0x8400, legacy ? 1 : 0, 1, noAddress ? 0 : 1);
        if (legacy) question(out, name, legacyType);
        if (!noAddress) {
            writeName(out, name);
            out.writeShort(TYPE_A);
            out.writeShort(cls);
            out.writeInt(ttl);
            out.writeShort(4);
            out.write(address.getAddress());
        }
        // NSEC: this name only has an A record, so clients don't wait for an IPv6 answer.
        writeName(out, name);
        out.writeShort(TYPE_NSEC);
        out.writeShort(cls);
        out.writeInt(ttl);
        out.writeShort(name.length() + 2 + 3);
        writeName(out, name);
        out.write(new byte[]{0, 1, 0x40});
        return bytes.toByteArray();
    }

    private static void header(DataOutputStream out, int id, int flags, int questions, int answers,
                               int additional) throws IOException {
        for (int v : new int[]{id, flags, questions, answers, 0, additional}) out.writeShort(v);
    }

    private static void question(DataOutputStream out, String name, int type) throws IOException {
        writeName(out, name);
        out.writeShort(type);
        out.writeShort(1);
    }

    private static void writeName(DataOutputStream out, String name) throws IOException {
        for (String label : name.split("\\.")) {
            out.writeByte(label.length());
            out.write(label.getBytes(StandardCharsets.US_ASCII));
        }
        out.writeByte(0);
    }

    /** The parts of a received DNS message that are about one name. */
    private static class Message {
        int id;
        boolean response;
        int queryType;  // TYPE_A, TYPE_AAAA or TYPE_ANY when the name is asked for, otherwise 0
        byte[] address; // the address another device claims for the name, if any

        private byte[] data;
        private int length;
        private int pos;

        /** Returns null when the packet is not a valid DNS message. */
        static Message parse(DatagramPacket p, String name) {
            Message m = new Message();
            m.data = p.getData();
            m.length = p.getLength();
            try {
                m.read(name);
                return m;
            } catch (IndexOutOfBoundsException e) {
                return null;
            }
        }

        private void read(String name) {
            id = u16();
            response = (u16() & 0x8000) != 0;
            int questions = u16();
            int records = u16() + u16() + u16();
            for (int i = 0; i < questions; i++) {
                boolean ours = name().equalsIgnoreCase(name);
                int type = u16();
                int cls = u16() & 0x7fff; // the top bit only asks for a direct reply
                if (!ours || (cls != 1 && cls != 255)) continue;
                // An A or ANY question needs the address, so it goes before AAAA.
                if (type == TYPE_A || type == TYPE_ANY || (type == TYPE_AAAA && queryType == 0)) {
                    queryType = type;
                }
            }
            if (!response) return;
            for (int i = 0; i < records; i++) {
                boolean ours = name().equalsIgnoreCase(name);
                int type = u16();
                u16(); // class
                boolean expired = (u16() | u16()) == 0; // TTL 0: the name is being released
                int size = u16();
                int end = pos + size;
                if (end > length) throw new IndexOutOfBoundsException();
                if (ours && type == TYPE_A && size == 4 && !expired) {
                    address = Arrays.copyOfRange(data, pos, end);
                }
                pos = end;
            }
        }

        private int u8() {
            if (pos >= length) throw new IndexOutOfBoundsException();
            return data[pos++] & 0xff;
        }

        private int u16() {
            return u8() << 8 | u8();
        }

        private String name() {
            StringBuilder sb = new StringBuilder();
            int after = -1;
            int jumps = 0;
            int len;
            while ((len = u8()) != 0) {
                if (len >= 0xc0) { // the rest of the name is elsewhere in the message
                    int target = (len & 0x3f) << 8 | u8();
                    if (after < 0) after = pos;
                    if (++jumps > 20) throw new IndexOutOfBoundsException();
                    pos = target;
                    continue;
                }
                if (pos + len > length) throw new IndexOutOfBoundsException();
                if (sb.length() > 0) sb.append('.');
                sb.append(new String(data, pos, len, StandardCharsets.UTF_8));
                pos += len;
            }
            if (after >= 0) pos = after;
            return sb.toString();
        }
    }
}
