// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.charset.StandardCharsets;

/** Pure-Java decoder for the length-framed guest Now Playing record. */
final class NowPlayingFrame {
    static final int MAGIC = 0x4D4E4449; // 'IDNM' on the little-endian wire
    static final int HEADER_BYTES = 28;
    static final int MAX_RECORD_BYTES = 512 * 1024;
    static final int FLAG_KNOWN = 1;
    static final int FLAG_PLAYING = 2;

    final String title;
    final String artist;
    final String album;
    final byte[] artwork;
    final boolean known;
    final boolean playing;

    private NowPlayingFrame(String title, String artist, String album, byte[] artwork,
                            boolean known, boolean playing) {
        this.title = title;
        this.artist = artist;
        this.album = album;
        this.artwork = artwork;
        this.known = known;
        this.playing = playing;
    }

    /** Returns the declared total length, or -1 when the fixed header is invalid. */
    static int totalLength(byte[] header) {
        if (header == null || header.length != HEADER_BYTES
                || littleInt(header, 0) != MAGIC) return -1;
        int total = littleInt(header, 4);
        return total >= HEADER_BYTES && total <= MAX_RECORD_BYTES ? total : -1;
    }

    /** Decodes one complete record. Returns {@code null} when any length or bound is invalid. */
    static NowPlayingFrame parse(byte[] header, byte[] body) {
        if (header == null || header.length != HEADER_BYTES || body == null) return null;
        if (littleInt(header, 0) != MAGIC) return null;
        int total = littleInt(header, 4);
        int flags = littleInt(header, 8);
        int titleLen = littleInt(header, 12);
        int artistLen = littleInt(header, 16);
        int albumLen = littleInt(header, 20);
        int artLen = littleInt(header, 24);
        if (total < HEADER_BYTES || total > MAX_RECORD_BYTES
                || total != HEADER_BYTES + body.length
                || titleLen < 0 || artistLen < 0 || albumLen < 0 || artLen < 0) return null;
        long payloadLengths = (long) titleLen + artistLen + albumLen + artLen;
        if (payloadLengths != body.length) return null;

        int off = 0;
        String title = utf8(body, off, titleLen); off += titleLen;
        String artist = utf8(body, off, artistLen); off += artistLen;
        String album = utf8(body, off, albumLen); off += albumLen;
        byte[] art = new byte[artLen];
        if (artLen > 0) System.arraycopy(body, off, art, 0, artLen);
        return new NowPlayingFrame(title, artist, album, art,
                (flags & FLAG_KNOWN) != 0, (flags & FLAG_PLAYING) != 0);
    }

    private static String utf8(byte[] data, int offset, int length) {
        return length == 0 ? "" : new String(data, offset, length, StandardCharsets.UTF_8);
    }

    private static int littleInt(byte[] b, int offset) {
        return (b[offset] & 0xff) | ((b[offset + 1] & 0xff) << 8)
                | ((b[offset + 2] & 0xff) << 16) | ((b[offset + 3] & 0xff) << 24);
    }
}
