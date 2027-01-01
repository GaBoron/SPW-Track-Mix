package dev.gaboron.spwtrackmix;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Targeted fault-injection checks verifying FlacWriter resource release,
 * temporary file cleanup, and preservation of existing destination files
 * across initialization, write, cancellation, and final replacement failures.
 */
final class FlacWriterFaultChecks {
    private static final byte[] EXISTING_TARGET_BYTES =
            "existing-flac-target-must-remain-intact".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws Exception {
        run();
        System.out.println("FlacWriter fault-injection checks verified.");
    }

    static void run() throws Exception {
        Path temp = Files.createTempDirectory("spw-track-mix-flac-fault-").toAbsolutePath().normalize();
        try {
            checkInitOpenFailure(temp);
            checkInitHeaderWriteFailure(temp);
            checkInitHeaderWriteAndCloseFailure(temp);
            checkWriteFrameFailure(temp);
            checkCancelBeforeFinish(temp);
            checkFinishIncompleteFramesFailure(temp);
            checkFinishPatchWriteFailure(temp);
            checkFinishForceFailure(temp);
            checkFinishCloseFailure(temp);
            checkFinishMoveDirectFailure(temp);
            checkFinishMoveFallbackFailure(temp);
            checkFinishMoveFallbackSuccess(temp);
            checkNoOverwriteRejectsExistingAtInit(temp);
            checkNoOverwritePreservesConcurrentTargetAtFinish(temp);
            checkNoOverwriteSucceedsWhenAbsent(temp);
        } finally {
            deleteTree(temp);
        }
    }

    private static void checkInitOpenFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("init-open-fail"));
        Path target = writeExistingTarget(dir);
        FlacWriter.Io io = new FlacWriter.Io() {
            @Override
            public FileChannel open(Path pending) throws IOException {
                throw new IOException("simulated open failure");
            }

            @Override
            public void move(Path source, Path destination, CopyOption... options) throws IOException {
                Files.move(source, destination, options);
            }
        };
        IOException error = expectIoFailure(
                () -> new FlacWriter(target, 48000, 128, AudioMetadata.ofTitle("InitOpen"), io),
                "simulated open failure");
        require(error.getSuppressed().length == 0, "unexpected suppressed error on open failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkInitHeaderWriteFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("init-header-fail"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending).failWriteOnCall(1, "simulated header write failure");
                    openedChannel.set(channel);
                    return channel;
                },
                Files::move);
        expectIoFailure(
                () -> new FlacWriter(target, 48000, 128, AudioMetadata.ofTitle("InitHeader"), io),
                "simulated header write failure");
        assertChannelClosed(openedChannel.get(), "constructor header write failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkInitHeaderWriteAndCloseFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("init-header-close-fail"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending)
                            .failWriteOnCall(1, "simulated header write failure")
                            .failClose("simulated close failure");
                    openedChannel.set(channel);
                    return channel;
                },
                Files::move);
        IOException error = expectIoFailure(
                () -> new FlacWriter(target, 48000, 128, AudioMetadata.ofTitle("InitHeaderClose"), io),
                "simulated header write failure");
        require(error.getSuppressed().length == 1
                        && "simulated close failure".equals(error.getSuppressed()[0].getMessage()),
                "expected close failure to be attached as suppressed");
        assertChannelClosed(openedChannel.get(), "constructor header+close failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkWriteFrameFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("write-frame-fail"));
        Path target = writeExistingTarget(dir);
        int totalFrames = FlacWriter.BLOCK_SIZE + 64;
        float[] pcm = samplePcm(FlacWriter.BLOCK_SIZE);
        var openedChannel = new AtomicReference<FaultChannel>();
        // Header with empty metadata performs 1 writeFully call; the 2nd write is the first flushed audio frame.
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending).failWriteOnCall(2, "simulated frame write failure");
                    openedChannel.set(channel);
                    return channel;
                },
                Files::move);
        expectIoFailure(() -> {
            try (var writer = new FlacWriter(target, 48000, totalFrames, AudioMetadata.EMPTY, io)) {
                writer.writeFrames(pcm, FlacWriter.BLOCK_SIZE);
            }
        }, "simulated frame write failure");
        assertChannelClosed(openedChannel.get(), "frame write failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkCancelBeforeFinish(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("cancel"));
        Path target = writeExistingTarget(dir);
        int totalFrames = FlacWriter.BLOCK_SIZE + 128;
        float[] pcm = samplePcm(FlacWriter.BLOCK_SIZE);
        var openedChannel = new AtomicReference<FaultChannel>();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending);
                    openedChannel.set(channel);
                    return channel;
                },
                Files::move);
        FlacWriter closedWriter;
        try (var writer = new FlacWriter(target, 48000, totalFrames, AudioMetadata.ofTitle("Cancel"), io)) {
            closedWriter = writer;
            writer.writeFrames(pcm, FlacWriter.BLOCK_SIZE);
            // Cancelled before finish().
        }
        assertChannelClosed(openedChannel.get(), "cancellation");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
        expectIllegalState(() -> closedWriter.writeFrames(samplePcm(1), 1));
        expectIllegalState(closedWriter::finish);
    }

    private static void checkFinishIncompleteFramesFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("finish-incomplete"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending);
                    openedChannel.set(channel);
                    return channel;
                },
                Files::move);
        expectIoFailure(() -> {
            try (var writer = new FlacWriter(target, 48000, 256, AudioMetadata.EMPTY, io)) {
                writer.writeFrames(samplePcm(128), 128);
                writer.finish();
            }
        }, "导出音频帧数不完整");
        assertChannelClosed(openedChannel.get(), "incomplete finish");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkFinishPatchWriteFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("finish-patch-fail"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending)
                            .failPositionalWrite("simulated patch write failure");
                    openedChannel.set(channel);
                    return channel;
                },
                Files::move);
        expectIoFailure(() -> {
            var writer = new FlacWriter(target, 48000, 128, AudioMetadata.EMPTY, io);
            writer.writeFrames(samplePcm(128), 128);
            // Intentionally do not rely on try-with-resources to verify finish() releases resources itself.
            writer.finish();
        }, "simulated patch write failure");
        assertChannelClosed(openedChannel.get(), "finish patch write failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkFinishForceFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("finish-force-fail"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending).failForce("simulated force failure");
                    openedChannel.set(channel);
                    return channel;
                },
                Files::move);
        expectIoFailure(() -> {
            try (var writer = new FlacWriter(target, 48000, 128, AudioMetadata.EMPTY, io)) {
                writer.writeFrames(samplePcm(128), 128);
                writer.finish();
            }
        }, "simulated force failure");
        assertChannelClosed(openedChannel.get(), "finish force failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkFinishCloseFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("finish-close-fail"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending).failClose("simulated finish close failure");
                    openedChannel.set(channel);
                    return channel;
                },
                Files::move);
        expectIoFailure(() -> {
            try (var writer = new FlacWriter(target, 48000, 128, AudioMetadata.EMPTY, io)) {
                writer.writeFrames(samplePcm(128), 128);
                writer.finish();
            }
        }, "simulated finish close failure");
        assertChannelClosed(openedChannel.get(), "finish close failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkFinishMoveDirectFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("finish-move-direct-fail"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        var moveCalls = new AtomicInteger();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending);
                    openedChannel.set(channel);
                    return channel;
                },
                (source, destination, options) -> {
                    moveCalls.incrementAndGet();
                    throw new IOException("simulated move failure");
                });
        expectIoFailure(() -> {
            var writer = new FlacWriter(target, 48000, 128, AudioMetadata.EMPTY, io);
            writer.writeFrames(samplePcm(128), 128);
            writer.finish();
        }, "simulated move failure");
        require(moveCalls.get() == 1, "direct move failure must not retry non-atomic move");
        assertChannelClosed(openedChannel.get(), "finish direct move failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkFinishMoveFallbackFailure(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("finish-move-fallback-fail"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        var moveCalls = new AtomicInteger();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending);
                    openedChannel.set(channel);
                    return channel;
                },
                (source, destination, options) -> {
                    int call = moveCalls.incrementAndGet();
                    if (call == 1) {
                        require(Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE),
                                "first move must request ATOMIC_MOVE");
                        throw new AtomicMoveNotSupportedException(source.toString(), destination.toString(),
                                "simulated atomic move unsupported");
                    }
                    throw new IOException("simulated fallback move failure");
                });
        expectIoFailure(() -> {
            try (var writer = new FlacWriter(target, 48000, 128, AudioMetadata.EMPTY, io)) {
                writer.writeFrames(samplePcm(128), 128);
                writer.finish();
            }
        }, "simulated fallback move failure");
        require(moveCalls.get() == 2, "expected atomic move followed by fallback move");
        assertChannelClosed(openedChannel.get(), "finish fallback move failure");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkFinishMoveFallbackSuccess(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("finish-move-fallback-ok"));
        Path target = writeExistingTarget(dir);
        var openedChannel = new AtomicReference<FaultChannel>();
        var moveCalls = new AtomicInteger();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending);
                    openedChannel.set(channel);
                    return channel;
                },
                (source, destination, options) -> {
                    if (moveCalls.incrementAndGet() == 1) {
                        throw new AtomicMoveNotSupportedException(source.toString(), destination.toString(),
                                "simulated atomic move unsupported");
                    }
                    Files.move(source, destination, options);
                });
        try (var writer = new FlacWriter(target, 48000, 128, AudioMetadata.ofTitle("FallbackOK"), io)) {
            writer.writeFrames(samplePcm(128), 128);
            writer.finish();
        }
        require(moveCalls.get() == 2, "expected atomic move followed by successful fallback move");
        assertChannelClosed(openedChannel.get(), "finish fallback move success");
        assertNoPendingFiles(dir);
        byte[] replaced = Files.readAllBytes(target);
        require(replaced.length > 4 && replaced[0] == 'f' && replaced[1] == 'L'
                        && replaced[2] == 'a' && replaced[3] == 'C',
                "target file was not replaced with valid FLAC stream");
    }

    private static void checkNoOverwriteRejectsExistingAtInit(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("no-overwrite-init"));
        Path target = writeExistingTarget(dir);
        expectIoFailure(
                () -> new FlacWriter(target, 48000, 128, AudioMetadata.EMPTY, false),
                FlacWriter.TARGET_EXISTS_MESSAGE);
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkNoOverwritePreservesConcurrentTargetAtFinish(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("no-overwrite-concurrent"));
        Path target = dir.resolve("appeared.flac");
        var openedChannel = new AtomicReference<FaultChannel>();
        var moveOptions = new AtomicReference<CopyOption[]>();
        FlacWriter.Io io = customIo(
                pending -> {
                    FaultChannel channel = FaultChannel.open(pending);
                    openedChannel.set(channel);
                    return channel;
                },
                (source, destination, options) -> {
                    moveOptions.set(options);
                    Files.move(source, destination, options);
                });
        expectIoFailure(() -> {
            try (var writer = new FlacWriter(target, 48000, 128, AudioMetadata.EMPTY, false, io)) {
                writer.writeFrames(samplePcm(128), 128);
                // Simulate another process or earlier queued job creating the target before finalization.
                Files.write(target, EXISTING_TARGET_BYTES);
                writer.finish();
            }
        }, FlacWriter.TARGET_EXISTS_MESSAGE);
        require(moveOptions.get() != null && moveOptions.get().length == 0,
                "no-overwrite move must omit REPLACE_EXISTING and ATOMIC_MOVE");
        assertChannelClosed(openedChannel.get(), "concurrent target appearance");
        assertNoPendingFiles(dir);
        assertTargetIntact(target);
    }

    private static void checkNoOverwriteSucceedsWhenAbsent(Path root) throws Exception {
        Path dir = Files.createDirectory(root.resolve("no-overwrite-absent"));
        Path target = dir.resolve("fresh.flac");
        try (var writer = new FlacWriter(target, 48000, 128, AudioMetadata.ofTitle("Fresh"), false)) {
            writer.writeFrames(samplePcm(128), 128);
            writer.finish();
        }
        assertNoPendingFiles(dir);
        byte[] written = Files.readAllBytes(target);
        require(written.length > 4 && written[0] == 'f' && written[1] == 'L'
                        && written[2] == 'a' && written[3] == 'C',
                "fresh no-overwrite export did not produce a valid FLAC stream");
    }

    @FunctionalInterface
    private interface OpenAction {
        FileChannel open(Path pending) throws IOException;
    }

    @FunctionalInterface
    private interface MoveAction {
        void move(Path source, Path destination, CopyOption... options) throws IOException;
    }

    @FunctionalInterface
    private interface IoRunnable {
        void run() throws IOException;
    }

    private static FlacWriter.Io customIo(OpenAction openAction, MoveAction moveAction) {
        return new FlacWriter.Io() {
            @Override
            public FileChannel open(Path pending) throws IOException {
                return openAction.open(pending);
            }

            @Override
            public void move(Path source, Path destination, CopyOption... options) throws IOException {
                moveAction.move(source, destination, options);
            }
        };
    }

    private static Path writeExistingTarget(Path dir) throws IOException {
        Path target = dir.resolve("existing.flac");
        Files.write(target, EXISTING_TARGET_BYTES);
        return target;
    }

    private static float[] samplePcm(int frames) {
        var pcm = new float[frames * 2];
        for (int i = 0; i < frames; i++) {
            float sample = (float) Math.sin(2 * Math.PI * i / 32.0) * 0.25f;
            pcm[i * 2] = sample;
            pcm[i * 2 + 1] = -sample;
        }
        return pcm;
    }

    private static IOException expectIoFailure(IoRunnable action, String expectedMessage) {
        try {
            action.run();
        } catch (IOException error) {
            require(expectedMessage.equals(error.getMessage()),
                    "unexpected IOException message: " + error.getMessage());
            return error;
        }
        throw new AssertionError("Expected IOException: " + expectedMessage);
    }

    private static void expectIllegalState(IoRunnable action) throws IOException {
        try {
            action.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalStateException");
    }

    private static void assertChannelClosed(FaultChannel channel, String context) {
        require(channel != null, "channel was never opened for " + context);
        require(!channel.isOpen() && !channel.delegate.isOpen(),
                "channel remained open after " + context);
    }

    private static void assertNoPendingFiles(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            require(entries.noneMatch(path -> path.getFileName().toString().startsWith(".trackmix-export-")),
                    "leftover .pending file found in " + dir);
        }
    }

    private static void assertTargetIntact(Path target) throws IOException {
        require(Files.exists(target), "existing target file disappeared: " + target);
        require(Arrays.equals(EXISTING_TARGET_BYTES, Files.readAllBytes(target)),
                "existing target file was modified: " + target);
    }

    private static void deleteTree(Path root) throws IOException {
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /**
     * Wraps a real FileChannel so Windows file-locking semantics remain active
     * while individual I/O calls can be fault-injected deterministically.
     */
    private static final class FaultChannel extends FileChannel {
        final FileChannel delegate;
        private int writeCalls;
        private int failWriteCall = -1;
        private String failWriteMessage;
        private String failPositionalWriteMessage;
        private String failForceMessage;
        private String failCloseMessage;

        private FaultChannel(FileChannel delegate) {
            this.delegate = delegate;
        }

        static FaultChannel open(Path pending) throws IOException {
            return new FaultChannel(FileChannel.open(pending, StandardOpenOption.READ,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING));
        }

        FaultChannel failWriteOnCall(int callNumber, String message) {
            this.failWriteCall = callNumber;
            this.failWriteMessage = message;
            return this;
        }

        FaultChannel failPositionalWrite(String message) {
            this.failPositionalWriteMessage = message;
            return this;
        }

        FaultChannel failForce(String message) {
            this.failForceMessage = message;
            return this;
        }

        FaultChannel failClose(String message) {
            this.failCloseMessage = message;
            return this;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            return delegate.read(dst);
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            return delegate.read(dsts, offset, length);
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            writeCalls++;
            if (writeCalls == failWriteCall) {
                throw new IOException(failWriteMessage);
            }
            return delegate.write(src);
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            return delegate.write(srcs, offset, length);
        }

        @Override
        public long position() throws IOException {
            return delegate.position();
        }

        @Override
        public FileChannel position(long newPosition) throws IOException {
            delegate.position(newPosition);
            return this;
        }

        @Override
        public long size() throws IOException {
            return delegate.size();
        }

        @Override
        public FileChannel truncate(long size) throws IOException {
            delegate.truncate(size);
            return this;
        }

        @Override
        public void force(boolean metaData) throws IOException {
            if (failForceMessage != null) {
                throw new IOException(failForceMessage);
            }
            delegate.force(metaData);
        }

        @Override
        public long transferTo(long position, long count, WritableByteChannel target) throws IOException {
            return delegate.transferTo(position, count, target);
        }

        @Override
        public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException {
            return delegate.transferFrom(src, position, count);
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            return delegate.read(dst, position);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            if (failPositionalWriteMessage != null) {
                throw new IOException(failPositionalWriteMessage);
            }
            return delegate.write(src, position);
        }

        @Override
        public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
            return delegate.map(mode, position, size);
        }

        @Override
        public FileLock lock(long position, long size, boolean shared) throws IOException {
            return delegate.lock(position, size, shared);
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return delegate.tryLock(position, size, shared);
        }

        @Override
        protected void implCloseChannel() throws IOException {
            delegate.close();
            if (failCloseMessage != null) {
                throw new IOException(failCloseMessage);
            }
        }
    }
}
