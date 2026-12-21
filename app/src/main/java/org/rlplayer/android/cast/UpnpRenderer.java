package org.rlplayer.android.cast;

import org.rlplayer.android.UiStrings;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class UpnpRenderer {
    private static final String MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:";
    private static final String AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:";
    private static final String CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:";
    private static final Pattern CONNECTION_TYPE = Pattern.compile(CONNECTION_MANAGER + "[0-9]+");
    private static final Pattern SERVICE_TYPE = Pattern.compile(AV_TRANSPORT + "[0-9]+");
    private static final int MAX_LOCATIONS = 12;

    final String name;
    final URL controlUrl;
    final boolean desktopReceiver;
    private final String serviceType;
    private final URL connectionUrl;
    private final String connectionType;
    private volatile Formats formats = Formats.UNKNOWN;

    private UpnpRenderer(String name, URL controlUrl, String serviceType, boolean desktopReceiver,
                         URL connectionUrl, String connectionType) {
        this.name = name;
        this.controlUrl = controlUrl;
        this.serviceType = serviceType;
        this.desktopReceiver = desktopReceiver;
        this.connectionUrl = connectionUrl;
        this.connectionType = connectionType;
    }

    @Override public String toString() {
        int port = controlUrl.getPort();
        return name + "（" + controlUrl.getHost() + (port < 0 ? "" : ":" + port) + "）";
    }

    static List<UpnpRenderer> discover(Context context) throws Exception {
        Set<String> locations = new LinkedHashSet<>();
        WifiManager wifi = context.getApplicationContext().getSystemService(WifiManager.class);
        WifiManager.MulticastLock lock = wifi == null ? null : wifi.createMulticastLock("RLPlayer SSDP");
        try (DatagramSocket socket = new DatagramSocket()) {
            if (lock != null) lock.acquire();
            InetAddress group = InetAddress.getByName("239.255.255.250");
            for (String target : new String[]{ MEDIA_RENDERER + "1", MEDIA_RENDERER + "2", AV_TRANSPORT + "1" }) {
                byte[] query = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n"
                        + "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: " + target + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII);
                socket.send(new DatagramPacket(query, query.length, group, 1900));
            }
            long deadline = System.nanoTime() + 2_500_000_000L;
            while (locations.size() < MAX_LOCATIONS) {
                long timeLeft = (deadline - System.nanoTime()) / 1_000_000L;
                if (timeLeft <= 0) break;
                socket.setSoTimeout((int) timeLeft);
                DatagramPacket packet = new DatagramPacket(new byte[4096], 4096);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException done) {
                    break;
                }
                String response = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.US_ASCII);
                String[] lines = response.split("\\r?\\n");
                if (lines.length == 0 || !lines[0].startsWith("HTTP/1.1 200")) continue;
                for (String line : lines) {
                    int delimiter = line.indexOf(':');
                    if (delimiter < 0 || !line.substring(0, delimiter).trim().equalsIgnoreCase("LOCATION")) continue;
                    String location = line.substring(delimiter + 1).trim();
                    try {
                        URL url = localHttpUrl(location);
                        if (InetAddress.getByName(url.getHost()).equals(packet.getAddress())) locations.add(location);
                    } catch (Exception ignored) {
                        // Ignore a description that is invalid or unrelated to this SSDP sender.
                    }
                    break;
                }
            }
        } finally {
            if (lock != null && lock.isHeld()) lock.release();
        }

        List<UpnpRenderer> result = new ArrayList<>();
        Set<String> controls = new LinkedHashSet<>();
        for (String location : locations) {
            try {
                UpnpRenderer renderer = describe(location);
                if (controls.add(renderer.controlUrl.toExternalForm())) result.add(renderer);
            } catch (Exception ignored) {
                // A malformed or slow device does not prevent other devices appearing.
            }
        }
        return result;
    }

    static UpnpRenderer describe(String location) throws Exception {
        URL descriptionUrl = localHttpUrl(location);
        HttpURLConnection request = connect(descriptionUrl);
        byte[] body;
        try {
            int status = request.getResponseCode();
            if (status != 200) throw new IOException(UiStrings.f("设备描述返回 HTTP %1$s", status));
            try (InputStream input = request.getInputStream()) {
                body = readBounded(input, 256 * 1024);
            }
        } finally {
            request.disconnect();
        }

        XmlPullParser parser = xmlParser(body);
        String urlBase = "";
        List<Device> devices = new ArrayList<>();
        List<Device> parents = new ArrayList<>();
        Service service = null;
        int serviceDepth = -1;
        for (int event = parser.nextToken(); event != XmlPullParser.END_DOCUMENT; event = parser.nextToken()) {
            if (event == XmlPullParser.DOCDECL) throw new IOException(UiStrings.t("设备描述包含不支持的文档声明"));
            String tag = parser.getName();
            int depth = parser.getDepth();
            if (event == XmlPullParser.END_TAG) {
                if ("service".equals(tag) && depth == serviceDepth) {
                    parents.get(parents.size() - 1).services.add(service);
                    service = null;
                    serviceDepth = -1;
                }
                if ("device".equals(tag) && !parents.isEmpty()) {
                    Device active = parents.get(parents.size() - 1);
                    if (depth == active.depth) parents.remove(parents.size() - 1);
                }
            }
            if (event != XmlPullParser.START_TAG) continue;
            if ("URLBase".equals(tag) && depth == 2) urlBase = parser.nextText().trim();
            if ("device".equals(tag)) {
                Device device = new Device(depth);
                devices.add(device);
                parents.add(device);
            }
            if (parents.isEmpty()) continue;
            Device device = parents.get(parents.size() - 1);
            if (depth == device.depth + 1 && "deviceType".equals(tag)) device.type = parser.nextText().trim();
            if (depth == device.depth + 1 && "friendlyName".equals(tag)) device.name = parser.nextText().trim();
            if (depth == device.depth + 1 && "modelName".equals(tag)) device.model = parser.nextText().trim();
            if (depth == device.depth + 2 && "service".equals(tag)) {
                service = new Service();
                serviceDepth = depth;
            }
            if (service != null && depth == serviceDepth + 1) {
                if ("serviceType".equals(tag)) service.type = parser.nextText().trim();
                if ("controlURL".equals(tag)) service.control = parser.nextText().trim();
            }
        }
        URL base = urlBase.isEmpty() ? descriptionUrl : localHttpUrl(urlBase);
        requireSameHost(descriptionUrl, base);
        for (Device device : devices) {
            if (!device.type.startsWith(MEDIA_RENDERER)) continue;
            for (Service candidate : device.services) {
                if (!SERVICE_TYPE.matcher(candidate.type).matches() || candidate.control.isEmpty()) continue;
                URL control = localHttpUrl(new URL(base, candidate.control).toExternalForm());
                requireSameHost(descriptionUrl, control);
                String name = device.name.isEmpty() ? "MediaRenderer" : device.name;
                boolean desktopReceiver = "RLPlayer Windows Cast Receiver".equals(device.model);
                URL connection = null;
                String connectionType = "";
                for (Service serviceCandidate : device.services) {
                    if (CONNECTION_TYPE.matcher(serviceCandidate.type).matches() && !serviceCandidate.control.isEmpty()) {
                        connection = localHttpUrl(new URL(base, serviceCandidate.control).toExternalForm());
                        requireSameHost(descriptionUrl, connection);
                        connectionType = serviceCandidate.type;
                        break;
                    }
                }
                return new UpnpRenderer(name, control, candidate.type, desktopReceiver, connection, connectionType);
            }
        }
        throw new IOException(UiStrings.t("设备描述中没有带 AVTransport 的 MediaRenderer"));
    }

    Formats formats() { return formats; }

    Formats refreshFormats() {
        if (connectionUrl == null) return formats;
        try {
            XmlPullParser parser = xmlParser(soap(connectionUrl, connectionType, "GetProtocolInfo", "", false));
            for (int event = parser.nextToken(); event != XmlPullParser.END_DOCUMENT; event = parser.nextToken()) {
                if (event == XmlPullParser.DOCDECL) throw new IOException(UiStrings.t("无效格式声明"));
                if (event == XmlPullParser.START_TAG && "Sink".equals(parser.getName())) {
                    formats = Formats.parse(parser.nextText());
                    return formats;
                }
            }
        } catch (Exception unavailable) {
            // Older or incomplete UPnP receivers may expose no usable format list.
        }
        return formats;
    }

    static final class Formats {
        static final Formats UNKNOWN = new Formats(false, false, Collections.emptyList());
        final boolean declared, wildcard;
        final List<String> mimes;

        private Formats(boolean declared, boolean wildcard, List<String> mimes) {
            this.declared = declared;
            this.wildcard = wildcard;
            this.mimes = mimes;
        }

        static Formats parse(String sink) {
            List<String> result = new ArrayList<>();
            boolean wildcard = false;
            for (String info : sink.split(",")) {
                String[] fields = info.trim().split(":", 4);
                if (fields.length != 4 || !"http-get".equalsIgnoreCase(fields[0])) continue;
                String mime = fields[2].trim().toLowerCase(java.util.Locale.ROOT);
                if (mime.equals("*") || mime.equals("audio/*")) wildcard = true;
                else if (mime.matches("[a-z0-9.+-]+/[a-z0-9.+-]+") && !result.contains(mime)) result.add(mime);
            }
            return new Formats(true, wildcard, Collections.unmodifiableList(result));
        }

        String mime(CastStream.Media media) throws IOException {
            String actual = supportedMime(media.extension);
            if (!actual.isEmpty()) return actual;
            boolean dsf = media.extension.equals(".dsf");
            if (!declared && !(dsf && media.ownedFile != null) || (wildcard && !dsf)) return media.mime;
            throw new IOException(dsf ? UiStrings.t("接收端未声明原生 DSF 支持，请选择 WAV 投放。")
                    : UiStrings.f("接收端未声明支持 %1$s。", media.extension.substring(1).toUpperCase(java.util.Locale.ROOT)));
        }

        private String supportedMime(String extension) {
            String[] candidates;
            switch (extension) {
                case ".wav": candidates = new String[]{"audio/wav", "audio/x-wav", "audio/vnd.wave"}; break;
                case ".flac": candidates = new String[]{"audio/flac", "audio/x-flac"}; break;
                case ".dsf": candidates = new String[]{"audio/x-dsf", "audio/dsf"}; break;
                case ".mp3": candidates = new String[]{"audio/mpeg", "audio/mp3", "audio/x-mp3", "audio/x-mpeg"}; break;
                case ".aac": candidates = new String[]{"audio/aac", "audio/aac-adts", "audio/x-aac", "audio/vnd.dlna.adts"}; break;
                case ".m4a": candidates = new String[]{"audio/mp4", "audio/x-m4a", "audio/m4a", "audio/x-mp4"}; break;
                default: return "";
            }
            for (String candidate : candidates) if (mimes.contains(candidate)) return candidate;
            return "";
        }

        String description() {
            if (!declared) return UiStrings.t("接收端未提供格式声明");
            ArrayList<String> known = new ArrayList<>();
            if (!supportedMime(".wav").isEmpty()) known.add("WAV");
            if (!supportedMime(".flac").isEmpty()) known.add("FLAC");
            if (!supportedMime(".dsf").isEmpty()) known.add("DSF");
            if (!supportedMime(".mp3").isEmpty()) known.add("MP3");
            if (!supportedMime(".aac").isEmpty()) known.add("AAC");
            if (!supportedMime(".m4a").isEmpty()) known.add("M4A");
            if (wildcard) known.add(UiStrings.t("通用音频（未确认 DSF）"));
            return known.isEmpty() ? UiStrings.t("接收端未声明支持的投放音频格式") : String.join(" / ", known);
        }
    }

    void setMedia(String url, String title, String mimeType, long size) throws Exception {
        String didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\""
                + " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>" + escape(title)
                + "</dc:title><upnp:class>object.item.audioItem.musicTrack</upnp:class>"
                + "<res protocolInfo=\"http-get:*:" + mimeType + ":*\" size=\"" + size + "\">"
                + escape(url) + "</res></item></DIDL-Lite>";
        soap("SetAVTransportURI", "<CurrentURI>" + escape(url) + "</CurrentURI>"
                + "<CurrentURIMetaData>" + escape(didl) + "</CurrentURIMetaData>");
    }

    void play() throws Exception { soap("Play", "<Speed>1</Speed>"); }
    void pause() throws Exception { soap("Pause", ""); }
    void stop() throws Exception { soap("Stop", ""); }
    void seek(long positionMs) throws Exception {
        long totalSec = Math.max(0L, positionMs / 1000L);
        String target = String.format(Locale.ROOT, "%02d:%02d:%02d", totalSec / 3600L, (totalSec % 3600L) / 60L, totalSec % 60L);
        soap("Seek", "<Unit>REL_TIME</Unit><Target>" + target + "</Target>");
    }

    static final class PositionInfo {
        final long positionMs;
        final long durationMs;
        PositionInfo(long positionMs, long durationMs) {
            this.positionMs = positionMs;
            this.durationMs = durationMs;
        }
    }

    PositionInfo positionInfo() throws Exception {
        XmlPullParser parser = xmlParser(soap("GetPositionInfo", ""));
        long relMs = -1L, durMs = -1L;
        for (int event = parser.nextToken(); event != XmlPullParser.END_DOCUMENT; event = parser.nextToken()) {
            if (event == XmlPullParser.DOCDECL) return null;
            if (event != XmlPullParser.START_TAG) continue;
            String tag = parser.getName();
            if ("RelTime".equals(tag)) relMs = parseHms(parser.nextText().trim());
            else if ("TrackDuration".equals(tag)) durMs = parseHms(parser.nextText().trim());
        }
        return relMs < 0 && durMs < 0 ? null : new PositionInfo(Math.max(0L, relMs), Math.max(0L, durMs));
    }

    private static long parseHms(String text) {
        if (text == null || text.isEmpty() || "NOT_IMPLEMENTED".equalsIgnoreCase(text)) return -1L;
        String[] parts = text.split(":");
        if (parts.length != 3) return -1L;
        try {
            long h = Long.parseLong(parts[0].trim());
            long m = Long.parseLong(parts[1].trim());
            double s = Double.parseDouble(parts[2].trim());
            return Math.max(0L, Math.round((h * 3600.0 + m * 60.0 + s) * 1000.0));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    String transportState() throws Exception {
        XmlPullParser parser = xmlParser(soap("GetTransportInfo", ""));
        String state = "";
        for (int event = parser.nextToken(); event != XmlPullParser.END_DOCUMENT; event = parser.nextToken()) {
            if (event == XmlPullParser.DOCDECL) throw new IOException(UiStrings.t("接收端返回了无效状态"));
            if (event != XmlPullParser.START_TAG) continue;
            String tag = parser.getName();
            if ("CurrentTransportState".equals(tag)) state = parser.nextText().trim();
            if ("CurrentTransportStatus".equals(tag) && "ERROR_OCCURRED".equals(parser.nextText().trim())) {
                return "ERROR_OCCURRED";
            }
        }
        return state;
    }

    private byte[] soap(String action, String parameters) throws Exception {
        return soap(controlUrl, serviceType, action, parameters, true);
    }

    private static byte[] soap(URL control, String type, String action, String parameters, boolean transport) throws Exception {
        String payload = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:" + action + " xmlns:u=\"" + type + "\">" + (transport ? "<InstanceID>0</InstanceID>" : "")
                + parameters + "</u:" + action + "></s:Body></s:Envelope>";
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection request = connect(control);
        try {
            request.setRequestMethod("POST");
            request.setDoOutput(true);
            request.setRequestProperty("Content-Type", "text/xml; charset=utf-8");
            request.setRequestProperty("SOAPACTION", "\"" + type + "#" + action + "\"");
            request.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream output = request.getOutputStream()) {
                output.write(bytes);
            }
            int status = request.getResponseCode();
            if (status >= 200 && status < 300) {
                if (!action.equals("GetTransportInfo") && !action.equals("GetProtocolInfo") && !action.equals("GetPositionInfo")) return new byte[0];
                try (InputStream reply = request.getInputStream()) {
                    return readBounded(reply, 32 * 1024);
                }
            }
            String detail = "";
            try (InputStream error = request.getErrorStream()) {
                if (error != null) detail = soapError(readBounded(error, 32 * 1024));
            } catch (Exception ignored) {
                // The HTTP status still identifies the failed action.
            }
            throw new IOException(UiStrings.f("%1$s 返回 HTTP %2$s%3$s", action, status, detail));
        } finally {
            request.disconnect();
        }
    }

    private static String soapError(byte[] body) throws Exception {
        XmlPullParser parser = xmlParser(body);
        String code = "";
        String description = "";
        for (int event = parser.nextToken(); event != XmlPullParser.END_DOCUMENT; event = parser.nextToken()) {
            if (event == XmlPullParser.DOCDECL) return "";
            if (event != XmlPullParser.START_TAG) continue;
            if ("errorCode".equals(parser.getName())) code = parser.nextText().trim();
            if ("errorDescription".equals(parser.getName())) description = parser.nextText().trim();
        }
        if (code.isEmpty() && description.isEmpty()) return "";
        return "（UPnP " + code + " " + description + "）";
    }

    private static HttpURLConnection connect(URL url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        connection.setConnectTimeout(2500);
        connection.setReadTimeout(3500);
        connection.setInstanceFollowRedirects(false);
        return connection;
    }

    private static URL localHttpUrl(String value) throws Exception {
        URI uri = new URI(value);
        String scheme = uri.getScheme();
        if (scheme == null || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IOException(UiStrings.t("请输入设备描述的 HTTP 或 HTTPS 地址"));
        }
        for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
            String hostAddress = address.getHostAddress().toLowerCase(Locale.ROOT);
            if (!address.isSiteLocalAddress() && !address.isLinkLocalAddress()
                    && !hostAddress.startsWith("fc") && !hostAddress.startsWith("fd")) {
                throw new IOException(UiStrings.t("设备描述和控制地址需要位于局域网"));
            }
        }
        return uri.toURL();
    }

    private static void requireSameHost(URL expected, URL actual) throws IOException {
        if (expected.getHost().equalsIgnoreCase(actual.getHost())) return;
        if (InetAddress.getByName(expected.getHost()).equals(InetAddress.getByName(actual.getHost()))) return;
        throw new IOException(UiStrings.t("设备描述和控制地址指向不同主机"));
    }

    private static XmlPullParser xmlParser(byte[] input) throws Exception {
        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        parser.setInput(new ByteArrayInputStream(input), null);
        return parser;
    }

    private static byte[] readBounded(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (output.size() + read > limit) throw new IOException(UiStrings.t("接收端返回的 XML 超过大小限制"));
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static final class Device {
        final int depth;
        final List<Service> services = new ArrayList<>();
        String type = "";
        String name = "";
        String model = "";

        Device(int depth) { this.depth = depth; }
    }

    private static final class Service {
        String type = "";
        String control = "";
    }
}
