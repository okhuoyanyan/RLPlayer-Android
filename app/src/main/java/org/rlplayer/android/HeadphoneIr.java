package org.rlplayer.android;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;

/** Only validated, app-private headphone responses. Settings never carry a path. */
final class HeadphoneIr {
    private static final int LIMIT = 2 * 1024 * 1024;

    private static File file(Context context, String key) throws IOException {
        if (context == null || !key.matches("[0-9a-f]{64}")) throw new IOException("请重新导入耳机响应");
        return new File(context.getDir("headphone", 0), key + ".wav");
    }

    private static String digest(File file) throws Exception {
        if (file.length() > LIMIT) throw new IOException("耳机响应不能超过 2 MB");
        byte[] sum = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()));
        StringBuilder key = new StringBuilder(64);
        for (byte b : sum) key.append(String.format(Locale.ROOT, "%02x", b & 255));
        return key.toString();
    }

    static JSONObject read(Context context, Uri uri) throws Exception {
        File temp = File.createTempFile("ir-", ".tmp", context.getDir("headphone", 0));
        try {
            try (InputStream in = context.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(temp)) {
                if (in == null) throw new IOException("无法读取耳机响应");
                byte[] buffer = new byte[32768];
                int used = 0;
                for (int n; (n = in.read(buffer)) >= 0;) {
                    if (Thread.currentThread().isInterrupted() || n == 0) throw new IOException("导入已中止");
                    used += n;
                    if (used > LIMIT) throw new IOException("耳机响应不能超过 2 MB");
                    out.write(buffer, 0, n);
                }
                out.getFD().sync();
            }
            JSONObject info;
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)) {
                info = new JSONObject(NativeDsp.inspectHeadphoneIr(fd.getFd()));
            }
            String id = digest(temp);
            if (!temp.renameTo(file(context, id))) throw new IOException("保存耳机响应失败");
            return info.put("id", id);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    static ParcelFileDescriptor open(Context context, JSONObject settings) throws Exception {
        if (!settings.has("headphoneIr")) return null;
        String id = settings.getJSONObject("headphoneIr").getString("id");
        File file = file(context, id);
        if (!file.isFile() || !id.equals(digest(file))) throw new IOException("耳机响应缺失或已损坏，请重新导入");
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    static String summary(JSONObject ir) {
        if (ir == null) return UiStrings.t("关闭");
        return String.format(Locale.ROOT, "%d Hz · %d 声道 · %d 点 · 余量 %.1f dB",
                ir.optInt("rate"), ir.optInt("channels"), ir.optInt("frames"), Math.abs(ir.optDouble("trim", 0)));
    }
}
