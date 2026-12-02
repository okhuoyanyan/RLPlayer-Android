package org.rlplayer.android;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

final class ReceiverSoap {
    private static final String SOAP = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String AV = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final String CM = "urn:schemas-upnp-org:service:ConnectionManager:1";
    private static final String DIDL = "urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/";
    private static final String DC = "http://purl.org/dc/elements/1.1/";
    private static final String XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>";
    private static final int MAX_XML = 32 * 1024;
    private static final Pattern SEEK_TIME =
            Pattern.compile("([0-9]{1,8}):([0-5][0-9]):([0-5][0-9])(?:\\.([0-9]{1,3}))?");

    private ReceiverSoap() {}

    record Request(String action, String uri, String title, long seekMs) {}
    record Snapshot(String state, long positionMs, long durationMs, boolean error) {}

    static String description(String uuid, String path) {
        if (!path.matches("/[A-Za-z0-9_-]+/")) {
            throw new IllegalArgumentException("Invalid receiver path");
        }
        String udn = uuid.startsWith("uuid:") ? uuid : "uuid:" + uuid;
        return XML + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion><device>"
                + tag("deviceType", "urn:schemas-upnp-org:device:MediaRenderer:1")
                + tag("friendlyName", "RLPlayer Android")
                + tag("manufacturer", "RLPlayer") + tag("modelName", "RLPlayer Android")
                + tag("UDN", udn) + "<serviceList>"
                + service("AVTransport", AV, path + "av")
                + service("ConnectionManager", CM, path + "cm")
                + "</serviceList></device></root>";
    }

    private static String service(String name, String type, String endpoint) {
        return "<service>" + tag("serviceType", type)
                + tag("serviceId", "urn:upnp-org:serviceId:" + name)
                + tag("SCPDURL", endpoint + ".xml") + tag("controlURL", endpoint)
                + tag("eventSubURL", endpoint + "-events") + "</service>";
    }

    static Request parse(boolean cm, String soapAction, byte[] utf8) throws IOException {
        if (soapAction == null || soapAction.length() > 160 || utf8 == null || utf8.length > MAX_XML) {
            throw invalid();
        }
        String header = soapAction.trim();
        if (header.length() >= 2 && header.startsWith("\"") && header.endsWith("\"")) {
            header = header.substring(1, header.length() - 1);
        }
        String service = cm ? CM : AV;
        if (!header.startsWith(service + "#")) throw invalid();
        String action = header.substring(service.length() + 1);
        String[] allowed = arguments(cm, action);
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(utf8)).toString();
        Element envelope = readXml(text.startsWith("\uFEFF") ? text.substring(1) : text);
        if (!envelope.matches(SOAP, "Envelope")) throw invalid();
        Element body = envelope.onlyChild(SOAP, "Body");
        Element method = body.onlyChild(service, action);
        Map<String, String> args = new LinkedHashMap<>();
        for (Element arg : method.children) {
            if (!arg.namespace.isEmpty() || !arg.children.isEmpty()
                    || args.put(arg.name, arg.text.toString().trim()) != null) throw invalid();
        }
        if (!method.text.toString().trim().isEmpty() || args.size() != allowed.length) throw invalid();
        for (String name : allowed) {
            if (!args.containsKey(name)) throw invalid();
        }
        if (!cm && !"0".equals(args.get("InstanceID"))) throw invalid();
        if ("Play".equals(action) && !"1".equals(args.get("Speed"))) throw invalid();
        if ("SetAVTransportURI".equals(action)) {
            String uri = args.get("CurrentURI");
            checkUri(uri);
            return new Request(action, uri, title(args.get("CurrentURIMetaData")), -1);
        }
        if ("Seek".equals(action)) {
            if (!"REL_TIME".equals(args.get("Unit"))) throw invalid();
            return new Request(action, "", "", parseTime(args.get("Target")));
        }
        return new Request(action, "", "", -1);
    }

    private static String[] arguments(boolean cm, String action) throws IOException {
        if (cm) {
            if ("GetProtocolInfo".equals(action)) return new String[0];
            throw invalid();
        }
        return switch (action) {
            case "SetAVTransportURI" -> new String[]{"InstanceID", "CurrentURI", "CurrentURIMetaData"};
            case "Play" -> new String[]{"InstanceID", "Speed"};
            case "Seek" -> new String[]{"InstanceID", "Unit", "Target"};
            case "Pause", "Stop", "GetTransportInfo", "GetPositionInfo", "GetMediaInfo" ->
                    new String[]{"InstanceID"};
            default -> throw invalid();
        };
    }

    private static void checkUri(String value) throws IOException {
        if (value.length() > 4096) throw invalid();
        try {
            URI uri = new URI(value);
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                    && (uri.getPort() == -1 || uri.getPort() > 0 && uri.getPort() <= 65535)) return;
        } catch (URISyntaxException ignored) {
            // The original URI is not needed in the error.
        }
        throw invalid();
    }

    private static String title(String metadata) throws IOException {
        if (metadata.isEmpty()) return "";
        Element didl = readXml(metadata);
        if (!didl.matches(DIDL, "DIDL-Lite")) throw invalid();
        for (Element item : didl.children) {
            if (!item.matches(DIDL, "item")) continue;
            for (Element field : item.children) {
                if (!field.matches(DC, "title")) continue;
                String title = field.text.toString().trim();
                if (!field.children.isEmpty() || title.length() > 512) throw invalid();
                return title;
            }
        }
        return "";
    }

    private static long parseTime(String value) throws IOException {
        var time = SEEK_TIME.matcher(value);
        if (!time.matches()) throw invalid();
        long seconds = Long.parseLong(time.group(1)) * 3600
                + Integer.parseInt(time.group(2)) * 60 + Integer.parseInt(time.group(3));
        String fraction = time.group(4);
        return seconds * 1000 + (fraction == null ? 0 : Integer.parseInt((fraction + "00").substring(0, 3)));
    }

    static String response(Request request, Snapshot snapshot) {
        String action = request.action();
        String body = switch (action) {
            case "GetProtocolInfo" -> tag("Source", "")
                    + tag("Sink", "http-get:*:audio/wav:*,http-get:*:audio/x-wav:*");
            case "GetTransportInfo" -> tag("CurrentTransportState", state(snapshot.state()))
                    + tag("CurrentTransportStatus", snapshot.error() ? "ERROR_OCCURRED" : "OK")
                    + tag("CurrentSpeed", "1");
            case "GetPositionInfo" -> tag("Track", tracks(snapshot)) + tag("TrackDuration", time(snapshot.durationMs()))
                    + tag("TrackMetaData", "") + tag("TrackURI", "")
                    + tag("RelTime", time(snapshot.positionMs())) + tag("AbsTime", time(snapshot.positionMs()))
                    + tag("RelCount", "2147483647") + tag("AbsCount", "2147483647");
            case "GetMediaInfo" -> tag("NrTracks", tracks(snapshot))
                    + tag("MediaDuration", time(snapshot.durationMs())) + tag("CurrentURI", "")
                    + tag("CurrentURIMetaData", "") + tag("NextURI", "") + tag("NextURIMetaData", "")
                    + tag("PlayMedium", "NETWORK") + tag("RecordMedium", "NOT_IMPLEMENTED")
                    + tag("WriteStatus", "NOT_IMPLEMENTED");
            case "SetAVTransportURI", "Play", "Pause", "Stop", "Seek" -> "";
            default -> throw new IllegalArgumentException("Unknown receiver action");
        };
        String service = "GetProtocolInfo".equals(action) ? CM : AV;
        return XML + "<s:Envelope xmlns:s=\"" + SOAP + "\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + "Response xmlns:u=\"" + service + "\">"
                + body + "</u:" + action + "Response></s:Body></s:Envelope>";
    }

    private static String state(String value) {
        if (value == null) return "NO_MEDIA_PRESENT";
        return switch (value) {
            case "STOPPED", "PLAYING", "PAUSED_PLAYBACK", "TRANSITIONING", "NO_MEDIA_PRESENT" -> value;
            default -> "NO_MEDIA_PRESENT";
        };
    }

    private static String tracks(Snapshot snapshot) {
        return "NO_MEDIA_PRESENT".equals(state(snapshot.state())) ? "0" : "1";
    }

    private static String time(long milliseconds) {
        long ms = Math.max(0, milliseconds);
        String value = String.format(Locale.ROOT, "%02d:%02d:%02d",
                ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60);
        return ms % 1000 == 0 ? value : value + String.format(Locale.ROOT, ".%03d", ms % 1000);
    }

    private static String tag(String name, String value) {
        return "<" + name + ">" + value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                + "</" + name + ">";
    }

    private static IOException invalid() {
        return new IOException("Invalid UPnP SOAP request");
    }

    private static Element readXml(String text) throws IOException {
        // No DTD, declarations, comments or CDATA are needed for these messages.
        if (text.length() > MAX_XML || text.contains("<!")) throw invalid();
        SAXParserFactory factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        XmlHandler handler = new XmlHandler();
        try {
            factory.newSAXParser().parse(new InputSource(new StringReader(text)), handler);
        } catch (ParserConfigurationException | SAXException error) {
            throw invalid();
        }
        if (handler.root == null) throw invalid();
        return handler.root;
    }

    private static final class Element {
        final String namespace;
        final String name;
        final StringBuilder text = new StringBuilder();
        final List<Element> children = new ArrayList<>();

        Element(String namespace, String name) {
            this.namespace = namespace;
            this.name = name;
        }

        boolean matches(String expectedNamespace, String expectedName) {
            return namespace.equals(expectedNamespace) && name.equals(expectedName);
        }

        Element onlyChild(String expectedNamespace, String expectedName) throws IOException {
            if (children.size() != 1 || !text.toString().trim().isEmpty()
                    || !children.get(0).matches(expectedNamespace, expectedName)) throw invalid();
            return children.get(0);
        }
    }

    private static final class XmlHandler extends DefaultHandler {
        final List<Element> stack = new ArrayList<>();
        Element root;
        int count;

        @Override public void startElement(String uri, String localName, String name, Attributes attributes)
                throws SAXException {
            if (stack.size() >= 12 || ++count > 128 || attributes.getLength() > 16) {
                throw new SAXException("XML limits exceeded");
            }
            Element element = new Element(uri, localName);
            if (stack.isEmpty()) root = element;
            else stack.get(stack.size() - 1).children.add(element);
            stack.add(element);
        }

        @Override public void characters(char[] value, int start, int length) {
            if (!stack.isEmpty()) stack.get(stack.size() - 1).text.append(value, start, length);
        }

        @Override public void endElement(String uri, String localName, String name) {
            stack.remove(stack.size() - 1);
        }

        @Override public void processingInstruction(String target, String data) throws SAXException {
            throw new SAXException("Processing instructions are not accepted");
        }

        @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("External entities are not accepted");
        }
    }
}
