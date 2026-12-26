package dev.gaboron.spwtrackmix;

import dev.gaboron.spwtrackmix.spwhooks.AudioHooks;
import dev.gaboron.spwtrackmix.spwhooks.SpwHooks;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/** Resolves the current file decoder from the Steam 1.21.0 playback graph. */
final class HostPlaybackSource {
    private final Field service;
    private final Method player;
    private final Field activeSource;
    private final Field decodedSource;
    private final Method handle;
    private final Method sourceTrack;
    private final Method mediaItem;
    private final Method path;

    HostPlaybackSource(ClassLoader loader) throws ReflectiveOperationException {
        var hooks = new SpwHooks(loader);
        service = hooks.resolve(SpwHooks.SERVICE_FIELD);
        var source = hooks.resolve(AudioHooks.SOURCE);
        player = source.player();
        activeSource = source.active();
        decodedSource = source.decoded();
        handle = source.handle();
        sourceTrack = source.track();
        mediaItem = source.media();
        path = hooks.resolve(SpwHooks.MEDIA_PATH);
    }

    TrackMixSession.Source current() throws ReflectiveOperationException {
        var playback = service.get(null);
        if (playback == null) return null;
        var currentPlayer = player.invoke(playback);
        if (!activeSource.getDeclaringClass().isInstance(currentPlayer)) return null;
        var source = activeSource.get(currentPlayer);
        if (source == null) return null;
        var track = sourceTrack.invoke(source);
        if (track == null) return null;
        var item = mediaItem.invoke(track);
        if (item == null) return null;
        var filename = (String) path.invoke(item);
        if (filename == null) return null;
        try {
            var local = Path.of(filename);
            int channel = (int) handle.invoke(decodedSource.get(source));
            // A transition may replace the source while these fields are being read.
            if (local.isAbsolute() && channel != 0 && sourceTrack.invoke(source) == track
                    && activeSource.get(currentPlayer) == source) {
                return new TrackMixSession.Source(local.normalize(), channel);
            }
        } catch (InvalidPathException ignored) {
            // This source is an external URL or is not backed by a local file.
        }
        return null;
    }
}
