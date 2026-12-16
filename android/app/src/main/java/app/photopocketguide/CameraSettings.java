package app.photopocketguide;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import javax.net.SocketFactory;

/**
 * Sends one set of suggested settings (ISO, aperture, shutter, white balance) to the camera.
 * Each value is snapped to the nearest one the camera offers. Pure Java, testable on a PC.
 */
public class CameraSettings {

    static final int PROP_WHITE_BALANCE = 0x5005, PROP_F_NUMBER = 0x5007, PROP_EXPOSURE_TIME = 0x500D,
            PROP_EXPOSURE_PROGRAM = 0x500E, PROP_ISO = 0x500F, PROP_NIKON_ISO_AUTO = 0xD054;

    /** What the page asked for. Zero or null means "leave as it is". */
    public static class Request {
        public int iso;
        public double fNumber;
        public double shutterSeconds;
        public String whiteBalance;
    }

    /** One line of the report shown on the phone. */
    public static class Line {
        public final String name, value;
        public final boolean ok;
        Line(String name, String value, boolean ok) { this.name = name; this.value = value; this.ok = ok; }
    }

    public static class Report {
        public boolean connected;
        public String camera = "", mode = "", error = "";
        public final List<Line> lines = new ArrayList<>();
        /** The camera's light meter and current settings after sending, as JSON, or "null". */
        public String exposure = "null";

        public String toJson() {
            StringBuilder sb = new StringBuilder("{\"connected\":").append(connected)
                    .append(",\"camera\":").append(q(camera))
                    .append(",\"mode\":").append(q(mode))
                    .append(",\"error\":").append(q(error))
                    .append(",\"lines\":[");
            for (int i = 0; i < lines.size(); i++) {
                Line l = lines.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"name\":").append(q(l.name)).append(",\"value\":").append(q(l.value))
                        .append(",\"ok\":").append(l.ok).append('}');
            }
            return sb.append("],\"exposure\":").append(exposure).append('}').toString();
        }

        static String q(String s) {
            StringBuilder sb = new StringBuilder("\"");
            for (char c : s.toCharArray()) {
                if (c == '"' || c == '\\') sb.append('\\').append(c);
                else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                else sb.append(c);
            }
            return sb.append('"').toString();
        }
    }

    /** Uses an open connection (live view) if there is one, otherwise connects just for this job. */
    static class Lease implements AutoCloseable {
        final PtpIpClient cam;
        final boolean owned;
        Lease(PtpIpClient live, SocketFactory factory, String host, int timeoutMs) {
            owned = live == null;
            cam = owned ? new PtpIpClient(factory, host, timeoutMs) : live;
        }
        void connect(UUID guid) throws IOException {
            if (owned) cam.connect(guid, "Photo Pocket Guide");
        }
        @Override public void close() {
            if (owned) cam.close();
        }
    }

    public static Report send(SocketFactory factory, String host, UUID guid, Request r) {
        return send(null, factory, host, guid, r);
    }

    public static Report send(PtpIpClient live, SocketFactory factory, String host, UUID guid, Request r) {
        Report rep = new Report();
        try (Lease lease = new Lease(live, factory, host, 5000)) {
            PtpIpClient cam = lease.cam;
            try {
                lease.connect(guid);
            } catch (IOException e) {
                rep.error = "Couldn't reach the camera: " + e.getMessage();
                return rep;
            }
            rep.connected = true;
            rep.camera = cam.cameraName;

            // Which settings may the phone change? That depends on the mode dial.
            int mode = 0;
            try {
                mode = (int) cam.getPropDesc(PROP_EXPOSURE_PROGRAM).current;
            } catch (IOException ignored) { }
            rep.mode = modeName(mode);
            boolean userMode = mode == 0x8050 || mode == 0x8051 || mode == 0x8052; // U1/U2: depends on what was saved
            boolean canAperture = mode == 0 || mode == 1 || mode == 3 || userMode;
            boolean canShutter = mode == 0 || mode == 1 || mode == 4 || userMode;
            String dialHint = "turn the mode dial to M";

            send(cam, rep, r, canAperture, canShutter, dialHint);
            if (!cam.broken) {
                try { Thread.sleep(400); } catch (InterruptedException ignored) { } // let the meter settle
                rep.exposure = exposure(cam);
            }
            if (cam.broken) rep.error = "The camera stopped answering part way through. Turn the camera off and on, rejoin its Wi-Fi, and try again.";
        }
        return rep;
    }

    static void send(PtpIpClient cam, Report rep, Request r, boolean canAperture, boolean canShutter, String dialHint) {
        {
            if (r.iso > 0) {
                setNearest(cam, rep, "ISO", PROP_ISO, r.iso, false, v -> "ISO " + v);
                // On Nikon, Auto ISO would override the ISO we just set.
                if (cam.supports(PROP_NIKON_ISO_AUTO)) try {
                    PtpIpClient.PropDesc auto = cam.getPropDesc(PROP_NIKON_ISO_AUTO);
                    if (auto.current != 0 && auto.writable) {
                        cam.setPropValue(PROP_NIKON_ISO_AUTO, auto.dataType, 0);
                        rep.lines.add(new Line("Auto ISO", "turned off", true));
                    }
                } catch (IOException ignored) { }
            }
            if (r.fNumber > 0) {
                if (canAperture) setNearest(cam, rep, "Aperture", PROP_F_NUMBER, r.fNumber * 100, true, v -> "f/" + fmtF(v / 100.0));
                else rep.lines.add(new Line("Aperture", "not sent: the camera sets it in " + rep.mode + ", " + dialHint, false));
            }
            if (r.shutterSeconds > 0) {
                if (canShutter) setNearest(cam, rep, "Shutter", PROP_EXPOSURE_TIME, r.shutterSeconds * 10000, true, v -> fmtShutter(v / 10000.0));
                else rep.lines.add(new Line("Shutter", "not sent: the camera sets it in " + rep.mode + ", " + dialHint, false));
            }
            if (r.whiteBalance != null && !r.whiteBalance.isEmpty() && !cam.broken) {
                int code = wbCode(r.whiteBalance);
                try {
                    PtpIpClient.PropDesc d = cam.getPropDesc(PROP_WHITE_BALANCE);
                    if (code == 0 || (d.form == 2 && !d.values.contains((long) code))) {
                        rep.lines.add(new Line("White balance", r.whiteBalance + " is not offered by this camera", false));
                    } else {
                        cam.setPropValue(PROP_WHITE_BALANCE, d.dataType, code);
                        rep.lines.add(new Line("White balance", r.whiteBalance, true));
                    }
                } catch (IOException e) {
                    rep.lines.add(new Line("White balance", "failed: " + e.getMessage(), false));
                }
            }
        }
    }

    static final int PROP_NIKON_METER = 0xD1B1;

    /** a is newer than b: later capture date, then a JPEG over a RAW of the same moment, then higher name. */
    static boolean newer(PtpIpClient.ObjectInfo a, PtpIpClient.ObjectInfo b) {
        int c = a.captureDate.compareTo(b.captureDate);
        if (c != 0) return c > 0;
        boolean aj = a.format == 0x3801, bj = b.format == 0x3801;
        if (aj != bj) return aj;
        return a.filename.compareTo(b.filename) > 0;
    }

    /**
     * The light meter (EV, minus = too dark; null if the camera doesn't say) and the settings now on
     * the camera, as JSON {meter, iso, f, shutter, mode}.
     */
    public static String exposure(PtpIpClient cam) {
        if (cam.broken) return "null";
        try {
            String meter = "null";
            { // some bodies answer without listing it, so always ask
                try {
                    long v = cam.getPropDesc(PROP_NIKON_METER).current; // INT8, in 1/12 EV
                    meter = String.format(Locale.ROOT, "%.2f", v / 12.0);
                } catch (PtpIpClient.PtpException ignored) { }
            }
            long iso = cam.getPropDesc(PROP_ISO).current;
            long f = cam.getPropDesc(PROP_F_NUMBER).current;
            long t = cam.getPropDesc(PROP_EXPOSURE_TIME).current;
            int mode = 0;
            try { mode = (int) cam.getPropDesc(PROP_EXPOSURE_PROGRAM).current; } catch (PtpIpClient.PtpException ignored) { }
            return String.format(Locale.ROOT, "{\"meter\":%s,\"iso\":%d,\"f\":%.2f,\"shutter\":%s,\"mode\":%s}",
                    meter, iso, f / 100.0, t >= 0x7FFFFFFFL ? "0" : String.format(Locale.ROOT, "%.6f", t / 10000.0), Report.q(modeName(mode)));
        } catch (IOException e) {
            return "null";
        }
    }

    static final int PROP_FOCAL_LENGTH = 0x5008, PROP_NIKON_FOCAL_MIN = 0xD0E3, PROP_NIKON_FOCAL_MAX = 0xD0E4,
            PROP_NIKON_AP_AT_MIN = 0xD0E5, PROP_NIKON_AP_AT_MAX = 0xD0E6;

    /**
     * Reads the lens on the camera: current focal length, zoom range and widest apertures.
     * Returns JSON {connected, error, mode, focal, fmin, fmax, amin, amax}; 0 means unknown.
     */
    public static String readLens(SocketFactory factory, String host, UUID guid) {
        return readLens(null, factory, host, guid);
    }

    public static String readLens(PtpIpClient live, SocketFactory factory, String host, UUID guid) {
        boolean connected = false;
        String error = "", mode = "", camera = "";
        double focal = 0, fmin = 0, fmax = 0, amin = 0, amax = 0;
        try (Lease lease = new Lease(live, factory, host, 5000)) {
            PtpIpClient cam = lease.cam;
            try {
                lease.connect(guid);
                connected = true;
                camera = cam.cameraName;
                try { mode = modeName((int) cam.getPropDesc(PROP_EXPOSURE_PROGRAM).current); } catch (PtpIpClient.PtpException ignored) { }
                focal = readHundredths(cam, PROP_FOCAL_LENGTH);
                fmin = readHundredths(cam, PROP_NIKON_FOCAL_MIN);
                fmax = readHundredths(cam, PROP_NIKON_FOCAL_MAX);
                amin = readHundredths(cam, PROP_NIKON_AP_AT_MIN);
                amax = readHundredths(cam, PROP_NIKON_AP_AT_MAX);
                if (focal == 0) error = "The camera didn't report a focal length. Is the lens attached and switched to A (not M) on the aperture/focus switch?";
            } catch (IOException e) {
                error = (connected ? "Lost the camera: " : "Couldn't reach the camera: ") + e.getMessage();
            }
        }
        return String.format(Locale.ROOT,
                "{\"connected\":%b,\"camera\":%s,\"error\":%s,\"mode\":%s,\"focal\":%.2f,\"fmin\":%.2f,\"fmax\":%.2f,\"amin\":%.2f,\"amax\":%.2f}",
                connected, Report.q(camera), Report.q(error), Report.q(mode), focal, fmin, fmax, amin, amax);
    }

    /**
     * Fetches the preview of the newest photo on the card.
     * Returns JSON {connected, error, camera, name, date, jpeg (base64)}.
     */
    public static String latestPhoto(SocketFactory factory, String host, UUID guid) {
        return latestPhoto(null, factory, host, guid);
    }

    public static String latestPhoto(PtpIpClient live, SocketFactory factory, String host, UUID guid) {
        boolean connected = false;
        String error = "", camera = "", name = "", date = "", jpeg = "", exposure = "null";
        try (Lease lease = new Lease(live, factory, host, 8000)) {
            PtpIpClient cam = lease.cam;
            try {
                lease.connect(guid);
                connected = true;
                camera = cam.cameraName;
                List<Integer> handles = cam.objectHandles();
                java.util.Collections.sort(handles, (x, y) -> Long.compare(y & 0xFFFFFFFFL, x & 0xFFFFFFFFL));
                // Look at the highest handles and keep the newest by capture date, preferring a JPEG
                // when RAW+JPEG share the same moment.
                PtpIpClient.ObjectInfo found = null;
                int files = 0;
                for (int i = 0; i < handles.size() && i < 40 && files < 12; i++) {
                    PtpIpClient.ObjectInfo o = cam.objectInfo(handles.get(i));
                    if (o.format == PtpIpClient.FORMAT_ASSOCIATION) continue;
                    files++;
                    if (found == null || newer(o, found)) found = o;
                }
                if (found == null) {
                    error = "There are no photos on the card yet.";
                } else {
                    name = found.filename;
                    date = found.captureDate;
                    jpeg = java.util.Base64.getEncoder().encodeToString(cam.thumbnail(found.handle));
                    exposure = exposure(cam);
                }
            } catch (IOException e) {
                error = (connected ? "Couldn't get the photo: " : "Couldn't reach the camera: ") + e.getMessage();
            }
        }
        return "{\"connected\":" + connected + ",\"camera\":" + Report.q(camera) + ",\"error\":" + Report.q(error)
                + ",\"name\":" + Report.q(name) + ",\"date\":" + Report.q(date) + ",\"exposure\":" + exposure + ",\"jpeg\":\"" + jpeg + "\"}";
    }

    /** A property in hundredths (focal length in 0.01 mm, aperture in 0.01 f-stops), or 0 if unsupported. */
    static double readHundredths(PtpIpClient cam, int prop) throws IOException {
        if (!cam.supports(prop)) return 0;
        try {
            return cam.getPropDesc(prop).current / 100.0;
        } catch (PtpIpClient.PtpException e) {
            return 0;
        }
    }

    interface Fmt { String f(long v); }

    /** Picks the camera's value closest to the target (on a log scale if asked) and sets it. */
    static void setNearest(PtpIpClient cam, Report rep, String name, int prop, double target, boolean logScale, Fmt fmt) {
        if (cam.broken) return;
        if (!cam.supports(prop)) {
            rep.lines.add(new Line(name, "this camera doesn't let the phone set it", false));
            return;
        }
        try {
            PtpIpClient.PropDesc d = cam.getPropDesc(prop);
            if (!d.writable) {
                rep.lines.add(new Line(name, "the camera won't let the phone change it now", false));
                return;
            }
            List<Long> options = new ArrayList<>();
            if (d.form == 2) {
                for (long v : d.values) if (v > 0 && v < 0x7FFFFFFFL) options.add(v); // skip Bulb / Time
            } else if (d.form == 1 && d.step > 0) {
                long v = Math.max(d.min, Math.round(target) - ((Math.round(target) - d.min) % d.step));
                options.add(Math.min(v, d.max));
                if (v + d.step <= d.max) options.add(v + d.step);
            } else {
                options.add(Math.round(target));
            }
            long best = options.get(0);
            for (long v : options) {
                if (dist(v, target, logScale) < dist(best, target, logScale)) best = v;
            }
            cam.setPropValue(prop, d.dataType, best);
            rep.lines.add(new Line(name, fmt.f(best), true));
        } catch (IOException e) {
            rep.lines.add(new Line(name, "failed: " + e.getMessage(), false));
        }
    }

    static double dist(long v, double target, boolean log) {
        return log ? Math.abs(Math.log(v) - Math.log(target)) : Math.abs(v - target);
    }

    static String modeName(int m) {
        switch (m) {
            case 1: return "M";
            case 2: return "P";
            case 3: return "A";
            case 4: return "S";
            case 0: return "";
            case 0x8050: return "U1";
            case 0x8051: return "U2";
            case 0x8052: return "U3";
            default: return "an auto or scene mode";
        }
    }

    static int wbCode(String wb) {
        switch (wb.toLowerCase(Locale.ROOT)) {
            case "auto": return 0x0002;
            case "daylight": case "sunny": return 0x0004;
            case "fluorescent": return 0x0005;
            case "tungsten": case "incandescent": return 0x0006;
            case "flash": return 0x0007;
            case "cloudy": return 0x8010;
            case "shade": return 0x8011;
            default: return 0;
        }
    }

    static String fmtF(double f) {
        return f == Math.floor(f) ? String.valueOf((int) f) : String.format(Locale.ROOT, "%.1f", f);
    }

    static final String[] SHUTTER_NAMES = {"30 s", "25 s", "20 s", "15 s", "13 s", "10 s", "8 s", "6 s", "5 s", "4 s",
            "3 s", "2.5 s", "2 s", "1.6 s", "1.3 s", "1 s", "0.8 s", "0.6 s", "1/2", "1/2.5", "1/3", "1/4", "1/5", "1/6",
            "1/8", "1/10", "1/13", "1/15", "1/20", "1/25", "1/30", "1/40", "1/50", "1/60", "1/80", "1/100", "1/125",
            "1/160", "1/200", "1/250", "1/320", "1/400", "1/500", "1/640", "1/800", "1/1000", "1/1250", "1/1600",
            "1/2000", "1/2500", "1/3200", "1/4000", "1/5000", "1/6400", "1/8000"};

    /** Shows a shutter time the way the camera's display does, e.g. 1/250 or 4 s. */
    static String fmtShutter(double s) {
        String best = SHUTTER_NAMES[0];
        double bestD = Double.MAX_VALUE;
        for (String n : SHUTTER_NAMES) {
            double v = n.endsWith(" s") ? Double.parseDouble(n.substring(0, n.length() - 2))
                    : 1.0 / Double.parseDouble(n.substring(2));
            double d = Math.abs(Math.log(v) - Math.log(s));
            if (d < bestD) { bestD = d; best = n; }
        }
        return best;
    }
}
