package org.rlplayer.android;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class ReceiverSoapChecks {
    private static final String AV = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final String CM = "urn:schemas-upnp-org:service:ConnectionManager:1";
    private static final String SOAP = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String ZERO = "<InstanceID>0</InstanceID>";

    public static void main(String[] args) throws IOException {
        String description = ReceiverSoap.description("13572468-aaaa-bbbb-cccc-123456789abc", "/local-token/");
        contains(description, "MediaRenderer:1</deviceType>", "<friendlyName>RLPlayer Android</friendlyName>",
                "<UDN>uuid:13572468-aaaa-bbbb-cccc-123456789abc</UDN>",
                "<controlURL>/local-token/av</controlURL>", "<controlURL>/local-token/cm</controlURL>");

        String metadata = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><item id=\"0\" parentID=\"-1\" restricted=\"1\">"
                + "<dc:title>室内乐 &amp; Piano</dc:title><res>http://192.168.1.2/media.wav</res></item></DIDL-Lite>";
        String uri = "http://192.168.1.2:8417/stream.wav?token=local&sequence=2";
        ReceiverSoap.Request request = parse(false, "SetAVTransportURI", set(uri, metadata));
        require(request.equals(new ReceiverSoap.Request("SetAVTransportURI", uri, "室内乐 & Piano", -1)),
                "URI and DIDL title");
        require(parse(false, "SetAVTransportURI", set(uri, "")).title().isEmpty(), "optional title");
        require(parse(false, "Seek", ZERO + "<Unit>REL_TIME</Unit><Target>01:02:03.4</Target>").seekMs() == 3_723_400,
                "relative seek timestamp");
        parse(false, "Play", ZERO + "<Speed>1</Speed>");
        parse(false, "Pause", ZERO);
        parse(false, "Stop", ZERO);

        ReceiverSoap.Snapshot snapshot = new ReceiverSoap.Snapshot("PAUSED_PLAYBACK", 2_350, 65_000, false);
        String transport = ReceiverSoap.response(parse(false, "GetTransportInfo", ZERO), snapshot);
        contains(transport, "GetTransportInfoResponse", "<CurrentTransportState>PAUSED_PLAYBACK</CurrentTransportState>",
                "<CurrentTransportStatus>OK</CurrentTransportStatus>");
        contains(ReceiverSoap.response(parse(false, "GetTransportInfo", ZERO),
                new ReceiverSoap.Snapshot("STOPPED", 0, 0, true)), "ERROR_OCCURRED");
        contains(ReceiverSoap.response(parse(false, "GetPositionInfo", ZERO), snapshot),
                "<TrackDuration>00:01:05</TrackDuration>", "<RelTime>00:00:02.350</RelTime>", "<TrackURI></TrackURI>");
        contains(ReceiverSoap.response(parse(false, "GetMediaInfo", ZERO), snapshot),
                "<MediaDuration>00:01:05</MediaDuration>", "<CurrentURI></CurrentURI>");
        contains(ReceiverSoap.response(parse(true, "GetProtocolInfo", ""), snapshot),
                "http-get:*:audio/wav:*", "http-get:*:audio/x-wav:*");
        String reply = ReceiverSoap.response(request, snapshot);
        contains(reply, "SetAVTransportURIResponse");
        require(!reply.contains("token") && !reply.contains("Piano") && !reply.contains("192.168"), "reply privacy");

        reject(false, AV + "#Stop", envelope(AV, "Pause", ZERO));
        reject(true, AV + "#Stop", envelope(AV, "Stop", ZERO));
        reject(false, AV + "#Play", envelope(AV, "Play", ZERO + "<Speed>2</Speed>"));
        reject(false, AV + "#Stop", envelope(AV, "Stop", "<InstanceID>1</InstanceID>"));
        reject(false, AV + "#Stop", envelope(AV, "Stop", ZERO + ZERO));
        reject(false, AV + "#Stop", envelope(AV, "Stop", ZERO + "<Other/>"));
        reject(false, AV + "#Other", envelope(AV, "Other", ZERO));
        reject(false, AV + "#Seek", envelope(AV, "Seek", ZERO + "<Unit>ABS_TIME</Unit><Target>0:00:01</Target>"));
        reject(false, AV + "#Seek", envelope(AV, "Seek", ZERO + "<Unit>REL_TIME</Unit><Target>0:00:60</Target>"));
        reject(false, AV + "#SetAVTransportURI", envelope(AV, "SetAVTransportURI", set("file:///private", "")));
        reject(false, AV + "#SetAVTransportURI", envelope(AV, "SetAVTransportURI",
                set(uri, "<!DOCTYPE DIDL-Lite SYSTEM \"https://example.invalid/external\">" + metadata)));
        reject(false, AV + "#Stop", "<!DOCTYPE s:Envelope [<!ENTITY data SYSTEM \"file:///nonexistent\">]>"
                + envelope(AV, "Stop", "<InstanceID>&data;</InstanceID>"));
        reject(false, AV + "#Stop", envelope(AV, "Stop", ZERO + "<x>".repeat(13) + "</x>".repeat(13)));
        reject(false, AV + "#Stop", envelope(AV, "Stop", ZERO + " ".repeat(32768)));
        System.out.println("PASS ReceiverSoapChecks");
    }

    private static String set(String uri, String didl) {
        return ZERO + "<CurrentURI>" + escape(uri) + "</CurrentURI>"
                + "<CurrentURIMetaData>" + escape(didl) + "</CurrentURIMetaData>";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String envelope(String namespace, String action, String inner) {
        return "<s:Envelope xmlns:s=\"" + SOAP + "\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + " xmlns:u=\"" + namespace + "\">"
                + inner + "</u:" + action + "></s:Body></s:Envelope>";
    }

    private static ReceiverSoap.Request parse(boolean cm, String action, String inner) throws IOException {
        String service = cm ? CM : AV;
        return ReceiverSoap.parse(cm, "\"" + service + "#" + action + "\"",
                envelope(service, action, inner).getBytes(StandardCharsets.UTF_8));
    }

    private static void reject(boolean cm, String header, String xml) {
        try {
            ReceiverSoap.parse(cm, header, xml.getBytes(StandardCharsets.UTF_8));
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Accepted invalid " + header);
    }

    private static void contains(String text, String... parts) {
        for (String part : parts) require(text.contains(part), "Missing " + part);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
