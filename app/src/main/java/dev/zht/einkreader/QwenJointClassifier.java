package dev.zht.einkreader;

import android.content.Context;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Qwen3-0.6B 共用 backbone（音色 + 表演 7 头）ONNX int8 分类器。
 *
 * 模型文件：外置 `<app files>/qwen/qwen_joint_opt_int8.onnx`（753MB，排除前 36 层 MatMul 量化版，adb push）；
 * 分词器：assets/tts/qwen/{vocab.json,merges.txt}（Qwen3 BPE）。
 * 输入两套模板（与训练一致）：
 *   音色：`【“引文”】 整段上下文 + " 目标引文：引文"`
 *   表演：`[类型] 对话/旁白\n[前文] ...\n[当前] ...\n[后文] ...`
 * 输出 7 个头：
 *   logits_qc(3) logits_voice(3) logits_gender(3) logits_age(5)
 *   logits_emotion(7) logits_intensity(3) logits_pace(3)
 */
final class QwenJointClassifier {
    private static final int MAX_LEN = 512;
    private static final int VOICE_SUODA = 2;

    static final String[] EMOTIONS = {"平静", "开心", "愤怒", "恐惧", "悲伤", "冷漠", "紧张"};
    static final String[] INTENSITIES = {"弱", "中", "强"};
    static final String[] PACES = {"慢", "中", "快"};

    static final class Result {
        // 音色
        String label;          // 冰糖 / 苏打
        float conf;
        String quoteClass;     // dialogue / non_dialogue / uncertain
        float qcConf;
        String gender;         // male / female / unknown
        float genderConf;
        String age;            // child / youth / middle / old / unknown
        float ageConf;
        // 表演
        String emotion;
        float emotionConf;
        String intensity;
        float intensityConf;
        String pace;
        float paceConf;
    }

    private final QwenTokenizer tok;
    private final OrtEnvironment env;
    private final OrtSession session;
    private static QwenJointClassifier inst;

    private QwenJointClassifier(Context c) throws Exception {
        try (InputStream vin = c.getAssets().open("tts/qwen/vocab.json");
             InputStream min = c.getAssets().open("tts/qwen/merges.txt")) {
            tok = new QwenTokenizer(vin, min);
        }
        env = OrtEnvironment.getEnvironment();
        File model = modelFile(c);
        if (!model.isFile() || model.length() < 16L * 1024 * 1024) throw new Exception("缺少 Qwen 联合模型: " + model);
        session = env.createSession(model.getAbsolutePath(), new OrtSession.SessionOptions());
    }

    /** 模型路径：优先外部文件目录（adb push 方便），其次内部 files 目录 */
    static File modelFile(Context c) {
        // 优先最优版（opt_int8，前 36 层 MatMul fp32），其次普通的 qwen_joint_int8.onnx
        String[] names = {"qwen_joint_opt_int8.onnx", "qwen_joint_int8.onnx"};
        File[] dirs = {c.getExternalFilesDir(null), c.getFilesDir()};
        for (File base : dirs) {
            if (base == null) continue;
            File dir = new File(base, "qwen");
            for (String n : names) {
                File f = new File(dir, n);
                if (f.isFile() && f.length() > 16L * 1024 * 1024) return f;
            }
        }
        File dir = new File(c.getFilesDir(), "qwen");
        if (!dir.isDirectory()) dir.mkdirs();
        return new File(dir, names[0]);
    }

    static synchronized QwenJointClassifier get(Context c) {
        if (inst == null) {
            try {
                inst = new QwenJointClassifier(c.getApplicationContext());
            } catch (Throwable e) {
                inst = null;
            }
        }
        return inst;
    }

    static boolean available(Context c) {
        return get(c) != null;
    }

    /** 音色模型输入：与训练一致（引号标记目标 + 整段 + 目标引文） */
    static String buildVoiceInput(String para, String quote) {
        if (para == null) para = "";
        String key = "\u201c" + quote + "\u201d";
        int i = para.indexOf(key);
        String marked;
        if (i >= 0) {
            marked = para.substring(0, i) + "\u3010" + key + "\u3011" + para.substring(i + key.length());
        } else {
            int j = para.indexOf(quote);
            marked = j >= 0 ? para.substring(0, j) + "\u3010" + quote + "\u3011" + para.substring(j + quote.length()) : para;
        }
        String s = marked + " \u76ee\u6807\u5f15\u6587\uff1a" + quote;
        return s.replaceAll("[ \\t\\n\\u000b\\f\\r]+", " ").trim();
    }

    /** 表演模型输入：与训练一致（[类型]/[前文]/[当前]/[后文]） */
    static String buildStyleInput(boolean dialogue, String before, String current, String after) {
        StringBuilder sb = new StringBuilder();
        sb.append("[类型] ").append(dialogue ? "对话" : "旁白");
        if (before != null && !before.trim().isEmpty()) sb.append("\n[前文] ").append(before.trim());
        sb.append("\n[当前] ").append(current == null ? "" : current.trim());
        if (after != null && !after.trim().isEmpty()) sb.append("\n[后文] ").append(after.trim());
        return sb.toString();
    }

    /** 一次 forward 同时算音色 + 表演：voiceInput 为音色模板，styleInput 为表演模板 */
    Result classifyBoth(String voiceInput, boolean dialogue, String before, String current, String after) {
        if (session == null || tok == null) return null;
        String styleInput = buildStyleInput(dialogue, before, current, after);
        Result vres = runOne(voiceInput);
        Result sres = runOne(styleInput);
        if (vres == null) return null;
        if (sres != null) {
            vres.emotion = sres.emotion; vres.emotionConf = sres.emotionConf;
            vres.intensity = sres.intensity; vres.intensityConf = sres.intensityConf;
            vres.pace = sres.pace; vres.paceConf = sres.paceConf;
        }
        return vres;
    }

    private Result runOne(String text) {
        List<Integer> ids = tok.encode(text, MAX_LEN);
        if (ids.isEmpty()) return null;
        long[] arr = new long[ids.size()];
        long[] mask = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) { arr[i] = ids.get(i); mask[i] = 1; }
        long[] shape = {1, ids.size()};
        OnnxTensor tIds = null, tMask = null;
        try {
            tIds = OnnxTensor.createTensor(env, LongBuffer.wrap(arr), shape);
            tMask = OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape);
            Map<String, OnnxTensor> feed = new HashMap<>();
            feed.put("input_ids", tIds);
            feed.put("attention_mask", tMask);
            try (OrtSession.Result r = session.run(feed)) {
                float[] lqc = readFloats(r.get(0));
                float[] lvoice = readFloats(r.get(1));
                float[] lgender = readFloats(r.get(2));
                float[] lage = readFloats(r.get(3));
                float[] lemo = readFloats(r.get(4));
                float[] lint = readFloats(r.get(5));
                float[] lpace = readFloats(r.get(6));
                int qi = argmax(lqc), vi = argmax(lvoice), gi = argmax(lgender), ai = argmax(lage);
                int ei = argmax(lemo), ii = argmax(lint), pi = argmax(lpace);
                Result out = new Result();
                out.label = vi == VOICE_SUODA ? "苏打" : "冰糖";
                out.conf = softmaxAt(lvoice, vi);
                out.quoteClass = qi == 0 ? "dialogue" : (qi == 1 ? "non_dialogue" : "uncertain");
                out.qcConf = softmaxAt(lqc, qi);
                out.gender = gi == 0 ? "male" : (gi == 1 ? "female" : "unknown");
                out.genderConf = softmaxAt(lgender, gi);
                out.age = ageName(ai);
                out.ageConf = softmaxAt(lage, ai);
                out.emotion = labelAt(EMOTIONS, ei, "平静");
                out.emotionConf = softmaxAt(lemo, ei);
                out.intensity = labelAt(INTENSITIES, ii, "中");
                out.intensityConf = softmaxAt(lint, ii);
                out.pace = labelAt(PACES, pi, "中");
                out.paceConf = softmaxAt(lpace, pi);
                return out;
            } finally {
                if (tIds != null) try { tIds.close(); } catch (Throwable ignored) {}
                if (tMask != null) try { tMask.close(); } catch (Throwable ignored) {}
            }
        } catch (Throwable e) {
            return null;
        }
    }


    /** 批量：一次 forward 多条文本（同一模板），返回与输入等长的结果列表（失败项为 null） */
    java.util.List<Result> runBatch(java.util.List<String> texts) {
        java.util.List<Result> out = new java.util.ArrayList<>();
        if (texts == null) return out;
        java.util.List<java.util.List<Integer>> encs = new java.util.ArrayList<>();
        int maxLen = 0;
        for (String t : texts) {
            List<Integer> ids = tok.encode(t, MAX_LEN);
            if (ids.isEmpty()) ids = java.util.Collections.singletonList(0);
            encs.add(ids);
            if (ids.size() > maxLen) maxLen = ids.size();
        }
        if (encs.isEmpty()) return out;
        int n = encs.size();
        long[] flat = new long[n * maxLen];
        long[] maskFlat = new long[n * maxLen];
        for (int b = 0; b < n; b++) {
            List<Integer> ids = encs.get(b);
            for (int k = 0; k < ids.size(); k++) {
                flat[b * maxLen + k] = ids.get(k);
                maskFlat[b * maxLen + k] = 1;
            }
            for (int k = ids.size(); k < maxLen; k++) maskFlat[b * maxLen + k] = 0;
        }
        long[] shape = {n, maxLen};
        OnnxTensor tIds = null, tMask = null;
        try {
            tIds = OnnxTensor.createTensor(env, LongBuffer.wrap(flat), shape);
            tMask = OnnxTensor.createTensor(env, LongBuffer.wrap(maskFlat), shape);
            Map<String, OnnxTensor> feed = new HashMap<>();
            feed.put("input_ids", tIds);
            feed.put("attention_mask", tMask);
            try (OrtSession.Result r = session.run(feed)) {
                float[][] lqc = read2D(r.get(0), n);
                float[][] lvoice = read2D(r.get(1), n);
                float[][] lgender = read2D(r.get(2), n);
                float[][] lage = read2D(r.get(3), n);
                float[][] lemo = read2D(r.get(4), n);
                float[][] lint = read2D(r.get(5), n);
                float[][] lpace = read2D(r.get(6), n);
                for (int b = 0; b < n; b++) {
                    int qi = argmax(lqc[b]), vi = argmax(lvoice[b]), gi = argmax(lgender[b]), ai = argmax(lage[b]);
                    int ei = argmax(lemo[b]), ii = argmax(lint[b]), pi = argmax(lpace[b]);
                    Result o = new Result();
                    o.label = vi == VOICE_SUODA ? "苏打" : "冰糖";
                    o.conf = softmaxAt(lvoice[b], vi);
                    o.quoteClass = qi == 0 ? "dialogue" : (qi == 1 ? "non_dialogue" : "uncertain");
                    o.qcConf = softmaxAt(lqc[b], qi);
                    o.gender = gi == 0 ? "male" : (gi == 1 ? "female" : "unknown");
                    o.genderConf = softmaxAt(lgender[b], gi);
                    o.age = ageName(ai);
                    o.ageConf = softmaxAt(lage[b], ai);
                    o.emotion = labelAt(EMOTIONS, ei, "平静");
                    o.emotionConf = softmaxAt(lemo[b], ei);
                    o.intensity = labelAt(INTENSITIES, ii, "中");
                    o.intensityConf = softmaxAt(lint[b], ii);
                    o.pace = labelAt(PACES, pi, "中");
                    o.paceConf = softmaxAt(lpace[b], pi);
                    out.add(o);
                }
            }
            return out;
        } catch (Throwable e) {
            return out;
        } finally {
            if (tIds != null) try { tIds.close(); } catch (Throwable ignored) {}
            if (tMask != null) try { tMask.close(); } catch (Throwable ignored) {}
        }
    }

    private static float[][] read2D(ai.onnxruntime.OnnxValue v, int n) {
        float[][] out = new float[n][];
        try {
            Object o = v.getValue();
            if (o instanceof float[][]) return (float[][]) o;
        } catch (Throwable ignored) {}
        return out;
    }

    private static String ageName(int ai) {
        switch (ai) {
            case 0: return "child";
            case 1: return "youth";
            case 2: return "middle";
            case 3: return "old";
            default: return "unknown";
        }
    }

    private static String labelAt(String[] labels, int idx, String fallback) {
        return idx >= 0 && idx < labels.length ? labels[idx] : fallback;
    }

    private static float[] readFloats(ai.onnxruntime.OnnxValue v) {
        try {
            Object o = v.getValue();
            if (o instanceof float[][][]) return ((float[][][]) o)[0][0];
            if (o instanceof float[][]) return ((float[][]) o)[0];
            if (o instanceof float[]) return (float[]) o;
        } catch (Throwable ignored) {
        }
        return new float[]{0f};
    }

    private static int argmax(float[] a) {
        int b = 0;
        for (int i = 1; i < a.length; i++) if (a[i] > a[b]) b = i;
        return b;
    }

    private static float softmaxAt(float[] a, int idx) {
        float mx = a[0];
        for (float v : a) if (v > mx) mx = v;
        double sum = 0, val = 0;
        for (int i = 0; i < a.length; i++) {
            double e = Math.exp(a[i] - mx);
            sum += e;
            if (i == idx) val = e;
        }
        return (float) (val / sum);
    }
}
