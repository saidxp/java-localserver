package httpserver.util;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Minimal multipart/form-data parser used by the upload handler. */
public final class MultipartParser {

    public static final class Part {
        public String fieldName;
        public String fileName;
        public String contentType;
        public byte[] content;
    }

    private MultipartParser() { }

    public static List<Part> parse(byte[] body, String boundary) {
        List<Part> parts = new ArrayList<>();
        byte[] delim = ("--" + boundary).getBytes(StandardCharsets.UTF_8);
        int i;
        int start = indexOf(body, delim, 0);
        if (start < 0) return parts;
        i = start + delim.length;
        while (true) {
            // skip CRLF or closing "--" after boundary
            if (i + 1 < body.length && body[i] == '-' && body[i + 1] == '-') break; // final
            if (i + 1 < body.length && body[i] == '\r' && body[i + 1] == '\n') i += 2;
            int next = indexOf(body, delim, i);
            if (next < 0) break;
            // section is body[i .. next-2] (strip trailing CRLF before delimiter)
            int sectionEnd = next;
            if (sectionEnd - 2 >= i && body[sectionEnd - 2] == '\r' && body[sectionEnd - 1] == '\n') sectionEnd -= 2;
            byte[] section = Arrays.copyOfRange(body, i, sectionEnd);
            parts.add(parsePart(section));
            i = next + delim.length;
        }
        return parts;
    }

    private static Part parsePart(byte[] section) {
        Part p = new Part();
        int sep = indexOf(section, new byte[]{'\r', '\n', '\r', '\n'}, 0);
        int bodyStart;
        String headers;
        if (sep >= 0) {
            headers = new String(section, 0, sep, StandardCharsets.UTF_8);
            bodyStart = sep + 4;
        } else {
            int lf = indexOf(section, new byte[]{'\n', '\n'}, 0);
            if (lf < 0) {
                headers = "";
                bodyStart = 0;
            } else {
                headers = new String(section, 0, lf, StandardCharsets.UTF_8);
                bodyStart = lf + 2;
            }
        }
        p.content = Arrays.copyOfRange(section, bodyStart, section.length);
        for (String line : headers.split("\r?\n")) {
            String lower = line.toLowerCase();
            if (lower.startsWith("content-disposition:")) {
                p.fieldName = dispAttr(line, "name");
                p.fileName = dispAttr(line, "filename");
            } else if (lower.startsWith("content-type:")) {
                p.contentType = line.substring(line.indexOf(':') + 1).trim();
            }
        }
        return p;
    }

    private static String dispAttr(String dispositionLine, String attr) {
        String marker = attr + "=";
        int idx = dispositionLine.indexOf(marker);
        if (idx < 0) return null;
        int eq = idx + marker.length();
        if (eq >= dispositionLine.length()) return null;
        if (dispositionLine.charAt(eq) == '"') {
            int end = dispositionLine.indexOf('"', eq + 1);
            return end < 0 ? null : dispositionLine.substring(eq + 1, end);
        }
        int end = eq;
        while (end < dispositionLine.length() && dispositionLine.charAt(end) != ';') end++;
        return dispositionLine.substring(eq, end).trim();
    }

    public static int indexOf(byte[] data, byte[] seq, int from) {
        outer:
        for (int i = from; i <= data.length - seq.length; i++) {
            for (int j = 0; j < seq.length; j++) {
                if (data[i + j] != seq[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
