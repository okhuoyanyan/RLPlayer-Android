package org.rlplayer.android;

import java.util.ArrayList;

/** Owns only the sheets opened from the settings entry point. */
final class SettingsNavigation {
    private final ArrayList<PlayerDialog> pages = new ArrayList<>();
    private final Runnable onClosed;
    private boolean onDevices;
    private long revision;

    SettingsNavigation(Runnable onClosed) { this.onClosed = onClosed; }
    boolean showingDevices() { return onDevices; }

    void show(PlayerDialog page) {
        if (top() == page) return;
        revision++;
        int boundary = onDevices ? 1 : 0;
        for (int index = pages.size() - 1; index >= boundary; index--) {
            if (!page.heading().isEmpty() && pages.get(index).heading().equals(page.heading())) {
                closeFrom(index);
                break;
            }
        }
        PlayerDialog previous = top();
        if (previous != null) previous.hide();
        page.useSettingsNavigation(this, !pages.isEmpty());
        pages.add(page);
    }

    void enterDevices() {
        revision++;
        onDevices = true;
        if (top() != null) top().hide();
    }

    void leaveDevices() {
        revision++;
        closeFrom(1);
        onDevices = false;
    }

    void restore() {
        PlayerDialog page = top();
        if (page != null) page.show();
    }

    void close() {
        revision++;
        closeFrom(0);
        onDevices = false;
    }

    boolean current(PlayerDialog page) {
        return top() == page && !(onDevices && pages.size() == 1);
    }

    void finished(PlayerDialog page) {
        // A row can dismiss its dialog and synchronously open a child.
        // In that case this page remains the parent of the new dialog.
        if (!current(page)) return;
        page.hide();
        long pending = ++revision;
        page.body.post(() -> { if (revision == pending && current(page)) back(page); });
    }

    void back(PlayerDialog page) {
        if (!current(page)) return;
        revision++;
        closeFrom(pages.size() - 1);
        if (pages.isEmpty()) onClosed.run();
        else if (!onDevices || pages.size() > 1) restore();
    }

    private PlayerDialog top() { return pages.isEmpty() ? null : pages.get(pages.size() - 1); }

    private void closeFrom(int index) {
        while (pages.size() > index) pages.remove(pages.size() - 1).closeSettingsWindow();
    }
}
