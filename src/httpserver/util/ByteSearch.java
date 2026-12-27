package httpserver.util;

/** Byte-array search helper, shared by the HTTP parser and the multipart parser. */
public final class ByteSearch {
    private ByteSearch() { }

    /** Find a sub-sequence in data starting at {@code from}; -1 if not found. */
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
