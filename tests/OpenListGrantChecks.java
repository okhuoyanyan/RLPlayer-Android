package org.rlplayer.android;

import java.io.IOException;
import java.util.Base64;
import java.nio.charset.StandardCharsets;

/** Offline contract. Every value is a synthetic marker. */
public final class OpenListGrantChecks {
    private static int count;
    private static String link(String text) {
        return "https://api.oplist.org/#" + Base64.getUrlEncoder()
                .encodeToString(text.getBytes(StandardCharsets.UTF_8)).replace("=", "%3D");
    }
    private static void pass(String vendor, String source, String extra, String refresh, String access)
            throws Exception {
        OpenListGrant grant = OpenListGrant.parse(vendor, source, extra);
        if (!refresh.equals(grant.refresh()) || !access.equals(grant.access())
                || grant.toString().contains(refresh))
            throw new AssertionError("incorrect parse or printed grant on test " + count);
        count++;
    }
    private static void reject(String vendor, String source, String extra) throws Exception {
        try {
            OpenListGrant.parse(vendor, source, extra);
            throw new AssertionError("bad input accepted on test " + count);
        } catch (IOException expected) {
            if (expected.getCause() != null || expected.toString().contains("fixture"))
                throw new AssertionError("sensitive exception");
            count++;
        }
    }
    public static void main(String[] args) throws Exception {
        pass("baidu", " fixture-refresh ", "", "fixture-refresh", "");
        pass("baidu", "百度网盘\r\n访问令牌 (access_token)：121.fixture\r\n刷新令牌（refresh token）\n122.fixture", "",
             "122.fixture", "121.fixture");
        pass("baidu", "122.fixture\n121.fixture", "", "122.fixture", "121.fixture");
        pass("baidu", "刷新令牌值 / refresh token = 122.fixture", "", "122.fixture", "");
        pass("115", "fixture-refresh", "fixture-access", "fixture-refresh", "fixture-access");
        pass("115", "{\"driver_txt\":\"115cloud_go\",\"access_token\":\"fixture-access\",\"refresh_token\":\"fixture-refresh\"}",
             "", "fixture-refresh", "fixture-access");
        pass("123", link("{\"driver_txt\":\"123cloud_oa\",\"driver\":\"123cloud\",\"server_use\":true,\"refresh_token\":\"fixture+/=\"}"),
             "", "fixture+/=", "");
        pass("onedrive", link("{\"driver_txt\":\"onedrive_go\",\"region\":\"global\",\"refresh_token\":\"fixture-only\"}"),
             "", "fixture-only", "");
        pass("google", "谷歌云盘\nRefresh Token: fixture-only\naccess_token: null", "", "fixture-only", "");
        for (String source : new String[]{"", "null", "undefined", "abcd", "opaque value", "121.fixture",
             "刷新令牌:121.fixture", "访问令牌:122.fixture\n刷新令牌:122.fixture", "123云盘\n122.fixture",
             "刷新令牌(access_token):122.fixture", "访问令牌:121.fixture\n访问令牌:121.fixture\n122.fixture",
             "{\"refresh_token\":1234567890}", "{\"refresh_token\":\"fixture-only\",\"server_use\":false}",
             "{\"refresh_token\":\"fixture-only\",\"driver_txt\":\"unknown\"}",
             "{\"refresh_token\":\"122.fixture\",\"driver_txt\":\"baiduyun_go\",\"driver\":\"115cloud\"}",
             "{\"refresh_token\":\"122.fixture\",\"message_err\":\"501\"}",
             "{\"refresh_token\":\"fixture-a\",\"refresh_token\":\"fixture-b\"}",
             "{\"refresh_token\":\"122.fixture\"} trailing",
             "https://api.oplist.org.evil.invalid/#abcd", "https://example.invalid@api.oplist.org/#abcd",
             "http://api.oplist.org/#abcd", "https://api.oplist.org/#%FF", "https://api.oplist.org/#/w==",
             link("122.fixture"), link("[]"), "x".repeat(12001)})
            reject("baidu", source, "");
        reject("115", "fixture-only", "");
        reject("115", "fixture-only", "121.fixture");
        reject("115", "访问令牌:fixture-first\n刷新令牌:fixture-refresh", "fixture-other");
        reject("123", "122.fixture", "");
        reject("aliyun", "fixture-only", "");
        reject("google", link("{\"driver_txt\":\"onedrive_pr\",\"refresh_token\":\"fixture-only\"}"), "");
        reject("onedrive", "{\"region\":\"cn\",\"refresh_token\":\"fixture-only\"}", "");
        System.out.println("PASS " + count + " synthetic OpenList grant cases, zero network requests");
    }
}
