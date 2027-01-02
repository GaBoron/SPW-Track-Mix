package dev.gaboron.spwtrackmix;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

final class PcmChecks {
    private static final ValueLayout.OfFloat FLOAT = ValueLayout.JAVA_FLOAT_UNALIGNED;
    private static final float SOURCE = 0.25f;
    private static final int FRAMES = 1700;

    public static void main(String[] args) throws Exception {
        try (var arena = Arena.ofConfined()) {
            var samples = new float[FRAMES * StemCache.FLOATS_PER_FRAME];
            for (int frame = 0; frame < FRAMES; frame++) {
                for (int lane = 0; lane < MixSettings.STEMS; lane++) {
                    int start = frame * StemCache.FLOATS_PER_FRAME + lane * 2;
                    samples[start] = 0.05f * (lane + 1);
                    samples[start + 1] = -samples[start];
                }
            }
            var entry = new StemCache.Entry(Path.of("fixture"), 44100, FRAMES,
                    new float[]{0.05f, 0.10f, 0.15f, 0.20f, 0.25f, 0.30f}, null, false);
            var window = new StemCache.Window(entry, 0, samples);
            var buffer = arena.allocate(500 * AudioFormat.FLOAT_FRAME_BYTES);
            var mixer = new RealtimeStemMixer(44100);
            var original = MixSettings.DEFAULT;

            fill(buffer, SOURCE);
            mixer.process(buffer, 0, 500, entry, window, original);
            near(buffer.getAtIndex(FLOAT, 995), SOURCE, "original is exact");

            var vocals = original.withPreset(MixSettings.Preset.VOCALS);
            mixer.process(buffer, 500, 500, entry, window, vocals);
            near(buffer.getAtIndex(FLOAT, 0), SOURCE + (0.05f - SOURCE) / 441, "vocal fade starts");
            near(buffer.getAtIndex(FLOAT, 998), 0.05f, "vocals only");
            near(buffer.getAtIndex(FLOAT, 999), -0.05f, "stereo preserved");

            var custom = original.withVolume(1, 125).withSolo(0).withSolo(1).withMuted(0);
            fill(buffer, SOURCE);
            mixer.process(buffer, 1000, 500, entry, window, custom);
            near(buffer.getAtIndex(FLOAT, 998), 0.125f, "mute overrides multiple solos and gain adjusts");
            var accompaniment = original.withPreset(MixSettings.Preset.INSTRUMENTAL);
            fill(buffer, SOURCE);
            mixer.process(buffer, 0, 500, entry, window, accompaniment);
            near(buffer.getAtIndex(FLOAT, 998), 0.995f, "fixed headroom prevents clipping");

            fill(buffer, SOURCE);
            mixer.process(buffer, 1000, 500, entry, null, custom);
            require(buffer.getAtIndex(FLOAT, 998) == 0, "pending seek leaked original PCM");
            fill(buffer, SOURCE);
            mixer.process(buffer, 1000, 500, entry, window, custom);
            require(Math.abs(buffer.getAtIndex(FLOAT, 0)) < 0.001f, "seek fade did not start at zero");
            fill(buffer, SOURCE);
            mixer.process(buffer, 0, 500, entry, window, original.withPreset(MixSettings.Preset.CUSTOM));
            require(buffer.getAtIndex(FLOAT, 998) == SOURCE, "default custom mix must be untouched");
        }
        mixerControlChecks();
        offlineMixerChecks();
        flacChecks();
        FlacWriterFaultChecks.run();
        metadataChecks();
        loudnessChecks();
        spectrumChecks();
        cacheChecks();
        exportEvictionChecks();
        cacheMigrationChecks();
        playbackSessionChecks();
        amllNavigationChecks();
        queueChecks();
        progressChecks();
        PythonEngineChecks.run();
        System.out.println("Mixer, FLAC export, loudness, cached PCM, FFT resets, queued separation, and operation progress verified.");
    }

    private static void mixerControlChecks() {
        var custom = MixSettings.DEFAULT.withVolume(0, 64).withVolume(1, 117);
        var muted = custom.withMuted(0);
        require(muted.effectiveVolume(0) == 0 && (muted.muteMask() & 1) != 0,
                "mute must zero the displayed fader");
        require(muted.withMuted(0).effectiveVolume(0) == 64, "unmute must restore the trimmed level");
        var raised = muted.withVolume(0, 90);
        require(raised.effectiveVolume(0) == 90 && raised.muteMask() == 0,
                "raising the fader must clear mute");

        var lowered = custom.withVolume(1, 0);
        require(lowered.effectiveVolume(1) == 0 && lowered.muteMask() == 2, "zero fader must select mute");
        require(lowered.withMuted(1).effectiveVolume(1) == 117, "zero fader must remember the previous level");

        var solo = custom.withSolo(0);
        require(solo.effectiveVolume(0) == 64 && solo.effectiveVolume(1) == 0,
                "solo must zero excluded faders");
        var added = solo.withVolume(2, 42);
        require(added.soloMask() == 5 && added.effectiveVolume(0) == 64 && added.effectiveVolume(2) == 42
                && added.effectiveVolume(1) == 0, "raising an excluded fader must keep the other solos");
        require(added.withMuted(2).effectiveVolume(2) == 0, "mute must override solo");
        require(added.withSolo(2).withSolo(0).effectiveVolume(1) == 117,
                "clearing solo must restore the filtered levels");

        var backing = custom.withPreset(MixSettings.Preset.INSTRUMENTAL);
        require(backing.muteMask() == 1 && backing.effectiveVolume(0) == 0 && backing.effectiveVolume(1) == 100,
                "instrumental controls must reflect the preset");
        require(backing.withPreset(MixSettings.Preset.CUSTOM).effectiveVolume(1) == 117,
                "selecting custom must recall the previous custom edit");
        var edited = backing.withVolume(2, 120);
        require(edited.preset == MixSettings.Preset.CUSTOM && edited.effectiveVolume(0) == 0
                && edited.effectiveVolume(1) == 100 && edited.effectiveVolume(2) == 120,
                "editing a preset must preserve its other levels");

        var vocals = custom.withPreset(MixSettings.Preset.VOCALS);
        require(vocals.soloMask() == 1 && vocals.effectiveVolume(0) == 100 && vocals.effectiveVolume(1) == 0,
                "vocal controls must reflect the preset");
        require(vocals.withSolo(0).original(), "clearing the vocal solo at unity must restore the original");

        require("原曲".equals(MixSettings.DEFAULT.exportLabel())
                        && "纯伴奏".equals(MixSettings.DEFAULT.withPreset(MixSettings.Preset.INSTRUMENTAL).exportLabel())
                        && "仅人声".equals(MixSettings.DEFAULT.withPreset(MixSettings.Preset.VOCALS).exportLabel())
                        && "原曲".equals(MixSettings.DEFAULT.withPreset(MixSettings.Preset.CUSTOM).exportLabel())
                        && "混音".equals(custom.exportLabel()),
                "unexpected export labels for mix presets");
    }

    private static void offlineMixerChecks() {
        int frames = 64;
        var stems = new float[frames * StemCache.FLOATS_PER_FRAME];
        for (int frame = 0; frame < frames; frame++) {
            for (int lane = 0; lane < MixSettings.STEMS; lane++) {
                int start = frame * StemCache.FLOATS_PER_FRAME + lane * 2;
                stems[start] = 0.05f * (lane + 1);
                stems[start + 1] = -stems[start];
            }
        }
        var entry = new StemCache.Entry(Path.of("fixture"), 48000, frames,
                new float[]{0.05f, 0.10f, 0.15f, 0.20f, 0.25f, 0.30f}, null, false);
        var custom = MixSettings.DEFAULT.withVolume(1, 125).withSolo(0).withSolo(1).withMuted(0);
        var out = new float[frames * 2];
        new RealtimeStemMixer.Offline(entry, custom).render(stems, frames, out);
        near(out[0], 0.125f, "offline mix must not fade in at frame 0");
        near(out[1], -0.125f, "offline mix preserves stereo");

        var hot = MixSettings.DEFAULT.withPreset(MixSettings.Preset.INSTRUMENTAL);
        new RealtimeStemMixer.Offline(entry, hot).render(stems, frames, out);
        near(out[0], RealtimeStemMixer.PEAK_CEILING, "offline mix applies peak ceiling");
        near(out[1], -RealtimeStemMixer.PEAK_CEILING, "offline mix limits stereo symmetrically");
    }

    private static void flacChecks() throws Exception {
        Path temp = Files.createTempDirectory("spw-track-mix-flac-check-").toAbsolutePath().normalize();
        try {
            // Multi-block file: sine wave + constant silence + pseudo-random transient + partial final block (357 frames).
            int frames = 2 * FlacWriter.BLOCK_SIZE + 357;
            var pcm = new float[frames * 2];
            var rng = new java.util.Random(42);
            for (int i = 0; i < frames; i++) {
                if (i < FlacWriter.BLOCK_SIZE) {
                    pcm[i * 2] = (float) (0.45 * Math.sin(2 * Math.PI * 440.0 * i / 48000.0)
                            + 0.15 * Math.sin(2 * Math.PI * 1320.0 * i / 48000.0));
                    pcm[i * 2 + 1] = (float) (0.35 * Math.cos(2 * Math.PI * 330.0 * i / 48000.0));
                } else if (i < FlacWriter.BLOCK_SIZE + 2048) {
                    pcm[i * 2] = 0.0f;
                    pcm[i * 2 + 1] = 0.125f;
                } else if (i < 2 * FlacWriter.BLOCK_SIZE) {
                    pcm[i * 2] = (rng.nextFloat() * 2f - 1f);
                    pcm[i * 2 + 1] = i == 2 * FlacWriter.BLOCK_SIZE - 1 ? Float.NaN : (i % 2 == 0 ? 1.25f : -1.25f);
                } else {
                    pcm[i * 2] = (float) (0.6 * Math.sin(2 * Math.PI * 880.0 * i / 48000.0));
                    pcm[i * 2 + 1] = (float) (-0.6 * Math.sin(2 * Math.PI * 880.0 * i / 48000.0));
                }
            }
            Path flacPath = temp.resolve("mix.flac");
            try (var writer = new FlacWriter(flacPath, 48000, frames, "夜曲 · 现场")) {
                writer.writeFrames(pcm, 1000);
                writer.writeFrames(java.util.Arrays.copyOfRange(pcm, 2000, pcm.length), frames - 1000);
                writer.finish();
            }
            verifyFlac(flacPath, 48000, pcm, frames, "夜曲 · 现场");

            // Small single-block file (<= 256 frames) with non-standard sample rate.
            int shortFrames = 137;
            var shortPcm = new float[shortFrames * 2];
            for (int i = 0; i < shortFrames; i++) {
                shortPcm[i * 2] = (float) Math.sin(2 * Math.PI * i / 17.0) * 0.5f;
                shortPcm[i * 2 + 1] = -shortPcm[i * 2];
            }
            Path shortPath = temp.resolve("short.flac");
            try (var writer = new FlacWriter(shortPath, 44100, shortFrames, "")) {
                writer.writeFrames(shortPcm, shortFrames);
                writer.finish();
            }
            verifyFlac(shortPath, 44100, shortPcm, shortFrames, null);

            // Non-standard sample rate fallback (sample rate code 0 = read from STREAMINFO).
            Path oddPath = temp.resolve("odd.flac");
            try (var writer = new FlacWriter(oddPath, 12345, shortFrames, "Odd Rate")) {
                writer.writeFrames(shortPcm, shortFrames);
                writer.finish();
            }
            verifyFlac(oddPath, 12345, shortPcm, shortFrames, "Odd Rate");

            // Verify exportDirectory persistence without affecting defaults.
            Path optionsFile = temp.resolve("settings.properties");
            Path exportDir = Files.createDirectory(temp.resolve("exports"));
            TrackMixOptions.DEFAULT.write(optionsFile);
            var props = new Properties();
            try (var in = Files.newInputStream(optionsFile)) {
                props.load(in);
            }
            require(!props.containsKey("exportDirectory"), "default options must not write exportDirectory");
            TrackMixOptions.DEFAULT.withExportDirectory(exportDir).write(optionsFile);
            require(exportDir.equals(TrackMixOptions.read(optionsFile).exportDirectory()),
                    "exportDirectory did not persist");

            // Failed final move must still delete the temporary .pending file.
            Path blockedTarget = Files.createDirectory(temp.resolve("locked-target"));
            Files.writeString(blockedTarget.resolve("occupied"), "keep");
            try (var writer = new FlacWriter(blockedTarget, 48000, shortFrames, "Blocked")) {
                writer.writeFrames(shortPcm, shortFrames);
                writer.finish();
                throw new AssertionError("FLAC publish should fail when target is a non-empty directory");
            } catch (IOException expected) {
                // Expected failure during Files.move.
            }
            try (var entries = Files.list(temp)) {
                require(entries.noneMatch(p -> p.getFileName().toString().startsWith(".trackmix-export-")),
                        "failed FLAC export left behind a .pending file");
            }
        } finally {
            try (var stream = Files.walk(temp)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    private static void metadataChecks() throws Exception {
        Path temp = Files.createTempDirectory("spw-track-mix-meta-check-").toAbsolutePath().normalize();
        try (var cache = new StemCache(temp.resolve("cache"), fixtureRecycler(temp))) {
            byte[] jpegMagic = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 'J', 'F', 'I', 'F'};
            byte[] pngMagic = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00};
            byte[] pictureBlock = AudioMetadata.buildPictureBlock(3, "image/jpeg", "Cover", jpegMagic, 0, jpegMagic.length);

            // 1. FLAC source metadata + PICTURE + re-export replacing old TRACKMIX_* tags via ATL.NET.
            var sourceComments = List.of(
                    new AudioMetadata.Comment("TITLE", "星晴"),
                    new AudioMetadata.Comment("ARTIST", "周杰伦"),
                    new AudioMetadata.Comment("ALBUM", "Jay"),
                    new AudioMetadata.Comment("TRACKMIX_PRESET", "OLD"),
                    new AudioMetadata.Comment("TRACKMIX_VOCALS_VOLUME", "5"),
                    new AudioMetadata.Comment("REPLAYGAIN_TRACK_GAIN", "-6.2 dB"));
            var sourceMeta = new AudioMetadata(sourceComments,
                    List.of(new AudioMetadata.MetadataBlock(AudioMetadata.PICTURE_BLOCK_TYPE, pictureBlock)));
            var pcm = new float[256 * 2];
            for (int i = 0; i < 256; i++) {
                pcm[i * 2] = (float) Math.sin(2 * Math.PI * i / 32.0) * 0.25f;
                pcm[i * 2 + 1] = -pcm[i * 2];
            }
            Path sourceFlac = temp.resolve("source.flac");
            try (var writer = new FlacWriter(sourceFlac, 48000, 256, sourceMeta)) {
                writer.writeFrames(pcm, 256);
                writer.finish();
            }

            AudioMetadata parsedFlac = cache.readMetadata(sourceFlac);
            require(parsedFlac.blocks().size() == 1,
                    "expected JPEG PICTURE block from FLAC via ATL.NET, got " + parsedFlac.blocks().size());

            var customMix = MixSettings.DEFAULT.withVolume(0, 64).withVolume(1, 125).withMuted(0);
            var loudnessStems = ByteBuffer.allocate(StemCache.BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN);
            var loudnessRef = ByteBuffer.allocate(AudioFormat.FLOAT_FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            var analysis = new LoudnessProfile.Analysis(48000);
            for (int frame = 0; frame < 4800; frame++) {
                float s = (float) Math.sin(2 * Math.PI * 1000 * frame / 48000.0);
                loudnessStems.putFloat(8, s * 0.2f).putFloat(12, s * 0.2f);
                loudnessRef.putFloat(0, s * 0.4f).putFloat(4, s * 0.4f);
                analysis.accept(loudnessStems, 0, loudnessRef, 0);
            }
            var entry = new StemCache.Entry(sourceFlac, 48000, 256,
                    new float[]{0.2f, 0.2f, 0.2f, 0.2f, 0.2f, 0.2f}, analysis.result(), true);
            float expectedComp = entry.loudness().gainFor(customMix);
            AudioMetadata enriched = parsedFlac.withTrackMix(customMix, entry, "Fallback Title");

            Path exportedFlac = temp.resolve("exported.flac");
            try (var writer = new FlacWriter(exportedFlac, 48000, 256, enriched)) {
                writer.writeFrames(pcm, 256);
                writer.finish();
            }
            AudioMetadata readBack = readFlacBlocks(exportedFlac);
            require(readBack.blocks().size() == 1
                            && java.util.Arrays.equals(readBack.blocks().get(0).data(), pictureBlock),
                    "exported FLAC did not preserve embedded PICTURE block");
            require(values(readBack, "TITLE").equals(List.of("星晴")), "source TITLE should be kept");
            require(values(readBack, "ARTIST").equals(List.of("周杰伦")), "source ARTIST lost");
            require(values(readBack, "REPLAYGAIN_TRACK_GAIN").equals(List.of("-6.2 dB")), "custom source tag lost");
            require(values(readBack, "TRACKMIX_MODE").equals(List.of("stems")), "TRACKMIX_MODE mismatch");
            require(values(readBack, "TRACKMIX_PRESET").equals(List.of("CUSTOM")), "TRACKMIX_PRESET mismatch");
            require(values(readBack, "TRACKMIX_LABEL").equals(List.of("混音")), "TRACKMIX_LABEL mismatch");
            require(values(readBack, "TRACKMIX_SEPARATION").equals(List.of("quick")), "TRACKMIX_SEPARATION mismatch");
            require(values(readBack, "TRACKMIX_MODEL_ID").equals(List.of(CacheFileName.CURRENT_MODEL)),
                    "TRACKMIX_MODEL_ID mismatch");
            require(values(readBack, "TRACKMIX_LOUDNESS_GAIN")
                            .equals(List.of(String.format(java.util.Locale.ROOT, "%.4f", expectedComp))),
                    "TRACKMIX_LOUDNESS_GAIN mismatch");
            require(values(readBack, "TRACKMIX_VOCALS_VOLUME").equals(List.of("0"))
                            && values(readBack, "TRACKMIX_VOCALS_FADER").equals(List.of("64"))
                            && values(readBack, "TRACKMIX_VOCALS_MUTE").equals(List.of("true"))
                            && values(readBack, "TRACKMIX_VOCALS_SOLO").equals(List.of("false"))
                            && values(readBack, "TRACKMIX_VOCALS_GAIN").equals(List.of("0.0000")),
                    "muted custom vocals metadata mismatch");
            require(values(readBack, "TRACKMIX_DRUMS_VOLUME").equals(List.of("125"))
                            && values(readBack, "TRACKMIX_DRUMS_FADER").isEmpty()
                            && values(readBack, "TRACKMIX_DRUMS_MUTE").equals(List.of("false"))
                            && values(readBack, "TRACKMIX_DRUMS_GAIN")
                            .equals(List.of(String.format(java.util.Locale.ROOT, "%.4f", 1.25f * expectedComp))),
                    "boosted drums metadata mismatch");

            // Original preset omits per-stem GAIN and fills fallback TITLE when missing.
            AudioMetadata origMeta = AudioMetadata.EMPTY.withTrackMix(MixSettings.DEFAULT, entry, "Fallback Song");
            require(values(origMeta, "TITLE").equals(List.of("Fallback Song"))
                            && values(origMeta, "TRACKMIX_MODE").equals(List.of("original"))
                            && values(origMeta, "TRACKMIX_VOCALS_VOLUME").equals(List.of("100"))
                            && values(origMeta, "TRACKMIX_VOCALS_GAIN").isEmpty(),
                    "original preset metadata mismatch");

            // 2. ID3v2.4 MP3 metadata (UTF-8, TRCK pair, TCON numeric, TXXX, COMM, USLT, APIC, skip iTun*).
            Path mp3 = temp.resolve("sample.mp3");
            Files.write(mp3, buildId3v24(jpegMagic));
            AudioMetadata parsedMp3 = cache.readMetadata(mp3);
            require(values(parsedMp3, "TITLE").equals(List.of("青花瓷"))
                            && values(parsedMp3, "TRACKNUMBER").equals(List.of("3"))
                            && values(parsedMp3, "TRACKTOTAL").equals(List.of("11"))
                            && values(parsedMp3, "GENRE").equals(List.of("Pop"))
                            && values(parsedMp3, "LYRICS").equals(List.of("素胚勾勒"))
                            && values(parsedMp3, "COMMENT").equals(List.of("User note"))
                            && parsedMp3.comments().stream().noneMatch(c -> c.key().startsWith("ITUN"))
                            && parsedMp3.blocks().size() == 1,
                    "ID3v2.4 metadata mismatch: " + parsedMp3.comments() + " pics=" + parsedMp3.blocks().size());

            // 3. ID3v2.3 with UTF-16 BOM + TYER/TDAT + ID3v1 fallback.
            Path mp3v23 = temp.resolve("v23.mp3");
            Files.write(mp3v23, buildId3v23());
            AudioMetadata parsedV23 = cache.readMetadata(mp3v23);
            require(values(parsedV23, "TITLE").equals(List.of("晴天"))
                            && values(parsedV23, "DATE").equals(List.of("2003-07-31")),
                    "ID3v2.3 metadata mismatch: " + parsedV23.comments());

            Path mp3v1 = temp.resolve("v1.mp3");
            Files.write(mp3v1, buildId3v1());
            AudioMetadata parsedV1 = cache.readMetadata(mp3v1);
            require(values(parsedV1, "TITLE").equals(List.of("Old Track"))
                            && values(parsedV1, "ARTIST").equals(List.of("Artist"))
                            && values(parsedV1, "TRACKNUMBER").equals(List.of("7"))
                            && values(parsedV1, "GENRE").equals(List.of("Rock")),
                    "ID3v1 fallback mismatch: " + parsedV1.comments());

            // 4. WAV LIST/INFO and WAV with embedded id3 chunk.
            Path wavInfo = temp.resolve("info.wav");
            Files.write(wavInfo, buildWavWithInfo());
            AudioMetadata parsedWavInfo = cache.readMetadata(wavInfo);
            require(values(parsedWavInfo, "TITLE").equals(List.of("Wave Info"))
                            && values(parsedWavInfo, "ARTIST").equals(List.of("Wave Artist")),
                    "WAV LIST/INFO mismatch: " + parsedWavInfo.comments());

            Path wavId3 = temp.resolve("id3.wav");
            Files.write(wavId3, buildWavWithInfoAndId3());
            AudioMetadata parsedWavId3 = cache.readMetadata(wavId3);
            require(values(parsedWavId3, "TITLE").equals(List.of("晴天"))
                            && values(parsedWavId3, "DATE").equals(List.of("2003-07-31")),
                    "WAV id3 chunk mismatch: " + parsedWavId3.comments());

            // 5. APEv2 footer metadata + Cover Art (Front).
            Path ape = temp.resolve("sample.wv");
            Files.write(ape, buildApev2(pngMagic));
            AudioMetadata parsedApe = cache.readMetadata(ape);
            require(values(parsedApe, "TITLE").equals(List.of("APE Song"))
                            && values(parsedApe, "ALBUMARTIST").equals(List.of("APE AA"))
                            && values(parsedApe, "DATE").equals(List.of("2024"))
                            && parsedApe.blocks().size() == 1,
                    "APEv2 metadata mismatch: " + parsedApe.comments() + " pics=" + parsedApe.blocks().size());
        } finally {
            try (var stream = Files.walk(temp)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    private static List<String> values(AudioMetadata metadata, String key) {
        return metadata.comments().stream()
                .filter(c -> c.key().equalsIgnoreCase(key))
                .map(AudioMetadata.Comment::value)
                .toList();
    }

    private static AudioMetadata readFlacBlocks(Path path) throws IOException {
        byte[] file = Files.readAllBytes(path);
        require(file[0] == 'f' && file[1] == 'L' && file[2] == 'a' && file[3] == 'C', "missing fLaC marker");
        int pos = 4;
        boolean last = false;
        var comments = new ArrayList<AudioMetadata.Comment>();
        var blocks = new ArrayList<AudioMetadata.MetadataBlock>();
        while (!last) {
            int header = file[pos++] & 0xFF;
            last = (header & 0x80) != 0;
            int type = header & 0x7F;
            int len = ((file[pos++] & 0xFF) << 16) | ((file[pos++] & 0xFF) << 8) | (file[pos++] & 0xFF);
            if (type == 4) {
                var bb = ByteBuffer.wrap(file, pos, len).order(ByteOrder.LITTLE_ENDIAN);
                int vendorLen = bb.getInt();
                bb.position(bb.position() + vendorLen);
                int count = bb.getInt();
                for (int i = 0; i < count; i++) {
                    int entryLen = bb.getInt();
                    byte[] raw = new byte[entryLen];
                    bb.get(raw);
                    String entry = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
                    int eq = entry.indexOf('=');
                    comments.add(new AudioMetadata.Comment(entry.substring(0, eq), entry.substring(eq + 1)));
                }
            } else if (type == 6) {
                blocks.add(new AudioMetadata.MetadataBlock(6, java.util.Arrays.copyOfRange(file, pos, pos + len)));
            }
            pos += len;
        }
        return new AudioMetadata(comments, blocks);
    }

    private static byte[] synchsafe(int value) {
        return new byte[]{
                (byte) ((value >>> 21) & 0x7F),
                (byte) ((value >>> 14) & 0x7F),
                (byte) ((value >>> 7) & 0x7F),
                (byte) (value & 0x7F)
        };
    }

    private static byte[] id3Frame(int major, String id, byte[] payload) {
        var out = new java.io.ByteArrayOutputStream();
        byte[] idBytes = id.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        out.writeBytes(idBytes);
        if (major == 4) {
            out.writeBytes(synchsafe(payload.length));
        } else {
            out.writeBytes(ByteBuffer.allocate(4).putInt(payload.length).array());
        }
        out.write(0);
        out.write(0);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    private static byte[] utf8TextPayload(String... values) {
        var out = new java.io.ByteArrayOutputStream();
        out.write(3);
        for (int i = 0; i < values.length; i++) {
            if (i > 0) out.write(0);
            out.writeBytes(values[i].getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static byte[] buildId3v24(byte[] jpeg) {
        var frames = new java.io.ByteArrayOutputStream();
        frames.writeBytes(id3Frame(4, "TIT2", utf8TextPayload("青花瓷")));
        frames.writeBytes(id3Frame(4, "TPE1", utf8TextPayload("周杰伦", "方文山")));
        frames.writeBytes(id3Frame(4, "TRCK", utf8TextPayload("3/11")));
        frames.writeBytes(id3Frame(4, "TCON", utf8TextPayload("(13)")));
        frames.writeBytes(id3Frame(4, "TXXX", utf8TextPayload("Mood Tag", "Calm")));
        frames.writeBytes(id3Frame(4, "TXXX", utf8TextPayload("iTunSMPB", "0 0 0")));
        var uslt = new java.io.ByteArrayOutputStream();
        uslt.write(3);
        uslt.writeBytes("zho".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        uslt.write(0);
        uslt.writeBytes("素胚勾勒".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        frames.writeBytes(id3Frame(4, "USLT", uslt.toByteArray()));
        var comm = new java.io.ByteArrayOutputStream();
        comm.write(3);
        comm.writeBytes("eng".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        comm.write(0);
        comm.writeBytes("User note".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        frames.writeBytes(id3Frame(4, "COMM", comm.toByteArray()));
        var apic = new java.io.ByteArrayOutputStream();
        apic.write(3);
        apic.writeBytes("image/jpeg".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        apic.write(0);
        apic.write(3);
        apic.write(0);
        apic.writeBytes(jpeg);
        frames.writeBytes(id3Frame(4, "APIC", apic.toByteArray()));
        byte[] body = frames.toByteArray();
        var tag = new java.io.ByteArrayOutputStream();
        tag.writeBytes("ID3".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        tag.write(4);
        tag.write(0);
        tag.write(0);
        tag.writeBytes(synchsafe(body.length));
        tag.writeBytes(body);
        return tag.toByteArray();
    }

    private static byte[] buildId3v23() {
        var frames = new java.io.ByteArrayOutputStream();
        var tit2 = new java.io.ByteArrayOutputStream();
        tit2.write(1);
        tit2.writeBytes("晴天".getBytes(java.nio.charset.StandardCharsets.UTF_16));
        frames.writeBytes(id3Frame(3, "TIT2", tit2.toByteArray()));
        frames.writeBytes(id3Frame(3, "TYER", utf8TextPayload("2003")));
        frames.writeBytes(id3Frame(3, "TDAT", utf8TextPayload("3107")));
        byte[] body = frames.toByteArray();
        var tag = new java.io.ByteArrayOutputStream();
        tag.writeBytes("ID3".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        tag.write(3);
        tag.write(0);
        tag.write(0);
        tag.writeBytes(synchsafe(body.length));
        tag.writeBytes(body);
        return tag.toByteArray();
    }

    private static byte[] buildId3v1() {
        byte[] tag = new byte[128];
        System.arraycopy("TAG".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, tag, 0, 3);
        System.arraycopy("Old Track".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, tag, 3, 9);
        System.arraycopy("Artist".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, tag, 33, 6);
        tag[125] = 0;
        tag[126] = 7;
        tag[127] = 17; // Rock
        return tag;
    }

    private static byte[] wavChunk(String id, byte[] payload) {
        int pad = payload.length & 1;
        var bb = ByteBuffer.allocate(8 + payload.length + pad).order(ByteOrder.LITTLE_ENDIAN);
        bb.put(id.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        bb.putInt(payload.length).put(payload);
        if (pad == 1) bb.put((byte) 0);
        return bb.array();
    }

    private static byte[] wavFmtChunk() {
        var fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        fmt.putShort((short) 1); // PCM
        fmt.putShort((short) 2); // stereo
        fmt.putInt(44100);
        fmt.putInt(44100 * 4);
        fmt.putShort((short) 4);
        fmt.putShort((short) 16);
        return wavChunk("fmt ", fmt.array());
    }

    private static byte[] buildWavWithInfo() {
        byte[] fmt = wavFmtChunk();
        byte[] data = wavChunk("data", new byte[1600]);
        var info = new java.io.ByteArrayOutputStream();
        info.writeBytes("INFO".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        info.writeBytes(wavChunk("INAM", "Wave Info\0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        info.writeBytes(wavChunk("IART", "Wave Artist\0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        byte[] list = wavChunk("LIST", info.toByteArray());
        var bb = ByteBuffer.allocate(12 + fmt.length + list.length + data.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))
                .putInt(4 + fmt.length + list.length + data.length);
        bb.put("WAVE".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).put(fmt).put(list).put(data);
        return bb.array();
    }

    private static byte[] buildWavWithInfoAndId3() {
        byte[] fmt = wavFmtChunk();
        byte[] data = wavChunk("data", new byte[1600]);
        var info = new java.io.ByteArrayOutputStream();
        info.writeBytes("INFO".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        info.writeBytes(wavChunk("INAM", "Ignored Info\0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        byte[] list = wavChunk("LIST", info.toByteArray());
        byte[] id3 = wavChunk("id3 ", buildId3v23());
        var bb = ByteBuffer.allocate(12 + fmt.length + list.length + id3.length + data.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))
                .putInt(4 + fmt.length + list.length + id3.length + data.length);
        bb.put("WAVE".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).put(fmt).put(list).put(id3).put(data);
        return bb.array();
    }

    private static byte[] buildApev2(byte[] png) {
        var items = new java.io.ByteArrayOutputStream();
        writeApeItem(items, 0, "Title", "APE Song".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        writeApeItem(items, 0, "Album Artist", "APE AA".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        writeApeItem(items, 0, "Year", "2024".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var cover = new java.io.ByteArrayOutputStream();
        cover.writeBytes("cover.png\0".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        cover.writeBytes(png);
        writeApeItem(items, 1, "Cover Art (Front)", cover.toByteArray());
        byte[] itemBytes = items.toByteArray();
        var footer = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        footer.put("APETAGEX".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        footer.putInt(2000).putInt(itemBytes.length + 32).putInt(4).putInt(0).putLong(0);
        var out = new java.io.ByteArrayOutputStream();
        out.writeBytes(itemBytes);
        out.writeBytes(footer.array());
        return out.toByteArray();
    }

    private static void writeApeItem(java.io.ByteArrayOutputStream out, int itemType, String key, byte[] value) {
        out.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(value.length).putInt(itemType << 1).array());
        out.writeBytes(key.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        out.write(0);
        out.writeBytes(value);
    }

    private static void verifyFlac(Path path, int expectedRate, float[] input, int expectedFrames, String expectedTitle)
            throws Exception {
        byte[] file = Files.readAllBytes(path);
        require(file.length > 42 && file[0] == 'f' && file[1] == 'L' && file[2] == 'a' && file[3] == 'C',
                "missing fLaC marker");
        int pos = 4;
        boolean last = false;
        int minBlock = 0, maxBlock = 0, minFrame = 0, maxFrame = 0;
        long totalSamples = 0;
        byte[] expectedMd5 = new byte[16];
        String foundTitle = null;
        while (!last) {
            int header = file[pos++] & 0xFF;
            last = (header & 0x80) != 0;
            int type = header & 0x7F;
            int len = ((file[pos++] & 0xFF) << 16) | ((file[pos++] & 0xFF) << 8) | (file[pos++] & 0xFF);
            if (type == 0) {
                require(len == 34, "invalid STREAMINFO length");
                var bb = ByteBuffer.wrap(file, pos, len).order(ByteOrder.BIG_ENDIAN);
                minBlock = bb.getShort() & 0xFFFF;
                maxBlock = bb.getShort() & 0xFFFF;
                minFrame = ((bb.get() & 0xFF) << 16) | ((bb.get() & 0xFF) << 8) | (bb.get() & 0xFF);
                maxFrame = ((bb.get() & 0xFF) << 16) | ((bb.get() & 0xFF) << 8) | (bb.get() & 0xFF);
                long packed = bb.getLong();
                int rate = (int) (packed >>> 44);
                int channels = (int) ((packed >>> 41) & 0x7) + 1;
                int bps = (int) ((packed >>> 36) & 0x1F) + 1;
                totalSamples = packed & 0xF_FFFF_FFFFL;
                bb.get(expectedMd5);
                require(rate == expectedRate && channels == 2 && bps == 24 && totalSamples == expectedFrames,
                        "STREAMINFO mismatch: rate=" + rate + " ch=" + channels + " bps=" + bps + " frames=" + totalSamples);
            } else if (type == 4) {
                var bb = ByteBuffer.wrap(file, pos, len).order(ByteOrder.LITTLE_ENDIAN);
                int vendorLen = bb.getInt();
                bb.position(bb.position() + vendorLen);
                int count = bb.getInt();
                for (int i = 0; i < count; i++) {
                    int commentLen = bb.getInt();
                    byte[] bytes = new byte[commentLen];
                    bb.get(bytes);
                    String comment = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                    if (comment.startsWith("TITLE=")) foundTitle = comment.substring(6);
                }
            }
            pos += len;
        }
        require(java.util.Objects.equals(expectedTitle, foundTitle),
                "unexpected TITLE metadata: " + foundTitle);

        int[] decodedLeft = new int[expectedFrames];
        int[] decodedRight = new int[expectedFrames];
        int frameOut = 0;
        int frameIndex = 0;
        int actualMinFrame = Integer.MAX_VALUE;
        int actualMaxFrame = 0;
        var md5 = java.security.MessageDigest.getInstance("MD5");
        var reader = new FlacBitReader(file, pos);
        while (reader.bytePos < file.length) {
            int frameStart = reader.bytePos;
            int sync = reader.readBits(14);
            require(sync == 0x3FFE, "bad FLAC frame sync at " + frameStart);
            require(reader.readBits(1) == 0 && reader.readBits(1) == 0, "unexpected reserved/blocking bit");
            int blockCode = reader.readBits(4);
            int rateCode = reader.readBits(4);
            int channelAssign = reader.readBits(4);
            int sampleSize = reader.readBits(3);
            require(reader.readBits(1) == 0, "unexpected reserved bit");
            require(channelAssign == 1 && sampleSize == 6, "unexpected channel/bps code");
            int parsedFrameNumber = reader.readUtf8();
            require(parsedFrameNumber == frameIndex, "frame number mismatch: " + parsedFrameNumber);
            int blockSize = switch (blockCode) {
                case 6 -> reader.readBits(8) + 1;
                case 7 -> reader.readBits(16) + 1;
                case 12 -> 4096;
                default -> throw new AssertionError("unexpected block code " + blockCode);
            };
            int headerRate = switch (rateCode) {
                case 0 -> expectedRate;
                case 9 -> 44100;
                case 10 -> 48000;
                default -> throw new AssertionError("unexpected rate code " + rateCode);
            };
            require(headerRate == expectedRate, "frame header rate mismatch");
            int expectedCrc8 = FlacWriter.crc8(
                    java.util.Arrays.copyOfRange(file, frameStart, reader.bytePos), reader.bytePos - frameStart);
            int actualCrc8 = reader.readBits(8);
            require(actualCrc8 == expectedCrc8, "CRC-8 mismatch in frame " + frameIndex);

            decodeSubframe(reader, decodedLeft, frameOut, blockSize, 24);
            decodeSubframe(reader, decodedRight, frameOut, blockSize, 24);
            reader.align();
            int crcStart = frameStart;
            int crcLen = reader.bytePos - crcStart;
            int expectedCrc16 = FlacWriter.crc16(java.util.Arrays.copyOfRange(file, crcStart, reader.bytePos), crcLen);
            int actualCrc16 = reader.readBits(16);
            require(actualCrc16 == expectedCrc16, "CRC-16 mismatch in frame " + frameIndex);

            int frameLen = reader.bytePos - frameStart;
            actualMinFrame = Math.min(actualMinFrame, frameLen);
            actualMaxFrame = Math.max(actualMaxFrame, frameLen);

            for (int i = 0; i < blockSize; i++) {
                int l = decodedLeft[frameOut + i];
                int r = decodedRight[frameOut + i];
                int expL = FlacWriter.toPcm24(input[(frameOut + i) * 2]);
                int expR = FlacWriter.toPcm24(input[(frameOut + i) * 2 + 1]);
                require(l == expL && r == expR,
                        "PCM mismatch at frame " + (frameOut + i) + ": got (" + l + "," + r + ") expected (" + expL + "," + expR + ")");
                md5.update(new byte[]{(byte) l, (byte) (l >>> 8), (byte) (l >>> 16),
                        (byte) r, (byte) (r >>> 8), (byte) (r >>> 16)});
            }
            frameOut += blockSize;
            frameIndex++;
        }
        require(frameOut == expectedFrames, "decoded frame count mismatch");
        require(minFrame == actualMinFrame && maxFrame == actualMaxFrame, "STREAMINFO frame size bounds mismatch");
        require(minBlock == maxBlock && maxBlock == Math.min(4096, expectedFrames), "STREAMINFO block size mismatch");
        require(java.util.Arrays.equals(expectedMd5, md5.digest()), "STREAMINFO MD5 mismatch");
    }

    private static void decodeSubframe(FlacBitReader reader, int[] out, int offset, int count, int bps) {
        int header = reader.readBits(8);
        require((header & 0x81) == 0, "unexpected subframe padding or wasted bits");
        int type = (header >>> 1) & 0x3F;
        if (type == 0) {
            int value = reader.readSigned(bps);
            java.util.Arrays.fill(out, offset, offset + count, value);
        } else if (type == 1) {
            for (int i = 0; i < count; i++) out[offset + i] = reader.readSigned(bps);
        } else if (type >= 8 && type <= 12) {
            int order = type - 8;
            for (int i = 0; i < order; i++) out[offset + i] = reader.readSigned(bps);
            int method = reader.readBits(2);
            require(method == 0 || method == 1, "unexpected residual coding method " + method);
            int paramBits = method == 0 ? 4 : 5;
            int partOrder = reader.readBits(4);
            int partitions = 1 << partOrder;
            int partSize = count >> partOrder;
            int idx = order;
            for (int p = 0; p < partitions; p++) {
                int n = p == 0 ? partSize - order : partSize;
                int k = reader.readBits(paramBits);
                for (int i = 0; i < n; i++) {
                    int q = 0;
                    while (reader.readBits(1) == 0) q++;
                    int rem = k == 0 ? 0 : reader.readBits(k);
                    int u = (q << k) | rem;
                    int r = (u & 1) == 0 ? (u >>> 1) : -(u >>> 1) - 1;
                    int pred = switch (order) {
                        case 0 -> 0;
                        case 1 -> out[offset + idx - 1];
                        case 2 -> 2 * out[offset + idx - 1] - out[offset + idx - 2];
                        case 3 -> 3 * out[offset + idx - 1] - 3 * out[offset + idx - 2] + out[offset + idx - 3];
                        case 4 -> 4 * out[offset + idx - 1] - 6 * out[offset + idx - 2]
                                + 4 * out[offset + idx - 3] - out[offset + idx - 4];
                        default -> throw new AssertionError();
                    };
                    out[offset + idx] = pred + r;
                    idx++;
                }
            }
        } else {
            throw new AssertionError("unexpected subframe type " + type);
        }
    }

    private static final class FlacBitReader {
        private final byte[] data;
        int bytePos;
        private int bitPos;

        FlacBitReader(byte[] data, int start) {
            this.data = data;
            this.bytePos = start;
        }

        int readBits(int count) {
            int value = 0;
            for (int i = 0; i < count; i++) {
                int bit = (data[bytePos] >>> (7 - bitPos)) & 1;
                value = (value << 1) | bit;
                if (++bitPos == 8) {
                    bitPos = 0;
                    bytePos++;
                }
            }
            return value;
        }

        int readSigned(int count) {
            int raw = readBits(count);
            int shift = 32 - count;
            return (raw << shift) >> shift;
        }

        int readUtf8() {
            int first = readBits(8);
            if ((first & 0x80) == 0) return first;
            int ones = 0;
            for (int mask = 0x80; (first & mask) != 0; mask >>>= 1) ones++;
            int value = first & ((1 << (7 - ones)) - 1);
            for (int i = 1; i < ones; i++) {
                int cont = readBits(8);
                require((cont & 0xC0) == 0x80, "bad UTF-8 frame number");
                value = (value << 6) | (cont & 0x3F);
            }
            return value;
        }

        void align() {
            if (bitPos != 0) {
                require(readBits(8 - bitPos) == 0, "non-zero frame padding");
            }
        }
    }

    private static void loudnessChecks() throws IOException {
        int rate = 48000;
        var stems = ByteBuffer.allocate(StemCache.BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN);
        var reference = ByteBuffer.allocate(AudioFormat.FLOAT_FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        var analysis = new LoudnessProfile.Analysis(rate);
        for (int frame = 0; frame < rate; frame++) {
            float sample = (float) Math.sin(2 * Math.PI * 1000 * frame / rate);
            stems.putFloat(0, sample * .1f).putFloat(4, sample * .1f);
            stems.putFloat(8, sample * .2f).putFloat(12, sample * .2f);
            reference.putFloat(0, sample * .4f).putFloat(4, sample * .4f);
            analysis.accept(stems, 0, reference, 0);
        }
        LoudnessProfile profile = analysis.result();
        near(profile.gainFor(MixSettings.DEFAULT.withPreset(MixSettings.Preset.VOCALS)), 4f, "solo loudness");
        near(profile.gainFor(MixSettings.DEFAULT.withSolo(0).withSolo(1)), 4f / 3, "combined loudness");
        near(profile.gainFor(MixSettings.DEFAULT.withSolo(0).withVolume(0, 50)), 4f, "manual fader remains relative");

        // Only the final partial block contributes to the reconstructed reference.
        var tail = new LoudnessProfile.Analysis(rate);
        var frame = ByteBuffer.allocate(StemCache.BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 256; i++) {
            tail.accept(frame, 0, null, 0);
        }
        frame.putFloat(4, -.25f).putFloat(12, -.5f);
        tail.accept(frame, 0, null, 0);
        near(tail.peaks()[0], .25f, "right channel peak");
        near(tail.peaks()[1], .5f, "second stem peak");
        near(tail.result().gainFor(MixSettings.DEFAULT.withSolo(0)), 3f, "partial block solo");
        near(tail.result().gainFor(MixSettings.DEFAULT.withSolo(0).withSolo(1)), 1f, "partial block correlation");
    }

    private static void spectrumChecks() {
        int rate = 48000;
        int frames = 8192;
        var tap = new MixedSpectrum(rate);
        try (var arena = Arena.ofConfined()) {
            var pcm = arena.allocate((long) frames * AudioFormat.FLOAT_FRAME_BYTES);
            for (int frame = 0; frame < frames; frame++) {
                float signal = .4f * (float) Math.sin(2 * Math.PI * 128 * frame / frames);
                pcm.setAtIndex(FLOAT, 2L * frame, signal);
                pcm.setAtIndex(FLOAT, 2L * frame + 1, signal);
            }
            tap.write(pcm, 0, frames);
            Object[] frame = tap.at(85);
            var bass = (float[]) frame[1];
            var detail = (float[]) frame[2];
            require((int) frame[0] == rate && bass.length == 4096 && detail.length == 1024,
                    "spectrum format differs from AMLL's bands");
            near(bass[128], .4f, "mixed FFT amplitude");
            near(detail[32], .4f, "mixed detail FFT amplitude");
            require(bass[256] < .0001f, "spectrum contains a tone absent from the selected mix");
            fill(pcm, 0);
            tap.write(pcm, rate, frames);
            require(((float[]) tap.at(85)[1]).length == 0, "seek exposed old spectrum");
            require(((float[]) tap.at(1085)[1])[128] == 0f, "silent mix must produce a silent spectrum");
        }
    }

    // Retire cache files by moving them out of the cache, preserving their contents for the fixture.
    private static StemCache.Recycler fixtureRecycler(Path workspace) {
        Path root = workspace.toAbsolutePath().normalize();
        Path retired = root.resolve("fixture-retired");
        return path -> {
            Path source = path.toAbsolutePath().normalize();
            if (!source.startsWith(root) || source.equals(root) || source.startsWith(retired)) {
                throw new IOException("Unexpected fixture recycle path: " + source);
            }
            Files.createDirectories(retired);
            Files.move(source, Files.createTempDirectory(retired, "entry-").resolve(source.getFileName()));
        };
    }

    // These are disposable directories created by the checks, not application caches.
    private static void deleteFixtureTree(Path root) {
        try {
            for (int attempt = 0; attempt < 5; attempt++) {
                if (!Files.exists(root)) return;
                List<Path> entries;
                try (var paths = Files.walk(root)) {
                    entries = paths.sorted(java.util.Comparator.reverseOrder()).toList();
                }
                try {
                    for (Path path : entries) Files.deleteIfExists(path);
                    return;
                } catch (IOException failure) {
                    // Windows can briefly retain the extracted codec executable after exit.
                    if (attempt == 4) throw failure;
                    Thread.sleep(200);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            System.err.println("Could not clean disposable test fixture " + root + ": " + failure);
        }
    }

    private static void cacheChecks() throws IOException {
        Path directory = Files.createTempDirectory("spw-track-mix-cache-check-").toAbsolutePath().normalize();
        Path cacheDir = directory.resolve("cache");
        Path retired = directory.resolve("retired");
        try (var cache = new StemCache(cacheDir, path ->
                Files.move(path, Files.createTempDirectory(retired, "entry-").resolve(path.getFileName())))) {
            Files.createDirectory(retired);
            Path source = Files.writeString(directory.resolve("track"), "first source");
            Path other = Files.writeString(directory.resolve("other"), "second source");
            Path raw = directory.resolve("六轨.f32");
            int cacheFrames = 2 * 8192 + 353;
            var data = ByteBuffer.allocate(cacheFrames * StemCache.BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN);
            for (int frame = 0; frame < cacheFrames; frame++) {
                for (int stem = 0; stem < MixSettings.STEMS; stem++) {
                    data.putFloat(frame % 5 == 0 ? -0f : .125f);
                    data.putFloat(frame % 7 == 0 ? 0f : -.125f);
                }
            }
            Files.write(raw, data.array());
            var identity = StemCache.Identity.readLegacy(source);
            long compressedBudget = data.capacity() / 2;
            var progress = new ArrayList<OperationProgress.View>();
            var task = new PythonEngine.Task(event -> progress.add(event.view(0)), () -> 0);
            var rough = cache.publish(identity, "", 48000, cacheFrames, raw, null, directory, compressedBudget, true, task);
            var encoding = progress.stream().filter(event -> event.stage().equals("encode")).toList();
            require(encoding.getFirst().determinate() && encoding.getFirst().fraction() == 0
                    && encoding.getLast().fraction() == 1, "JEMA encoder did not report its measured range");
            require(progress.indexOf(encoding.getLast()) < progress.indexOf(progress.stream()
                            .filter(event -> event.stage().equals("flush")).findFirst().orElseThrow()),
                    "JEMA encoding progress did not switch to finalizing");
            require(rough.quick() && cache.lookup(identity).quick(), "rough extraction was not reusable");
            var entry = cache.publish(identity, 48000, cacheFrames, raw, null, directory, compressedBudget, false);
            require(!cache.lookup(identity).quick() && cache.lookup(identity).path().equals(entry.path())
                    && Files.isRegularFile(rough.path()), "standard output must take priority over the rough result");
            var unnamed = cache.catalog(null, "").getFirst();
            require(unnamed.title().isEmpty() && unnamed.displayName().startsWith("旧缓存"),
                    "a cache created before the title index must still be manageable");
            var named = cache.catalog(identity.digest(), "测试歌曲").getFirst();
            require(named.bytes() == Files.size(rough.path()) + Files.size(entry.path())
                    && named.quick() && named.standard(), "the catalog did not combine both profiles and their sizes");
            try (var reopened = new StemCache(cacheDir, fixtureRecycler(directory))) {
                require(reopened.catalog(null, "").getFirst().displayName().equals("测试歌曲"),
                        "the song name did not survive reopening the cache");
                require(reopened.lookup(identity).rate() == 48000, "JEMA cache was unreadable after reopening");
            }
            cache.clear(identity.digest());
            require(cache.lookup(identity) == null && !Files.exists(rough.path()), "clearing a track must clear both versions");
            require(cache.catalog(null, "").isEmpty(), "the catalog did not reflect deletion");
            entry = cache.publish(identity, 48000, cacheFrames, raw, null, directory, compressedBudget, false);
            require(entry.path().toString().endsWith(".jema") && Files.size(entry.path()) < compressedBudget,
                    "the cache limit must use compressed bytes");
            int start = 8192 - 13;
            var window = cache.readWindow(entry, start, 100);
            require(window.covers(start, 100) && !window.covers(start - 1, 100), "window seek bounds");
            for (int lane = 0; lane < window.samples().length; lane++) {
                int offset = (start * StemCache.FLOATS_PER_FRAME + lane) * Float.BYTES;
                require(Float.floatToRawIntBits(window.samples()[lane]) == data.getInt(offset),
                        "PCM bits changed across a JEMA block boundary");
            }
            require(entry.peak(5) == .125f, "JEMA metadata lost the stem peak");
            require(cache.readWindow(entry, cacheFrames - 12, 12).end() == cacheFrames,
                    "the partial final JEMA block could not be read");

            Path oldPath = Files.write(entry.path().resolveSibling("a443a298-" + identity.digest() + ".stems"),
                    new byte[] {1, 2, 3});
            var bytes = Files.readAllBytes(entry.path());
            bytes[bytes.length - 1] ^= 1;
            Files.write(entry.path(), bytes);
            try {
                cache.lookup(identity);
                throw new AssertionError("corrupt JEMA metadata was accepted");
            } catch (IOException expected) {
                require(expected.getMessage() != null, "corruption reason missing");
            }
            bytes[bytes.length - 1] ^= 1;
            Files.write(entry.path(), bytes);
            long size = Files.size(entry.path());
            var otherIdentity = StemCache.Identity.readLegacy(other);
            Path limited = Files.createDirectory(directory.resolve("over-budget"));
            try {
                cache.publish(otherIdentity, 48000, cacheFrames, raw, null, limited, size - 1, false);
                throw new AssertionError("oversized JEMA cache was published");
            } catch (IOException expected) {
                require(Files.isRegularFile(entry.path()) && Files.isRegularFile(oldPath)
                        && cache.lookup(otherIdentity) == null, "failed publishing evicted valid caches");
            }
            var second = cache.publish(otherIdentity, 48000, cacheFrames, raw, null, directory, size, false);
            require(cache.size() == size && cache.lookup(identity) == null && Files.isRegularFile(oldPath),
                    "eviction did not drop the older JEMA while leaving unsupported files alone");

            // Pinned digests survive eviction until unpinned, and reference counts stack cleanly.
            cache.pinDigest(otherIdentity.digest());
            cache.pinDigest(otherIdentity.digest());
            cache.evict(0, (Path) null);
            require(Files.isRegularFile(second.path()), "pinned cache entry was evicted");
            require(!cache.unpinDigest(otherIdentity.digest()), "unpinDigest reported final release while still pinned");
            cache.evict(0, (Path) null);
            require(Files.isRegularFile(second.path()), "still-pinned cache entry was evicted after one release");

            // Moving the cache root resolves the migrated entry even when the old path differs.
            Path migratedRoot = Files.createDirectory(directory.resolve("migrated-cache"));
            Path migratedFile = migratedRoot.resolve(second.path().getFileName());
            Files.copy(second.path(), migratedFile);
            cache.changeRoot(migratedRoot);
            require(cache.unpinDigest(otherIdentity.digest()), "unpinDigest did not report final release");
            require(!cache.unpinDigest(otherIdentity.digest()), "unpinDigest reported release for an unpinned digest");
            var oldRequest = new TrackMixSession.ExportRequest(
                    new TrackMixSession.Track(other, "Other", "id-other"),
                    otherIdentity, second, MixSettings.DEFAULT.withPreset(MixSettings.Preset.VOCALS),
                    directory, "Other - 仅人声.flac");
            var resolved = TrackMixSession.resolveExportEntry(cache, oldRequest);
            require(migratedRoot.equals(resolved.path().getParent())
                            && otherIdentity.digest().equals(CacheFileName.parse(resolved.path()).digest())
                            && resolved.rate() == 48000 && resolved.frames() == cacheFrames,
                    "export did not resolve the migrated cache entry");
            cache.evict(0, (Path) null);
            require(!Files.exists(resolved.path()) && Files.isRegularFile(second.path()),
                    "unpinned entry was not eligible for eviction after release");
            // Protected active path counts toward the limit while surviving eviction.
            cache.changeRoot(cacheDir);
            var kept = cache.publish(identity, 48000, cacheFrames, raw, null, directory, Long.MAX_VALUE, false);
            Files.setLastModifiedTime(kept.path(), java.nio.file.attribute.FileTime.fromMillis(1_000));
            Files.setLastModifiedTime(second.path(), java.nio.file.attribute.FileTime.fromMillis(2_000));
            cache.evict(Files.size(kept.path()), kept.path());
            require(Files.isRegularFile(kept.path()) && !Files.exists(second.path()),
                    "evict did not preserve the active file while trimming older/other entries to the limit");
            second = cache.publish(otherIdentity, 48000, cacheFrames, raw, null, directory, size, false);
            bytes = Files.readAllBytes(second.path());
            // The revision 1 header and six channel-count fields occupy the first 60 bytes.
            bytes[60] ^= 1;
            Files.write(second.path(), bytes);
            cache.lookup(otherIdentity);
            try {
                cache.readWindow(second, 0, 128);
                throw new AssertionError("block corruption accepted");
            } catch (IOException expected) {
                require(expected.getMessage() != null, "corruption reason missing");
            }
            require(cache.readWindow(second, cacheFrames - 12, 12).end() == cacheFrames,
                    "a corrupt block invalidated an independent seek");
            Files.writeString(source, "changed source");
            require(!identity.current(), "source rewrite not recognized");
            require(!identity.digest().equals(StemCache.Identity.readLegacy(source).digest()), "source checksum did not change");
        } finally {
            deleteFixtureTree(directory);
        }
    }

    private static void exportEvictionChecks() throws Exception {
        Path work = Files.createTempDirectory("tm-evict-").toRealPath();
        try {
            Path data = Files.createDirectory(work.resolve("app"));
            Path cacheDir = Files.createDirectory(data.resolve("cache"));
            Path exportDir = Files.createDirectory(work.resolve("exports"));
            Path sourceA = Files.writeString(work.resolve("track-a.wav"), "track a");
            Path sourceB = Files.writeString(work.resolve("track-b.wav"), "track b");
            Path sourceC = Files.writeString(work.resolve("track-c.wav"), "track c");
            var idA = StemCache.Identity.read(sourceA, path -> StemCache.Identity.readLegacy(path).digest());
            var idB = StemCache.Identity.read(sourceB, path -> StemCache.Identity.readLegacy(path).digest());
            var idC = StemCache.Identity.read(sourceC, path -> StemCache.Identity.readLegacy(path).digest());

            int frames = 4096;
            var samples = ByteBuffer.allocate(frames * StemCache.BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < frames * StemCache.FLOATS_PER_FRAME; i++) {
                samples.putFloat((i % 2 == 0) ? 0.125f : -0.125f);
            }
            Path raw = Files.write(work.resolve("stems.f32"), samples.array());

            StemCache.Entry entryA;
            StemCache.Entry entryB;
            StemCache.Entry entryC;
            try (var seed = new StemCache(cacheDir, data.resolve("codec"), fixtureRecycler(work))) {
                entryA = seed.publish(idA, "Track A", 48000, frames, raw, null, work, Long.MAX_VALUE, false);
                entryB = seed.publish(idB, "Track B", 48000, frames, raw, null, work, Long.MAX_VALUE, false);
                entryC = seed.publish(idC, "Track C", 48000, frames, raw, null, work, Long.MAX_VALUE, false);
                Files.setLastModifiedTime(entryA.path(), java.nio.file.attribute.FileTime.fromMillis(1_000));
                Files.setLastModifiedTime(entryB.path(), java.nio.file.attribute.FileTime.fromMillis(2_000));
                Files.setLastModifiedTime(entryC.path(), java.nio.file.attribute.FileTime.fromMillis(3_000));
            }
            long singleSize = Files.size(entryC.path());
            var limit = new AtomicLong(Long.MAX_VALUE);
            var trackA = new TrackMixSession.Track(sourceA, "Track A", "a");
            var trackB = new TrackMixSession.Track(sourceB, "Track B", "b");
            var trackC = new TrackMixSession.Track(sourceC, "Track C", "c");
            var selected = new AtomicReference<>(trackC);
            var vocals = MixSettings.DEFAULT.withPreset(MixSettings.Preset.VOCALS);

            try (var session = new TrackMixSession(data, selected::get, () -> null,
                    path -> StemCache.Identity.readLegacy(path).digest(), limit::get, fixtureRecycler(work))) {
                session.start();
                awaitTrack(session, trackC);
                awaitStorage(session, 3);

                // 1. Two queued exports (A and B) while C is actively playing; limit only fits 1 track.
                var reqA = new TrackMixSession.ExportRequest(trackA, idA, entryA, vocals, exportDir, "a.flac");
                var reqB = new TrackMixSession.ExportRequest(trackB, idB, entryB, vocals, exportDir, "b.flac");
                var doneA = new CompletableFuture<TrackMixJobs.Result>();
                var doneB = new CompletableFuture<TrackMixJobs.Result>();
                limit.set(singleSize);
                require(session.exportMix(reqA, exportDir.resolve("a.flac"), doneA::complete), "export A not queued");
                require(session.exportMix(reqB, exportDir.resolve("b.flac"), doneB::complete), "export B not queued");

                var resA = doneA.get(10, TimeUnit.SECONDS);
                require(resA.success(), "export A failed: " + resA.message());
                // After A finishes: A is evicted, while B (still pinned) and C (currently playing) remain intact.
                require(!Files.exists(entryA.path()), "completed export did not restore cache limit by evicting A");
                require(Files.isRegularFile(entryC.path()), "eviction after export A deleted currently playing track C");

                var resB = doneB.get(10, TimeUnit.SECONDS);
                require(resB.success(), "export B failed: " + resB.message());
                // After B finishes: B is evicted and C (currently playing) remains within limit.
                require(!Files.exists(entryB.path()) && Files.isRegularFile(entryC.path()),
                        "completed export B did not restore cache limit while keeping active track C");
                awaitStorage(session, 1);

                // 2. Cancelling a queued export must also unpin and restore the cache limit.
                limit.set(Long.MAX_VALUE);
                try (var seed = new StemCache(cacheDir, data.resolve("codec"), fixtureRecycler(work))) {
                    entryA = seed.publish(idA, "Track A", 48000, frames, raw, null, work, Long.MAX_VALUE, false);
                    Files.setLastModifiedTime(entryA.path(), java.nio.file.attribute.FileTime.fromMillis(1_000));
                }
                reqA = new TrackMixSession.ExportRequest(trackA, idA, entryA, vocals, exportDir, "a-cancelled.flac");
                var reqC = new TrackMixSession.ExportRequest(trackC, idC, entryC, vocals, exportDir, "c.flac");
                var doneC = new CompletableFuture<TrackMixJobs.Result>();
                require(session.exportMix(reqC, exportDir.resolve("c.flac"), doneC::complete), "blocker export C not queued");
                require(session.exportMix(reqA, exportDir.resolve("a-cancelled.flac"), ignored -> {}), "export A2 not queued");
                limit.set(singleSize);
                var items = session.status().queue().items();
                var queuedA = items.stream().filter(item -> "Track A".equals(item.title())).findFirst().orElseThrow();
                session.cancel(queuedA.id());
                require(doneC.get(10, TimeUnit.SECONDS).success(), "blocker export C failed");
                awaitStorage(session, 1);
                require(!Files.exists(exportDir.resolve("a-cancelled.flac")), "cancelled export A still wrote output");
                require(!Files.exists(entryA.path()) && Files.isRegularFile(entryC.path()),
                        "cancelling export A did not restore cache limit while preserving active track C");

                // 3. Queued exports whose target did not exist when chosen must not overwrite files that appear later.
                limit.set(Long.MAX_VALUE);
                Path sharedTarget = exportDir.resolve("shared-new.flac");
                Path externalTarget = exportDir.resolve("external-new.flac");
                Path confirmedTarget = exportDir.resolve("confirmed-existing.flac");
                byte[] externalBytes = "created-while-waiting".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                byte[] confirmedOriginal = "confirmed-overwrite-target".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                Files.write(confirmedTarget, confirmedOriginal);

                var doneFirstShared = new CompletableFuture<TrackMixJobs.Result>();
                var doneSecondShared = new CompletableFuture<TrackMixJobs.Result>();
                var doneExternal = new CompletableFuture<TrackMixJobs.Result>();
                var doneConfirmed = new CompletableFuture<TrackMixJobs.Result>();
                var reqCShared = new TrackMixSession.ExportRequest(trackC, idC, entryC, vocals, exportDir, "shared-new.flac");
                var reqCExternal = new TrackMixSession.ExportRequest(trackC, idC, entryC, vocals, exportDir, "external-new.flac");
                var reqCConfirmed = new TrackMixSession.ExportRequest(trackC, idC, entryC, vocals, exportDir, "confirmed-existing.flac");

                require(session.exportMix(reqCShared, sharedTarget, doneFirstShared::complete),
                        "first shared-target export not queued");
                require(session.exportMix(reqCShared, sharedTarget, doneSecondShared::complete),
                        "second shared-target export not queued");
                require(session.exportMix(reqCExternal, externalTarget, doneExternal::complete),
                        "external-target export not queued");
                require(session.exportMix(reqCConfirmed, confirmedTarget, doneConfirmed::complete),
                        "confirmed-overwrite export not queued");
                // Simulate a file appearing at externalTarget while the export is waiting in the queue.
                Files.write(externalTarget, externalBytes);

                var firstSharedResult = doneFirstShared.get(10, TimeUnit.SECONDS);
                var secondSharedResult = doneSecondShared.get(10, TimeUnit.SECONDS);
                var externalResult = doneExternal.get(10, TimeUnit.SECONDS);
                var confirmedResult = doneConfirmed.get(10, TimeUnit.SECONDS);

                require(firstSharedResult.success(), "first shared-target export failed: " + firstSharedResult.message());
                require(!secondSharedResult.success() && FlacWriter.TARGET_EXISTS_MESSAGE.equals(secondSharedResult.message()),
                        "second shared-target export should have refused overwrite, got: " + secondSharedResult);
                require(!externalResult.success() && FlacWriter.TARGET_EXISTS_MESSAGE.equals(externalResult.message()),
                        "queued export should have refused to overwrite externally created file, got: " + externalResult);
                require(java.util.Arrays.equals(externalBytes, Files.readAllBytes(externalTarget)),
                        "externally created file was modified by queued export");
                require(confirmedResult.success(), "confirmed overwrite export failed: " + confirmedResult.message());
                byte[] confirmedExported = Files.readAllBytes(confirmedTarget);
                require(confirmedExported.length > 4 && confirmedExported[0] == 'f' && confirmedExported[1] == 'L'
                                && confirmedExported[2] == 'a' && confirmedExported[3] == 'C',
                        "confirmed overwrite target was not replaced with valid FLAC");
                try (var entries = Files.list(exportDir)) {
                    require(entries.noneMatch(p -> p.getFileName().toString().startsWith(".trackmix-export-")),
                            "rejected overwrite left behind a .pending file");
                }
            }
        } finally {
            try (var stream = Files.walk(work)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    private static void cacheMigrationChecks() throws Exception {
        Path work = Files.createTempDirectory("spw-track-mix-migration-check-").toRealPath();
        try {
            Path data = Files.createDirectory(work.resolve("app"));
            Path defaultCache = Files.createDirectory(data.resolve("cache"));
            Path choice = Files.createDirectory(work.resolve("新缓存"));
            Path destination = Files.createDirectory(choice.resolve(TrackMixOptions.CACHE_FOLDER));
            var identity = StemCache.Identity.readLegacy(Files.writeString(work.resolve("song"), "song source"));
            int frames = 37;
            var samples = ByteBuffer.allocate(frames * StemCache.BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN);
            while (samples.hasRemaining()) samples.putFloat(.125f);
            Path pcm = Files.write(work.resolve("six.f32"), samples.array());
            String title = "夜曲:现场/混音";
            Path named;
            try (var cache = new StemCache(defaultCache, fixtureRecycler(work))) {
                var entry = cache.publish(identity, title, 44100, frames, pcm, null, work, Long.MAX_VALUE, false);
                named = entry.path();
                require(named.getFileName().toString().startsWith("夜曲 现场 混音 - 标准分离 [")
                        && cache.lookup(identity).path().equals(named), "readable filenames lost the lookup key");
                cache.catalog(identity.digest(), title);
            }

            var otherName = new CacheFileName(null, CacheFileName.CURRENT_MODEL, true, true, "b".repeat(64));
            Path conflict = Files.writeString(defaultCache.resolve(otherName.forTitle("原版本")), "original");
            Path existing = Files.writeString(destination.resolve(otherName.forTitle("目标版本")), "existing");
            Path oldStems = Files.writeString(defaultCache.resolve(otherName.key() + ".stems"), "unsupported");

            try (var otherFs = FileSystems.newFileSystem(work.resolve("copy-target.zip"), Map.of("create", "true"))) {
                Path copied = otherFs.getPath("/");
                var copy = CacheDirectoryMigration.prepare(defaultCache, copied, new PythonEngine.Task(progress -> {}));
                require(copy.transferred().size() == 2 && Files.isRegularFile(named)
                        && Files.mismatch(named, copied.resolve(named.getFileName().toString())) == -1,
                        "copying across filesystems failed before commit");
            }

            try (var session = new TrackMixSession(data, () -> null, () -> null, null, null, fixtureRecycler(work))) {
                session.start();
                var switched = changeDirectory(session, destination);
                require(switched.success() && switched.message().contains("1 个")
                        && session.cacheDirectory().equals(destination), "switch did not report the filename conflict");
                require(!Files.exists(named) && Files.readString(conflict).equals("original")
                        && Files.readString(existing).equals("existing") && Files.isRegularFile(oldStems),
                        "migration lost a conflict or touched an unsupported file");
                try (var cache = new StemCache(destination, data.resolve("codec"), fixtureRecycler(work))) {
                    var entry = cache.lookup(identity);
                    near(cache.readWindow(entry, 1, 3).samples()[0], .125f, "migrated PCM");
                    require(cache.catalog(null, "").stream().anyMatch(track -> track.displayName().equals(title)),
                            "the complete song title was lost during migration");
                }
                try (var reopened = new TrackMixSession(data, () -> null, () -> null, null, null, fixtureRecycler(work))) {
                    require(reopened.cacheDirectory().equals(destination), "the selected cache directory was not saved");
                }
                var reset = changeDirectory(session, null);
                require(reset.success() && session.cacheDirectory().equals(defaultCache) && Files.isRegularFile(named)
                        && !Files.exists(destination.resolve(named.getFileName())),
                        "reset did not migrate the cache back to the default directory");
            }
        } finally {
            deleteFixtureTree(work);
        }
    }

    private static TrackMixJobs.Result changeDirectory(TrackMixSession session, Path directory) throws Exception {
        var completion = new CompletableFuture<TrackMixJobs.Result>();
        require(session.changeCacheDirectory(directory, completion::complete), "cache migration was not queued");
        return completion.get(5, TimeUnit.SECONDS);
    }

    private static void playbackSessionChecks() throws Exception {
        Path directory = Files.createTempDirectory("spw-track-mix-session-check-").toAbsolutePath().normalize();
        try {
            Path config = Files.writeString(directory.resolve("settings.properties"),
                    "cacheGiB=23\nquality=true\ncpu=true\npreset=VOCALS\nsolo=8\nmute=1\ntrack.3=65\n");
            Path firstPath = Files.writeString(directory.resolve("first"), "test audio source");
            Path secondPath = Files.writeString(directory.resolve("second"), "second test audio source");
            var first = new TrackMixSession.Track(firstPath, "First", "a");
            var second = new TrackMixSession.Track(secondPath, "Second", "b");
            var selected = new AtomicReference<>(first);
            var cachedDigest = StemCache.Identity.readLegacy(secondPath).digest();
            Path cacheDir = Files.createDirectory(directory.resolve("cache"));
            Path cached = Files.write(cacheDir.resolve("9abcdef0-" + cachedDigest + ".jema"), new byte[1536]);
            Path orphan = Files.createFile(cacheDir.resolve("9abcdef0-quick-" + "a".repeat(64) + ".jema"));
            Path assets = Files.createDirectory(directory.resolve("models"));
            Path model = Files.write(assets.resolve("BS-Rofo-SW-Fixed.ckpt.part"), new byte[32]);
            var mix = MixSettings.DEFAULT.withVolume(3, 65).withMuted(1).withSolo(3);
            var preferences = new TrackMixOptions(24, true, true, true);
            try (var session = new TrackMixSession(directory, selected::get, () -> null,
                    path -> StemCache.Identity.readLegacy(path).digest(), null, fixtureRecycler(directory))) {
                require(session.options().equals(new TrackMixOptions(23, true, true, false)),
                        "legacy mix did not preserve cache and inference preferences");
                session.start();
                requireDefault(awaitTrack(session, first).mix(), "fresh startup with an old preset");
                session.setMix(ignored -> mix);
                require(session.status().mix() == mix, "mixer settings were not applied to the current track");
                var practice = mix.withVolume(1, 78).withMuted(1).withSolo(5);
                session.presets.save(" 去鼓练习 ", practice);
                require(session.status().mix() == mix, "saving a snapshot changed playback");

                var retitled = new TrackMixSession.Track(firstPath, "Retitled", "a");
                selected.set(retitled);
                require(awaitTrack(session, retitled).mix() == mix, "metadata refresh reset the same track");
                selected.set(second);
                var secondStatus = awaitTrack(session, second);
                requireDefault(secondStatus.mix(), "switch to the second track");
                var preset = secondStatus.presets().getFirst();
                session.applyPreset(second, preset.id());
                requireDefault(session.status().mix(), "preset queued before separation");
                var entry = new StemCache.Entry(cached, 44100, FRAMES, new float[6], null, true);
                session.cachePublished(secondStatus.selection().identity(), entry);
                session.applyPreset(first, preset.id());
                requireDefault(session.status().mix(), "stale preset action after switching tracks");
                session.applyPreset(second, preset.id());
                require(session.status().mix() == practice, "preset not applied to another separated track");
                session.setMix(ignored -> mix);
                selected.set(first);
                requireDefault(awaitTrack(session, first).mix(), "return to the first track");

                session.setMix(ignored -> mix);
                var anotherItem = new TrackMixSession.Track(firstPath, "Another queue item", "c");
                selected.set(anotherItem);
                requireDefault(awaitTrack(session, anotherItem).mix(), "switch between IDs that share a file");

                session.setMix(ignored -> mix);
                try (var link = new TrackMixLink(session)) {
                    checkAmllPanel(anotherItem, preferences, session, cachedDigest, cached, orphan, model);
                }
            }

            var saved = new Properties();
            try (var stream = Files.newInputStream(config)) {
                saved.load(stream);
            }
            require(saved.size() == 4 && !saved.containsKey("preset"), "configuration still contains mixer state");
            try (var restarted = new TrackMixSession(directory, selected::get, () -> null, null, null, fixtureRecycler(directory))) {
                require(restarted.options().equals(preferences), "cache or inference preferences were lost");
                requireDefault(restarted.status().mix(), "restart after editing the mixer");
                var presets = restarted.presets;
                var restored = presets.items().getFirst();
                var levels = restored.mix();
                require(restored.name().equals("去鼓练习") && levels.muteMask() == 2 && levels.soloMask() == 42
                                && levels.configuredVolume(1) == 78 && levels.effectiveVolume(1) == 0
                                && levels.withMuted(1).effectiveVolume(1) == 78 && levels.effectiveVolume(3) == 65,
                        "named preset lost hidden fader levels or multi-solo state");
                presets.save(restored.name(), levels.withPreset(MixSettings.Preset.INSTRUMENTAL));
                var replacement = presets.items().getFirst();
                require(presets.items().size() == 1 && replacement.id() != restored.id()
                                && replacement.mix().muteMask() == 1 && replacement.mix().soloMask() == 0
                                && replacement.mix().configuredVolume(3) == 100,
                        "overwriting with accompaniment kept hidden custom settings");
                presets.remove(replacement);
                require(new MixPresets(directory.resolve("presets.properties")).items().isEmpty(),
                        "deleted preset reappeared on restart");
            }
        } finally {
            deleteFixtureTree(directory);
        }
    }

    private static TrackMixSession.Status awaitTrack(TrackMixSession session, TrackMixSession.Track expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var status = session.status();
            if (status.selection() != null && expected.equals(status.selection().track())
                    && status.selection().identity() != null) {
                return status;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("test song did not become current: " + expected.title());
    }

    private static void requireDefault(MixSettings mix, String context) {
        require(mix.preset == MixSettings.Preset.ORIGINAL && mix.muteMask() == 0 && mix.soloMask() == 0, context);
        for (int lane = 0; lane < MixSettings.STEMS; lane++) {
            require(mix.effectiveVolume(lane) == 100, context + ": a fader retained its previous value");
        }
    }

    private static void checkAmllPanel(TrackMixSession.Track track, TrackMixOptions preferences, TrackMixSession session,
                                       String cachedDigest, Path cached, Path orphan, Path model) throws Exception {
        var server = ManagementFactory.getPlatformMBeanServer();
        var name = new ObjectName("io.github.gaboron.amllspw:type=PlayerPanel,version=1,provider=dev.gaboron.spwtrackmix");
        var spectrum = new ObjectName("io.github.gaboron.amllspw:type=SpectrumSource,version=1,provider=dev.gaboron.spwtrackmix");
        var context = Map.of("trackId", track.id(), "path", track.path().toString());
        var render = new String[]{"java.lang.String", "java.util.Map"};
        var edit = new String[]{"java.lang.String", "java.util.Map", "java.lang.String", "int"};
        var descriptor = (Map<?, ?>) server.getAttribute(name, "Descriptor");
        require(descriptor.get("label").equals("六轨混音") && ((String) descriptor.get("svg")).contains("<svg"),
                "the generic toolbar contribution did not include its icon");
        var main = (List<?>) server.invoke(name, "render", new Object[]{"fixture", context}, render);
        require(main.stream().anyMatch(row -> "quick".equals(((Map<?, ?>) row).get("action"))),
                "generic panel did not offer quick separation for the selected track");
        var header = findControl(main, "id", "heading");
        var headerChildren = (List<?>) header.get("children");
        var export = findControl(headerChildren, "action", "export");
        var gear = findControl(headerChildren, "action", "settings");
        require(export != null && "chip".equals(export.get("style")) && ((String) export.get("svg")).contains("<svg")
                        && Boolean.FALSE.equals(export.get("enabled"))
                        && gear != null && "chip".equals(gear.get("style")) && ((String) gear.get("svg")).contains("<circle")
                        && headerChildren.indexOf(export) == headerChildren.indexOf(gear) - 1,
                "mixer header did not place the export icon directly left of the settings icon");
        var stale = (List<?>) server.invoke(name, "render", new Object[]{"fixture",
                Map.of("trackId", "previous", "path", track.path().toString())}, render);
        require(stale.stream().noneMatch(row -> "quick".equals(((Map<?, ?>) row).get("action"))),
                "a stale host selection exposed actions for a different track");

        server.invoke(name, "action", new Object[]{"fixture", context, "settings", 0}, edit);
        var settings = (List<?>) server.invoke(name, "render", new Object[]{"fixture", context}, render);
        require(findControl(settings, "text", "未就绪 · 32 B") != null
                && findControl(settings, "action", "chooseCacheDirectory") != null
                && findControl(settings, "action", "resetCacheDirectory") != null
                && findControl(settings, "action", "deleteAll") == null,
                "settings should show the model's disk usage and a single entry to manage the cache");
        server.invoke(name, "action", new Object[]{"fixture", context, "manageCache", 0}, edit);
        var cache = (List<?>) server.invoke(name, "render", new Object[]{"fixture", context}, render);
        var buttons = findControl(cache, "id", "cache-actions");
        require(buttons != null && Integer.valueOf(8).equals(buttons.get("gap"))
                && findControl((List<?>) buttons.get("children"), "action", "back") != null
                && findControl((List<?>) buttons.get("children"), "action", "deleteAll") != null,
                "cache actions must share a row with spacing");
        require(findControl(cache, "text", "2 首 · 已占用 1.5 KiB") != null
                && findControl(cache, "text", "标准分离 · 1.5 KiB") != null
                && findControl(cache, "action", "delete." + cachedDigest) != null,
                "cache manager did not show the non-playing song and its size");
        require(findControl(cache, "text", "Second") != null, "playing a song did not label the matching legacy cache");
        server.invoke(name, "action", new Object[]{"fixture", context, "delete." + cachedDigest, 0}, edit);
        var pending = (List<?>) server.invoke(name, "render", new Object[]{"fixture", context}, render);
        require(Files.isRegularFile(cached) && findControl(pending, "action", "confirmCache") != null,
                "the cache entry must remain on disk until confirmed");
        server.invoke(name, "action", new Object[]{"fixture", context, "cancelCache", 0}, edit);
        server.invoke(name, "action", new Object[]{"fixture", context, "confirmCache", 0}, edit);
        require(Files.isRegularFile(cached), "cancelled deletion must not remove the cache");
        server.invoke(name, "action", new Object[]{"fixture", context, "delete." + cachedDigest, 0}, edit);
        server.invoke(name, "action", new Object[]{"fixture", context, "confirmCache", 0}, edit);
        awaitStorage(session, 1);
        var remaining = (List<?>) server.invoke(name, "render", new Object[]{"fixture", context}, render);
        require(!Files.exists(cached) && Files.isRegularFile(orphan)
                && findControl(remaining, "text", "1 首 · 已占用 0 B") != null,
                "deleting a song removed or counted the wrong cache files");
        server.invoke(name, "action", new Object[]{"fixture", context, "deleteAll", 0}, edit);
        server.invoke(name, "action", new Object[]{"fixture", context, "confirmCache", 0}, edit);
        awaitStorage(session, 0);
        var empty = (List<?>) server.invoke(name, "render", new Object[]{"fixture", context}, render);
        require(findControl(empty, "text", "暂无缓存，已占用 0 B") != null && !Files.exists(orphan)
                && Files.isRegularFile(track.path()) && Files.isRegularFile(model),
                "deletion must update the total, preserve the source, and preserve the model");
        require(findControl(empty, "id", "job-notice") != null, "the open panel did not show its completion");
        var reopened = (List<?>) server.invoke(name, "render", new Object[]{"reopened", context}, render);
        require(findControl(reopened, "id", "job-notice") == null, "a reopened panel showed an earlier completion");
        server.invoke(name, "close", new Object[]{"reopened"}, new String[]{"java.lang.String"});
        server.invoke(name, "action", new Object[]{"fixture", context, "backFromCache", 0}, edit);
        server.invoke(name, "action", new Object[]{"fixture", context, "cacheGiB", preferences.cacheGiB()}, edit);
        server.invoke(name, "action", new Object[]{"fixture", context, "cpu", 0}, edit);
        server.invoke(name, "action", new Object[]{"fixture", context, "fp16", 0}, edit);
        server.invoke(name, "action", new Object[]{"fixture", context, "cpu", 0}, edit);
        require(session.options().cacheGiB() == 23, "an uncommitted panel draft changed settings");
        server.invoke(name, "action", new Object[]{"fixture", context, "save", 0}, edit);
        require(session.options().equals(preferences), "the generic panel did not persist the requested preferences");
        server.invoke(name, "close", new Object[]{"fixture"}, new String[]{"java.lang.String"});
        require(server.invoke(spectrum, "spectrum", new Object[]{track.path().toString(), 0L},
                new String[]{"java.lang.String", "long"}) == null, "inactive spectrum must fall back to original PCM");
    }

    private static void amllNavigationChecks() throws Exception {
        var directory = Files.createTempDirectory("spw-track-mix-panel-").toAbsolutePath().normalize();
        try (var session = new TrackMixSession(directory, () -> null, () -> null, null, null, fixtureRecycler(directory))) {
            var cache = Files.createDirectory(directory.resolve("cache"));
            for (int index = 0; index < 13; index++) {
                Files.createFile(cache.resolve("9abcdef0-%064x.jema".formatted(index)));
            }
            session.start();
            awaitStorage(session, 13);
            var panel = new TrackMixPanel(session, new CacheDirectoryActions(session));
            var context = Map.of("trackId", "", "path", "");
            var mixer = panel.render("nav", context);
            require("mixer".equals(mixer.getFirst().get("pageKey")) && findControl(mixer, "action", "quick") == null,
                    "a non-local source should open the mixer without separation controls");
            panel.action("nav", context, "settings", 0);
            panel.action("nav", context, "cacheGiB", 37);
            panel.action("nav", context, "manageCache", 0);
            var first = panel.render("nav", context).getFirst();
            panel.action("nav", context, "nextPage", 0);
            var second = panel.render("nav", context).getFirst();
            require("cache".equals(first.get("pageKey")) && "cache".equals(second.get("pageKey"))
                    && "cache-0".equals(first.get("scrollKey")) && "cache-1".equals(second.get("scrollKey")),
                    "pagination should reset scrolling without pushing another submenu");
            panel.action("nav", context, "deleteAll", 0);
            panel.action("nav", context, "back", 0);
            var settings = panel.render("nav", context);
            require("settings".equals(settings.getFirst().get("pageKey"))
                    && findControl(settings, "action", "back") != null
                    && Integer.valueOf(37).equals(findControl(settings, "action", "cacheGiB").get("value")),
                    "returning from cache should preserve the settings draft");
            panel.action("nav", context, "manageCache", 0);
            require(findControl(panel.render("nav", context), "action", "confirmCache") == null,
                    "returning from cache should dismiss a pending deletion");
            panel.action("nav", context, "back", 0);
            panel.action("nav", context, "back", 0);
            require("mixer".equals(panel.render("nav", context).getFirst().get("pageKey"))
                    && session.options().cacheGiB() != 37, "returning to the mixer should discard the draft");
        } finally {
            deleteFixtureTree(directory);
        }
    }

    private static void awaitStorage(TrackMixSession session, int tracks) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var catalog = session.cacheCatalog();
            if (catalog != null && catalog.tracks().size() == tracks && session.status().queue().items().isEmpty()) return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("cache maintenance did not finish with " + tracks + " cached tracks");
    }

    private static Map<?, ?> findControl(List<?> controls, String property, String expected) {
        for (Object item : controls) {
            var control = (Map<?, ?>) item;
            if (expected.equals(control.get(property))) return control;
            if (control.get("children") instanceof List<?> children) {
                var match = findControl(children, property, expected);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void queueChecks() {
        var work = new ArrayDeque<Runnable>();
        var ran = new ArrayList<String>();
        var clock = new AtomicLong();
        try (var jobs = new TrackMixJobs(work::addLast, () -> {}, clock::get)) {
            jobs.separate("First song", "a", false, task -> {
                ran.add("a");
                task.measure("gpu32", OperationProgress.Unit.AUDIO_SECONDS, 48, 100);
                var view = jobs.snapshot("b");
                require(view.currentQueued() && view.items().size() == 2, "new song is not queued");
                var active = view.items().getFirst();
                require(active.title().equals("First song") && active.running()
                        && active.progress().fraction() == .48, "switching tracks changed the active job label or progress");
                return "finished";
            });
            jobs.separate("Second song", "b", true, task -> {
                ran.add("b");
                return "finished";
            });
            jobs.separate("Duplicate of second song", "b", false, task -> {
                throw new AssertionError("duplicate job ran");
            });
            jobs.separate("Third song", "c", false, task -> {
                throw new AssertionError("cancelled queued job ran");
            });
            var initial = jobs.snapshot("c");
            require(initial.items().size() == 3 && !initial.items().get(1).running()
                    && initial.items().get(1).kind() == TrackMixJobs.Kind.QUICK, "queue order or kind lost");
            jobs.cancel(initial.items().getLast().id());
            require(!jobs.snapshot("c").currentQueued(), "queued cancellation was ignored");

            work.removeFirst().run();
            var next = jobs.snapshot("b");
            require(next.items().size() == 1 && next.items().getFirst().title().equals("Second song")
                    && next.items().getFirst().running(), "next song was not promoted");
            require(next.notice().startsWith("First song"), "completion notice used a different song title");
            work.removeFirst().run();
            require(ran.equals(List.of("a", "b")) && jobs.snapshot("b").items().isEmpty(), "queue did not drain");

            jobs.separate("Never started", "a", true, task -> {
                throw new AssertionError("cancelled active job ran");
            });
            jobs.cancel(jobs.snapshot("a").items().getFirst().id());
            work.removeFirst().run();
            require(jobs.snapshot("a").notice().contains("已取消"), "active cancellation did not finish");
            clock.set(TimeUnit.SECONDS.toNanos(8));
            require(jobs.snapshot("a").notice().isEmpty(), "a job notice outlived its display duration");

            var exportResult = new AtomicReference<TrackMixJobs.Result>();
            var cleanupCalls = new AtomicLong();
            require(jobs.export("Export song", task -> {
                task.measure("export-flac", OperationProgress.Unit.BYTES, 512, 1024);
                var snap = jobs.snapshot("a");
                require(!snap.currentQueued() && snap.items().size() == 1
                        && snap.items().getFirst().kind() == TrackMixJobs.Kind.EXPORT
                        && snap.items().getFirst().progress().label().startsWith("导出 FLAC 50%"),
                        "export job snapshot mismatch");
                return "已导出 mix.flac";
            }, exportResult::set, cleanupCalls::incrementAndGet), "export job was not queued");
            work.removeFirst().run();
            require(exportResult.get() != null && exportResult.get().success()
                    && exportResult.get().message().equals("已导出 mix.flac")
                    && cleanupCalls.get() == 1, "export job callback or cleanup mismatch");

            // Active blocker + queued export cancelled before running must still invoke cleanup.
            jobs.separate("Blocker", "blocker", false, task -> "done");
            require(jobs.export("Cancelled export", task -> {
                throw new AssertionError("cancelled export ran");
            }, null, cleanupCalls::incrementAndGet), "queued export was rejected");
            int queuedExportId = jobs.snapshot(null).items().getLast().id();
            jobs.cancel(queuedExportId);
            require(cleanupCalls.get() == 2, "queued export cancellation did not run cleanup");

            // Closing the queue must invoke cleanup for remaining waiting exports.
            require(jobs.export("Closed export", task -> {
                throw new AssertionError("closed export ran");
            }, null, cleanupCalls::incrementAndGet), "second queued export was rejected");
            jobs.close();
            require(cleanupCalls.get() == 3, "closing the queue did not release waiting export cleanup");
        }
    }

    private static void progressChecks() {
        var clock = new AtomicLong();
        var latest = new AtomicReference<OperationProgress>();
        var task = new PythonEngine.Task(latest::set, clock::get);
        task.workerProgress("trackmix\tconnect");
        clock.set(TimeUnit.SECONDS.toNanos(3));
        var connecting = latest.get().view(clock.get());
        require(!connecting.determinate() && connecting.label().contains("已用 3 秒"),
                "an unmeasurable stage must show elapsed time");

        task.workerProgress("trackmix\tdownload\t3145728\t4194304");
        var resumed = latest.get().view(clock.get());
        require(resumed.determinate() && resumed.fraction() == .75 && !resumed.label().contains("MiB/s"),
                "resumed bytes counted toward network speed");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        task.workerProgress("trackmix\tdownload\t3670016\t4194304");
        require(latest.get().view(clock.get()).label().contains("512.0 KiB/s"), "transfer speed used the wrong interval");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(5));
        require(!latest.get().view(clock.get()).label().contains("KiB/s"), "stalled transfer kept showing stale speed");
        task.workerProgress("trackmix\tconnect");
        task.workerProgress("trackmix\tdownload\t0\t4194304");
        require(latest.get().view(clock.get()).label().equals("下载模型 0%"), "download retry kept the old progress");
        task.workerProgress("trackmix\tdownload\t4194303\t4194304");
        require(latest.get().view(clock.get()).label().equals("下载模型 99%"), "incomplete download rounded to 100%");
        task.workerProgress("trackmix\tdownload\t4194304\t4194304");
        require(latest.get().view(clock.get()).label().startsWith("下载模型 100%"), "completion percentage was hidden");

        task.measure("dependency-download", OperationProgress.Unit.BYTES, 0, 0);
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        task.measure("dependency-download", OperationProgress.Unit.BYTES, 2048, 0);
        var unknownSize = latest.get().view(clock.get());
        require(!unknownSize.determinate() && unknownSize.label().contains("2.0 KiB/s"),
                "a transfer without a total can still show measured speed");
        task.cancel();
        task.stage("verify");
        require(latest.get().stage().equals("dependency-download"), "cancelled jobs continued to publish progress");
    }

    private static void fill(MemorySegment memory, float value) {
        for (long index = 0; index < memory.byteSize() / Float.BYTES; index++) {
            memory.setAtIndex(FLOAT, index, value);
        }
    }

    static void near(float actual, float expected, String label) {
        require(Math.abs(actual - expected) <= 3.1e-5f, label + ": expected " + expected + ", actual " + actual);
    }

    static void require(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
