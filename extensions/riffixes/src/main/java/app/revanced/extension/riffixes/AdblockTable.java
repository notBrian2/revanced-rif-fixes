package app.revanced.extension.riffixes;

import java.util.Arrays;

/**
 * The lines of a generated list, looked up by word. Keeps only numbers next to the list's own strings: a map of
 * the 100,000 words in them would take tens of megabytes. No Android classes, so it can be tested on a PC.
 */
final class AdblockTable {
    private static final long HASH_START = 0xcbf29ce484222325L;
    private static final long HASH_PRIME = 0x100000001b3L;
    /** The low bits of a key hold the line number and a flag, the rest the word's hash. */
    private static final int LINE_BITS = 20;
    private static final long LINE_MASK = (1L << LINE_BITS) - 1;

    private final String[] chunks;
    /** Where each line starts: chunk number, then 16 bits of position. A chunk has under 65536 characters. */
    private final int[] lines;
    private long[] keys = new long[1024];
    private int size;

    /** @param chunks lines that each end in a newline, never split over two chunks */
    AdblockTable(String[] chunks) {
        this.chunks = chunks;
        int count = 0;
        for (String chunk : chunks) {
            for (int i = chunk.indexOf('\n'); i >= 0; i = chunk.indexOf('\n', i + 1)) {
                count++;
            }
        }
        lines = new int[count];
        int n = 0;
        for (int c = 0; c < chunks.length; c++) {
            String chunk = chunks[c];
            for (int start = 0; start < chunk.length(); start = chunk.indexOf('\n', start) + 1) {
                lines[n++] = c << 16 | start;
            }
        }
    }

    int count() {
        return lines.length;
    }

    String line(int line) {
        String chunk = chunk(line);
        int start = start(line);
        return chunk.substring(start, chunk.indexOf('\n', start));
    }

    String chunk(int line) {
        return chunks[lines[line] >>> 16];
    }

    int start(int line) {
        return lines[line] & 0xffff;
    }

    /** Files a line under a word. Call {@link #finish} after the last one. */
    void add(long hash, int line, boolean flag) {
        if (size == keys.length) {
            keys = Arrays.copyOf(keys, size * 2);
        }
        keys[size++] = hash & ~LINE_MASK | (long) line << 1 | (flag ? 1 : 0);
    }

    void finish() {
        keys = Arrays.copyOf(keys, size);
        Arrays.sort(keys);
    }

    /** First entry of a word. Entries follow each other while {@link #is} says so. */
    int find(long hash) {
        int at = Arrays.binarySearch(keys, hash & ~LINE_MASK);
        return at < 0 ? ~at : at;
    }

    boolean is(int entry, long hash) {
        return entry < keys.length && (keys[entry] & ~LINE_MASK) == (hash & ~LINE_MASK);
    }

    int lineOf(int entry) {
        return (int) (keys[entry] & LINE_MASK) >> 1;
    }

    boolean flagOf(int entry) {
        return (keys[entry] & 1) != 0;
    }

    static long hash(CharSequence text) {
        return hash(text, 0, text.length());
    }

    static long hash(CharSequence text, int start, int end) {
        long hash = HASH_START;
        for (int i = start; i < end; i++) {
            hash = (hash ^ text.charAt(i)) * HASH_PRIME;
        }
        // The low bits are cut off, so mix them into the high ones.
        return hash ^ hash << 32;
    }
}
