package dev.zht.einkreader;

import android.content.Context;
import android.media.MediaPlayer;

/** 内置背景音乐（纯音乐，循环播放，低音量铺底）。
 *  全局单例：只暂停不重置，再次 start() 时从暂停处继续播（不从头开始）。
 *  与听书同进同退：听书开始→播；暂停/继续/停止→只 pause 或 start，绝不 stop/release。 */
final class BgmPlayer {
    private static MediaPlayer mp;
    private static boolean prepared;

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
        } catch (Throwable ignored) {
        }
    }

    /** 只暂停，保留播放位置；下次 start() 从这里继续。 */
    static synchronized void pause() {
        try {
            if (mp != null && mp.isPlaying()) mp.pause();
        } catch (Throwable ignored) {
        }
    }

    static synchronized boolean isPlaying() {
        try {
            return mp != null && mp.isPlaying();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
