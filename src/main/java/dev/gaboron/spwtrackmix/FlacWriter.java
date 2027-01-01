package dev.gaboron.spwtrackmix;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Lossless 24-bit stereo FLAC encoder (RFC 9639) supporting constant, verbatim,
 * and fixed-predictor subframes with partitioned Rice residual coding.
 */
final class FlacWriter implements AutoCloseable {
    static final int BLOCK_SIZE = 4096;
    static final String TARGET_EXISTS_MESSAGE = "目标文件已存在，未覆盖";
    private static final int BITS_PER_SAMPLE = 24;
    private static final int CHANNELS = 2;
    private static final int STREAMINFO_LENGTH = 34;
    private static final int MIN_FRAME_SIZE_OFFSET = 12;
    private static final int MAX_FRAME_SIZE_OFFSET = 15;
    private static final int MD5_OFFSET = 26;
    private static final int MAX_PARTITION_ORDER = 4;
    private static final int MAX_FIXED_ORDER = 4;
    private static final double PCM24_SCALE = 8_388_607.0;
    private static final byte[] VENDOR = "SPW Track Mix".getBytes(StandardCharsets.UTF_8);

    private static final int[] CRC8_TABLE = buildCrc8Table();
    private static final int[] CRC16_TABLE = buildCrc16Table();

    private final Path destination;
    private final Path pending;
    private final FileChannel channel;
    private final boolean overwriteExisting;
    private final Io io;
    private final int sampleRate;
    private final long totalFrames;
    private final int streamBlockSize;
    private final int sampleRateCode;
    private final MessageDigest md5;
    private final int[] left = new int[BLOCK_SIZE];
    private final int[] right = new int[BLOCK_SIZE];
    private final int[] residuals = new int[BLOCK_SIZE];
    private final int[] riceParams = new int[1 << MAX_PARTITION_ORDER];
    private final int[] bestRiceParams = new int[1 << MAX_PARTITION_ORDER];
    private final byte[] md5Buffer = new byte[BLOCK_SIZE * CHANNELS * 3];
    private final BitWriter bits = new BitWriter(BLOCK_SIZE * CHANNELS * 4 + 128);
    private int buffered;
    private int frameNumber;
    private long writtenFrames;
    private int minFrameSize = Integer.MAX_VALUE;
    private int maxFrameSize;
    private boolean finished;
    private boolean closed;

    FlacWriter(Path destination, int sampleRate, long totalFrames, String title) throws IOException {
        this(destination, sampleRate, totalFrames, AudioMetadata.ofTitle(title));
    }

    FlacWriter(Path destination, int sampleRate, long totalFrames, AudioMetadata metadata) throws IOException {
        this(destination, sampleRate, totalFrames, metadata, true, Io.DEFAULT);
    }

    FlacWriter(Path destination, int sampleRate, long totalFrames, AudioMetadata metadata, boolean overwriteExisting)
            throws IOException {
        this(destination, sampleRate, totalFrames, metadata, overwriteExisting, Io.DEFAULT);
    }

    FlacWriter(Path destination, int sampleRate, long totalFrames, AudioMetadata metadata, Io io) throws IOException {
        this(destination, sampleRate, totalFrames, metadata, true, io);
    }

    FlacWriter(Path destination, int sampleRate, long totalFrames, AudioMetadata metadata, boolean overwriteExisting,
               Io io) throws IOException {
        if (sampleRate < 8000 || sampleRate > 384000) {
            throw new IllegalArgumentException("不支持的 FLAC 采样率: " + sampleRate);
        }
        if (totalFrames <= 0 || totalFrames > 0xF_FFFF_FFFFL) {
            throw new IllegalArgumentException("无效的 FLAC 帧数: " + totalFrames);
        }
        this.destination = destination.toAbsolutePath().normalize();
        this.overwriteExisting = overwriteExisting;
        this.sampleRate = sampleRate;
        this.totalFrames = totalFrames;
        this.streamBlockSize = (int) Math.min(BLOCK_SIZE, totalFrames);
        this.sampleRateCode = sampleRateCode(sampleRate);
        try {
            this.md5 = MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        this.io = io;
        if (!overwriteExisting && Files.exists(this.destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(TARGET_EXISTS_MESSAGE);
        }
        Path parent = this.destination.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        this.pending = Files.createTempFile(parent, ".trackmix-export-", ".pending");
        FileChannel opened = null;
        try {
            opened = io.open(pending);
            this.channel = opened;
            writeStreamHeader(metadata == null ? AudioMetadata.EMPTY : metadata);
        } catch (Throwable error) {
            try {
                if (opened != null && opened.isOpen()) {
                    opened.close();
                }
            } catch (IOException closeError) {
                error.addSuppressed(closeError);
            } finally {
                cleanupPending();
            }
            throw error;
        }
    }

    void writeFrames(float[] stereoPcm, int frames) throws IOException {
        if (closed || finished) {
            throw new IllegalStateException("FLAC writer is closed");
        }
        if (frames < 0 || frames * CHANNELS > stereoPcm.length) {
            throw new IllegalArgumentException("Invalid PCM slice");
        }
        if (writtenFrames + buffered + frames > totalFrames) {
            throw new IOException("导出音频超出预期长度");
        }
        int offset = 0;
        while (offset < frames) {
            int copy = Math.min(BLOCK_SIZE - buffered, frames - offset);
            for (int i = 0; i < copy; i++) {
                int index = (offset + i) * 2;
                left[buffered + i] = toPcm24(stereoPcm[index]);
                right[buffered + i] = toPcm24(stereoPcm[index + 1]);
            }
            buffered += copy;
            offset += copy;
            if (buffered == BLOCK_SIZE) {
                try {
                    flushBlock();
                } catch (Throwable error) {
                    abort(error);
                    throw error;
                }
            }
        }
    }

    void finish() throws IOException {
        if (finished) {
            return;
        }
        if (closed) {
            throw new IllegalStateException("FLAC writer is closed");
        }
        try {
            if (buffered > 0) {
                flushBlock();
            }
            if (writtenFrames != totalFrames) {
                throw new IOException("导出音频帧数不完整");
            }
            int minSize = minFrameSize == Integer.MAX_VALUE ? 0 : minFrameSize;
            ByteBuffer patch = ByteBuffer.allocate(6);
            putInt24(patch, minSize);
            putInt24(patch, maxFrameSize);
            patch.flip();
            writeAt(patch, MIN_FRAME_SIZE_OFFSET);
            writeAt(ByteBuffer.wrap(md5.digest()), MD5_OFFSET);
            channel.force(false);
            channel.close();
            if (overwriteExisting) {
                try {
                    io.move(pending, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException fallback) {
                    io.move(pending, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                // Omit ATOMIC_MOVE on Windows because the JDK maps it to MOVEFILE_REPLACE_EXISTING even without
                // REPLACE_EXISTING. A plain same-directory move fails atomically if the target appeared concurrently.
                try {
                    io.move(pending, destination);
                } catch (FileAlreadyExistsException exists) {
                    throw new IOException(TARGET_EXISTS_MESSAGE, exists);
                }
            }
            finished = true;
            closed = true;
        } catch (Throwable error) {
            abort(error);
            throw error;
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (channel != null && channel.isOpen()) {
                channel.close();
            }
        } catch (IOException ignored) {
            // Closing after an error or cancellation.
        } finally {
            if (!finished) {
                cleanupPending();
            }
        }
    }

    private void abort(Throwable error) {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (channel != null && channel.isOpen()) {
                channel.close();
            }
        } catch (IOException closeError) {
            error.addSuppressed(closeError);
        } finally {
            if (!finished) {
                cleanupPending();
            }
        }
    }

    private void cleanupPending() {
        try {
            Files.deleteIfExists(pending);
        } catch (IOException ignored) {
            // Best-effort cleanup of our temporary export file.
        }
    }

    interface Io {
        Io DEFAULT = new Io() {
            @Override
            public FileChannel open(Path pending) throws IOException {
                return FileChannel.open(pending, StandardOpenOption.READ, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING);
            }

            @Override
            public void move(Path source, Path target, CopyOption... options) throws IOException {
                Files.move(source, target, options);
            }
        };

        FileChannel open(Path pending) throws IOException;

        void move(Path source, Path target, CopyOption... options) throws IOException;
    }

    private void writeStreamHeader(AudioMetadata metadata) throws IOException {
        var encodedComments = new java.util.ArrayList<byte[]>(metadata.comments().size());
        long commentPayloadBytes = 4L + VENDOR.length + 4L;
        for (AudioMetadata.Comment comment : metadata.comments()) {
            if (!AudioMetadata.isValidVorbisKey(comment.key())) {
                continue;
            }
            byte[] entry = (comment.key() + "=" + comment.value()).getBytes(StandardCharsets.UTF_8);
            long needed = 4L + entry.length;
            if (commentPayloadBytes + needed > AudioMetadata.MAX_BLOCK_BYTES) {
                continue;
            }
            encodedComments.add(entry);
            commentPayloadBytes += needed;
        }
        var extraBlocks = new java.util.ArrayList<AudioMetadata.MetadataBlock>(metadata.blocks().size());
        for (AudioMetadata.MetadataBlock block : metadata.blocks()) {
            if (block.type() >= 1 && block.type() <= 126 && block.data().length > 0
                    && block.data().length <= AudioMetadata.MAX_BLOCK_BYTES) {
                extraBlocks.add(block);
            }
        }
        boolean hasComment = !encodedComments.isEmpty();
        boolean hasAnyFollowing = hasComment || !extraBlocks.isEmpty();

        ByteBuffer header = ByteBuffer.allocate(4 + 4 + STREAMINFO_LENGTH).order(ByteOrder.BIG_ENDIAN);
        header.put((byte) 'f').put((byte) 'L').put((byte) 'a').put((byte) 'C');
        header.put((byte) (hasAnyFollowing ? 0 : 0x80));
        putInt24(header, STREAMINFO_LENGTH);
        header.putShort((short) streamBlockSize);
        header.putShort((short) streamBlockSize);
        putInt24(header, 0);
        putInt24(header, 0);
        long packed = ((long) sampleRate << 44)
                | ((long) (CHANNELS - 1) << 41)
                | ((long) (BITS_PER_SAMPLE - 1) << 36)
                | (totalFrames & 0xF_FFFF_FFFFL);
        header.putLong(packed);
        header.position(header.position() + 16);
        header.flip();
        writeFully(header);

        if (hasComment) {
            int length = (int) commentPayloadBytes;
            ByteBuffer block = ByteBuffer.allocate(4 + length).order(ByteOrder.LITTLE_ENDIAN);
            block.put((byte) ((extraBlocks.isEmpty() ? 0x80 : 0) | 4));
            block.put((byte) (length >>> 16));
            block.put((byte) (length >>> 8));
            block.put((byte) length);
            block.putInt(VENDOR.length);
            block.put(VENDOR);
            block.putInt(encodedComments.size());
            for (byte[] entry : encodedComments) {
                block.putInt(entry.length);
                block.put(entry);
            }
            block.flip();
            writeFully(block);
        }

        for (int i = 0; i < extraBlocks.size(); i++) {
            AudioMetadata.MetadataBlock extra = extraBlocks.get(i);
            byte[] data = extra.data();
            boolean isLast = i == extraBlocks.size() - 1;
            ByteBuffer blockHeader = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN);
            blockHeader.put((byte) ((isLast ? 0x80 : 0) | extra.type()));
            putInt24(blockHeader, data.length);
            blockHeader.flip();
            writeFully(blockHeader);
            writeFully(ByteBuffer.wrap(data));
        }
    }

    private void flushBlock() throws IOException {
        int count = buffered;
        buffered = 0;

        int md5Len = 0;
        for (int i = 0; i < count; i++) {
            int l = left[i];
            int r = right[i];
            md5Buffer[md5Len++] = (byte) l;
            md5Buffer[md5Len++] = (byte) (l >>> 8);
            md5Buffer[md5Len++] = (byte) (l >>> 16);
            md5Buffer[md5Len++] = (byte) r;
            md5Buffer[md5Len++] = (byte) (r >>> 8);
            md5Buffer[md5Len++] = (byte) (r >>> 16);
        }
        md5.update(md5Buffer, 0, md5Len);

        bits.reset();
        writeFrameHeader(count);
        writeSubframe(left, count);
        writeSubframe(right, count);
        bits.alignToByte();
        int crc16 = crc16(bits.buffer, bits.size);
        bits.writeByte(crc16 >>> 8);
        bits.writeByte(crc16);

        int frameSize = bits.size;
        minFrameSize = Math.min(minFrameSize, frameSize);
        maxFrameSize = Math.max(maxFrameSize, frameSize);
        writeFully(ByteBuffer.wrap(bits.buffer, 0, frameSize));
        frameNumber++;
        writtenFrames += count;
    }

    private void writeFrameHeader(int count) {
        bits.writeBits(0x3FFE, 14);
        bits.writeBits(0, 1);
        bits.writeBits(0, 1); // Fixed-blocksize strategy

        int blockCode;
        if (count == BLOCK_SIZE) {
            blockCode = 0b1100; // 4096 samples
        } else if (count <= 256) {
            blockCode = 0b0110; // 8-bit (blockSize - 1)
        } else {
            blockCode = 0b0111; // 16-bit (blockSize - 1)
        }
        bits.writeBits(blockCode, 4);
        bits.writeBits(sampleRateCode, 4);
        bits.writeBits(0b0001, 4); // Independent stereo (left, right)
        bits.writeBits(0b110, 3);  // 24 bits per sample
        bits.writeBits(0, 1);

        writeUtf8(frameNumber);
        if (blockCode == 0b0110) {
            bits.writeByte(count - 1);
        } else if (blockCode == 0b0111) {
            bits.writeByte((count - 1) >>> 8);
            bits.writeByte(count - 1);
        }
        bits.writeByte(crc8(bits.buffer, bits.size));
    }

    private void writeSubframe(int[] samples, int count) {
        if (isConstant(samples, count)) {
            bits.writeByte(0); // type = CONSTANT (000000), no wasted bits
            bits.writeSigned(samples[0], BITS_PER_SAMPLE);
            return;
        }

        long verbatimBits = 8L + (long) count * BITS_PER_SAMPLE;
        int bestOrder = -1;
        int bestPartitionOrder = 0;
        boolean bestFiveBit = false;
        long bestBits = verbatimBits;
        int maxOrder = Math.min(MAX_FIXED_ORDER, count);

        for (int order = 0; order <= maxOrder; order++) {
            computeFoldedResiduals(samples, count, order);
            for (int partOrder = 0; partOrder <= MAX_PARTITION_ORDER; partOrder++) {
                int partitions = 1 << partOrder;
                if ((count & (partitions - 1)) != 0) {
                    break;
                }
                int partSize = count >> partOrder;
                if (partSize < order || partSize == 0) {
                    continue;
                }
                long cost = 8L + (long) order * BITS_PER_SAMPLE + 2 + 4;
                boolean fiveBit = false;
                int start = order;
                for (int part = 0; part < partitions; part++) {
                    int end = (part + 1) * partSize;
                    cost += planPartition(start, end, part);
                    fiveBit |= riceParams[part] > 14;
                    start = end;
                }
                // All partitions share the parameter width. If every winner fits
                // in four bits, restricting the search to four bits changes none.
                cost += partitions * (fiveBit ? 5 : 4);
                if (cost < bestBits) {
                    System.arraycopy(riceParams, 0, bestRiceParams, 0, partitions);
                    bestBits = cost;
                    bestOrder = order;
                    bestPartitionOrder = partOrder;
                    bestFiveBit = fiveBit;
                }
            }
        }

        if (bestOrder < 0) {
            bits.writeByte(1 << 1); // type = VERBATIM (000001)
            for (int i = 0; i < count; i++) {
                bits.writeSigned(samples[i], BITS_PER_SAMPLE);
            }
            return;
        }

        computeFoldedResiduals(samples, count, bestOrder);
        bits.writeByte((8 + bestOrder) << 1); // type = FIXED (001000..001100)
        for (int i = 0; i < bestOrder; i++) {
            bits.writeSigned(samples[i], BITS_PER_SAMPLE);
        }
        bits.writeBits(bestFiveBit ? 1 : 0, 2);
        bits.writeBits(bestPartitionOrder, 4);

        int partitions = 1 << bestPartitionOrder;
        int partSize = count >> bestPartitionOrder;
        int paramBits = bestFiveBit ? 5 : 4;
        int index = bestOrder;
        for (int part = 0; part < partitions; part++) {
            int n = part == 0 ? partSize - bestOrder : partSize;
            int k = bestRiceParams[part];
            bits.writeBits(k, paramBits);
            for (int i = 0; i < n; i++) {
                int u = residuals[index + i];
                bits.writeUnary(u >>> k);
                if (k > 0) {
                    bits.writeBits(u & ((1 << k) - 1), k);
                }
            }
            index += n;
        }
    }

    private static boolean isConstant(int[] samples, int count) {
        int first = samples[0];
        for (int i = 1; i < count; i++) {
            if (samples[i] != first) {
                return false;
            }
        }
        return true;
    }

    private void computeFoldedResiduals(int[] samples, int count, int order) {
        switch (order) {
            case 0 -> System.arraycopy(samples, 0, residuals, 0, count);
            case 1 -> {
                for (int i = 1; i < count; i++) {
                    residuals[i] = samples[i] - samples[i - 1];
                }
            }
            case 2 -> {
                for (int i = 2; i < count; i++) {
                    residuals[i] = samples[i] - 2 * samples[i - 1] + samples[i - 2];
                }
            }
            case 3 -> {
                for (int i = 3; i < count; i++) {
                    residuals[i] = samples[i] - 3 * samples[i - 1] + 3 * samples[i - 2] - samples[i - 3];
                }
            }
            case 4 -> {
                for (int i = 4; i < count; i++) {
                    residuals[i] = samples[i] - 4 * samples[i - 1] + 6 * samples[i - 2]
                            - 4 * samples[i - 3] + samples[i - 4];
                }
            }
            default -> throw new IllegalArgumentException("Invalid fixed order: " + order);
        }
        for (int i = order; i < count; i++) {
            int r = residuals[i];
            residuals[i] = (r << 1) ^ (r >> 31);
        }
    }

    private long planPartition(int start, int end, int part) {
        int length = end - start;
        long sum = 0;
        for (int i = start; i < end; i++) {
            sum += residuals[i];
        }
        if (sum == 0) {
            riceParams[part] = 0;
            return length;
        }

        // With 24-bit samples and order <= 4, folded residuals are below
        // 2^28, so the largest candidate (guess + 2) never exceeds 29.
        int guess = Math.max(0, 63 - Long.numberOfLeadingZeros(sum / length));
        int low = Math.max(0, guess - 1);
        long cost0 = (long) length * (1 + low);
        long cost1 = cost0 + length;
        long cost2 = cost1 + length;
        long cost3 = cost2 + length;
        for (int i = start; i < end; i++) {
            int quotient = residuals[i] >>> low;
            cost0 += quotient;
            cost1 += quotient >>> 1;
            cost2 += quotient >>> 2;
            cost3 += quotient >>> 3;
        }

        // Preserve the smaller parameter on ties. Guess zero only considers 0..2.
        int k = low;
        long best = cost0;
        if (cost1 < best) {
            best = cost1;
            k = low + 1;
        }
        if (cost2 < best) {
            best = cost2;
            k = low + 2;
        }
        if (guess > 0 && cost3 < best) {
            best = cost3;
            k = low + 3;
        }
        riceParams[part] = k;
        return best;
    }

    private void writeUtf8(int value) {
        if (value < 0x80) {
            bits.writeByte(value);
        } else if (value < 0x800) {
            bits.writeByte(0xC0 | (value >>> 6));
            bits.writeByte(0x80 | (value & 0x3F));
        } else if (value < 0x10000) {
            bits.writeByte(0xE0 | (value >>> 12));
            bits.writeByte(0x80 | ((value >>> 6) & 0x3F));
            bits.writeByte(0x80 | (value & 0x3F));
        } else if (value < 0x200000) {
            bits.writeByte(0xF0 | (value >>> 18));
            bits.writeByte(0x80 | ((value >>> 12) & 0x3F));
            bits.writeByte(0x80 | ((value >>> 6) & 0x3F));
            bits.writeByte(0x80 | (value & 0x3F));
        } else {
            bits.writeByte(0xF8 | (value >>> 24));
            bits.writeByte(0x80 | ((value >>> 18) & 0x3F));
            bits.writeByte(0x80 | ((value >>> 12) & 0x3F));
            bits.writeByte(0x80 | ((value >>> 6) & 0x3F));
            bits.writeByte(0x80 | (value & 0x3F));
        }
    }

    private void writeFully(ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private void writeAt(ByteBuffer buffer, long position) throws IOException {
        while (buffer.hasRemaining()) {
            position += channel.write(buffer, position);
        }
    }

    static int toPcm24(float sample) {
        if (!Float.isFinite(sample)) {
            return 0;
        }
        return (int) Math.round((double) Math.clamp(sample, -1.0f, 1.0f) * PCM24_SCALE);
    }

    private static int sampleRateCode(int rate) {
        return switch (rate) {
            case 88200 -> 1;
            case 176400 -> 2;
            case 192000 -> 3;
            case 8000 -> 4;
            case 16000 -> 5;
            case 22050 -> 6;
            case 24000 -> 7;
            case 32000 -> 8;
            case 44100 -> 9;
            case 48000 -> 10;
            case 96000 -> 11;
            default -> 0;
        };
    }

    private static void putInt24(ByteBuffer buffer, int value) {
        buffer.put((byte) (value >>> 16));
        buffer.put((byte) (value >>> 8));
        buffer.put((byte) value);
    }

    static int crc8(byte[] data, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            crc = CRC8_TABLE[(crc ^ (data[i] & 0xFF)) & 0xFF];
        }
        return crc;
    }

    static int crc16(byte[] data, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            crc = ((crc << 8) ^ CRC16_TABLE[((crc >>> 8) ^ (data[i] & 0xFF)) & 0xFF]) & 0xFFFF;
        }
        return crc;
    }

    private static int[] buildCrc8Table() {
        var table = new int[256];
        for (int i = 0; i < 256; i++) {
            int crc = i;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80) != 0 ? ((crc << 1) ^ 0x07) & 0xFF : (crc << 1) & 0xFF;
            }
            table[i] = crc;
        }
        return table;
    }

    private static int[] buildCrc16Table() {
        var table = new int[256];
        for (int i = 0; i < 256; i++) {
            int crc = i << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x8005) & 0xFFFF : (crc << 1) & 0xFFFF;
            }
            table[i] = crc;
        }
        return table;
    }

    private static final class BitWriter {
        byte[] buffer;
        int size;
        private long accumulator;
        private int bitCount;

        BitWriter(int capacity) {
            buffer = new byte[capacity];
        }

        void reset() {
            size = 0;
            accumulator = 0;
            bitCount = 0;
        }

        void writeBits(long value, int count) {
            if (count == 0) {
                return;
            }
            long mask = count == 64 ? -1L : (1L << count) - 1;
            accumulator = (accumulator << count) | (value & mask);
            bitCount += count;
            while (bitCount >= 8) {
                bitCount -= 8;
                ensureCapacity(1);
                buffer[size++] = (byte) (accumulator >>> bitCount);
            }
        }

        void writeSigned(int value, int count) {
            writeBits(value, count);
        }

        void writeByte(int value) {
            if (bitCount == 0) {
                ensureCapacity(1);
                buffer[size++] = (byte) value;
            } else {
                writeBits(value & 0xFF, 8);
            }
        }

        void writeUnary(int zeros) {
            int remaining = zeros;
            while (remaining >= 32) {
                writeBits(0, 32);
                remaining -= 32;
            }
            if (remaining > 0) {
                writeBits(0, remaining);
            }
            writeBits(1, 1);
        }

        void alignToByte() {
            if (bitCount > 0) {
                writeBits(0, 8 - bitCount);
            }
        }

        private void ensureCapacity(int extra) {
            if (size + extra > buffer.length) {
                byte[] grown = new byte[Math.max(buffer.length * 2, size + extra)];
                System.arraycopy(buffer, 0, grown, 0, size);
                buffer = grown;
            }
        }
    }
}
