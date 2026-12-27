package dev.zht.einkreader;

import android.content.Context;
import android.media.MediaPlayer;

/** 内置背景音乐（纯音乐，循环播放，低音量铺底）。
 *  全局单例：听书开始后一直循环，不随暂停/切章/服务销毁而停止，只有用户显式停止时才停。 */
final class BgmPlayer {
    private static MediaPlayer mp;
    private static boolean loopingStarted;

    static synchronized void start(Context c) {
        try {
            if (mp == null) {
                MediaPlayer m = MediaPlayer.create(c.getApplicationContext(), R.raw.bgm_loop);
                if (m == null) return;
                m.setLooping(true);
                m.setVolume(0.16f, 0.16f);
                mp = m;
            }
            if (!mp.isPlaying()) mp.start();
            loopingStarted = true;
        } catch (Throwable ignored) {
        }
    }

    static synchronized void pause() {
        try {
            if (mp != null && mp.isPlaying()) mp.pause();
        } catch (Throwable ignored) {
        }
    }

    static synchronized void stop() {
        try {
            if (mp != null) {
                if (mp.isPlaying()) mp.stop();
                mp.release();
            }
        } catch (Throwable ignored) {
        }
        mp = null;
        loopingStarted = false;
    }

    static synchronized boolean isPlaying() {
        try {
            return mp != null && mp.isPlaying();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
