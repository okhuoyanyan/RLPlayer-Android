package org.rlplayer.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** UAC2 master Feature Unit volume on an unambiguous physical playback path. */
final class UsbHardwareVolume {
    static final int CUR = 1, RANGE = 2, VOL = 0x0200;
    private static final int STREAMING = 0x0101;

    interface Control {
        int transfer(int requestType, int request, int value, int index, byte[] data);
    }

    private static final class Entity {
        final int id, source, terminal;
        final boolean writable;
        Entity(int id, int source, int terminal, boolean writable) {
            this.id = id; this.source = source; this.terminal = terminal; this.writable = writable;
        }
    }

    // Return zero for an ambiguous topology, unsupported entity chain, or no writable master.
    static int feature(byte[] bytes, int configuration, int control, int streamTerminal) {
        Map<Integer, Entity> entities = new HashMap<>();
        int cfg = -1;
        boolean audioControl = false;
        for (int at = 0; at + 2 <= bytes.length;) {
            int size = u(bytes[at]), type = u(bytes[at + 1]);
            if (size < 2 || at + size > bytes.length) return 0;
            if (type == 2 && size >= 9) {
                cfg = u(bytes[at + 5]);
                audioControl = false;
            } else if (type == 4 && size >= 9) {
                audioControl = cfg == configuration && u(bytes[at + 2]) == control
                        && u(bytes[at + 3]) == 0 && u(bytes[at + 5]) == 1
                        && u(bytes[at + 6]) == 1 && u(bytes[at + 7]) == 0x20;
            } else if (audioControl && type == 0x24 && size >= 4) {
                int subtype = u(bytes[at + 2]), id = u(bytes[at + 3]);
                Entity entity = null;
                if (subtype == 2 && size >= 17 && id == streamTerminal) {
                    entity = new Entity(id, 0, word(bytes, at + 4), false);
                } else if (subtype == 3 && size >= 12) {
                    entity = new Entity(id, u(bytes[at + 7]), word(bytes, at + 4), false);
                } else if (subtype == 6 && size >= 10 && (size - 6) % 4 == 0) {
                    int volume = (u(bytes[at + 5]) >> 2) & 3;
                    // Avoid a master/channel control conflict or partial channel writes.
                    boolean channelVolume = false;
                    for (int offset = 9; offset + 3 < size - 1; offset += 4) {
                        if ((u(bytes[at + offset]) & 12) != 0) channelVolume = true;
                    }
                    entity = new Entity(id, u(bytes[at + 4]), 0, volume == 3 && !channelVolume);
                }
                if (entity != null && entities.put(id, entity) != null) return 0;
            }
            at += size;
        }
        Entity input = entities.get(streamTerminal);
        if (input == null || input.terminal != STREAMING) return 0;
        int found = 0;
        for (Entity output : entities.values()) {
            // USB OT (type 0x01xx) is capture, and cannot be a playback destination.
            if (output.source == 0 || output.terminal < 0x0200) continue;
            Entity up = entities.get(output.source);
            int candidate = 0;
            Set<Integer> visited = new HashSet<>();
            while (up != null && up.terminal == 0 && visited.add(up.id)) {
                if (up.writable) {
                    if (candidate != 0) return 0;
                    candidate = up.id;
                }
                up = entities.get(up.source);
            }
            if (up == null || up.terminal == 0) return 0;
            if (up != input) continue;
            if (candidate == 0 || (found != 0 && found != candidate)) return 0;
            found = candidate;
        }
        return found;
    }

    static final class Range {
        final int min, max, step;
        Range(int min, int max, int step) { this.min = min; this.max = max; this.step = step; }
        boolean contains(int value) {
            return value >= min && value <= max && (step == 0 || (value - min) % step == 0);
        }
    }

    static final class Reading {
        final int current;
        final List<Range> ranges;
        Reading(int current, List<Range> ranges) { this.current = current; this.ranges = List.copyOf(ranges); }
        int floor(int value) throws IOException {
            Integer found = null;
            for (Range range : ranges) {
                int limit = Math.min(range.max, value);
                if (limit < range.min) continue;
                int candidate = range.step == 0 ? limit : limit - (limit - range.min) % range.step;
                if (found == null || found < candidate) found = candidate;
            }
            if (found == null) throw new IOException(UiStrings.t("硬件音量范围不足以安全接替当前数字衰减"));
            return found;
        }

        boolean allows(int value) {
            for (Range range : ranges) if (range.contains(value)) return true;
            return false;
        }
    }

    static Reading read(Control connection, int index) throws IOException {
        byte[] countBytes = new byte[2];
        if (connection.transfer(0xa1, RANGE, VOL, index, countBytes) != 2)
            throw new IOException(UiStrings.t("DAC 未返回 Feature Unit 音量 RANGE"));
        int count = word(countBytes, 0);
        if (count < 1 || count > 32) throw new IOException(UiStrings.t("DAC 音量范围数量无效"));
        byte[] reply = new byte[2 + 6 * count];
        if (connection.transfer(0xa1, RANGE, VOL, index, reply) != reply.length || word(reply, 0) != count)
            throw new IOException(UiStrings.t("DAC 未返回完整的 Feature Unit 音量范围"));
        List<Range> ranges = new ArrayList<>();
        for (int at = 2; at < reply.length; at += 6) {
            int min = (short) word(reply, at), max = (short) word(reply, at + 2), step = word(reply, at + 4);
            if (min > max || (step > 0 && (max - min) % step != 0))
                throw new IOException(UiStrings.t("DAC 音量边界或分辨率无效"));
            ranges.add(new Range(min, max, step));
        }
        Reading reading = new Reading(current(connection, index), ranges);
        if (!reading.allows(reading.current)) throw new IOException(UiStrings.t("DAC 音量 CUR 超出设备声明范围"));
        return reading;
    }

    static int current(Control connection, int index) throws IOException {
        byte[] value = new byte[2];
        if (connection.transfer(0xa1, CUR, VOL, index, value) != 2)
            throw new IOException(UiStrings.t("DAC 未返回 Feature Unit 音量 CUR"));
        return (short) word(value, 0);
    }

    static int set(Control connection, int index, Reading reading, int requested) throws IOException {
        if (!reading.allows(requested)) throw new IOException(UiStrings.t("目标值不在 DAC 音量范围内"));
        if (requested == reading.current) return reading.current;
        byte[] value = {(byte) requested, (byte) (requested >> 8)};
        if (connection.transfer(0x21, CUR, VOL, index, value) != 2 || current(connection, index) != requested)
            throw new IOException(UiStrings.t("DAC 未确认写入后的硬件音量"));
        return requested;
    }

    private static int u(byte value) { return value & 255; }
    private static int word(byte[] bytes, int at) { return u(bytes[at]) | u(bytes[at + 1]) << 8; }
}
