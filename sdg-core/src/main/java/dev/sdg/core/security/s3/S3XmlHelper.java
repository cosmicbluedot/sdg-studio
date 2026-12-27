package dev.sdg.core.security.s3;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

/**
 * XXE-hardened XML parser and serializer for S3 REST payloads (multipart upload initiation/completion,
 * ListObjectsV2, and batch DeleteObjects). Zero third-party dependencies.
 */
public final class S3XmlHelper {

    public record CompletedPart(int partNumber, String eTag) {}

    public record S3ObjectSummary(String key, long sizeBytes) {}

    public record ListObjectsResult(List<S3ObjectSummary> objects, boolean truncated, String nextContinuationToken) {}

    private S3XmlHelper() {}

    public static String parseInitiateMultipartUploadId(String xml) throws IOException {
        Document doc = parseDocument(xml);
        String uploadId = firstTagText(doc.getDocumentElement(), "UploadId");
        if (uploadId == null || uploadId.isBlank()) {
            throw new IOException("S3 CreateMultipartUpload response missing <UploadId>");
        }
        return uploadId.trim();
    }

    public static ListObjectsResult parseListObjectsV2(String xml) throws IOException {
        Document doc = parseDocument(xml);
        Element root = doc.getDocumentElement();
        boolean truncated = "true".equalsIgnoreCase(firstTagText(root, "IsTruncated"));
        String nextToken = firstTagText(root, "NextContinuationToken");

        NodeList contents = root.getElementsByTagName("Contents");
        List<S3ObjectSummary> items = new ArrayList<>(contents.getLength());
        for (int i = 0; i < contents.getLength(); i++) {
            if (!(contents.item(i) instanceof Element el)) {
                continue;
            }
            String key = firstTagText(el, "Key");
            if (key == null || key.isEmpty()) {
                continue;
            }
            String sizeStr = firstTagText(el, "Size");
            long size = 0L;
            if (sizeStr != null && !sizeStr.isBlank()) {
                try {
                    size = Long.parseLong(sizeStr.trim());
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid S3 object <Size>: " + sizeStr, e);
                }
            }
            items.add(new S3ObjectSummary(key, size));
        }
        return new ListObjectsResult(List.copyOf(items), truncated, nextToken);
    }

    public static String parseFirstErrorMessage(String xml) {
        if (xml == null || xml.isBlank() || !xml.contains("<Error")) {
            return null;
        }
        try {
            Document doc = parseDocument(xml);
            Element root = doc.getDocumentElement();
            if ("Error".equals(root.getTagName())) {
                return formatError(root);
            }
            NodeList errors = root.getElementsByTagName("Error");
            if (errors.getLength() > 0 && errors.item(0) instanceof Element errEl) {
                return formatError(errEl);
            }
            return null;
        } catch (IOException ignored) {
            return null;
        }
    }

    public static String buildCompleteMultipartUploadXml(List<CompletedPart> parts) {
        if (parts == null || parts.isEmpty()) {
            throw new IllegalArgumentException("CompleteMultipartUpload requires at least one part.");
        }
        StringBuilder sb = new StringBuilder("<CompleteMultipartUpload>");
        for (CompletedPart part : parts) {
            sb.append("<Part><PartNumber>").append(part.partNumber()).append("</PartNumber><ETag>")
                    .append(escapeXml(part.eTag())).append("</ETag></Part>");
        }
        sb.append("</CompleteMultipartUpload>");
        return sb.toString();
    }

    public static String buildDeleteObjectsXml(List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            throw new IllegalArgumentException("DeleteObjects requires at least one key.");
        }
        StringBuilder sb = new StringBuilder("<Delete><Quiet>true</Quiet>");
        for (String key : keys) {
            sb.append("<Object><Key>").append(escapeXml(key)).append("</Key></Object>");
        }
        sb.append("</Delete>");
        return sb.toString();
    }

    public static String escapeXml(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    static Document parseDocument(String xml) throws IOException {
        if (xml == null || xml.isBlank()) {
            throw new IOException("Empty S3 XML response");
        }
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            DocumentBuilder builder = dbf.newDocumentBuilder();
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to parse S3 XML response: " + e.getMessage(), e);
        }
    }

    private static String firstTagText(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        if (nodes.getLength() == 0) {
            return null;
        }
        return nodes.item(0).getTextContent();
    }

    private static String formatError(Element errEl) {
        String code = firstTagText(errEl, "Code");
        String msg = firstTagText(errEl, "Message");
        if (code != null && msg != null) return code + ": " + msg;
        if (msg != null) return msg;
        return code != null ? code : "Unknown S3 XML error";
    }
}
