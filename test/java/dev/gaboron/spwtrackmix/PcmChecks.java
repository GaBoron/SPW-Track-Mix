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
        metadataChecks();
        loudnessChecks();
        spectrumChecks();
        cacheChecks();
        cacheMigrationChecks();
        playbackSessionChecks();
        amllNavigationChecks();
        queueChecks();
        progressChecks();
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
        try {
            byte[] jpegMagic = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 'J', 'F', 'I', 'F'};
            byte[] pngMagic = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00};
            byte[] pictureBlock = AudioMetadata.buildPictureBlock(3, "image/jpeg", "Cover", jpegMagic, 0, jpegMagic.length);
            byte[] pngPictureBlock = AudioMetadata.buildPictureBlock(3, "image/png", "", pngMagic, 0, pngMagic.length);

            // 1. FLAC source metadata + PICTURE + METADATA_BLOCK_PICTURE + re-export replacing old TRACKMIX_* tags.
            var sourceComments = List.of(
                    new AudioMetadata.Comment("TITLE", "星晴"),
                    new AudioMetadata.Comment("ARTIST", "周杰伦"),
                    new AudioMetadata.Comment("ARTIST", "Guest"),
                    new AudioMetadata.Comment("ALBUM", "Jay"),
                    new AudioMetadata.Comment("TRACKMIX_PRESET", "OLD"),
                    new AudioMetadata.Comment("TRACKMIX_VOCALS_VOLUME", "5"),
                    new AudioMetadata.Comment("REPLAYGAIN_TRACK_GAIN", "-6.2 dB"),
                    new AudioMetadata.Comment("METADATA_BLOCK_PICTURE",
                            java.util.Base64.getEncoder().encodeToString(pictureBlock)),
                    new AudioMetadata.Comment("METADATA_BLOCK_PICTURE",
                            java.util.Base64.getEncoder().encodeToString(pngPictureBlock)));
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

            AudioMetadata parsedFlac = AudioMetadata.read(sourceFlac);
            require(parsedFlac.blocks().size() == 2,
                    "expected deduplicated JPEG + PNG PICTURE blocks from FLAC, got " + parsedFlac.blocks().size());
            require(parsedFlac.comments().stream().noneMatch(c -> c.key().equalsIgnoreCase("METADATA_BLOCK_PICTURE")),
                    "METADATA_BLOCK_PICTURE should be promoted to a PICTURE block");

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
            require(readBack.blocks().size() == 2
                            && java.util.Arrays.equals(readBack.blocks().get(0).data(), pictureBlock)
                            && java.util.Arrays.equals(readBack.blocks().get(1).data(), pngPictureBlock),
                    "exported FLAC did not preserve embedded PICTURE blocks");
            require(values(readBack, "TITLE").equals(List.of("星晴")), "source TITLE should be kept");
            require(values(readBack, "ARTIST").equals(List.of("周杰伦", "Guest")), "multi-value ARTIST lost");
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
            AudioMetadata parsedMp3 = AudioMetadata.read(mp3);
            require(values(parsedMp3, "TITLE").equals(List.of("青花瓷"))
                            && values(parsedMp3, "ARTIST").equals(List.of("周杰伦", "方文山"))
                            && values(parsedMp3, "TRACKNUMBER").equals(List.of("3"))
                            && values(parsedMp3, "TRACKTOTAL").equals(List.of("11"))
                            && values(parsedMp3, "GENRE").equals(List.of("Pop"))
                            && values(parsedMp3, "MOOD_TAG").equals(List.of("Calm"))
                            && values(parsedMp3, "LYRICS").equals(List.of("素胚勾勒"))
                            && values(parsedMp3, "COMMENT").equals(List.of("User note"))
                            && parsedMp3.comments().stream().noneMatch(c -> c.key().startsWith("ITUN"))
                            && parsedMp3.blocks().size() == 1,
                    "ID3v2.4 metadata mismatch: " + parsedMp3.comments());

            // 3. ID3v2.3 with UTF-16 BOM + TYER/TDAT + ID3v1 fallback.
            Path mp3v23 = temp.resolve("v23.mp3");
            Files.write(mp3v23, buildId3v23());
            AudioMetadata parsedV23 = AudioMetadata.read(mp3v23);
            require(values(parsedV23, "TITLE").equals(List.of("晴天"))
                            && values(parsedV23, "DATE").equals(List.of("2003-07-31")),
                    "ID3v2.3 metadata mismatch: " + parsedV23.comments());

            Path mp3v1 = temp.resolve("v1.mp3");
            Files.write(mp3v1, buildId3v1());
            AudioMetadata parsedV1 = AudioMetadata.read(mp3v1);
            require(values(parsedV1, "TITLE").equals(List.of("Old Track"))
                            && values(parsedV1, "ARTIST").equals(List.of("Artist"))
                            && values(parsedV1, "TRACKNUMBER").equals(List.of("7"))
                            && values(parsedV1, "GENRE").equals(List.of("Rock")),
                    "ID3v1 fallback mismatch: " + parsedV1.comments());

            // 4. Ogg Opus metadata with OpusTags and METADATA_BLOCK_PICTURE.
            Path opus = temp.resolve("sample.opus");
            Files.write(opus, buildOggOpus(pictureBlock));
            AudioMetadata parsedOpus = AudioMetadata.read(opus);
            require(values(parsedOpus, "TITLE").equals(List.of("Opus Song"))
                            && values(parsedOpus, "ARTIST").equals(List.of("Opus Artist"))
                            && parsedOpus.blocks().size() == 1
                            && java.util.Arrays.equals(parsedOpus.blocks().getFirst().data(), pictureBlock),
                    "Ogg Opus metadata mismatch: " + parsedOpus.comments());

            // 5. MP4 / M4A metadata (moov/udta/meta/ilst, trkn, disk, gnre, covr, freeform ----, skip iTun*).
            Path m4a = temp.resolve("sample.m4a");
            Files.write(m4a, buildMp4(jpegMagic));
            AudioMetadata parsedM4a = AudioMetadata.read(m4a);
            require(values(parsedM4a, "TITLE").equals(List.of("七里香"))
                            && values(parsedM4a, "ARTIST").equals(List.of("Jay Chou"))
                            && values(parsedM4a, "TRACKNUMBER").equals(List.of("2"))
                            && values(parsedM4a, "TRACKTOTAL").equals(List.of("10"))
                            && values(parsedM4a, "DISCNUMBER").equals(List.of("1"))
                            && values(parsedM4a, "DISCTOTAL").equals(List.of("2"))
                            && values(parsedM4a, "GENRE").equals(List.of("Pop"))
                            && values(parsedM4a, "CUSTOM_TAG").equals(List.of("Hello"))
                            && parsedM4a.comments().stream().noneMatch(c -> c.key().startsWith("ITUN"))
                            && parsedM4a.blocks().size() == 1,
                    "MP4 metadata mismatch: " + parsedM4a.comments());

            // 6. WAV LIST/INFO and WAV with embedded id3 chunk (id3 takes precedence).
            Path wavInfo = temp.resolve("info.wav");
            Files.write(wavInfo, buildWavWithInfo());
            AudioMetadata parsedWavInfo = AudioMetadata.read(wavInfo);
            require(values(parsedWavInfo, "TITLE").equals(List.of("Wave Info"))
                            && values(parsedWavInfo, "ARTIST").equals(List.of("Wave Artist")),
                    "WAV LIST/INFO mismatch: " + parsedWavInfo.comments());

            Path wavId3 = temp.resolve("id3.wav");
            Files.write(wavId3, buildWavWithInfoAndId3());
            AudioMetadata parsedWavId3 = AudioMetadata.read(wavId3);
            require(values(parsedWavId3, "TITLE").equals(List.of("晴天"))
                            && values(parsedWavId3, "DATE").equals(List.of("2003-07-31")),
                    "WAV id3 chunk should take precedence over LIST/INFO: " + parsedWavId3.comments());

            // 7. APEv2 footer metadata + Cover Art (Front).
            Path ape = temp.resolve("sample.wv");
            Files.write(ape, buildApev2(pngMagic));
            AudioMetadata parsedApe = AudioMetadata.read(ape);
            require(values(parsedApe, "TITLE").equals(List.of("APE Song"))
                            && values(parsedApe, "ALBUMARTIST").equals(List.of("APE AA"))
                            && values(parsedApe, "DATE").equals(List.of("2024"))
                            && parsedApe.blocks().size() == 1,
                    "APEv2 metadata mismatch: " + parsedApe.comments());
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

    private static byte[] oggPage(byte headerType, int serial, int sequence, byte[] packet) {
        var segs = new java.io.ByteArrayOutputStream();
        int rem = packet.length;
        while (rem >= 255) {
            segs.write(255);
            rem -= 255;
        }
        segs.write(rem);
        byte[] lacing = segs.toByteArray();
        var bb = ByteBuffer.allocate(27 + lacing.length + packet.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("OggS".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        bb.put((byte) 0).put(headerType).putLong(0).putInt(serial).putInt(sequence).putInt(0);
        bb.put((byte) lacing.length).put(lacing).put(packet);
        return bb.array();
    }

    private static byte[] buildOggOpus(byte[] pictureBlock) {
        var comment = new java.io.ByteArrayOutputStream();
        comment.writeBytes("OpusTags".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        byte[] vendor = "test".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        comment.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(vendor.length).array());
        comment.writeBytes(vendor);
        String[] entries = {
                "TITLE=Opus Song",
                "ARTIST=Opus Artist",
                "METADATA_BLOCK_PICTURE=" + java.util.Base64.getEncoder().encodeToString(pictureBlock)
        };
        comment.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(entries.length).array());
        for (String e : entries) {
            byte[] b = e.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            comment.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(b.length).array());
            comment.writeBytes(b);
        }
        var out = new java.io.ByteArrayOutputStream();
        out.writeBytes(oggPage((byte) 2, 1, 0, "OpusHead".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)));
        out.writeBytes(oggPage((byte) 0, 1, 1, comment.toByteArray()));
        return out.toByteArray();
    }

    private static byte[] mp4Box(String type, byte[] content) {
        var bb = ByteBuffer.allocate(8 + content.length).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(8 + content.length);
        bb.put(type.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        bb.put(content);
        return bb.array();
    }

    private static byte[] mp4Data(int dataType, byte[] value) {
        var bb = ByteBuffer.allocate(8 + value.length).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(dataType).putInt(0).put(value);
        return mp4Box("data", bb.array());
    }

    private static byte[] buildMp4(byte[] jpeg) {
        var ilst = new java.io.ByteArrayOutputStream();
        ilst.writeBytes(mp4Box("\u00A9nam", mp4Data(1, "七里香".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        ilst.writeBytes(mp4Box("\u00A9ART", mp4Data(1, "Jay Chou".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        ilst.writeBytes(mp4Box("trkn", mp4Data(0, new byte[]{0, 0, 0, 2, 0, 10, 0, 0})));
        ilst.writeBytes(mp4Box("disk", mp4Data(0, new byte[]{0, 0, 0, 1, 0, 2})));
        ilst.writeBytes(mp4Box("gnre", mp4Data(0, new byte[]{0, 14}))); // 1-based Pop (13 + 1)
        ilst.writeBytes(mp4Box("covr", mp4Data(13, jpeg)));
        byte[] customMean = new byte[4 + "com.apple.iTunes".length()];
        System.arraycopy("com.apple.iTunes".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, customMean, 4, 16);
        byte[] customName = new byte[4 + "Custom Tag".length()];
        System.arraycopy("Custom Tag".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, customName, 4, 10);
        var freeform = new java.io.ByteArrayOutputStream();
        freeform.writeBytes(mp4Box("mean", customMean));
        freeform.writeBytes(mp4Box("name", customName));
        freeform.writeBytes(mp4Data(1, "Hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        ilst.writeBytes(mp4Box("----", freeform.toByteArray()));

        byte[] ignoredName = new byte[4 + "iTunSMPB".length()];
        System.arraycopy("iTunSMPB".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, ignoredName, 4, 8);
        var ignored = new java.io.ByteArrayOutputStream();
        ignored.writeBytes(mp4Box("mean", customMean));
        ignored.writeBytes(mp4Box("name", ignoredName));
        ignored.writeBytes(mp4Data(1, "0 0 0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        ilst.writeBytes(mp4Box("----", ignored.toByteArray()));

        var meta = new java.io.ByteArrayOutputStream();
        meta.writeBytes(new byte[4]);
        meta.writeBytes(mp4Box("ilst", ilst.toByteArray()));
        byte[] moov = mp4Box("moov", mp4Box("udta", mp4Box("meta", meta.toByteArray())));
        var out = new java.io.ByteArrayOutputStream();
        out.writeBytes(mp4Box("ftyp", "M4A \0\0\0\0".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)));
        out.writeBytes(moov);
        return out.toByteArray();
    }

    private static byte[] wavChunk(String id, byte[] payload) {
        int pad = payload.length & 1;
        var bb = ByteBuffer.allocate(8 + payload.length + pad).order(ByteOrder.LITTLE_ENDIAN);
        bb.put(id.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        bb.putInt(payload.length).put(payload);
        if (pad == 1) bb.put((byte) 0);
        return bb.array();
    }

    private static byte[] buildWavWithInfo() {
        var info = new java.io.ByteArrayOutputStream();
        info.writeBytes("INFO".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        info.writeBytes(wavChunk("INAM", "Wave Info\0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        info.writeBytes(wavChunk("IART", "Wave Artist\0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        byte[] list = wavChunk("LIST", info.toByteArray());
        var bb = ByteBuffer.allocate(12 + list.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).putInt(4 + list.length);
        bb.put("WAVE".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).put(list);
        return bb.array();
    }

    private static byte[] buildWavWithInfoAndId3() {
        var info = new java.io.ByteArrayOutputStream();
        info.writeBytes("INFO".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        info.writeBytes(wavChunk("INAM", "Ignored Info\0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        byte[] list = wavChunk("LIST", info.toByteArray());
        byte[] id3 = wavChunk("id3 ", buildId3v23());
        var bb = ByteBuffer.allocate(12 + list.length + id3.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).putInt(4 + list.length + id3.length);
        bb.put("WAVE".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).put(list).put(id3);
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
            try (var reopened = new StemCache(cacheDir, WindowsRecycle::recycle)) {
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
            cache.evict(0, null);
            require(Files.isRegularFile(second.path()), "pinned cache entry was evicted");
            cache.unpinDigest(otherIdentity.digest());
            cache.evict(0, null);
            require(Files.isRegularFile(second.path()), "still-pinned cache entry was evicted after one release");

            // Moving the cache root resolves the migrated entry even when the old path differs.
            Path migratedRoot = Files.createDirectory(directory.resolve("migrated-cache"));
            Path migratedFile = migratedRoot.resolve(second.path().getFileName());
            Files.copy(second.path(), migratedFile);
            cache.changeRoot(migratedRoot);
            cache.unpinDigest(otherIdentity.digest());
            var oldRequest = new TrackMixSession.ExportRequest(
                    new TrackMixSession.Track(other, "Other", "id-other"),
                    otherIdentity, second, MixSettings.DEFAULT.withPreset(MixSettings.Preset.VOCALS),
                    directory, "Other - 仅人声.flac");
            var resolved = TrackMixSession.resolveExportEntry(cache, oldRequest);
            require(migratedRoot.equals(resolved.path().getParent())
                            && otherIdentity.digest().equals(CacheFileName.parse(resolved.path()).digest())
                            && resolved.rate() == 48000 && resolved.frames() == cacheFrames,
                    "export did not resolve the migrated cache entry");
            cache.evict(0, null);
            require(!Files.exists(resolved.path()) && Files.isRegularFile(second.path()),
                    "unpinned entry was not eligible for eviction after release");
            cache.changeRoot(cacheDir);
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
            WindowsRecycle.recycle(directory);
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
            try (var cache = new StemCache(defaultCache, WindowsRecycle::recycle)) {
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

            try (var session = new TrackMixSession(data, () -> null)) {
                session.start();
                var switched = changeDirectory(session, destination);
                require(switched.success() && switched.message().contains("1 个")
                        && session.cacheDirectory().equals(destination), "switch did not report the filename conflict");
                require(!Files.exists(named) && Files.readString(conflict).equals("original")
                        && Files.readString(existing).equals("existing") && Files.isRegularFile(oldStems),
                        "migration lost a conflict or touched an unsupported file");
                try (var cache = new StemCache(destination, data.resolve("codec"), WindowsRecycle::recycle)) {
                    var entry = cache.lookup(identity);
                    near(cache.readWindow(entry, 1, 3).samples()[0], .125f, "migrated PCM");
                    require(cache.catalog(null, "").stream().anyMatch(track -> track.displayName().equals(title)),
                            "the complete song title was lost during migration");
                }
                try (var reopened = new TrackMixSession(data, () -> null)) {
                    require(reopened.cacheDirectory().equals(destination), "the selected cache directory was not saved");
                }
                var reset = changeDirectory(session, null);
                require(reset.success() && session.cacheDirectory().equals(defaultCache) && Files.isRegularFile(named)
                        && !Files.exists(destination.resolve(named.getFileName())),
                        "reset did not migrate the cache back to the default directory");
            }
        } finally {
            WindowsRecycle.recycle(work);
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
                    path -> StemCache.Identity.readLegacy(path).digest())) {
                require(session.options().equals(new TrackMixOptions(23, true, true, false)),
                        "legacy mix did not preserve cache and inference preferences");
                session.start();
                requireDefault(awaitTrack(session, first).mix(), "fresh startup with an old preset");
                session.setMix(ignored -> mix);
                require(session.status().mix() == mix, "mixer settings were not applied to the current track");

                var retitled = new TrackMixSession.Track(firstPath, "Retitled", "a");
                selected.set(retitled);
                require(awaitTrack(session, retitled).mix() == mix, "metadata refresh reset the same track");
                selected.set(second);
                requireDefault(awaitTrack(session, second).mix(), "switch to the second track");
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
            try (var restarted = new TrackMixSession(directory, selected::get)) {
                require(restarted.options().equals(preferences), "cache or inference preferences were lost");
                requireDefault(restarted.status().mix(), "restart after editing the mixer");
            }
        } finally {
            WindowsRecycle.recycle(directory);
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
        try (var session = new TrackMixSession(directory, () -> null)) {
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
            WindowsRecycle.recycle(directory);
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
