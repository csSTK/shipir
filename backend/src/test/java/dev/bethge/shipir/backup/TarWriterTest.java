package dev.bethge.shipir.backup;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class TarWriterTest {

    private static final long EIGHT_GIB = 8L * 1024 * 1024 * 1024;
    private static final int HEAD_LIMIT = 4096;

    @Test
    void writesSizeOfEightGibSoCommonsCompressReadsItAndTheFollowingEntry() throws IOException {
        assertEntryOfEightGibIsFollowedByEntry("data/big.bin");
    }

    @Test
    void writesPathAndSizeOfEightGibTogetherWhenNameIsLong() throws IOException {
        String longName = "stacks/" + "nested-directory/".repeat(8) + "big.bin";
        assertThat(longName.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(100);
        assertEntryOfEightGibIsFollowedByEntry(longName);
    }

    @Test
    void clampsNegativeMtimeToEpochSoTheArchiveStaysReadable() throws IOException {
        assertMtimeClampedAndFollowingEntryReadable(-86_400L, 0L);
    }

    @Test
    void clampsMtimeAboveTheOctalFieldToItsLimitSoTheArchiveStaysReadable() throws IOException {
        long maxMtime = 077777777777L;
        assertMtimeClampedAndFollowingEntryReadable(maxMtime + 1, maxMtime);
    }

    private static void assertMtimeClampedAndFollowingEntryReadable(long mtime, long expectedSeconds)
            throws IOException {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        TarWriter tar = new TarWriter(archive);
        byte[] first = "first".getBytes(StandardCharsets.UTF_8);
        byte[] second = "second".getBytes(StandardCharsets.UTF_8);
        tar.file("dated.txt", first.length, mtime, new ByteArrayInputStream(first));
        tar.file("after.txt", second.length, 0L, new ByteArrayInputStream(second));
        tar.finish();

        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(archive.toByteArray()))) {
            TarArchiveEntry dated = in.getNextEntry();
            assertThat(dated).isNotNull();
            assertThat(dated.getName()).isEqualTo("dated.txt");
            assertThat(dated.getLastModifiedDate().toInstant().getEpochSecond()).isEqualTo(expectedSeconds);
            assertThat(in.readAllBytes()).isEqualTo(first);

            TarArchiveEntry next = in.getNextEntry();
            assertThat(next).isNotNull();
            assertThat(next.getName()).isEqualTo("after.txt");
            assertThat(in.readAllBytes()).isEqualTo(second);
        }
    }

    /**
     * Writes an 8 GiB entry and a small entry after it. The 8 GiB content is never kept: the archive is read back
     * from the captured header bytes, a virtual run of zeros whose skip() is O(1), and the captured trailing bytes.
     */
    private static void assertEntryOfEightGibIsFollowedByEntry(String bigName) throws IOException {
        Sink sink = new Sink();
        TarWriter tar = new TarWriter(sink);

        tar.file(bigName, EIGHT_GIB, 0L, new ZeroInputStream(EIGHT_GIB));
        long contentStart = sink.written - EIGHT_GIB;
        assertThat(contentStart).isPositive().isLessThanOrEqualTo(HEAD_LIMIT);

        byte[] payload = "after the big file".getBytes(StandardCharsets.UTF_8);
        sink.keepTail = true;
        tar.file("after.txt", payload.length, 0L, new ByteArrayInputStream(payload));
        tar.finish();

        byte[] head = Arrays.copyOf(sink.head.toByteArray(), (int) contentStart);
        InputStream archive = new ZeroRunInputStream(head, EIGHT_GIB, sink.tail.toByteArray());

        try (TarArchiveInputStream in = new TarArchiveInputStream(archive)) {
            TarArchiveEntry big = in.getNextEntry();
            assertThat(big).isNotNull();
            assertThat(big.getName()).isEqualTo(bigName);
            assertThat(big.getSize()).isEqualTo(EIGHT_GIB);

            TarArchiveEntry next = in.getNextEntry();
            assertThat(next).isNotNull();
            assertThat(next.getName()).isEqualTo("after.txt");
            assertThat(next.getSize()).isEqualTo(payload.length);
            assertThat(in.readAllBytes()).isEqualTo(payload);
        }
    }

    /** Keeps the first {@link #HEAD_LIMIT} bytes and, once {@code keepTail} is set, every later byte. Counts all. */
    private static final class Sink extends OutputStream {
        final ByteArrayOutputStream head = new ByteArrayOutputStream();
        final ByteArrayOutputStream tail = new ByteArrayOutputStream();
        long written;
        boolean keepTail;

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (written < HEAD_LIMIT) {
                head.write(b, off, (int) Math.min(len, HEAD_LIMIT - written));
            }
            if (keepTail) {
                tail.write(b, off, len);
            }
            written += len;
        }
    }

    /** An InputStream of {@code length} zero bytes, generated lazily. */
    private static final class ZeroInputStream extends InputStream {
        private long remaining;

        ZeroInputStream(long length) {
            this.remaining = length;
        }

        @Override
        public int read() {
            if (remaining == 0) {
                return -1;
            }
            remaining--;
            return 0;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) {
                return 0;
            }
            if (remaining == 0) {
                return -1;
            }
            int n = (int) Math.min(len, remaining);
            Arrays.fill(b, off, off + n, (byte) 0);
            remaining -= n;
            return n;
        }
    }

    /**
     * Reads {@code prefix}, then {@code zeroCount} zero bytes, then {@code suffix}. skip() moves over the zero run
     * without producing it, so reading an 8 GiB entry costs nothing.
     */
    private static final class ZeroRunInputStream extends InputStream {
        private final byte[] prefix;
        private final long zeroCount;
        private final byte[] suffix;
        private long position;

        ZeroRunInputStream(byte[] prefix, long zeroCount, byte[] suffix) {
            this.prefix = prefix;
            this.zeroCount = zeroCount;
            this.suffix = suffix;
        }

        private long total() {
            return prefix.length + zeroCount + suffix.length;
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) {
                return 0;
            }
            if (position >= total()) {
                return -1;
            }
            int copied = 0;
            while (copied < len && position < total()) {
                if (position < prefix.length) {
                    int n = (int) Math.min(len - copied, prefix.length - position);
                    System.arraycopy(prefix, (int) position, b, off + copied, n);
                    copied += n;
                    position += n;
                } else if (position < prefix.length + zeroCount) {
                    int n = (int) Math.min(len - copied, prefix.length + zeroCount - position);
                    Arrays.fill(b, off + copied, off + copied + n, (byte) 0);
                    copied += n;
                    position += n;
                } else {
                    int start = (int) (position - prefix.length - zeroCount);
                    int n = Math.min(len - copied, suffix.length - start);
                    System.arraycopy(suffix, start, b, off + copied, n);
                    copied += n;
                    position += n;
                }
            }
            return copied;
        }

        @Override
        public long skip(long n) {
            long skipped = Math.max(0, Math.min(n, total() - position));
            position += skipped;
            return skipped;
        }
    }
}
