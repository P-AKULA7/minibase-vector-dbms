package commands;

import global.Vector100Dtype;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Streaming reader for the Phase II data file. Each row has one line per field. */
final class VectorDataFile implements AutoCloseable {
    static final int INTEGER = 1;
    static final int REAL = 2;
    static final int STRING = 3;
    static final int VECTOR = 4;

    final int[] codes;
    private final Path path;
    private final BufferedReader reader;
    private long lineNumber;

    VectorDataFile(Path path) throws IOException {
        this.path = path;
        reader = Files.newBufferedReader(path, StandardCharsets.UTF_8);
        try {
            int fields = Integer.parseInt(requireLine("field count").strip());
            if (fields < 1 || fields > Short.MAX_VALUE) {
                throw new IllegalArgumentException("field count is out of range");
            }
            String[] header = words(requireLine("field types"));
            if (header.length != fields) {
                throw new IllegalArgumentException("expected " + fields + " field type codes");
            }
            codes = new int[fields];
            for (int i = 0; i < fields; i++) {
                codes[i] = Integer.parseInt(header[i]);
                if (codes[i] < INTEGER || codes[i] > VECTOR) {
                    throw new IllegalArgumentException("field type codes must be 1, 2, 3, or 4");
                }
            }
        } catch (IOException | RuntimeException failure) {
            try {
                close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof IOException io) throw io;
            throw invalid(failure.getMessage(), failure);
        }
    }

    Object[] next() throws IOException {
        String value = readLine();
        if (value == null) return null;
        Object[] row = new Object[codes.length];
        for (int i = 0; i < codes.length; i++) {
            if (i > 0) value = requireLine("field " + (i + 1) + " of the current row");
            try {
                row[i] = parseValue(codes[i], value);
            } catch (IllegalArgumentException failure) {
                throw invalid("field " + (i + 1) + " has an invalid value (" + failure.getMessage() + ")",
                        failure);
            }
        }
        return row;
    }

    record Deletion(int field, Object value) {}

    Deletion nextDeletion() throws IOException {
        String line = readLine();
        if (line == null) return null;
        line = line.stripLeading();
        int separator = 0;
        while (separator < line.length() && !Character.isWhitespace(line.charAt(separator))) separator++;
        try {
            if (separator == line.length()) throw new IllegalArgumentException("expected a field and a value");
            int field = Integer.parseInt(line.substring(0, separator));
            if (field < 1 || field > codes.length) throw new IllegalArgumentException("unknown field " + field);
            return new Deletion(field, parseValue(codes[field - 1], line.substring(separator + 1)));
        } catch (IllegalArgumentException failure) {
            throw invalid(failure.getMessage(), failure);
        }
    }

    static Object parseValue(int code, String value) {
        return switch (code) {
            case INTEGER -> Integer.parseInt(value.strip());
            case REAL -> parseReal(value);
            case STRING -> value;
            case VECTOR -> parseVector(value);
            default -> throw new IllegalArgumentException("Unknown field type");
        };
    }

    static Vector100Dtype parseVector(String text) {
        String[] values = words(text);
        if (values.length != Vector100Dtype.DIMENSIONS) {
            throw new IllegalArgumentException("a vector needs exactly 100 coordinates");
        }
        int[] coordinates = new int[values.length];
        for (int i = 0; i < values.length; i++) coordinates[i] = Integer.parseInt(values[i]);
        return new Vector100Dtype(coordinates);
    }

    private static float parseReal(String text) {
        float value = Float.parseFloat(text.strip());
        if (!Float.isFinite(value)) throw new IllegalArgumentException("real value must be finite");
        return value;
    }

    /** The payload length used by MiniBase's DataOutputStream.writeUTF. */
    static int stringBytes(String value) {
        int bytes = 0;
        for (int i = 0; i < value.length(); i++) {
            bytes += stringBytes(value.charAt(i));
            if (bytes > Short.MAX_VALUE) break;
        }
        return bytes;
    }

    static int stringBytes(char c) {
        if (c >= 1 && c <= 127) return 1;
        return c <= 2047 ? 2 : 3;
    }

    private static String[] words(String text) {
        String trimmed = text.strip();
        return trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
    }

    private String readLine() throws IOException {
        lineNumber++;
        return reader.readLine();
    }

    private String requireLine(String name) throws IOException {
        String line = readLine();
        if (line == null) throw invalid("expected " + name, null);
        return line;
    }

    private IOException invalid(String detail, Exception cause) {
        return new IOException(path + " at line " + lineNumber + ": " + detail, cause);
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }
}
