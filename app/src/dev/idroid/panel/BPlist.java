// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal binary-plist ("bplist00") reader. Kugou stores its live now-playing record as a
 * binary plist; this decodes just the object types it uses (simple, int, real, data, ASCII and
 * UTF-16 strings, arrays, dictionaries). Enough to read a track title, ids and progress without
 * pulling in any third-party library.
 */
final class BPlist {
    private final byte[] d;
    private final int[] offsets;
    private final int refSize;
    private final int num;

    private BPlist(byte[] data) {
        d = data;
        int t = data.length - 32;
        int offSize = u(data[t + 6]);
        refSize = u(data[t + 7]);
        num = (int) be(data, t + 8, 8);
        int tableOff = (int) be(data, t + 24, 8);
        offsets = new int[Math.max(num, 0)];
        for (int i = 0; i < num; i++) offsets[i] = (int) be(data, tableOff + i * offSize, offSize);
    }

    static Object parse(byte[] data) {
        if (data == null || data.length < 40 || data[0] != 'b' || data[1] != 'p') return null;
        try {
            return new BPlist(data).obj(0, new java.util.HashSet<Integer>());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int u(byte b) { return b & 0xff; }
    private static long be(byte[] b, int p, int len) {
        long v = 0;
        for (int i = 0; i < len; i++) v = (v << 8) | u(b[p + i]);
        return v;
    }
    private long at(int p, int len) { return be(d, p, len); }

    /**
     * Decodes one object reference. {@code seen} holds ONLY the references on the current
     * recursion path, to break cycles. It must be path-local (push on entry, pop on exit):
     * a binary plist interns strings, so the same object ref is legitimately referenced many
     * times — e.g. the "musicName" key appears in every track of the play queue AND again in
     * the now-playing record. A global "already visited" set wrongly nulls out every repeated
     * reference, which is exactly why the now-playing dict used to come back empty ("暂无播放").
     */
    private Object obj(int ref, java.util.Set<Integer> seen) {
        if (ref < 0 || ref >= num || !seen.add(ref)) return null;
        try {
            return decode(ref, seen);
        } finally {
            seen.remove(ref);  // pop: allow the same ref to be decoded again elsewhere
        }
    }

    private Object decode(int ref, java.util.Set<Integer> seen) {
        int p = offsets[ref];
        int marker = u(d[p]);
        int hi = marker >> 4, lo = marker & 0xf;
        switch (hi) {
            case 0:
                return lo == 8 ? Boolean.FALSE : lo == 9 ? Boolean.TRUE : null;
            case 1:
                return Long.valueOf(at(p + 1, 1 << lo));
            case 2: {
                int len = 1 << lo;
                long bits = at(p + 1, len);
                return Double.valueOf(len == 4 ? Float.intBitsToFloat((int) bits)
                        : Double.longBitsToDouble(bits));
            }
            case 4: {  // data
                int[] r = lenAt(p, lo);
                byte[] out = new byte[r[0]];
                System.arraycopy(d, r[1], out, 0, r[0]);
                return out;
            }
            case 5: {  // ASCII
                int[] r = lenAt(p, lo);
                return new String(d, r[1], r[0], StandardCharsets.ISO_8859_1);
            }
            case 6: {  // UTF-16BE
                int[] r = lenAt(p, lo);
                byte[] u = new byte[r[0] * 2];
                System.arraycopy(d, r[1], u, 0, r[0] * 2);
                return new String(u, StandardCharsets.UTF_16BE);
            }
            case 8:
                return Long.valueOf(at(p + 1, lo + 1));
            case 9:
            case 10: {  // array / set
                int[] r = lenAt(p, lo);
                List<Object> arr = new ArrayList<>(r[0]);
                for (int i = 0; i < r[0]; i++) arr.add(obj((int) at(r[1] + i * refSize, refSize), seen));
                return arr;
            }
            case 13: {  // dict (0xD)
                int[] r = lenAt(p, lo);
                int keyStart = r[1], valStart = r[1] + r[0] * refSize;
                Map<String, Object> map = new HashMap<>();
                for (int i = 0; i < r[0]; i++) {
                    Object k = obj((int) at(keyStart + i * refSize, refSize), seen);
                    Object v = obj((int) at(valStart + i * refSize, refSize), seen);
                    if (k != null) map.put(k.toString(), v);
                }
                return map;
            }
            default:
                return null;
        }
    }

    /** Returns {count, payloadOffset}; resolves the 0x0f extended-length form. */
    private int[] lenAt(int p, int lo) {
        if (lo < 15) return new int[]{lo, p + 1};
        int lm = u(d[p + 1]);
        if ((lm >> 4) != 1) return new int[]{0, p + 2};
        int bytes = 1 << (lm & 0xf);
        return new int[]{(int) at(p + 2, bytes), p + 2 + bytes};
    }

    private BPlist() { throw new AssertionError(); }
}
