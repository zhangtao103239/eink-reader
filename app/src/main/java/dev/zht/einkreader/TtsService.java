package dev.zht.einkreader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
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

/** 听书后台服务：MiMo TTS 流式朗读 + 内置 BGM，脱离阅读页也能继续播。 */
public final class TtsService extends Service {
    static final String ACTION_START = "dev.zht.einkreader.tts.START";
    static final String ACTION_PAUSE = "dev.zht.einkreader.tts.PAUSE";
    static final String ACTION_RESUME = "dev.zht.einkreader.tts.RESUME";
    static final String ACTION_STOP = "dev.zht.einkreader.tts.STOP";
    static final String EXTRA_TEXT = "text";

    static final int S_IDLE = 0, S_WORKING = 1, S_SPEAKING = 2, S_PAUSED = 3;
    static final String CHANNEL_ID = "tts";
    static final int NOTIF_ID = 6001;

    interface Listener {
        void onState(int state);
        void onSegmentDone();     // 一段播完（用于自动翻页）
        void onAllDone();         // 整批文本播完
        void onError(String msg);
    }

    private static final String ENDPOINT = "https://api.xiaomimimo.com/v1/chat/completions";
    private static final String MODEL = "mimo-v2.5-tts";
    private static final String VOICE = "冰糖";
    private static final int SR = 24000;
    private static final int MAX_SEG = 110;

    private static TtsService instance;
    private static Listener listener;
    static String reportedText;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
    private volatile boolean cancelled = true;
    private volatile boolean producerDone, paused, spoken;
    private volatile int state = S_IDLE;
    private Thread producer, consumer;
    private AudioTrack track;
    private BgmPlayer bgm;
    private boolean bgmWanted;
    private String apiKey;
    private int pendingSegments;

    static TtsService get() { return instance; }
    static void setListener(Listener l) { listener = l; }
    static int currentState() { return instance == null ? S_IDLE : instance.state; }
    static boolean isRunning() { return instance != null && instance.state != S_IDLE; }
    static boolean isPaused() { return instance != null && instance.paused; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        bgm = new BgmPlayer();
        createChannel();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACTION_PAUSE.equals(a)) pause();
        else if (ACTION_RESUME.equals(a)) resume();
        else if (ACTION_STOP.equals(a)) stopAll(true);
        else if (ACTION_START.equals(a) && intent.hasExtra(EXTRA_TEXT)) {
            start(intent.getStringExtra(EXTRA_TEXT));
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        cancelled = true;
        stopAudio();
        if (bgm != null) bgm.release();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    // ---------------- 对外操作 ----------------

    private void start(String text) {
        reportedText = text;
        stopAudio();
        apiKey = Prefs.ttsKey();
        cancelled = false;
        producerDone = false;
        paused = false;
        spoken = false;
        queue.clear();
        List<String> segs = splitText(text, MAX_SEG);
        pendingSegments = segs.size();
        setState(S_WORKING);
        startForeground(NOTIF_ID, buildNotif());
        updateNotif();
        if (Prefs.bgmOn()) { bgm.start(this); bgmWanted = true; }
        consumer = new Thread(new Runnable() { @Override public void run() { playLoop(); } }, "tts-play");
        producer = new Thread(new Runnable() { @Override public void run() { produceLoop(segs); } }, "tts-fetch");
        consumer.start();
        producer.start();
    }

    void pause() {
        if (state != S_SPEAKING && state != S_WORKING) return;
        paused = true;
        if (track != null) { try { track.pause(); } catch (Throwable ignored) {} }
        if (bgmWanted) bgm.pause();
        setState(S_PAUSED);
        updateNotif();
    }

    void resume() {
        if (state != S_PAUSED) return;
        paused = false;
        if (spoken && track != null) { try { track.play(); } catch (Throwable ignored) {} }
        if (bgmWanted) bgm.start(this);
        setState(spoken ? S_SPEAKING : S_WORKING);
        updateNotif();
    }

    void stopAll(boolean fromUser) {
        cancelled = true;
        paused = false;
        producerDone = true;
        pendingSegments = 0;
        queue.clear();
        if (producer != null) { try { producer.interrupt(); } catch (Throwable ignored) {} producer = null; }
        stopAudio();
        if (bgmWanted) { bgm.stop(); bgmWanted = false; }
        if (consumer != null) {
            try { consumer.join(300); } catch (InterruptedException ignored) {}
            consumer = null;
        }
        setState(S_IDLE);
        stopForeground(true);
        stopSelf();
        if (fromUser) notifyDone(false);
    }

    private void stopAudio() {
        if (track != null) {
            try { track.pause(); track.flush(); track.release(); } catch (Throwable ignored) {}
            track = null;
        }
    }

    private void setState(final int st) {
        state = st;
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { @Override public void run() { l.onState(st); } });
    }

    private void notifyPageDone() {
        final Listener l = listener;
        if (l == null) return;
        main.post(new Runnable() {
            @Override public void run() { l.onSegmentDone(); }
        });
    }

    private void notifyDone(final boolean allDone) {
        final Listener l = listener;
        if (l == null) return;
        main.post(new Runnable() {
            @Override public void run() {
                if (allDone) l.onAllDone(); else l.onSegmentDone();
            }
        });
    }

    // ---------------- 内部线程 ----------------

    static List<String> splitText(String text, int maxLen) {
        List<String> segs = new ArrayList<>();
        if (text == null) return segs;
        String t = text.replace('\r', ' ').replace('\n', ' ').replace("\u3000", " ").trim();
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
        List<String> merged = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (String s : segs) {
            if (s.length() > maxLen) {
                if (sb.length() > 0) { merged.add(sb.toString()); sb.setLength(0); }
                merged.add(s);
            } else if (sb.length() + s.length() > maxLen) {
                merged.add(sb.toString());
                sb.setLength(0);
                sb.append(s);
            } else sb.append(s);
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
            if (!cancelled) fail(e);
            return;
        } finally {
            producerDone = true;
        }
    }

    private void fail(Throwable e) {
        final String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { @Override public void run() { l.onError(m); } });
        cancelled = true;
        if (bgmWanted) { bgm.stop(); bgmWanted = false; }
        final TtsService self = this;
        main.post(new Runnable() { @Override public void run() { self.stopAll(false); } });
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
                if (o.has("error")) throw new IllegalStateException(o.optString("message", o.toString()));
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
            }
        }
        br.close();
        conn.disconnect();
    }

    private void playLoop() {
        try {
            int bufBytes = SR * 2 / 2;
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
                        try { tr.pause(); } catch (Throwable ignored) {}
                    }
                    Thread.sleep(40);
                    continue;
                } else if (state == S_PAUSED) {
                    if (spoken) {
                        try { tr.play(); } catch (Throwable ignored) {}
                        setState(S_SPEAKING);
                    } else setState(S_WORKING);
                }
                byte[] chunk = queue.poll(60, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (producerDone) break;
                    continue;
                }
                if (!started) { started = true; spoken = true; setState(S_SPEAKING); updateNotif(); }
                int off = 0;
                while (off < chunk.length && !cancelled) {
                    if (paused) break;
                    int n = Math.min(4096, chunk.length - off);
                    int w = tr.write(chunk, off, n, AudioTrack.WRITE_BLOCKING);
                    if (w <= 0) { Thread.sleep(15); continue; }
                    off += w;
                    writtenFrames += w / 2;
                }
            }

            if (!cancelled) {
                long deadline = System.currentTimeMillis() + 12000;
                while (!cancelled
                        && tr.getPlaybackHeadPosition() < writtenFrames
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(40);
                }
            }
            try { tr.stop(); tr.release(); } catch (Throwable ignored) {}
            track = null;
            if (!cancelled) {
                // 本页读完了：先告知"一段完成"，由界面决定是否自动续播下一页
                stopForeground(true);
                setState(S_IDLE);
                notifyPageDone();
                stopSelf();
            }
        } catch (Throwable e) {
            if (!cancelled) fail(e);
        }
    }

    // ---------------- 通知栏 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "听书", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotif() {
        Intent open = new Intent(this, ReaderActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));

        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pPause = PendingIntent.getService(this, 1,
                new Intent(this, TtsService.class).setAction(ACTION_PAUSE), flags);
        PendingIntent pResume = PendingIntent.getService(this, 2,
                new Intent(this, TtsService.class).setAction(ACTION_RESUME), flags);
        PendingIntent pStop = PendingIntent.getService(this, 3,
                new Intent(this, TtsService.class).setAction(ACTION_STOP), flags);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("听书")
                .setContentText(state == S_PAUSED ? "已暂停" : "正在朗读")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi)
                .setOngoing(state != S_IDLE);
        if (state == S_PAUSED) b.addAction(new Notification.Action.Builder(null, "继续", pResume).build());
        else b.addAction(new Notification.Action.Builder(null, "暂停", pPause).build());
        b.addAction(new Notification.Action.Builder(null, "停止", pStop).build());
        Notification n = b.build();
        n.flags |= Notification.FLAG_NO_CLEAR;
        return n;
    }

    private void updateNotif() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (state == S_IDLE) { nm.cancel(NOTIF_ID); return; }
        nm.notify(NOTIF_ID, buildNotif());
    }
}
