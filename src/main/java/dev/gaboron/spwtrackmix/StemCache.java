package dev.gaboron.spwtrackmix;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.function.Supplier;

final class StemCache implements AutoCloseable {
    static final int FLOATS_PER_FRAME = MixSettings.STEMS * 2;
    static final int BYTES_PER_FRAME = FLOATS_PER_FRAME * Float.BYTES;
    static final int MAX_WINDOW_FRAMES = 192_000;
    private static final int MAGIC = 0x58494d54;
    private static final int JEMA_METADATA_VERSION = 1;
    private static final int JEMA_METADATA_BYTES = 2 * Integer.BYTES + MixSettings.STEMS * Float.BYTES
            + LoudnessProfile.BYTES;
    private static final int CHUNK_BYTES = BYTES_PER_FRAME * 16384;
    private static final System.Logger LOG = System.getLogger(StemCache.class.getName());
    private volatile Path root;
    private final Recycler recycler;
    private final JemaCodec jema;
    private final HashMap<String, Integer> pinnedDigests = new HashMap<>();

    @FunctionalInterface
    interface Recycler {
        void recycle(Path path) throws IOException;
    }

    StemCache(Path root, Recycler recycler) {
        this(root, root.toAbsolutePath().normalize().resolveSibling("codec"), recycler);
    }

    StemCache(Path root, Path codecDirectory, Recycler recycler) {
        this.root = root.toAbsolutePath().normalize();
        this.recycler = recycler;
        this.jema = new JemaCodec(codecDirectory);
    }

    Path root() {
        return root;
    }

    synchronized void changeRoot(Path directory) {
        root = directory.toAbsolutePath().normalize();
    }

    @FunctionalInterface
    interface Fingerprint {
        String read(Path path) throws IOException;
    }

    record Identity(Path path, Object fileKey, long length, FileTime modified, boolean pcm, String digest) {
        static Identity readLegacy(Path source) throws IOException {
            return read(source, false, Identity::fileDigest);
        }

        static Identity read(Path source, Fingerprint fingerprint) throws IOException {
            return read(source, true, fingerprint);
        }

        private static Identity read(Path source, boolean pcm, Fingerprint fingerprint) throws IOException {
            Path path = source.toAbsolutePath().normalize();
            BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class);
            if (!before.isRegularFile() || before.size() == 0) {
                throw new IOException("本地音频文件不可读");
            }
            var identity = new Identity(path, before.fileKey(), before.size(), before.lastModifiedTime(),
                    pcm, fingerprint.read(path));
            if (!identity.current()) {
                throw new IOException("音频文件已变更");
            }
            return identity;
        }

        private static String fileDigest(Path path) throws IOException {
            var digest = sha256();
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[256 * 1024];
                for (int size; (size = input.read(buffer)) >= 0;) {
                    checkInterrupted();
                    digest.update(buffer, 0, size);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        }

        boolean current() throws IOException {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            return attrs.isRegularFile() && attrs.size() == length && attrs.lastModifiedTime().equals(modified)
                    && java.util.Objects.equals(attrs.fileKey(), fileKey);
        }

        Identity confirm(Fingerprint fingerprint) throws IOException {
            if (current()) return this;
            if (pcm && fingerprint != null) {
                var observed = read(path, fingerprint);
                if (digest.equals(observed.digest)) return observed;
            }
            throw new IOException("音频文件已变更");
        }
    }

    record Entry(Path path, int rate, int frames, float[] peaks, LoudnessProfile loudness, boolean quick) {
        Entry {
            peaks = peaks.clone();
        }

        @Override
        public float[] peaks() {
            return peaks.clone();
        }

        float peak(int track) {
            return peaks[track];
        }
    }

    record Window(Entry entry, int start, float[] samples) {
        boolean covers(long position, int frames) {
            return position >= start && position - start <= samples.length / FLOATS_PER_FRAME - frames;
        }

        int end() {
            return start + samples.length / FLOATS_PER_FRAME;
        }
    }

    record CachedTrack(String digest, String title, long bytes, FileTime lastUsed, boolean quick, boolean standard) {
        String displayName() {
            return title.isBlank() ? "旧缓存 " + digest.substring(0, 12) : title;
        }
    }

    record Lookup(Entry entry, String legacyDigest) {}

    Entry lookup(Identity id) throws IOException {
        return lookup(id, "");
    }

    Entry lookup(Identity id, String title) throws IOException {
        return lookupTrack(id, title).entry;
    }

    synchronized Lookup lookupTrack(Identity id, String title) throws IOException {
        IOException failure = null;
        var files = entries();
        String legacyDigest = null;
        if (id.pcm && files.stream().map(CacheFileName::parse).anyMatch(name -> !name.pcm())
                && files.stream().map(CacheFileName::parse).noneMatch(name -> matches(name, id) && !name.quick())) {
            String fileDigest = Identity.readLegacy(id.path).digest;
            if (!id.current()) throw new IOException("音频文件已变更");
            if (upgradeLegacy(files, id, title, fileDigest)) files = entries();
            if (files.stream().map(CacheFileName::parse).anyMatch(name -> !name.pcm() && name.digest().equals(fileDigest))) {
                legacyDigest = fileDigest;
            }
        }
        // Prefer the standard result and use the most recent file if duplicates exist.
        var candidates = files.stream().filter(path -> matches(CacheFileName.parse(path), id))
                .sorted(Comparator.comparing((Path path) -> CacheFileName.parse(path).quick())
                .thenComparing(StemCache::lastUsed, Comparator.reverseOrder())).toList();
        for (Path candidate : candidates) {
            try {
                Path path = nameCacheFile(candidate, title);
                Entry entry = readJema(path);
                Files.setLastModifiedTime(path, FileTime.from(Instant.now()));
                return new Lookup(entry, legacyDigest);
            } catch (IOException error) {
                checkInterrupted();
                if (failure == null) failure = error;
            }
        }
        if (failure != null) throw failure;
        return new Lookup(null, legacyDigest);
    }

    private static boolean matches(CacheFileName name, Identity id) {
        return name.model().equals(CacheFileName.CURRENT_MODEL) && name.pcm() == id.pcm && name.digest().equals(id.digest);
    }

    private static boolean upgradeLegacy(List<Path> files, Identity id, String title, String legacyDigest)
            throws IOException {
        // The old key proves which file produced the stems. A matching title alone would be ambiguous.
        var legacy = files.stream().filter(file -> {
            var name = CacheFileName.parse(file);
            return !name.pcm() && name.model().equals(CacheFileName.CURRENT_MODEL) && name.digest().equals(legacyDigest);
        }).sorted(Comparator.comparing(StemCache::lastUsed).reversed()).toList();
        if (legacy.isEmpty()) return false;
        var existing = new java.util.HashSet<Boolean>();
        for (Path file : files) {
            var name = CacheFileName.parse(file);
            if (matches(name, id)) existing.add(name.quick());
        }
        boolean upgraded = false;
        for (Path file : legacy) {
            var name = CacheFileName.parse(file);
            if (existing.contains(name.quick())) continue;
            var replacement = new CacheFileName(null, name.model(), true, name.quick(), id.digest);
            try {
                Files.move(file, file.resolveSibling(replacement.forTitle(title.isBlank() ? name.title() : title)));
                existing.add(name.quick());
                upgraded = true;
            } catch (FileAlreadyExistsException concurrent) {
                // Another instance may have already upgraded this cache.
                upgraded = true;
            }
        }
        return upgraded;
    }

    Entry publish(Identity id, int rate, int frames, Path raw, Path original, Path staging, long limit, boolean quick)
            throws IOException {
        return publish(id, "", rate, frames, raw, original, staging, limit, quick);
    }

    Entry publish(Identity id, String title, int rate, int frames, Path raw, Path original, Path staging, long limit,
                  boolean quick) throws IOException {
        return publish(id, title, rate, frames, raw, original, staging, limit, quick, new PythonEngine.Task(ignored -> {}));
    }

    Entry publish(Identity id, String title, int rate, int frames, Path raw, Path original, Path staging, long limit,
                  boolean quick, PythonEngine.Task task) throws IOException {
        return publish(id, title, rate, frames, raw, original, staging, limit, quick, task, null);
    }

    Entry publish(Identity id, String title, int rate, int frames, Path raw, Path original, Path staging, long limit,
                  boolean quick, PythonEngine.Task task, Fingerprint fingerprint) throws IOException {
        id = id.confirm(fingerprint);
        long dataBytes = (long) frames * BYTES_PER_FRAME;
        if (frames <= 0 || rate < 8000 || rate > 384000 || Files.size(raw) != dataBytes || (original != null
                && Files.size(original) != (long) frames * AudioFormat.FLOAT_FRAME_BYTES)) {
            throw new IOException("分离输出不完整");
        }
        if (!id.digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid source identity");
        var name = new CacheFileName(null, CacheFileName.CURRENT_MODEL, id.pcm, quick, id.digest);
        Path target = root.resolve(name.forTitle(title));
        Files.createDirectories(target.getParent());
        Path pending = staging.resolve("completed.jema");
        ByteBuffer metadata = ordered(JEMA_METADATA_BYTES);
        try (var input = FileChannel.open(raw, StandardOpenOption.READ);
             var reference = original == null ? null : FileChannel.open(original, StandardOpenOption.READ)) {
            var peaks = new float[MixSettings.STEMS];
            var analysis = new LoudnessProfile.Analysis(rate);
            scan(input, dataBytes, peaks, analysis, reference, task);
            metadata.putInt(MAGIC).putInt(JEMA_METADATA_VERSION);
            for (float peak : peaks) {
                metadata.putFloat(peak);
            }
            analysis.result().write(metadata);
        }
        jema.encode(raw, pending, rate, frames, metadata.array(), task);
        task.stage("cache");
        long bytes = Files.size(pending);
        if (bytes > limit) {
            throw new IOException("缓存上限不足以保存这首歌");
        }
        Entry encoded = readJema(pending);
        if (encoded.rate != rate || encoded.frames != frames) {
            throw new IOException("JEMA 缓存长度或格式无效");
        }

        synchronized (this) {
            checkInterrupted();
            if (!root.equals(target.getParent())) {
                throw new IOException("缓存目录已变更");
            }
            id.confirm(fingerprint);
            var replaced = new java.util.HashSet<Path>();
            for (Path file : entries()) {
                var existing = CacheFileName.parse(file);
                if (existing.key().equals(name.key())) replaced.add(file);
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !replaced.contains(target)) {
                throw new IOException("缓存文件名已被占用");
            }
            evictEntries(limit - bytes, replaced, null);
            for (Path file : replaced) recycle(file);
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
        }
        return new Entry(target, rate, frames, encoded.peaks, encoded.loudness, quick);
    }

    AudioMetadata readMetadata(Path source) throws IOException {
        return jema.readTags(source.toAbsolutePath().normalize());
    }

    Window readWindow(Entry entry, int start, int frames) throws IOException {
        if (start < 0 || frames <= 0 || frames > MAX_WINDOW_FRAMES || frames > entry.frames - start) {
            throw new IOException("音轨缓存帧范围无效");
        }
        var data = ByteBuffer.wrap(jema.readFrames(entry.path, entry.rate, entry.frames, start, frames))
                .order(ByteOrder.LITTLE_ENDIAN);
        var samples = new float[frames * FLOATS_PER_FRAME];
        data.asFloatBuffer().get(samples);
        for (float sample : samples) {
            if (!Float.isFinite(sample)) {
                throw new IOException("音轨缓存含有无效样本");
            }
        }
        return new Window(entry, start, samples);
    }

    synchronized long size() throws IOException {
        long total = 0;
        for (Path file : entries()) {
            total += Files.size(file);
        }
        return total;
    }

    synchronized List<CachedTrack> catalog(String namedDigest, String title) throws IOException {
        var groups = new HashMap<String, CachedTrack>();
        for (Path file : entries()) {
            var name = CacheFileName.parse(file);
            var info = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            String digest = name.digest();
            boolean quick = name.quick();
            groups.merge(digest, new CachedTrack(digest, name.title(), info.size(), info.lastModifiedTime(), quick, !quick),
                    (first, second) -> new CachedTrack(digest, first.title.isBlank() ? second.title : first.title,
                            first.bytes + second.bytes,
                            first.lastUsed.compareTo(second.lastUsed) >= 0 ? first.lastUsed : second.lastUsed,
                            first.quick || second.quick, first.standard || second.standard));
        }
        var titles = readTitles(root);
        var updated = new Properties();
        updated.putAll(titles);
        updated.keySet().retainAll(groups.keySet());
        if (namedDigest != null && groups.containsKey(namedDigest) && !title.isBlank()) {
            updated.setProperty(namedDigest, title);
        }
        if (!titles.equals(updated)) {
            try {
                writeTitles(root, updated);
            } catch (IOException error) {
                LOG.log(System.Logger.Level.WARNING, "Could not save cache titles", error);
            }
        }
        return groups.values().stream()
                .sorted(Comparator.comparing(CachedTrack::lastUsed).reversed().thenComparing(CachedTrack::digest))
                .map(track -> new CachedTrack(track.digest, updated.getProperty(track.digest, track.title), track.bytes,
                        track.lastUsed, track.quick, track.standard))
                .toList();
    }

    static Properties readTitles(Path root) {
        var titles = new Properties();
        Path index = root.resolve("titles.properties");
        if (Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) {
            try (var input = Files.newInputStream(index)) {
                titles.load(input);
            } catch (IOException | IllegalArgumentException error) {
                LOG.log(System.Logger.Level.WARNING, "Could not read cache titles", error);
            }
        }
        return titles;
    }

    static void writeTitles(Path root, Properties titles) throws IOException {
        Path pending = root.resolve("titles.pending");
        try (var output = Files.newOutputStream(pending, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            titles.store(output, null);
        }
        Files.move(pending, root.resolve("titles.properties"),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    synchronized void clear(String digest) throws IOException {
        clear(digest, new PythonEngine.Task(ignored -> {}));
    }

    synchronized void clear(String digest, PythonEngine.Task task) throws IOException {
        if (!digest.isEmpty() && !digest.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid source identity");
        }
        var files = entries().stream()
                .filter(file -> digest.isEmpty() || digest.equals(CacheFileName.parse(file).digest())).toList();
        task.measure("recycle", OperationProgress.Unit.FILES, 0, files.size());
        for (int i = 0; i < files.size(); i++) {
            task.check();
            recycle(files.get(i));
            task.measure("recycle", OperationProgress.Unit.FILES, i + 1, files.size());
        }
    }

    synchronized void pinDigest(String digest) {
        if (digest != null && !digest.isEmpty()) {
            pinnedDigests.merge(digest, 1, Integer::sum);
        }
    }

    synchronized boolean unpinDigest(String digest) {
        if (digest == null || digest.isEmpty()) {
            return false;
        }
        Integer count = pinnedDigests.get(digest);
        if (count == null) {
            return false;
        }
        if (count <= 1) {
            pinnedDigests.remove(digest);
            return true;
        }
        pinnedDigests.put(digest, count - 1);
        return false;
    }

    private boolean isPinned(Path file) {
        if (pinnedDigests.isEmpty()) {
            return false;
        }
        var name = CacheFileName.parse(file);
        return name != null && pinnedDigests.containsKey(name.digest());
    }

    synchronized void evict(long limit, Path keep) throws IOException {
        evict(limit, () -> keep);
    }

    synchronized void evict(long limit, Supplier<Path> keep) throws IOException {
        evictEntries(limit, Set.of(), keep == null ? null : keep.get());
    }

    private void evictEntries(long limit, Set<Path> replaced, Path retained) throws IOException {
        List<Path> files = entries().stream()
                .filter(path -> !replaced.contains(path))
                .sorted(Comparator.comparing(StemCache::lastUsed))
                .toList();
        long total = 0;
        for (Path file : files) {
            total += Files.size(file);
        }
        for (Path file : files) {
            if (total <= limit) {
                break;
            }
            if (file.equals(retained) || isPinned(file)) {
                continue;
            }
            long size = Files.size(file);
            recycle(file);
            total -= size;
        }
    }

    private Entry readJema(Path path) throws IOException {
        var info = jema.inspect(path);
        var metadata = ByteBuffer.wrap(info.metadata()).order(ByteOrder.LITTLE_ENDIAN);
        if (metadata.remaining() != JEMA_METADATA_BYTES || metadata.getInt() != MAGIC
                || metadata.getInt() != JEMA_METADATA_VERSION) {
            throw new IOException("JEMA 混音元数据不兼容");
        }
        var peaks = new float[MixSettings.STEMS];
        for (int track = 0; track < peaks.length; track++) {
            float peak = metadata.getFloat();
            if (!Float.isFinite(peak) || peak < 0) {
                throw new IOException("JEMA 混音元数据包含无效峰值");
            }
            peaks[track] = peak;
        }
        return new Entry(path, info.rate(), info.frames(), peaks, LoudnessProfile.read(metadata), isQuick(path));
    }

    private static boolean isQuick(Path path) {
        var name = CacheFileName.parse(path);
        return name != null && name.quick();
    }

    private static void scan(FileChannel input, long bytes, float[] peaks,
                             LoudnessProfile.Analysis analysis, FileChannel original, PythonEngine.Task task)
            throws IOException {
        long remaining = bytes;
        task.measure("analyze", OperationProgress.Unit.BYTES, 0, bytes);
        var chunk = ordered(CHUNK_BYTES);
        var source = original == null ? null : ordered(CHUNK_BYTES / FLOATS_PER_FRAME * 2);
        while (remaining > 0) {
            checkInterrupted();
            int size = (int) Math.min(chunk.capacity(), remaining);
            chunk.clear().limit(size);
            read(input, chunk);
            chunk.flip();
            if (source != null) {
                source.clear().limit(size / FLOATS_PER_FRAME * 2);
                read(original, source);
                source.flip();
            }
            for (int offset = 0; offset < size; offset += BYTES_PER_FRAME) {
                for (int stem = 0; stem < peaks.length; stem++) {
                    int index = offset + stem * 2 * Float.BYTES;
                    float max = Math.max(Math.abs(chunk.getFloat(index)), Math.abs(chunk.getFloat(index + 4)));
                    if (!Float.isFinite(max)) {
                        throw new IOException("音轨缓存含有无效样本");
                    }
                    peaks[stem] = Math.max(peaks[stem], max);
                }
                analysis.accept(chunk, offset, source, offset / FLOATS_PER_FRAME * 2);
            }
            remaining -= size;
            task.measure("analyze", OperationProgress.Unit.BYTES, bytes - remaining, bytes);
        }
    }

    private List<Path> entries() throws IOException {
        return filesIn(root);
    }

    static List<Path> filesIn(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var paths = Files.list(root)) {
            return paths.filter(StemCache::isCacheFile).toList();
        }
    }

    private static boolean isCacheFile(Path path) {
        return CacheFileName.parse(path) != null
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    static void renameKnownFiles(Path root) throws IOException {
        var titles = readTitles(root);
        for (Path file : filesIn(root)) {
            nameCacheFile(file, titles.getProperty(CacheFileName.parse(file).digest(), ""));
        }
    }

    private static Path nameCacheFile(Path file, String title) {
        var name = CacheFileName.parse(file);
        if (title.isBlank() || name.prefix() != null) return file;
        try {
            return Files.move(file, file.resolveSibling(name.forTitle(title)));
        } catch (FileAlreadyExistsException ignored) {
            return file;
        } catch (IOException error) {
            LOG.log(System.Logger.Level.WARNING, "Could not rename cache " + file, error);
            return file;
        }
    }

    private void recycle(Path file) throws IOException {
        if (!root.equals(file.getParent()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Unexpected cache entry " + file);
        }
        recycler.recycle(file);
    }

    private static FileTime lastUsed(Path file) {
        try {
            return Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ignored) {
            return FileTime.fromMillis(0);
        }
    }

    private static ByteBuffer ordered(int bytes) {
        return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void read(FileChannel channel, ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            if (channel.read(data) < 0) {
                throw new EOFException("音轨缓存不完整");
            }
        }
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static void checkInterrupted() throws java.io.InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.io.InterruptedIOException("操作已取消");
        }
    }

    @Override
    public void close() {
        jema.close();
    }
}
