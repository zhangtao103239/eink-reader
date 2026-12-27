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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** 听书后台服务：MiMo TTS 流式朗读 + 内置 BGM。
 *  提交的是"整章剩余文本"，内部按【引号内 → 对话音色】【引号外 → 旁白音色】拆成朗读单元，
 *  并按字符进度回报，供界面自动翻页。 */
public final class TtsService extends Service {
    static final String ACTION_START = "dev.zht.einkreader.tts.START";
    static final String ACTION_PAUSE = "dev.zht.einkreader.tts.PAUSE";
    static final String ACTION_RESUME = "dev.zht.einkreader.tts.RESUME";
    static final String ACTION_STOP = "dev.zht.einkreader.tts.STOP";
    static final String EXTRA_TEXT = "text";
    static final String EXTRA_BASE = "base";

    static final int S_IDLE = 0, S_WORKING = 1, S_SPEAKING = 2, S_PAUSED = 3;
    static final String CHANNEL_ID = "tts";
    static final int NOTIF_ID = 6001;

    interface Listener {
        void onState(int state);
        /** 朗读到第 offset 个字符（提交文本内偏移） */
        void onProgress(int localOffset);
        /** 整章读完 */
        void onAllDone();
        void onError(String msg);
    }

    private static final String ENDPOINT = "https://api.xiaomimimo.com/v1/chat/completions";
    private static final String MODEL = "mimo-v2.5-tts";
    private static final String MODEL_DESIGN = "mimo-v2.5-tts-voicedesign";
    private static final int SR = 24000;
    private static final int MAX_SEG = 100;      // 单个朗读单元最长字数
    private static final int PREFETCH = 3;       // 同时预取的单元数

    // 音色表：
    // - 旁白：固定预置音色「冰糖」（全局统一）
    // - 每个对话类别：优先用预置音色保证彼此"明显不同"，预置没有的类别用 voicedesign 文字定义
    private static final Map<String, String> PRESET_VOICE = new HashMap<>();
    private static final Map<String, String> DESIGN_VOICE = new HashMap<>();
    private static final Map<String, String> STYLE_TAG = new HashMap<>();
    static {
        PRESET_VOICE.put("青年男性", "苏打");
        PRESET_VOICE.put("青年女性", "茉莉");
        PRESET_VOICE.put("老年男性", "白桦");
        // 模型没识别出来（低置信度 / 无法判定）→ 直接兜底男性预置音色，与旁白「冰糖」(女) 有明显性别差


        DESIGN_VOICE.put("老年女性", "六十多岁的老太太，声音温和慈祥略带沙哑，语速偏慢，有岁月感");
        DESIGN_VOICE.put("幼儿女性", "六七岁小女孩，声音稚嫩清脆，语速稍快，带点奶音");
        DESIGN_VOICE.put("幼儿男性", "六七岁小男孩，声音稚嫩清脆，语速稍快，活泼");
        DESIGN_VOICE.put("非角色", "绘声绘色的讲述者，语速中等，语气略带起伏，像在讲一个故事");


        STYLE_TAG.put("幼儿女性", "(稚嫩)");
        STYLE_TAG.put("幼儿男性", "(稚嫩 正太音)");
        STYLE_TAG.put("非角色", "(活泼)");
    }
    private static final String NARRATOR_VOICE = "冰糖";
    private static final String DEFAULT_VOICE_LABEL = "未知";
    /** 置信度低于此值按「未识别」处理（兜底男声），避免低置信结果听起来像旁白 */
    private static final float CONF_FALLBACK = 0.35f;

    private static TtsService instance;
    private static Listener listener;
    static String reportedText;
    static int reportedBase;
    private static int reportedOffset = -1;

    private final Handler main = new Handler(Looper.getMainLooper());

    /** 朗读单元：旁白 或 引号内对话 */
    static final class Unit {
        String text;
        int start;         // 提交文本内的起始字符偏移
        boolean dialogue;  // true=引号内对话（分类+voicedesign），false=旁白（固定冰糖）
        String label;      // 预分类结果
        boolean narratorRead; // 分类为"非角色"→ 不换音色，合回旁白
    }

    private volatile List<Unit> units = new ArrayList<>();
    private volatile int unitCount = 0;
    private final ArrayList<LinkedBlockingQueue<byte[]>> segQueues = new ArrayList<>();
    private final ArrayList<boolean[]> segDoneFlags = new ArrayList<>();

    private volatile boolean cancelled = true;
    private volatile boolean paused, spoken, error;
    private volatile int state = S_IDLE;
    private Thread consumer;
    private final List<Thread> fetchers = new ArrayList<>();
    private AudioTrack track;
    private String apiKey;

    static TtsService get() { return instance; }
    static void setListener(Listener l) { listener = l; }
    static int currentState() { return instance == null ? S_IDLE : instance.state; }
    static boolean isRunning() { return instance != null && instance.state != S_IDLE; }
    static boolean isPaused() { return instance != null && instance.paused; }
    static int reportedOffset() { return reportedOffset; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACTION_PAUSE.equals(a)) pause();
        else if (ACTION_RESUME.equals(a)) resume();
        else if (ACTION_STOP.equals(a)) stopAll(true);
        else if (ACTION_START.equals(a) && intent.hasExtra(EXTRA_TEXT)) {
            start(intent.getStringExtra(EXTRA_TEXT), intent.getIntExtra(EXTRA_BASE, 0));
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        cancelled = true;
        stopAudio();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    // ---------------- 对外操作 ----------------

    private void start(final String text, final int baseOffset) {
        reportedText = text;
        reportedBase = baseOffset;
        reportedOffset = 0;
        stopAudio();
        killFetchers();
        apiKey = Prefs.ttsKey();
        cancelled = false;
        error = false;
        paused = false;
        spoken = false;
        segQueues.clear();
        segDoneFlags.clear();
        units = new ArrayList<>();
        unitCount = 0;

        setState(S_WORKING);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, buildNotif(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, buildNotif());
        }
        updateNotif();
        if (Prefs.bgmOn()) BgmPlayer.start(this);

        // 切分 + 预分类都在后台线程做（避免阻塞主线程）
        new Thread(new Runnable() {
            @Override public void run() { prepareAndPlay(text); }
        }, "tts-prepare").start();
    }

    /** 后台线程：切分 → 分类（判定非角色/短引号）→ 合并旁白 → 起预取与播放 */
    private void prepareAndPlay(String text) {
        if (cancelled) return;
        // 1) 按引号拆（引号内 < 3 字不拆）
        List<Unit> raw = new ArrayList<>();
        splitByQuote(text, 0, text.length(), raw);
        // 2) 超长单元按句末切
        List<Unit> split = new ArrayList<>();
        for (Unit u : raw) {
            if (u.text.length() > MAX_SEG) {
                List<int[]> parts = splitSpans(u.text, MAX_SEG);
                for (int[] sp : parts) {
                    Unit n = new Unit();
                    n.text = u.text.substring(sp[0], sp[1]);
                    n.start = u.start + sp[0];
                    n.dialogue = u.dialogue;
                    split.add(n);
                }
            } else {
                split.add(u);
            }
        }
        // 3) 预分类：非角色 → 合回旁白（旁白一路念到尾，不换音色）
        VoiceClassifier vc = VoiceClassifier.get(getApplicationContext());
        for (Unit u : split) {
            if (!u.dialogue) continue;
            if (cancelled) return;
            VoiceClassifier.Result r = vc == null ? null : vc.classify(paragraphAround(u.start, u.text.length()), u.text);
            if (r == null || r.conf < CONF_FALLBACK) {
                u.label = DEFAULT_VOICE_LABEL;
            } else if ("non_dialogue".equals(r.quoteClass)) {
                u.label = "非角色";
                u.narratorRead = true;
            } else {
                u.label = r.label;
            }
        }
        // 4) 合并相邻"旁白 + 非角色"单元（不超 MAX_SEG）
        List<Unit> merged = new ArrayList<>();
        Unit acc = null;
        for (Unit u : split) {
            boolean narr = !u.dialogue || u.narratorRead;
            if (narr) {
                if (acc == null) {
                    acc = new Unit();
                    acc.start = u.start;
                    acc.text = u.text;
                    acc.dialogue = false;
                    acc.narratorRead = true;
                } else if (u.start + u.text.length() - acc.start > MAX_SEG) {
                    merged.add(acc);
                    acc = new Unit();
                    acc.start = u.start;
                    acc.text = u.text;
                    acc.dialogue = false;
                    acc.narratorRead = true;
                } else {
                    acc.text = text.substring(acc.start, Math.min(u.start + u.text.length(), text.length()));
                }
            } else {
                if (acc != null) { merged.add(acc); acc = null; }
                merged.add(u);
            }
        }
        if (acc != null) merged.add(acc);
        if (cancelled) return;

        synchronized (this) {
            units = merged;
            unitCount = merged.size();
            segQueues.clear();
            segDoneFlags.clear();
            for (int i = 0; i < unitCount; i++) {
                segQueues.add(new LinkedBlockingQueue<byte[]>());
                segDoneFlags.add(new boolean[]{false});
            }
        }
        if (unitCount == 0) { main.post(stopSelfRunnable); return; }
        for (int i = 0; i < Math.min(PREFETCH, unitCount); i++) startFetcher(i);
        consumer = new Thread(new Runnable() { @Override public void run() { playLoop(); } }, "tts-play");
        consumer.start();
    }

    private final Runnable stopSelfRunnable = new Runnable() {
        @Override public void run() { stopAll(false); }
    };

    void pause() {
        if (state != S_SPEAKING && state != S_WORKING) return;
        paused = true;
        if (track != null) { try { track.pause(); } catch (Throwable ignored) {} }
        BgmPlayer.pause();
        setState(S_PAUSED);
        updateNotif();
    }

    void resume() {
        if (state != S_PAUSED) return;
        paused = false;
        if (spoken && track != null) { try { track.play(); } catch (Throwable ignored) {} }
        if (Prefs.bgmOn()) BgmPlayer.start(this);
        setState(spoken ? S_SPEAKING : S_WORKING);
        updateNotif();
    }

    void stopAll(boolean fromUser) {
        cancelled = true;
        paused = false;
        killFetchers();
        clearQueues();
        stopAudio();
        BgmPlayer.pause();
        if (consumer != null) {
            try { consumer.join(300); } catch (InterruptedException ignored) {}
            consumer = null;
        }
        setState(S_IDLE);
        stopForeground(true);
        stopSelf();
    }

    private void clearQueues() {
        for (LinkedBlockingQueue<byte[]> q : segQueues) q.clear();
    }

    private void killFetchers() {
        for (Thread t : fetchers) { try { t.interrupt(); } catch (Throwable ignored) {} }
        fetchers.clear();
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

    private void postProgress(final int off) {
        reportedOffset = off;
        final Listener l = listener;
        if (l == null) return;
        main.post(new Runnable() { @Override public void run() { l.onProgress(off); } });
    }

    private void postDone() {
        final Listener l = listener;
        if (l == null) return;
        main.post(new Runnable() { @Override public void run() { l.onAllDone(); } });
    }

    private void fail(final Throwable e) {
        if (error || cancelled) return;
        error = true;
        final String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { @Override public void run() { l.onError(m); } });
        cancelled = true;
        main.post(new Runnable() { @Override public void run() { stopAll(false); } });
    }

    // ---------------- 切分 ----------------

    /** 按句末标点/长度切成 [start,end) 段，每段尽量在句末结束且不超过 maxLen。 */
    static List<int[]> splitSpans(String text, int maxLen) {
        List<int[]> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        int n = text.length();
        int start = 0;
        while (start < n) {
            while (start < n && Character.isWhitespace(text.charAt(start))) start++;
            if (start >= n) break;
            int end = Math.min(n, start + maxLen);
            if (end < n) {
                int cut = -1;
                for (int i = end - 1; i >= start + 12; i--) {
                    char ch = text.charAt(i);
                    if ("。！？!?…；;\"".indexOf(ch) >= 0) { cut = i + 1; break; }
                }
                if (cut > start) end = cut;
            }
            int e2 = end;
            while (e2 > start && Character.isWhitespace(text.charAt(e2 - 1))) e2--;
            if (e2 > start) out.add(new int[]{start, e2});
            start = end;
        }
        // 合并相邻短段
        if (out.isEmpty()) return out;
        List<int[]> merged = new ArrayList<>();
        int[] cur = out.get(0);
        for (int i = 1; i < out.size(); i++) {
            int[] nx = out.get(i);
            if (nx[1] - cur[0] <= maxLen) cur = new int[]{cur[0], nx[1]};
            else { merged.add(cur); cur = nx; }
        }
        merged.add(cur);
        return merged;
    }

    /** 把 [from,to) 按引号拆成朗读单元：引号外→旁白；引号内→对话（不含引号符号）。
     *  引号内少于 3 个字（拟声词、单字应答等）不拆，整段按旁白念（引号保留在文本里）。 */
    static void splitByQuote(String text, int from, int to, List<Unit> out) {
        int i = from, narrStart = from;
        while (i < to) {
            if (text.charAt(i) == '\u201c') {
                int close = text.indexOf('\u201d', i + 1);
                if (close < 0 || close >= to) { i++; continue; }
                int qa = i + 1, qb = close;
                int qlen = qb - qa;
                // 太短的引号内容：不拆，跳过（继续当旁白文本的一部分）
                while (qb > qa && Character.isWhitespace(text.charAt(qa))) qa++;
                while (qb > qa && Character.isWhitespace(text.charAt(qb - 1))) qb--;
                qlen = qb - qa;
                if (qlen < 3) {
                    i = close + 1;   // 不切分，narrStart 保持不变
                    continue;
                }
                if (i > narrStart) addUnit(out, text, narrStart, i, false);
                addUnit(out, text, qa, qb, true);
                i = close + 1;
                narrStart = i;
            } else {
                i++;
            }
        }
        if (to > narrStart) addUnit(out, text, narrStart, to, false);
    }

    private static void addUnit(List<Unit> out, String text, int a, int b, boolean dialogue) {
        while (a < b && Character.isWhitespace(text.charAt(a))) a++;
        while (b > a && Character.isWhitespace(text.charAt(b - 1))) b--;
        if (b <= a) return;
        Unit u = new Unit();
        u.text = text.substring(a, b);
        u.start = a;
        u.dialogue = dialogue;
        out.add(u);
    }

    // ---------------- 取音频 ----------------

    private void startFetcher(final int seg) {
        if (seg >= unitCount) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { fetchSegment(seg); }
        }, "tts-fetch-" + seg);
        fetchers.add(t);
        t.start();
    }

    private void fetchSegment(int seg) {
        final LinkedBlockingQueue<byte[]> q = segQueues.get(seg);
        final boolean[] done = segDoneFlags.get(seg);
        try {
            Unit u = units.get(seg);
            String text = u.text;
            String voice = NARRATOR_VOICE, design = null, model = MODEL;
            String userMsg = null;
            if (u.dialogue) {
                String label = u.label == null ? DEFAULT_VOICE_LABEL : u.label;
                String preset = PRESET_VOICE.get(label);
                if (preset != null) {
                    voice = preset;
                    design = null;
                    model = MODEL;
                } else {
                    design = DESIGN_VOICE.get(label);
                    if (design == null) design = DESIGN_VOICE.get(label = "未知");
                    model = MODEL_DESIGN;
                    String ctx = contextSnippet(u.start, u.text.length());
                    userMsg = design + (ctx.isEmpty() ? "" : "。场景：" + ctx + "。请贴合这个场景的氛围与语气来演绎这句话");
                    String tag = STYLE_TAG.get(label);
                    if (tag != null) text = tag + text;
                }
            }
            fetchStream(text, model, voice, design, userMsg, q);
        } catch (Throwable e) {
            if (!cancelled) fail(e);
        } finally {
            done[0] = true;
        }
    }

    /** 该段所在整段文字（用于分类模型输入 / 场景引导） */
    private String paragraphAround(int start, int segLen) {
        String t = reportedText == null ? "" : reportedText;
        int a = Math.max(0, Math.min(start, t.length()));
        int b = Math.min(t.length(), start + segLen);
        while (a > 0 && t.charAt(a - 1) != '\n') a--;
        while (b < t.length() && t.charAt(b) != '\n') b++;
        return t.substring(a, b);
    }

    /** 场景引导文本：所在段落，去掉引文本身，截断到 120 字 */
    private String contextSnippet(int start, int segLen) {
        String p = paragraphAround(start, segLen);
        p = p.replace("\n", " ").replace("\r", " ").replace("\u3000", " ")
             .replace("\u201c", "").replace("\u201d", "").trim();
        if (p.length() > 120) p = p.substring(0, 120);
        return p;
    }

    private void fetchStream(String text, String model, String voice, String design,
                             String userMsg, LinkedBlockingQueue<byte[]> q) throws Exception {
        JSONArray msgs = new JSONArray();
        JSONObject audio = new JSONObject();
        audio.put("format", "pcm16");
        if (design != null) {
            JSONObject u = new JSONObject();
            u.put("role", "user");
            u.put("content", userMsg == null ? design : userMsg);
            msgs.put(u);
        } else {
            audio.put("voice", voice == null ? NARRATOR_VOICE : voice);
        }
        JSONObject m = new JSONObject();
        m.put("role", "assistant");
        m.put("content", text);
        msgs.put(m);

        JSONObject body = new JSONObject();
        body.put("model", model);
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
                if (pcm.length > 0) q.add(pcm);
            } catch (org.json.JSONException ignored) {
            }
        }
        br.close();
        conn.disconnect();
    }

    // ---------------- 播放 ----------------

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

            long totalFramesBefore = 0;
            int lastProgressChar = -1;

            for (int seg = 0; seg < unitCount && !cancelled; seg++) {
                if (seg + PREFETCH < unitCount) startFetcher(seg + PREFETCH);
                LinkedBlockingQueue<byte[]> q = segQueues.get(seg);
                boolean[] done = segDoneFlags.get(seg);
                Unit uu = units.get(seg);
                long unitStartFrame = totalFramesBefore;
                long segFramesWritten = 0;
                while (!cancelled) {
                    handlePause(tr);
                    if (paused) { sleepQuiet(40); continue; }
                    byte[] chunk = q.poll(60, TimeUnit.MILLISECONDS);
                    lastProgressChar = reportUnitProgress(tr, uu, unitStartFrame, segFramesWritten, lastProgressChar);
                    if (chunk == null) {
                        if (done[0]) break;
                        continue;
                    }
                    if (!spoken) {
                        spoken = true;
                        setState(S_SPEAKING);
                        updateNotif();
                    }
                    int off = 0;
                    while (off < chunk.length && !cancelled) {
                        if (paused) break;
                        int n = Math.min(4096, chunk.length - off);
                        int w = tr.write(chunk, off, n, AudioTrack.WRITE_BLOCKING);
                        if (w <= 0) { sleepQuiet(15); continue; }
                        off += w;
                        segFramesWritten += w / 2;
                    }
                    lastProgressChar = reportUnitProgress(tr, uu, unitStartFrame, segFramesWritten, lastProgressChar);
                }
                totalFramesBefore += segFramesWritten;
                // 单元读完后，确保把该单元末尾偏移报出去
                int endOff = uu.start + uu.text.length();
                if (endOff != lastProgressChar) { postProgress(endOff); lastProgressChar = endOff; }
            }

            if (!cancelled) {
                long deadline = System.currentTimeMillis() + 15000;
                while (!cancelled && track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING
                        && System.currentTimeMillis() < deadline) {
                    sleepQuiet(40);
                    if (track != null && track.getPlaybackHeadPosition() >= totalFramesBefore) break;
                }
            }
            try { if (track != null) { track.stop(); track.release(); } } catch (Throwable ignored) {}
            track = null;
            if (!cancelled) {
                if (reportedText != null) postProgress(reportedText.length());
                setState(S_IDLE);
                postDone();
                stopForeground(true);
                stopSelf();
            }
        } catch (Throwable e) {
            if (!cancelled) fail(e);
        }
    }

    /** 按"播放头"在单元内的真实播放比例回报字符偏移（不是写入量），读完最后一个字才到末尾 */
    private int reportUnitProgress(AudioTrack tr, Unit uu, long unitStartFrame, long framesWritten, int last) {
        if (tr == null || framesWritten <= 0) return last;
        long head = tr.getPlaybackHeadPosition();
        if (head <= unitStartFrame) return last;
        float frac = Math.min(1f, (head - unitStartFrame) / (float) framesWritten);
        int off = uu.start + (int) (frac * uu.text.length());
        if (off > last) {
            postProgress(off);
            return off;
        }
        return last;
    }

    private void handlePause(AudioTrack tr) {
        if (paused) {
            if (tr.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                try { tr.pause(); } catch (Throwable ignored) {}
            }
        } else if (state == S_PAUSED) {
            if (spoken) {
                try { tr.play(); } catch (Throwable ignored) {}
                setState(S_SPEAKING);
            } else setState(S_WORKING);
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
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
