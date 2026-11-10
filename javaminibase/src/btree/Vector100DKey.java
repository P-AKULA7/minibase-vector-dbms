package btree;

import global.Vector100Dtype;
import java.util.Objects;

/** The original vector stored with a row address in the LSH forest. */
public final class Vector100DKey extends KeyClass {
    private final Vector100Dtype value;

    public Vector100DKey(Vector100Dtype value) {
        this.value = Objects.requireNonNull(value, "vector key");
    }

    public Vector100Dtype getKey() {
        return value;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Vector100DKey key && value.squaredDistanceTo(key.value) == 0;
    }

    @Override
    public int hashCode() {
        int hash = 1;
        for (int i = 0; i < Vector100Dtype.DIMENSIONS; i++) {
            hash = 31 * hash + value.get(i);
        }
        return hash;
    }
}
