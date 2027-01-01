package dev.zht.einkreader;

import android.content.Context;
import java.util.ArrayList;
import java.util.List;

/** Qwen 联合模型自检：headless 单测用，验证分词/输入模板/ONNX 输出链路。 */
final class QwenSelftest {
    private QwenSelftest() {}

    static String run(Context c) {
        QwenJointClassifier q = QwenJointClassifier.get(c);
        if (q == null) return "QwenJointClassifier=null (缺少模型文件: " + QwenJointClassifier.modelFile(c) + ")";
        List<String> texts = new ArrayList<>();
        String para = "方媛说道：“稍后你听我命令……”";
        texts.add(QwenJointClassifier.buildVoiceInput(para, "稍后你听我命令……"));
        texts.add(QwenJointClassifier.buildStyleInput(true, "方媛说道：", "稍后你听我命令……", ""));
        List<QwenJointClassifier.Result> rs = q.runBatch(texts);
        if (rs == null || rs.size() < 2 || rs.get(0) == null) return "runBatch 失败";
        QwenJointClassifier.Result r = rs.get(0);
        return "voice=" + r.label + " conf=" + r.conf + " qc=" + r.quoteClass + " qcConf=" + r.qcConf
                + " gender=" + r.gender + " age=" + r.age
                + " | emotion=" + r.emotion + " int=" + r.intensity + " pace=" + r.pace;
    }
}
