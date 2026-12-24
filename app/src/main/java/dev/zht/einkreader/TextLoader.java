package dev.zht.einkreader;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** 读取 TXT：自动识别 UTF-8 / UTF-16(BOM) / GB18030，并统一换行为 \n */
final class TextLoader {
    static final class LoadException extends Exception {
        LoadException(String m) { super(m); }
    }

    private TextLoader() {}

    static String load(File file) throws Exception {
        long len = file.length();
        if (len > 64L * 1024 * 1024) throw new LoadException("文件过大（>64MB）");
        byte[] data = readAll(file);
        String s = decode(data);
        if (s.length() > 0 && s.charAt(0) == '\uFEFF') s = s.substring(1);
        if (s.indexOf('\r') >= 0) s = s.replace("\r\n", "\n").replace('\r', '\n');
        return s;
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] data = new byte[(int) f.length()];
        FileInputStream in = new FileInputStream(f);
        try {
            int off = 0, r;
            while (off < data.length && (r = in.read(data, off, data.length - off)) > 0) off += r;
            if (off < data.length) {
                byte[] d2 = new byte[off];
                System.arraycopy(data, 0, d2, 0, off);
                return d2;
            }
            return data;
        } finally {
            in.close();
        }
    }

    static String decode(byte[] data) {
        int len = data.length;
        if (len >= 3 && (data[0] & 0xff) == 0xEF && (data[1] & 0xff) == 0xBB && (data[2] & 0xff) == 0xBF)
            return new String(data, 3, len - 3, StandardCharsets.UTF_8);
        if (len >= 2 && (data[0] & 0xff) == 0xFF && (data[1] & 0xff) == 0xFE)
            return new String(data, 2, len - 2, StandardCharsets.UTF_16LE);
        if (len >= 2 && (data[0] & 0xff) == 0xFE && (data[1] & 0xff) == 0xFF)
            return new String(data, 2, len - 2, StandardCharsets.UTF_16BE);
        try {
            return strictDecode(data, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
        try {
            return strictDecode(data, Charset.forName("GB18030"));
        } catch (Exception ignored) {
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    private static String strictDecode(byte[] data, Charset cs) throws CharacterCodingException {
        return cs.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data))
                .toString();
    }
}
