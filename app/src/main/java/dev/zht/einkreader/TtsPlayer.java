package dev.zht.einkreader;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** MiMo-V2.5 TTS 流式播放（24kHz PCM16 单声道），支持暂停 / 继续 / 停止。 */
final class TtsPlayer {
    interface Listener {
        void onState(int state);
        void onDone();              // 本次文本全部播完（非取消）
        void onError(String msg);
    }

    static final int S_IDLE = 0, S_WORKING = 1, S_SPEAKING = 2, S_PAUSED = 3;

    private static final String ENDPOINT = "https://api.xiaomimimo.com/v1/chat/completions";
    private static final String MODEL = "mimo-v2.5-tts";
    private static final String VOICE = "冰糖";
    private static final int SR = 24000;
    private static final int MAX_SEG = 110;   // 每段最长字符数

    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();

    private volatile boolean cancelled = true;
    private volatile boolean producerDone;
    private volatile boolean paused;
    private volatile boolean spoken;   // 已收到并开始写入第一块音频
    private volatile int state = S_IDLE;
    private Thread producer, consumer;
    private AudioTrack track;
    private Listener listener;
    private String apiKey;

    void setListener(Listener l) { this.listener = l; }

    int state() { return state; }
    boolean isPaused() { return paused; }

    void speak(String text, String apiKey, Listener l) {
        stop();
        this.listener = l;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        cancelled = false;
        producerDone = false;
        paused = false;
        spoken = false;
        queue.clear();
        setState(S_WORKING);
        final List<String> segs = splitText(text, MAX_SEG);
        consumer = new Thread(new Runnable() {
            @Override public void run() { playLoop(); }
        }, "tts-play");
        producer = new Thread(new Runnable() {
            @Override public void run() { produceLoop(segs); }
        }, "tts-fetch");
        consumer.start();
        producer.start();
    }

    void pause() {
        if (state != S_SPEAKING && state != S_WORKING) return;
        paused = true;
        try {
            if (track != null) track.pause();
        } catch (Throwable ignored) {
        }
        setState(S_PAUSED);
    }

    void resume() {
        if (state != S_PAUSED) return;
        paused = false;
        try {
            if (track != null && spoken) track.play();
        } catch (Throwable ignored) {
        }
        setState(spoken ? S_SPEAKING : S_WORKING);
    }

    void stop() {
        cancelled = true;
        paused = false;
        if (producer != null) {
            try {
                producer.interrupt();
            } catch (Throwable ignored) {
            }
            producer = null;
        }
        queue.clear();
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.release();
            } catch (Throwable ignored) {
            }
            track = null;
        }
        // 等待消费线程退出（最多 300ms）
        if (consumer != null) {
            try {
                consumer.join(300);
            } catch (InterruptedException ignored) {
            }
            consumer = null;
        }
        if (listener != null) setState(S_IDLE);
    }

    // ---------------- 内部实现 ----------------

    private void setState(final int st) {
        if (state == st && st != S_IDLE) return;
        state = st;
        final Listener l = listener;
        if (l == null) return;
        main.post(new Runnable() {
            @Override public void run() { l.onState(st); }
        });
    }

    /** 按句切分，控制单次请求长度 */
    static List<String> splitText(String text, int maxLen) {
        List<String> segs = new ArrayList<>();
        if (text == null) return segs;
        String t = text.replace('\r', ' ').replace('\n', ' ').replace("\u3000", " ").trim();
        // 去掉首行缩进的空格
        StringBuilder cur = new StringBuilder();
        int start = 0;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            cur.append(ch);
            boolean end = "。！？!?…；;”\"".indexOf(ch) >= 0;
            if ((end && cur.length() >= 12) || cur.length() >= maxLen) {
                String seg = t.substring(start, i + 1).trim();
                if (!seg.isEmpty()) segs.add(seg);
                start = i + 1;
                cur.setLength(0);
            }
        }
        String tail = t.substring(start).trim();
        if (!tail.isEmpty()) segs.add(tail);
        // 合并不超过 maxLen 的相邻短句，减少请求次数
        List<String> merged = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (String s : segs) {
            if (s.length() > maxLen) {
                if (sb.length() > 0) {
                    merged.add(sb.toString());
                    sb.setLength(0);
                }
                merged.add(s);
            } else if (sb.length() + s.length() > maxLen) {
                merged.add(sb.toString());
                sb.setLength(0);
                sb.append(s);
            } else {
                sb.append(s);
            }
        }
        if (sb.length() > 0) merged.add(sb.toString());
        return merged;
    }

    private void produceLoop(List<String> segs) {
        try {
            for (String seg : segs) {
                if (cancelled) break;
                fetchStream(seg);
            }
        } catch (Throwable e) {
            if (!cancelled) {
                final String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                final Listener l = listener;
                if (l != null) main.post(new Runnable() {
                    @Override public void run() { l.onError(m); }
                });
                return;
            }
        } finally {
            producerDone = true;
        }
    }

    private void fetchStream(String text) throws Exception {
        JSONObject audio = new JSONObject();
        audio.put("format", "pcm16");
        audio.put("voice", VOICE);
        JSONArray msgs = new JSONArray();
        JSONObject m = new JSONObject();
        m.put("role", "assistant");
        m.put("content", text);
        msgs.put(m);
        JSONObject body = new JSONObject();
        body.put("model", MODEL);
        body.put("messages", msgs);
        body.put("audio", audio);
        body.put("stream", true);

        HttpURLConnection conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setDoOutput(true);
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        OutputStream os = conn.getOutputStream();
        os.write(payload);
        os.flush();
        os.close();

        int code = conn.getResponseCode();
        if (code != 200) {
            InputStream es = conn.getErrorStream();
            String msg = "";
            if (es != null) {
                BufferedReader er = new BufferedReader(new InputStreamReader(es, StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String ln;
                while ((ln = er.readLine()) != null) sb.append(ln);
                er.close();
                msg = sb.toString();
            }
            conn.disconnect();
            throw new IllegalStateException("HTTP " + code + (msg.isEmpty() ? "" : ": " + msg.substring(0, Math.min(200, msg.length()))));
        }

        BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = br.readLine()) != null && !cancelled) {
            if (line.isEmpty()) continue;
            String s = line.startsWith("data:") ? line.substring(5).trim() : line.trim();
            if (s.isEmpty() || "[DONE]".equals(s)) continue;
            int lb = s.indexOf('{');
            if (lb < 0) continue;
            try {
                JSONObject o = new JSONObject(s.substring(lb));
                if ("error".equals(o.optString("object")) || o.has("error")) {
                    throw new IllegalStateException(o.optString("message", o.toString()));
                }
                JSONArray ch = o.optJSONArray("choices");
                if (ch == null || ch.length() == 0) continue;
                JSONObject delta = ch.getJSONObject(0).optJSONObject("delta");
                if (delta == null) continue;
                JSONObject ad = delta.optJSONObject("audio");
                if (ad == null) continue;
                String data = ad.optString("data");
                if (data == null || data.isEmpty()) continue;
                byte[] pcm = Base64.decode(data, Base64.DEFAULT);
                if (pcm.length > 0) queue.add(pcm);
            } catch (org.json.JSONException ignored) {
                // 非 JSON 行（心跳等）直接跳过
            }
        }
        br.close();
        conn.disconnect();
    }

    private void playLoop() {
        try {
            int bufBytes = SR * 2 / 2;   // 约 0.5 秒
            AudioTrack tr = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SR)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track = tr;
            tr.play();
            long writtenFrames = 0;
            boolean started = false;

            while (!cancelled) {
                if (paused) {
                    if (tr.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        try {
                            tr.pause();
                        } catch (Throwable ignored) {
                        }
                    }
                    Thread.sleep(40);
                    continue;
                } else if (state == S_PAUSED) {
                    if (spoken) {
                        try {
                            tr.play();
                        } catch (Throwable ignored) {
                        }
                        setState(S_SPEAKING);
                    } else {
                        setState(S_WORKING);
                    }
                }
                byte[] chunk = queue.poll(60, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (producerDone) break;
                    continue;
                }
                if (!started) {
                    started = true;
                    spoken = true;
                    setState(S_SPEAKING);
                }
                int off = 0;
                while (off < chunk.length && !cancelled) {
                    if (paused) break;
                    int n = Math.min(4096, chunk.length - off);
                    int w = tr.write(chunk, off, n, AudioTrack.WRITE_BLOCKING);
                    if (w <= 0) {
                        Thread.sleep(15);
                        continue;
                    }
                    off += w;
                    writtenFrames += w / 2;
                }
            }

            // 等缓冲里的音频播完
            if (!cancelled) {
                long deadline = System.currentTimeMillis() + 8000;
                while (!cancelled && writtenFrames > 0
                        && tr.getPlaybackHeadPosition() < writtenFrames
                        && System.currentTimeMillis() < deadline) {
                    if (paused) {
                        Thread.sleep(60);
                    } else {
                        Thread.sleep(40);
                    }
                }
            }
            try {
                tr.stop();
                tr.release();
            } catch (Throwable ignored) {
            }
            track = null;
            if (!cancelled) {
                setState(S_IDLE);
                final Listener l = listener;
                if (l != null) main.post(new Runnable() {
                    @Override public void run() { l.onDone(); }
                });
            }
        } catch (Throwable e) {
            if (!cancelled) {
                final String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                final Listener l = listener;
                if (l != null) main.post(new Runnable() {
                    @Override public void run() { l.onError(m); }
                });
            }
        }
    }
}
