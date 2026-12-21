// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.charset.StandardCharsets;

public final class NowPlayingFrameTest {
    private static int failures;

    public static void main(String[] args) {
        byte[] art = new byte[] {(byte) 0xFF, (byte) 0xD8, 0x00, 0x01};
        byte[] packet = packet("晴天", "周杰伦", "叶惠美", art, true, true);
        byte[] header = new byte[NowPlayingFrame.HEADER_BYTES];
        System.arraycopy(packet, 0, header, 0, header.length);
        byte[] body = new byte[packet.length - header.length];
        System.arraycopy(packet, header.length, body, 0, body.length);

        NowPlayingFrame frame = NowPlayingFrame.parse(header, body);
        check(frame != null, "valid frame parses");
        check("晴天".equals(frame.title), "UTF-8 title roundtrip");
        check("周杰伦".equals(frame.artist), "UTF-8 artist roundtrip");
        check("叶惠美".equals(frame.album), "UTF-8 album roundtrip");
        check(frame.playing && frame.known, "flags roundtrip");
        check(frame.artwork.length == art.length && frame.artwork[0] == art[0], "art bytes roundtrip");

        header[4] ^= 0x01;
        check(NowPlayingFrame.parse(header, body) == null, "total mismatch rejected");

        byte[] badMagic = header.clone();
        badMagic[0] ^= 0x01;
        check(NowPlayingFrame.totalLength(badMagic) < 0, "magic rejected before body read");

        if (failures != 0) System.exit(1);
        System.out.println("NowPlayingFrameTest: ok");
    }

    private static byte[] packet(String title, String artist, String album, byte[] art,
                                 boolean known, boolean playing) {
        byte[] t = title.getBytes(StandardCharsets.UTF_8);
        byte[] a = artist.getBytes(StandardCharsets.UTF_8);
        byte[] al = album.getBytes(StandardCharsets.UTF_8);
        int total = NowPlayingFrame.HEADER_BYTES + t.length + a.length + al.length + art.length;
        byte[] out = new byte[total];
        putInt(out, 0, NowPlayingFrame.MAGIC);
        putInt(out, 4, total);
        putInt(out, 8, (known ? 1 : 0) | (playing ? 2 : 0));
        putInt(out, 12, t.length);
        putInt(out, 16, a.length);
        putInt(out, 20, al.length);
        putInt(out, 24, art.length);
        int off = NowPlayingFrame.HEADER_BYTES;
        System.arraycopy(t, 0, out, off, t.length); off += t.length;
        System.arraycopy(a, 0, out, off, a.length); off += a.length;
        System.arraycopy(al, 0, out, off, al.length); off += al.length;
        System.arraycopy(art, 0, out, off, art.length);
        return out;
    }

    private static void putInt(byte[] b, int offset, int value) {
        b[offset] = (byte) value;
        b[offset + 1] = (byte) (value >>> 8);
        b[offset + 2] = (byte) (value >>> 16);
        b[offset + 3] = (byte) (value >>> 24);
    }

    private static void check(boolean condition, String name) {
        if (!condition) {
            System.err.println("FAIL: " + name);
            failures++;
        }
    }
}
