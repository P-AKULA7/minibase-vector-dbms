package global;

public final class Vector100Dtype {
    public static final int DIMENSIONS = 100;
    private final int[] coordinates;

    public Vector100Dtype(int[] values) {
        if (values == null || values.length != DIMENSIONS) {
            throw new IllegalArgumentException("A vector needs exactly 100 coordinates.");
        }

        coordinates = values.clone();
        for (int value : coordinates) {
            if (value < -10_000 || value > 10_000) {
                throw new IllegalArgumentException("Coordinates must be between -10000 and 10000.");
            }
        }
    }

    public int get(int index) {
        return coordinates[index];
    }

    public long squaredDistanceTo(Vector100Dtype other) {
        long sum = 0;

        for (int i = 0; i < DIMENSIONS; i++) {
            long difference = (long) get(i) - other.get(i);
            sum += difference * difference;
        }

        return sum;
    }
}