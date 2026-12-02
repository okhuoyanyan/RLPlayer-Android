package org.rlplayer.android;

import android.app.LocaleManager;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.os.LocaleList;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

public final class UiStrings {
    static final String AUTO = "auto";
    static final String[] CODES = {"zh", "en", "ja", "fr", "ru", "es", "ar"};
    static final String[] NAMES = {"中文", "English", "日本語", "Français", "Русский", "Español", "العربية"};
    private static final String PREFS = "rlplayer_interface";
    private static final String KEY = "language";
    private static final String[] NATIVE_DETAIL_DELIMITERS = {" (errno ", ": ", "，", "："};
    private static final Map<String, Map<String, String>> PACKS = new HashMap<>();
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile Catalog current = new Catalog("zh", Collections.emptyMap(), Collections.emptyMap());
    private static volatile Set<String> nativeErrors;

    private static final class Catalog {
        final String code;
        final Locale locale;
        final Map<String, String> preferred, english;
        Catalog(String code, Map<String, String> preferred, Map<String, String> english) {
            this.code = code;
            locale = Locale.forLanguageTag(code);
            this.preferred = preferred;
            this.english = english;
        }
    }

    private UiStrings() {}

    /** Translate an application label or template. Never pass a song, lyric, user label or device name. */
    public static String t(String key) {
        return text(current, key);
    }

    static String[] labels(String[] keys) {
        String[] translated = new String[keys.length];
        for (int index = 0; index < keys.length; index++) translated[index] = t(keys[index]);
        return translated;
    }

    public static String f(String key, Object... arguments) {
        Catalog snapshot = current;
        try {
            return String.format(snapshot.locale, text(snapshot, key), arguments);
        } catch (java.util.IllegalFormatException invalid) {
            return String.format(Locale.ENGLISH, snapshot.english.getOrDefault(key, key), arguments);
        }
    }

    static String nativeError(String diagnostic) {
        if (diagnostic == null) return null;
        String display = diagnostic.replace("RTANet", "RLNet");
        if ("zh".equals(current.code) || nativeErrors == null) return display;
        if (nativeErrors.contains(diagnostic)) return t(diagnostic);
        for (String delimiter : NATIVE_DETAIL_DELIMITERS) {
            int separator = diagnostic.indexOf(delimiter);
            if (separator <= 0) continue;
            String key = diagnostic.substring(0, separator);
            if (nativeErrors.contains(key)) return t(key) + diagnostic.substring(separator);
        }
        return display;
    }

    private static String text(Catalog catalog, String key) {
        if ("zh".equals(catalog.code)) return key;
        return lookup(catalog.preferred, catalog.english, key);
    }

    static String lookup(Map<String, String> preferred, Map<String, String> english, String key) {
        return preferred.getOrDefault(key, english.getOrDefault(key, key));
    }

    static String language(String setting, String systemTag) {
        String chosen = setting == null || AUTO.equals(setting) || setting.isEmpty() ? systemTag : setting;
        String primary = chosen == null ? "" : Locale.forLanguageTag(chosen.replace('_', '-')).getLanguage();
        for (String code : CODES) if (code.equals(primary)) return code;
        return "en";
    }

    static String selection(Context context) {
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleManager manager = context.getSystemService(LocaleManager.class);
            if (manager != null) {
                LocaleList locales = manager.getApplicationLocales();
                return locales.isEmpty() ? AUTO : language(locales.get(0).toLanguageTag(), "");
            }
        }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, AUTO);
    }

    private static String systemTag(Context context) {
        LocaleList locales = null;
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleManager manager = context.getSystemService(LocaleManager.class);
            if (manager != null) locales = manager.getSystemLocales();
        }
        if (locales == null) locales = android.content.res.Resources.getSystem().getConfiguration().getLocales();
        return locales.isEmpty() ? "en" : locales.get(0).toLanguageTag();
    }

    public static Context wrap(Context base) {
        synchronize(base);
        Locale locale = current.locale;
        Configuration override = new Configuration();
        override.setLocales(new LocaleList(locale));
        override.setLayoutDirection(locale);
        return base.createConfigurationContext(override);
    }

    static void select(android.app.Activity activity, String code) {
        if (selection(activity).equals(code)) return;
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleManager manager = activity.getSystemService(LocaleManager.class);
            if (manager != null) {
                manager.setApplicationLocales(AUTO.equals(code) ? LocaleList.getEmptyLocaleList()
                        : LocaleList.forLanguageTags(code));
                synchronize(activity);
                return;
            }
        }
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, code).apply();
        synchronize(activity);
        activity.recreate();
    }

    public static void synchronize(Context context) {
        String code = language(selection(context), systemTag(context));
        synchronized (PACKS) {
            if (current.code.equals(code)) return;
            if (!"zh".equals(code) && nativeErrors == null) nativeErrors = nativeErrors(context);
            Map<String, String> english = "zh".equals(code) ? Collections.emptyMap() : pack(context, "en");
            current = new Catalog(code, "en".equals(code) ? english : pack(context, code), english);
        }
        for (Runnable listener : LISTENERS) listener.run();
    }

    static String languageName(Context context) {
        String code = selection(context);
        if (AUTO.equals(code)) return t("跟随系统");
        for (int index = 0; index < CODES.length; index++) if (CODES[index].equals(code)) return NAMES[index];
        return NAMES[1];
    }

    public static void addListener(Runnable listener) { LISTENERS.add(listener); }
    public static void removeListener(Runnable listener) { LISTENERS.remove(listener); }

    private static Map<String, String> pack(Context context, String code) {
        if ("zh".equals(code)) return Collections.emptyMap();
        Map<String, String> loaded = PACKS.get(code);
        if (loaded != null) return loaded;
        Map<String, String> values = new HashMap<>();
        try {
            JSONObject document = new JSONObject(readAsset(context, code));
            java.util.Iterator<String> keys = document.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = document.opt(key);
                if (value instanceof String && !((String) value).trim().isEmpty()) values.put(key, (String) value);
            }
        } catch (java.io.IOException | org.json.JSONException unavailable) {
            android.util.Log.w("RLPlayer", "Unable to load UI language " + code, unavailable);
        }
        Map<String, String> snapshot = Collections.unmodifiableMap(values);
        PACKS.put(code, snapshot);
        return snapshot;
    }

    private static Set<String> nativeErrors(Context context) {
        Set<String> keys = new HashSet<>();
        try {
            org.json.JSONArray document = new org.json.JSONArray(readAsset(context, "native-keys"));
            for (int index = 0; index < document.length(); index++) keys.add(document.getString(index));
        } catch (java.io.IOException | org.json.JSONException unavailable) {
            android.util.Log.w("RLPlayer", "Unable to load native error translations", unavailable);
        }
        return Collections.unmodifiableSet(keys);
    }

    private static String readAsset(Context context, String name) throws java.io.IOException {
        try (InputStream input = context.getAssets().open("ui-locales/" + name + ".json");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) != -1;) output.write(buffer, 0, count);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
