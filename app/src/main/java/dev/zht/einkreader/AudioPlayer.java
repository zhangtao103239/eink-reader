package dev.zht.einkreader;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;

/**
 * 本地听书播放器。
 *
 * 系统 MediaExtractor 不支持 Opus-in-MP4，故自行解析 mp4 样本表（Mp4Opus），
 * 用 MediaCodec（audio/opus）解码，AudioTrack 输出 PCM。
 */
final class AudioPlayer {
    interface Listener {
        void onPrepared();
        void onCompletion();
        void onError(String msg);
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean stop;
    private volatile boolean active;
    private Thread thread;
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

    void play(final File file, final Listener listener) {
        stop();
        current = file;
        active = true;
        stop = false;
        if (Prefs.bgmOn()) BgmPlayer.start(ctx);
        thread = new Thread(new Runnable() {
            @Override public void run() {
                decodeLoop(file, listener);
            }
        }, "opus-play");
        thread.start();
    }

    void stop() {
        active = false;
        stop = true;
        Thread t = thread;
        thread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(1500);
            } catch (Throwable ignored) {
            }
        }
        BgmPlayer.pause();
    }

    private void post(Runnable r) {
        main.post(r);
    }

    private void decodeLoop(File file, final Listener listener) {
        MediaCodec codec = null;
        AudioTrack track = null;
        RandomAccessFile raf = null;
        boolean completed = false;
        try {
            Mp4Opus.Track t = Mp4Opus.parse(file);
            if (t.count <= 0) throw new Exception("没有音频样本");
            int channels = t.channels > 0 ? t.channels : 1;
            int channelMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;

            MediaFormat fmt = MediaFormat.createAudioFormat("audio/opus", 48000, channels);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(t.opusHead()));
            // 实测该机型 OMX.google.opus.decoder 缺少 csd-1 时无任何 PCM 输出；给 8 字节 0 即可
            fmt.setByteBuffer("csd-1", ByteBuffer.allocate(8));
            codec = MediaCodec.createDecoderByType("audio/opus");
            codec.configure(fmt, null, null, 0);
            codec.start();

            int minBuf = AudioTrack.getMinBufferSize(48000, channelMask, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, 48000 * 2 * channels / 2);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(48000)
                            .setChannelMask(channelMask)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();

            if (listener != null) {
                post(new Runnable() {
                    @Override public void run() {
                        if (active) listener.onPrepared();
                    }
                });
            }

            raf = new RandomAccessFile(file, "r");
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int idx = 0;
            boolean inputDone = false;
            boolean outputDone = false;
            long framesWritten = 0;
            long deadline = System.currentTimeMillis() + 60L * 60 * 1000;
            while (!stop && !outputDone && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        if (idx < t.count) {
                            byte[] data = new byte[t.sampleSizes[idx]];
                            raf.seek(t.sampleOffsets[idx]);
                            raf.readFully(data);
                            ByteBuffer ib = codec.getInputBuffer(inIdx);
                            if (ib != null) {
                                ib.clear();
                                ib.put(data);
                            }
                            codec.queueInputBuffer(inIdx, 0, data.length, idx * 20000L, 0);
                            idx++;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, idx * 20000L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                    if (info.size > 0) {
                        ByteBuffer ob = codec.getOutputBuffer(outIdx);
                        if (ob != null) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            byte[] pcm = new byte[info.size];
                            ob.get(pcm);
                            int off = 0;
                            while (off < pcm.length && !stop) {
                                int w = track.write(pcm, off, pcm.length - off);
                                if (w <= 0) break;
                                off += w;
                                framesWritten += w / (2 * channels);
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                }
            }
            if (!stop && outputDone) {
                // 等 AudioTrack 缓冲里的数据播完
                long waitUntil = System.currentTimeMillis() + 5000;
                while (!stop && System.currentTimeMillis() < waitUntil) {
                    if (track.getPlaybackHeadPosition() >= framesWritten) break;
                    Thread.sleep(50);
                }
                completed = true;
            }
        } catch (Throwable e) {
            if (!stop && listener != null) {
                final String msg = "播放失败：" + (e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage());
                post(new Runnable() {
                    @Override public void run() {
                        if (active) listener.onError(msg);
                    }
                });
            }
        } finally {
            BgmPlayer.pause();
            try { if (track != null) { track.stop(); track.release(); } } catch (Throwable ignored) {}
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Throwable ignored) {}
            try { if (raf != null) raf.close(); } catch (Throwable ignored) {}
            boolean wasActive = active;
            active = false;
            if (completed && !stop && wasActive && listener != null) {
                post(new Runnable() {
                    @Override public void run() {
                        listener.onCompletion();
                    }
                });
            }
        }
    }
}
