package org.rlplayer.android;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;
import org.rlplayer.android.cast.CastSession;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;

public final class MainActivity extends Activity {
    static final int LISTEN = 0, LIBRARY = 1, STUDIO = 2, DEVICES = 3, NOW = 4, DETAIL = 5, FAVORITES = 6, EFFECTS = 7;
    static final int FILES = 11, DIRECTORY = 12, EXPORT = 13, TRANSFER = 14, EQ_IMPORT = 16, HEADPHONE_IMPORT = 17, IR_IMPORT = 65;
    static final String SCREEN_DIRECTION_KEY = ScreenDirection.KEY;
    static final int STUDIO_PCM_FILE = 61, STUDIO_DSD_FILE = 62, LOCAL_COVER_IMAGE = 63, CAST_SCREEN = 64;
    static final int BATCH_EXPORT_DIRECTORY = 7841;
    private static final int[] NAV_SCREENS = {LISTEN, STUDIO, EFFECTS, LIBRARY};
    private static final String[] NAV_NAMES = {"聆听室", "音乐台", "音效", "曲库"};
    private static final String[] NAV_ICONS = {"listen", "studio", "eq", "library"};
    private final Handler main = new Handler(Looper.getMainLooper());
    private PcPlaybackWatch pcPlaybackWatch;
    private final ExecutorService images = Executors.newFixedThreadPool(2);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService analysis = Executors.newSingleThreadExecutor();
    ExecutorService analysisWorker() { return analysis; }
    private record WaveformKey(Uri uri, long start75, long end75) {}
    private final LruCache<WaveformKey, float[]> waveforms = new LruCache<>(18);
    private final java.util.Set<WaveformKey> pendingWaveforms = new java.util.HashSet<>();
    private PlaybackWaveform waveform;
    private WaveformKey waveformKey;
    private final LruCache<Uri, Bitmap> artworkCache = new LruCache<Uri, Bitmap>(20 * 1024 * 1024) {
        @Override protected int sizeOf(Uri key, Bitmap value) { return value.getByteCount(); }
    };
    private final Map<ImageView, MusicLibrary.Track> artworkViews = new WeakHashMap<>();
    private final Map<ImageView, List<MusicLibrary.Track>> albumArtworkViews = new WeakHashMap<>();
    private final Map<ImageView, Object> imageLoads = new WeakHashMap<>();
    private long imageRevision;
    private final BiConsumer<String, Uri> onAlbumCoverChange = (album, uri) -> {
        if (closed()) return;
        invalidateImageCache(uri);
        for (Map.Entry<ImageView, MusicLibrary.Track> entry : artworkViews.entrySet()) {
            ImageView view = entry.getKey();
            MusicLibrary.Track track = entry.getValue();
            if (view != null && view.isAttachedToWindow() && album.equals(track.albumKey())) loadTrackArtwork(view, track);
        }
        if (this.service != null) this.service.coverUpdated(uri);
        for (Map.Entry<ImageView, List<MusicLibrary.Track>> entry : albumArtworkViews.entrySet()) {
            ImageView view = entry.getKey();
            List<MusicLibrary.Track> tracks = entry.getValue();
            if (view != null && view.isAttachedToWindow()
                    && (album.equals(tracks.get(0).albumKey()) || uri.equals(view.getTag())))
                loadAlbumArtwork(view, tracks);
        }
    };
    private long artworkRevision;
    private MusicLibrary library;
    final RecorderPanel recorder=new RecorderPanel(this);
    final TagWritePanel tagFiles=new TagWritePanel(this);
    private PlaybackService service;
    String bankUsbKey(){return service==null?"":service.selectedUsbKey();}
    String bankUsbName(){return service==null?"":service.usbExclusiveLabel();}
    private LocalAudio audio;
    private LibraryScreen libraryScreen;
    private StudioScreen studio;
    private EffectsScreen effectsScreen;
    private RleBridge rleBridge;
    private SignalChainCard signalCard;
    private LyricsScreen lyrics;
    private MetadataPanel metadataPanel;
    private LocalMediaChoices localMediaChoices;
    private MetadataRepository.Request autoCover, autoLyrics;
    private SettingsNavigation settingsNavigation;
    private int settingsOrigin;
    private boolean reopenSettingsAfterLanguage;
    private MusicLibrary.Track metadataTrack;
    private DeviceScreen deviceScreen;
    private RemotePanel remote;
    private RemoteModeController remoteController;
    private RemotePlaybackViews remoteViews;
    private PhoneCastPlayback phoneCast;
    private CastSession casting;
    private SharedPreferences preferences;
    private PlayerUi ui, shell;
    private LinearLayout content, shellRoot;
    private final LruCache<String, PhysicalRemote.Anchor> pageFocus = new LruCache<>(24);
    private String renderedFocusPage;
    private record CastFocus(String page, PhysicalRemote.Anchor anchor) {}
    private CastFocus castFocus;
    private boolean castReturned;
    private int usableWidthDp, usableHeightDp, measuredWidthDp, measuredHeightDp;
    private ScrollView pageScroll;
    private int renderedScreen = -1, renderedBank = -1;
    private boolean renderedDsd, renderedWide;
    private int screen = LISTEN, backScreen = LISTEN, bank, appliedBank;
    private int nowBackScreen = LISTEN;
    private int nowPage = 1;
    private android.widget.HorizontalScrollView nowPager;
    private LinearLayout nowTabsHolder;
    private boolean nowLyrics, nowSystemImmersive;
    private boolean wide, light, bound, seeking, detailReturnsToNow, visible;
    private MusicLibrary.Track pcmStudioSource;
    private int eqImportSlot;
    private String feedbackPreview;
    void saveFeedback(String text) {
        feedbackPreview=text;
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip").putExtra(Intent.EXTRA_TITLE,"RLPlayer.zip"),LocalFeedback.SAVE);
    }
    int eqImportSlot() { return eqImportSlot; }
    void setEqImportSlot(int slot) { eqImportSlot = Math.max(0, Math.min(StudioScreen.BANKS.length - 1, slot)); }
    RleBridge rleBridge() { return rleBridge; }
    void refreshEffects() { if (screen == EFFECTS || screen == STUDIO) rebuild(); }
    private Uri awaitingStudioFile;
    private boolean awaitingStudioDsd;
    private volatile boolean closed;
    private ExportTask pendingExport;
    private BatchExportTask pendingBatchExport;
    private String evidence = "", shownPlayback = "", lastError = "", lastRouteNotice = "";
    private SeekBar seek;
    private TextView clockPosition, clockDuration, nowStatus, remoteHeader;
    private PlayerUi.Icon shellOutputButton;
    private int lastNotifiedUsbDeviceId = -1;
    private PlayerSheet destinationSheet;

    private final Runnable progressTick = new Runnable() {
        @Override public void run() { refreshProgress(); main.postDelayed(this, lyrics != null && lyrics.followsPlayback() ? 150 : 500); }
    };
    private final Runnable onLibraryChange = () -> {
        if (closed || remoteMode()) return;
        settleStudioFile();
        if (artworkRevision != library.metadataRevision()) {
            artworkRevision = library.metadataRevision();
            if (service != null) service.refreshLibraryMetadata();
            if (pcmStudioSource != null) pcmStudioSource = currentMetadata(pcmStudioSource);
            if (screen == DETAIL) libraryScreen.refreshOpenAlbum();
            refreshOpenCovers();
            lyrics.libraryUpdated();
            metadataPanel.libraryUpdated();
            enrichPlaying();
        }
        if (!closed && (screen == LISTEN || screen == NOW || screen == LIBRARY || screen == DETAIL || screen == FAVORITES || screen == EFFECTS)) {
            if (!library.scanState().running || !libraryScreen.updateScanMessage()) rebuild();
        }
    };
    private final Runnable onPlaybackChange = () -> {
        if (closed || remoteMode()) return;
        enrichPlaying();
        if (!shownPlayback.equals(playbackKey())) rebuild(); else refreshProgress();
        refreshOutputIndicator();
        PlaybackService.State state = playback();
        if (state != null) {
            String notice = state.routeNotice == null ? "" : state.routeNotice;
            if (!notice.isEmpty() && !lastRouteNotice.equals(notice) && visible) toast(notice);
            lastRouteNotice = notice;
            String error = state.error == null ? "" : state.error;
            if (!error.isEmpty() && !lastError.equals(error)) showPlaybackError(error);
            lastError = error;
        }
    };

    private void showPlaybackError(String error) {
        if (!visible || !UsbExclusiveNotice.occupied(error)) {
            toast(error);
            return;
        }
        PlayerSheet notice = new PlayerSheet(this, UiStrings.t("USB 独占已停止"));
        hint(notice.body, error);
        hint(notice.body, UsbExclusiveNotice.guidance());
        notice.present();
    }
    private final Runnable onCastChange = () -> {
        refreshOutputIndicator();
        if (screen == DEVICES || screen == LISTEN || screen == LIBRARY) rebuild();
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((PlaybackService.LocalBinder) binder).service();
            service.addListener(onPlaybackChange);
            StudioBank config = listeningSettings();
            if (!remoteMode()) service.setProcessing(config.preset, config.multiplier, config.playbackEffects());
            rebuild();
        }
        @Override public void onServiceDisconnected(ComponentName name) { service = null; rebuild(); }
    };

    @Override protected void attachBaseContext(android.content.Context base) { super.attachBaseContext(UiStrings.wrap(base)); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("player-ui", MODE_PRIVATE);
        ScreenDirection.apply(this);
        light = preferences.getBoolean("light", false);
        bank = Math.max(0, Math.min(StudioScreen.BANKS.length - 1, preferences.getInt("bank", 0)));
        appliedBank = Math.max(0, Math.min(StudioScreen.BANKS.length - 1, preferences.getInt("applied_bank", 0)));
        if (ListeningMode.current(this) == ListeningMode.CUSTOM && !preferences.contains("live_studio")) {
            bank = appliedBank;
            StudioBank.loadActive(preferences).save(preferences, bank);
            preferences.edit().putInt("bank", bank).putBoolean("live_studio", true).apply();
        }
        if (state != null) {
            screen = state.getInt("screen", LISTEN);
            backScreen = state.getInt("back", LISTEN);
            nowBackScreen = state.getInt("now_back", backScreen);
            nowPage = Math.max(0, Math.min(2, state.getInt("now_page", 1)));
            nowLyrics = screen == NOW && state.getBoolean("now_lyrics");
            feedbackPreview=state.getString("feedback");
            eqImportSlot = state.getInt("eq_import_slot", bank);
            if (screen == DETAIL) screen = LIBRARY;
        }
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        audio = new LocalAudio(this, getCacheDir());
        library = MusicLibrary.get(this);
        libraryScreen = new LibraryScreen(this);
        studio = new StudioScreen(this);
        effectsScreen = new EffectsScreen(this);
        rleBridge = new RleBridge(new RleBridge.Host() {
            @Override public android.content.Context context() { return MainActivity.this; }
            @Override public int activeBank() { return bank; }
            @Override public StudioBank bankSettings(int slot) { return studioSettings(slot); }
            @Override public String bankTitle(int slot) { return bankLabel(slot); }
            @Override public void saveRleEqPreset(int slotZeroBased, String label, JSONObject effects, boolean applyNow, String source) {
                MainActivity.this.saveRleEqPreset(slotZeroBased, label, effects, applyNow, source);
            }
            @Override public void applyRleDirect(JSONObject effects, boolean headphone, String label) {
                MainActivity.this.applyRleDirect(effects, headphone, label);
            }
        });
        signalCard = new SignalChainCard(this);
        lyrics = new LyricsScreen(this);
        metadataPanel = new MetadataPanel(this);
        localMediaChoices = new LocalMediaChoices(this);
        deviceScreen = new DeviceScreen(this);
        remote = new RemotePanel(this);
        remoteController = new RemoteModeController(this);
        remoteViews = new RemotePlaybackViews(this, remoteController);
        phoneCast = new PhoneCastPlayback(this, remoteController);
        remoteController.setListener(() -> {
            if (visible && remoteMode()) {
                refreshRemoteHeader();
                remoteViews.refreshOpen();
            }
        });
        if (remoteMode()) remoteController.reconnect((snapshot, error) -> {
            if (!closed && remoteMode()) rebuild();
        });
        studio.probeOnFirstLaunch();
        casting = CastSession.get(this);
        library.addListener(onLibraryChange);
        MetadataRepository.get(this).addAlbumCoverListener(onAlbumCoverChange);
        bound = bindService(PlaybackService.intent(this), connection, BIND_AUTO_CREATE);
        rleBridge.syncState();
        RleBridge.importFromIntent(this, getIntent());
        rebuild();
        if (state != null && state.getBoolean("reopen_settings")) main.post(this::settings);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        RleBridge.importFromIntent(this, intent);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("screen", screen);
        state.putInt("back", backScreen);
        state.putInt("now_back", nowBackScreen);
        state.putInt("now_page", nowPage);
        state.putBoolean("now_lyrics", nowLyrics);
        state.putString("feedback", feedbackPreview);
        state.putInt("eq_import_slot", eqImportSlot);
        state.putBoolean("reopen_settings", reopenSettingsAfterLanguage);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        remoteController.setForeground(remoteMode());
        casting.addListener(onCastChange);
        main.post(progressTick);
        rebuild();
        offerSave();
    }
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && castReturned) main.post(this::restoreCastFocus);
    }

    private void restoreCastFocus() {
        if (!castReturned || !hasWindowFocus()) return;
        castReturned = false;
        CastFocus origin = castFocus;
        castFocus = null;
        if (origin != null && shellRoot != null && !shellRoot.isInTouchMode() && origin.page().equals(renderedFocusPage))
            origin.anchor().restore(shellRoot);
    }

    @Override protected void onPause(){recorder.stop();super.onPause();}

    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants){
        super.onRequestPermissionsResult(request,permissions,grants);
        if(request==RecorderPanel.MIC){
            if(grants.length>0&&grants[0]==android.content.pm.PackageManager.PERMISSION_GRANTED)recorder.inputs();
            else toast("未开启麦克风权限，仍可管理已有录音");
        }
    }

    @Override protected void onStop() {
        if(deviceScreen!=null)deviceScreen.endReceive();
        visible = false;
        finishPcPlaybackWatch();
        remoteViews.closePhoneSourcePreparation();
        remoteController.setForeground(false);
        casting.removeListener(onCastChange);
        main.removeCallbacks(progressTick);
        super.onStop();
    }
    @Override protected void onDestroy() {
        closed = true;
        closeSettings();
        if (destinationSheet != null) destinationSheet.dismiss();
        abandonExport();
        if (pendingBatchExport != null) pendingBatchExport.export.cancel();
        if (batchExportStatus != null) batchExportStatus.dismiss();
        library.removeListener(onLibraryChange);
        MetadataRepository.get(this).removeAlbumCoverListener(onAlbumCoverChange);
        if (service != null) {
            service.removeListener(onPlaybackChange);
            service.endEqPreview();
        }
        if (rleBridge != null) rleBridge.stop();
        if (bound) unbindService(connection);
        remoteViews.close();
        remoteController.close();
        remote.close();
        libraryScreen.close();
        deviceScreen.close();
        studio.close();
        signalCard.close();
        lyrics.close();
        metadataPanel.close();
        localMediaChoices.close();
        cancelAutoMetadata();
        images.shutdownNow();
        analysis.shutdownNow();
        worker.shutdown();
        super.onDestroy();
    }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        measuredWidthDp = measuredHeightDp = 0;
        relayoutWindow();
    }

    private void relayoutWindow() {
        boolean wasWide = wide;
        boolean portraitLyrics = screen == NOW && (remoteMode() ? remoteViews.nowLyricsDialog() : lyrics.currentDialog());
        rebuild();
        if (screen == NOW && wasWide != wide) {
            if (wide && portraitLyrics) {
                if (remoteMode()) remoteViews.dismissNowLyricsDialog();
                else lyrics.dismissCurrentDialog();
                nowLyrics = true;
                rebuild();
            } else if (!wide && nowLyrics) {
                nowLyrics = false;
                if (remoteMode()) remoteViews.showNowLyricsDialog();
                else if (current() != null) lyrics.show(current());
            }
        }
        if (signalCard != null) signalCard.adjustLayout();
        if (lyrics != null) lyrics.relayout();
        if (studio != null) studio.relayout();
    }
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        View focus = getCurrentFocus();
        return PhysicalRemote.closeKeyboard(event, focus) || super.dispatchKeyEvent(PhysicalRemote.map(event, focus));
    }

    @Override public void onBackPressed() {
        if (showingNowLyrics()) {
            closeNowLyrics();
        } else if (screen == DEVICES && settingsNavigation != null && settingsNavigation.showingDevices()) {
            SettingsNavigation session = settingsNavigation;
            session.leaveDevices();
            settingsNavigation = null;
            navigate(settingsOrigin);
            settingsNavigation = session;
            session.restore();
        } else if (screen == LIBRARY && libraryScreen.navigateFolderBack()) {
            return;
        } else if (screen == DETAIL && detailReturnsToNow) navigate(NOW);
        else if (screen == NOW) {
            if (!remoteMode() && nowPage != 1) selectNowPage(1);
            else exitNow();
        }
        else if (screen == DETAIL || screen == DEVICES) navigate(backScreen);
        else if (screen != LISTEN) navigate(LISTEN);
        else super.onBackPressed();
    }

    void navigate(int target) {
        if (target != DEVICES) closeSettings();
        int previousScreen = screen;
        int previousColor = ui == null ? 0 : ui.bg;
        if (target == NOW && previousScreen != NOW && !(previousScreen == DETAIL && detailReturnsToNow)) {
            nowBackScreen = previousScreen;
            nowPage = 1;
        }
        if (target != NOW && (target != DETAIL || previousScreen != NOW)) nowLyrics = false;
        if (target == DETAIL && previousScreen != DETAIL) detailReturnsToNow = previousScreen == NOW;
        else if (target != DETAIL) detailReturnsToNow = false;
        if (target == NOW || target == DETAIL || target == DEVICES) {
            if (screen != NOW && screen != DETAIL && screen != DEVICES) backScreen = screen;
        }
        screen = target;
        rebuild();
        if (android.animation.ValueAnimator.areAnimatorsEnabled() && previousScreen != target
                && (previousScreen == STUDIO || target == STUDIO) && previousColor != 0) {
            LinearLayout animated = content;
            android.animation.ValueAnimator fade = android.animation.ValueAnimator.ofArgb(previousColor, ui.bg);
            fade.setDuration(180);
            animated.setBackgroundColor(previousColor);
            fade.addUpdateListener(value -> animated.setBackgroundColor((Integer) value.getAnimatedValue()));
            fade.start();
        }
    }

    private void exitNow() {
        nowLyrics = false;
        if (nowBackScreen != DETAIL) {
            navigate(nowBackScreen);
            return;
        }
        closeSettings();
        screen = DETAIL;
        detailReturnsToNow = false;
        rebuild();
    }

    void rebuild() {
        if (closed || library == null) return;
        PhysicalRemote.Anchor previousFocus = PhysicalRemote.remember(shellRoot, getCurrentFocus());
        if (previousFocus != null && renderedFocusPage != null) pageFocus.put(renderedFocusPage, previousFocus);
        android.util.Size bounds = availableWindowDp();
        usableWidthDp = measuredWidthDp > 0 ? measuredWidthDp : bounds.getWidth();
        usableHeightDp = measuredHeightDp > 0 ? measuredHeightDp : bounds.getHeight();
        wide = screen == NOW ? bounds.getWidth() > bounds.getHeight() : usableWidthDp > usableHeightDp;
        boolean immersive = screen == NOW && wide;
        if (!showingNowLyrics()) {
            if (lyrics != null) lyrics.detachInline();
            if (remoteViews != null) remoteViews.detachInlineLyrics();
        }
        boolean dsd = screen == STUDIO && dsfMode();
        boolean samePage = renderedScreen == screen && renderedWide == wide
                && (screen != STUDIO || (renderedBank == bank && renderedDsd == dsd));
        int scrollY = samePage && pageScroll != null ? pageScroll.getScrollY() : 0;
        pageScroll = null;
        renderedScreen = screen; renderedBank = bank; renderedDsd = dsd; renderedWide = wide;
        ui = new PlayerUi(this, screen == STUDIO, light);
        shell = new PlayerUi(this, false, light);
        String focusPage = (remoteMode() ? "pc:" : "local:") + screen
                + (screen == DETAIL ? ":" + libraryScreen.detailTitle() : showingNowLyrics() ? ":lyrics" : "");
        renderedFocusPage = focusPage;
        LinearLayout root = shellRoot = shell.row();
        root.setTag("window-shell");
        root.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> onShellBounds(root));
        root.setBackgroundColor(shell.side);
        getWindow().setStatusBarColor(shell.side);
        getWindow().setNavigationBarColor(shell.side);
        if (Build.VERSION.SDK_INT >= 35) root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (immersive) {
                android.graphics.Insets cutout = insets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.displayCutout());
                android.graphics.Insets gestures = insets.getInsets(android.view.WindowInsets.Type.mandatorySystemGestures());
                // The top swipe area still belongs to Android without reserving the hidden status bar.
                view.setPadding(Math.max(cutout.left, gestures.left), cutout.top + shell.dp(8),
                        Math.max(cutout.right, gestures.right), Math.max(cutout.bottom, gestures.bottom));
            } else {
                android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });
        remoteHeader = null;
        if (wide && !immersive) root.addView(navigation(true), shell.size(railWidthDp(), -1));
        LinearLayout frame = shell.stack();
        root.addView(frame, new LinearLayout.LayoutParams(0, -1, 1));
        if (!immersive || (screen == NOW && !remoteMode())) frame.addView(header(), shell.size(-1, shellHeaderDp()));
        content = ui.stack();
        content.setBackgroundColor(ui.bg);
        frame.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        seek = null; waveform = null; waveformKey = null; clockPosition = null; clockDuration = null; nowStatus = null;
        libraryScreen.detachScanMessage();
        if (remoteMode()) {
            if (screen == NOW) remoteViews.now(); else remoteViews.draw(screen);
        } else switch (screen) {
            case LISTEN: listen(); break;
            case LIBRARY: libraryScreen.render(content); break;
            case FAVORITES: libraryScreen.favorites(content); break;
            case EFFECTS: effectsScreen.render(content); break;
            case STUDIO:
                studio.render(content);
                if (studioModeActive() && pageScroll != null && pageScroll.getChildAt(0) instanceof LinearLayout) {
                    LinearLayout page = (LinearLayout) pageScroll.getChildAt(0);
                    LinearLayout exports = ui.stack();
                    exports.addView(ui.chip(UiStrings.t("批量导出音频"), false, this::chooseBatchExport));
                    if (pendingBatchExport != null)
                        exports.addView(ui.chip(UiStrings.t("取消导出"), false, this::cancelExport));
                    if (pendingBatchExport!=null)hint(exports,batchExportSummary);
                    else if(!batchExportSummary.isEmpty())exports.addView(ui.chip("上次导出结果",false,this::batchResults));
                    page.addView(exports, 0);
                }
                break;
            case DEVICES: deviceScreen.render(content); break;
            case NOW: nowPlaying(); break;
            case DETAIL: libraryScreen.detail(content); break;
            default: throw new IllegalStateException(UiStrings.t("未知页面"));
        }
        if (screen != NOW) {
            if (screen == LISTEN) frame.addView(remoteMode() ? remoteViews.listeningPlayer() : listeningPlayer(), shell.size(-1, -2));
            else if (remoteMode()) remoteViews.mini(frame);
            else {
                PlaybackService.State state = playback();
                if (state != null && state.track != null) frame.addView(miniPlayer(state), shell.size(-1, miniPlayerHeightDp()));
            }
            if (!wide) frame.addView(navigation(false), shell.size(-1, 55));
        }
        setContentView(root);
        applyPlaybackBars(root, immersive);
        if (pageScroll != null && scrollY > 0) {
            ScrollView restored = pageScroll;
            restored.post(() -> { if (restored == pageScroll) restored.scrollTo(0,scrollY); });
        }
        View defaultFocus = root.findViewWithTag("navigation-" + screen);
        if (defaultFocus == null) defaultFocus = root.findViewWithTag(showingNowLyrics() ? "now-action-lyrics"
                : screen == NOW ? "now-back" : "shell-back");
        if (defaultFocus != null) defaultFocus.setFocusedByDefault(true);
        if (!root.isInTouchMode()) {
            PhysicalRemote.Anchor savedFocus = pageFocus.get(focusPage);
            if (savedFocus == null || !savedFocus.restore(root)) root.restoreDefaultFocus();
        }
        shownPlayback = playbackKey();
        refreshProgress();
    }

    private void applyPlaybackBars(View root, boolean immersive) {
        if (root != shellRoot || closed) return;
        if (!root.isAttachedToWindow()) {
            root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) {
                    view.removeOnAttachStateChangeListener(this);
                    view.post(() -> applyPlaybackBars(view, immersive));
                }
                @Override public void onViewDetachedFromWindow(View view) {}
            });
            return;
        }
        boolean changed = nowSystemImmersive != immersive;
        int appearance = light ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0;
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController controller = root.getWindowInsetsController();
            if (controller != null) {
                int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(light ? mask : 0, mask);
                if (changed) {
                    int bars = android.view.WindowInsets.Type.systemBars();
                    if (immersive) {
                        controller.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                        controller.hide(bars);
                    } else {
                        controller.show(bars);
                        controller.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_DEFAULT);
                    }
                }
                nowSystemImmersive = immersive;
                return;
            }
        }
        if (immersive) appearance |= View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        getWindow().getDecorView().setSystemUiVisibility(appearance);
        if (Build.VERSION.SDK_INT < 30) nowSystemImmersive = immersive;
    }

    private View header() {
        LinearLayout row = shell.row();
        row.setTag("shell-header");
        shellOutputButton = null;
        int control = shellControlDp();
        row.setPadding(shell.dp(largeScreen() ? 21 : 12), 0, shell.dp(largeScreen() ? 14 : 7), 0);
        boolean inner = screen == NOW || screen == DETAIL || screen == DEVICES;
        boolean remote = remoteMode();
        if (inner) {
            View back = shell.iconButton(screen == NOW ? "down" : "back", UiStrings.t("返回"), this::onBackPressed);
            back.setTag(screen == NOW ? "now-back" : "shell-back");
            row.addView(back, shell.size(control, control));
        }
        String title = switch (screen) {
            case FAVORITES -> UiStrings.t("我的最爱");
            case LIBRARY -> remote ? UiStrings.t("电脑曲库") : UiStrings.t("曲库");
            case EFFECTS -> remote ? UiStrings.t("电脑调音台") : UiStrings.t("音效");
            case STUDIO -> remote ? UiStrings.t("电脑数字音乐台") : UiStrings.t("音乐台");
            case NOW -> remote ? UiStrings.t("电脑正在播放") : UiStrings.t("正在播放");
            case DETAIL -> libraryScreen.detailTitle();
            case DEVICES -> UiStrings.t("输出与设备");
            default -> UiStrings.t("聆听室");
        };
        TextView caption = shell.oneLine(title, inner ? 17 : 22, shell.ink, true);
        if (remote) {
            LinearLayout identity = shell.stack();
            identity.setGravity(Gravity.CENTER_VERTICAL);
            identity.setMinimumHeight(shell.dp(control));
            int subtitle = getResources().getConfiguration().fontScale > 1.3f ? 10 : 12;
            caption.setTextSize(shell.textSp(inner ? 15 : 17));
            identity.addView(caption);
            remoteHeader = shell.oneLine("", subtitle, shell.muted, false);
            identity.addView(remoteHeader);
            shell.click(identity, null, this::chooseListeningMode);
            if (wide && screen == LIBRARY) {
                identity.setPaddingRelative(0, 0, shell.dp(8), 0);
                row.addView(identity, new LinearLayout.LayoutParams(-2, -2));
                row.addView(remoteViews.landscapeLibraryTabs(shell), new LinearLayout.LayoutParams(0, -2, 1));
            } else {
                row.addView(identity, shell.weight());
            }
            refreshRemoteHeader();
        } else if (wide && !inner && screen == LIBRARY) {
            row.addView(libraryScreen.landscapeTabs(shell), new LinearLayout.LayoutParams(0, -2, 1));
            View manage = shell.iconButton("folder", UiStrings.t("管理曲库"), libraryScreen::manage);
            manage.setTag("library-manage");
            row.addView(manage, shell.size(control, control));
        } else if (wide && !inner && screen == STUDIO) {
            View modeStrip = studio.landscapeModeStrip(shell);
            if (modeStrip != null) {
                row.addView(modeStrip, new LinearLayout.LayoutParams(-2, -2));
                row.addView(new View(this), new LinearLayout.LayoutParams(0, shell.dp(1), 1));
            } else {
                row.addView(caption, shell.weight());
            }
        } else if (screen == NOW && !remote) {
            nowTabsHolder = buildNowHeaderTabs(shell);
            row.addView(nowTabsHolder, new LinearLayout.LayoutParams(0, -2, 1));
        } else {
            row.addView(caption, shell.weight());
        }
        if (!inner) {
            if (deviceScreen != null) {
                PlayerUi.Icon outputButton = (PlayerUi.Icon) shell.iconButton(deviceScreen.outputIconName(),
                        deviceScreen.outputDescription(), deviceScreen::quickOutputSheet);
                outputButton.setTag("shell-output");
                shellOutputButton = outputButton;
                refreshOutputIndicator();
                row.addView(outputButton, shell.size(control, control));
            }
            View settings = shell.iconButton("settings", UiStrings.t("设置"), this::settings);
            settings.setTag("shell-settings");
            row.addView(settings, shell.size(control, control));
            View search = shell.iconButton("search", UiStrings.t("搜索音乐"), remote ? remoteViews::searchLibrary : libraryScreen::search);
            search.setTag("shell-search");
            row.addView(search, shell.size(control, control));
        } else if (!remote && screen == NOW) {
            View chainBtn = shell.iconButton("chain", UiStrings.t("信号链"), () -> selectNowPage(nowPage == 0 ? 1 : 0));
            chainBtn.setTag("now-header-chain");
            row.addView(chainBtn, shell.size(control, control));
            if (deviceScreen != null) {
                PlayerUi.Icon outBtn = (PlayerUi.Icon) shell.iconButton(deviceScreen.outputIconName(),
                        deviceScreen.outputDescription(), deviceScreen::quickOutputSheet);
                outBtn.setTag("now-header-output");
                shellOutputButton = outBtn;
                refreshOutputIndicator();
                row.addView(outBtn, shell.size(control, control));
            }
            row.addView(shell.iconButton("more", UiStrings.t("更多"), this::nowOptions), shell.size(control, control));
        } else if (!remote && screen != DEVICES) {
            row.addView(shell.iconButton("more", UiStrings.t("更多"), this::nowOptions), shell.size(control, control));
        }
        return row;
    }

    private void nowOptions() {
        if (screen == NOW && remoteMode()) { remoteViews.nowOptions(); return; }
        MusicLibrary.Track track = current();
        if (screen != NOW || track == null) { settings(); return; }
        libraryScreen.trackActions(track, () -> {
            MusicLibrary.Track playing = current();
            return !closed && !remoteMode() && screen == NOW && playing != null && track.id.equals(playing.id);
        });
    }

    private void refreshRemoteHeader() {
        if (remoteHeader == null) return;
        String title = remoteViews.header();
        if (android.text.TextUtils.equals(remoteHeader.getText(), title)) return;
        remoteHeader.setText(title);
        if (remoteHeader.getParent() instanceof LinearLayout identity && identity.getChildAt(0) instanceof TextView caption)
            identity.setContentDescription(caption.getText() + " · " + title);
    }

    private View navigation(boolean vertical) {
        LinearLayout bar = vertical ? shell.stack() : shell.row();
        if (vertical) {
            bar.setGravity(Gravity.CENTER_HORIZONTAL);
            shell.gap(bar, largeScreen() ? 18 : compactLandscape() ? 3 : 12);
        }
        for (int i = 0; i < NAV_NAMES.length; i++) {
            int tab = NAV_SCREENS[i];
            boolean selected = tab == screen || ((screen == NOW || screen == DETAIL) && tab == backScreen);
            int ink = selected ? shell.accent : shell.muted;
            LinearLayout nav = shell.stack(); nav.setGravity(Gravity.CENTER);
            nav.addView(shell.icon(NAV_ICONS[i], ink), shell.size(largeScreen() ? 59 : 44, largeScreen() ? 48 : compactLandscape() ? 26 : 33));
            String name = UiStrings.t(NAV_NAMES[i]);
            TextView label = shell.label(name, 11, ink, selected);
            label.setGravity(Gravity.CENTER);
            nav.addView(label, shell.size(-1, -2));
            nav.setSelected(selected); shell.click(nav, name, () -> navigate(tab));
            nav.setTag("navigation-" + tab);
            int tabHeight = Math.min(largeScreen() ? 83 : compactLandscape() ? 50 : 58,
                    Math.max(48, (usableHeightDp - (compactLandscape() ? 6 : 24)) / NAV_NAMES.length));
            if (vertical && largeScreen()) {
                LinearLayout.LayoutParams target = shell.size(-1, tabHeight);
                target.setMargins(shell.dp(8), 0, shell.dp(8), 0);
                bar.addView(nav, target);
            } else bar.addView(nav, vertical ? shell.size(-1, tabHeight) : new LinearLayout.LayoutParams(0, -1, 1));
        }
        if (!vertical || usableHeightDp >= 196) return bar;
        ScrollView shortRail = new ScrollView(this);
        shortRail.setVerticalScrollBarEnabled(false);
        shortRail.addView(bar, new ScrollView.LayoutParams(-1, -2));
        return shortRail;
    }

    private View miniPlayer(PlaybackService.State actual) {
        int control = shellControlDp();
        int cover = largeScreen() ? 50 : 37;
        MusicLibrary.Track track = actual.track;
        LinearLayout strip = shell.row();
        strip.setBackgroundColor(light ? shell.raised : shell.panel);
        strip.setPadding(shell.dp(12), 0, shell.dp(5), 0);
        LinearLayout open = shell.row();
        open.setTag("local-now-entry");
        open.setMinimumHeight(shell.dp(control));
        open.addView(artwork(track, false), shell.size(cover, cover)); shell.gap(open, 8);
        LinearLayout labels = shell.stack();
        labels.addView(shell.oneLine(playbackDisplayTitle(track), 14, shell.ink, true));
        String localState = localPlaybackLabel(actual);
        labels.addView(shell.oneLine(track.displayArtist().isEmpty() ? localState
                : track.displayArtist() + " · " + localState, 11, shell.muted, false));
        open.addView(labels, shell.weight());
        shell.click(open, UiStrings.t("展开正在播放"), () -> navigate(NOW));
        strip.addView(open, shell.weight());
        if (phoneCastState() != null || !actual.preparing || actual.paused) {
            boolean playing = localActionPlaying(actual);
            strip.addView(shell.iconButton(playing ? "pause" : "play", playing ? UiStrings.t("暂停") : UiStrings.t("播放"), this::toggle),
                    shell.size(control, control));
        }
        if (wide) {
            boolean shuffle = actual.shuffle;
            strip.addView(modeButton(shell, "shuffle", shuffle ? UiStrings.t("关闭随机播放") : UiStrings.t("开启随机播放"), shuffle,
                    () -> { if (service != null) service.setShuffle(!service.state().shuffle); }), shell.size(control, control));
            int repeat = actual.repeat;
            strip.addView(modeButton(shell, repeat == 2 ? "repeatOne" : "repeat", repeatDescription(repeat), repeat != 0,
                    () -> { if (service != null) service.setRepeat((service.state().repeat + 1) % 3); }), shell.size(control, control));
        }
        View cast = shell.iconButton("cast", UiStrings.t("投放"), this::cast);
        cast.setTag("local-mini-cast");
        strip.addView(cast, shell.size(control, control));
        return strip;
    }

    LinearLayout scroll(LinearLayout parent) {
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setVerticalScrollBarEnabled(false);
        pageScroll = scroll;
        LinearLayout inner = ui.stack();
        int inset = ui.dp(wide ? 22 : 17);
        inner.setPadding(inset, ui.dp(9), inset, ui.dp(16));
        scroll.addView(inner, new ScrollView.LayoutParams(-1, -2));
        parent.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        return inner;
    }

    private void listen() {
        LinearLayout page = scroll(content);
        int pageWidth = Math.max(1, contentWidthDp() - 44);
        boolean paired = NowPlayingViewport.useColumns(wide, pageWidth);
        boolean large = paired && largeScreen();

        LinearLayout console = ui.stack();
        console.setTag("listen-room-controls");
        renderListeningControls(console, paired || pageWidth >= 340);
        if (paired) NowPlayingViewport.addWideContent(page, console, ui, pageWidth, -2);
        else page.addView(console);
        ui.gap(page, 14);

        LinearLayout recentArea = page, playlistArea = page;
        int recentHeight = large ? NowPlayingViewport.largeRecentRowDp(contentHeightDp()) : 56;
        if (paired) {
            LinearLayout row = ui.row();
            row.setGravity(Gravity.TOP);
            row.setTag("listen-wide-sections");
            recentArea = ui.stack();
            recentArea.setTag("listen-wide-recents");
            playlistArea = ui.stack();
            row.addView(recentArea, new LinearLayout.LayoutParams(0, -2, 1.15f));
            ui.gap(row, 22);
            row.addView(playlistArea, ui.weight());
            NowPlayingViewport.addWideContent(page, row, ui, pageWidth, -2);
        }
        List<MusicLibrary.Track> recent = library.recent(large ? NowPlayingViewport.largeRecentLimit(contentHeightDp()) : 6);
        listeningHeading(recentArea, UiStrings.t("最近播放"), recent.isEmpty() ? null : libraryScreen::showRecent, null, null);
        if (recent.isEmpty()) hint(recentArea, UiStrings.t("暂无最近播放，可在曲库中选择本地或文件夹音乐开始聆听。"));
        else if (paired) for (MusicLibrary.Track track : recent) addWideRecent(recentArea, track, recentHeight);
        else libraryScreen.tiles(recentArea, recent, Math.min(6, recent.size()), false, this::playAlbumFrom);

        List<MusicLibrary.Playlist> playlists = library.playlists(5);
        listeningHeading(playlistArea, UiStrings.t("我的歌单"), playlists.size() > 4 ? libraryScreen::openPlaylists : null,
                UiStrings.t("新建歌单"), libraryScreen::newPlaylist,
                paired ? (Math.min(pageWidth, NowPlayingViewport.MAX_WIDE_CONTENT_DP) - 22) / 2 : pageWidth);
        if (playlists.isEmpty()) hint(playlistArea, UiStrings.t("暂无歌单"));
        else for (int index = 0; index < Math.min(4, playlists.size()); index++) libraryScreen.playlistRow(playlistArea, playlists.get(index));
    }

    private void renderListeningControls(LinearLayout parent, boolean horizontal) {
        LinearLayout row = horizontal ? ui.row() : ui.stack();
        row.setGravity(Gravity.TOP);
        String outIcon = deviceScreen != null ? deviceScreen.outputIconName() : "speaker";
        String outVal = output();
        String playWayVal = ListeningMode.playWayLabel(this);
        String styleVal = ListeningMode.styleLabel(this);
        addListenSettingCard(row, horizontal, "listen-card-output", outIcon, UiStrings.t("输出"), outVal,
                () -> { if (deviceScreen != null) deviceScreen.quickOutputSheet(); });
        ui.gap(row, 8);
        addListenSettingCard(row, horizontal, "listen-card-playway", "studio", UiStrings.t("播放方式"), playWayVal,
                () -> ListeningMode.choosePlayWay(this, this::applyListeningStyleChange));
        ui.gap(row, 8);
        addListenSettingCard(row, horizontal, "listen-card-style", "listen", UiStrings.t("听音风格"), styleVal,
                () -> ListeningMode.chooseStyle(this, this::applyListeningStyleChange));
        parent.addView(row);
    }

    private void addListenSettingCard(LinearLayout row, boolean horizontal, String tag, String iconName,
                                      String label, String value, Runnable onClick) {
        LinearLayout card = ui.stack();
        card.setTag(tag);
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        card.setBackground(ui.box(ui.panel, 14, true));
        LinearLayout head = ui.row();
        head.addView(ui.icon(iconName, ui.accent), ui.size(16, 16));
        ui.gap(head, 5);
        head.addView(ui.oneLine(label, 11, ui.muted, true), ui.weight());
        card.addView(head);
        ui.gap(card, 6);
        card.addView(ui.oneLine(value, 13, ui.ink, true));
        ui.click(card, label + " · " + value, onClick);
        if (horizontal) row.addView(card, new LinearLayout.LayoutParams(0, -2, 1));
        else row.addView(card, ui.size(-1, -2));
    }

    private void addWideRecent(LinearLayout parent, MusicLibrary.Track track, int height) {
        boolean large = height > 54;
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(height));
        row.setTag("listen-recent-" + track.id);
        int imageSize = height - (large ? 14 : 12);
        row.addView(artwork(track, false), ui.size(imageSize, imageSize));
        ui.gap(row, large ? 14 : 10);
        LinearLayout text = ui.stack();
        text.addView(ui.oneLine(track.title, large ? 19 : 15, ui.ink, true));
        if (!track.displayArtist().isEmpty()) text.addView(ui.oneLine(track.displayArtist(), large ? 14 : 12, ui.muted, false));
        row.addView(text, ui.weight());
        ui.click(row, track.title, () -> playAlbumFrom(track));
        parent.addView(row, ui.size(-1, -2));
    }

    void listeningHeading(LinearLayout parent, String title, Runnable all, String createLabel, Runnable create) {
        listeningHeading(parent, title, all, createLabel, create, contentWidthDp() - (wide ? 44 : 34));
    }

    private void listeningHeading(LinearLayout parent, String title, Runnable all, String createLabel, Runnable create, int availableDp) {
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(48));
        TextView heading = ui.label(title, 18, ui.ink, true);
        row.addView(heading, ui.weight());
        parent.addView(row);
        TextView createButton = null;
        if (create != null) {
            createButton = listeningHeadingAction("＋ " + UiStrings.t("新建"), createLabel, ui.accent, create);
            row.addView(createButton, ui.size(-2, 48));
        }
        if (all != null) {
            String label = UiStrings.t("查看全部");
            TextView action = listeningHeadingAction(label, title + " · " + label, ui.muted, all);
            int available = ui.dp(availableDp);
            LinearLayout actions = row;
            if (createButton != null && headingWidth(heading) + headingWidth(createButton) + headingWidth(action) > available) {
                actions = ui.row();
                actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                parent.addView(actions);
            }
            actions.addView(action, ui.size(-2, 48));
        }
    }

    private TextView listeningHeadingAction(String label, String description, int color, Runnable action) {
        TextView button = ui.label(label, 13, color, false);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(ui.dp(48));
        button.setPaddingRelative(ui.dp(8), 0, ui.dp(8), 0);
        ui.click(button, description, action);
        return button;
    }

    private static int headingWidth(TextView view) {
        return Math.max(view.getMinWidth(), (int) Math.ceil(view.getPaint().measureText(view.getText().toString()))
                + view.getPaddingLeft() + view.getPaddingRight());
    }

    private View listeningPlayer() {
        PlaybackService.State state = playback();
        MusicLibrary.Track track = state == null ? null : state.track;
        LinearLayout card = shell.row();
        card.setTag("listening-player");
        boolean compact = compactLandscape();
        int control = shellControlDp();
        int cover = largeScreen() ? 52 : compact ? 34 : 42;
        int padding = compact ? 0 : largeScreen() ? 7 : 5;
        card.setMinimumHeight(shell.dp(listeningBarHeightDp()));
        card.setPaddingRelative(shell.dp(13), shell.dp(padding), shell.dp(9), shell.dp(padding));
        card.setBackgroundColor(shell.panel);
        LinearLayout open = shell.row();
        open.setTag("local-now-entry");
        open.setMinimumHeight(shell.dp(Math.max(control, compact ? 48 : 52)));
        View icon = track == null ? shell.icon("music", shell.muted) : artwork(track, false);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        open.addView(icon, shell.size(cover, cover));
        shell.gap(open, 10);
        LinearLayout words = shell.stack();
        words.addView(shell.oneLine(UiStrings.t("正在播放"), 11, shell.muted, false));
        words.addView(shell.oneLine(track == null ? UiStrings.t("未在播放") : playbackDisplayTitle(track), 15, shell.ink, true));
        if (!compact && track != null && !track.displayArtist().isEmpty())
            words.addView(shell.oneLine(track.displayArtist(), 11, shell.muted, false));
        open.addView(words, shell.weight());
        card.addView(open, shell.weight());
        if (track != null) {
            shell.click(open, UiStrings.t("展开正在播放"), () -> navigate(NOW));
            if (phoneCastState() != null || !state.preparing || state.paused) {
                card.addView(shell.disc(localActionPlaying(state), () -> {
                    MusicLibrary.Track selected = current();
                    if (selected != null && track.id.equals(selected.id)) toggle();
                }), shell.size(control, control));
            }
        } else {
            boolean empty = !library.hasTracks();
            String label = empty ? UiStrings.t("添加本机音乐") : UiStrings.t("打开音乐库");
            card.addView(shell.iconButton(empty ? "plus" : "library", label,
                    empty ? libraryScreen::manage : () -> navigate(LIBRARY)), shell.size(control, control));
        }
        return card;
    }

    private static String playbackDisplayTitle(MusicLibrary.Track track) {
        if (track.album.trim().isEmpty()) return track.title;
        for (String separator : new String[]{" - ", " – ", " — "}) {
            String prefix = track.album + separator;
            if (track.title.startsWith(prefix)) {
                String movement = track.title.substring(prefix.length()).trim();
                if (!movement.isEmpty()) return movement;
            }
        }
        return track.title;
    }

    private String localPlaybackLabel(PlaybackService.State state) {
        if (phoneCastState() != null) return localActionPlaying(state) ? UiStrings.t("投放进行中") : UiStrings.t("已暂停");
        if (state.paused) return UiStrings.t("本机已暂停");
        if (state.preparing) return UiStrings.t("本机正在处理");
        return state.playing ? UiStrings.t("正在聆听") : UiStrings.t("本机待播放");
    }

    private boolean localActionPlaying(PlaybackService.State state) {
        if (casting != null && casting.active()) return !casting.isPaused();
        MobileRtaNet.State transfer = phoneCastState();
        return transfer != null ? transfer.phase != MobileRtaNet.Phase.PAUSED : state != null && state.playing;
    }

    private void nowPlaying() {
        PlaybackService.State state = playback();
        MusicLibrary.Track track = casting != null && casting.active() && casting.track() != null
                ? casting.track() : current();
        if (track == null) track = current();
        lyrics.detachInline();

        int pageWidthPx = Math.max(getResources().getDisplayMetrics().widthPixels - (wide ? shell.dp(railWidthDp()) : 0), shell.dp(280));
        final int[] pageWidth = {pageWidthPx};

        LinearLayout pagesRow = ui.row();
        pagesRow.setLayoutParams(new android.widget.FrameLayout.LayoutParams(-2, -1));

        LinearLayout leftPage = ui.stack();
        leftPage.setTag("now-page-chain");
        LinearLayout centerPage = ui.stack();
        centerPage.setTag("now-page-player");
        LinearLayout rightPage = ui.stack();
        rightPage.setTag("now-page-lyrics");

        buildNowLeftPage(leftPage, state, track);
        buildNowCenterPage(centerPage, state, track);
        buildNowRightPage(rightPage, track);

        pagesRow.addView(leftPage, new LinearLayout.LayoutParams(pageWidth[0], -1));
        pagesRow.addView(centerPage, new LinearLayout.LayoutParams(pageWidth[0], -1));
        pagesRow.addView(rightPage, new LinearLayout.LayoutParams(pageWidth[0], -1));

        int touchSlop = android.view.ViewConfiguration.get(this).getScaledTouchSlop();
        nowPager = new android.widget.HorizontalScrollView(this) {
            private float downX, downY;
            private boolean horizontal;
            @Override public boolean onInterceptTouchEvent(android.view.MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN -> {
                        downX = ev.getX();
                        downY = ev.getY();
                        horizontal = false;
                        super.onInterceptTouchEvent(ev);
                        return false;
                    }
                    case android.view.MotionEvent.ACTION_MOVE -> {
                        float dx = Math.abs(ev.getX() - downX);
                        float dy = Math.abs(ev.getY() - downY);
                        if (dx > touchSlop && dx > dy * 1.35f) horizontal = true;
                        return horizontal || super.onInterceptTouchEvent(ev);
                    }
                }
                return super.onInterceptTouchEvent(ev);
            }
            @Override public void fling(int velocityX) {
                int target = nowPage;
                if (velocityX > 450) target = Math.min(2, nowPage + 1);
                else if (velocityX < -450) target = Math.max(0, nowPage - 1);
                else {
                    int w = Math.max(1, pageWidth[0]);
                    target = Math.max(0, Math.min(2, (getScrollX() + w / 2) / w));
                }
                final int snapTarget = target;
                post(() -> selectNowPage(snapTarget));
            }
            @Override public boolean onTouchEvent(android.view.MotionEvent ev) {
                int action = ev.getActionMasked();
                boolean handled = super.onTouchEvent(ev);
                if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                    int w = Math.max(1, pageWidth[0]);
                    int curScroll = getScrollX();
                    int centerStart = nowPage * w;
                    int delta = curScroll - centerStart;
                    int target = Math.abs(delta) > w / 5
                            ? (delta > 0 ? Math.min(2, nowPage + 1) : Math.max(0, nowPage - 1))
                            : Math.max(0, Math.min(2, (curScroll + w / 2) / w));
                    final int snapTarget = target;
                    post(() -> selectNowPage(snapTarget));
                }
                return handled;
            }
        };
        nowPager.setOnScrollChangeListener((v, sx, sy, osx, osy) -> {
            int w = Math.max(1, pageWidth[0]);
            int visual = Math.max(0, Math.min(2, (sx + w / 2) / w));
            updateNowHeaderTabs(visual);
        });
        nowPager.setHorizontalScrollBarEnabled(false);
        nowPager.setFillViewport(true);
        nowPager.addView(pagesRow);
        nowPager.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            if (w > 0 && w != pageWidth[0]) {
                pageWidth[0] = w;
                leftPage.setLayoutParams(new LinearLayout.LayoutParams(w, -1));
                centerPage.setLayoutParams(new LinearLayout.LayoutParams(w, -1));
                rightPage.setLayoutParams(new LinearLayout.LayoutParams(w, -1));
                nowPager.post(() -> nowPager.scrollTo(nowPage * w, 0));
            }
        });
        content.addView(nowPager, new LinearLayout.LayoutParams(-1, -1));
        nowPager.post(() -> {
            int w = nowPager.getWidth() > 0 ? nowPager.getWidth() : pageWidth[0];
            nowPager.scrollTo(nowPage * w, 0);
        });
    }

    private LinearLayout buildNowHeaderTabs(PlayerUi p) {
        LinearLayout bar = p.row();
        bar.setGravity(Gravity.CENTER);
        String[] labels = {UiStrings.t("信号链·信息"), UiStrings.t("正在播放"), UiStrings.t("歌词")};
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            if (i > 0) p.gap(bar, 4);
            TextView tab = p.pill(labels[i], nowPage == idx, () -> selectNowPage(idx));
            tab.setTextSize(12);
            tab.setPadding(p.dp(9), p.dp(4), p.dp(9), p.dp(4));
            tab.setMinHeight(p.dp(30));
            tab.setTag("now-tab-" + idx);
            bar.addView(tab);
        }
        return bar;
    }

    void selectNowPage(int target) {
        int clamped = Math.max(0, Math.min(2, target));
        nowPage = clamped;
        if (nowPager != null) {
            int w = nowPager.getWidth();
            if (w > 0) nowPager.smoothScrollTo(clamped * w, 0);
        }
        updateNowHeaderTabs(clamped);
    }

    private void updateNowHeaderTabs(int activeIndex) {
        if (nowTabsHolder != null && shell != null) {
            int tabIdx = 0;
            for (int i = 0; i < nowTabsHolder.getChildCount(); i++) {
                View child = nowTabsHolder.getChildAt(i);
                if (child instanceof TextView tv) {
                    boolean active = tabIdx++ == activeIndex;
                    tv.setBackground(shell.box(active ? shell.accent : shell.field, 999, false));
                    tv.setTextColor(active ? shell.onAccent : shell.copy);
                    tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                }
            }
        }
    }

    private void buildNowLeftPage(LinearLayout container, PlaybackService.State state, MusicLibrary.Track track) {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout body = ui.stack();
        int pad = ui.dp(wide ? 24 : 16);
        body.setPadding(pad, ui.dp(10), pad, ui.dp(20));

        // 1. Track Basic Info & 10-Category summary card
        LinearLayout infoCard = ui.card();
        LinearLayout head = ui.row();
        head.addView(artwork(track, false), ui.size(56, 56));
        ui.gap(head, 12);
        LinearLayout titleCol = ui.stack();
        titleCol.addView(ui.oneLine(track == null ? UiStrings.t("未选择曲目") : playbackDisplayTitle(track), 16, ui.ink, true));
        titleCol.addView(ui.oneLine(track == null ? "" : credit(track), 12, ui.muted, false));
        head.addView(titleCol, ui.weight());
        if (track != null) {
            infoCard.addView(head);
            ui.gap(infoCard, 10);
            ui.rule(infoCard);
            ui.gap(infoCard, 8);
            addBasicInfoRow(infoCard, UiStrings.t("音频规格"), format(track));
            if (!track.album.isEmpty()) addBasicInfoRow(infoCard, UiStrings.t("专辑"), track.displayAlbum());
            if (!track.sourceName.isEmpty()) addBasicInfoRow(infoCard, UiStrings.t("来源文件"), track.sourceName);
            if (track.durationMs > 0) addBasicInfoRow(infoCard, UiStrings.t("时长"), time(track.durationMs));

            TrackTaxonomyService.Result tax = TrackTaxonomyService.cached(this, track.id);
            if (tax != null && !tax.isEmpty()) {
                ui.gap(infoCard, 6);
                ui.rule(infoCard);
                ui.gap(infoCard, 6);
                infoCard.addView(ui.label(UiStrings.t("AI 10 大类资料摘要"), 12, ui.accent, true));
                for (TrackTaxonomyService.Slot slot : TrackTaxonomyService.SLOTS) {
                    String val = tax.fields.getOrDefault(slot.label, "");
                    if (!val.isEmpty()) addBasicInfoRow(infoCard, slot.label, val);
                }
            }
            ui.gap(infoCard, 10);
            infoCard.addView(ui.chip(UiStrings.t("曲目详情与 AI 10 大类补完"), true, () -> metadataPanel.track(track)),
                    ui.size(-1, -2));
        } else {
            infoCard.addView(ui.label(UiStrings.t("开始播放后，这里会显示当前歌曲基础信息与实时信号链。"), 13, ui.muted, false));
        }
        body.addView(infoCard);
        ui.gap(body, 12);

        // 2. Live Signal Chain Card
        SignalChainCard.renderInline(this, body, ui, state);

        sv.addView(body, new ScrollView.LayoutParams(-1, -2));
        container.addView(sv, new LinearLayout.LayoutParams(-1, -1));
    }

    private void addBasicInfoRow(LinearLayout parent, String label, String value) {
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(3), 0, ui.dp(3));
        row.addView(ui.label(label, 12, ui.muted, false), ui.size(72, -2));
        row.addView(ui.label(value, 12, ui.ink, false), ui.weight());
        parent.addView(row);
    }

    private void buildNowRightPage(LinearLayout container, MusicLibrary.Track track) {
        LinearLayout bar = ui.row();
        int pad = ui.dp(wide ? 22 : 16);
        bar.setPadding(pad, ui.dp(6), pad, ui.dp(4));
        if (track != null) {
            TextView aiBtn = ui.pill(UiStrings.t("AI 翻译/音译"), false, () -> lyrics.aiMenu(track));
            aiBtn.setTag("now-lyrics-ai-btn");
            bar.addView(aiBtn);
            ui.gap(bar, 6);
            TextView sourceBtn = ui.pill(UiStrings.t("封面与歌词"), false, () -> CoverLyricsModal.show(this, track, 1));
            bar.addView(sourceBtn);
            ui.gap(bar, 6);
        }
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, ui.dp(1), 1));
        TextView cfgBtn = ui.pill(UiStrings.t("歌词设置"), false, lyrics::showGlobalSettings);
        bar.addView(cfgBtn);
        container.addView(bar, ui.size(-1, -2));
        lyrics.embed(container, track);
    }

    private void buildNowCenterPage(LinearLayout container, PlaybackService.State state, MusicLibrary.Track track) {
        ImageView cover = artwork(track, false);
        if (track != null) {
            ui.click(cover, UiStrings.t("封面与歌词 · 选择刮削封面或歌词"), () -> CoverLyricsModal.show(this, track));
        }
        LinearLayout info = nowPlayingBodyInto(container, cover);
        boolean sideBySide = NowPlayingViewport.usePlayerColumns(wide, contentWidthDp());
        boolean large = sideBySide && largeScreen();
        boolean expansive = expansiveNowPlaying();
        LinearLayout headline = ui.row();
        int titleSize = expansive ? 42 : large ? 34 : sideBySide ? 25 : 30;
        TextView title = ui.label(track == null ? UiStrings.t("未在播放") : playbackDisplayTitle(track), titleSize, ui.ink, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        headline.addView(title, ui.weight());
        if (track != null) {
            boolean favorite = library.isFavorite(track.id);
            PlayerUi.Icon heart = ui.icon(favorite ? "heartFill" : "heart", favorite ? 0xffea9e95 : ui.copy);
            ui.click(heart, favorite ? UiStrings.t("取消喜欢") : UiStrings.t("喜欢这首歌"), () -> library.toggleFavorite(track.id));
            heart.setTag("now-favorite");
            headline.addView(heart, ui.size(48, 48));
            MusicLibrary.Track finalTrack = track;
            View playlist = ui.iconButton("playlistAdd", UiStrings.t("添加到歌单"), () -> libraryScreen.addToPlaylist(finalTrack));
            playlist.setTag("now-playlist");
            headline.addView(playlist, ui.size(48, 48));
        }
        info.addView(headline); ui.gap(info, 7);
        TextView subtitle = ui.oneLine(track == null ? UiStrings.t("从音乐库选择歌曲") : credit(track), expansive ? 20 : large ? 17 : 14, ui.muted, false);
        if (track != null) {
            MusicLibrary.Track albumTrack = track;
            ui.click(subtitle, UiStrings.t("查看专辑"), () -> libraryScreen.openAlbum(albumTrack));
        }
        info.addView(subtitle); ui.gap(info, 8);
        TextView source = ui.label(track == null ? UiStrings.t("Android 系统音频") : format(track), large ? 14 : 12, ui.accent, false);
        source.setTypeface(Typeface.MONOSPACE);
        ui.click(source, UiStrings.t("信号链"), () -> selectNowPage(0));
        info.addView(source);
        NowPlayingViewport.space(info, ui.dp(9), 1);
        seek = new SeekBar(this);
        seek.setMax(1000); seek.setContentDescription(UiStrings.t("播放进度")); seek.setEnabled(track != null);
        seek.setTag("now-seek");
        seek.setProgressTintList(ColorStateList.valueOf(ui.accent)); seek.setThumbTintList(ColorStateList.valueOf(ui.accent));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(ui.line)); seek.setPadding(0, 0, 0, 0);
        FrameLayout waveformArea = new FrameLayout(this);
        waveform = new PlaybackWaveform(ui);
        waveformArea.addView(waveform, new FrameLayout.LayoutParams(-1, -1));
        waveformArea.addView(seek, new FrameLayout.LayoutParams(-1, -1));
        info.addView(waveformArea, ui.size(-1, expansive ? 64 : large ? 54 : sideBySide ? 42 : 35));
        if (track != null) requestWaveform(track);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar view, int value, boolean user) {
                if (waveform != null) waveform.position(value);
                PlaybackService.State actual = playback();
                if (user && (actual != null || (casting != null && casting.active()))) {
                    long position = playbackDuration(actual) * value / 1000;
                    if (clockPosition != null) clockPosition.setText(time(position));
                    if (!seeking && view.isFocused() && !view.isInTouchMode()) seekPlayback(position);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar view) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar view) {
                PlaybackService.State actual = playback();
                if (actual != null || (casting != null && casting.active())) {
                    seekPlayback(playbackDuration(actual) * view.getProgress() / 1000);
                }
                seeking = false;
            }
        });
        LinearLayout clocks = ui.row();
        clockPosition = ui.label("00:00", large ? 15 : 12, ui.muted, false); clockPosition.setTypeface(Typeface.MONOSPACE);
        clockDuration = ui.label("00:00", large ? 15 : 12, ui.muted, false); clockDuration.setTypeface(Typeface.MONOSPACE);
        clocks.addView(clockPosition, ui.weight()); clocks.addView(clockDuration); info.addView(clocks);

        LinearLayout actions = nowPlayingActionsBody(info);
        if (actions == info) NowPlayingViewport.space(info, ui.dp(5), .55f);
        else ui.rule(actions);
        LinearLayout buttons = ui.row();
        buttons.setTag("now-transport");
        control(buttons, "shuffle", UiStrings.t("随机播放"), state != null && state.shuffle,
                () -> { if (service != null) service.setShuffle(!service.state().shuffle); });
        control(buttons, "prev", UiStrings.t("上一首"), false, () -> stepLocal(false));
        View toggle = shell.disc(playing(), this::toggle);
        toggle.setTag("now-transport-toggle");
        int playSize = expansive ? 96 : large ? 76 : 57;
        buttons.addView(toggle, ui.size(playSize, playSize));
        control(buttons, "next", UiStrings.t("下一首"), false, () -> stepLocal(true));
        int repeat = state == null ? 0 : state.repeat;
        control(buttons, repeat == 2 ? "repeatOne" : "repeat", repeat == 0 ? UiStrings.t("循环关闭") : repeat == 1 ? UiStrings.t("列表循环") : UiStrings.t("单曲循环"),
                repeat != 0, () -> { if (service != null) service.setRepeat((service.state().repeat + 1) % 3); });
        actions.addView(buttons);
        nowStatus = ui.label("", large ? 14 : 12, ui.muted, false);
        nowStatus.setGravity(Gravity.CENTER);
        actions.addView(nowStatus);
        ui.gap(actions, 4);
        TextView swipeHint = ui.label(UiStrings.t("← 右滑信号链与信息  ·  点击封面更换封面/歌词  ·  左滑歌词 →"), 11, ui.muted, false);
        swipeHint.setGravity(Gravity.CENTER);
        actions.addView(swipeHint);
    }

    private LinearLayout nowPlayingBodyInto(LinearLayout hostContainer, ImageView cover) {
        cover.setId(NowPlayingViewport.COVER_VIEW_ID);
        if (!NowPlayingViewport.usePlayerColumns(wide, contentWidthDp())) {
            NowPlayingViewport viewport = new NowPlayingViewport(this, ui, cover);
            pageScroll = viewport;
            hostContainer.addView(viewport, ui.size(-1, -1));
            NowPlayingViewport.space(viewport.body, ui.dp(10), 1.2f);
            return viewport.body;
        }
        LinearLayout columns = ui.row();
        boolean large = largeScreen();
        columns.setTag("now-wide-columns");
        int inset = large ? Math.min(48, Math.max(22, contentWidthDp() / 50)) : 12;
        columns.setPaddingRelative(ui.dp(inset), 0, ui.dp(inset), 0);
        hostContainer.addView(columns, ui.size(-1, -1));
        FrameLayout jacket = new FrameLayout(this);
        jacket.setTag("now-cover-column");
        columns.addView(jacket, new LinearLayout.LayoutParams(0, -1, .46f));
        FrameLayout artworkSpace = new FrameLayout(this);
        artworkSpace.setTag("now-artwork-space");
        jacket.addView(artworkSpace, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams square = new FrameLayout.LayoutParams(ui.dp(120), ui.dp(120), Gravity.CENTER);
        artworkSpace.addView(cover, square);
        artworkSpace.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int size = NowPlayingViewport.wideCoverSize(right - left, bottom - top, ui.dp(large ? 14 : 8));
            if (square.width != size || square.height != size) {
                square.width = square.height = size;
                cover.setLayoutParams(square);
            }
        });
        LinearLayout pane = ui.stack();
        columns.addView(pane, new LinearLayout.LayoutParams(0, -1, .54f));
        NowPlayingViewport controls = new NowPlayingViewport(this, ui, null, large);
        pageScroll = controls;
        pane.addView(controls, new LinearLayout.LayoutParams(-1, 0, 1));
        NowPlayingViewport.space(controls.body, ui.dp(3), .55f);
        return controls.body;
    }

    void importLocalLyricsFor(MusicLibrary.Track track) {
        if (lyrics != null && track != null) lyrics.pick(track);
    }

    void openLyricsAiFor(MusicLibrary.Track track) {
        if (lyrics != null && track != null) {
            if (screen == NOW && !remoteMode()) selectNowPage(2);
            lyrics.aiMenu(track);
        }
    }

    void reloadLyricsFor(String trackId) {
        if (lyrics != null && trackId != null) lyrics.choiceChanged(trackId);
    }

    private void addLocalNowActions(LinearLayout actions) {
        // Legacy bottom 4 buttons removed in favor of 3-screen swipe & top-right Signal Chain/Output buttons.
    }

    LinearLayout nowPlayingBody(ImageView cover) {
        cover.setId(NowPlayingViewport.COVER_VIEW_ID);
        if (!NowPlayingViewport.usePlayerColumns(wide, contentWidthDp())) {
            NowPlayingViewport viewport = new NowPlayingViewport(this, ui, cover);
            pageScroll = viewport;
            content.addView(viewport, ui.size(-1, -1));
            if (wide) {
                viewport.body.setPaddingRelative(viewport.body.getPaddingStart(), 0,
                        viewport.body.getPaddingEnd(), viewport.body.getPaddingBottom());
                LinearLayout corner = ui.row();
                corner.addView(nowCorner(false), ui.size(48, 48));
                View gap = new View(this);
                corner.addView(gap, ui.weight());
                corner.addView(nowCorner(true), ui.size(48, 48));
                viewport.body.addView(corner, 0);
            }
            NowPlayingViewport.space(viewport.body, ui.dp(10), 1.2f);
            return viewport.body;
        }
        LinearLayout columns = ui.row();
        boolean large = largeScreen();
        columns.setTag("now-wide-columns");
        int inset = large ? Math.min(48, Math.max(22, contentWidthDp() / 50)) : 12;
        columns.setPaddingRelative(ui.dp(inset), 0, ui.dp(inset), 0);
        content.addView(columns, ui.size(-1, -1));
        FrameLayout jacket = new FrameLayout(this);
        jacket.setTag("now-cover-column");
        columns.addView(jacket, new LinearLayout.LayoutParams(0, -1, .46f));
        int cornerSize = shellControlDp();
        FrameLayout artworkSpace = new FrameLayout(this);
        artworkSpace.setTag("now-artwork-space");
        FrameLayout.LayoutParams artworkBounds = new FrameLayout.LayoutParams(-1, -1);
        artworkBounds.topMargin = ui.dp(cornerSize + 5);
        jacket.addView(artworkSpace, artworkBounds);
        FrameLayout.LayoutParams square = new FrameLayout.LayoutParams(ui.dp(120), ui.dp(120), Gravity.CENTER);
        artworkSpace.addView(cover, square);
        jacket.addView(nowCorner(false), new FrameLayout.LayoutParams(ui.dp(cornerSize), ui.dp(cornerSize), Gravity.TOP | Gravity.START));
        jacket.addView(nowCorner(true), new FrameLayout.LayoutParams(ui.dp(cornerSize), ui.dp(cornerSize), Gravity.TOP | Gravity.END));
        artworkSpace.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int size = NowPlayingViewport.wideCoverSize(right - left, bottom - top, ui.dp(large ? 14 : 8));
            if (square.width != size || square.height != size) {
                square.width = square.height = size;
                cover.setLayoutParams(square);
            }
        });
        LinearLayout pane = ui.stack();
        columns.addView(pane, new LinearLayout.LayoutParams(0, -1, .54f));
        boolean inline = showingNowLyrics();
        LinearLayout body;
        if (inline) {
            body = ui.stack();
            body.setPaddingRelative(ui.dp(18), 0, ui.dp(18), 0);
            pane.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            NowPlayingViewport controls = new NowPlayingViewport(this, ui, null, large);
            pageScroll = controls;
            pane.addView(controls, new LinearLayout.LayoutParams(-1, 0, 1));
            NowPlayingViewport.space(controls.body, ui.dp(3), .55f);
            body = controls.body;
        }
        if (inline || !large && NowPlayingViewport.pinActions(contentHeightDp())) {
            LinearLayout footer = ui.stack();
            footer.setTag("now-wide-actions-footer");
            footer.setPadding(ui.dp(inline ? 18 : 22), 0, ui.dp(inline ? 18 : 22), ui.dp(6));
            if (inline) ui.rule(footer);
            pane.addView(footer, ui.size(-1, -2));
        }
        return body;
    }

    boolean expansiveNowPlaying() {
        return screen == NOW && wide && contentWidthDp() >= 1450 && contentHeightDp() >= 680;
    }

    private View nowCorner(boolean more) {
        View button = ui.iconButton(more ? "more" : "back", UiStrings.t(more ? "更多" : "返回"),
                more ? this::nowOptions : this::onBackPressed);
        button.setTag(more ? "now-more" : "now-back");
        button.setBackground(ui.box(ui.panel, 12, true));
        return button;
    }

    LinearLayout nowPlayingActionsBody(LinearLayout body) {
        View footer = content.findViewWithTag("now-wide-actions-footer");
        return footer instanceof LinearLayout ? (LinearLayout) footer : body;
    }

    private static String repeatDescription(int repeat) {
        return repeat == 0 ? UiStrings.t("顺序播放，切换列表循环") : repeat == 1 ? UiStrings.t("列表循环，切换单曲循环") : UiStrings.t("单曲循环，切换顺序播放");
    }
    private View modeButton(PlayerUi palette, String icon, String title, boolean selected, Runnable command) {
        PlayerUi.Icon button = palette.icon(icon, selected ? palette.accent : palette.copy);
        palette.click(button, title, command);
        button.setSelected(selected);
        return button;
    }
    private void control(LinearLayout row, String icon, String title, boolean active, Runnable command) {
        PlayerUi.Icon view = ui.icon(icon, active ? ui.accent : ui.copy);
        ui.click(view, title, command);
        view.setTag("now-transport-" + (icon.equals("repeatOne") ? "repeat" : icon));
        row.addView(view, new LinearLayout.LayoutParams(0, ui.dp(expansiveNowPlaying() ? 78 : largeScreen() ? 68 : 53), 1));
    }

    private void requestWaveform(MusicLibrary.Track track) {
        WaveformKey key = new WaveformKey(track.uri, track.cueStart75, track.cueEnd75);
        waveformKey = key;
        float[] cached = waveforms.get(key);
        if (cached != null) {
            displayWaveform(cached);
            return;
        }
        if (!pendingWaveforms.add(key)) return;
        analysis.execute(() -> {
            float[] measured;
            try { measured = PlaybackWaveform.extract(track, this, audio, getCacheDir()); }
            catch (Exception | LinkageError ignored) { measured = new float[0]; }
            float[] result = measured;
            main.post(() -> {
                pendingWaveforms.remove(key);
                if (closed) return;
                waveforms.put(key, result);
                if (key.equals(waveformKey)) displayWaveform(result);
            });
        });
    }

    private void displayWaveform(float[] measured) {
        if (seek == null || waveform == null || measured.length == 0) return;
        waveform.data(measured);
        waveform.position(seek.getProgress());
        seek.getProgressDrawable().mutate().setAlpha(0);
    }

    record NowAction(String icon, String title, Runnable command) {}

    void addNowActions(LinearLayout parent, NowAction... actions) {
        boolean large = largeScreen();
        LinearLayout row = ui.row();
        row.setTag("now-actions");
        row.setGravity(Gravity.TOP);
        for (NowAction action : actions) {
            LinearLayout cell = ui.stack();
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setMinimumHeight(ui.dp(large ? 67 : 48));
            cell.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
            cell.addView(ui.icon(action.icon(), ui.muted), ui.size(large ? 40 : 29, large ? 34 : 26));
            TextView caption = ui.label(action.title(), large ? 14 : 12, ui.copy, false);
            caption.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            if (Build.VERSION.SDK_INT >= 28) caption.setFallbackLineSpacing(false);
            caption.setMaxLines(2);
            caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
            cell.addView(caption, ui.size(-1, -2));
            ui.click(cell, action.title(), action.command());
            cell.setTag("now-action-" + action.icon());
            if ("lyrics".equals(action.icon())) cell.setId(NowPlayingViewport.LYRIC_ACTION_ID);
            row.addView(cell, new LinearLayout.LayoutParams(0, -1, 1));
        }
        parent.addView(row);
    }

    LinearLayout[] columns(LinearLayout parent, float weight) {
        if (!wide) return new LinearLayout[]{parent, parent};
        LinearLayout row = ui.row(); row.setGravity(Gravity.TOP);
        LinearLayout left = ui.stack(), right = ui.stack();
        row.addView(left, new LinearLayout.LayoutParams(0, -2, weight)); ui.gap(row, 18); row.addView(right, ui.weight());
        parent.addView(row); return new LinearLayout[]{left, right};
    }

    private void settings() {
        closeSettings();
        settingsNavigation = new SettingsNavigation(() -> settingsNavigation = null);
        PlayerSheet sheet = new PlayerSheet(this, UiStrings.t("设置"));
        sheet.option(UiStrings.t("屏幕方向"), screenDirectionLabel(preferences.getString(SCREEN_DIRECTION_KEY, "auto")), false,
                this::screenDirectionSettings);
        if (remoteMode()) {
            sheet.option(UiStrings.t("电脑播放设置"), remoteViews.header(), false, remoteViews::playbackSettings);
        }
        sheet.option(UiStrings.t("AI 接入"), UiStrings.t("配置大模型 API 与曲目/歌词智能整理服务"), false,
                () -> TagOrganizer.configureGlobal(this));
        if (!remoteMode()) {
            sheet.option(UiStrings.t("本地媒体位置设置"), UiStrings.t("管理本机音频文件夹、文件及重新扫描"), false,
                    libraryScreen::manageLocalMedia);
            sheet.option(UiStrings.t("流媒体设置"), UiStrings.t("Emby / Subsonic / Navidrome 在线音乐库"), false,
                    libraryScreen::manageStreaming);
            sheet.option(UiStrings.t("网盘设置"), UiStrings.t("百度网盘 / OpenList / SMB / WebDAV"), false,
                    libraryScreen::manageCloudStorage);
        }
        sheet.option(UiStrings.t("显示语言"), UiStrings.languageName(this), false, this::interfaceLanguage);
        sheet.option(UiStrings.t("主题"), light ? UiStrings.t("浅色") : UiStrings.t("深色"), false, this::themeSettings);
        sheet.option(UiStrings.t("歌词设置"), UiStrings.t("桌面歌词、状态栏歌词与状态栏控件设置"), false,
                lyrics::showGlobalSettings);
        sheet.option(UiStrings.t("电池优化"), BatteryAndControls.batterySummary(this), false,
                () -> BatteryAndControls.showBatterySettings(this));
        sheet.option(UiStrings.t("线控开关"), BatteryAndControls.wireSummary(this), false,
                () -> BatteryAndControls.showWireControlSettings(this));
        sheet.option(UiStrings.t("检查更新"), BuildConfig.VERSION_NAME + UiStrings.t(" · 检查新版本"), false,
                () -> UpdatePanel.show(this));
        sheet.present();
    }

    private static String screenDirectionLabel(String mode) {
        return switch (mode) {
            case "landscape" -> UiStrings.t("横屏");
            case "portrait" -> UiStrings.t("竖屏");
            default -> UiStrings.t("自动");
        };
    }

    private void screenDirectionSettings() {
        PlayerSheet sheet = new PlayerSheet(this, UiStrings.t("屏幕方向"));
        String selected = preferences.getString(SCREEN_DIRECTION_KEY, "auto");
        for (String mode : new String[]{"auto", "landscape", "portrait"}) {
            sheet.choice(screenDirectionLabel(mode), "", mode.equals(selected), () -> {
                if (mode.equals(selected)) return;
                preferences.edit().putString(SCREEN_DIRECTION_KEY, mode).apply();
                ScreenDirection.apply(this);
                settings();
            });
        }
        sheet.present();
    }

    void settingsDialogShown(PlayerDialog dialog) {
        if (settingsNavigation != null) settingsNavigation.show(dialog);
    }

    private void closeSettings() {
        SettingsNavigation session = settingsNavigation;
        settingsNavigation = null;
        if (session != null) session.close();
    }

    private void settingsDevices() {
        if (settingsNavigation == null) return;
        settingsOrigin = screen;
        settingsNavigation.enterDevices();
        navigate(DEVICES);
    }

    SettingsNavigation settingsDeviceContext() {
        return settingsNavigation != null && settingsNavigation.showingDevices() ? settingsNavigation : null;
    }

    private void themeSettings() {
        PlayerSheet sheet = new PlayerSheet(this, UiStrings.t("主题"));
        sheet.choice(UiStrings.t("使用浅色外观"), "", light, () -> applyTheme(true));
        sheet.choice(UiStrings.t("使用深色外观"), "", !light, () -> applyTheme(false));
        sheet.present();
    }

    private void applyTheme(boolean useLight) {
        if (light == useLight) return;
        light = useLight;
        preferences.edit().putBoolean("light", light).apply();
        rebuild();
        settings();
    }

    void interfaceLanguage() {
        String chosen = UiStrings.selection(this);
        PlayerSheet sheet = new PlayerSheet(this, UiStrings.t("显示语言"));
        sheet.choice(UiStrings.t("跟随系统"), "", UiStrings.AUTO.equals(chosen), () -> selectInterfaceLanguage(UiStrings.AUTO));
        for (int index = 0; index < UiStrings.CODES.length; index++) {
            String code = UiStrings.CODES[index];
            sheet.choice(UiStrings.NAMES[index], "", code.equals(chosen), () -> selectInterfaceLanguage(code));
        }
        sheet.present();
    }

    private void selectInterfaceLanguage(String code) {
        reopenSettingsAfterLanguage = settingsNavigation != null && !UiStrings.selection(this).equals(code);
        UiStrings.select(this, code);
    }

    private void enrichPlaying() {
        localMediaChoices.refresh();
        PlaybackService.State state = playback();
        MusicLibrary.Track track = state == null ? null : state.track;
        if (sameMetadataInput(track, metadataTrack)) return;
        cancelAutoMetadata();
        if (track == null || !state.playing) return;
        metadataTrack = track;
        MetadataRepository repo = MetadataRepository.get(this);
        if (repo.needsCoverLookup(track)) {
            autoCover = repo.lookupCover(track, false, result -> {
                if (!acceptAutoMetadata(track, result)) return;
                autoCover = null;
                if (result.cover == null) return;
                invalidateArtwork(result.cover);
                rebuild();
            });
        }
        autoLyrics = repo.lookupTrack(track, false, true, false, result -> {
            if (!acceptAutoMetadata(track, result)) return;
            autoLyrics = null;
            if (lyrics != null) lyrics.enriched(result);
        });
    }

    private void cancelAutoMetadata() {
        if (autoCover != null) autoCover.cancel();
        if (autoLyrics != null) autoLyrics.cancel();
        autoCover = autoLyrics = null;
        metadataTrack = null;
    }

    private boolean acceptAutoMetadata(MusicLibrary.Track request, MetadataRepository.TrackResult result) {
        return !closed && request == metadataTrack && request.id.equals(result.trackId)
                && sameMetadataInput(request, currentMetadata(current()));
    }

    private static boolean sameMetadataInput(MusicLibrary.Track a, MusicLibrary.Track b) {
        return a == b || (a != null && b != null && a.id.equals(b.id) && a.title.equals(b.title)
                && a.album.equals(b.album) && a.artist.equals(b.artist) && a.albumArtist.equals(b.albumArtist)
                && a.compilation == b.compilation && a.durationMs == b.durationMs
                && a.sourceName.equals(b.sourceName)
                && a.uri.equals(b.uri) && java.util.Objects.equals(a.artwork, b.artwork));
    }

    private void queueTransitions() {
        QueueTransitionPolicy.Mode mode = QueueTransitionPolicy.mode(this);
        PlayerSheet sheet = new PlayerSheet(this, UiStrings.t("曲间衔接"));
        sheet.option(UiStrings.t("仅同一专辑"), UiStrings.t("连续听专辑时，提前准备相邻曲目"), mode == QueueTransitionPolicy.Mode.SAME_ALBUM,
                () -> saveQueueTransition(QueueTransitionPolicy.Mode.SAME_ALBUM));
        sheet.option(UiStrings.t("跨专辑和歌单"), UiStrings.t("跨专辑、歌单中的下一首也可提前准备"), mode == QueueTransitionPolicy.Mode.ORDERED_QUEUE,
                () -> saveQueueTransition(QueueTransitionPolicy.Mode.ORDERED_QUEUE));
        hint(sheet.body, UiStrings.t("系统代播时保留原曲的静音和尾音。升频或 USB 独占播放按各自的输出规格切歌。"));
        section(sheet.body, UiStrings.t("跨专辑播放"), null, null);
        line(sheet.body, null, UiStrings.t("自适应曲间淡化"), QueueTransitionPolicy.adaptive(this) ? UiStrings.t("已开启") : UiStrings.t("关闭"),
                () -> { sheet.dismiss(); adaptiveTransitions(); });
        PlaybackService.State state = playback();
        if (state != null && !state.adaptiveTransition.isEmpty()) hint(sheet.body, state.adaptiveTransition);
        sheet.present();
    }

    private void adaptiveTransitions() {
        boolean enabled = QueueTransitionPolicy.adaptive(this);
        PlayerSheet sheet = new PlayerSheet(this, UiStrings.t("自适应曲间淡化"));
        hint(sheet.body, UiStrings.t("顺序播放不同专辑时，根据曲尾和下一首开头的响度选择淡化时长。同一专辑和 CUE 保留原有衔接。"));
        sheet.option(UiStrings.t("保留原曲边界"), "", !enabled, () -> {
            QueueTransitionPolicy.setAdaptive(this, false);
            queueTransitions();
        });
        sheet.option(UiStrings.t("按曲首和曲尾淡化"), UiStrings.t("适用于共享输出的 16 或 24 位 WAV、FLAC"), enabled, () -> {
            QueueTransitionPolicy.setAdaptive(this, true);
            queueTransitions();
        });
        hint(sheet.body, UiStrings.t("在聆听页选择音乐台，使用原采样率 PCM 和 Android 共享输出，并关闭额外音效。"));
        sheet.present();
    }

    private void saveQueueTransition(QueueTransitionPolicy.Mode mode) {
        QueueTransitionPolicy.setMode(this, mode);
        queueTransitions();
    }


    void signalChain() {
        signalCard.show();
    }

    PlayerUi signalPalette() { return new PlayerUi(this, false, light); }

    void cast() {
        PlayerSheet menu = new PlayerSheet(this, UiStrings.t("投放"));
        addCastDestinations(menu, listeningSettings());
        menu.present();
    }

    void castToComputer() {
        if (destinationSheet != null && destinationSheet.showing()) return;
        destinationSheet = PlaybackDestinationSheet.show(this, remoteController, remoteViews);
        destinationSheet.onDismiss(() -> destinationSheet = null);
    }

    private void castStudioAudio(MusicLibrary.Track track, StudioBank config) {
        boolean allowUpsampling = DeviceScreen.isUpnpUpsamplingEnabled(this);
        if (track == null || !allowUpsampling || !needsCastRender(config)) {
            castTrack(track);
            return;
        }
        export(track, config.dsdMode, true, config.forSource(track));
    }

    String castingRouteSummary() {
        return casting != null && casting.active() ? casting.route() : "";
    }

    void stopUpnpCast() {
        if (casting != null) casting.stop();
        refreshOutputIndicator();
        rebuild();
    }

    private static boolean needsCastRender(StudioBank settings) {
        return !settings.bypass && (settings.dsdMode || settings.multiplier > 1 || settings.hasEffects());
    }

    private void castTrack(MusicLibrary.Track track) {
        Intent intent = new Intent(this, org.rlplayer.android.cast.CastActivity.class);
        if (track != null && !casting.active()) {
            if (track.isCueTrack()) intent.putExtra(org.rlplayer.android.cast.CastActivity.CUE_TRACK_ID, track.id);
            else intent.putExtra(org.rlplayer.android.cast.CastActivity.MEDIA_URI, track.uri.toString());
        }
        PhysicalRemote.Anchor origin = PhysicalRemote.remember(shellRoot, getCurrentFocus());
        castFocus = origin == null || renderedFocusPage == null ? null : new CastFocus(renderedFocusPage, origin);
        castReturned = false;
        startActivityForResult(intent, CAST_SCREEN);
    }

    void openUpnpOutput() {
        if (casting.active()) castTrack(null);
        else castStudioAudio(current(), listeningSettings());
    }

    private void addCastDestinations(PlayerSheet menu, StudioBank config) {
        MusicLibrary.Track source = current();
        boolean cue = source != null && source.isCueTrack();
        String summary = casting.active() ? casting.route() : needsCastRender(config)
                ? UiStrings.t("播放手机音源 · 使用手机设置")
                : cue ? UiStrings.t("UPnP · 投放当前分轨") : UiStrings.t("UPnP · 投放原文件");
        menu.option(UiStrings.t("UPnP 投放"), summary, false, () -> {
            if (casting.active()) castTrack(null);
            else castStudioAudio(source, config);
        });
        menu.option(UiStrings.t("遥控电脑版"), remoteSummary(), false, this::openRemote);
        menu.option(UiStrings.t("更多输出"), "", false, () -> {
            PlayerSheet more = new PlayerSheet(this, UiStrings.t("更多输出"));
            more.option(UiStrings.t("RLNet 电脑"), UiStrings.t("播放手机音源 · 使用手机设置"), false, this::castToComputer);
            more.present();
        });
    }

    void pickAudio(int request, boolean multiple) {
        if (request == EQ_IMPORT || request == IR_IMPORT) eqImportSlot = bank;
        if (request == FILES || request == TRANSFER) {
            boolean importing = request == FILES;
            AudioFilePicker.show(this, importing ? UiStrings.t("添加音乐文件") : UiStrings.t("选择传给电脑的音乐"), importing,
                    false, track -> importing || !track.isCueTrack(), (files, track) -> {
                        if (importing) { library.importFiles(files, 0); navigate(LIBRARY); }
                        else if (!files.isEmpty()) remote.transfer(files.get(0));
                    }, () -> systemAudioPicker(request, multiple), null);
            return;
        }
        systemAudioPicker(request, multiple);
    }

    private void systemAudioPicker(int request, boolean multiple) {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), request);
    }

    @Override protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if(request==RecorderPanel.SAVE){
            if(code==RESULT_OK&&data!=null)recorder.export(data.getData());
            return;
        }
        if(request>=TagWritePanel.PICK&&request<=TagWritePanel.EXPORT){
            if(code==RESULT_OK&&data!=null)tagFiles.result(request,data);
            return;
        }
        if (request==LocalFeedback.SAVE) {
            String preview=feedbackPreview;
            feedbackPreview=null;
            if(code==RESULT_OK && data!=null && data.getData()!=null && preview!=null)worker.execute(()->{
                try {
                    LocalFeedback.zip(getContentResolver().openOutputStream(data.getData(),"wt"),preview);
                    main.post(()->toast("已保存诊断包"));
                } catch(Exception failed){main.post(()->toast("无法保存，请检查目标位置的写入权限"));}
            });
            return;
        }
        if (request == CAST_SCREEN) {
            castReturned = castFocus != null;
            if (castReturned) main.post(this::restoreCastFocus);
            return;
        }
        if (request == LOCAL_COVER_IMAGE) {
            Uri picked = code == RESULT_OK && data != null ? data.getData() : null;
            if (!CoverLyricsModal.handleCoverPicked(picked)) localMediaChoices.coverFilePicked(picked);
            return;
        }
        if (request == RemotePlaybackViews.PICK_PEQ) {
            remoteViews.peqPicked(code == RESULT_OK && data != null ? data.getData() : null);
            return;
        }
        if (request == LyricsScreen.PICK) {
            lyrics.result(code == RESULT_OK && data != null ? data.getData() : null);
            return;
        }
        if (request == EXPORT) {
            Uri destination = code == RESULT_OK && data != null ? data.getData() : null;
            ExportTask task = pendingExport;
            if (task != null && task.file != null) {
                task.chooserOpen = false;
                if (destination == null) cancelExport();
                else deliverExport(task, destination);
            } else if (destination != null) worker.execute(() -> deletePartialExport(destination));
            return;
        }
        if (request == BATCH_EXPORT_DIRECTORY) {
            BatchExportTask batch = pendingBatchExport;
            if (batch == null || !batch.choosingDirectory) return;
            batch.choosingDirectory = false;
            Uri directory = code == RESULT_OK && data != null ? data.getData() : null;
            if (directory == null || batch.export.cancelled()) {
                finishBatchExport(batch, UiStrings.t("已取消批量导出"));
            } else {
                batchExportSummary = UiStrings.t("正在准备批量导出…");
                refreshStudio();
                batchExportStatus = dialog().setTitle(UiStrings.t("批量导出音频")).setMessage(batchExportSummary)
                        .setNegativeButton(UiStrings.t("取消导出"), (dialog, item) -> cancelExport()).create();
                batchExportStatus.setOnCancelListener(dialog -> cancelExport());
                batchExportStatus.show();
                worker.execute(() -> runBatchExport(batch, directory));
            }
            return;
        }
        if (code != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (request == DIRECTORY && uri != null) {
            library.importDirectory(uri, data.getFlags()); navigate(LIBRARY);
        } else if (request == FILES) {
            ArrayList<Uri> files = new ArrayList<>();
            android.content.ClipData clip = data.getClipData();
            if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) files.add(clip.getItemAt(i).getUri());
            else if (uri != null) files.add(uri);
            if (!files.isEmpty()) { library.importFiles(files, data.getFlags()); navigate(LIBRARY); }
        } else if ((request == STUDIO_PCM_FILE || request == STUDIO_DSD_FILE) && uri != null) {
            acceptStudioFile(uri, data.getFlags(), request == STUDIO_DSD_FILE);
        } else if (request == TRANSFER && uri != null) remote.transfer(uri);
        else if (request == IR_IMPORT && uri != null) studio.importIr(uri);
        else if (request == EQ_IMPORT && uri != null) { studio.importEq(uri); refreshEffects(); }
        else if (request == HEADPHONE_IMPORT && uri != null) effectsScreen.importHeadphone(uri);
    }

    void export(MusicLibrary.Track track) {
        export(track, false);
    }

    void exportFromStudio() {
        boolean dsd = dsfMode();
        MusicLibrary.Track playing = dsd ? dsfSource() : pcmStudioSource();
        if (dsd && playing == null) { chooseDsfSource(); return; }
        if (playing != null) { export(playing, dsd); return; }
        List<MusicLibrary.Track> tracks = library.tracks();
        if (tracks.isEmpty()) { toast(UiStrings.t("先向曲库添加音频文件。")); return; }
        android.widget.ListView sources = libraryScreen.list(tracks, null, null);
        PlayerDialog dialog = dialog().setTitle(UiStrings.t("选择要导出的歌曲")).setView(sources)
                .setNegativeButton(UiStrings.t("关闭"), null).create();
        sources.setOnItemClickListener((parent, row, index, id) -> {
            dialog.dismiss(); export(tracks.get(index), dsd);
        });
        dialog.show();
    }

    private PlayerDialog batchExportStatus;
    private String batchExportSummary = "";

    private void batchResults(){
        dialog().setTitle("批量导出结果").setMessage(batchExportSummary).setNegativeButton("关闭",null).show();
    }

    private void chooseBatchExport() {
        dialog().setTitle("批量导出音频").setItems(new String[]{"WAV 或 DSF · 当前参数组","离线多电平实验文件"},
                (d,i)->{if(i==0)chooseBatchTracks(null);else MultilevelExport.choose(this,this::chooseBatchTracks);}).show();
    }

    private void chooseBatchTracks(MultilevelExport experiment) {
        if (exportPending()) { toast(UiStrings.t("已有导出任务正在进行。")); return; }
        PlaybackService.State state = playback();
        if (state == null || state.queue.isEmpty()) {
            toast(UiStrings.t("请先把要导出的歌曲加入播放队列。"));
            return;
        }
        StudioBank settings = studioSettings(bank);
        List<MusicLibrary.Track> queue = new ArrayList<>(state.queue);
        List<String> titles = new ArrayList<>();
        for (MusicLibrary.Track track : queue)
            titles.add(track.title + (track.artist.isEmpty() ? "" : " · " + track.artist));
        android.widget.ListView choices = new android.widget.ListView(this);
        choices.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_list_item_multiple_choice, titles));
        choices.setChoiceMode(android.widget.ListView.CHOICE_MODE_MULTIPLE);
        choices.setOnItemClickListener((parent, view, index, id) -> {
            if (choices.getCheckedItemCount() > BatchAudioExport.LIMIT) {
                choices.setItemChecked(index, false);
                toast(UiStrings.f("每批最多选择 %1$s 首", BatchAudioExport.LIMIT));
            }
        });
        String format = settings.dsdMode ? "DSF · DSD" + settings.dsdMultiple : "WAV";
        dialog().setTitle(UiStrings.t("从播放队列选择歌曲"))
                .setMessage((experiment==null?format+" · 使用当前参数组":experiment.name()+" · 固定实验设置")+" · 最多 "+BatchAudioExport.LIMIT+" 首")
                .setView(choices).setNegativeButton(UiStrings.t("取消"), null)
                .setPositiveButton(UiStrings.t("选择保存目录"), (dialog, item) -> {
                    List<MusicLibrary.Track> selected = new ArrayList<>();
                    android.util.SparseBooleanArray checked = choices.getCheckedItemPositions();
                    for (int index = 0; index < checked.size(); index++)
                        if (checked.valueAt(index)) selected.add(queue.get(checked.keyAt(index)));
                    startBatchExport(selected, settings,experiment);
                }).show();
    }

    private void startBatchExport(List<MusicLibrary.Track> tracks, StudioBank settings,MultilevelExport experiment) {
        if (exportPending()) { toast(UiStrings.t("已有导出任务正在进行。")); return; }
        if (tracks.isEmpty()) { toast(UiStrings.t("至少选择一首歌曲。")); return; }
        if (tracks.size() > BatchAudioExport.LIMIT) {
            toast(UiStrings.f("每批最多选择 %1$s 首", BatchAudioExport.LIMIT));
            return;
        }
        BatchExportTask task = new BatchExportTask(tracks, settings,experiment);
        pendingBatchExport = task;
        batchExportSummary = UiStrings.t("等待选择导出目录…");
        refreshStudio();
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), BATCH_EXPORT_DIRECTORY);
        } catch (android.content.ActivityNotFoundException error) {
            finishBatchExport(task, UiStrings.t("此设备无法选择保存目录。"));
        }
    }

    private void runBatchExport(BatchExportTask task, Uri destination) {
        if (!task.export.begin()) {
            main.post(() -> finishBatchExport(task, UiStrings.t("已取消批量导出")));
            return;
        }
        int completed = 0, failed = 0;
        StringBuilder details = new StringBuilder();
        int total = task.tracks.size();
        try {
            BatchAudioExport.Directory directory = BatchAudioExport.documentTree(getContentResolver(), destination);
            for (int index = 0; index < total && !task.export.cancelled(); index++) {
                MusicLibrary.Track track = task.tracks.get(index);
                String progress = UiStrings.f("正在处理 %1$s / %2$s · %3$s", index + 1, total, track.title);
                main.post(() -> updateBatchExport(task, progress));
                File rendered = null;
                try {
                    if (task.experiment==null && task.settings.dsdMode && (!eligibleDsfInput(track) || track.sourceDsdLevel >= task.settings.dsdMultiple))
                        throw new java.io.IOException(UiStrings.t("音源不支持所选的 DSF 倍率"));
                    rendered = task.experiment!=null?task.experiment.render(this,track):
                            renderExport(new ExportTask(track, task.settings,
                            task.settings.dsdMode ? task.settings.dsdMultiple : 0, false)).wav;
                    task.export.checkCancelled();
                    String saving = UiStrings.f("正在保存 %1$s / %2$s · %3$s", index + 1, total, track.title);
                    main.post(() -> updateBatchExport(task, saving));
                    String name = task.experiment!=null?task.export.saveExperiment(rendered,directory,track.title,task.experiment):
                            task.export.save(rendered, directory, track.title,
                            task.settings.dsdMode ? task.settings.dsdMultiple : 0);
                    completed++;
                    details.append('\n').append(UiStrings.f("已保存 · %1$s", name));
                } catch (Exception | LinkageError error) {
                    if (task.export.cancelled() && !(error instanceof BatchAudioExport.IncompleteFile)) break;
                    failed++;
                    details.append('\n').append(UiStrings.f("失败 · %1$s · %2$s", track.title, message(error)));
                } finally {
                    if (rendered != null) rendered.delete();
                }
            }
        } catch (Exception error) {
            details.append('\n').append(UiStrings.f("无法打开导出目录 · %1$s", message(error)));
        } finally {
            task.export.end();
        }
        String summary = (task.export.cancelled() ? UiStrings.t("批量导出已取消") : UiStrings.t("批量导出已结束"))
                + "\n" + UiStrings.f("已保存 %1$s 首 · 失败 %2$s 首 · 未完成 %3$s 首", completed, failed, total - completed - failed);
        main.post(() -> finishBatchExport(task, summary + details));
    }

    private void updateBatchExport(BatchExportTask task, String progress) {
        if (closed || pendingBatchExport != task || task.export.cancelled()) return;
        batchExportSummary = progress;
        if (batchExportStatus != null && batchExportStatus.isShowing()) batchExportStatus.setMessage(progress);
        else refreshStudio();
    }

    private void finishBatchExport(BatchExportTask task, String summary) {
        if (closed || pendingBatchExport != task) return;
        pendingBatchExport = null;
        if (batchExportStatus != null) {
            batchExportStatus.dismiss();
            batchExportStatus = null;
        }
        batchExportSummary = summary;
        refreshStudio();
        if (visible) toast(summary.split("\n", 2)[0]);
    }

    MusicLibrary.Track pcmStudioSource() { return current(); }

    void choosePcmStudioSource() {
        chooseStudioSource(false);
    }

    MusicLibrary.Track dsfSource() {
        MusicLibrary.Track selected = pcmStudioSource();
        return selected != null && eligibleDsfInput(selected) ? selected : null;
    }

    private static boolean eligibleDsfInput(MusicLibrary.Track track) {
        if (track.sourceDsdLevel > 0) return true;
        return !AudioMetadata.dsdName(track.uri.toString(), track.mimeType)
                && (PlaybackService.nativeFormat(track) || FloatDecodePolicy.supports(track))
                && (track.sampleRate == 0 || LocalAudio.dsdFamilyRate(track.sampleRate) > 0);
    }

    void chooseDsfSource() {
        chooseStudioSource(true);
    }

    private void chooseStudioSource(boolean dsd) {
        AudioFilePicker.show(this, dsd ? UiStrings.t("选择离线 DSD 音源") : UiStrings.t("选择音乐台参考音源"), false, dsd,
                track -> !dsd || eligibleDsfInput(track), (files, track) -> {
                    if (track != null) selectStudioTrack(track, dsd);
                    else if (!files.isEmpty()) acceptStudioFile(files.get(0), 0, dsd);
                }, () -> systemAudioPicker(dsd ? STUDIO_DSD_FILE : STUDIO_PCM_FILE, false), () -> {
                    awaitingStudioFile = null;
                    pcmStudioSource = null;
                    refreshStudio();
                });
    }

    private void acceptStudioFile(Uri uri, int flags, boolean dsd) {
        MusicLibrary.Track track = findStudioFile(uri);
        if (track != null) { selectStudioTrack(track, dsd); return; }
        awaitingStudioFile = uri;
        awaitingStudioDsd = dsd;
        library.importFiles(java.util.Collections.singletonList(uri), flags);
        toast(UiStrings.t("正在读取新音源…"));
    }

    private void settleStudioFile() {
        if (awaitingStudioFile == null || library.scanState().running) return;
        Uri chosen = awaitingStudioFile;
        awaitingStudioFile = null;
        MusicLibrary.Track track = findStudioFile(chosen);
        if (track == null) toast(UiStrings.t("无法加入该音源，可从其他位置重新授权。"));
        else selectStudioTrack(track, awaitingStudioDsd);
    }

    private MusicLibrary.Track findStudioFile(Uri uri) {
        for (MusicLibrary.Track track : library.tracks()) {
            if (track.isCueTrack()) continue;
            if (uri.equals(track.uri)) return track;
            if (java.util.Objects.equals(uri.getAuthority(), track.uri.getAuthority())
                    && android.provider.DocumentsContract.isDocumentUri(this, uri)
                    && android.provider.DocumentsContract.isDocumentUri(this, track.uri)
                    && android.provider.DocumentsContract.getDocumentId(uri).equals(
                            android.provider.DocumentsContract.getDocumentId(track.uri))) return track;
        }
        return null;
    }

    private void selectStudioTrack(MusicLibrary.Track track, boolean dsd) {
        awaitingStudioFile = null;
        if (dsd && !eligibleDsfInput(track)) {
            toast(UiStrings.t("请选择 44.1 / 48 kHz 同族采样率的可解码音源，或 DSF / DFF。"));
            return;
        }
        pcmStudioSource = track;
        refreshStudio();
    }

    private void export(MusicLibrary.Track track, boolean dsf) {
        export(track, dsf, false, studioSettings(bank));
    }
    private void export(MusicLibrary.Track track, boolean dsf, boolean toCast, StudioBank settings) {
        if (track == null) { toast(UiStrings.t("先选择一首曲目。")); return; }
        if (exportPending()) { toast(UiStrings.t("已有导出任务，可在数字音乐台查看进度或取消。")); return; }
        if (dsf && !eligibleDsfInput(track)) {
            toast(UiStrings.t("请选择 44.1 / 48 kHz 同族采样率的可解码音源，或 DSF / DFF。")); return;
        }
        StudioBank effective = dsf ? settings.withDsd(true, settings.dsdMultiple).forSource(track) : settings;
        if (dsf && !studio.validateDsd(track, effective)) return;
        if (!dsf && !studio.validate(track, settings)) return;
        ExportTask task = new ExportTask(track, effective, dsf ? effective.dsdMultiple : 0, toCast);
        pendingExport = task;
        evidence = task.dsf() ? UiStrings.f("正在生成 DSD%1$s 的 DSF\u2026", task.dsdMultiple) : UiStrings.t("正在生成 WAV…");
        refreshStudio();
        showExportStatus();
        worker.execute(() -> prepareExport(task));
    }

    private PlayerDialog exportStatus;
    private void showExportStatus() {
        boolean toCast = pendingExport != null && pendingExport.toCast;
        exportStatus = dialog().setTitle(toCast ? UiStrings.t("准备投放音频") : UiStrings.t("音频导出")).setMessage(evidence +
                        (toCast ? UiStrings.t("\n生成后选择 UPnP 接收端。") : UiStrings.t("\n处理完成后可选择保存位置。")))
                .setNegativeButton(UiStrings.t("取消导出"), (dialog, item) -> cancelExport()).create();
        exportStatus.setOnCancelListener(dialog -> cancelExport());
        exportStatus.show();
    }

    private void closeExportStatus() {
        if (exportStatus != null) {
            exportStatus.dismiss();
            exportStatus = null;
        }
    }

    private void prepareExport(ExportTask task) {
        if (!task.begin()) return;
        try {
            LocalAudio.Rendered result = renderExport(task);
            main.post(() -> {
                if (closed || pendingExport != task || task.cancelled) { result.wav.delete(); return; }
                task.file = result.wav;
                task.facts = result.facts;
                evidence = task.toCast ? UiStrings.t("音频已生成 · 选择接收端") : UiStrings.t("音频已生成 · 选择保存位置");
                closeExportStatus();
                refreshStudio();
                offerSave();
            });
        } catch (Exception | LinkageError error) {
            main.post(() -> finishExport(task, task.cancelled ? UiStrings.t("已取消导出") : UiStrings.f("导出失败 · %1$s", message(error))));
        } finally {
            task.end();
        }
    }

    private LocalAudio.Rendered renderExport(ExportTask task) throws Exception {
        File decoded = null;
        try {
            Uri source = task.track.uri;
            int inputRate = task.track.sampleRate;
            if (task.track.isCueTrack()) {
                decoded = File.createTempFile("export-cue-", ".wav", getCacheDir());
                inputRate = CueTrackSource.writeWave(this, task.track, decoded, task.dsf());
                source = Uri.fromFile(decoded);
            } else if (!PlaybackService.nativeFormat(task.track) && (!task.dsf() || FloatDecodePolicy.supports(task.track))) {
                decoded = File.createTempFile("export-source-", ".wav", getCacheDir());
                PlatformPcmDecoder.Decoded pcm=ContainerAudio.supports(task.track)?ContainerAudio.decode(this,source,decoded,0)
                        :PlatformPcmDecoder.decode(this, source, decoded);
                inputRate = pcm.rate;
                source = Uri.fromFile(decoded);
            } else if (inputRate <= 0) inputRate = audio.sourceRate(source);
            int rate = task.dsf() || task.settings.multiplier == 1 ? 0 : Math.multiplyExact(inputRate, task.settings.multiplier);
            if (!task.dsf() && task.settings.multiplier > 1 && rate <= 0) throw new java.io.IOException(UiStrings.t("无法识别该文件的源采样率"));
            org.json.JSONObject effects = task.toCast
                    ? ReplayGain.playback(this, task.track, task.settings.playbackEffects(), task.dsdMultiple)
                    : task.settings.effects;
            return task.dsf() ? audio.renderDsd(source, task.dsdMultiple, effects)
                    : audio.render(source, rate, task.settings.preset, effects);
        } finally {
            if (decoded != null) decoded.delete();
        }
    }

    private void offerSave() {
        ExportTask task = pendingExport;
        if (!visible || task == null || task.file == null || task.copying || task.chooserOpen || task.cancelled) return;
        if (task.toCast) {
            try {
                File target = new File(casting.renderCacheDir(), "cast-" + java.util.UUID.randomUUID()
                        + (task.dsf() ? ".dsf" : ".wav"));
                java.nio.file.Files.move(task.file.toPath(), target.toPath());
                task.file = target;
                int targetRate = task.dsf() ? exportedDsdRate(task.facts) : task.facts.getInt("outputRate");
                if (!casting.loadRendered(target, task.track.title, task.dsf(), targetRate))
                    throw new java.io.IOException(casting.status());
                casting.associateTrack(task.track);
                task.file = null;
                finishExport(task, UiStrings.f("已准备好 %1$s 投放文件", (task.dsf() ? "DSD" + task.dsdMultiple : rate(targetRate))));
                castTrack(null);
            } catch (Exception error) {
                if (task.file != null) task.file.delete();
                finishExport(task, UiStrings.f("投放准备失败 · %1$s", message(error)));
            }
            return;
        }
        String title = task.track.title.replaceAll("[\\\\/:*?\"<>|]", "_");
        task.chooserOpen = true;
        try {
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(task.dsf() ? "application/octet-stream" : "audio/wav")
                    .putExtra(Intent.EXTRA_TITLE, title + (task.dsf() ? "-DSD" + task.dsdMultiple + ".dsf" : "-RLPlayer.wav")), EXPORT);
        } catch (android.content.ActivityNotFoundException error) {
            task.file.delete();
            finishExport(task, UiStrings.t("设备上没有可保存文档的系统应用。"));
        }
    }

    private void deliverExport(ExportTask task, Uri destination) {
        task.copying = true;
        evidence = UiStrings.t("正在写入所选位置…");
        refreshStudio();
        exportStatus = dialog().setTitle(UiStrings.t("保存音频")).setMessage(evidence)
                .setNegativeButton(UiStrings.t("取消导出"), (dialog, item) -> cancelExport()).create();
        exportStatus.setOnCancelListener(dialog -> cancelExport());
        exportStatus.show();
        worker.execute(() -> {
            String result;
            boolean saved = false;
            try {
                if (!task.begin()) throw new java.io.InterruptedIOException(UiStrings.t("已取消导出"));
                audio.export(task.file, destination);
                if (task.cancelled) throw new java.io.InterruptedIOException(UiStrings.t("已取消导出"));
                saved = true;
                result = describeExport(task);
            } catch (Exception error) {
                result = task.cancelled ? UiStrings.t("已取消导出") : UiStrings.f("导出失败 · %1$s", message(error));
            } finally {
                task.end();
                task.file.delete();
            }
            if (!saved && !deletePartialExport(destination)) result += UiStrings.t("\n请在保存位置检查未完成文件。");
            String completion = result;
            main.post(() -> finishExport(task, completion));
        });
    }

    private boolean deletePartialExport(Uri uri) {
        try {
            return android.provider.DocumentsContract.isDocumentUri(this, uri)
                    && android.provider.DocumentsContract.deleteDocument(getContentResolver(), uri);
        } catch (Exception cleanupFailure) { return false; }
    }

    private static int exportedDsdRate(org.json.JSONObject facts) {
        return facts.optInt("dsdRate", facts.optInt("outputRate"));
    }

    private String describeExport(ExportTask task) {
        org.json.JSONObject facts = task.facts;
        if (task.dsf()) {
            long size = facts.optLong("fileBytes", 0);
            String result = UiStrings.f("DSF 已导出 · DSD%1$s · %2$s%3$s", facts.optInt("dsdLevel", task.dsdMultiple), dsdRate(exportedDsdRate(facts)), (size > 0 ? " · " + android.text.format.Formatter.formatFileSize(this, size) : ""));
            int intermediate = facts.optInt("intermediatePcmRate");
            if (intermediate > 0) result += UiStrings.f("\nDSD64 · %1$s · 1 位 → %2$s · %3$s 位浮点 → DSD%4$s", dsdRate(facts.optInt("sourceDsdRate")), rate(intermediate), facts.optInt("intermediatePcmBits"), task.dsdMultiple);
            return result;
        }
        String result = UiStrings.f("WAV 已导出 · %1$s · %2$s 位", rate(facts.optInt("outputRate")), facts.optInt("bits"));
        if (facts.optInt("validBits") > 0) result += UiStrings.f(" · 有效 %1$s 位", facts.optInt("validBits"));
        if (facts.optBoolean("clippingMeasured")) result += UiStrings.f(" · 削波样本 %1$s", facts.optLong("clippedSamples"));
        String filter = FilterFacts.describe(facts);
        if (!filter.isEmpty()) result += "\n" + filter;
        String backend = FilterFacts.backend(facts);
        if (!backend.isEmpty()) result += "\n" + backend;
        return result;
    }

    void cancelExport() {
        BatchExportTask batch = pendingBatchExport;
        if (batch != null) {
            batch.export.cancel();
            if (batch.choosingDirectory) {
                finishBatchExport(batch, UiStrings.t("已取消批量导出"));
            } else {
                batchExportSummary = UiStrings.t("正在取消并清理未完成文件…");
                refreshStudio();
            }
            return;
        }
        ExportTask task = pendingExport;
        if (task == null || task.cancelled) return;
        task.cancel();
        if (task.copying) {
            evidence = UiStrings.t("正在取消并清理未完成文件…");
            refreshStudio();
        } else {
            if (task.file != null) task.file.delete();
            finishExport(task, UiStrings.t("已取消导出"));
        }
    }

    private void abandonExport() {
        ExportTask task = pendingExport;
        if (task == null) return;
        task.cancel();
        if (!task.copying && task.file != null) task.file.delete();
        closeExportStatus();
    }

    private void finishExport(ExportTask task, String completion) {
        if (closed || pendingExport != task) return;
        pendingExport = null;
        closeExportStatus();
        evidence = completion;
        toast(completion.contains("\n") ? completion.substring(0, completion.indexOf('\n')) : completion);
        refreshStudio();
    }

    void playAlbumFrom(MusicLibrary.Track selected) {
        if (selected == null || remoteMode()) return;
        List<MusicLibrary.Track> tracks = library.albumTracks(selected);
        for (int i = 0; i < tracks.size(); i++) {
            if (selected.id.equals(tracks.get(i).id)) {
                play(tracks, i);
                return;
            }
        }
    }

    void play(List<MusicLibrary.Track> tracks, int index) {
        if (remoteMode()) return;
        if (service == null) { toast(UiStrings.t("播放服务正在连接，请稍候。")); return; }
        if (index < 0 || index >= tracks.size()) return;
        if (phoneCastState() != null) { phoneCast.select(tracks, index); return; }
        StudioBank config = listeningSettings();
        if (validPlayback(tracks.get(index), config)) {
            service.setQueue(tracks, index, config.preset, config.multiplier, config.playbackEffects());
        }
    }

    void playLocalQueueItem(int position) {
        if (remoteMode() || castActive() || service == null) return;
        StudioBank settings = listeningSettings();
        if (validPlayback(service.state().queue.get(position), settings))
            service.playQueueItem(position, settings.preset, settings.multiplier, settings.playbackEffects());
    }

    void lyricReading(MusicLibrary.Track track) { lyrics.reading(track); }
    void adjustLyrics(MusicLibrary.Track track) { lyrics.adjust(track); }

    void playStudio() {
        if (!studioModeActive()) return;
        if (service == null) { toast(UiStrings.t("播放服务正在连接，请稍候。")); return; }
        StudioBank settings = studioSettings(bank);
        MusicLibrary.Track track = settings.dsdMode ? dsfSource() : pcmStudioSource();
        if (track == null) {
            if (settings.dsdMode) chooseDsfSource(); else choosePcmStudioSource();
            return;
        }
        if (!validPlayback(track, settings)) return;
        appliedBank = bank;
        settings.saveActive(preferences, appliedBank);
        PlaybackService.State actual = playback();
        List<MusicLibrary.Track> queue = actual == null ? new ArrayList<>() : new ArrayList<>(actual.queue);
        int position = -1;
        if (actual != null && actual.index >= 0 && actual.index < queue.size() && queue.get(actual.index).id.equals(track.id)) {
            position = actual.index;
        } else {
            for (int index = 0; index < queue.size(); index++) {
                if (queue.get(index).id.equals(track.id)) { position = index; break; }
            }
        }
        if (position >= 0) {
            service.playQueueItem(position, settings.preset, settings.multiplier, settings.playbackEffects());
        } else {
            position = queue.size();
            queue.add(track);
            service.setQueue(queue, position, settings.preset, settings.multiplier, settings.playbackEffects());
        }
    }

    void stopStudioPlayback() { if (service != null) service.stop(); }

    void auditionEq(String trackId, org.json.JSONObject draft) {
        if (service == null) throw new IllegalStateException(UiStrings.t("等待本机播放服务"));
        service.auditionEq(trackId, draft);
    }
    void endEqPreview() { if (service != null) service.endEqPreview(); }

    private boolean validPlayback(MusicLibrary.Track track, StudioBank settings) {
        if (!settings.dsdMode) return studio.validate(track, settings);
        if (track == null) return true;
        if (eligibleDsfInput(track)) return studio.validateDsd(track, settings.forSource(track));
        toast(UiStrings.t("请选择 44.1 / 48 kHz 同族采样率的可解码音源，或 DSF / DFF。"));
        return false;
    }

    private void toggle() {
        if (casting != null && casting.active()) {
            if (casting.isPaused()) casting.resume();
            else casting.pause();
            return;
        }
        if (phoneCastState() != null) { phoneCast.pauseOrResume(); return; }
        if (service == null) return;
        if (current() == null) {
            List<MusicLibrary.Track> recent = library.recent();
            if (recent.isEmpty()) navigate(LIBRARY); else playAlbumFrom(recent.get(0));
        } else service.playPause();
    }

    void selectBank(int slot) {
        if (slot < 0 || slot >= StudioScreen.BANKS.length || slot == bank) return;
        bank = slot;
        preferences.edit().putInt("bank", slot).apply();
        if (ListeningMode.current(this) == ListeningMode.CUSTOM) activateStudioBank();
        rebuild();
    }

    void enableStudioMode() {
        ListeningMode.useStudio(this);
        activateStudioBank();
        rebuild();
    }

    void applyListeningStyleChange() {
        if (ListeningMode.current(this) == ListeningMode.CUSTOM) {
            activateStudioBank();
        } else if (service != null) {
            StudioBank config = listeningSettings();
            service.applyProcessing(config.preset, config.multiplier, config.playbackEffects());
        }
        rebuild();
    }

    void saveListeningEffects(JSONObject updatedEffects) {
        int slot = Math.max(0, Math.min(StudioScreen.BANKS.length - 1, bank));
        StudioBank current = studioSettings(slot);
        StudioBank updated = current.withPcm(current.multiplier, current.preset, updatedEffects);
        updated.save(preferences, slot);
        updated.saveActive(preferences, slot);
        if (service != null) {
            StudioBank live = listeningSettings();
            service.applyProcessing(live.preset, live.multiplier, live.playbackEffects());
        }
        rebuild();
    }

    void saveRleEqPreset(int slotZeroBased, String label, JSONObject effects, boolean applyNow, String source) {
        try {
            EqSlots store = new EqSlots(this);
            int slot = Math.max(0, Math.min(EqSlots.COUNT - 1, slotZeroBased));
            store.save(slot, label, effects, source);
            if (applyNow) {
                StudioBank target = studioModeActive() ? studioSettings(bank) : listeningSettings();
                JSONObject merged = store.load(slot, target.effects);
                merged.put("eqSlotId", Integer.toString(slot + 1));
                merged.put("eqSlotName", label);
                if (studioModeActive()) saveImportedBank(bank, target.withPcm(target.multiplier, target.preset, merged));
                else saveListeningEffects(merged);
            } else {
                refreshEffects();
            }
            toast(UiStrings.f("RLE 校准已保存到槽位 #%1$s · %2$s", slot + 1, label));
        } catch (Exception e) {
            toast(UiStrings.f("保存 RLE 预设失败：%1$s", String.valueOf(e.getMessage())));
        }
    }

    void applyRleDirect(JSONObject effects, boolean headphone, String label) {
        try {
            StudioBank target = studioModeActive() ? studioSettings(bank) : listeningSettings();
            JSONObject next = new JSONObject(target.effects.toString());
            if (headphone) {
                JSONObject hp = new JSONObject()
                        .put("enabled", true)
                        .put("name", label == null || label.isEmpty() ? UiStrings.t("RLE 耳机校准") : label)
                        .put("eq", effects.optJSONArray("eq"))
                        .put("eqPreampDb", effects.optDouble("eqPreampDb", 0));
                next.put("headphoneEq", hp);
            } else {
                if (effects.has("eq")) next.put("eq", effects.get("eq"));
                next.put("eqPreampDb", effects.optDouble("eqPreampDb", 0));
                next.put("eqSlotName", label == null || label.isEmpty() ? UiStrings.t("RLE 实时校准") : label);
            }
            if (studioModeActive()) saveStudioBank(bank, target.withPcm(target.multiplier, target.preset, next));
            else saveListeningEffects(next);
            toast(UiStrings.f("已应用 %1$s", label == null || label.isEmpty() ? "RLE EQ" : label));
        } catch (Exception e) {
            toast(UiStrings.f("应用 RLE 参数失败：%1$s", String.valueOf(e.getMessage())));
        }
    }

    private void activateStudioBank() {
        StudioBank selected = studioSettings(bank);
        appliedBank = bank;
        selected.saveActive(preferences, bank);
        if (service != null) service.applyProcessing(selected.preset, selected.multiplier, selected.playbackEffects());
    }

    void saveBank(StudioBank settings) { saveStudioBank(bank, settings); }
    void saveStudioBank(int slot, StudioBank settings) {
        StudioBank old = studioSettings(slot);
        settings.save(preferences, slot);
        if (slot == bank && ListeningMode.current(this) == ListeningMode.CUSTOM && !old.sameSettings(settings))
            activateStudioBank();
        rebuild();
    }
    void saveImportedBank(int slot, StudioBank settings) {
        saveStudioBank(slot, settings);
        toast(UiStrings.f("已保存到 %1$s", bankLabel(slot)));
    }
    int bank() { return bank; }
    int appliedBank() { return appliedBank; }
    String bankName(int slot) { return preferences.getString("studio_name_" + slot, ""); }
    String bankLabel(int slot) {
        String name = bankName(slot);
        return UiStrings.f("%1$s 组%2$s", (char) ('A' + slot), (name.isEmpty() ? "" : " · " + name));
    }
    void nameBank(int slot, String name) {
        preferences.edit().putString("studio_name_" + slot, name.trim()).apply();
        rebuild();
    }
    StudioBank studioSettings(int slot) { return studio.resolveLegacyBackend(StudioBank.load(preferences, slot)); }
    StudioBank activeSettings() { return StudioBank.loadActive(preferences); }
    String exportEvidence() { return evidence; }
    boolean exportPending() { return pendingExport != null || pendingBatchExport != null; }
    boolean dsfMode() { return studioSettings(bank).dsdMode; }
    void selectStudioMode(StudioBank settings) {
        if (!studioModeActive()) return;
        if (!validPlayback(current(), settings)) return;
        settings.save(preferences, bank);
        activateStudioBank();
        rebuild();
    }
    void setDsfMode(boolean enabled) {
        if (!studioModeActive()) return;
        StudioBank settings = studioSettings(bank);
        if (settings.dsdMode != enabled) saveBank(settings.withDsd(enabled, settings.dsdMultiple));
    }
    int dsfMultiple() { return studioSettings(bank).dsdMultiple; }
    void setDsfMultiple(int multiple) {
        if (!studioModeActive()) return;
        StudioBank settings = studioSettings(bank);
        StudioBank selected = settings.withDsd(settings.dsdMode, multiple);
        if (!settings.effects.optString("sdmModulator","dsd5").equals(selected.effects.optString("sdmModulator","dsd5")))
            toast(UiStrings.t("此倍率已使用兼容的标准五阶调制器"));
        saveBank(selected);
    }
    void refreshStudio() { if (screen == STUDIO) rebuild(); }
    void refreshDevice() { if (screen == DEVICES) rebuild(); }
    void applyStudio() {
        if (!studioModeActive()) return;
        StudioBank selected = studioSettings(bank);
        PlaybackService.State state = playback();
        if (service == null) { toast(UiStrings.t("播放服务正在连接，请稍候。")); return; }
        if (!validPlayback(current(), selected)) return;
        appliedBank = bank; selected.saveActive(preferences, appliedBank);
        if (state != null && state.track != null) {
            service.applyProcessing(selected.preset, selected.multiplier, selected.playbackEffects());
            toast(UiStrings.f("正在应用参数组 %1$s", (char) ('A' + appliedBank)));
        } else {
            service.setProcessing(selected.preset, selected.multiplier, selected.playbackEffects());
            toast(UiStrings.f("参数组 %1$s 将用于下一次播放", (char) ('A' + appliedBank)));
        }
        rebuild();
    }

    MusicLibrary library() { return library; }
    LocalAudio localAudio() { return audio; }
    StudioBank listeningSettings() {
        return listeningSettings(ListeningMode.current(this));
    }
    private StudioBank listeningSettings(ListeningMode mode) {
        StudioBank active = StudioBank.loadActive(preferences);
        if (mode == ListeningMode.CUSTOM) return studioSettings(bank);
        return new StudioBank(mode.multiplier(active.multiplier), mode.preset(active.preset), mode.options(active.effects));
    }
    void offerBitPerfectOutput() { deviceScreen.offerBitPerfectOutput(); }
    boolean studioModeActive() { return ListeningMode.current(this) == ListeningMode.CUSTOM; }

    void openStudioListeningSettings() {
        closeSettings();
        settingsNavigation = new SettingsNavigation(() -> settingsNavigation = null);
        chooseListeningMode(true);
    }

    void chooseListeningMode() {
        chooseListeningMode(false);
    }

    private void chooseListeningMode(boolean fromStudio) {
        boolean leavingRemote = remoteMode();
        boolean fromSettings = !fromStudio && settingsNavigation != null;
        ListeningMode.choose(this, fromStudio || fromSettings, () -> {
            if (leavingRemote) {
                remoteController.setForeground(false);
                remoteController.disconnect();
            }
            if (ListeningMode.current(this) == ListeningMode.CUSTOM) {
                activateStudioBank();
                navigate(STUDIO);
            } else {
                StudioBank config = listeningSettings();
                if (service != null) service.applyProcessing(config.preset, config.multiplier, config.playbackEffects());
                if (fromStudio && !leavingRemote) {
                    closeSettings();
                    rebuild();
                } else if (leavingRemote || !fromSettings) navigate(LISTEN);
                else {
                    rebuild();
                    settings();
                }
            }
        });
    }

    boolean remoteMode() { return ListeningMode.current(this) == ListeningMode.REMOTE; }

    void playPcLibraryTrack(MusicLibrary.Track track, long positionMs, java.util.function.LongConsumer fallback) {
        if (!remoteMode()) return;
        if (service == null) { toast(UiStrings.t("播放服务正在连接，请稍候。")); return; }
        ListeningMode local = ListeningMode.lastLocal(this);
        StudioBank settings = listeningSettings(local);
        if (!validPlayback(track, settings)) return;
        remoteViews.close();
        remoteController.setForeground(false);
        if (fallback == null) remoteController.disconnect();
        local.save(this);
        service.playPcLibraryTrack(track, positionMs, settings);
        if (fallback != null) {
            pcPlaybackWatch = new PcPlaybackWatch(service, track.id, remoteController.sessionRevision(), fallback);
            main.postDelayed(pcPlaybackWatch, 150);
        }
        navigate(NOW);
    }

    private void finishPcPlaybackWatch() {
        PcPlaybackWatch watch = pcPlaybackWatch;
        if (watch == null) return;
        main.removeCallbacks(watch);
        pcPlaybackWatch = null;
        if (!remoteMode() && watch.session == remoteController.sessionRevision()
                && !remoteController.isConnecting() && phoneCastState() == null) remoteController.disconnect();
    }

    private final class PcPlaybackWatch implements Runnable {
        private final PlaybackService player;
        private final String trackId;
        private final long ticket;
        private final int session;
        private final java.util.function.LongConsumer fallback;
        private final long started = android.os.SystemClock.elapsedRealtime();
        private long firstAt, firstProgress;

        PcPlaybackWatch(PlaybackService player, String trackId, int session, java.util.function.LongConsumer fallback) {
            this.player = player; this.trackId = trackId; this.session = session; this.fallback = fallback;
            ticket = player.playbackTicket();
        }

        @Override public void run() {
            if (pcPlaybackWatch != this) return;
            PlaybackService.State state = player.state();
            if (!visible || closed || remoteMode() || player != service || ticket != player.playbackTicket()
                    || !player.wantsPlayback() || session != remoteController.sessionRevision()
                    || remoteController.isConnecting() || phoneCastState() != null
                    || state.track == null || !trackId.equals(state.track.id)) {
                finishPcPlaybackWatch();
                return;
            }
            long now = android.os.SystemClock.elapsedRealtime();
            int rate = state.processingFacts.audioTrackRate;
            long progress = rate > 0 ? 1000 * state.presentedFrames / rate : state.positionMs;
            if (firstAt == 0 && state.playing && progress > 0) {
                firstAt = now;
                firstProgress = progress;
            }
            if (firstAt != 0 && now - firstAt >= 2100 && (progress - firstProgress) * 4 >= (now - firstAt) * 3) {
                finishPcPlaybackWatch();
                return;
            }
            if (firstAt == 0 ? now - started >= 8000 : now - firstAt >= 3300) {
                pcPlaybackWatch = null;
                player.stop();
                ListeningMode.REMOTE.save(MainActivity.this);
                remoteController.setForeground(visible);
                navigate(LIBRARY);
                fallback.accept(state.positionMs);
                return;
            }
            main.postDelayed(this, 150);
        }
    }

    void acceptRemoteMode() {
        if (!remoteMode()) {
            stopPhoneCast();
            PlaybackService.State local = playback();
            if (local != null && (local.playing || local.preparing)) service.stop();
            ListeningMode.REMOTE.save(this);
            finishPcPlaybackWatch();
            remoteController.setForeground(visible);
            navigate(LISTEN);
        } else rebuild();
    }
    LinearLayout room() { return content; }
    void showTrackMetadata(MusicLibrary.Track track) { metadataPanel.track(currentMetadata(track)); }
    void showAlbumMetadata(MusicLibrary.Track track) { metadataPanel.album(currentMetadata(track)); }

    void chooseLocalCover(MusicLibrary.Track track) {
        chooseLocalCover(track, false);
    }

    void chooseLocalCover(MusicLibrary.Track track, boolean album) {
        chooseLocalCover(track, album, () -> true);
    }

    void chooseLocalCover(MusicLibrary.Track track, java.util.function.BooleanSupplier valid) {
        chooseLocalCover(track, false, valid);
    }

    void chooseLocalCover(MusicLibrary.Track track, boolean album, java.util.function.BooleanSupplier valid) {
        if (track != null && valid.getAsBoolean())
            localMediaChoices.showCover(currentMetadata(track), album, valid, this::localArtworkChanged);
    }

    void pickLocalCoverImage() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(picker, LOCAL_COVER_IMAGE); }
        catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            localMediaChoices.coverFilePicked(null);
            toast(UiStrings.t("无法打开系统文件选择器"));
        }
    }

    void chooseLocalLyrics(MusicLibrary.Track track, java.util.function.BooleanSupplier valid, Runnable changed) {
        localMediaChoices.show(track, false, valid, () -> {
            changed.run();
            lyrics.refreshInlineChoice(track.id);
        });
    }

    void refreshLocalMediaChoices() { localMediaChoices.refresh(); }

    void localArtworkChanged() {
        refreshOpenCovers();
        metadataPanel.libraryUpdated();
        cancelAutoMetadata();
        if (service != null) service.coverChoiceChanged();
        rebuild();
    }

    MusicLibrary.Track currentMetadata(MusicLibrary.Track track) {
        MusicLibrary.Track updated = track == null ? null : library.trackById(track.id);
        return updated == null ? track : updated;
    }
    void showArtist(String name) { metadataPanel.artist(name); }
    MobileRtaNet.State phoneCastState() { return phoneCast == null ? null : phoneCast.active(); }
    void beginPhoneCast() { phoneCast.start(); }
    void stopPhoneCast() { phoneCast.stop(true); }
    String phoneCastComputer() {
        RemoteModeController.Snapshot pc = remoteController.snapshot();
        return pc == null ? UiStrings.t("RLNet 电脑") : pc.endpoint.name;
    }
    void phoneCastUpdated(boolean transition) {
        if (closed || remoteMode() || !visible) return;
        if (transition) rebuild(); else refreshProgress();
    }
    String phoneCastFormat(MobileRtaNet.State transfer) {
        if (transfer.dsdRate > 0) {
            int sourceDsd = transfer.sourceDsdRate > 0 ? transfer.sourceDsdRate : transfer.dsdRate;
            int wireDsd = transfer.wireDsdBitRate > 0 ? transfer.wireDsdBitRate : transfer.dsdRate;
            String source = "DSD" + transfer.dsdMultiple + " · " + dsdRate(sourceDsd);
            if (wireDsd != sourceDsd) return "RLNet · DSD · " + dsdRate(wireDsd) + " ← " + source;
            return "RLNet · " + source;
        }
        if (transfer.rate > 0) {
            int wireRate = transfer.wireRate > 0 ? transfer.wireRate : transfer.rate;
            int fallbackBits = transfer.validBits > 0 ? transfer.validBits : transfer.bits;
            int wireBits = transfer.wireBits > 0 ? transfer.wireBits : fallbackBits;
            int sourceRate = transfer.sourceRate > 0 ? transfer.sourceRate : transfer.rate;
            int sourceBits = transfer.sourceBits > 0 ? transfer.sourceBits : fallbackBits;
            String wire = "PCM " + rate(wireRate) + " · " + wireBits + " bit";
            String source = "PCM " + rate(sourceRate) + " · " + sourceBits + " bit";
            if (wireRate != sourceRate || wireBits != sourceBits)
                return "RLNet · " + wire + " ← " + source;
            return "RLNet · " + wire;
        }
        return UiStrings.t("RLNet · 正在连接电脑输出");
    }
    boolean castActive() { return phoneCastState() != null || casting.active(); }
    String castRoute() { return phoneCastState() != null ? phoneCastFormat(phoneCastState()) : casting.route(); }
    String remoteSummary() { return remoteController.active() ? remoteViews.header() : UiStrings.t("连接电脑的曲库与音乐台"); }
    void openRemote() { remoteViews.begin(); }
    void toggleLocal() { toggle(); }
    void stepLocal(boolean forward) {
        if (service == null) return;
        if (phoneCastState() != null) { phoneCast.step(forward ? 1 : -1, false); return; }
        if (forward) service.next(); else service.previous();
    }
    PlayerUi ui() { return ui; }
    PlayerUi shellUi() { return shell; }
    android.util.Size availableWindowDp() {
        android.content.res.Configuration configuration = getResources().getConfiguration();
        if (Build.VERSION.SDK_INT < 30)
            return new android.util.Size(configuration.screenWidthDp, configuration.screenHeightDp);
        android.view.WindowMetrics metrics = getWindowManager().getCurrentWindowMetrics();
        android.graphics.Rect bounds = metrics.getBounds();
        android.graphics.Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
        float density = getResources().getDisplayMetrics().density;
        return new android.util.Size(Math.max(1, Math.round((bounds.width() - insets.left - insets.right) / density)),
                Math.max(1, Math.round((bounds.height() - insets.top - insets.bottom) / density)));
    }

    private void onShellBounds(LinearLayout root) {
        float density = getResources().getDisplayMetrics().density;
        int width = Math.round((root.getWidth() - root.getPaddingLeft() - root.getPaddingRight()) / density);
        int height = Math.round((root.getHeight() - root.getPaddingTop() - root.getPaddingBottom()) / density);
        if (width < 1 || height < 1) return;
        if (Math.abs(width - usableWidthDp) <= 1 && Math.abs(height - usableHeightDp) <= 1
                && (screen == NOW || (width > height) == wide)) return;
        measuredWidthDp = width;
        measuredHeightDp = height;
        root.post(() -> {
            if (!closed && root == shellRoot) relayoutWindow();
        });
    }

    boolean largeScreen() {
        return largeLayout(usableWidthDp, usableHeightDp,
                (getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK)
                        == Configuration.UI_MODE_TYPE_TELEVISION);
    }

    static boolean largeLayout(int width, int height, boolean television) {
        return width > height && (television || width >= 1050 && height >= 520);
    }

    private int railWidthDp() { return largeScreen() ? 108 : compactLandscape() ? 65 : 68; }
    private int shellHeaderDp() { return largeScreen() ? 70 : 48; }
    int shellControlDp() { return largeScreen() ? 62 : 48; }
    int listeningBarHeightDp() { return largeScreen() ? 80 : compactLandscape() ? 48 : wide ? 54 : 64; }
    int miniPlayerHeightDp() { return largeScreen() ? 70 : wide ? 48 : 55; }
    boolean compactLandscape() { return wide && !largeScreen() && usableHeightDp < 380; }
    boolean hasShellHeader() { return shellRoot != null; }
    RemotePlaybackViews remoteViews() { return remoteViews; }
    void refreshOutputIndicator() {
        if (shellOutputButton == null || deviceScreen == null || shell == null) return;
        boolean highlighted = deviceScreen.outputHighlighted();
        shellOutputButton.change(deviceScreen.outputIconName(), highlighted ? shell.accent : shell.copy);
        shellOutputButton.setContentDescription(deviceScreen.outputDescription());
    }
    void onUsbHardwareChanged(boolean attached, android.hardware.usb.UsbDevice device) {
        refreshOutputIndicator();
        if (!attached) {
            lastNotifiedUsbDeviceId = -1;
            return;
        }
        if (visible && !remoteMode() && device != null && service != null && !service.usbExclusiveRequested()) {
            android.hardware.usb.UsbManager usb = getSystemService(android.hardware.usb.UsbManager.class);
            if (usb != null && usb.hasPermission(device) && lastNotifiedUsbDeviceId != device.getDeviceId()) {
                lastNotifiedUsbDeviceId = device.getDeviceId();
                toast(UiStrings.f("检测到 %1$s，可从顶部输出菜单切回 USB 独占。", UsbPlaybackTarget.displayName(device)));
            }
        }
    }
    void exitRemoteToLocal() {
        if (!remoteMode()) return;
        ListeningMode target = ListeningMode.lastLocal(this);
        remoteController.setForeground(false);
        remoteController.disconnect();
        target.save(this);
        if (target == ListeningMode.CUSTOM) {
            activateStudioBank();
            navigate(STUDIO);
        } else {
            StudioBank config = listeningSettings();
            if (service != null) service.applyProcessing(config.preset, config.multiplier, config.playbackEffects());
            navigate(LISTEN);
        }
    }
    int contentWidthDp() { return Math.max(1, usableWidthDp - (wide && screen != NOW ? railWidthDp() : 0)); }
    int contentHeightDp() {
        if (content != null && content.getHeight() > 0)
            return Math.round(content.getHeight() / getResources().getDisplayMetrics().density);
        int playbackBar = screen == NOW ? 0
                : screen == LISTEN ? listeningBarHeightDp()
                : remoteMode() || current() != null ? miniPlayerHeightDp() : 0;
        return Math.max(1, usableHeightDp - (wide && screen == NOW ? 0 : shellHeaderDp()) - playbackBar - (!wide && screen != NOW ? 55 : 0));
    }
    boolean wide() { return wide; }
    boolean closed() { return closed; }
    boolean playing() {
        if (casting != null && casting.active()) return !casting.isPaused();
        MobileRtaNet.State transfer = phoneCastState();
        if (transfer != null) return transfer.phase != MobileRtaNet.Phase.PAUSED;
        PlaybackService.State state = playback();
        return state != null && state.playing;
    }
    MusicLibrary.Track current() { PlaybackService.State state = playback(); return state == null ? null : state.track; }
    PlaybackService.State playback() { return service == null ? null : service.state(); }
    PlaybackService outputService() { return service; }
    private String playbackKey() {
        PlaybackService.State s = playback();
        if (s == null) return "";
        return (s.track == null ? "" : s.track.id) + ":" + s.playing + ":" + s.paused + ":"
                + s.preparing + ":" + s.repeat + ":" + s.shuffle + ":" + s.queue.size() + ":" + s.index + ":" + output();
    }

    static String listenDetails(PlaybackService.State state) {
        if (state == null || state.track == null) return UiStrings.t("选择音源后，这里会显示引擎与播放设备的输出格式。");
        StringBuilder result = new StringBuilder(state.track.title);
        PlaybackService.ProcessingFacts facts = state.processingFacts;
        if (facts.usbNativeDsdActive) {
            boolean direct = facts.usbNativeDsdRate == facts.sourceRate;
            String engine;
            if (facts.usbDop) {
                engine = facts.sourceBits > 1 ? UiStrings.t("PCM 转 DSD · DoP")
                        : UiStrings.f("%1$s · DoP", direct ? UiStrings.t("DSD 原速直送") : UiStrings.t("DSD 重调制"));
            } else if (facts.sourceBits > 1) {
                engine = UiStrings.t("PCM 转原生 DSD");
            } else {
                engine = direct ? UiStrings.t("原生 DSD 直送") : UiStrings.t("原生 DSD 重调制");
            }
            result.append(UiStrings.t("\n引擎 · ")).append(engine);
        } else if (state.dsdMultiple > 0) {
            result.append(UiStrings.t("\n引擎 · DSD")).append(state.dsdMultiple);
            if (state.targetRate > 0) result.append(" · ").append(dsdRate(state.targetRate));
        } else if (state.targetRate > 0) result.append(UiStrings.t("\n引擎 · PCM ")).append(rate(state.targetRate));
        if (state.processingFacts.usbExclusive) {
            PlaybackService.ProcessingFacts usb = state.processingFacts;
            if (usb.usbCompletedFrames == 0) result.append(UiStrings.t("\nUSB 独占 · 等待 DAC 接收"));
            else if (usb.usbDop) {
                result.append('\n').append(UiStrings.t("USB 实际送出")).append(" · ")
                        .append(UiStrings.f("DoP · %1$s · %2$s 载波", dsdRate(usb.usbNativeDsdRate), rate(usb.usbRate)));
            } else if (usb.usbNativeDsdActive) {
                result.append(UiStrings.t("\nUSB 已送出 · 原生 DSD ")).append(dsdRate(usb.usbNativeDsdRate));
            } else {
                result.append(UiStrings.t("\nUSB 已送出 · PCM ")).append(rate(usb.usbRate)).append(" · ").append(usb.usbBits).append(UiStrings.t(" 位"));
                if (state.dsdMultiple > 0) result.append(UiStrings.t(" · DSD 转 PCM 监听"));
                else if (usb.usbPcmDigitalUnity) result.append(UiStrings.t(" · 原电平"));
            }
            if (state.error != null && !state.error.isEmpty()) result.append("\n").append(state.error);
        } else if (state.monitorRate > 0) {
            boolean sameRate = state.dsdMultiple == 0 && state.targetRate == state.monitorRate;
            if (state.writtenFrames == 0 && (state.preparing || state.buffering)) {
                result.append(UiStrings.t("\nAndroid 已接受的 PCM 格式 · ")).append(rate(state.monitorRate));
            } else {
                result.append(sameRate ? UiStrings.t("\n同率 PCM 交给 Android · ") : UiStrings.t("\nAndroid PCM 监听 · ")).append(rate(state.monitorRate));
            }
            if (state.dsdMultiple == 0 && state.targetRate > 0 && !sameRate) {
                result.append(UiStrings.t("\n引擎和 Android 播放通道采用不同的采样率"));
            }
        } else if (state.preparing || state.buffering) {
            result.append(UiStrings.t("\n正在准备 Android PCM 输出"));
        } else if (state.error != null && !state.error.isEmpty()) result.append("\n").append(state.error);
        if (state.buffering) result.append(UiStrings.t(" · 正在缓冲"));
        if (state.scanning) {
            result.append(UiStrings.t("\n正在测峰"));
            if (state.scanTotalFrames > 0) {
                result.append(" · ").append(Math.min(100, 100 * state.scanFrames / state.scanTotalFrames)).append('%');
            }
            if (state.scanMs > 0) result.append(UiStrings.t(" · 已扫描 ")).append(time(state.scanMs));
        } else if (state.renderedFrames > 0 && (state.preparing || state.buffering)) {
            result.append(UiStrings.t("\n已生成监听 PCM ")).append(state.renderedFrames).append(UiStrings.t(" 帧"));
            if (state.renderedMs > 0) result.append(" · ").append(time(state.renderedMs));
        }
        return result.toString();
    }

    private void refreshProgress() {
        if (remoteMode()) return;
        PlaybackService.State s = playback();
        if (signalCard != null && signalCard.isOpen()) signalCard.update(s);
        if (deviceScreen != null && screen == DEVICES) deviceScreen.update(s);
        if (studio != null && screen == STUDIO) studio.updatePlaybackFacts(s);
        MusicLibrary.Track lyricTrack = casting != null && casting.active() && casting.track() != null
                ? casting.track() : (s == null ? null : s.track);
        if (lyrics != null) lyrics.sync(lyricTrack, playbackPosition(s));
        if (s == null && (casting == null || !casting.active())) return;
        MobileRtaNet.State transfer = phoneCastState();
        if (nowStatus != null) {
            nowStatus.setText(casting != null && casting.active() ? casting.route()
                    : transfer != null ? phoneCastFormat(transfer)
                    : s == null ? "" : s.error != null && !s.error.isEmpty() ? s.error : s.message);
        }
        if (seek != null && !seeking) {
            long position = playbackPosition(s), duration = playbackDuration(s);
            seek.setProgress(duration <= 0 ? 0 : (int) Math.min(1000, 1000 * position / duration));
            clockPosition.setText(time(position)); clockDuration.setText(time(duration));
        }
    }

    private long playbackPosition(PlaybackService.State local) {
        if (casting != null && casting.active()) return casting.positionMs();
        MobileRtaNet.State transfer = phoneCastState();
        return transfer != null && transfer.rate > 0 ? transfer.positionMs() : local == null ? 0 : local.positionMs;
    }

    long playbackDuration(PlaybackService.State local) {
        if (casting != null && casting.active() && casting.durationMs() > 0) return casting.durationMs();
        MobileRtaNet.State transfer = phoneCastState();
        return transfer != null && transfer.durationMs() > 0 ? transfer.durationMs() : local == null ? 0 : local.durationMs;
    }

    private void seekPlayback(long position) {
        if (casting != null && casting.active()) casting.seekTo(position);
        else if (phoneCastState() != null) phoneCast.seek(position);
        else if (service != null) service.seekTo(position);
    }

    void syncLyrics() {
        PlaybackService.State state = playback();
        MusicLibrary.Track lyricTrack = casting != null && casting.active() && casting.track() != null
                ? casting.track() : (state == null ? null : state.track);
        lyrics.sync(lyricTrack, playbackPosition(state));
    }

    long lyricPosition() {
        if (casting != null && casting.active()) return casting.positionMs();
        MobileRtaNet.State transfer = phoneCastState();
        return transfer != null && transfer.rate > 0 ? transfer.positionMs() : service == null ? 0 : service.position();
    }

    boolean showingNowLyrics() { return screen == NOW && wide && nowLyrics; }
    boolean onNowPage() { return screen == NOW; }

    void toggleNowLyrics() {
        if (screen != NOW) return;
        if (!remoteMode()) {
            selectNowPage(nowPage == 2 ? 1 : 2);
            return;
        }
        if (!wide) return;
        if (showingNowLyrics()) { closeNowLyrics(); return; }
        nowLyrics = true;
        rebuild();
    }

    private void closeNowLyrics() {
        nowLyrics = false;
        rebuild();
    }

    void showLyrics(MusicLibrary.Track track) {
        MusicLibrary.Track playing = casting != null && casting.active() && casting.track() != null
                ? casting.track() : current();
        if (screen == NOW && !remoteMode() && track != null && playing != null && track.id.equals(playing.id)) {
            selectNowPage(2);
        } else if (screen == NOW && wide && track != null && playing != null && track.id.equals(playing.id)) {
            if (!showingNowLyrics()) toggleNowLyrics();
        } else lyrics.show(track);
    }
    void seekLyric(MusicLibrary.Track track, long timeMs) {
        MusicLibrary.Track active = casting != null && casting.active() && casting.track() != null
                ? casting.track() : current();
        if (active != null && active.id.equals(track.id)) seekPlayback(timeMs);
    }

    String output() {
        if (casting != null && casting.active()) return casting.route();
        if (phoneCastState() != null) return phoneCastFormat(phoneCastState());
        if (service != null && service.usbExclusiveRequested())
            return UiStrings.f("%1$s · USB 独占", service.usbExclusiveLabel());
        PlaybackService.State s = playback();
        return s == null || s.outputDevice == null || s.outputDevice.isEmpty() ? UiStrings.t("Android 系统音频") : s.outputDevice;
    }

    ImageView artwork(MusicLibrary.Track track, boolean hero) {
        PlayerUi palette = ui;
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setBackground(palette.box(palette.raised, hero ? 0 : 7, false));
        image.setClipToOutline(!hero);
        image.setImageResource(track == null && hero ? R.drawable.rl_home_landscape : R.drawable.rl_vinyl_fallback);
        if (track != null) {
            image.setContentDescription(UiStrings.f("专辑封面 · %1$s", (track.album.isEmpty() ? track.title : track.album)));
            image.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) {
                    if (closed) return;
                    artworkViews.put(image, track);
                    loadTrackArtwork(image, track);
                }

                @Override public void onViewDetachedFromWindow(View view) {
                    artworkViews.remove(image);
                    image.setTag(null);
                }
            });
        }
        return image;
    }

    private void loadTrackArtwork(ImageView image, MusicLibrary.Track track) {
        Object previous = image.getTag();
        Object request = new Object();
        image.setTag(request);
        MetadataRepository repo = MetadataRepository.get(this);
        images.execute(() -> {
            if (closed) return;
            Uri cover = repo.cover(track);
            main.post(() -> {
                if (closed || image.getTag() != request) return;
                if (cover == null || !cover.equals(previous)) image.setImageResource(R.drawable.rl_vinyl_fallback);
                loadImage(image, cover);
                if (!remoteMode() && image.isAttachedToWindow()) repo.requestVisibleCover(track, false, cover);
            });
        });
    }

    void loadImage(ImageView image, Uri uri) {
        image.setTag(uri);
        Object request = new Object();
        imageLoads.put(image, request);
        long revision = imageRevision;
        if (uri == null) return;
        Bitmap loaded = artworkCache.get(uri);
        if (loaded != null) image.setImageBitmap(loaded);
        else images.execute(() -> {
            if (closed) return;
            Bitmap bitmap = CoverBitmap.read(getContentResolver(), uri, 800);
            main.post(() -> {
                boolean current = !closed && imageLoads.get(image) == request && uri.equals(image.getTag());
                if (current && revision == imageRevision) {
                    if (bitmap == null) return;
                    artworkCache.put(uri, bitmap);
                    image.setImageBitmap(bitmap);
                } else {
                    if (bitmap != null) bitmap.recycle();
                    if (current) loadImage(image, uri);
                }
            });
        });
    }

    ImageView albumArtwork(List<MusicLibrary.Track> tracks, String title) {
        ImageView image = artwork(null, false);
        image.setContentDescription(UiStrings.f("专辑封面 · %1$s", title));
        image.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {
                if (closed) return;
                albumArtworkViews.put(image, tracks);
                loadAlbumArtwork(image, tracks);
            }

            @Override public void onViewDetachedFromWindow(View view) {
                albumArtworkViews.remove(image);
                image.setTag(null);
            }
        });
        return image;
    }

    private void loadAlbumArtwork(ImageView image, List<MusicLibrary.Track> tracks) {
        Object previous = image.getTag();
        Object request = new Object();
        image.setTag(request);
        MetadataRepository repo = MetadataRepository.get(this);
        images.execute(() -> {
            if (closed) return;
            Uri cover = repo.albumCover(tracks);
            main.post(() -> {
                if (closed || image.getTag() != request) return;
                if (cover == null || !cover.equals(previous)) image.setImageResource(R.drawable.rl_vinyl_fallback);
                loadImage(image, cover);
                if (!remoteMode() && image.isAttachedToWindow() && !tracks.isEmpty())
                    repo.requestVisibleCover(tracks.get(0), true, cover);
            });
        });
    }

    void invalidateArtwork(Uri uri) {
        if (uri == null) return;
        invalidateImageCache(uri);
        MetadataRepository repo = MetadataRepository.get(this);
        for (Map.Entry<ImageView, MusicLibrary.Track> entry : artworkViews.entrySet()) {
            ImageView view = entry.getKey();
            if (view != null && view.isAttachedToWindow() && uri.equals(repo.cover(entry.getValue()))) loadImage(view, uri);
        }
        if (service != null) service.coverUpdated(uri);
    }

    private void invalidateImageCache(Uri uri) {
        imageRevision++;
        artworkCache.remove(uri);
    }

    private void refreshOpenCovers() {
        Map<String, MusicLibrary.Track> resolved = new HashMap<>();
        MetadataRepository repo = MetadataRepository.get(this);
        for (Map.Entry<ImageView, MusicLibrary.Track> entry : artworkViews.entrySet()) {
            ImageView view = entry.getKey();
            if (view == null || !view.isAttachedToWindow()) continue;
            MusicLibrary.Track old = entry.getValue();
            MusicLibrary.Track track = resolved.computeIfAbsent(old.id, id -> currentMetadata(old));
            entry.setValue(track);
            Uri cover = repo.cover(track);
            if (!view.hasOnClickListeners())
                view.setContentDescription(UiStrings.f("专辑封面 · %1$s", (track.album.isEmpty() ? track.title : track.album)));
            if (cover != null) {
                if (!cover.equals(view.getTag())) view.setImageResource(R.drawable.rl_vinyl_fallback);
                loadImage(view, cover);
            } else if (view.getTag() != null) {
                view.setTag(null);
                view.setImageResource(R.drawable.rl_vinyl_fallback);
            }
        }
    }

    void heading(LinearLayout parent, String title) {
        TextView view = ui.label(title, 30, ui.ink, true);
        view.setPadding(0, ui.dp(4), 0, ui.dp(13)); parent.addView(view);
    }
    void section(LinearLayout parent, String title, String link, Runnable action) {
        LinearLayout row = ui.row(); row.setPadding(0, ui.dp(15), 0, ui.dp(9));
        row.addView(ui.label(title, 18, ui.ink, true), ui.weight());
        if (link != null) {
            TextView button = ui.label(link, 13, ui.muted, false);
            if (action != null) ui.click(button, null, action);
            row.addView(button);
        }
        parent.addView(row);
    }
    View line(LinearLayout parent, String icon, String title, String subtitle, Runnable action) {
        LinearLayout row = ui.row(); row.setMinimumHeight(ui.dp(58));
        if (icon != null) {
            PlayerUi.Icon glyph = ui.icon(icon, ui.muted); glyph.setBackground(ui.box(ui.tint, 8, false));
            row.addView(glyph, ui.size(38, 38)); ui.gap(row, 9);
        }
        LinearLayout words = ui.stack(); words.setPadding(0, ui.dp(7), 0, ui.dp(7));
        words.addView(ui.label(title, 15, ui.ink, true));
        if (!subtitle.isEmpty()) { ui.gap(words, 4); words.addView(ui.label(subtitle, 12, ui.muted, false)); }
        row.addView(words, ui.weight());
        if (action != null) { row.addView(ui.label("›", 19, ui.muted, false)); ui.click(row, null, action); }
        parent.addView(row); ui.rule(parent);
        return row;
    }
    void hint(LinearLayout parent, String text) {
        TextView view = ui.label(text, 13, ui.muted, false); view.setPadding(0, ui.dp(8), 0, ui.dp(14)); parent.addView(view);
    }
    void confirm(String title, String message, Runnable action) {
        dialog().setTitle(title).setMessage(message).setPositiveButton(UiStrings.t("确认"), (d, i) -> action.run())
                .setNegativeButton(UiStrings.t("取消"), null).show();
    }
    android.content.Context dialogContext() { return this; }
    PlayerDialog.Builder dialog() { return new PlayerDialog.Builder(this, ui()); }
    void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); }

    static String credit(MusicLibrary.Track track) {
        String artist = track.displayArtist(), album = track.displayAlbum();
        return artist.isEmpty() ? album : album.isEmpty() ? artist : artist + " · " + album;
    }
    static String time(long millis) { return String.format(Locale.ROOT, "%02d:%02d", millis / 60000, millis / 1000 % 60); }
    static String cueRange(MusicLibrary.Track track) {
        return cueTime(track.cueStart75) + " – " + (track.cueEnd75 < 0 ? UiStrings.t("文件末尾") : cueTime(track.cueEnd75));
    }

    private static String cueTime(long ticks) {
        return String.format(Locale.ROOT, "%02d:%02d.%03d", ticks / 4500, ticks / 75 % 60, ticks % 75 * 1000 / 75);
    }
    static String rate(int hz) {
        if (hz <= 0) return UiStrings.t("待识别");
        if (hz >= 1_000_000) return dsdRate(hz);
        return java.math.BigDecimal.valueOf(hz, 3).stripTrailingZeros().toPlainString() + " kHz";
    }
    static String dsdRate(int hz) { return hz <= 0 ? UiStrings.t("待识别") : java.math.BigDecimal.valueOf(hz, 6).stripTrailingZeros().toPlainString() + " MHz"; }
    static String message(Throwable error) {
        if (error instanceof java.net.SocketTimeoutException) return UiStrings.t("连接或读取超时");
        if (error instanceof java.net.ConnectException) return UiStrings.t("连接失败，请核对地址和局域网访问");
        String description = error.getLocalizedMessage();
        return description == null ? error.getClass().getSimpleName() : UiStrings.nativeError(description);
    }
    static String format(MusicLibrary.Track track) {
        String mime = track.mimeType == null || track.mimeType.isEmpty() ? UiStrings.t("音频")
                : track.mimeType.replace("audio/", "").replace("x-", "").toUpperCase(Locale.ROOT);
        if (track.sourceDsdLevel > 0) return mime + " · DSD" + track.sourceDsdLevel + " · " + dsdRate(track.sourceDsdRate);
        return mime + " · " + (track.bitsPerSample > 0 ? UiStrings.f("%1$s 位 · ", track.bitsPerSample) : "") + rate(track.sampleRate);
    }

    private static final class BatchExportTask {
        final List<MusicLibrary.Track> tracks;
        final StudioBank settings;
        final BatchAudioExport export = new BatchAudioExport();
        boolean choosingDirectory = true;

        final MultilevelExport experiment;
        BatchExportTask(List<MusicLibrary.Track> tracks, StudioBank settings,MultilevelExport experiment) {
            this.experiment=experiment;
            this.tracks = tracks;
            this.settings = settings;
        }
    }

    private static final class ExportTask {
        final MusicLibrary.Track track;
        final StudioBank settings;
        final int dsdMultiple;
        final boolean toCast;
        volatile boolean cancelled;
        boolean chooserOpen, copying;
        File file;
        org.json.JSONObject facts;
        private Thread runner;

        ExportTask(MusicLibrary.Track track, StudioBank settings, int dsdMultiple, boolean toCast) {
            this.track = track;
            this.settings = settings;
            this.dsdMultiple = dsdMultiple;
            this.toCast = toCast;
        }

        boolean dsf() { return dsdMultiple != 0; }

        synchronized boolean begin() {
            if (cancelled) return false;
            runner = Thread.currentThread();
            return true;
        }

        synchronized void cancel() {
            cancelled = true;
            if (runner != null) runner.interrupt();
        }

        synchronized void end() {
            if (runner == Thread.currentThread()) {
                runner = null;
                Thread.interrupted();
            }
        }
    }
}
