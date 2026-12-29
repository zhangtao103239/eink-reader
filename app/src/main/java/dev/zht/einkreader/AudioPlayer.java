package dev.zht.einkreader;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;

import java.io.File;

/** 本地听书文件播放器（MediaPlayer 封装，纯音频） */
final class AudioPlayer {
    interface Listener {
        void onPrepared();
        void onCompletion();
        void onError(String msg);
    }

    private final Context ctx;
    private MediaPlayer mp;
    private Listener listener;
    private boolean active;
    private File current;

    AudioPlayer(Context c) {
        ctx = c.getApplicationContext();
    }

    boolean isActive() {
        return active;
    }

    File currentFile() {
        return current;
    }

    void play(File file, Listener l) {
        stop();
        current = file;
        listener = l;
        active = true;
        try {
            final MediaPlayer p = new MediaPlayer();
            mp = p;
            p.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            p.setDataSource(file.getAbsolutePath());
            p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer m) {
                    if (m != mp) return;
                    try {
                        m.start();
                    } catch (Throwable t) {
                        active = false;
                        if (listener != null) listener.onError("播放失败：" + t.getClass().getSimpleName());
                    }
                    if (listener != null) listener.onPrepared();
                }
            });
            p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer m) {
                    if (m != mp) return;
                    active = false;
                    Listener l = listener;
                    if (l != null) l.onCompletion();
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int what, int extra) {
                    if (m != mp) return true;
                    active = false;
                    releaseInternal();
                    Listener l = listener;
                    if (l != null) l.onError("播放失败（" + what + "/" + extra + "）");
                    return true;
                }
            });
            p.prepareAsync();
        } catch (Throwable t) {
            active = false;
            releaseInternal();
            if (l != null) l.onError("无法播放：" + t.getClass().getSimpleName());
        }
    }

    void stop() {
        active = false;
        listener = null;
        releaseInternal();
    }

    private void releaseInternal() {
        MediaPlayer p = mp;
        mp = null;
        if (p != null) {
            try { p.setOnPreparedListener(null); } catch (Throwable ignored) {}
            try { p.setOnCompletionListener(null); } catch (Throwable ignored) {}
            try { p.setOnErrorListener(null); } catch (Throwable ignored) {}
            try { p.stop(); } catch (Throwable ignored) {}
            try { p.reset(); } catch (Throwable ignored) {}
            try { p.release(); } catch (Throwable ignored) {}
        }
    }
}
