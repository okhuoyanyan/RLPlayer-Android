package org.rlplayer.android;

import android.content.res.ColorStateList;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class PlaylistTrackPicker {
    private static final int PAGE = MusicLibrary.PLAYLIST_PICKER_PAGE_SIZE;
    private final MainActivity activity;
    private final MusicLibrary library;
    private final String playlist;
    private final PlayerUi ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Selection selection = new Selection();
    private final EditText search;
    private final TextView count, status, previous, next;
    private final ListView list;
    private final Rows rows = new Rows();
    private final PlayerDialog dialog;
    private final Runnable queryPage = this::queryPage;
    private int offset;
    private final Runnable libraryChanged = () -> refresh(offset, false);
    private CancellationSignal inFlight;
    private List<MusicLibrary.PlaylistChoice> page = Collections.emptyList();
    private boolean closed;

    PlaylistTrackPicker(MainActivity activity, MusicLibrary library, String playlist) {
        this.activity = activity;
        this.library = library;
        this.playlist = playlist;
        ui = activity.ui();
        LinearLayout body = ui.stack();
        search = ui.input(UiStrings.t("输入歌曲、专辑或艺人"));
        search.setSingleLine(true);
        search.setContentDescription(UiStrings.t("搜索音乐"));
        body.addView(search, ui.size(-1, -2));
        count = ui.label("", 13, ui.muted, false);
        body.addView(count, ui.size(-1, -2));
        status = ui.label("", 13, ui.muted, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(status, ui.size(-1, -2));

        list = new ListView(activity);
        list.setNestedScrollingEnabled(true);
        list.setAdapter(rows);
        int height = Math.min(350, Math.max(100, activity.getResources().getConfiguration().screenHeightDp / 3));
        body.addView(list, ui.size(-1, height));

        LinearLayout paging = ui.row();
        previous = ui.chip(UiStrings.t("上一页"), false, () -> refresh(Math.max(0, offset - PAGE), true));
        next = ui.chip(UiStrings.t("下一页"), false, () -> refresh(offset + PAGE, true));
        previous.setMinHeight(ui.dp(48));
        next.setMinHeight(ui.dp(48));
        paging.addView(previous, ui.weight());
        ui.gap(paging, 8);
        paging.addView(next, ui.weight());
        body.addView(paging, ui.size(-1, -2));

        dialog = activity.dialog().setTitle(UiStrings.t("向歌单添加歌曲")).setView(body)
                .setNegativeButton(UiStrings.t("取消"), null)
                .setPositiveButton(UiStrings.t("添加到歌单"), null).create();
        dialog.getButton(PlayerDialog.BUTTON_POSITIVE).setOnClickListener(v -> submit());
        dialog.setOnDismissListener(ignored -> close());
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { refresh(0, true); }
            @Override public void afterTextChanged(Editable text) {}
        });
        updateCount();
    }

    void show() {
        dialog.show();
        if (!dialog.isShowing()) {
            close();
            return;
        }
        library.addListener(libraryChanged);
        refresh(0, true);
    }

    private void refresh(int start, boolean clear) {
        if (closed) return;
        offset = start;
        if (inFlight != null) inFlight.cancel();
        main.removeCallbacks(queryPage);
        if (clear) {
            page = Collections.emptyList();
            rows.notifyDataSetChanged();
        }
        status.setVisibility(View.VISIBLE);
        status.setText(UiStrings.t("正在查找歌曲…"));
        previous.setEnabled(false);
        next.setEnabled(false);
        main.postDelayed(queryPage, 150);
    }

    private void queryPage() {
        CancellationSignal signal = new CancellationSignal();
        inFlight = signal;
        String query = search.getText().toString().trim();
        int start = offset;
        worker.execute(() -> {
            try {
                List<MusicLibrary.PlaylistChoice> result = library.playlistChoices(playlist, query, start, signal);
                main.post(() -> showPage(signal, query, result));
            } catch (OperationCanceledException ignored) {
                // A newer query or dismissal owns the UI.
            } catch (RuntimeException failure) {
                main.post(() -> {
                    if (!accept(signal)) return;
                    status.setText(UiStrings.f("操作失败 · %1$s", MainActivity.message(failure)));
                    previous.setEnabled(start > 0);
                });
            }
        });
    }

    private boolean accept(CancellationSignal signal) {
        if (closed || inFlight != signal || signal.isCanceled()) return false;
        inFlight = null;
        return true;
    }

    private void showPage(CancellationSignal signal, String query, List<MusicLibrary.PlaylistChoice> result) {
        if (!accept(signal)) return;
        if (result.isEmpty() && offset > 0) {
            refresh(0, true);
            return;
        }
        boolean more = result.size() > PAGE;
        boolean changedPage = page.isEmpty() || result.isEmpty() || !page.get(0).id.equals(result.get(0).id);
        page = result.subList(0, Math.min(PAGE, result.size()));
        boolean selectionChanged = false;
        for (MusicLibrary.PlaylistChoice choice : page)
            if (choice.existing) selectionChanged |= selection.remove(choice.id);
        rows.notifyDataSetChanged();
        if (changedPage) list.setSelection(0);
        if (selectionChanged) updateCount();
        status.setText(page.isEmpty()
                ? UiStrings.t(query.isEmpty() ? "请先把音乐添加到本机曲库" : "没有匹配的歌曲。") : "");
        status.setVisibility(page.isEmpty() ? View.VISIBLE : View.GONE);
        setPaging(previous, offset > 0);
        setPaging(next, more);
    }

    private static void setPaging(TextView action, boolean available) {
        action.setVisibility(available ? View.VISIBLE : View.INVISIBLE);
        action.setEnabled(available);
    }

    private void updateCount() {
        count.setText(UiStrings.f("已选择 %1$s", selection.size()));
        dialog.getButton(PlayerDialog.BUTTON_POSITIVE).setEnabled(selection.size() != 0);
    }

    private void submit() {
        List<String> ids = selection.snapshot();
        if (ids.isEmpty()) return;
        if (inFlight != null) inFlight.cancel();
        worker.execute(() -> {
            try {
                int added = library.addToPlaylist(playlist, ids);
                main.post(() -> {
                    if (!activity.closed()) activity.toast(added == 0
                            ? UiStrings.t("歌曲已在歌单中，或曲目不可用") : UiStrings.f("已添加 %1$s 首", added));
                });
            } catch (RuntimeException failure) {
                main.post(() -> {
                    if (!activity.closed()) activity.toast(UiStrings.f("操作失败 · %1$s", MainActivity.message(failure)));
                });
            }
        });
        close();
        dialog.dismiss();
    }

    private void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(queryPage);
        if (inFlight != null) inFlight.cancel();
        library.removeListener(libraryChanged);
        selection.clear();
        worker.shutdown();
    }

    static final class Selection {
        private final LinkedHashSet<String> ids = new LinkedHashSet<>();

        void toggle(MusicLibrary.PlaylistChoice choice, boolean checked) {
            if (choice.existing) return;
            if (checked) ids.add(choice.id); else ids.remove(choice.id);
        }

        boolean contains(String id) { return ids.contains(id); }
        boolean remove(String id) { return ids.remove(id); }
        void clear() { ids.clear(); }
        int size() { return ids.size(); }
        List<String> snapshot() { return new ArrayList<>(ids); }
    }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return page.size(); }
        @Override public MusicLibrary.PlaylistChoice getItem(int position) { return page.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convert, ViewGroup parent) {
            CheckBox check = convert == null ? new CheckBox(activity) : (CheckBox) convert;
            check.setMinHeight(ui.dp(54));
            check.setPaddingRelative(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6));
            check.setButtonTintList(ColorStateList.valueOf(ui.accent));
            MusicLibrary.PlaylistChoice choice = getItem(position);
            StringBuilder text = new StringBuilder(choice.title);
            String credit = android.text.TextUtils.join(" · ", nonempty(
                    choice.artist, choice.album, choice.existing ? UiStrings.t("已在歌单中") : ""));
            if (!credit.isEmpty()) text.append('\n').append(credit);
            check.setText(text);
            check.setTextColor(choice.existing ? ui.muted : ui.ink);
            check.setOnCheckedChangeListener(null);
            check.setChecked(choice.existing || selection.contains(choice.id));
            check.setEnabled(!choice.existing);
            check.setOnCheckedChangeListener((button, checked) -> {
                selection.toggle(choice, checked);
                updateCount();
            });
            return check;
        }

        private List<String> nonempty(String... labels) {
            List<String> credit = new ArrayList<>();
            for (String label : labels) if (!label.isEmpty()) credit.add(label);
            return credit;
        }
    }
}
