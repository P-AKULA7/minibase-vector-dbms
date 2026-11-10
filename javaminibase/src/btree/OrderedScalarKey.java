package btree;

import global.AttrType;
import java.util.HexFormat;

/** String keys used by named scalar indexes and their probes. */
public final class OrderedScalarKey {
    private static final HexFormat HEX = HexFormat.of();

    private OrderedScalarKey() {}

    public static StringKey encode(int type, Object value, int maxKeyBytes) {
        return switch (type) {
            case AttrType.attrInteger -> new StringKey(HEX.toHexDigits((Integer) value ^ Integer.MIN_VALUE));
            case AttrType.attrReal -> {
                float number = (Float) value;
                int bits = Float.floatToIntBits(number == 0 ? 0 : number);
                yield new StringKey(HEX.toHexDigits(bits < 0 ? ~bits : bits ^ Integer.MIN_VALUE));
            }
            case AttrType.attrString -> new StringKey(stringPrefix((String) value, maxKeyBytes - Short.BYTES));
            default -> throw new IllegalArgumentException("Expected a scalar index key");
        };
    }

    private static String stringPrefix(String value, int maxPayloadBytes) {
        int bytes = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            bytes += c >= 1 && c <= 127 ? 1 : c <= 2047 ? 2 : 3;
            if (bytes > maxPayloadBytes) return value.substring(0, i);
        }
        return value;
    }
}
