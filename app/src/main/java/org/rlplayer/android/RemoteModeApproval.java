package org.rlplayer.android;

import android.net.Network;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class RemoteModeApproval {
    static final class Failure extends IOException {
        Failure(String message) { super(message); }
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private RemoteModeApproval() { }

    static boolean validId(String id) { return id.matches("[0-9a-f]{64}"); }

    static String nonce() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return hex(bytes);
    }

    private static String hex(byte[] bytes) {
        char[] output = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            output[i * 2] = HEX[(bytes[i] & 255) >>> 4];
            output[i * 2 + 1] = HEX[bytes[i] & 15];
        }
        return new String(output);
    }

    static void verify(Network network, RemoteModeController.Endpoint endpoint, JSONObject saved) throws Exception {
        String id = saved.getString("deviceId"), challenge = nonce();
        JSONObject response = RemoteModeTransport.json(network, endpoint.address, "POST", "/trust", null,
                new JSONObject().put("id", id).put("challenge", challenge));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(saved.getString("token").getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
        String data = "RLNet/v1/" + endpoint.computerId + "/" + challenge;
        String expected = hex(mac.doFinal(data.getBytes(StandardCharsets.US_ASCII)));
        if (!response.optBoolean("ok") || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                response.optString("proof").getBytes(StandardCharsets.US_ASCII)))
            throw new Failure(UiStrings.t("无法验证电脑身份，请重新扫描"));
    }

    static JSONObject request(Network network, String address, JSONObject hello, String secret, String phone,
                              Runnable waiting, BooleanSupplier canceled) throws Exception {
        JSONObject form = new JSONObject().put("request", secret);
        JSONObject start = RemoteModeTransport.json(network, address, "POST", "/pairrequest", null,
                new JSONObject().put("request", secret).put("name", phone));
        if (!start.optBoolean("ok")) throw new Failure(UiStrings.t("电脑无法处理 RLNet 授权请求"));
        waiting.run();
        long duration = Math.max(10, Math.min(120, hello.optInt("pairSeconds", 90)));
        long deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(duration);
        while (!canceled.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) {
            JSONObject response;
            try {
                response = RemoteModeTransport.json(network, address, "POST", "/pairresult", null, form);
            } catch (IOException failure) {
                if (failure instanceof RemoteModeTransport.Failure) throw failure;
                Thread.sleep(1000);
                continue;
            }
            switch (response.optString("state")) {
                case "pending": Thread.sleep(700); break;
                case "approved":
                    if (validId(response.optString("id")) && validId(response.optString("token"))) return response;
                    throw new Failure(UiStrings.t("电脑返回了无效的配对凭据"));
                case "denied": throw new Failure(UiStrings.t("电脑拒绝了连接请求"));
                case "expired": throw new Failure(UiStrings.t("连接请求已过期，请重新选择电脑"));
                default: throw new Failure(UiStrings.t("电脑无法处理 RLNet 授权请求"));
            }
        }
        if (canceled.getAsBoolean()) throw new InterruptedException();
        throw new Failure(UiStrings.t("连接请求已过期，请重新选择电脑"));
    }

    static void cancel(Network network, String address, String secret) {
        try { RemoteModeTransport.json(network, address, "POST", "/paircancel", null, new JSONObject().put("request", secret)); }
        catch (Exception unreachable) { /* The PC expires the request independently. */ }
    }
}
