package dev.zht.einkreader;

import android.content.Context;
import android.media.MediaPlayer;

/** 内置背景音乐（纯音乐，循环播放，低音量铺底） */
final class BgmPlayer {
    private MediaPlayer mp;
    private boolean prepared;

    private void ensure(Context c) {
        if (prepared) return;
        prepared = true;
        try {
            mp = MediaPlayer.create(c.getApplicationContext(), R.raw.bgm_loop);
            if (mp != null) {
                mp.setLooping(true);
                mp.setVolume(0.16f, 0.16f);
            }
        } catch (Throwable ignored) {
            mp = null;
        }
    }

    void start(Context c) {
        ensure(c);
        if (mp == null) return;
        try {
            if (!mp.isPlaying()) mp.start();
        } catch (Throwable ignored) {
        }
    }

    void pause() {
        if (mp == null) return;
        try {
            if (mp.isPlaying()) mp.pause();
        } catch (Throwable ignored) {
        }
    }

    void stop() {
        if (mp == null) return;
        try {
            if (mp.isPlaying()) mp.stop();
            mp.prepare();
        } catch (Throwable ignored) {
        }
    }

    void release() {
        if (mp != null) {
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
            mp = null;
        }
        prepared = false;
    }
}
