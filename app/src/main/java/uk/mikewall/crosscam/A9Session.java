package uk.mikewall.crosscam;

import android.net.Network;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Client for the cheap Linklemo / XCThings "smart cameras" (A9-style cube cams, Beken BK7252).
 *
 * They speak "pprpc" on TCP and UDP port 20190. Every control message is AES-256-CBC encrypted
 * with a key derived from a prekey that is the same in every camera and in the Linklemo app.
 * Video is MJPEG (640x480, about 10 fps) split into fragments, with only the start of each
 * picture encrypted, using a per-session key the camera hands out at login.
 *
 * Flow: UDP discovery (cmd 2600) returns the camera's DID and its LAN login secret, then on TCP:
 * LanAuth (2650) -> session key, Hello (106), VideoPlay (2610), answer the camera's 107
 * heartbeats and send our own 107 pings so it keeps streaming at full rate.
 *
 * Independent Java implementation of the protocol as documented by the open-source projects
 * zkiiito/A9 (PROTOCOL.md) and Yeti47/cheap-shot.
 */
public class A9Session implements Closeable {

    public interface Log {
        void log(String msg);
    }

    public interface Listener extends Log {
        void onJpeg(byte[] jpeg, int len);
    }

    /** What discovery learns about a camera. */
    public static class Device {
        public String did, ip, secret, fw;
        public int port = PORT;
        @Override public String toString() {
            return did + " at " + ip + ":" + port + (fw != null ? " (firmware " + fw + ")" : "");
        }
    }

    public static final int PORT = 20190;
    /** IP the camera gives itself when it runs its own Wi-Fi hotspot. */
    public static final String AP_IP = "192.168.9.252";
    static final String PREKEY = "A2r0i1m1a2M0a1x6toriQue";

    static final int CMD_PING = 107, CMD_HELLO = 106, CMD_DISCOVERY = 2600,
            CMD_VIDEOPLAY = 2610, CMD_LANAUTH = 2650, CMD_STATUS = 2780;
    static final long HB_CONST = -30L; // 18446744073709551586 as an unsigned varint
    static final int MEDIA_VIDEO = 4;

    private final Network net;
    private final Device dev;
    private final Listener out;

    private volatile boolean running;
    private volatile Socket sock;
    private Thread thread;

    public volatile int frames;
    public volatile long bytesIn;

    public A9Session(Network net, Device dev, Listener out) {
        this.net = net;
        this.dev = dev;
        this.out = out;
    }

    public void start() {
        running = true;
        thread = new Thread(this::runLoop, "a9-session");
        thread.start();
    }

    @Override
    public void close() {
        running = false;
        Socket s = sock;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
        if (thread != null) thread.interrupt();
    }

    // ===================================================================================
    // Discovery
    // ===================================================================================

    /** 8-byte UDP ping: "Qp" + CTRL(0x48) + len 4 + seq 1, cmd 2600, flag 0x0C, no payload. */
    static byte[] discoveryPing() {
        byte[] f = buildCtrl(1, CMD_DISCOVERY, null, 0x0C);
        byte[] p = new byte[f.length + 2];
        p[0] = 0x51; p[1] = 0x70;
        System.arraycopy(f, 0, p, 2, f.length);
        return p;
    }

    /**
     * Broadcast the discovery ping and also send it straight to each of {@code targets}.
     * Returns every camera that answered, keyed by DID.
     */
    public static List<Device> discover(Network net, List<String> targets, int waitMs, Log log) {
        Map<String, Device> found = new LinkedHashMap<>();
        byte[] ping = discoveryPing();
        byte[] json = "{\"cmd\":\"Discovery\",\"class_code\":\"IPAV\"}".getBytes(StandardCharsets.US_ASCII);
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            if (net != null) net.bindSocket(ds);
            ds.setBroadcast(true);
            ds.setSoTimeout(300);
            List<String> dests = new ArrayList<>();
            dests.add("255.255.255.255");
            for (String t : targets) if (t != null && !dests.contains(t)) dests.add(t);
            int unknown = 0;
            for (int round = 0; round < 2 && found.isEmpty(); round++) {
                for (String d : dests) {
                    try {
                        InetAddress a = InetAddress.getByName(d);
                        ds.send(new DatagramPacket(ping, ping.length, a, PORT));
                        ds.send(new DatagramPacket(json, json.length, a, PORT));
                    } catch (IOException e) {
                        if (round == 0) log.log("Discovery: can't send to " + d + " (" + e.getMessage() + ")");
                    }
                }
                long end = System.currentTimeMillis() + waitMs;
                byte[] buf = new byte[4096];
                while (System.currentTimeMillis() < end) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    try {
                        ds.receive(p);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }
                    byte[] data = new byte[p.getLength()];
                    System.arraycopy(p.getData(), p.getOffset(), data, 0, data.length);
                    Device dev = parseDiscoveryReply(data);
                    String src = p.getAddress().getHostAddress();
                    if (dev != null) {
                        dev.ip = src; // the reply's source address is the one to connect to
                        if (!found.containsKey(dev.did)) log.log("Found camera " + dev);
                        found.put(dev.did, dev);
                    } else if (unknown++ < 4) {
                        log.log("Discovery: other reply from " + src + " (" + data.length + " bytes): " + hex(data, 24));
                    }
                }
            }
        } catch (IOException e) {
            log.log("Discovery failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (ds != null) ds.close();
        }
        return new ArrayList<>(found.values());
    }

    static Device parseDiscoveryReply(byte[] d) {
        try {
            if (d.length < 6 || (d[0] & 0xFF) != 0x51 || (d[1] & 0xFF) != 0x70 || ((d[2] & 0xFF) >> 4) != 4) return null;
            int[] pos = {3};
            int len = (int) readVarint(d, pos);
            if (pos[0] + len > d.length) return null;
            byte[] body = new byte[len];
            System.arraycopy(d, pos[0], body, 0, len);
            Ctrl c = parseCtrl(body);
            byte[] pt = ctrlDecrypt(c.cmd, c.seq, c.rpc, c.payload);
            if (pt == null) return null;
            Map<Integer, List<Object>> f = pbParse(pt);
            Device dev = new Device();
            dev.did = pbString(f, 1);
            dev.ip = pbString(f, 2);
            Object port = pbFirst(f, 4);
            if (port instanceof Long) dev.port = (int) (long) (Long) port;
            dev.fw = pbString(f, 5);
            dev.secret = pbString(f, 8);
            return dev.did != null && !dev.did.isEmpty() ? dev : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ===================================================================================
    // Session
    // ===================================================================================

    private void runLoop() {
        int attempt = 0;
        while (running) {
            attempt++;
            try {
                runSession();
            } catch (Exception e) {
                if (!running) break;
                out.log("Smart cam: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                Socket s = sock;
                sock = null;
                if (s != null) try { s.close(); } catch (IOException ignored) { }
            }
            if (!running) break;
            if (attempt >= 20) {
                out.log("Smart cam: giving up after " + attempt + " tries. Tap Smart cam to try again.");
                break;
            }
            // The camera only allows one session and needs a few seconds before the next one.
            out.log("Reconnecting in 4s...");
            try { Thread.sleep(4000); } catch (InterruptedException e) { break; }
        }
    }

    private int seq;
    private byte[] sessionKey;
    private final FrameBuf rx = new FrameBuf();
    private InputStream in;
    private OutputStream os;
    private long lastMedia;
    private long lastAvSeq;
    private int nextFragIdx;
    private long curAvSeq = -1;
    private final ByteArrayOutputStream curFrame = new ByteArrayOutputStream();
    private long metaAvSeq, metaTT, metaCh, metaEnc;
    private boolean haveMeta;
    private boolean statusLogged;
    private int ctrlLogged;
    private int badFrames;

    private void runSession() throws Exception {
        seq = 0;
        sessionKey = null;
        rx.clear();
        curAvSeq = -1;
        haveMeta = false;
        frames = 0;
        badFrames = 0;

        Socket s = new Socket();
        if (net != null) net.bindSocket(s);
        s.setTcpNoDelay(true);
        out.log("Connecting to " + dev.ip + ":" + dev.port + " ...");
        s.connect(new InetSocketAddress(dev.ip, dev.port), 5000);
        sock = s;
        s.setSoTimeout(200);
        in = s.getInputStream();
        os = s.getOutputStream();

        // 1. Log in
        ByteArrayOutputStream auth = new ByteArrayOutputStream();
        pbBytes(auth, 2, dev.did.getBytes(StandardCharsets.UTF_8));
        pbBytes(auth, 3, dev.secret.getBytes(StandardCharsets.UTF_8));
        send(nextSeq(), CMD_LANAUTH, auth.toByteArray(), 0x0C);

        long deadline = System.currentTimeMillis() + 6000;
        while (sessionKey == null && running) {
            if (System.currentTimeMillis() > deadline)
                throw new IOException("no login reply (is the Linklemo app still open on another phone?)");
            pump(200);
        }
        if (!running) return;
        out.log("Logged in to camera. Starting video...");

        // 2. Hello / setup, as the Linklemo app does, then start video
        send(nextSeq(), CMD_HELLO, pbVarint(1, 1), 0x0C);
        pump(300);
        send(nextSeq(), 2653, null, 0x0C);
        pump(150);
        send(nextSeq(), 2645, null, 0x0C);
        pump(150);
        send(nextSeq(), CMD_VIDEOPLAY, null, 0x0C);

        lastMedia = System.currentTimeMillis();
        long started = lastMedia;
        long lastPing = 0;
        boolean retriedPlay = false;
        while (running) {
            long now = System.currentTimeMillis();
            if (now - lastPing >= 400) {
                // Our own keepalive. Field 4 acks the frames received; without it the camera
                // drops to about 1 picture a second after ~40s.
                ByteArrayOutputStream p = new ByteArrayOutputStream();
                writeVarintField(p, 1, now);
                writeVarintField(p, 4, lastAvSeq);
                send(nextSeq(), CMD_PING, p.toByteArray(), 0x0C);
                lastPing = now;
            }
            pump(200);
            now = System.currentTimeMillis();
            if (frames == 0 && !retriedPlay && now - started > 3000) {
                // Some firmware wants a QoS value with VideoPlay (cheap-shot sends {2: 30}).
                out.log("No video yet, asking again...");
                send(nextSeq(), CMD_VIDEOPLAY, pbVarint(2, 30), 0x0C);
                retriedPlay = true;
            }
            if (now - lastMedia > 6000) {
                throw new IOException(frames == 0 ? "logged in but the camera sent no video"
                        : "video stopped");
            }
        }
    }

    private int nextSeq() { return ++seq; }

    private synchronized void send(long seqNo, int cmd, byte[] plain, int flag) throws IOException {
        OutputStream o = os;
        if (o == null) throw new IOException("not connected");
        o.write(buildCtrl(seqNo, cmd, plain, flag));
        o.flush();
    }

    /** Read and handle whatever arrives within {@code ms}. */
    private void pump(long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        byte[] buf = new byte[65536];
        do {
            int n;
            try {
                n = in.read(buf);
            } catch (SocketTimeoutException e) {
                n = 0;
            }
            if (n < 0) throw new IOException("camera closed the connection");
            if (n > 0) {
                bytesIn += n;
                rx.append(buf, n);
                Frame f;
                while ((f = rx.next()) != null) handle(f);
            }
        } while (System.currentTimeMillis() < end && running);
    }

    private void handle(Frame f) throws Exception {
        if (f.type == 4) {
            Ctrl c = parseCtrl(f.body);
            if (c.cmd == CMD_LANAUTH && c.rpc == 1) {
                byte[] pt = ctrlDecrypt(c.cmd, c.seq, c.rpc, c.payload);
                Object k = pt == null ? null : pbFirst(pbParse(pt), 1);
                if (k instanceof byte[] && ((byte[]) k).length > 0) {
                    sessionKey = (byte[]) k;
                } else {
                    throw new IOException("camera refused the login (code " + c.code + ")");
                }
                return;
            }
            if (c.rpc == 0 && c.cmd == CMD_PING) {
                byte[] pt = ctrlDecrypt(c.cmd, c.seq, c.rpc, c.payload);
                Object echo = pt == null ? null : pbFirst(pbParse(pt), 1);
                ByteArrayOutputStream p = new ByteArrayOutputStream();
                writeVarintField(p, 1, echo instanceof Long ? (Long) echo : 0);
                writeVarintField(p, 2, HB_CONST);
                writeVarintField(p, 3, System.currentTimeMillis());
                send(c.seq, CMD_PING, p.toByteArray(), 0x0D);
                return;
            }
            if (c.rpc == 0 && c.cmd == CMD_HELLO) {
                send(c.seq, CMD_HELLO, pbVarint(1, 1), 0x0D);
                return;
            }
            if (c.cmd == CMD_STATUS && !statusLogged) {
                byte[] pt = ctrlDecrypt(c.cmd, c.seq, c.rpc, c.payload);
                String st = pt == null ? null : describeStatus(pt);
                if (st != null) { out.log(st); statusLogged = true; }
                return;
            }
            if (c.cmd != CMD_PING && c.cmd != CMD_HELLO && ctrlLogged < 12) {
                ctrlLogged++;
                out.log("Camera: cmd " + c.cmd + (c.rpc == 1 ? " reply" : " request")
                        + (c.rpc == 1 && c.code != 0 ? " code " + c.code : ""));
            }
        } else if (f.type == 6) {
            lastMedia = System.currentTimeMillis();
            onMedia(f.body);
        }
    }

    // ---------------- video ----------------

    private void onMedia(byte[] b) {
        if (b.length < 8) return;
        int mediaType = b[0] & 0x7F;
        if (mediaType != MEDIA_VIDEO) return; // 21 = audio
        int[] pos = {2};
        long ch = readVarint(b, pos);
        long avSeq = readVarint(b, pos);
        long tt = readVarint(b, pos);
        long enc = readVarint(b, pos);
        if (pos[0] + 3 > b.length) return;
        int idx = b[pos[0] + 1] & 0xFF; // fragment header: 01 <index> 00, index 0xFF = last
        int dataStart = pos[0] + 3;

        if (idx == 1 || avSeq != curAvSeq) {
            // A new picture starts (or we joined part way through one)
            curFrame.reset();
            haveMeta = false;
            curAvSeq = avSeq;
            nextFragIdx = 1;
            if (idx != 1) { curAvSeq = -1; return; }
        }
        if (idx != 0xFF && idx != nextFragIdx) { curAvSeq = -1; badFrames++; return; }
        curFrame.write(b, dataStart, b.length - dataStart);
        if (enc > 0 && !haveMeta) {
            haveMeta = true;
            metaAvSeq = avSeq; metaTT = tt; metaCh = ch; metaEnc = enc;
        }
        if (curFrame.size() > 4 * 1024 * 1024) { curAvSeq = -1; return; }
        if (idx != 0xFF) { nextFragIdx++; return; }

        // Last fragment: decrypt the encrypted head and hand the JPEG on
        curAvSeq = -1;
        lastAvSeq = avSeq;
        byte[] jpeg = finishFrame(curFrame.toByteArray(), haveMeta, sessionKey,
                metaAvSeq, metaTT, metaCh, metaEnc);
        if (jpeg == null) {
            if (++badFrames <= 3) out.log("Dropped a broken picture");
            return;
        }
        frames++;
        if (frames == 1) out.log("Video is coming in (" + jpeg.length / 1024 + " KB per picture)");
        out.onJpeg(jpeg, jpeg.length);
    }

    static byte[] finishFrame(byte[] all, boolean haveMeta, byte[] sessionKey,
                              long avSeq, long tt, long ch, long enc) {
        if (!haveMeta || sessionKey == null) return null;
        try {
            int n = (int) Math.min(enc - enc % 16, all.length - all.length % 16);
            if (n <= 0) return null;
            byte[] key = md5Hex(new String(sessionKey, StandardCharsets.ISO_8859_1)
                    + ",AVSeq:" + avSeq + "-TT:" + tt + "-AVChannel:" + ch);
            Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new IvParameterSpec(key, 16, 16));
            byte[] head = c.doFinal(all, 0, n);
            System.arraycopy(head, 0, all, 0, n);
            int soi = indexOf(all, 0xFF, 0xD8, 0);
            int eoi = lastIndexOf(all, 0xFF, 0xD9);
            if (soi < 0 || eoi < soi) return null;
            byte[] jpeg = new byte[eoi + 2 - soi];
            System.arraycopy(all, soi, jpeg, 0, jpeg.length);
            return jpeg;
        } catch (Exception e) {
            return null;
        }
    }

    static String describeStatus(byte[] pt) {
        Object inner = pbFirst(pbParse(pt), 1);
        if (!(inner instanceof byte[])) return null;
        Object nested = pbFirst(pbParse((byte[]) inner), 4);
        if (!(nested instanceof byte[])) return null;
        Map<Integer, List<Object>> nf = pbParse((byte[]) nested);
        StringBuilder sb = new StringBuilder("Camera status:");
        Object flags = pbFirst(nf, 2);
        if (flags instanceof byte[] && ((byte[]) flags).length >= 2)
            sb.append(" battery ").append(((byte[]) flags)[1] & 0xFF).append('%');
        List<Object> info = nf.get(4);
        if (info != null) for (Object o : info)
            if (o instanceof byte[]) sb.append(' ').append(new String((byte[]) o, StandardCharsets.UTF_8));
        return sb.toString();
    }

    // ===================================================================================
    // Wire format
    // ===================================================================================

    static class Frame { int type, flag; byte[] body; }

    /** Collects TCP bytes and cuts them into pprpc frames: ctrl byte, varint length, body. */
    static class FrameBuf {
        private byte[] b = new byte[1 << 16];
        private int len;

        void clear() { len = 0; }

        void append(byte[] src, int n) {
            if (len + n > b.length) {
                if (len + n > 16 * 1024 * 1024) { len = 0; return; } // lost sync; start again
                byte[] nb = new byte[Math.max(b.length * 2, len + n)];
                System.arraycopy(b, 0, nb, 0, len);
                b = nb;
            }
            System.arraycopy(src, 0, b, len, n);
            len += n;
        }

        Frame next() {
            int start = 0;
            try {
                while (start < len) {
                    int ctrl = b[start] & 0xFF;
                    int type = ctrl >> 4;
                    if (type < 2 || type > 8) { start++; continue; } // resync
                    int[] pos = {start + 1};
                    long remain;
                    try {
                        remain = readVarint(b, pos, len);
                    } catch (IndexOutOfBoundsException e) {
                        return null; // length not all here yet
                    }
                    if (remain > 8 * 1024 * 1024) { start++; continue; }
                    if (pos[0] + remain > len) return null; // body not all here yet
                    Frame f = new Frame();
                    f.type = type;
                    f.flag = ctrl & 0x0F;
                    f.body = new byte[(int) remain];
                    System.arraycopy(b, pos[0], f.body, 0, (int) remain);
                    start = pos[0] + (int) remain;
                    return f;
                }
                return null;
            } finally {
                if (start > 0) {
                    System.arraycopy(b, start, b, 0, len - start);
                    len -= start;
                }
            }
        }
    }

    static class Ctrl { long seq, code; int cmd, flag, rpc; byte[] payload; }

    static Ctrl parseCtrl(byte[] body) {
        Ctrl c = new Ctrl();
        int[] pos = {0};
        c.seq = readVarint(body, pos);
        c.cmd = (int) readVarint(body, pos);
        c.flag = body[pos[0]++] & 0xFF;
        c.rpc = c.flag & 3;
        if (c.rpc == 1) c.code = readVarint(body, pos);
        c.payload = new byte[body.length - pos[0]];
        System.arraycopy(body, pos[0], c.payload, 0, c.payload.length);
        return c;
    }

    static byte[] buildCtrl(long seq, int cmd, byte[] plain, int flag) {
        int rpc = flag & 3;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeVarint(body, seq);
        writeVarint(body, cmd);
        body.write(flag);
        if (rpc == 1) writeVarint(body, 0); // replies carry a result code, 0 = OK
        byte[] enc = ctrlEncrypt(cmd, seq, rpc, plain);
        body.write(enc, 0, enc.length);
        byte[] bb = body.toByteArray();
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x48);
        writeVarint(f, bb.length);
        f.write(bb, 0, bb.length);
        return f.toByteArray();
    }

    static byte[] ctrlKey(long cmd, long seq, int rpc) {
        return md5Hex(PREKEY + ",ID:" + cmd + "-SEQ:" + seq + "-RPC:" + rpc);
    }

    static byte[] ctrlEncrypt(int cmd, long seq, int rpc, byte[] plain) {
        if (plain == null || plain.length == 0) return new byte[0];
        try {
            byte[] key = ctrlKey(cmd, seq, rpc);
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key, 0, 16));
            return c.doFinal(plain);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] ctrlDecrypt(int cmd, long seq, int rpc, byte[] ct) {
        if (ct == null || ct.length == 0 || ct.length % 16 != 0) return null;
        try {
            byte[] key = ctrlKey(cmd, seq, rpc);
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key, 0, 16));
            return c.doFinal(ct);
        } catch (Exception e) {
            return null;
        }
    }

    /** MD5 as 32 lower-case hex characters, used as the raw 32-byte AES-256 key. */
    static byte[] md5Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.ISO_8859_1));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x & 0xFF));
            return sb.toString().getBytes(StandardCharsets.US_ASCII);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------- varint / protobuf ----------------

    static void writeVarint(ByteArrayOutputStream o, long v) {
        while (true) {
            if ((v & ~0x7FL) == 0) { o.write((int) v); return; }
            o.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
    }

    static long readVarint(byte[] b, int[] pos) { return readVarint(b, pos, b.length); }

    static long readVarint(byte[] b, int[] pos, int limit) {
        long v = 0;
        int shift = 0;
        while (true) {
            if (pos[0] >= limit) throw new IndexOutOfBoundsException("truncated varint");
            int x = b[pos[0]++] & 0xFF;
            v |= (long) (x & 0x7F) << shift;
            if ((x & 0x80) == 0) return v;
            shift += 7;
            if (shift > 63) throw new IllegalArgumentException("bad varint");
        }
    }

    static void writeVarintField(ByteArrayOutputStream o, int field, long v) {
        writeVarint(o, (long) field << 3);
        writeVarint(o, v);
    }

    static byte[] pbVarint(int field, long v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeVarintField(o, field, v);
        return o.toByteArray();
    }

    static void pbBytes(ByteArrayOutputStream o, int field, byte[] data) {
        writeVarint(o, ((long) field << 3) | 2);
        writeVarint(o, data.length);
        o.write(data, 0, data.length);
    }

    /** Lenient protobuf parser: field number -> values (Long or byte[]). */
    static Map<Integer, List<Object>> pbParse(byte[] b) {
        Map<Integer, List<Object>> out = new LinkedHashMap<>();
        int[] pos = {0};
        try {
            while (pos[0] < b.length) {
                long tag = readVarint(b, pos);
                int field = (int) (tag >>> 3), wt = (int) (tag & 7);
                Object v;
                if (wt == 0) {
                    v = readVarint(b, pos);
                } else if (wt == 2) {
                    int ln = (int) readVarint(b, pos);
                    if (ln < 0 || pos[0] + ln > b.length) break;
                    byte[] x = new byte[ln];
                    System.arraycopy(b, pos[0], x, 0, ln);
                    pos[0] += ln;
                    v = x;
                } else if (wt == 5) {
                    if (pos[0] + 4 > b.length) break;
                    pos[0] += 4; continue;
                } else if (wt == 1) {
                    if (pos[0] + 8 > b.length) break;
                    pos[0] += 8; continue;
                } else break;
                List<Object> l = out.get(field);
                if (l == null) { l = new ArrayList<>(); out.put(field, l); }
                l.add(v);
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    static Object pbFirst(Map<Integer, List<Object>> f, int field) {
        List<Object> l = f.get(field);
        return l == null || l.isEmpty() ? null : l.get(0);
    }

    static String pbString(Map<Integer, List<Object>> f, int field) {
        Object o = pbFirst(f, field);
        return o instanceof byte[] ? new String((byte[]) o, StandardCharsets.UTF_8) : null;
    }

    // ---------------- helpers ----------------

    static int indexOf(byte[] b, int x, int y, int from) {
        for (int i = from; i + 1 < b.length; i++)
            if ((b[i] & 0xFF) == x && (b[i + 1] & 0xFF) == y) return i;
        return -1;
    }

    static int lastIndexOf(byte[] b, int x, int y) {
        for (int i = b.length - 2; i >= 0; i--)
            if ((b[i] & 0xFF) == x && (b[i + 1] & 0xFF) == y) return i;
        return -1;
    }

    static String hex(byte[] b, int max) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(b.length, max); i++) sb.append(String.format("%02x ", b[i] & 0xFF));
        if (b.length > max) sb.append("...");
        return sb.toString().trim();
    }
}
