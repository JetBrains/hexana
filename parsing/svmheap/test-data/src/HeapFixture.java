/** Known objects for the image heap: 37 markers and one int[12345]. Both classes are initialized at build time. */
public final class HeapFixture {
    static final HeapMarker[] MARKERS = new HeapMarker[37];
    static final int[] NUMBERS = new int[12345];

    static {
        for (int i = 0; i < MARKERS.length; i++) {
            MARKERS[i] = new HeapMarker(i, "marker " + i);
        }
        for (int i = 0; i < NUMBERS.length; i++) {
            NUMBERS[i] = i * 31;
        }
    }

    /** Indexes depend on the arguments, so the analysis keeps both arrays whole. */
    public static void main(String[] args) {
        HeapMarker marker = MARKERS[args.length % MARKERS.length];
        System.out.println(marker.id + " " + marker.label + " " + NUMBERS[args.length % NUMBERS.length]);
    }
}

final class HeapMarker {
    int id;
    Object label;

    HeapMarker(int id, Object label) {
        this.id = id;
        this.label = label;
    }
}
