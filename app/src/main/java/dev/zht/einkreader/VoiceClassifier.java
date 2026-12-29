package dev.zht.einkreader;

import android.content.Context;
import android.graphics.Rect;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 说话人音色分类：MiniRBT-H256 多任务模型（ONNX int8，assets/tts/model_int8.onnx）。
 * 输入走与训练一致的模板：【“目标引文”】 整段上下文 + " 目标引文：引文"。
 *
 * 模型输出（顺序固定）：logits_qc(3) / logits_voice(3) / logits_gender(3) / logits_age(5)。
 * 音色头 3 类为 冰糖 / 茉莉 / 苏打；业务统一用「冰糖」读女声（含幼儿女性），「茉莉」已雪藏。
 */
final class VoiceClassifier {
    private static final int MAX_LEN = 256;
    private static final int VOICE_SUODA = 2;   // logits_voice: 0=冰糖 1=茉莉 2=苏打

    static final class Result {
        String label;        // 预置音色名：冰糖 / 苏打
        float conf;          // 音色头置信度
        String quoteClass;   // dialogue / non_dialogue / uncertain
        float qcConf;        // qc 头置信度
        String gender;       // male / female / unknown（辅助头，音色低置信时兜底）
        float genderConf;    // 性别头置信度
    }

    private final BertTokenizer tok;
    private final OrtEnvironment env;
    private final OrtSession session;
    private static VoiceClassifier inst;

    private VoiceClassifier(Context c) throws Exception {
        InputStream vin = c.getAssets().open("tts/vocab.txt");
        tok = new BertTokenizer(vin);
        env = OrtEnvironment.getEnvironment();
        try (InputStream min = c.getAssets().open("tts/model_int8.onnx")) {
            byte[] buf = readAll(min);
            session = env.createSession(buf, new OrtSession.SessionOptions());
        }
    }

    static synchronized VoiceClassifier get(Context c) {
        if (inst == null) {
            try {
                inst = new VoiceClassifier(c.getApplicationContext());
            } catch (Throwable e) {
                inst = null;
            }
        }
        return inst;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(16 * 1024 * 1024);
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        in.close();
        return bos.toByteArray();
    }

    /**
     * 判断一个带说话人上下文的段落里，目标引文（由 quote 给出）属于哪类音色。
     * para: 原始段落（包含目标引文），quoteStart/quoteEnd: 引号内文本在 para 中的区间（不含引号）。
     */
    Result classify(String para, String quote) {
        if (session == null || tok == null) return null;
        String marked = buildMarked(para, quote);
        String input = (marked + " 目标引文：" + quote).replaceAll("\\s+", " ").trim();
        try {
            BertTokenizer.Enc e = tok.encode(input, MAX_LEN);
            long[] shape = {1, e.len};
            OnnxTensor tIds = OnnxTensor.createTensor(env, LongBuffer.wrap(e.ids), shape);
            OnnxTensor tMask = OnnxTensor.createTensor(env, LongBuffer.wrap(e.mask), shape);
            Map<String, OnnxTensor> feed = new HashMap<>();
            feed.put("input_ids", tIds);
            feed.put("attention_mask", tMask);
            try (OrtSession.Result r = session.run(feed)) {
                float[] logitsQc = readFloats(r.get(0));
                float[] logitsVoice = readFloats(r.get(1));
                float[] logitsGender = readFloats(r.get(2));
                int qi = argmax(logitsQc);
                int vi = argmax(logitsVoice);
                int gi = argmax(logitsGender);
                Result out = new Result();
                out.label = vi == VOICE_SUODA ? "苏打" : "冰糖";   // 女声统一用冰糖，茉莉雪藏
                out.conf = softmaxAt(logitsVoice, vi);
                out.quoteClass = qi == 0 ? "dialogue" : (qi == 1 ? "non_dialogue" : "uncertain");
                out.qcConf = softmaxAt(logitsQc, qi);
                out.gender = gi == 0 ? "male" : (gi == 1 ? "female" : "unknown");
                out.genderConf = softmaxAt(logitsGender, gi);
                return out;
            } finally {
                tIds.close();
                tMask.close();
            }
        } catch (Throwable ex) {
            return null;
        }
    }

    private static String buildMarked(String para, String quote) {
        if (para == null) para = "";
        int i = para.indexOf("“" + quote + "”");
        if (i >= 0) {
            return para.substring(0, i) + "【“" + quote + "”】" + para.substring(i + quote.length() + 2);
        }
        i = para.indexOf(quote);
        if (i >= 0) {
            return para.substring(0, i) + "【" + quote + "】" + para.substring(i + quote.length());
        }
        return para;
    }

    @SuppressWarnings("unchecked")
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
