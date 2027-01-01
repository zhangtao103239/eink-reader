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
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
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
    static final String EXTRA_PATH = "path";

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
    private static final int SR = 24000;
    private static final int MAX_SEG = 100;      // 单个朗读单元最长字数
    private static final int PREFETCH = 3;       // 同时预取的单元数

    // 音色表（全部走预置音色，不用 voicedesign）：
    //   旁白                 → 白桦（男声，讲故事）
    //   女性（含幼儿女性）   → 冰糖（茉莉已雪藏）
    //   其余男性 / 未知       → 苏打
    private static final Map<String, String> PRESET_VOICE = new HashMap<>();
    static {
        PRESET_VOICE.put("冰糖", "冰糖");
        PRESET_VOICE.put("茉莉", "冰糖");
        PRESET_VOICE.put("苏打", "苏打");
        PRESET_VOICE.put("女性", "冰糖");
        PRESET_VOICE.put("青年男性", "苏打");
        PRESET_VOICE.put("老年男性", "苏打");
        PRESET_VOICE.put("幼儿男性", "苏打");
        PRESET_VOICE.put("未知", "苏打");
        PRESET_VOICE.put("青年女性", "冰糖");
        PRESET_VOICE.put("老年女性", "冰糖");
        PRESET_VOICE.put("幼儿女性", "冰糖");
    }
    /** 旁白固定预置音色「白桦」（男声） */
    private static final String NARRATOR_VOICE = "白桦";
    /** 默认兑底标签：未知 → 苏打 */
    private static final String DEFAULT_VOICE_LABEL = "未知";
    /** 音色置信度低于此值时改用性别辅助头兜底 */
    private static final float CONF_FALLBACK = 0.70f;
    /** 性别头判为 female 且置信度不低于此值时，兜底用冰糖 */
    private static final float GENDER_FALLBACK = 0.60f;
    /** qc 头判定为 non_dialogue 且置信度不低于此值时，合回旁白 */
    private static final float QC_NON_DIALOGUE_THRESHOLD = 0.50f;

    private static TtsService instance;
    private static Listener listener;
    static String reportedText;
    static int reportedBase;
    static String reportedPath;
    private static int reportedOffset = -1;

    private final Handler main = new Handler(Looper.getMainLooper());

    /** 朗读单元：旁白 或 引号内对话 */
    static final class Unit {
        String text;
        int start;         // 提交文本内的起始字符偏移
        boolean dialogue;  // true=引号内对话（按分类选预置音色），false=旁白（固定白桦）
        String label;      // 预分类结果
        boolean narratorRead; // 分类为"非角色"→ 不换音色，合回旁白
        boolean heading;   // 章节标题行：独立成一个朗读单元（不和正文合并）
        String styleTag;   // Qwen 表演标签（如 "(愤怒 语速偏快)"），拼在 TTS 正文前
        int gapAfterMs;    // 本单元播完后的静音间隔（段落 320ms / 标题 450ms / 章末 300ms）
    }

    /** 每次 start / stop / 销毁都递增：旧会话的预取、播放线程据此自行退出，避免误伤新会话 */
    private volatile int session = 0;

    private volatile boolean cancelled = true;
    private volatile boolean paused, spoken, error;
    private volatile int state = S_IDLE;
    private volatile Thread consumer;
    private final List<Thread> fetchers = Collections.synchronizedList(new ArrayList<Thread>());
    private final List<HttpURLConnection> activeConns = Collections.synchronizedList(new ArrayList<HttpURLConnection>());
    private volatile List<Unit> units = new ArrayList<>();
    private volatile int unitCount = 0;
    private final ArrayList<LinkedBlockingQueue<byte[]>> segQueues = new ArrayList<>();
    private final ArrayList<boolean[]> segDoneFlags = new ArrayList<>();
    private AudioTrack track;
    private String apiKey;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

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
        if (intent == null) {
            // 进程被系统回收后由 START_STICKY 重启：恢复上次听书
            restoreAfterKill(startId);
            return START_STICKY;
        }
        String a = intent.getAction();
        if (ACTION_PAUSE.equals(a)) pause();
        else if (ACTION_RESUME.equals(a)) resume();
        else if (ACTION_STOP.equals(a)) stopAll(true);
        else if (ACTION_START.equals(a) && intent.hasExtra(EXTRA_TEXT)) {
            reportedPath = intent.getStringExtra(EXTRA_PATH);
            start(intent.getStringExtra(EXTRA_TEXT), intent.getIntExtra(EXTRA_BASE, 0), startId);
        }
        return START_STICKY;
    }

    /** 进程被杀后重启：按账本存的书籍路径 + 进度，重新读取本章剩余文本继续朗读 */
    private void restoreAfterKill(final int startId) {
        final String p = Prefs.ttsResumePath();
        if (!Prefs.ttsActive() || p == null || p.isEmpty()) {
            stopSelf();
            return;
        }
        reportedPath = p;
        final int off = Math.max(0, Prefs.ttsResumeOffset());
        setState(S_WORKING);
        startForegroundSafely();
        acquireLocks();
        final int gen = ++session;
        cancelled = false;
        paused = false;
        spoken = false;
        error = false;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    File f = new File(p);
                    if (!f.isFile()) { stopIfCurrent(gen); return; }
                    final String t;
                    final List<ChapterSplitter.Chapter> chs;
                    if (p.toLowerCase(java.util.Locale.ROOT).endsWith(".epub")) {
                        EpubLoader.Content c = EpubLoader.load(f);
                        t = c.text;
                        chs = c.chapters;
                    } else {
                        t = TextLoader.load(f);
                        chs = ChapterSplitter.split(t);
                    }
                    if (!alive(gen) || chs.isEmpty()) { stopIfCurrent(gen); return; }
                    int ci = chapterIndexFor(chs, t.length(), off);
                    ChapterSplitter.Chapter ch = chs.get(ci);
                    int base = Math.max(ch.start, Math.min(off, ch.end));
                    // 从所在句子的句首开始，不从半句读起
                    base = nextSentenceStart(t, base, ch.end);
                    if (base >= ch.end) {
                        // 本章已读完 → 从下一章开头继续
                        if (ci + 1 < chs.size()) {
                            ch = chs.get(ci + 1);
                            base = ch.start;
                        } else { stopIfCurrent(gen); return; }
                    }
                    String rest = t.substring(base, ch.end);
                    start(rest, base, p, startId);
                } catch (Throwable e) {
                    stopIfCurrent(gen);
                }
            }
        }, "tts-restore").start();
    }

    private void stopIfCurrent(int gen) {
        if (gen == session) {
            Prefs.setTtsActive(false);
            stopAll(false);
        }
    }

    private void startForegroundSafely() {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, buildNotif(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, buildNotif());
        }
        updateNotif();
    }

    /** 找到 <= off 的最后一章 */
    private static int chapterIndexFor(List<ChapterSplitter.Chapter> chs, int total, int off) {
        int lo = 0, hi = chs.size() - 1, ans = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (chs.get(mid).start <= off) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }

    /** 向下对齐到句首：若在中句，跳到下一个句末标点之后；跳过空白 */
    private static int nextSentenceStart(String t, int from, int end) {
        int i = Math.max(0, Math.min(from, t.length()));
        while (i < end && Character.isWhitespace(t.charAt(i))) i++;
        if (i <= 0) return i;
        char prev = t.charAt(i - 1);
        boolean atBoundary = prev == '\n' || "。！？!?…”.\"".indexOf(prev) >= 0 || Character.isWhitespace(prev);
        if (atBoundary) return i;
        // 中句：找到下一个句末标点
        for (int k = i; k < end && k < i + 120; k++) {
            char ch = t.charAt(k);
            if ("。！？!?…".indexOf(ch) >= 0 || ch == '\n') {
                int j = k + 1;
                while (j < end && (t.charAt(j) == '”' || t.charAt(j) == '"' || Character.isWhitespace(t.charAt(j)))) j++;
                return j;
            }
        }
        return i;
    }

    @Override public void onDestroy() {
        cancelled = true;
        session++;
        closeConns();
        stopAudio();
        BgmPlayer.pause();
        releaseLocks();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private boolean alive(int gen) { return gen == session && !cancelled; }

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "einkreader:tts");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable ignored) {
        }
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "einkreader:tts");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable ignored) {
        }
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
    }

    // ---------------- 对外操作 ----------------

    private void start(final String text, final int baseOffset, final int startId) {
        start(text, baseOffset, reportedPath, startId);
    }

    /**
     * @param path 书籍路径（用于通知栏点开回到当前书；可为 null）
     */
    private void start(final String text, final int baseOffset, final String path, final int startId) {
        final int gen = ++session;
        reportedText = text;
        reportedBase = baseOffset;
        reportedPath = path;
        reportedOffset = 0;
        lastPersistOffset = -1;
        closeConns();
        killFetchers();
        Thread old = consumer;
        consumer = null;
        if (old != null) {
            try { old.join(400); } catch (InterruptedException ignored) {}
        }
        stopAudio();
        apiKey = Prefs.ttsKey();
        cancelled = false;
        error = false;
        paused = false;
        spoken = false;

        setState(S_WORKING);
        Prefs.setTtsActive(true);
        startForegroundSafely();
        acquireLocks();
        if (Prefs.bgmOn()) BgmPlayer.start(this);

        // 切分 + 预分类都在后台线程做（避免阻塞主线程）
        new Thread(new Runnable() {
            @Override public void run() { prepareAndPlay(text, gen, startId); }
        }, "tts-prepare").start();
    }

    /** 后台线程：按行切分（标题行独立单元）→ 按引号拆 → 整章批量分类 → 合并旁白 → 算段落静音 → 起预取与播放 */
    private void prepareAndPlay(final String text, final int gen, final int startId) {
        if (!alive(gen)) return;
        VoiceClassifier vc = VoiceClassifier.get(getApplicationContext());
        QwenJointClassifier qwen = Prefs.qwenVoice() ? QwenJointClassifier.get(getApplicationContext()) : null;
        List<List<Unit>> lineUnits = new ArrayList<>();
        int n = text.length();
        int pos = 0;
        while (pos <= n) {
            if (!alive(gen)) return;
            int nl = text.indexOf('\n', pos);
            int le = nl < 0 || nl > n ? n : nl;
            if (le > pos) {
                String line = text.substring(pos, le);
                if (!line.trim().isEmpty()) {
                    if (ChapterSplitter.isHeading(line)) {
                        // 章节标题行：独立成一个朗读单元（不和正文合并，单独一次 TTS 请求）
                        Unit h = makeUnit(text, pos, le, false);
                        if (h != null) { h.heading = true; List<Unit> one = new ArrayList<>(); one.add(h); lineUnits.add(one); }
                    } else {
                        lineUnits.add(splitRaw(text, pos, le));
                    }
                }
            }
            if (nl < 0) break;
            pos = nl + 1;
        }
        if (!alive(gen)) return;

        // 整章批量分类（Qwen 一次 forward 出音色 + 表演；不可用时回退 MiniRBT 逐条）
        if (qwen != null) {
            classifyQwenBatch(text, lineUnits, qwen, gen);
        } else {
            for (List<Unit> line : lineUnits) {
                for (Unit u : line) {
                    if (!u.dialogue) continue;
                    if (!alive(gen)) return;
                    VoiceClassifier.Result r = vc == null ? null : vc.classify(paragraphAround(u.start, u.text.length()), u.text);
                    if (r != null) applyVoiceResult(u, r.label, r.conf, r.quoteClass, r.qcConf, r.gender, r.genderConf);
                }
            }
        }
        if (!alive(gen)) return;

        List<Unit> merged = new ArrayList<>();
        for (List<Unit> line : lineUnits) merged.addAll(mergeLine(text, line));
        if (merged.isEmpty()) { main.post(stopSelfRunnable); return; }

        // 单元间隔：标题后 450ms；换行（新段落）后 320ms；章末 300ms
        for (int i = 0; i < merged.size(); i++) {
            Unit u = merged.get(i);
            if (u.heading) { u.gapAfterMs = 450; continue; }
            if (i == merged.size() - 1) { u.gapAfterMs = 300; continue; }
            int uEnd = u.start + u.text.length();
            int nextStart = merged.get(i + 1).start;
            if (nextStart > uEnd) {
                String between = text.substring(Math.min(uEnd, n), Math.min(nextStart, n));
                if (between.indexOf('\n') >= 0) u.gapAfterMs = 320;
            }
        }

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
        startFetcherPool(gen);
        Thread t = new Thread(new Runnable() { @Override public void run() { playLoop(gen); } }, "tts-play");
        consumer = t;
        t.start();
    }

    /** 整章批量分类：音色输入与表演输入分别批量送入 Qwen（一次 forward 出 7 头） */
    private void classifyQwenBatch(final String text, List<List<Unit>> lineUnits,
                                   QwenJointClassifier qwen, final int gen) {
        List<String> voiceTexts = new ArrayList<>();
        List<Unit> voiceUnits = new ArrayList<>();
        List<String> styleTexts = new ArrayList<>();
        List<Unit> styleUnits = new ArrayList<>();
        for (List<Unit> line : lineUnits) {
            for (Unit u : line) {
                if (u.dialogue) {
                    voiceTexts.add(QwenJointClassifier.buildVoiceInput(widePara(text, u), u.text));
                    voiceUnits.add(u);
                }
                styleTexts.add(QwenJointClassifier.buildStyleInput(u.dialogue,
                        styleBefore(text, u), u.text, styleAfter(text, u)));
                styleUnits.add(u);
            }
        }
        final int BATCH = 4;
        for (int i = 0; i < voiceTexts.size(); i += BATCH) {
            if (!alive(gen)) return;
            int to = Math.min(voiceTexts.size(), i + BATCH);
            java.util.List<QwenJointClassifier.Result> rs;
            try { rs = qwen.runBatch(voiceTexts.subList(i, to)); }
            catch (Throwable t) { rs = null; }
            if (rs == null) continue;
            for (int k = 0; k < rs.size(); k++) {
                QwenJointClassifier.Result qr = rs.get(k);
                if (qr == null || i + k >= voiceUnits.size()) continue;
                applyVoiceResult(voiceUnits.get(i + k), qr.label, qr.conf, qr.quoteClass,
                        qr.qcConf, qr.gender, qr.genderConf);
            }
        }
        for (int i = 0; i < styleTexts.size(); i += BATCH) {
            if (!alive(gen)) return;
            int to = Math.min(styleTexts.size(), i + BATCH);
            java.util.List<QwenJointClassifier.Result> rs;
            try { rs = qwen.runBatch(styleTexts.subList(i, to)); }
            catch (Throwable t) { rs = null; }
            if (rs == null) continue;
            for (int k = 0; k < rs.size(); k++) {
                QwenJointClassifier.Result qr = rs.get(k);
                if (qr == null || i + k >= styleUnits.size()) continue;
                styleUnits.get(i + k).styleTag = renderStyleTag(qr);
            }
        }
    }

    /** 单行切分（纯切分，不分类）：按引号拆旁白/对话（<3 字不拆）→ 超长按句末切 */
    private List<Unit> splitRaw(String text, int from, int to) {
        List<Unit> raw = new ArrayList<>();
        splitByQuote(text, from, to, raw);
        List<Unit> split = new ArrayList<>();
        for (Unit u : raw) {
            if (u.text.length() > MAX_SEG) {
                for (int[] sp : splitSpans(u.text, MAX_SEG)) {
                    String segText = u.text.substring(sp[0], sp[1]);
                    if (!hasSpeakable(segText)) continue;   // 跳过纯标点/省略号段
                    Unit nu = new Unit();
                    nu.text = segText;
                    nu.start = u.start + sp[0];
                    nu.dialogue = u.dialogue;
                    split.add(nu);
                }
            } else if (hasSpeakable(u.text)) {
                split.add(u);
            }
        }
        return split;
    }

    /** 行内合并：相邻旁白（或非角色）按 MAX_SEG 与表演标签合并成一个朗读单元 */
    private List<Unit> mergeLine(String text, List<Unit> split) {
        List<Unit> out = new ArrayList<>();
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
                    acc.styleTag = u.styleTag;
                } else if (u.start + u.text.length() - acc.start > MAX_SEG
                        || !sameStyleTag(acc.styleTag, u.styleTag)) {
                    out.add(acc);
                    acc = new Unit();
                    acc.start = u.start;
                    acc.text = u.text;
                    acc.dialogue = false;
                    acc.narratorRead = true;
                    acc.styleTag = u.styleTag;
                } else {
                    acc.text = text.substring(acc.start, Math.min(u.start + u.text.length(), text.length()));
                }
            } else {
                if (acc != null) { out.add(acc); acc = null; }
                out.add(u);
            }
        }
        if (acc != null) out.add(acc);
        return out;
    }

    /** 音色决策（与桌面端一致）：qc 门控 + 置信度阈值 + 性别兜底 */
    private static void applyVoiceResult(Unit u, String label, float conf, String quoteClass, float qcConf,
                                         String gender, float genderConf) {
        if ("non_dialogue".equals(quoteClass) && qcConf >= QC_NON_DIALOGUE_THRESHOLD) {
            u.narratorRead = true;   // 非角色不换音色，合回旁白
        } else if ("uncertain".equals(quoteClass)) {
            u.label = null;   // uncertain → 苏打
        } else if (conf >= CONF_FALLBACK) {
            u.label = label;
        } else if ("female".equals(gender) && genderConf >= GENDER_FALLBACK) {
            u.label = "冰糖";   // 音色头低置信，用性别头兜底
        } else {
            u.label = null;   // 低置信 → 苏打
        }
    }

    private static boolean sameStyleTag(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** Qwen 音色模型的宽上下文：目标段前后各扩到约 450 字，对齐到行边界 */
    private static String widePara(String text, Unit u) {
        int len = text.length();
        int a = Math.max(0, Math.min(u.start, len) - 230);
        int b = Math.min(len, u.start + u.text.length() + 230);
        while (a > 0 && text.charAt(a - 1) != '\n') a--;
        while (b < len && text.charAt(b) != '\n') b++;
        return text.substring(a, b);
    }

    /** 表演模型用的前后上下文（宽上下文训练：单侧约 255 字，换行归一成空格） */
    private static final int STYLE_CTX_CHARS = 255;

    private static String styleBefore(String text, Unit u) {
        int start = Math.max(0, Math.min(u.start, text.length()));
        int a = Math.max(0, start - STYLE_CTX_CHARS);
        return normalizeCtx(text.substring(a, start));
    }

    private static String styleAfter(String text, Unit u) {
        int end = Math.min(text.length(), u.start + u.text.length());
        int b = Math.min(text.length(), end + STYLE_CTX_CHARS);
        return normalizeCtx(text.substring(end, b));
    }

    private static String normalizeCtx(String s) {
        if (s == null) return "";
        return s.replace('\r', ' ').replace('\n', ' ').replace('\u3000', ' ').trim();
    }

    /** Qwen 表演模型结果 -> MiMo 行内标签（与桌面端一致） */
    private static String renderStyleTag(QwenJointClassifier.Result sr) {
        if (sr == null) return "";
        java.util.List<String> tags = new ArrayList<>();
        if (sr.emotionConf >= 0.25f && sr.emotion != null && !sr.emotion.isEmpty()) tags.add(sr.emotion);
        if (sr.paceConf >= 0.40f) {
            if ("慢".equals(sr.pace)) tags.add("语速缓慢");
            else if ("快".equals(sr.pace)) tags.add("语速偏快");
        }
        if (sr.intensityConf >= 0.50f) {
            if ("强".equals(sr.intensity)) tags.add("提高音量");
            else if ("弱".equals(sr.intensity)) tags.add("轻声");
        }
        if (tags.isEmpty()) return "";
        return "(" + String.join(" ", tags) + ")";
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
        session++;
        cancelled = true;
        Prefs.setTtsActive(false);
        paused = false;
        closeConns();
        killFetchers();
        stopAudio();
        BgmPlayer.pause();
        releaseLocks();
        setState(S_IDLE);
        stopForeground(true);
        stopSelf();
    }

    private void clearQueues() {
        for (LinkedBlockingQueue<byte[]> q : segQueues) q.clear();
    }

    private void killFetchers() {
        synchronized (fetchers) {
            for (Thread t : fetchers) { try { t.interrupt(); } catch (Throwable ignored) {} }
            fetchers.clear();
        }
    }

    private void addConn(HttpURLConnection c) {
        synchronized (activeConns) { activeConns.add(c); }
    }

    /** 断开所有进行中的 TTS HTTP 请求：让阻塞中的 readLine() 立即返回，预取线程能及时退出 */
    private void closeConns() {
        synchronized (activeConns) {
            for (HttpURLConnection c : activeConns) {
                try { c.disconnect(); } catch (Throwable ignored) {}
            }
            activeConns.clear();
        }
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

    private int lastPersistOffset = -1;

    private void postProgress(final int off) {
        reportedOffset = off;
        // 账本：进程被杀后从进度恢复（每 40 字落一次盘，避免频繁写）
        if (Math.abs(off - lastPersistOffset) >= 40) {
            lastPersistOffset = off;
            Prefs.setTtsResume(reportedBase + off);
        }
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
        session++;
        main.post(new Runnable() { @Override public void run() {
            Prefs.setTtsActive(false);
            stopAll(false);
        } });
        // 通知界面的错误回调由 main.post 投递，先发 onError 再清理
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
        Unit u = makeUnit(text, a, b, dialogue);
        if (u != null) out.add(u);
    }

    private static Unit makeUnit(String text, int a, int b, boolean dialogue) {
        while (a < b && Character.isWhitespace(text.charAt(a))) a++;
        while (b > a && Character.isWhitespace(text.charAt(b - 1))) b--;
        if (b <= a) return null;
        String s = text.substring(a, b);
        if (!hasSpeakable(s)) return null;   // 纯标点/省略号/符号段不朗读
        Unit u = new Unit();
        u.text = s;
        u.start = a;
        u.dialogue = dialogue;
        return u;
    }

    // ---------------- 取音频 ----------------

    /** 并发上限 2 的持久预取池：播放到第 seg 段时取第 seg+2 段 */
    private void startFetcherPool(final int gen) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                int next = 0;
                while (alive(gen) && next < unitCount) {
                    // 最多同时 2 个请求在飞
                    int active = 0;
                    synchronized (fetchers) {
                        for (int i = fetchers.size() - 1; i >= 0; i--) {
                            Thread th = fetchers.get(i);
                            if (!th.isAlive()) fetchers.remove(i);
                            else active++;
                        }
                    }
                    if (active >= 2) { sleepQuiet(30); continue; }
                    startFetcher(next, gen);
                    next++;
                }
            }
        }, "tts-fetch-pool");
        t.setDaemon(true);
        t.start();
    }

    private void startFetcher(final int seg, final int gen) {
        if (seg >= unitCount) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { fetchSegment(seg, gen); }
        }, "tts-fetch-" + seg);
        fetchers.add(t);
        t.start();
    }

    private void fetchSegment(int seg, int gen) {
        final LinkedBlockingQueue<byte[]> q = segQueues.get(seg);
        final boolean[] done = segDoneFlags.get(seg);
        try {
            if (!alive(gen)) return;
            try {
                fetchOnce(seg, gen, q);
            } catch (Throwable first) {
                // 偶发网络抖动/限流：重试一次再报错，避免一次抖动就中断整本听书
                if (!alive(gen)) return;
                q.clear();   // 丢掉半截音频，重试从头取，避免重复/截断
                sleepQuiet(800);
                if (!alive(gen)) return;
                fetchOnce(seg, gen, q);
            }
        } catch (Throwable e) {
            if (alive(gen)) fail(e);
        } finally {
            done[0] = true;
        }
    }

    /** 文本是否含有可朗读的字符（中英文/数字）；纯标点、省略号、破折号等返回 false */
    static boolean hasSpeakable(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) return true;
        }
        return false;
    }

    /** 旁白朗读时去掉双引号（TTS 对引号会插入奇怪间隔）；对话单元保留原样 */
    static String speakText(Unit u) {
        if (u == null) return "";
        if (u.dialogue) return u.text;
        String s = u.text.replace("\u201c", "").replace("\u201d", "");
        return s.trim().isEmpty() ? u.text : s;
    }

    private void fetchOnce(int seg, int gen, LinkedBlockingQueue<byte[]> q) throws Exception {
        Unit u = units.get(seg);
        String voice = NARRATOR_VOICE;
        if (u.dialogue) {
            String label = u.label == null ? DEFAULT_VOICE_LABEL : u.label;
            voice = PRESET_VOICE.get(label);
            if (voice == null) voice = PRESET_VOICE.get(DEFAULT_VOICE_LABEL);
        }
        String content = speakText(u);
        if (u.styleTag != null && !u.styleTag.isEmpty()) content = u.styleTag + content;
        fetchStream(content, MODEL, voice, q, gen);
    }

    /** 该段所在整段文字（用于分类模型输入） */
    private String paragraphAround(int start, int segLen) {
        String t = reportedText == null ? "" : reportedText;
        int a = Math.max(0, Math.min(start, t.length()));
        int b = Math.min(t.length(), start + segLen);
        while (a > 0 && t.charAt(a - 1) != '\n') a--;
        while (b < t.length() && t.charAt(b) != '\n') b++;
        return t.substring(a, b);
    }

    private void fetchStream(String text, String model, String voice,
                             LinkedBlockingQueue<byte[]> q, int gen) throws Exception {
        JSONArray msgs = new JSONArray();
        JSONObject audio = new JSONObject();
        audio.put("format", "pcm16");
        audio.put("voice", voice == null ? NARRATOR_VOICE : voice);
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
        addConn(conn);
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(120000);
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
                throw new IllegalStateException("HTTP " + code + (msg.isEmpty() ? "" : ": " + msg.substring(0, Math.min(200, msg.length()))));
            }

            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            String line;
            boolean gotAudio = false;
            try {
                while ((line = br.readLine()) != null && alive(gen)) {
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
                        if (pcm.length > 0) { q.add(pcm); gotAudio = true; }
                    } catch (org.json.JSONException ignored) {
                    }
                }
            } catch (java.io.IOException io) {
                // 读到一半连接被服务器重置：已拿到音频就当作本段结束，交给下一段；没拿到则抛出让外层重试
                if (alive(gen) && !gotAudio) throw io;
            }
            try { br.close(); } catch (Throwable ignored) {}
        } finally {
            synchronized (activeConns) { activeConns.remove(conn); }
            conn.disconnect();
        }
    }

    // ---------------- 播放 ----------------

    private void playLoop(final int gen) {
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
            byte[] silence = new byte[SR * 2];   // 1 秒 16bit 单声道静音

            for (int seg = 0; seg < unitCount && alive(gen); seg++) {
                LinkedBlockingQueue<byte[]> q = segQueues.get(seg);
                boolean[] done = segDoneFlags.get(seg);
                Unit uu = units.get(seg);
                long unitStartFrame = totalFramesBefore;
                long segFramesWritten = 0;
                while (alive(gen)) {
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
                    while (off < chunk.length && alive(gen)) {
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
                // 单元之间的停顿：章节标题后 / 换段落后 / 章末
                int gapMs = uu.gapAfterMs;
                if (gapMs > 0 && alive(gen)) {
                    int gapBytes = Math.min(silence.length, gapMs * SR * 2 / 1000);
                    int go = 0;
                    while (go < gapBytes && alive(gen)) {
                        handlePause(tr);
                        if (paused) { sleepQuiet(20); continue; }
                        int w = tr.write(silence, go, Math.min(4096, gapBytes - go), AudioTrack.WRITE_BLOCKING);
                        if (w > 0) { go += w; segFramesWritten += w / 2; }
                        else sleepQuiet(10);
                    }
                    totalFramesBefore += gapBytes / 2;
                }
            }

            if (alive(gen)) {
                long deadline = System.currentTimeMillis() + 15000;
                while (alive(gen) && tr.getPlayState() == AudioTrack.PLAYSTATE_PLAYING
                        && System.currentTimeMillis() < deadline) {
                    sleepQuiet(40);
                    if (tr.getPlaybackHeadPosition() >= totalFramesBefore) break;
                }
            }
            try { tr.stop(); tr.release(); } catch (Throwable ignored) {}
            if (track == tr) track = null;
            if (alive(gen)) {
                if (reportedText != null) postProgress(reportedText.length());
                setState(S_IDLE);
                Prefs.setTtsActive(false);
                postDone();
                stopForeground(true);
                releaseLocks();
                stopSelf();
            }
        } catch (Throwable e) {
            if (alive(gen)) fail(e);
        } finally {
            AudioTrack local = track;
            if (local != null && !alive(gen)) {
                try { local.stop(); local.release(); } catch (Throwable ignored) {}
                if (track == local) track = null;
            }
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
        if (reportedPath != null && !reportedPath.isEmpty()) open.putExtra("path", reportedPath);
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
