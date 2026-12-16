package app.photopocketguide;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.net.SocketFactory;

/**
 * Minimal PTP/IP client (ISO 15740 over TCP port 15740), as spoken by the Nikon WU-1a
 * and by Nikon cameras with built-in Wi-Fi. Pure Java, no Android classes, so it can be
 * tested on a PC against a fake camera.
 */
public class PtpIpClient implements AutoCloseable {

    public static final int PORT = 15740;

    // PTP/IP packet types
    static final int INIT_COMMAND_REQUEST = 1, INIT_COMMAND_ACK = 2, INIT_EVENT_REQUEST = 3,
            INIT_EVENT_ACK = 4, INIT_FAIL = 5, OPERATION_REQUEST = 6, OPERATION_RESPONSE = 7,
            EVENT = 8, START_DATA = 9, DATA = 10, CANCEL = 11, END_DATA = 12,
            PROBE_REQUEST = 13, PROBE_RESPONSE = 14;

    // PTP operations
    static final int OP_GET_DEVICE_INFO = 0x1001, OP_OPEN_SESSION = 0x1002, OP_CLOSE_SESSION = 0x1003,
            OP_GET_PROP_DESC = 0x1014, OP_GET_PROP_VALUE = 0x1015, OP_SET_PROP_VALUE = 0x1016;

    public static final int RC_OK = 0x2001, RC_DEVICE_BUSY = 0x2019, RC_SESSION_ALREADY_OPEN = 0x201E;

    /** Thrown when the camera answers with a response code other than OK. */
    public static class PtpException extends IOException {
        public final int code;
        PtpException(int code, String what) {
            super(what + ": " + describe(code));
            this.code = code;
        }
    }

    public static String describe(int code) {
        switch (code) {
            case 0x2001: return "OK";
            case 0x2002: return "general error";
            case 0x2005: return "not supported by this camera";
            case 0x2006: return "parameter not supported";
            case 0x200A: return "not supported by this camera";
            case 0x200F: return "camera refused (check the mode dial and lens)";
            case 0x2019: return "camera busy";
            case 0x201B: return "invalid parameter";
            case 0x201C: return "value not allowed";
            case 0x201D: return "value not allowed in this mode";
            case 0x201E: return "session already open";
            case 0xA002: return "not allowed in this mode";
            case 0xA004: return "the camera isn't ready for that yet";
            default: return String.format("error 0x%04X", code);
        }
    }

    /** A device property description (GetDevicePropDesc). */
    public static class PropDesc {
        public int code, dataType;
        public boolean writable;
        public long current;
        public int form; // 0 none, 1 range, 2 enum
        public long min, max, step;
        public final List<Long> values = new ArrayList<>();
    }

    private final SocketFactory factory;
    private final String host;
    private final int timeoutMs;
    private Socket cmd, evt;
    private InputStream cmdIn;
    private OutputStream cmdOut;
    private Thread eventThread;
    private int tid = 0;
    private boolean sessionOpen;
    private long sessionOpenedAt;
    public String cameraName = "";
    /** Property codes the camera says it supports; empty if it didn't say. */
    public final java.util.Set<Integer> supportedProps = new java.util.HashSet<>();

    /** Operation codes the camera says it supports; empty if it didn't say. */
    public final java.util.Set<Integer> supportedOps = new java.util.HashSet<>();

    public boolean supportsOp(int op) {
        return supportedOps.isEmpty() || supportedOps.contains(op);
    }

    public boolean supports(int prop) {
        return supportedProps.isEmpty() || supportedProps.contains(prop);
    }

    /** Reads the PTP DeviceInfo dataset: model name and supported properties. */
    void parseDeviceInfo(byte[] d) {
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        b.getShort(); b.getInt(); b.getShort();      // standard version, vendor id, vendor version
        readPtpString(b);                              // vendor extension description
        b.getShort();                                  // functional mode
        int ops = b.getInt();                          // operations
        for (int i = 0; i < ops; i++) supportedOps.add(b.getShort() & 0xFFFF);
        skipU16Array(b);                               // events
        int n = b.getInt();                            // device properties
        for (int i = 0; i < n; i++) supportedProps.add(b.getShort() & 0xFFFF);
        skipU16Array(b);                               // capture formats
        skipU16Array(b);                               // image formats
        readPtpString(b);                              // manufacturer
        String model = readPtpString(b).trim();
        if (!model.isEmpty()) cameraName = model;
    }

    static void skipU16Array(ByteBuffer b) {
        int n = b.getInt();
        b.position(b.position() + 2 * n);
    }

    static String readPtpString(ByteBuffer b) {
        int n = b.get() & 0xFF;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            char c = b.getChar();
            if (c != 0) sb.append(c);
        }
        return sb.toString();
    }

    public PtpIpClient(SocketFactory factory, String host, int timeoutMs) {
        this.factory = factory == null ? SocketFactory.getDefault() : factory;
        this.host = host;
        this.timeoutMs = timeoutMs;
    }

    // ---------- connection ----------

    /** Connects both channels and opens a PTP session. */
    public void connect(UUID guid, String friendlyName) throws IOException {
        cmd = factory.createSocket();
        cmd.connect(new InetSocketAddress(host, PORT), timeoutMs);
        cmd.setSoTimeout(timeoutMs);
        cmd.setTcpNoDelay(true);
        cmdIn = cmd.getInputStream();
        cmdOut = cmd.getOutputStream();

        ByteBuffer b = le(16 + 2 * (friendlyName.length() + 1) + 4);
        b.putLong(guid.getMostSignificantBits()).putLong(guid.getLeastSignificantBits());
        b.put(friendlyName.getBytes(StandardCharsets.UTF_16LE)).putShort((short) 0);
        b.putInt(0x00010000);
        writePacket(cmdOut, INIT_COMMAND_REQUEST, b.array());

        Packet ack = readPacket(cmdIn);
        if (ack.type == INIT_FAIL) throw new IOException("camera refused the connection (try again, or accept it on the camera)");
        if (ack.type != INIT_COMMAND_ACK) throw new IOException("unexpected reply " + ack.type);
        ByteBuffer a = ByteBuffer.wrap(ack.payload).order(ByteOrder.LITTLE_ENDIAN);
        int conn = a.getInt();
        a.position(a.position() + 16);
        cameraName = readUtf16z(a);

        evt = factory.createSocket();
        evt.connect(new InetSocketAddress(host, PORT), timeoutMs);
        evt.setSoTimeout(timeoutMs);
        OutputStream evtOut = evt.getOutputStream();
        writePacket(evtOut, INIT_EVENT_REQUEST, le(4).putInt(conn).array());
        Packet eack = readPacket(evt.getInputStream());
        if (eack.type != INIT_EVENT_ACK) throw new IOException("camera refused the event channel");

        // Nikon bodies stall the session unless a probe goes out on the event channel first
        // (found by the airnef project; Nikon's own app does the same).
        writePacket(evtOut, PROBE_REQUEST, new byte[0]);
        for (int i = 0; i < 4; i++) {
            Packet pr = readPacket(evt.getInputStream());
            if (pr.type == PROBE_RESPONSE) break;
            if (pr.type == PROBE_REQUEST) writePacket(evtOut, PROBE_RESPONSE, new byte[0]);
        }
        evt.setSoTimeout(0);
        startEventReader();

        // Nikon's app asks for the device info before opening the session. It also tells us
        // the model (D7100, D5300, ...) and which settings this body supports.
        try {
            parseDeviceInfo(transaction(OP_GET_DEVICE_INFO, null).data);
        } catch (PtpException ignored) {
        } catch (RuntimeException ignored) { // malformed info: carry on without it
        }

        // Use the session id the camera gave us; some Nikons only accept 1.
        int sessionId = conn != 0 ? conn : 1;
        while (true) {
            try {
                transaction(OP_OPEN_SESSION, null, sessionId);
                break;
            } catch (PtpException e) {
                if (e.code == RC_SESSION_ALREADY_OPEN) break;
                if (sessionId == 1) throw e;
                sessionId = 1;
            }
        }
        sessionOpen = true;
        sessionOpenedAt = System.currentTimeMillis();
    }

    /** Drains the event channel and answers keep-alive probes. */
    private void startEventReader() {
        final Socket s = evt;
        eventThread = new Thread(() -> {
            try {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                while (!s.isClosed()) {
                    Packet p = readPacket(in);
                    if (p.type == PROBE_REQUEST) {
                        synchronized (out) { writePacket(out, PROBE_RESPONSE, new byte[0]); }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "ptpip-events");
        eventThread.setDaemon(true);
        eventThread.start();
    }

    /** Hard stop from another thread: closes the sockets without talking to the camera. */
    public void abort() {
        broken = true;
        try { if (evt != null) evt.close(); } catch (IOException ignored) { }
        try { if (cmd != null) cmd.close(); } catch (IOException ignored) { }
    }

    @Override
    public void close() {
        if (sessionOpen && !broken) {
            // Nikon bodies won't accept the next connection if a session ends within 1 s of starting.
            long wait = 1000 - (System.currentTimeMillis() - sessionOpenedAt);
            if (wait > 0) try { Thread.sleep(wait); } catch (InterruptedException ignored) { }
            try { transaction(OP_CLOSE_SESSION, null); } catch (IOException ignored) { }
            sessionOpen = false;
        }
        try { if (evt != null) evt.close(); } catch (IOException ignored) { }
        try { if (cmd != null) cmd.close(); } catch (IOException ignored) { }
    }

    // ---------- properties ----------

    public PropDesc getPropDesc(int prop) throws IOException {
        byte[] d = transaction(OP_GET_PROP_DESC, null, prop).data;
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        PropDesc p = new PropDesc();
        p.code = b.getShort() & 0xFFFF;
        p.dataType = b.getShort() & 0xFFFF;
        p.writable = b.get() == 1;
        readValue(b, p.dataType); // factory default
        p.current = readValue(b, p.dataType);
        p.form = b.hasRemaining() ? b.get() & 0xFF : 0;
        if (p.form == 1) {
            p.min = readValue(b, p.dataType);
            p.max = readValue(b, p.dataType);
            p.step = readValue(b, p.dataType);
        } else if (p.form == 2) {
            int n = b.getShort() & 0xFFFF;
            for (int i = 0; i < n; i++) p.values.add(readValue(b, p.dataType));
        }
        return p;
    }

    public void setPropValue(int prop, int dataType, long value) throws IOException {
        int size = typeSize(dataType);
        ByteBuffer b = le(size);
        writeValue(b, dataType, value);
        // The camera often says "busy" for a moment after a change; retry briefly.
        for (int attempt = 0; ; attempt++) {
            try {
                transaction(OP_SET_PROP_VALUE, b.array(), prop);
                return;
            } catch (PtpException e) {
                if (e.code != RC_DEVICE_BUSY || attempt >= 10) throw e;
                try { Thread.sleep(150); } catch (InterruptedException ie) { throw new IOException(ie); }
            }
        }
    }

    // ---------- live view (Nikon) ----------

    static final int OP_NIKON_DEVICE_READY = 0x90C8, OP_NIKON_START_LIVE_VIEW = 0x9201,
            OP_NIKON_END_LIVE_VIEW = 0x9202, OP_NIKON_GET_LIVE_VIEW_IMG = 0x9203,
            RC_NIKON_NOT_LIVE_VIEW = 0xA00B, PROP_NIKON_LV_PROHIBIT = 0xD1A4;

    /** Why the camera won't start live view, or null if it can. */
    public String liveViewProhibited() throws IOException {
        if (!supports(PROP_NIKON_LV_PROHIBIT)) return null;
        long c;
        try {
            c = getPropDesc(PROP_NIKON_LV_PROHIBIT).current;
        } catch (PtpException e) {
            return null;
        }
        if (c == 0) return null;
        if ((c & (1L << 31)) != 0) return "turn the mode dial to P, S, A or M";
        if ((c & (1 << 8)) != 0) return "the battery is too low";
        if ((c & (1 << 17)) != 0) return "the camera is too hot";
        if ((c & (1 << 5)) != 0) return "set the lens aperture ring to its smallest aperture (orange mark)";
        if ((c & (1 << 15)) != 0) return "the camera is still taking a photo";
        if ((c & (1 << 21)) != 0) return "the shutter is set to Bulb";
        if ((c & ((1 << 20) | (1 << 19) | (1 << 18) | (1 << 14))) != 0) return "check the memory card";
        if ((c & (1 << 4)) != 0) return "let go of the shutter button";
        if ((c & (1 << 24)) != 0) return null; // lens retracting: try anyway
        return String.format("camera says no (code 0x%08X)", c);
    }

    /** Waits until the camera stops saying "busy" (up to about 2 s). */
    void waitReady() throws IOException {
        waitReady(2000);
    }

    /** Waits until the camera stops saying "busy", up to about ms milliseconds. */
    void waitReady(int ms) throws IOException {
        for (int i = 0; i < ms / 50; i++) {
            try {
                transaction(OP_NIKON_DEVICE_READY, null);
                return;
            } catch (PtpException e) {
                if (e.code != RC_DEVICE_BUSY) return;
            }
            try { Thread.sleep(50); } catch (InterruptedException ie) { throw new IOException(ie); }
        }
    }

    /** Keep-alive: a cheap "are you ready?" so the camera and the Wi-Fi link don't go idle. */
    public void ping() throws IOException {
        try { transaction(OP_NIKON_DEVICE_READY, null); } catch (PtpException e) { /* busy or not supported: still alive */ }
    }

    public void startLiveView() throws IOException {
        try {
            transaction(OP_NIKON_START_LIVE_VIEW, null);
        } catch (PtpException e) {
            if (e.code != RC_DEVICE_BUSY) throw e;
        }
        waitReady();
    }

    public void endLiveView() {
        try { transaction(OP_NIKON_END_LIVE_VIEW, null); } catch (IOException ignored) { }
    }

    static final int OP_NIKON_AF_DRIVE = 0x90C1, OP_NIKON_CHANGE_AF_AREA = 0x9205;
    /** Sensor-area size reported in the live view header (Nikon "whole size"); 6000 x 4000 until read. */
    volatile int lvWholeW = 6000, lvWholeH = 4000;

    /** Reads the "whole size" from a live view header: big-endian u16 pairs; tries the usual offsets. */
    void readLiveHeader(byte[] d, int jpegStart) {
        for (int off : new int[]{4, 12}) {
            if (off + 4 > jpegStart) continue;
            int w = ((d[off] & 0xFF) << 8) | (d[off + 1] & 0xFF), h = ((d[off + 2] & 0xFF) << 8) | (d[off + 3] & 0xFF);
            if (w >= 2000 && w <= 9000 && h >= 1300 && h <= 7000 && w > h) { lvWholeW = w; lvWholeH = h; return; }
        }
    }

    /**
     * Live view tap-to-focus: moves the focus point to (fx, fy) (0..1 across the picture) and focuses there.
     * Returns null when focused, or a reason.
     */
    public String focusAt(double fx, double fy) throws IOException {
        int x = (int) Math.round(Math.max(0, Math.min(1, fx)) * lvWholeW), y = (int) Math.round(Math.max(0, Math.min(1, fy)) * lvWholeH);
        try {
            transaction(OP_NIKON_CHANGE_AF_AREA, null, x, y);
        } catch (PtpException e) {
            if (e.code != 0x2005 && e.code != RC_DEVICE_BUSY) return describe(e.code); // not supported: just focus where the point is
        }
        try { cmd.setSoTimeout(Math.max(timeoutMs, 12000)); } catch (IOException ignored) { }
        try {
            for (int attempt = 0; ; attempt++) {
                try {
                    transaction(OP_NIKON_AF_DRIVE, null);
                    break;
                } catch (PtpException e) {
                    if (e.code == RC_DEVICE_BUSY && attempt < 15) { sleep(150); continue; }
                    if (e.code == 0xA002) return "the camera couldn't focus there";
                    if (e.code == 0x2019) return "the camera is busy";
                    return e.code == 0xA00C || e.code == 0x200F ? "switch the lens and camera to AF (not MF)" : describe(e.code);
                }
            }
            // DeviceReady stays busy while the lens moves, then answers OK or "out of focus".
            for (int i = 0; i < 80; i++) {
                try {
                    transaction(OP_NIKON_DEVICE_READY, null);
                    return null;
                } catch (PtpException e) {
                    if (e.code == RC_DEVICE_BUSY) { sleep(100); continue; }
                    if (e.code == 0xA002) return "the camera couldn't focus there";
                    return null;
                }
            }
            return null;
        } finally {
            if (!broken) try { cmd.setSoTimeout(timeoutMs); } catch (IOException ignored) { }
        }
    }

    static void sleep(long ms) throws IOException {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { throw new IOException(ie); }
    }

    /** One live view frame as JPEG, or null if the camera wasn't ready this time. */
    public byte[] liveViewFrame() throws IOException {
        byte[] d;
        try {
            d = transaction(OP_NIKON_GET_LIVE_VIEW_IMG, null).data;
        } catch (PtpException e) {
            if (e.code == RC_DEVICE_BUSY) return null;
            if (e.code == RC_NIKON_NOT_LIVE_VIEW) { // the camera dropped out of live view: restart it
                startLiveView();
                return null;
            }
            throw e;
        }
        for (int i = 0; i + 1 < d.length && i < 4096; i++) { // skip Nikon's header to the JPEG start
            if ((d[i] & 0xFF) == 0xFF && (d[i + 1] & 0xFF) == 0xD8) {
                if (i >= 16) readLiveHeader(d, i);
                return java.util.Arrays.copyOfRange(d, i, d.length);
            }
        }
        return null;
    }

    // ---------- taking a photo ----------

    static final int OP_INITIATE_CAPTURE = 0x100E, OP_NIKON_CAPTURE_REC_IN_MEDIA = 0x9207,
            RC_NIKON_OUT_OF_FOCUS = 0xA002;

    /**
     * Fires the shutter and saves to the memory card, focusing first if autofocus is on.
     * Returns null when done, or a reason the camera gave.
     */
    public String capture() throws IOException {
        // Focusing in dim light can take a while: give the camera longer to answer than usual.
        try { cmd.setSoTimeout(Math.max(timeoutMs, 15000)); } catch (IOException ignored) { }
        try {
            for (int attempt = 0; ; attempt++) {
                try {
                    boolean done = false;
                    if (supportsOp(OP_NIKON_CAPTURE_REC_IN_MEDIA)) {
                        try {
                            // Nikon's "capture to card" (0xFFFFFFFE = autofocus first, 0 = save to the card).
                            transaction(OP_NIKON_CAPTURE_REC_IN_MEDIA, null, 0xFFFFFFFE, 0);
                            done = true;
                        } catch (PtpException e) {
                            if (e.code == RC_DEVICE_BUSY || e.code == RC_NIKON_OUT_OF_FOCUS) throw e;
                            // Not supported or not allowed right now: use the standard capture below.
                        }
                    }
                    if (!done) transaction(OP_INITIATE_CAPTURE, null, 0, 0); // standard PTP capture
                    waitReady(8000); // the camera is busy while it writes to the card
                    return null;
                } catch (PtpException e) {
                    if (e.code == RC_DEVICE_BUSY && attempt < 25) {
                        try { Thread.sleep(200); } catch (InterruptedException ie) { throw new IOException(ie); }
                        continue;
                    }
                    if (e.code == RC_NIKON_OUT_OF_FOCUS) return "the camera couldn't focus. Point at something with contrast, or switch the lens to manual focus";
                    if (e.code == 0xA008) return "the shutter is set to Bulb, which the app can't use";
                    if (e.code == 0xA021 || e.code == 0xA022) return "check the memory card";
                    return describe(e.code);
                }
            }
        } finally {
            if (!broken) try { cmd.setSoTimeout(timeoutMs); } catch (IOException ignored) { }
        }
    }

    // ---------- photos on the card ----------

    static final int OP_GET_STORAGE_IDS = 0x1004, OP_GET_OBJECT_HANDLES = 0x1007, OP_GET_OBJECT_INFO = 0x1008,
            OP_GET_THUMB = 0x100A, OP_NIKON_GET_LARGE_THUMB = 0x90C4, FORMAT_ASSOCIATION = 0x3001;

    /** What we need from an ObjectInfo dataset. */
    public static class ObjectInfo {
        public int handle, format;
        public String filename = "", captureDate = "";
    }

    public List<Integer> objectHandles() throws IOException {
        List<Integer> all = new ArrayList<>();
        for (int storage : u32List(transaction(OP_GET_STORAGE_IDS, null).data)) {
            if ((storage & 0xFFFF) == 0) continue; // empty card slot
            all.addAll(u32List(transaction(OP_GET_OBJECT_HANDLES, null, storage, 0, 0).data));
        }
        return all;
    }

    public ObjectInfo objectInfo(int handle) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(transaction(OP_GET_OBJECT_INFO, null, handle).data).order(ByteOrder.LITTLE_ENDIAN);
        ObjectInfo o = new ObjectInfo();
        o.handle = handle;
        b.getInt();                                   // storage
        o.format = b.getShort() & 0xFFFF;
        b.position(b.position() + 2 + 4 + 2 + 4 + 4 * 5 + 4 + 2 + 4 + 4); // up to the filename
        o.filename = readPtpString(b);
        o.captureDate = readPtpString(b);
        return o;
    }

    /** The preview JPEG for a photo: Nikon's large thumbnail if the camera has it, else the small one. */
    public byte[] thumbnail(int handle) throws IOException {
        try {
            byte[] big = transaction(OP_NIKON_GET_LARGE_THUMB, null, handle).data;
            if (big.length > 0) return big;
        } catch (PtpException ignored) {
        }
        return transaction(OP_GET_THUMB, null, handle).data;
    }

    static List<Integer> u32List(byte[] d) {
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        int n = b.getInt();
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(b.getInt());
        return out;
    }

    // ---------- transactions ----------

    static class Result {
        int code;
        byte[] data = new byte[0];
    }

    /** Runs one PTP operation. dataOut is sent to the camera if not null; data from the camera is returned. */
    /** True once the link has timed out or dropped; nothing more is sent after that. */
    public boolean broken;

    synchronized Result transaction(int op, byte[] dataOut, int... params) throws IOException {
        if (broken) throw new IOException("lost the connection to the camera");
        try {
            return doTransaction(op, dataOut, params);
        } catch (PtpException e) {
            throw e;
        } catch (IOException e) {
            broken = true;
            throw new IOException(e instanceof java.net.SocketTimeoutException
                    ? "the camera stopped answering" : "lost the connection to the camera (" + e.getMessage() + ")");
        }
    }

    private Result doTransaction(int op, byte[] dataOut, int... params) throws IOException {
        int id = ++tid;
        ByteBuffer req = le(4 + 2 + 4 + 4 * params.length);
        req.putInt(dataOut != null ? 2 : 1).putShort((short) op).putInt(id);
        for (int p : params) req.putInt(p);
        writePacket(cmdOut, OPERATION_REQUEST, req.array());

        if (dataOut != null) {
            writePacket(cmdOut, START_DATA, le(12).putInt(id).putLong(dataOut.length).array());
            ByteBuffer end = le(4 + dataOut.length);
            end.putInt(id).put(dataOut);
            writePacket(cmdOut, END_DATA, end.array());
        }

        Result r = new Result();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        while (true) {
            Packet p = readPacket(cmdIn);
            switch (p.type) {
                case START_DATA:
                    break;
                case DATA:
                case END_DATA:
                    data.write(p.payload, 4, p.payload.length - 4);
                    break;
                case OPERATION_RESPONSE: {
                    ByteBuffer b = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN);
                    r.code = b.getShort() & 0xFFFF;
                    r.data = data.toByteArray();
                    if (r.code != RC_OK) throw new PtpException(r.code, String.format("operation 0x%04X", op));
                    return r;
                }
                case PROBE_REQUEST:
                    writePacket(cmdOut, PROBE_RESPONSE, new byte[0]);
                    break;
                default:
                    break; // ignore anything else
            }
        }
    }

    // ---------- wire helpers ----------

    static class Packet {
        int type;
        byte[] payload;
    }

    static ByteBuffer le(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    static void writePacket(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer b = le(8 + payload.length);
        b.putInt(8 + payload.length).putInt(type).put(payload);
        out.write(b.array());
        out.flush();
    }

    static Packet readPacket(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        byte[] h = new byte[8];
        d.readFully(h);
        ByteBuffer hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        int len = hb.getInt();
        if (len < 8 || len > 64 * 1024 * 1024) throw new IOException("bad packet length " + len);
        Packet p = new Packet();
        p.type = hb.getInt();
        p.payload = new byte[len - 8];
        d.readFully(p.payload);
        return p;
    }

    static String readUtf16z(ByteBuffer b) {
        StringBuilder sb = new StringBuilder();
        while (b.remaining() >= 2) {
            char c = b.getChar();
            if (c == 0) break;
            sb.append(c);
        }
        return sb.toString();
    }

    static int typeSize(int t) {
        switch (t) {
            case 0x0001: case 0x0002: return 1;
            case 0x0003: case 0x0004: return 2;
            case 0x0005: case 0x0006: return 4;
            case 0x0007: case 0x0008: return 8;
            default: throw new IllegalArgumentException(String.format("unsupported data type 0x%04X", t));
        }
    }

    static long readValue(ByteBuffer b, int t) {
        switch (t) {
            case 0x0001: return b.get();
            case 0x0002: return b.get() & 0xFF;
            case 0x0003: return b.getShort();
            case 0x0004: return b.getShort() & 0xFFFF;
            case 0x0005: return b.getInt();
            case 0x0006: return b.getInt() & 0xFFFFFFFFL;
            case 0x0007: case 0x0008: return b.getLong();
            case 0xFFFF: { // PTP string: count of UTF-16 chars, then chars
                int n = b.get() & 0xFF;
                b.position(b.position() + 2 * n);
                return 0;
            }
            default: throw new IllegalArgumentException(String.format("unsupported data type 0x%04X", t));
        }
    }

    static void writeValue(ByteBuffer b, int t, long v) {
        switch (typeSize(t)) {
            case 1: b.put((byte) v); break;
            case 2: b.putShort((short) v); break;
            case 4: b.putInt((int) v); break;
            default: b.putLong(v);
        }
    }
}
