package dev.gaboron.spwtrackmix;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads container metadata (comments and embedded cover pictures) from common local audio formats
 * and enriches it with per-stem Track Mix parameters for RFC 9639 FLAC export.
 */
record AudioMetadata(List<Comment> comments, List<MetadataBlock> blocks) {
    static final AudioMetadata EMPTY = new AudioMetadata(List.of(), List.of());
    static final int PICTURE_BLOCK_TYPE = 6;
    static final int MAX_BLOCK_BYTES = 0xFF_FFFF;
    private static final int MAX_TAG_BYTES = 32 * 1024 * 1024;
    private static final int MAX_TOTAL_PICTURE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_OGG_PAGES = 64;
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

    static AudioMetadata read(Path source) throws IOException {
        try (var channel = FileChannel.open(source, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            if (fileSize < 4) {
                return EMPTY;
            }
            byte[] magic = readExact(channel, 0, Math.min(12, (int) fileSize));
            var builder = new Builder();
            if (startsWithAscii(magic, 0, "fLaC")) {
                readFlac(channel, fileSize, builder);
            } else if (startsWithAscii(magic, 0, "OggS")) {
                readOgg(channel, fileSize, builder);
            } else if (magic.length >= 8 && startsWithAscii(magic, 4, "ftyp")) {
                readMp4(channel, fileSize, builder);
            } else if (magic.length >= 12 && startsWithAscii(magic, 0, "RIFF") && startsWithAscii(magic, 8, "WAVE")) {
                readWav(channel, fileSize, builder);
            } else if (magic.length >= 12 && startsWithAscii(magic, 0, "FORM")
                    && (startsWithAscii(magic, 8, "AIFF") || startsWithAscii(magic, 8, "AIFC"))) {
                readAiff(channel, fileSize, builder);
            } else if (magic.length >= 10 && startsWithAscii(magic, 0, "ID3")) {
                readId3v2At(channel, 0, fileSize, builder);
            }

            if (builder.comments.isEmpty() && builder.blocks.isEmpty()) {
                boolean hasId3v1 = readId3v1Check(channel, fileSize);
                readApev2Footer(channel, fileSize, hasId3v1 ? 128 : 0, builder);
                if (builder.comments.isEmpty() && hasId3v1) {
                    readId3v1(channel, fileSize, builder);
                }
            }
            return builder.build();
        }
    }

    private static void readFlac(FileChannel channel, long fileSize, Builder builder) throws IOException {
        long pos = 4;
        boolean last = false;
        while (!last && pos + 4 <= fileSize) {
            byte[] header = readExact(channel, pos, 4);
            pos += 4;
            last = (header[0] & 0x80) != 0;
            int type = header[0] & 0x7F;
            int length = ((header[1] & 0xFF) << 16) | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
            if (type == 127 || pos + length > fileSize) {
                break;
            }
            if (type == 4 && length <= MAX_BLOCK_BYTES) {
                parseVorbisComments(readExact(channel, pos, length), 0, builder);
            } else if (type == PICTURE_BLOCK_TYPE && length > 0 && length <= MAX_BLOCK_BYTES
                    && builder.canAcceptPicture(length)) {
                builder.addBlock(PICTURE_BLOCK_TYPE, readExact(channel, pos, length));
            }
            pos += length;
        }
    }

    private static void readOgg(FileChannel channel, long fileSize, Builder builder) throws IOException {
        long pos = 0;
        int serial = 0;
        boolean serialSet = false;
        int packetIndex = 0;
        var current = new ByteArrayOutputStream();
        for (int page = 0; page < MAX_OGG_PAGES && pos + 27 <= fileSize; page++) {
            byte[] header = readExact(channel, pos, 27);
            if (!startsWithAscii(header, 0, "OggS") || header[4] != 0) {
                break;
            }
            int headerType = header[5] & 0xFF;
            int pageSerial = ByteBuffer.wrap(header, 14, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            int segmentCount = header[26] & 0xFF;
            long lacingPos = pos + 27;
            if (lacingPos + segmentCount > fileSize) {
                break;
            }
            byte[] lacing = segmentCount == 0 ? new byte[0] : readExact(channel, lacingPos, segmentCount);
            int bodySize = 0;
            for (byte seg : lacing) {
                bodySize += seg & 0xFF;
            }
            long bodyPos = lacingPos + segmentCount;
            if (bodyPos + bodySize > fileSize) {
                break;
            }
            if (!serialSet) {
                serial = pageSerial;
                serialSet = true;
            }
            if (pageSerial == serial) {
                byte[] body = bodySize == 0 ? new byte[0] : readExact(channel, bodyPos, bodySize);
                int bodyOffset = 0;
                if ((headerType & 0x01) == 0 && current.size() > 0) {
                    current.reset();
                }
                for (byte segByte : lacing) {
                    int seg = segByte & 0xFF;
                    if (current.size() + seg > MAX_TAG_BYTES) {
                        return;
                    }
                    current.write(body, bodyOffset, seg);
                    bodyOffset += seg;
                    if (seg < 255) {
                        byte[] packet = current.toByteArray();
                        current.reset();
                        if (packetIndex == 1) {
                            if (packet.length > 7 && packet[0] == 3 && startsWithAscii(packet, 1, "vorbis")) {
                                parseVorbisComments(packet, 7, builder);
                            } else if (packet.length > 8 && startsWithAscii(packet, 0, "OpusTags")) {
                                parseVorbisComments(packet, 8, builder);
                            }
                            return;
                        }
                        packetIndex++;
                    }
                }
            }
            pos = bodyPos + bodySize;
        }
    }

    private static void parseVorbisComments(byte[] data, int offset, Builder builder) {
        if (offset + 8 > data.length) {
            return;
        }
        var buffer = ByteBuffer.wrap(data, offset, data.length - offset).order(ByteOrder.LITTLE_ENDIAN);
        int vendorLen = buffer.getInt();
        if (vendorLen < 0 || vendorLen > buffer.remaining()) {
            return;
        }
        buffer.position(buffer.position() + vendorLen);
        if (buffer.remaining() < 4) {
            return;
        }
        int count = buffer.getInt();
        if (count < 0 || count > buffer.remaining() / 4) {
            return;
        }
        for (int i = 0; i < count; i++) {
            if (buffer.remaining() < 4) {
                break;
            }
            int len = buffer.getInt();
            if (len < 0 || len > buffer.remaining()) {
                break;
            }
            byte[] entryBytes = new byte[len];
            buffer.get(entryBytes);
            String entry = new String(entryBytes, StandardCharsets.UTF_8);
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = entry.substring(0, eq);
            String value = entry.substring(eq + 1);
            if (key.equalsIgnoreCase("METADATA_BLOCK_PICTURE")) {
                addEncodedPicture(value, builder);
            } else if (isValidVorbisKey(key)) {
                builder.addComment(key, value);
            }
        }
    }

    private static void addEncodedPicture(String base64, Builder builder) {
        try {
            byte[] decoded = Base64.getMimeDecoder().decode(base64);
            if (decoded.length > 0 && decoded.length <= MAX_BLOCK_BYTES && builder.canAcceptPicture(decoded.length)) {
                builder.addBlock(PICTURE_BLOCK_TYPE, decoded);
            }
        } catch (IllegalArgumentException ignored) {
            // Skip malformed METADATA_BLOCK_PICTURE entries.
        }
    }

    private static void readMp4(FileChannel channel, long fileSize, Builder builder) throws IOException {
        Mp4Box moov = findMp4Box(channel, 0, fileSize, "moov");
        if (moov == null) {
            return;
        }
        Mp4Box udta = findMp4Box(channel, moov.dataStart, moov.end, "udta");
        if (udta == null) {
            return;
        }
        Mp4Box meta = findMp4Box(channel, udta.dataStart, udta.end, "meta");
        if (meta == null || meta.dataStart + 4 > meta.end) {
            return;
        }
        Mp4Box ilst = findMp4Box(channel, meta.dataStart + 4, meta.end, "ilst");
        if (ilst == null || ilst.end - ilst.dataStart > MAX_TAG_BYTES) {
            return;
        }
        byte[] data = readExact(channel, ilst.dataStart, (int) (ilst.end - ilst.dataStart));
        parseMp4Ilst(data, 0, data.length, builder);
    }

    private record Mp4Box(String type, long dataStart, long end) {}

    private static Mp4Box findMp4Box(FileChannel channel, long start, long end, String target) throws IOException {
        long pos = start;
        while (pos + 8 <= end) {
            byte[] header = readExact(channel, pos, 8);
            long size = Integer.toUnsignedLong(ByteBuffer.wrap(header, 0, 4).getInt());
            String type = new String(header, 4, 4, StandardCharsets.ISO_8859_1);
            int headerSize = 8;
            if (size == 1) {
                if (pos + 16 > end) {
                    return null;
                }
                size = ByteBuffer.wrap(readExact(channel, pos + 8, 8)).getLong();
                headerSize = 16;
            } else if (size == 0) {
                size = end - pos;
            }
            if (size < headerSize || pos + size > end) {
                return null;
            }
            long boxEnd = pos + size;
            if (type.equals(target)) {
                return new Mp4Box(type, pos + headerSize, boxEnd);
            }
            pos = boxEnd;
        }
        return null;
    }

    private static void parseMp4Ilst(byte[] data, int start, int end, Builder builder) {
        var buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        int pos = start;
        while (pos + 8 <= end) {
            long size = Integer.toUnsignedLong(buffer.getInt(pos));
            int headerSize = 8;
            if (size == 1 && pos + 16 <= end) {
                size = buffer.getLong(pos + 8);
                headerSize = 16;
            } else if (size == 0) {
                size = end - pos;
            }
            if (size < headerSize || pos + size > end) {
                break;
            }
            int atomEnd = (int) (pos + size);
            String type = new String(data, pos + 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("----")) {
                parseMp4Freeform(data, pos + headerSize, atomEnd, builder);
            } else {
                parseMp4Atom(type, data, pos + headerSize, atomEnd, builder);
            }
            pos = atomEnd;
        }
    }

    private static void parseMp4Freeform(byte[] data, int start, int end, Builder builder) {
        var buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        String name = null;
        var values = new ArrayList<String>();
        int pos = start;
        while (pos + 8 <= end) {
            long size = Integer.toUnsignedLong(buffer.getInt(pos));
            if (size < 8 || pos + size > end) {
                break;
            }
            int boxEnd = (int) (pos + size);
            String type = new String(data, pos + 4, 4, StandardCharsets.ISO_8859_1);
            int body = pos + 8;
            if (type.equals("name") && body + 4 <= boxEnd) {
                name = new String(data, body + 4, boxEnd - body - 4, StandardCharsets.UTF_8).strip();
            } else if (type.equals("data") && body + 8 <= boxEnd) {
                int dataType = buffer.getInt(body);
                String text = decodeMp4Text(dataType, data, body + 8, boxEnd - body - 8);
                if (text != null && !text.isEmpty()) {
                    values.add(text);
                }
            }
            pos = boxEnd;
        }
        if (name == null || name.isBlank() || isInternalItunesTag(name)) {
            return;
        }
        String key = sanitizeKey(name);
        if (key != null) {
            for (String value : values) {
                builder.addComment(key, value);
            }
        }
    }

    private static void parseMp4Atom(String atom, byte[] data, int start, int end, Builder builder) {
        var buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        int pos = start;
        while (pos + 8 <= end) {
            long size = Integer.toUnsignedLong(buffer.getInt(pos));
            if (size < 8 || pos + size > end) {
                break;
            }
            int boxEnd = (int) (pos + size);
            String type = new String(data, pos + 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("data") && pos + 16 <= boxEnd) {
                int dataType = buffer.getInt(pos + 8);
                int valStart = pos + 16;
                int valLen = boxEnd - valStart;
                handleMp4Value(atom, dataType, data, valStart, valLen, builder);
            }
            pos = boxEnd;
        }
    }

    private static void handleMp4Value(String atom, int dataType, byte[] data, int offset, int len, Builder builder) {
        if (len <= 0) {
            return;
        }
        switch (atom) {
            case "covr" -> {
                String mime = switch (dataType) {
                    case 13 -> "image/jpeg";
                    case 14 -> "image/png";
                    case 27 -> "image/bmp";
                    default -> sniffImageMime(data, offset, len);
                };
                if (mime != null) {
                    builder.addPicture(3, mime, "", data, offset, len);
                }
            }
            case "trkn" -> addMp4Pair(data, offset, len, "TRACKNUMBER", "TRACKTOTAL", builder);
            case "disk" -> addMp4Pair(data, offset, len, "DISCNUMBER", "DISCTOTAL", builder);
            case "gnre" -> {
                if (len >= 2) {
                    int index = Short.toUnsignedInt(ByteBuffer.wrap(data, offset, 2).getShort()) - 1;
                    String genre = id3v1Genre(index);
                    if (genre != null) {
                        builder.addComment("GENRE", genre);
                    }
                }
            }
            case "tmpo" -> {
                if (len >= 2) {
                    int bpm = Short.toUnsignedInt(ByteBuffer.wrap(data, offset, 2).getShort());
                    if (bpm > 0) {
                        builder.addComment("BPM", Integer.toString(bpm));
                    }
                }
            }
            case "cpil" -> builder.addComment("COMPILATION", (data[offset] & 0xFF) != 0 ? "1" : "0");
            default -> {
                String key = MP4_MAP.get(atom);
                if (key != null) {
                    String text = decodeMp4Text(dataType, data, offset, len);
                    if (text != null && !text.isEmpty()) {
                        builder.addComment(key, text);
                    }
                }
            }
        }
    }

    private static void addMp4Pair(byte[] data, int offset, int len, String numberKey, String totalKey,
                                   Builder builder) {
        if (len < 4) {
            return;
        }
        int number = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
        if (number > 0) {
            builder.addComment(numberKey, Integer.toString(number));
        }
        if (len >= 6) {
            int total = ((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF);
            if (total > 0) {
                builder.addComment(totalKey, Integer.toString(total));
            }
        }
    }

    private static String decodeMp4Text(int dataType, byte[] data, int offset, int len) {
        return switch (dataType) {
            case 1 -> new String(data, offset, len, StandardCharsets.UTF_8);
            case 2 -> new String(data, offset, len, StandardCharsets.UTF_16BE);
            default -> null;
        };
    }

    private static void readWav(FileChannel channel, long fileSize, Builder builder) throws IOException {
        var infoBuilder = new Builder();
        long pos = 12;
        while (pos + 8 <= fileSize) {
            byte[] header = readExact(channel, pos, 8);
            String id = new String(header, 0, 4, StandardCharsets.ISO_8859_1);
            long size = Integer.toUnsignedLong(ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt());
            long dataStart = pos + 8;
            if (dataStart + size > fileSize) {
                break;
            }
            if (id.equals("LIST") && size >= 4 && size <= MAX_TAG_BYTES) {
                byte[] list = readExact(channel, dataStart, (int) size);
                if (startsWithAscii(list, 0, "INFO")) {
                    parseRiffInfo(list, 4, list.length, infoBuilder);
                }
            } else if ((id.equals("id3 ") || id.equals("ID3 ")) && size >= 10 && size <= MAX_TAG_BYTES) {
                readId3v2At(channel, dataStart, dataStart + size, builder);
            }
            pos = dataStart + size + (size & 1);
        }
        if (builder.comments.isEmpty()) {
            for (Comment comment : infoBuilder.comments) {
                builder.addComment(comment.key, comment.value);
            }
        }
    }

    private static void parseRiffInfo(byte[] data, int start, int end, Builder builder) {
        var buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int pos = start;
        while (pos + 8 <= end) {
            String id = new String(data, pos, 4, StandardCharsets.ISO_8859_1);
            long size = Integer.toUnsignedLong(buffer.getInt(pos + 4));
            int valStart = pos + 8;
            if (valStart + size > end) {
                break;
            }
            String key = RIFF_INFO_MAP.get(id);
            if (key != null) {
                String value = trimTrailingNuls(new String(data, valStart, (int) size, StandardCharsets.UTF_8));
                if (!value.isBlank()) {
                    builder.addComment(key, value);
                }
            }
            pos = valStart + (int) size + (int) (size & 1);
        }
    }

    private static void readAiff(FileChannel channel, long fileSize, Builder builder) throws IOException {
        long pos = 12;
        while (pos + 8 <= fileSize) {
            byte[] header = readExact(channel, pos, 8);
            String id = new String(header, 0, 4, StandardCharsets.ISO_8859_1);
            long size = Integer.toUnsignedLong(ByteBuffer.wrap(header, 4, 4).order(ByteOrder.BIG_ENDIAN).getInt());
            long dataStart = pos + 8;
            if (dataStart + size > fileSize) {
                break;
            }
            if (id.equals("ID3 ") && size >= 10 && size <= MAX_TAG_BYTES) {
                readId3v2At(channel, dataStart, dataStart + size, builder);
            } else if ((id.equals("NAME") || id.equals("AUTH") || id.equals("ANNO")) && size > 0 && size <= 65_536) {
                String key = switch (id) {
                    case "NAME" -> "TITLE";
                    case "AUTH" -> "ARTIST";
                    default -> "COMMENT";
                };
                String value = trimTrailingNuls(new String(readExact(channel, dataStart, (int) size), StandardCharsets.ISO_8859_1));
                if (!value.isBlank()) {
                    builder.addComment(key, value);
                }
            }
            pos = dataStart + size + (size & 1);
        }
    }

    private static void readId3v2At(FileChannel channel, long start, long limit, Builder builder) throws IOException {
        if (start + 10 > limit) {
            return;
        }
        byte[] header = readExact(channel, start, 10);
        if (!startsWithAscii(header, 0, "ID3")) {
            return;
        }
        int major = header[3] & 0xFF;
        if (major < 2 || major > 4) {
            return;
        }
        int flags = header[5] & 0xFF;
        int tagSize = readSynchsafe(header, 6);
        if (tagSize <= 0 || tagSize > MAX_TAG_BYTES || start + 10 + tagSize > limit) {
            return;
        }
        byte[] body = readExact(channel, start + 10, tagSize);
        if (major <= 3 && (flags & 0x80) != 0) {
            body = deUnsync(body);
        }

        int pos = 0;
        if ((flags & 0x40) != 0 && major >= 3 && body.length >= 4) {
            int extSize = major == 4 ? readSynchsafe(body, 0) : ByteBuffer.wrap(body, 0, 4).getInt() + 4;
            if (extSize < 4 || extSize > body.length) {
                return;
            }
            pos = extSize;
        }

        String year = null;
        String date = null;
        boolean hasTdrc = false;
        int frameHeaderSize = major == 2 ? 6 : 10;
        while (pos + frameHeaderSize <= body.length) {
            if (body[pos] == 0) {
                break;
            }
            String frameId;
            int frameSize;
            int frameFlags = 0;
            if (major == 2) {
                frameId = new String(body, pos, 3, StandardCharsets.ISO_8859_1);
                frameSize = ((body[pos + 3] & 0xFF) << 16) | ((body[pos + 4] & 0xFF) << 8) | (body[pos + 5] & 0xFF);
            } else {
                frameId = new String(body, pos, 4, StandardCharsets.ISO_8859_1);
                frameSize = major == 4
                        ? readSynchsafe(body, pos + 4)
                        : ByteBuffer.wrap(body, pos + 4, 4).getInt();
                frameFlags = ((body[pos + 8] & 0xFF) << 8) | (body[pos + 9] & 0xFF);
            }
            int dataStart = pos + frameHeaderSize;
            if (frameSize <= 0 || dataStart + frameSize > body.length) {
                break;
            }
            pos = dataStart + frameSize;

            if ((major == 4 && (frameFlags & 0x000C) != 0) || (major == 3 && (frameFlags & 0x00C0) != 0)) {
                // Skip encrypted or compressed frames.
                continue;
            }
            byte[] payload = Arrays.copyOfRange(body, dataStart, dataStart + frameSize);
            if (major == 4) {
                if ((frameFlags & 0x0002) != 0) {
                    payload = deUnsync(payload);
                }
                if ((frameFlags & 0x0001) != 0) {
                    if (payload.length <= 4) {
                        continue;
                    }
                    payload = Arrays.copyOfRange(payload, 4, payload.length);
                }
            }
            if (payload.length == 0) {
                continue;
            }

            switch (frameId) {
                case "APIC" -> parseId3Apic(payload, false, builder);
                case "PIC" -> parseId3Apic(payload, true, builder);
                case "TXXX", "TXX" -> parseId3Txxx(payload, builder);
                case "COMM", "COM" -> parseId3LangText(payload, "COMMENT", true, builder);
                case "USLT", "ULT" -> parseId3LangText(payload, "LYRICS", false, builder);
                case "TDRC" -> {
                    for (String val : decodeId3Strings(payload)) {
                        if (!val.isBlank()) {
                            builder.addComment("DATE", val);
                            hasTdrc = true;
                        }
                    }
                }
                case "TYER", "TYE" -> {
                    var vals = decodeId3Strings(payload);
                    if (!vals.isEmpty() && !vals.getFirst().isBlank()) {
                        year = vals.getFirst();
                    }
                }
                case "TDAT", "TDA" -> {
                    var vals = decodeId3Strings(payload);
                    if (!vals.isEmpty() && vals.getFirst().length() == 4) {
                        date = vals.getFirst();
                    }
                }
                case "TRCK", "TRK" -> addId3Pair(payload, "TRACKNUMBER", "TRACKTOTAL", builder);
                case "TPOS", "TPA" -> addId3Pair(payload, "DISCNUMBER", "DISCTOTAL", builder);
                case "TCON", "TCO" -> {
                    for (String val : decodeId3Strings(payload)) {
                        for (String genre : resolveId3Genres(val)) {
                            builder.addComment("GENRE", genre);
                        }
                    }
                }
                default -> {
                    String mapped = ID3_MAP.get(frameId);
                    if (mapped != null) {
                        for (String val : decodeId3Strings(payload)) {
                            if (!val.isBlank()) {
                                builder.addComment(mapped, val);
                            }
                        }
                    }
                }
            }
        }
        if (!hasTdrc && year != null) {
            String combined = date != null ? year + "-" + date.substring(2, 4) + "-" + date.substring(0, 2) : year;
            builder.addComment("DATE", combined);
        }
    }

    private static void parseId3Apic(byte[] payload, boolean v22, Builder builder) {
        if (payload.length < 4) {
            return;
        }
        int enc = payload[0] & 0xFF;
        int pos = 1;
        String mime;
        if (v22) {
            if (pos + 3 > payload.length) {
                return;
            }
            String fmt = new String(payload, pos, 3, StandardCharsets.ISO_8859_1).toUpperCase(Locale.ROOT);
            pos += 3;
            mime = switch (fmt) {
                case "JPG" -> "image/jpeg";
                case "PNG" -> "image/png";
                case "GIF" -> "image/gif";
                case "BMP" -> "image/bmp";
                default -> "image/" + fmt.toLowerCase(Locale.ROOT);
            };
        } else {
            int mimeEnd = indexOfByte(payload, pos, (byte) 0);
            if (mimeEnd < 0) {
                return;
            }
            mime = new String(payload, pos, mimeEnd - pos, StandardCharsets.ISO_8859_1);
            pos = mimeEnd + 1;
        }
        if (pos >= payload.length) {
            return;
        }
        int picType = payload[pos++] & 0xFF;
        int descEnd = findTerminator(payload, pos, enc);
        if (descEnd < 0) {
            return;
        }
        String description = decodeText(payload, pos, descEnd - pos, enc);
        int imgStart = descEnd + terminatorWidth(enc);
        if (imgStart >= payload.length) {
            return;
        }
        int imgLen = payload.length - imgStart;
        if (mime.isBlank()) {
            String sniffed = sniffImageMime(payload, imgStart, imgLen);
            mime = sniffed == null ? "application/octet-stream" : sniffed;
        }
        builder.addPicture(picType, mime, description, payload, imgStart, imgLen);
    }

    private static void parseId3Txxx(byte[] payload, Builder builder) {
        if (payload.length < 2) {
            return;
        }
        int enc = payload[0] & 0xFF;
        int sep = findTerminator(payload, 1, enc);
        if (sep < 0) {
            return;
        }
        String desc = decodeText(payload, 1, sep - 1, enc).strip();
        int valStart = sep + terminatorWidth(enc);
        if (desc.isEmpty() || isInternalItunesTag(desc) || valStart >= payload.length) {
            return;
        }
        String key = sanitizeKey(desc);
        if (key == null) {
            return;
        }
        for (String val : splitId3Strings(payload, valStart, payload.length, enc)) {
            if (!val.isBlank()) {
                builder.addComment(key, val);
            }
        }
    }

    private static void parseId3LangText(byte[] payload, String key, boolean skipInternal, Builder builder) {
        if (payload.length < 5) {
            return;
        }
        int enc = payload[0] & 0xFF;
        int sep = findTerminator(payload, 4, enc);
        if (sep < 0) {
            return;
        }
        String desc = decodeText(payload, 4, sep - 4, enc).strip();
        if (skipInternal && isInternalItunesTag(desc)) {
            return;
        }
        int valStart = sep + terminatorWidth(enc);
        if (valStart >= payload.length) {
            return;
        }
        String text = trimTrailingNuls(decodeText(payload, valStart, payload.length - valStart, enc));
        if (!text.isBlank()) {
            builder.addComment(key, text);
        }
    }

    private static void addId3Pair(byte[] payload, String numberKey, String totalKey, Builder builder) {
        var vals = decodeId3Strings(payload);
        if (vals.isEmpty()) {
            return;
        }
        String raw = vals.getFirst().strip();
        int slash = raw.indexOf('/');
        if (slash >= 0) {
            String num = raw.substring(0, slash).strip();
            String total = raw.substring(slash + 1).strip();
            if (!num.isEmpty()) {
                builder.addComment(numberKey, num);
            }
            if (!total.isEmpty()) {
                builder.addComment(totalKey, total);
            }
        } else if (!raw.isEmpty()) {
            builder.addComment(numberKey, raw);
        }
    }

    private static List<String> resolveId3Genres(String raw) {
        var result = new ArrayList<String>();
        String remaining = raw.strip();
        while (remaining.startsWith("(")) {
            int close = remaining.indexOf(')');
            if (close < 0) {
                break;
            }
            String token = remaining.substring(1, close);
            if (token.equals("RX")) {
                result.add("Remix");
            } else if (token.equals("CR")) {
                result.add("Cover");
            } else {
                try {
                    String genre = id3v1Genre(Integer.parseInt(token));
                    if (genre != null) {
                        result.add(genre);
                    }
                } catch (NumberFormatException ignored) {
                    break;
                }
            }
            remaining = remaining.substring(close + 1).strip();
        }
        if (!remaining.isEmpty()) {
            try {
                String numeric = id3v1Genre(Integer.parseInt(remaining));
                if (numeric != null) {
                    result.add(numeric);
                    return result;
                }
            } catch (NumberFormatException ignored) {
                // Free-text genre name.
            }
            result.add(remaining);
        }
        return result;
    }

    private static List<String> decodeId3Strings(byte[] payload) {
        return splitId3Strings(payload, 1, payload.length, payload[0] & 0xFF);
    }

    private static List<String> splitId3Strings(byte[] data, int start, int end, int enc) {
        if (start >= end) {
            return List.of();
        }
        var result = new ArrayList<String>();
        int width = terminatorWidth(enc);
        int cursor = start;
        while (cursor < end) {
            int term = findTerminator(data, cursor, enc);
            int limit = term < 0 ? end : term;
            String text = trimTrailingNuls(decodeText(data, cursor, limit - cursor, enc));
            if (!text.isEmpty()) {
                result.add(text);
            }
            if (term < 0) {
                break;
            }
            cursor = term + width;
        }
        return result;
    }

    private static String decodeText(byte[] data, int offset, int length, int enc) {
        if (length <= 0) {
            return "";
        }
        Charset charset = switch (enc) {
            case 1 -> StandardCharsets.UTF_16;
            case 2 -> StandardCharsets.UTF_16BE;
            case 3 -> StandardCharsets.UTF_8;
            default -> StandardCharsets.ISO_8859_1;
        };
        return new String(data, offset, length, charset);
    }

    private static int terminatorWidth(int enc) {
        return enc == 1 || enc == 2 ? 2 : 1;
    }

    private static int findTerminator(byte[] data, int start, int enc) {
        if (enc == 1 || enc == 2) {
            for (int i = start; i + 1 < data.length; i += 2) {
                if (data[i] == 0 && data[i + 1] == 0) {
                    return i;
                }
            }
            return -1;
        }
        return indexOfByte(data, start, (byte) 0);
    }

    private static int indexOfByte(byte[] data, int start, byte target) {
        for (int i = start; i < data.length; i++) {
            if (data[i] == target) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] deUnsync(byte[] input) {
        var out = new ByteArrayOutputStream(input.length);
        for (int i = 0; i < input.length; i++) {
            out.write(input[i]);
            if ((input[i] & 0xFF) == 0xFF && i + 1 < input.length && input[i + 1] == 0) {
                i++;
            }
        }
        return out.toByteArray();
    }

    private static int readSynchsafe(byte[] data, int offset) {
        return ((data[offset] & 0x7F) << 21)
                | ((data[offset + 1] & 0x7F) << 14)
                | ((data[offset + 2] & 0x7F) << 7)
                | (data[offset + 3] & 0x7F);
    }

    private static boolean readId3v1Check(FileChannel channel, long fileSize) throws IOException {
        if (fileSize < 128) {
            return false;
        }
        return startsWithAscii(readExact(channel, fileSize - 128, 3), 0, "TAG");
    }

    private static void readId3v1(FileChannel channel, long fileSize, Builder builder) throws IOException {
        byte[] tag = readExact(channel, fileSize - 128, 128);
        addId3v1Field(tag, 3, 30, "TITLE", builder);
        addId3v1Field(tag, 33, 30, "ARTIST", builder);
        addId3v1Field(tag, 63, 30, "ALBUM", builder);
        addId3v1Field(tag, 93, 4, "DATE", builder);
        if (tag[125] == 0 && tag[126] != 0) {
            addId3v1Field(tag, 97, 28, "COMMENT", builder);
            builder.addComment("TRACKNUMBER", Integer.toString(tag[126] & 0xFF));
        } else {
            addId3v1Field(tag, 97, 30, "COMMENT", builder);
        }
        String genre = id3v1Genre(tag[127] & 0xFF);
        if (genre != null) {
            builder.addComment("GENRE", genre);
        }
    }

    private static void addId3v1Field(byte[] tag, int offset, int length, String key, Builder builder) {
        String value = trimTrailingNuls(new String(tag, offset, length, StandardCharsets.ISO_8859_1)).strip();
        if (!value.isEmpty()) {
            builder.addComment(key, value);
        }
    }

    private static void readApev2Footer(FileChannel channel, long fileSize, int trailingSkip, Builder builder)
            throws IOException {
        long footerPos = fileSize - trailingSkip - 32;
        if (footerPos < 0) {
            return;
        }
        byte[] footer = readExact(channel, footerPos, 32);
        if (!startsWithAscii(footer, 0, "APETAGEX")) {
            return;
        }
        var bb = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN);
        int version = bb.getInt(8);
        int tagSize = bb.getInt(12); // Includes items + footer (not header)
        int itemCount = bb.getInt(16);
        int itemsSize = tagSize - 32;
        long itemsStart = footerPos - itemsSize;
        if (version != 2000 || itemsSize <= 0 || itemsSize > MAX_TAG_BYTES || itemsStart < 0 || itemCount <= 0) {
            return;
        }
        byte[] data = readExact(channel, itemsStart, itemsSize);
        var buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int pos = 0;
        for (int i = 0; i < itemCount && pos + 8 < data.length; i++) {
            int valLen = buf.getInt(pos);
            int flags = buf.getInt(pos + 4);
            pos += 8;
            int keyEnd = indexOfByte(data, pos, (byte) 0);
            if (keyEnd < 0 || valLen < 0 || keyEnd + 1 + valLen > data.length) {
                break;
            }
            String rawKey = new String(data, pos, keyEnd - pos, StandardCharsets.ISO_8859_1);
            int valStart = keyEnd + 1;
            pos = valStart + valLen;
            int itemType = (flags >>> 1) & 0x3;
            if (itemType == 0) {
                String key = normalizeApeKey(rawKey);
                if (key == null) {
                    continue;
                }
                for (String value : new String(data, valStart, valLen, StandardCharsets.UTF_8).split("\0")) {
                    if (!value.isEmpty()) {
                        builder.addComment(key, value);
                    }
                }
            } else if (itemType == 1 && rawKey.toLowerCase(Locale.ROOT).startsWith("cover art")) {
                int nameEnd = indexOfByte(data, valStart, (byte) 0);
                if (nameEnd >= valStart && nameEnd + 1 < valStart + valLen) {
                    int imgStart = nameEnd + 1;
                    int imgLen = valStart + valLen - imgStart;
                    String mime = sniffImageMime(data, imgStart, imgLen);
                    if (mime != null) {
                        int picType = rawKey.toLowerCase(Locale.ROOT).contains("back") ? 4 : 3;
                        builder.addPicture(picType, mime, "", data, imgStart, imgLen);
                    }
                }
            }
        }
    }

    private static String normalizeApeKey(String rawKey) {
        return switch (rawKey.toUpperCase(Locale.ROOT)) {
            case "YEAR" -> "DATE";
            case "TRACK" -> "TRACKNUMBER";
            case "DISC" -> "DISCNUMBER";
            case "ALBUM ARTIST" -> "ALBUMARTIST";
            default -> sanitizeKey(rawKey);
        };
    }

    static String sniffImageMime(byte[] data, int offset, int len) {
        if (len >= 3 && (data[offset] & 0xFF) == 0xFF && (data[offset + 1] & 0xFF) == 0xD8
                && (data[offset + 2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (len >= 8 && (data[offset] & 0xFF) == 0x89 && data[offset + 1] == 'P' && data[offset + 2] == 'N'
                && data[offset + 3] == 'G') {
            return "image/png";
        }
        if (len >= 6 && startsWithAscii(data, offset, "GIF8")) {
            return "image/gif";
        }
        if (len >= 2 && data[offset] == 'B' && data[offset + 1] == 'M') {
            return "image/bmp";
        }
        if (len >= 12 && startsWithAscii(data, offset, "RIFF") && startsWithAscii(data, offset + 8, "WEBP")) {
            return "image/webp";
        }
        return null;
    }

    static byte[] buildPictureBlock(int pictureType, String mime, String description,
                                    byte[] imageData, int offset, int length) {
        byte[] mimeBytes = mime.getBytes(StandardCharsets.US_ASCII);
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

    private static String sanitizeKey(String raw) {
        String candidate = raw.strip().replace(' ', '_').toUpperCase(Locale.ROOT);
        if (candidate.isEmpty()) {
            return null;
        }
        return isValidVorbisKey(candidate) ? candidate : null;
    }

    private static boolean isInternalItunesTag(String name) {
        return name.regionMatches(true, 0, "iTun", 0, 4);
    }

    private static String formatGain(float value) {
        float safe = Float.isFinite(value) ? value : 1.0f;
        return String.format(Locale.ROOT, "%.4f", safe);
    }

    private static String trimTrailingNuls(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '\0') {
            end--;
        }
        return value.substring(0, end);
    }

    private static boolean startsWithAscii(byte[] data, int offset, String ascii) {
        if (offset < 0 || offset + ascii.length() > data.length) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if (data[offset + i] != (byte) ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static byte[] readExact(FileChannel channel, long position, int length) throws IOException {
        byte[] out = new byte[length];
        ByteBuffer buffer = ByteBuffer.wrap(out);
        long pos = position;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, pos);
            if (read < 0) {
                throw new EOFException("Unexpected end of file while reading audio metadata");
            }
            pos += read;
        }
        return out;
    }

    private static String id3v1Genre(int index) {
        return index >= 0 && index < ID3V1_GENRES.length ? ID3V1_GENRES[index] : null;
    }

    private static final class Builder {
        final List<Comment> comments = new ArrayList<>();
        final List<MetadataBlock> blocks = new ArrayList<>();
        private final Set<Integer> blockHashes = new HashSet<>();
        private long pictureBytes;

        void addComment(String key, String value) {
            comments.add(new Comment(key, value));
        }

        boolean canAcceptPicture(int length) {
            return length > 0 && length <= MAX_BLOCK_BYTES && pictureBytes + length <= MAX_TOTAL_PICTURE_BYTES;
        }

        void addPicture(int pictureType, String mime, String description, byte[] imageData, int offset, int length) {
            byte[] block = buildPictureBlock(pictureType, mime, description, imageData, offset, length);
            if (block != null && canAcceptPicture(block.length)) {
                addBlock(PICTURE_BLOCK_TYPE, block);
            }
        }

        void addBlock(int type, byte[] data) {
            int hash = 31 * type + Arrays.hashCode(data);
            if (blockHashes.contains(hash)) {
                for (MetadataBlock existing : blocks) {
                    if (existing.type == type && Arrays.equals(existing.data, data)) {
                        return;
                    }
                }
            }
            blocks.add(new MetadataBlock(type, data));
            blockHashes.add(hash);
            if (type == PICTURE_BLOCK_TYPE) {
                pictureBytes += data.length;
            }
        }

        AudioMetadata build() {
            return new AudioMetadata(comments, blocks);
        }
    }

    private static final Map<String, String> ID3_MAP = buildId3Map();
    private static final Map<String, String> MP4_MAP = Map.ofEntries(
            Map.entry("\u00A9nam", "TITLE"),
            Map.entry("\u00A9ART", "ARTIST"),
            Map.entry("\u00A9alb", "ALBUM"),
            Map.entry("aART", "ALBUMARTIST"),
            Map.entry("\u00A9day", "DATE"),
            Map.entry("\u00A9gen", "GENRE"),
            Map.entry("\u00A9wrt", "COMPOSER"),
            Map.entry("\u00A9lyr", "LYRICS"),
            Map.entry("\u00A9cmt", "COMMENT"),
            Map.entry("\u00A9grp", "CONTENTGROUP"),
            Map.entry("cprt", "COPYRIGHT"),
            Map.entry("sonm", "TITLESORT"),
            Map.entry("soar", "ARTISTSORT"),
            Map.entry("soal", "ALBUMSORT"),
            Map.entry("soaa", "ALBUMARTISTSORT"),
            Map.entry("soco", "COMPOSERSORT")
    );
    private static final Map<String, String> RIFF_INFO_MAP = Map.ofEntries(
            Map.entry("INAM", "TITLE"),
            Map.entry("IART", "ARTIST"),
            Map.entry("IPRD", "ALBUM"),
            Map.entry("ICRD", "DATE"),
            Map.entry("IGNR", "GENRE"),
            Map.entry("ICMT", "COMMENT"),
            Map.entry("ITRK", "TRACKNUMBER"),
            Map.entry("IPRT", "TRACKNUMBER"),
            Map.entry("ICOP", "COPYRIGHT"),
            Map.entry("IENG", "ENGINEER"),
            Map.entry("ISFT", "ENCODER")
    );

    private static Map<String, String> buildId3Map() {
        var map = new HashMap<String, String>();
        map.put("TIT2", "TITLE"); map.put("TT2", "TITLE");
        map.put("TPE1", "ARTIST"); map.put("TP1", "ARTIST");
        map.put("TALB", "ALBUM"); map.put("TAL", "ALBUM");
        map.put("TPE2", "ALBUMARTIST"); map.put("TP2", "ALBUMARTIST");
        map.put("TPE3", "CONDUCTOR"); map.put("TP3", "CONDUCTOR");
        map.put("TPE4", "REMIXER"); map.put("TP4", "REMIXER");
        map.put("TCOM", "COMPOSER"); map.put("TCM", "COMPOSER");
        map.put("TEXT", "LYRICIST"); map.put("TXT", "LYRICIST");
        map.put("TIT1", "CONTENTGROUP"); map.put("TT1", "CONTENTGROUP");
        map.put("TIT3", "SUBTITLE"); map.put("TT3", "SUBTITLE");
        map.put("TDOR", "ORIGINALDATE"); map.put("TORY", "ORIGINALDATE"); map.put("TOR", "ORIGINALDATE");
        map.put("TPUB", "PUBLISHER"); map.put("TPB", "PUBLISHER");
        map.put("TCOP", "COPYRIGHT"); map.put("TCR", "COPYRIGHT");
        map.put("TBPM", "BPM"); map.put("TBP", "BPM");
        map.put("TKEY", "KEY"); map.put("TKE", "KEY");
        map.put("TSRC", "ISRC"); map.put("TRC", "ISRC");
        map.put("TLAN", "LANGUAGE"); map.put("TLA", "LANGUAGE");
        map.put("TENC", "ENCODEDBY"); map.put("TEN", "ENCODEDBY");
        map.put("TMED", "MEDIA"); map.put("TMT", "MEDIA");
        map.put("TMOO", "MOOD");
        map.put("TSOP", "ARTISTSORT");
        map.put("TSOA", "ALBUMSORT");
        map.put("TSOT", "TITLESORT");
        map.put("TSO2", "ALBUMARTISTSORT");
        map.put("TSOC", "COMPOSERSORT");
        map.put("TCMP", "COMPILATION"); map.put("TCP", "COMPILATION");
        return Map.copyOf(map);
    }

    private static final String[] ID3V1_GENRES = {
            "Blues", "Classic Rock", "Country", "Dance", "Disco", "Funk", "Grunge", "Hip-Hop", "Jazz", "Metal",
            "New Age", "Oldies", "Other", "Pop", "R&B", "Rap", "Reggae", "Rock", "Techno", "Industrial",
            "Alternative", "Ska", "Death Metal", "Pranks", "Soundtrack", "Euro-Techno", "Ambient", "Trip-Hop",
            "Vocal", "Jazz+Funk", "Fusion", "Trance", "Classical", "Instrumental", "Acid", "House", "Game",
            "Sound Clip", "Gospel", "Noise", "AlternRock", "Bass", "Soul", "Punk", "Space", "Meditative",
            "Instrumental Pop", "Instrumental Rock", "Ethnic", "Gothic", "Darkwave", "Techno-Industrial",
            "Electronic", "Pop-Folk", "Eurodance", "Dream", "Southern Rock", "Comedy", "Cult", "Gangsta", "Top 40",
            "Christian Rap", "Pop/Funk", "Jungle", "Native American", "Cabaret", "New Wave", "Psychadelic", "Rave",
            "Showtunes", "Trailer", "Lo-Fi", "Tribal", "Acid Punk", "Acid Jazz", "Polka", "Retro", "Musical",
            "Rock & Roll", "Hard Rock", "Folk", "Folk-Rock", "National Folk", "Swing", "Fast Fusion", "Bebop",
            "Latin", "Revival", "Celtic", "Bluegrass", "Avantgarde", "Gothic Rock", "Progressive Rock",
            "Psychedelic Rock", "Symphonic Rock", "Slow Rock", "Big Band", "Chorus", "Easy Listening", "Acoustic",
            "Humour", "Speech", "Chanson", "Opera", "Chamber Music", "Sonata", "Symphony", "Booty Bass", "Primus",
            "Porn Groove", "Satire", "Slow Jam", "Club", "Tango", "Samba", "Folklore", "Ballad", "Power Ballad",
            "Rhythmic Soul", "Freestyle", "Duet", "Punk Rock", "Drum Solo", "A capella", "Euro-House", "Dance Hall",
            "Goa", "Drum & Bass", "Club-House", "Hardcore", "Terror", "Indie", "BritPop", "Negerpunk", "Polsk Punk",
            "Beat", "Christian Gangsta Rap", "Heavy Metal", "Black Metal", "Crossover", "Contemporary Christian",
            "Christian Rock", "Merengue", "Salsa", "Thrash Metal", "Anime", "JPop", "Synthpop"
    };
}
