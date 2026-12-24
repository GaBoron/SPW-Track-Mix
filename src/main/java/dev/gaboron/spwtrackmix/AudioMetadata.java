package dev.gaboron.spwtrackmix;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Container-independent metadata (Vorbis comments and RFC 9639 metadata blocks)
 * populated from source files via ATL.NET in {@link JemaCodec} and enriched with
 * per-stem Track Mix parameters for FLAC export.
 */
record AudioMetadata(List<Comment> comments, List<MetadataBlock> blocks) {
    static final AudioMetadata EMPTY = new AudioMetadata(List.of(), List.of());
    static final int PICTURE_BLOCK_TYPE = 6;
    static final int MAX_BLOCK_BYTES = 0xFF_FFFF;
    private static final String TRACKMIX_PREFIX = "TRACKMIX_";
    private static final String MODEL_NAME = "BS-RoFormer SW Fixed";

    record Comment(String key, String value) {}

    record MetadataBlock(int type, byte[] data) {
        MetadataBlock {
            data = data.clone();
        }

        @Override
        public byte[] data() {
            return data.clone();
        }
    }

    AudioMetadata {
        comments = List.copyOf(comments);
        blocks = List.copyOf(blocks);
    }

    static AudioMetadata ofTitle(String title) {
        String clean = title == null ? "" : title.strip();
        return clean.isEmpty() ? EMPTY : new AudioMetadata(List.of(new Comment("TITLE", clean)), List.of());
    }

    /**
     * Merges source metadata with Track Mix parameters for the exported FLAC.
     * Existing {@code TRACKMIX_*} comments are replaced so re-exporting an exported file stays clean.
     */
    AudioMetadata withTrackMix(MixSettings mix, StemCache.Entry entry, String fallbackTitle) {
        var merged = new ArrayList<Comment>(comments.size() + 36);
        boolean hasTitle = false;
        for (Comment comment : comments) {
            if (comment.key.regionMatches(true, 0, TRACKMIX_PREFIX, 0, TRACKMIX_PREFIX.length())) {
                continue;
            }
            if (comment.key.equalsIgnoreCase("TITLE") && !comment.value.isBlank()) {
                hasTitle = true;
            }
            merged.add(comment);
        }
        String cleanTitle = fallbackTitle == null ? "" : fallbackTitle.strip();
        if (!hasTitle && !cleanTitle.isEmpty()) {
            merged.add(new Comment("TITLE", cleanTitle));
        }

        boolean original = mix.original();
        float loudnessGain = !original && entry != null && entry.loudness() != null
                ? entry.loudness().gainFor(mix)
                : 1.0f;

        merged.add(new Comment("TRACKMIX_MODE", original ? "original" : "stems"));
        merged.add(new Comment("TRACKMIX_PRESET", mix.preset.name()));
        merged.add(new Comment("TRACKMIX_LABEL", mix.exportLabel()));
        if (entry != null) {
            merged.add(new Comment("TRACKMIX_SEPARATION", entry.quick() ? "quick" : "standard"));
            merged.add(new Comment("TRACKMIX_MODEL", MODEL_NAME));
            merged.add(new Comment("TRACKMIX_MODEL_ID", CacheFileName.CURRENT_MODEL));
        }
        merged.add(new Comment("TRACKMIX_LOUDNESS_GAIN", formatGain(loudnessGain)));

        int muteMask = mix.muteMask();
        int soloMask = mix.soloMask();
        for (int lane = 0; lane < MixSettings.STEMS; lane++) {
            String prefix = TRACKMIX_PREFIX + MixSettings.STEM_KEYS[lane] + "_";
            int bit = 1 << lane;
            int effective = original ? 100 : mix.effectiveVolume(lane);
            int configured = original ? 100 : mix.configuredVolume(lane);
            boolean muted = !original && (muteMask & bit) != 0;
            boolean solo = !original && (soloMask & bit) != 0;
            merged.add(new Comment(prefix + "VOLUME", Integer.toString(effective)));
            if (!original && mix.preset == MixSettings.Preset.CUSTOM && configured != effective) {
                merged.add(new Comment(prefix + "FADER", Integer.toString(configured)));
            }
            merged.add(new Comment(prefix + "MUTE", Boolean.toString(muted)));
            merged.add(new Comment(prefix + "SOLO", Boolean.toString(solo)));
            if (!original) {
                merged.add(new Comment(prefix + "GAIN", formatGain(mix.gain(lane) * loudnessGain)));
            }
        }
        return new AudioMetadata(merged, blocks);
    }

    static byte[] buildPictureBlock(int pictureType, String mime, String description,
                                    byte[] imageData, int offset, int length) {
        String safeMime = mime == null || mime.isBlank() ? "application/octet-stream" : mime;
        byte[] mimeBytes = safeMime.getBytes(StandardCharsets.US_ASCII);
        byte[] descBytes = (description == null ? "" : description).getBytes(StandardCharsets.UTF_8);
        long total = 32L + mimeBytes.length + descBytes.length + length;
        if (total > MAX_BLOCK_BYTES || length <= 0) {
            return null;
        }
        var buffer = ByteBuffer.allocate((int) total).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(pictureType);
        buffer.putInt(mimeBytes.length);
        buffer.put(mimeBytes);
        buffer.putInt(descBytes.length);
        buffer.put(descBytes);
        buffer.putInt(0); // width (unknown)
        buffer.putInt(0); // height (unknown)
        buffer.putInt(0); // color depth (unknown)
        buffer.putInt(0); // indexed colors (0 for non-indexed)
        buffer.putInt(length);
        buffer.put(imageData, offset, length);
        return buffer.array();
    }

    static boolean isValidVorbisKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x20 || c > 0x7D || c == '=') {
                return false;
            }
        }
        return true;
    }

    private static String formatGain(float value) {
        float safe = Float.isFinite(value) ? value : 1.0f;
        return String.format(Locale.ROOT, "%.4f", safe);
    }
}
