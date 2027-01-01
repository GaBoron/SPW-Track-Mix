package dev.gaboron.spwtrackmix;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

final class TrackMixSession implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(TrackMixSession.class.getName());

    record Track(Path path, String title, String id) {
        boolean sameSource(Track other) {
            return other != null && path.equals(other.path) && id.equals(other.id);
        }
    }

    record Selection(Track track, StemCache.Identity identity, StemCache.Entry entry, String error) {}
    record Source(Path path, int channel) {}

    @FunctionalInterface
    interface PlaybackSource {
        Source current() throws ReflectiveOperationException;
    }

    record Status(Selection selection, MixSettings mix, List<MixPresets.Item> presets, boolean ready, TrackMixJobs.Snapshot queue,
                  String notice, long cacheBytes, boolean modelReady, long modelBytes) {
        boolean canSeparate() {
            return !queue.currentQueued() && selection != null && selection.identity != null
                    && (selection.entry == null || selection.entry.quick());
        }

        boolean canQuickSeparate() {
            return canSeparate() && selection.entry == null;
        }

        boolean canExport() {
            return selection != null && selection.entry != null;
        }
    }

    record ExportRequest(Track track, StemCache.Identity identity, StemCache.Entry entry, MixSettings mix,
                         Path defaultDirectory, String defaultFileName) {}

    record CacheCatalog(List<StemCache.CachedTrack> tracks, long bytes, String error) {}

    private record Playback(Selection selection, MixSettings mix) {
        private static final Playback EMPTY = new Playback(null, MixSettings.DEFAULT);

        StemCache.Entry entry() {
            return selection == null ? null : selection.entry;
        }
    }

    private final Path data;
    private final Path config;
    final MixPresets presets;
    private final Path defaultCacheDirectory;
    private final Supplier<Track> currentTrack;
    private final PlaybackSource playbackSource;
    private final StemCache.Fingerprint fingerprint;
    private final LongSupplier cacheLimitBytes;
    private final StemCache cache;
    private final PythonEngine engine;
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor(
            task -> thread(task, "Track Mix state"));
    private final ScheduledExecutorService preloader = Executors.newSingleThreadScheduledExecutor(
            task -> thread(task, "Track Mix preload"));
    private volatile Thread workerThread;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = thread(task, "Track Mix worker");
        workerThread = thread;
        return thread;
    });
    private final TrackMixJobs jobs = new TrackMixJobs(worker, this::refreshStorage);
    private final AtomicLong cacheRevision = new AtomicLong();
    private final Object configurationLock = new Object();
    private volatile TrackMixOptions options;
    private TrackMixOptions saved;
    private final Object playbackLock = new Object();
    private final Object preloadLock = new Object();
    private volatile Playback playback = Playback.EMPTY;
    private volatile boolean closed;
    private volatile boolean modelReady;
    private volatile long modelBytes;
    private volatile CacheCatalog catalog;
    private volatile String removingDigest;
    private volatile String notice = "";
    private volatile long seenCacheRevision = -1;
    private volatile BassSourceDsp effects;
    private BassLibrary bass;

    TrackMixSession(Path data, Supplier<Track> currentTrack) {
        this(data, currentTrack, () -> null);
    }

    TrackMixSession(Path data, Supplier<Track> currentTrack, PlaybackSource playbackSource) {
        this(data, currentTrack, playbackSource, null);
    }

    TrackMixSession(Path data, Supplier<Track> currentTrack, PlaybackSource playbackSource, StemCache.Fingerprint fingerprint) {
        this(data, currentTrack, playbackSource, fingerprint, null);
    }

    TrackMixSession(Path data, Supplier<Track> currentTrack, PlaybackSource playbackSource,
                    StemCache.Fingerprint fingerprint, LongSupplier cacheLimitBytes) {
        this(data, currentTrack, playbackSource, fingerprint, cacheLimitBytes, WindowsRecycle::recycle);
    }

    TrackMixSession(Path data, Supplier<Track> currentTrack, PlaybackSource playbackSource,
                    StemCache.Fingerprint fingerprint, LongSupplier cacheLimitBytes, StemCache.Recycler recycler) {
        this.data = data;
        this.currentTrack = currentTrack;
        this.playbackSource = playbackSource;
        this.fingerprint = fingerprint == null ? path -> bass().fingerprint(path) : fingerprint;
        this.cacheLimitBytes = cacheLimitBytes == null ? () -> options.cacheBytes() : cacheLimitBytes;
        config = data.resolve("settings.properties");
        presets = new MixPresets(data.resolve("presets.properties"));
        defaultCacheDirectory = data.resolve("cache").toAbsolutePath().normalize();
        options = saved = TrackMixOptions.read(config);
        cache = new StemCache(options.cacheDirectory(defaultCacheDirectory),
                data.resolve("codec").toAbsolutePath().normalize(), recycler);
        engine = new PythonEngine(data);
    }

    void start() {
        monitor.scheduleWithFixedDelay(this::poll, 0, 650, TimeUnit.MILLISECONDS);
        preloader.scheduleWithFixedDelay(this::prefetch, 0, 30, TimeUnit.MILLISECONDS);
        worker.execute(this::initializeCache);
    }

    void sourceOpened(int channel, String path) {
        try {
            Path source = Path.of(path);
            if (source.isAbsolute()) {
                attachSource(channel, source.normalize());
            }
        } catch (Throwable error) {
            LOG.log(System.Logger.Level.WARNING, "Track Mix left an unsupported source untouched", error);
        }
    }

    private synchronized void attachSource(int channel, Path path) throws Throwable {
        if (closed) return;
        if (effects == null) {
            effects = new BassSourceDsp(bass(), cache, this::mixFor, () -> playback.entry());
        }
        effects.attach(channel, path);
    }

    private void recoverPlaybackSource() {
        var current = playback.selection;
        if (closed || current == null || current.entry == null) {
            return;
        }
        try {
            var source = playbackSource.current();
            if (source != null && source.path.equals(current.track.path) && playback.selection == current) {
                attachSource(source.channel, source.path);
            }
        } catch (Throwable error) {
            LOG.log(System.Logger.Level.WARNING, "Track Mix could not attach to the already-open source", error);
        }
    }

    private synchronized BassLibrary bass() {
        if (bass == null) {
            String resources = System.getProperty("compose.application.resources.dir");
            if (resources == null) {
                throw new IllegalStateException("宿主音频组件路径不可用");
            }
            bass = BassLibrary.resolveLoaded(Path.of(resources).toAbsolutePath().resolve("bass.dll"));
        }
        return bass;
    }

    Status status() {
        Playback current = playback;
        Selection selected = current.selection;
        var active = effects;
        var queue = jobs.snapshot(selected == null || selected.identity == null ? null : selected.identity.digest());
        var storage = catalog;
        return new Status(selected, current.mix, presets.items(), selected != null && active != null
                && active.ready(selected.track.path, selected.entry), queue, notice,
                storage == null ? 0 : storage.bytes, modelReady, modelBytes);
    }

    CacheCatalog cacheCatalog() {
        return catalog;
    }

    TrackMixOptions options() {
        return options;
    }

    Path cacheDirectory() {
        return cache.root();
    }

    boolean changeCacheDirectory(Path folder, Consumer<TrackMixJobs.Result> finished) {
        return jobs.maintain("缓存目录", task -> {
            task.stage("cache-directory");
            return migrateCacheDirectory(folder, task);
        }, finished);
    }

    private String migrateCacheDirectory(Path folder, PythonEngine.Task task) throws IOException {
        Path parent = folder == null ? null : folder.toRealPath();
        if (parent != null && Files.isDirectory(defaultCacheDirectory)
                && parent.equals(defaultCacheDirectory.toRealPath())) {
            parent = null;
        } else if (parent != null && parent.getFileName() != null
                && TrackMixOptions.CACHE_FOLDER.equalsIgnoreCase(parent.getFileName().toString())) {
            parent = parent.getParent();
        }
        Path currentDirectory = cache.root();
        if (java.util.Objects.equals(options.cacheParent(), parent)) {
            return "当前已使用此缓存目录";
        }
        Path directory = options.withCacheParent(parent).cacheDirectory(defaultCacheDirectory);
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || (parent != null && !directory.equals(directory.toRealPath()))
                || !Files.isWritable(directory)) {
            throw new IOException("缓存目录不可写");
        }
        var migration = CacheDirectoryMigration.prepare(currentDirectory, directory, task);
        StemCache.renameKnownFiles(directory);
        synchronized (configurationLock) {
            task.check();
            var updated = options.withCacheParent(parent);
            updated.write(config);
            // No job can publish to the old directory during this maintenance task.
            // Invalidate monitor lookups and DSP windows together before reading the new directory.
            synchronized (preloadLock) {
                synchronized (playbackLock) {
                    cache.changeRoot(directory);
                    cacheRevision.incrementAndGet();
                    bypassCurrent("");
                    catalog = null;
                    options = saved = updated;
                }
            }
        }
        int retained = migration.recycleOriginals(task);
        String result = parent == null ? "已恢复默认缓存目录" : "已更新缓存目录";
        return retained == 0 ? result : result + "，原目录保留 " + retained + " 个缓存文件";
    }

    void setMix(UnaryOperator<MixSettings> change) {
        setMix(null, change);
    }

    void setMix(Track expected, UnaryOperator<MixSettings> change) {
        synchronized (playbackLock) {
            Selection before = playback.selection;
            Selection current = refreshSelection();
            if (before != null && current != null && before.track.sameSource(current.track)
                    && (expected == null || current.track.sameSource(expected))) {
                playback = new Playback(current, change.apply(playback.mix));
            }
        }
    }

    void applyPreset(Track expected, int id) {
        if (expected == null) return;
        setMix(expected, current -> {
            if (playback.entry() == null) return current;
            for (var item : presets.items()) {
                if (item.id() == id) return item.mix();
            }
            return current;
        });
    }

    private MixSettings mixFor(StemCache.Entry entry) {
        Playback current = playback;
        return entry != null && current.entry() == entry ? current.mix : MixSettings.DEFAULT;
    }

    synchronized void setOptions(int limit, boolean quality, boolean cpu, boolean fp16) {
        if (closed) {
            return;
        }
        boolean changedLimit;
        synchronized (configurationLock) {
            changedLimit = options.cacheGiB() != limit;
            options = new TrackMixOptions(limit, quality, cpu, fp16, options.cacheParent(), options.exportDirectory());
        }
        if (changedLimit) {
            worker.execute(this::enforceLimit);
        }
    }

    ExportRequest prepareExport(Track expected) {
        synchronized (playbackLock) {
            Selection before = playback.selection;
            Selection selected = refreshSelection();
            if (before == null || selected == null || selected.entry == null
                    || !before.track.sameSource(selected.track)
                    || (expected != null && !selected.track.sameSource(expected))) {
                return null;
            }
            Path savedDir = options.exportDirectory();
            Path initial = savedDir != null && Files.isDirectory(savedDir) ? savedDir : selected.track.path.getParent();
            if (initial != null && !Files.isDirectory(initial)) {
                initial = null;
            }
            MixSettings mix = playback.mix;
            String fileName = CacheFileName.sanitizeTitle(selected.track.title, "track-mix")
                    + " - " + mix.exportLabel() + ".flac";
            return new ExportRequest(selected.track, selected.identity, selected.entry, mix, initial, fileName);
        }
    }

    boolean exportMix(ExportRequest request, Path destination, Consumer<TrackMixJobs.Result> finished) {
        if (closed || request == null || destination == null) {
            return false;
        }
        Path target = destination.toAbsolutePath().normalize();
        // Only paths already present when chosen passed the save dialog's overwrite confirmation.
        boolean overwriteExisting = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        return exportMix(request, target, overwriteExisting, finished);
    }

    boolean exportMix(ExportRequest request, Path destination, boolean overwriteExisting,
                      Consumer<TrackMixJobs.Result> finished) {
        if (closed || request == null || destination == null) {
            return false;
        }
        Path target = destination.toAbsolutePath().normalize();
        String digest = !request.mix.original() && request.identity != null ? request.identity.digest() : null;
        if (digest != null) {
            cache.pinDigest(digest);
        }
        boolean queued = false;
        try {
            queued = jobs.export(request.track.title,
                    task -> exportFlac(request, target, overwriteExisting, task),
                    finished,
                    digest == null ? null : () -> releaseExportPin(digest));
            return queued;
        } finally {
            if (!queued && digest != null) {
                releaseExportPin(digest);
            }
        }
    }

    private void releaseExportPin(String digest) {
        if (!cache.unpinDigest(digest) || closed) {
            return;
        }
        if (Thread.currentThread() == workerThread) {
            // TrackMixJobs.finish refreshes storage immediately after cleanup.
            enforceLimit(false);
        } else {
            try {
                worker.execute(this::enforceLimit);
            } catch (RejectedExecutionException ignored) {
                // Session is shutting down.
            }
        }
    }

    void rememberExportDirectory(Path directory) {
        if (directory == null || !directory.isAbsolute() || !Files.isDirectory(directory)) {
            return;
        }
        Path normalized = directory.normalize();
        synchronized (configurationLock) {
            if (!normalized.equals(options.exportDirectory())) {
                options = options.withExportDirectory(normalized);
            }
        }
    }

    private String exportFlac(ExportRequest request, Path target, boolean overwriteExisting, PythonEngine.Task task)
            throws IOException {
        Path parent = target.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            throw new IOException("导出目录不存在");
        }
        if (!overwriteExisting && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(FlacWriter.TARGET_EXISTS_MESSAGE);
        }
        AudioMetadata sourceMetadata = readSourceMetadata(cache, request.track.path);
        if (request.mix.original()) {
            AudioMetadata metadata = sourceMetadata.withTrackMix(request.mix, request.entry, request.track.title);
            exportOriginalToFlac(request.track, target, metadata, overwriteExisting, task);
        } else {
            StemCache.Entry entry = resolveExportEntry(cache, request);
            AudioMetadata metadata = sourceMetadata.withTrackMix(request.mix, entry, request.track.title);
            exportStemsToFlac(cache, entry, request.mix, metadata, target, overwriteExisting, task);
        }
        rememberExportDirectory(parent);
        return "已导出 " + target.getFileName();
    }

    static StemCache.Entry resolveExportEntry(StemCache cache, ExportRequest request) throws IOException {
        if (request.identity != null) {
            StemCache.Entry resolved = cache.lookup(request.identity, request.track.title);
            if (resolved == null) {
                throw new IOException("当前歌曲的音轨缓存已不存在，请重新分离后再导出");
            }
            return resolved;
        }
        if (request.entry != null && Files.isRegularFile(request.entry.path())
                && cache.root().equals(request.entry.path().getParent())) {
            return request.entry;
        }
        throw new IOException("当前歌曲的音轨缓存已不存在，请重新分离后再导出");
    }

    private static AudioMetadata readSourceMetadata(StemCache cache, Path source) {
        try {
            return cache.readMetadata(source);
        } catch (IOException | RuntimeException error) {
            LOG.log(System.Logger.Level.WARNING, "Could not read source audio metadata from " + source, error);
            return AudioMetadata.EMPTY;
        }
    }

    private void exportOriginalToFlac(Track track, Path target, AudioMetadata metadata, boolean overwriteExisting,
                                      PythonEngine.Task task)
            throws IOException {
        Path stagingParent = cache.root().resolve("jobs");
        Files.createDirectories(stagingParent);
        Path staging = Files.createTempDirectory(stagingParent, "export-");
        Path tempPcm = staging.resolve("source.f32");
        try {
            var decoder = bass();
            task.stage("decode-prepare");
            var decoded = decoder.decode(track.path, tempPcm,
                    (completed, total) -> task.measure("decode", OperationProgress.Unit.BYTES, completed, total));
            task.check();
            AudioFormat format = decoded.format();
            long totalBytes = (long) format.frames() * AudioFormat.FLOAT_FRAME_BYTES;
            var chunkBuffer = java.nio.ByteBuffer.allocate(FlacWriter.BLOCK_SIZE * AudioFormat.FLOAT_FRAME_BYTES)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            var stereo = new float[FlacWriter.BLOCK_SIZE * 2];
            long doneBytes = 0;
            try (var input = java.nio.channels.FileChannel.open(tempPcm, java.nio.file.StandardOpenOption.READ);
                 var flac = new FlacWriter(target, format.rate(), format.frames(), metadata, overwriteExisting)) {
                task.measure("export-flac", OperationProgress.Unit.BYTES, 0, totalBytes);
                int remaining = format.frames();
                while (remaining > 0) {
                    task.check();
                    int frames = Math.min(FlacWriter.BLOCK_SIZE, remaining);
                    int bytes = frames * AudioFormat.FLOAT_FRAME_BYTES;
                    chunkBuffer.clear().limit(bytes);
                    while (chunkBuffer.hasRemaining()) {
                        if (input.read(chunkBuffer) < 0) {
                            throw new IOException("源音频解码数据不完整");
                        }
                    }
                    chunkBuffer.flip();
                    chunkBuffer.asFloatBuffer().get(stereo, 0, frames * 2);
                    flac.writeFrames(stereo, frames);
                    remaining -= frames;
                    doneBytes += bytes;
                    task.measure("export-flac", OperationProgress.Unit.BYTES, doneBytes, totalBytes);
                }
                flac.finish();
            }
        } finally {
            try {
                Files.deleteIfExists(tempPcm);
                Files.deleteIfExists(staging);
            } catch (IOException ignored) {
                LOG.log(System.Logger.Level.WARNING, "Could not remove temporary export staging " + staging, ignored);
            }
        }
    }

    static void exportStemsToFlac(StemCache cache, StemCache.Entry entry, MixSettings mix,
                                  String title, Path target, PythonEngine.Task task) throws IOException {
        exportStemsToFlac(cache, entry, mix, AudioMetadata.EMPTY.withTrackMix(mix, entry, title), target, task);
    }

    static void exportStemsToFlac(StemCache cache, StemCache.Entry entry, MixSettings mix,
                                  AudioMetadata metadata, Path target, PythonEngine.Task task) throws IOException {
        exportStemsToFlac(cache, entry, mix, metadata, target, true, task);
    }

    static void exportStemsToFlac(StemCache cache, StemCache.Entry entry, MixSettings mix,
                                  AudioMetadata metadata, Path target, boolean overwriteExisting,
                                  PythonEngine.Task task) throws IOException {
        int totalFrames = entry.frames();
        int chunk = Math.min(StemCache.MAX_WINDOW_FRAMES, 65_536);
        long totalBytes = (long) totalFrames * AudioFormat.FLOAT_FRAME_BYTES;
        var renderer = new RealtimeStemMixer.Offline(entry, mix);
        var stereo = new float[chunk * 2];
        long doneBytes = 0;
        try (var flac = new FlacWriter(target, entry.rate(), totalFrames, metadata, overwriteExisting)) {
            task.measure("export-flac", OperationProgress.Unit.BYTES, 0, totalBytes);
            for (int start = 0; start < totalFrames; start += chunk) {
                task.check();
                int count = Math.min(chunk, totalFrames - start);
                var window = cache.readWindow(entry, start, count);
                renderer.render(window.samples(), count, stereo);
                flac.writeFrames(stereo, count);
                doneBytes += (long) count * AudioFormat.FLOAT_FRAME_BYTES;
                task.measure("export-flac", OperationProgress.Unit.BYTES, doneBytes, totalBytes);
            }
            flac.finish();
        }
    }

    void separate(boolean quick) {
        separate(null, quick);
    }

    void separate(Track expected, boolean quick) {
        Selection before = playback.selection;
        Selection selected = refreshSelection();
        if (before == null || selected == null || !before.track.sameSource(selected.track)
                || (expected != null && !selected.track.sameSource(expected))
                || selected.identity == null || (selected.entry != null && (quick || !selected.entry.quick()))) {
            return;
        }
        TrackMixOptions parameters = options;
        jobs.separate(selected.track.title, selected.identity.digest(), quick,
                task -> separateTrack(selected, parameters, quick, task));
    }

    void prepareModel() {
        jobs.maintain("BS-RoFormer SW Fixed", task -> {
            engine.prepareModel(task);
            return "模型已就绪";
        });
    }

    void removeModel() {
        jobs.maintain("模型", task -> {
            engine.removeModel(task);
            return "模型文件已移入回收站";
        });
    }

    void clearCurrent() {
        Selection selected = refreshSelection();
        if (selected != null && selected.identity != null) {
            clearCache(selected.identity.digest(), selected.track.title);
        }
    }

    void clearAll() {
        clearCache("", "全部歌曲");
    }

    void clearCachedTrack(StemCache.CachedTrack track) {
        clearCache(track.digest(), track.displayName());
    }

    private void clearCache(String digest, String title) {
        jobs.maintain(title, task -> {
            task.stage("recycle");
            removingDigest = digest;
            cacheRevision.incrementAndGet();
            try {
                bypassCurrent(digest);
                cache.clear(digest, task);
                return "音轨缓存已移入回收站";
            } finally {
                removingDigest = null;
                cacheRevision.incrementAndGet();
            }
        });
    }

    private String separateTrack(Selection selected, TrackMixOptions parameters, boolean quick, PythonEngine.Task task)
            throws IOException, InterruptedException {
        // Staging and cache publication must be on the same volume for the final atomic move.
        Path stagingParent = cache.root().resolve("jobs");
        Files.createDirectories(stagingParent);
        Path staging = Files.createTempDirectory(stagingParent, "separate-");
        try {
            Path input = staging.resolve("source.f32");
            Path output = staging.resolve("stems.f32");
            var decoder = bass();
            task.stage("decode-prepare");
            var decoded = decoder.decode(selected.track.path, input,
                    (completed, total) -> task.measure("decode", OperationProgress.Unit.BYTES, completed, total));
            task.check();
            if (!selected.identity.digest().equals(decoded.digest())) {
                throw new IOException("音频已变更，请重试");
            }
            AudioFormat format = decoded.format();
            engine.separate(task, input, output, format.rate(), parameters, quick);
            task.check();
            StemCache.Entry entry;
            try {
                entry = cache.publish(selected.identity, selected.track.title, format.rate(), format.frames(), output, input, staging,
                        cacheLimitBytes.getAsLong(), quick, task, decoder::fingerprint);
            } catch (IOException error) {
                cacheRevision.incrementAndGet();
                throw error;
            }
            cachePublished(selected.identity, entry);
            refreshCatalog(selected.identity.digest(), selected.track.title);
            return quick ? "快速分离已完成" : "标准分离已完成";
        } finally {
            Thread.interrupted();
            if (staging.getParent().equals(stagingParent) && Files.isDirectory(staging)) {
                try {
                    WindowsRecycle.recycle(staging);
                } catch (IOException error) {
                    LOG.log(System.Logger.Level.WARNING, "Could not recycle " + staging, error);
                }
            }
        }
    }

    void cachePublished(StemCache.Identity identity, StemCache.Entry entry) {
        synchronized (playbackLock) {
            long revision = cacheRevision.incrementAndGet();
            var current = refreshSelection();
            if (current != null && identity.equals(current.identity)) {
                publishCacheSelection(current, new Selection(current.track, identity, entry, ""), revision);
            }
        }
        recoverPlaybackSource();
    }

    void cancel(int id) {
        jobs.cancel(id);
    }

    private Selection refreshSelection() {
        synchronized (playbackLock) {
            if (closed) {
                return null;
            }
            Track now = currentTrack.get();
            Selection previous = playback.selection;
            if (now == null) {
                playback = Playback.EMPTY;
            } else if (previous == null || !now.sameSource(previous.track)) {
                playback = new Playback(new Selection(now, null, null, ""), MixSettings.DEFAULT);
            } else if (!now.equals(previous.track)) {
                playback = new Playback(new Selection(now, previous.identity, previous.entry, previous.error), playback.mix);
            }
            return playback.selection;
        }
    }

    private boolean publishSelection(Selection previous, Selection updated) {
        synchronized (playbackLock) {
            if (closed || playback.selection != previous) {
                return false;
            }
            playback = new Playback(updated, playback.mix);
            return true;
        }
    }

    private boolean publishCacheSelection(Selection previous, Selection updated, long revision) {
        synchronized (playbackLock) {
            if (revision != cacheRevision.get() || !publishSelection(previous, updated)) return false;
            seenCacheRevision = revision;
            return true;
        }
    }

    private void poll() {
        if (closed) {
            return;
        }
        saveSettings();
        Selection selected = playback.selection;
        try {
            selected = refreshSelection();
            if (selected == null) {
                return;
            }
            Track track = selected.track;
            StemCache.Identity identity = selected.identity;
            long revision = cacheRevision.get();
            if (identity == null || !identity.current()) {
                if (identity != null) {
                    var pending = new Selection(track, null, null, "");
                    if (!publishSelection(selected, pending)) {
                        return;
                    }
                    selected = pending;
                }
                identity = StemCache.Identity.read(track.path, fingerprint);
            } else if (revision == seenCacheRevision) {
                return;
            }
            if (removes(identity, removingDigest)) return;
            Selection result;
            String legacyDigest = null;
            try {
                var found = cache.lookupTrack(identity, track.title);
                result = new Selection(track, identity, found.entry(), "");
                legacyDigest = found.legacyDigest();
            } catch (IOException error) {
                result = new Selection(track, identity, null, display(error));
            }
            if (!identity.current()) return;
            if (publishCacheSelection(selected, result, revision)) {
                if (result.entry != null) rememberCacheTitle(identity.digest(), track.title);
                if (legacyDigest != null && !track.title.isBlank()) rememberCacheTitle(legacyDigest, track.title);
            }
        } catch (Exception error) {
            if (selected != null) {
                publishSelection(selected, new Selection(selected.track, null, null, display(error)));
            }
        } finally {
            recoverPlaybackSource();
        }
    }

    Object[] spectrum(String source, long positionMs) {
        var active = effects;
        if (active == null) {
            return null;
        }
        try {
            return active.spectrum(Path.of(source).toAbsolutePath().normalize(), positionMs);
        } catch (java.nio.file.InvalidPathException invalid) {
            return null;
        }
    }


    private void prefetch() {
        synchronized (preloadLock) {
            var active = effects;
            var current = playback.selection;
            if (active == null) return;
            try {
                active.prefetch(current == null ? null : current.track.path, current == null ? null : current.entry);
            } catch (IOException error) {
                if (current != null) {
                    publishSelection(current, new Selection(current.track, current.identity, null, display(error)));
                }
            }
        }
    }

    private void enforceLimit() {
        enforceLimit(true);
    }

    private void enforceLimit(boolean refresh) {
        if (closed) {
            return;
        }
        try {
            long limit = cacheLimitBytes.getAsLong();
            if (cache.size() > limit) {
                try {
                    cache.evict(limit, this::activeCachePath);
                } finally {
                    cacheRevision.incrementAndGet();
                }
            }
        } catch (IOException error) {
            notice = display(error);
        } finally {
            if (refresh && !closed) {
                refreshStorage();
            }
        }
    }

    private Path activeCachePath() {
        var entry = playback.entry();
        return entry == null ? null : entry.path();
    }

    private void initializeCache() {
        try {
            synchronized (preloadLock) {
                synchronized (playbackLock) {
                    StemCache.renameKnownFiles(cache.root());
                    cacheRevision.incrementAndGet();
                }
            }
        } catch (IOException error) {
            LOG.log(System.Logger.Level.WARNING, "Could not prepare readable cache names", error);
        }
        enforceLimit();
    }

    private void bypassCurrent(String digest) {
        synchronized (preloadLock) {
            synchronized (playbackLock) {
                var selected = playback.selection;
                if (selected == null || !removes(selected.identity, digest)) return;
                playback = new Playback(new Selection(selected.track, selected.identity, null, ""), playback.mix);
            }
            var active = effects;
            if (active != null) {
                try {
                    active.prefetch(null, null);
                } catch (IOException impossible) {
                    throw new AssertionError(impossible);
                }
            }
        }
    }

    private static boolean removes(StemCache.Identity identity, String digest) {
        return digest != null && (digest.isEmpty() || (identity != null && digest.equals(identity.digest())));
    }

    private void refreshStorage() {
        modelReady = engine.hasModel();
        modelBytes = engine.modelBytes();
        refreshCatalog(null, "");
    }

    private void refreshCatalog(String digest, String title) {
        try {
            var tracks = cache.catalog(digest, title);
            catalog = new CacheCatalog(tracks, tracks.stream().mapToLong(StemCache.CachedTrack::bytes).sum(), "");
        } catch (IOException error) {
            var previous = catalog;
            catalog = new CacheCatalog(previous == null ? List.of() : previous.tracks,
                    previous == null ? 0 : previous.bytes, "无法读取缓存列表");
            LOG.log(System.Logger.Level.WARNING, "Could not read Track Mix cache catalog", error);
        }
    }

    private void rememberCacheTitle(String digest, String title) {
        if (!needsCatalogUpdate(catalog, digest, title)) return;
        worker.execute(() -> {
            if (needsCatalogUpdate(catalog, digest, title)) refreshCatalog(digest, title);
        });
    }

    private static boolean needsCatalogUpdate(CacheCatalog catalog, String digest, String title) {
        if (catalog == null) return true;
        for (var track : catalog.tracks) {
            if (track.digest().equals(digest)) return track.title().isBlank() && !title.isBlank();
        }
        return true;
    }

    private void saveSettings() {
        synchronized (configurationLock) {
            if (options != saved) {
                var current = options;
                try {
                    current.write(config);
                    saved = current;
                } catch (IOException error) {
                    notice = "设置保存失败";
                    LOG.log(System.Logger.Level.WARNING, "Could not save Track Mix options", error);
                }
            }
        }
    }

    @Override
    public void close() {
        BassSourceDsp active;
        synchronized (this) {
            closed = true;
            active = effects;
            effects = null;
        }
        jobs.close();
        monitor.shutdownNow();
        preloader.shutdownNow();
        worker.shutdownNow();
        cache.close();
        if (active != null) {
            active.close();
        }
        saveSettings();
    }

    private static Thread thread(Runnable work, String name) {
        var thread = new Thread(work, name);
        thread.setDaemon(true);
        return thread;
    }

    private static String display(Exception error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
}
