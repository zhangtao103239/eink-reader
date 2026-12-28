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
    private static final String MODEL_DESIGN = "mimo-v2.5-tts-voicedesign";
    private static final int SR = 24000;
    private static final int MAX_SEG = 100;      // 单个朗读单元最长字数
    private static final int PREFETCH = 3;       // 同时预取的单元数

    // 音色表：
    // - 旁白：固定预置音色「冰糖」（全局统一）
    // - 每个对话类别：优先用预置音色保证彼此"明显不同"，预置没有的类别用 voicedesign 文字定义
    private static final Map<String, String> PRESET_VOICE = new HashMap<>();
    private static final Map<String, String> ROLE_DESC = new HashMap<>();
    private static final Map<String, String> DESIGN_VOICE = new HashMap<>();
    private static final Map<String, String> STYLE_TAG = new HashMap<>();
    static {
        PRESET_VOICE.put("青年男性", "苏打");
        PRESET_VOICE.put("青年女性", "茉莉");
        PRESET_VOICE.put("老年男性", "白桦");
        // 模型没识别出来（低置信度 / 无法判定）→ 兜底男性预置音色，与旁白「冰糖」(女) 有明显性别差
        PRESET_VOICE.put("未知", "苏打");

        ROLE_DESC.put("青年男性", "二十五岁左右的年轻男性，声音清爽干净、略带厚度");
        ROLE_DESC.put("青年女性", "二十岁出头的年轻女性，声音清亮柔和");
        ROLE_DESC.put("老年男性", "六十多岁的老者，嗓音低沉沙哑、略带沧桑");
        ROLE_DESC.put("老年女性", "六十多岁的老太太，声音温和慈祥略带沙哑");
        ROLE_DESC.put("幼儿女性", "六七岁小女孩，声音稚嫩清脆");
        ROLE_DESC.put("幼儿男性", "六七岁小男孩，声音稚嫩清脆活泼");
        ROLE_DESC.put("非角色", "绘声绘色的讲述者");
        ROLE_DESC.put("未知", "声音自然的成年角色");

        DESIGN_VOICE.put("老年女性", "六十多岁的老太太，声音温和慈祥略带沙哑，语速偏慢，有岁月感");
        DESIGN_VOICE.put("幼儿女性", "六七岁小女孩，声音稚嫩清脆，语速稍快，带点奶音");
        DESIGN_VOICE.put("幼儿男性", "六七岁小男孩，声音稚嫩清脆，语速稍快，活泼");
        DESIGN_VOICE.put("非角色", "绘声绘色的讲述者，语速中等，语气略带起伏，像在讲一个故事");

        STYLE_TAG.put("老年女性", "苍老");
        STYLE_TAG.put("幼儿女性", "稚嫩");
        STYLE_TAG.put("幼儿男性", "稚嫩 正太音");
        STYLE_TAG.put("非角色", "活泼");
    }
    private static final String NARRATOR_VOICE = "冰糖";
    private static final String DEFAULT_VOICE_LABEL = "未知";
    /** 置信度低于此值按「未识别」处理（兜底男声），避免低置信结果听起来像旁白 */
    private static final float CONF_FALLBACK = 0.35f;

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
        boolean dialogue;  // true=引号内对话（分类+voicedesign），false=旁白（固定冰糖）
        String label;      // 预分类结果
        boolean narratorRead; // 分类为"非角色"→ 不换音色，合回旁白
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

    /** 后台线程：切分 → 分类（判定非角色/短引号）→ 合并旁白 → 起预取与播放 */
    private void prepareAndPlay(final String text, final int gen, final int startId) {
        if (!alive(gen)) return;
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
            if (!alive(gen)) return;
            VoiceClassifier.Result r = vc == null ? null : vc.classify(paragraphAround(u.start, u.text.length()), u.text);
            if (r == null || r.conf < CONF_FALLBACK) {
                u.label = null;   // null = 未识别，fetch 时兜底男声预置音色
            } else if ("non_dialogue".equals(r.quoteClass)) {
                u.narratorRead = true;   // 非角色不换音色，合回旁白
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
        if (!alive(gen)) return;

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
        startFetcherPool(gen);
        Thread t = new Thread(new Runnable() { @Override public void run() { playLoop(gen); } }, "tts-play");
        consumer = t;
        t.start();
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

    private void fetchOnce(int seg, int gen, LinkedBlockingQueue<byte[]> q) throws Exception {
        {
            Unit u = units.get(seg);
            String text = u.text;
            String voice = NARRATOR_VOICE, design = null, model = MODEL;
            String userMsg = null;
            String tag = null;
            if (u.dialogue) {
                String label = u.label;
                if (label == null) {
                    // 低置信度/无法判定：兜底预置男声，不动用 voicedesign
                    voice = PRESET_VOICE.get(DEFAULT_VOICE_LABEL);
                    userMsg = buildDialogueDirection(null, null, u.start, u.text.length());
                } else {
                    String preset = PRESET_VOICE.get(label);
                    if (preset != null) {
                        // 预置音色也能接受 user 指令控语气（官方文档：语音风格指令放 user 消息）
                        voice = preset;
                        userMsg = buildDialogueDirection(label, null, u.start, u.text.length());
                    } else {
                        design = DESIGN_VOICE.get(label);
                        model = MODEL_DESIGN;
                        userMsg = buildDialogueDirection(label, design, u.start, u.text.length());
                        tag = STYLE_TAG.get(label);
                    }
                }
            }
            fetchStream(text, model, voice, design, userMsg, tag, q, gen);
        }
    }

    /**
     * 构造对话的导演式指令（user 消息）：
     *   1) 音色设计（仅 voicedesign 模型需要，须放在最前面）
     *   2) 【角色】固定人设（同一类别永远同一句，避免同一角色每句话音色飘）
     *   3) 【场景】所在段落（去掉引文），让模型知道此刻发生了什么、和谁说话
     *   4) 【指导】表演要求（由场景/标点粗推情绪语气）
     * 之前只有 voicedesign 的类别才带 user 指令，预置音色（青年男/女、老年男、未知）
     * 直接裸文本送给模型，没有场景也没有情绪提示；而旁白是长文本 + 完整标点，
     * 模型能自己读出感情，所以对话听起来比旁白干。现在对话单元统一带场景 + 指导。
     */
    private String buildDialogueDirection(String label, String design, int start, int segLen) {
        String role = label == null ? null : ROLE_DESC.get(label);
        String scene = contextSnippet(start, segLen);
        StringBuilder sb = new StringBuilder();
        if (design != null && !design.isEmpty()) {
            sb.append(design).append("。");
        }
        if (role != null && !role.isEmpty()) {
            sb.append("【角色】").append(role).append("，声音身份固定不变。");
        }
        if (!scene.isEmpty()) {
            sb.append("【场景】").append(scene).append("。");
        }
        sb.append("【指导】这是角色说出口的一句台词，要像真人说话一样自然：")
          .append(moodHint(scene))
          .append("；不要平铺直叙地念，不要播音腔，该有起伏、轻重、停顿和尾音。");
        return sb.toString();
    }

    /** 根据场景文字粗推一个表演提示（语气/情绪），只作为导演指令的引导，不改变音色 */
    private static String moodHint(String scene) {
        if (scene == null) scene = "";
        boolean hasSad = scene.contains("泪") || scene.contains("哭") || scene.contains("悲") || scene.contains("颤")
                || scene.contains("伤") || scene.contains("哽咽");
        boolean hasSoft = scene.contains("笑") || scene.contains("柔") || scene.contains("轻声") || scene.contains("低语")
                || scene.contains("温柔") || scene.contains("叹");
        boolean hasStrong = scene.contains("怒") || scene.contains("吼") || scene.contains("骂")
                || scene.contains("喊") || scene.contains("惊") || scene.contains("急")
                || scene.indexOf('！') >= 0;
        if (hasSad) return "声音带一点颤抖或不稳的呼吸，语速偏慢，句尾稍稍放缓";
        if (hasStrong) return "语气有力度、重音明确，情绪外放，该惊讶就惊讶、该发火就发火";
        if (hasSoft) return "语气放轻、放柔，声音贴近，略带笑意或叹息感";
        return "口语化、有轻有重，句内自然起伏";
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
                             String userMsg, String styleTag,
                             LinkedBlockingQueue<byte[]> q, int gen) throws Exception {
        JSONArray msgs = new JSONArray();
        JSONObject audio = new JSONObject();
        audio.put("format", "pcm16");
        // user 消息不仅是音色设计，也是可选的风格/表演指令：预置音色同样用它来控情绪
        if (userMsg != null && !userMsg.isEmpty()) {
            JSONObject u = new JSONObject();
            u.put("role", "user");
            u.put("content", userMsg);
            msgs.put(u);
        }
        if (design == null) {
            audio.put("voice", voice == null ? NARRATOR_VOICE : voice);
        }
        // 风格标签放 assistant 文本开头（官方：括号风格标签写在合成文本最前面）
        String bodyText = (styleTag == null || styleTag.isEmpty()) ? text : "(" + styleTag + ")" + text;
        JSONObject m = new JSONObject();
        m.put("role", "assistant");
        m.put("content", bodyText);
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
