package com.mcclaude.plugin.worldedit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static com.mcclaude.plugin.worldedit.WorldEditClipboards.*;

/** Bounded reader/writer for the block-only subset of the public Sponge v3 format. */
final class SpongeSchematic {
    static final int MAX_COMPRESSED = 1_048_576;
    static final int MAX_DECODED = 2_097_152;
    private static final int MAX_BLOCK_BYTES = WorldEditPlan.MAX_VOLUME * 2;
    private static final int END = 0, SHORT = 2, INT = 3, BYTES = 7, LIST = 9, COMPOUND = 10, INTS = 11;

    private SpongeSchematic() {}

    static Blocks read(byte[] compressed, int currentDataVersion) throws IOException {
        return read(compressed, currentDataVersion, WorldEditPlan.MAX_VOLUME);
    }

    static Blocks read(byte[] compressed, int currentDataVersion, int reservedVolume) throws IOException {
        if (compressed.length == 0 || compressed.length > MAX_COMPRESSED) throw invalid();
        try (var nbt = new DataInputStream(new DecodedLimit(new GZIPInputStream(new ByteArrayInputStream(compressed))))) {
            if (nbt.readUnsignedByte() != COMPOUND || !name(nbt, 0).isEmpty()
                    || nbt.readUnsignedByte() != COMPOUND || !name(nbt, 32).equals("Schematic")) throw invalid();
            var schematic = readSchematic(nbt, currentDataVersion, reservedVolume);
            if (nbt.readUnsignedByte() != END || nbt.read() != -1) throw invalid();
            return schematic;
        }
    }

    private static Blocks readSchematic(DataInputStream nbt, int currentDataVersion, int reservedVolume) throws IOException {
        int width = 0, height = 0, length = 0;
        boolean correctVersion = false, correctDataVersion = false;
        Payload payload = null;
        var fields = new HashSet<String>();
        for (int type; (type = nbt.readUnsignedByte()) != END;) {
            String field = name(nbt, 32);
            if (!fields.add(field)) throw invalid();
            switch (field) {
                case "Version" -> { require(type, INT); correctVersion = nbt.readInt() == 3; }
                case "DataVersion" -> { require(type, INT); correctDataVersion = nbt.readInt() == currentDataVersion; }
                case "Width" -> { require(type, SHORT); width = nbt.readUnsignedShort(); }
                case "Height" -> { require(type, SHORT); height = nbt.readUnsignedShort(); }
                case "Length" -> { require(type, SHORT); length = nbt.readUnsignedShort(); }
                case "Offset" -> {
                    require(type, INTS);
                    if (nbt.readInt() != 3) throw invalid();
                    nbt.skipNBytes(12); // Clipboard API always normalizes the origin to the minimum corner.
                }
                case "Blocks" -> { require(type, COMPOUND); payload = readBlocks(nbt); }
                case "Entities" -> emptyList(nbt, type);
                case "Metadata" -> { require(type, COMPOUND); skip(nbt, type, 0); }
                default -> throw invalid(); // Includes Biomes and nonstandard payloads.
            }
        }
        if (!correctVersion || !correctDataVersion || payload == null) throw invalid();
        try {
            var dimensions = new Dimensions(width, height, length);
            if (dimensions.volume() > reservedVolume) throw invalid();
            var indices = indices(payload.data, payload.palette.size(), dimensions.volume());
            // External files may contain unused palette entries. Keep only the cells' referenced states.
            int[] remap = new int[payload.palette.size()];
            boolean[] used = new boolean[remap.length];
            for (int id : indices) used[id] = true;
            var palette = new ArrayList<String>();
            for (int id = 0; id < remap.length; id++) {
                if (!used[id]) continue;
                remap[id] = palette.size();
                palette.add(payload.palette.get(id));
            }
            indices.replaceAll(index -> remap[index]);
            return new Blocks(dimensions, palette, indices);
        } catch (IllegalArgumentException ex) {
            throw invalid();
        }
    }

    private record Payload(List<String> palette, byte[] data) {}

    private static Payload readBlocks(DataInputStream nbt) throws IOException {
        List<String> palette = null;
        byte[] data = null;
        boolean entities = false;
        for (int type; (type = nbt.readUnsignedByte()) != END;) {
            switch (name(nbt, 32)) {
                case "Palette" -> {
                    if (palette != null) throw invalid();
                    require(type, COMPOUND);
                    Map<Integer, String> states = new HashMap<>();
                    var names = new HashSet<String>();
                    for (int valueType; (valueType = nbt.readUnsignedByte()) != END;) {
                        if (states.size() == PALETTE_LIMIT || valueType != INT) throw invalid();
                        String state = name(nbt, 512);
                        int id = nbt.readInt();
                        if (id < 0 || id >= PALETTE_LIMIT || !names.add(state) || states.putIfAbsent(id, state) != null) {
                            throw invalid();
                        }
                    }
                    palette = new ArrayList<>(states.size());
                    for (int i = 0; i < states.size(); i++) {
                        if (!states.containsKey(i)) throw invalid();
                        palette.add(states.get(i));
                    }
                }
                case "Data" -> {
                    if (data != null) throw invalid();
                    require(type, BYTES);
                    int count = nbt.readInt();
                    if (count < 1 || count > MAX_BLOCK_BYTES) throw invalid();
                    data = nbt.readNBytes(count);
                    if (data.length != count) throw invalid();
                }
                case "BlockEntities" -> {
                    if (entities) throw invalid();
                    emptyList(nbt, type);
                    entities = true;
                }
                default -> throw invalid();
            }
        }
        if (palette == null || palette.isEmpty() || data == null) throw invalid();
        return new Payload(palette, data);
    }

    private static List<Integer> indices(byte[] data, int paletteSize, int volume) throws IOException {
        if (data.length < volume || data.length > volume * 2) throw invalid();
        var indices = new ArrayList<Integer>(volume);
        for (int position = 0; position < data.length;) {
            if (indices.size() >= volume) throw invalid();
            int id = Byte.toUnsignedInt(data[position++]);
            if (id >= 128) {
                if (position == data.length || data[position] != 1) throw invalid();
                id = (id & 127) | (Byte.toUnsignedInt(data[position++]) << 7);
            }
            if (id >= paletteSize) throw invalid();
            indices.add(id);
        }
        if (indices.size() != volume) throw invalid();
        return indices;
    }

    private static void emptyList(DataInputStream nbt, int type) throws IOException {
        require(type, LIST);
        int child = nbt.readUnsignedByte();
        if ((child != END && child != COMPOUND) || nbt.readInt() != 0) throw invalid();
    }

    private static void skip(DataInputStream nbt, int type, int depth) throws IOException {
        if (depth > 8) throw invalid();
        switch (type) {
            case 1 -> nbt.skipNBytes(1);
            case 2 -> nbt.skipNBytes(2);
            case 3, 5 -> nbt.skipNBytes(4);
            case 4, 6 -> nbt.skipNBytes(8);
            case 7, 11, 12 -> {
                int count = nbt.readInt();
                if (count < 0 || count > 4096) throw invalid();
                nbt.skipNBytes((long) count * (type == 7 ? 1 : type == 11 ? 4 : 8));
            }
            case 8 -> {
                int size = nbt.readUnsignedShort();
                if (size > 4096) throw invalid();
                nbt.skipNBytes(size);
            }
            case LIST -> {
                int child = nbt.readUnsignedByte(), count = nbt.readInt();
                if (count < 0 || count > 256 || child == END && count != 0 || child > 12) throw invalid();
                for (int i = 0; i < count; i++) skip(nbt, child, depth + 1);
            }
            case COMPOUND -> {
                int count = 0;
                for (int child; (child = nbt.readUnsignedByte()) != END;) {
                    if (++count > 64) throw invalid();
                    name(nbt, 128);
                    skip(nbt, child, depth + 1);
                }
            }
            default -> throw invalid();
        }
    }

    private static String name(DataInputStream nbt, int max) throws IOException {
        int size = nbt.readUnsignedShort();
        if (size > max) throw invalid();
        byte[] data = nbt.readNBytes(size);
        if (data.length != size) throw new EOFException();
        for (byte value : data) if (value < 32 || value > 126) throw invalid();
        return new String(data, StandardCharsets.US_ASCII);
    }

    private static void require(int actual, int expected) throws IOException {
        if (actual != expected) throw invalid();
    }

    private static IOException invalid() { return new IOException("Unsupported or oversized Sponge schematic."); }

    static byte[] write(Blocks blocks, int dataVersion) throws IOException {
        var result = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(result))) {
            tag(out, COMPOUND, "");
            tag(out, COMPOUND, "Schematic");
            tag(out, INT, "Version"); out.writeInt(3);
            tag(out, INT, "DataVersion"); out.writeInt(dataVersion);
            tag(out, SHORT, "Width"); out.writeShort(blocks.size().width());
            tag(out, SHORT, "Height"); out.writeShort(blocks.size().height());
            tag(out, SHORT, "Length"); out.writeShort(blocks.size().length());
            tag(out, INTS, "Offset"); out.writeInt(3); out.writeLong(0); out.writeInt(0);
            tag(out, COMPOUND, "Blocks");
            tag(out, COMPOUND, "Palette");
            for (int i = 0; i < blocks.palette().size(); i++) {
                tag(out, INT, blocks.palette().get(i));
                out.writeInt(i);
            }
            out.writeByte(END);
            tag(out, BYTES, "Data");
            out.writeInt(blocks.indices().size() + (int) blocks.indices().stream().filter(i -> i >= 128).count());
            for (int index : blocks.indices()) {
                if (index >= 128) {
                    out.writeByte((index & 127) | 128);
                    out.writeByte(index >>> 7);
                } else out.writeByte(index);
            }
            out.writeByte(END);
            out.writeByte(END);
            out.writeByte(END);
        }
        if (result.size() > MAX_COMPRESSED) throw invalid();
        return result.toByteArray();
    }

    private static void tag(DataOutputStream out, int type, String field) throws IOException {
        out.writeByte(type);
        out.writeUTF(field);
    }

    private static final class DecodedLimit extends FilterInputStream {
        private int remaining = MAX_DECODED;

        DecodedLimit(GZIPInputStream input) { super(input); }

        @Override public int read() throws IOException {
            int next = in.read();
            if (next != -1 && --remaining < 0) throw invalid();
            return next;
        }

        @Override public int read(byte[] data, int start, int count) throws IOException {
            int read = in.read(data, start, Math.min(count, remaining + 1));
            if (read > 0 && (remaining -= read) < 0) throw invalid();
            return read;
        }

        @Override public long skip(long count) throws IOException {
            return readNBytes((int) Math.min(count, 4096)).length;
        }
    }
}
