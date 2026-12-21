// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.graphics.Bitmap;

/** Immutable Now Playing snapshot understood by widgets, MediaSession and logs. */
final class PlaybackState {
    static final PlaybackState EMPTY = new PlaybackState("", "", "", null, false, false);

    final String title;
    final String artist;
    final String album;
    final Bitmap artwork;
    final boolean playing;
    final boolean known;

    PlaybackState(String title, String artist, String album, Bitmap artwork,
                  boolean playing, boolean known) {
        this.title = title == null ? "" : title;
        this.artist = artist == null ? "" : artist;
        this.album = album == null ? "" : album;
        this.artwork = artwork;
        this.playing = playing;
        this.known = known;
    }

    boolean hasText() {
        return !title.isEmpty() || !artist.isEmpty();
    }

    String displayTitle() {
        return title.isEmpty() ? "iDroid" : title;
    }

    String displaySubtitle() {
        if (!artist.isEmpty()) return artist;
        if (!album.isEmpty()) return album;
        return "";
    }
}
