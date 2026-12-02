package org.rlplayer.android;

import android.app.Dialog;
import android.content.Context;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.ListAdapter;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public final class PhysicalRemote {
    private PhysicalRemote() {}

    public static KeyEvent map(KeyEvent event, View focus) {
        if (event.getAction() == KeyEvent.ACTION_MULTIPLE || !event.hasNoModifiers()) return event;
        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_BUTTON_B) key = KeyEvent.KEYCODE_BACK;
        else if (focus == null || !focus.onCheckIsTextEditor()) {
            if (key == KeyEvent.KEYCODE_BUTTON_A || key == KeyEvent.KEYCODE_NUMPAD_ENTER
                    || key == KeyEvent.KEYCODE_ENTER) key = KeyEvent.KEYCODE_DPAD_CENTER;
        }
        if (key == event.getKeyCode()) return event;
        return new KeyEvent(event.getDownTime(), event.getEventTime(), event.getAction(), key, event.getRepeatCount(),
                event.getMetaState(), event.getDeviceId(), event.getScanCode(), event.getFlags(), event.getSource());
    }

    public static boolean closeKeyboard(KeyEvent event, View focus) {
        if (android.os.Build.VERSION.SDK_INT < 30 || event.getKeyCode() != KeyEvent.KEYCODE_BUTTON_B
                || !event.hasNoModifiers() || focus == null || !focus.onCheckIsTextEditor()) return false;
        android.view.WindowInsets insets = focus.getRootWindowInsets();
        if (insets == null || !insets.isVisible(android.view.WindowInsets.Type.ime())) return false;
        android.view.WindowInsetsController controller = focus.getWindowInsetsController();
        if (controller == null) return false;
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) controller.hide(android.view.WindowInsets.Type.ime());
        return true;
    }

    static class KeyDialog extends Dialog {
        KeyDialog(Context context) { super(context); }
        KeyDialog(Context context, int theme) { super(context, theme); }

        @Override public boolean dispatchKeyEvent(KeyEvent event) {
            View focus = getCurrentFocus();
            return closeKeyboard(event, focus) || super.dispatchKeyEvent(map(event, focus));
        }
    }

    public static Anchor remember(View root, View focus) {
        if (root == null || focus == null || root.isInTouchMode() || !focus.isFocusable()) return null;
        List<Integer> path = new ArrayList<>();
        for (View element = focus; element != root;) {
            if (!(element.getParent() instanceof ViewGroup group)) return null;
            path.add(0, group.indexOfChild(element));
            element = group;
        }
        Object tag = focus.getTag();
        int position = AdapterView.INVALID_POSITION;
        int offset = 0;
        ItemIdentity item = null;
        if (focus instanceof AbsListView list) {
            ListAdapter adapter = list.getAdapter();
            int selected = list.getSelectedItemPosition();
            if (validItem(adapter, selected)) {
                position = selected;
                item = identity(adapter, selected);
                View row = list.getChildAt(selected - list.getFirstVisiblePosition());
                if (row != null) offset = row.getTop() - list.getPaddingTop();
            }
        }
        return new Anchor(tag instanceof String text ? text : "", caption(focus), path, position, item, offset);
    }

    public static final class Anchor {
        private final String tag, text;
        private final List<Integer> path;
        private final int index, offset;
        private final ItemIdentity item;

        private Anchor(String tag, String text, List<Integer> path, int index, ItemIdentity item, int offset) {
            this.tag = tag;
            this.text = text;
            this.path = path;
            this.index = index;
            this.item = item;
            this.offset = offset;
        }

        public boolean restore(View root) {
            View target = tag.isEmpty() ? null : root.findViewWithTag(tag);
            if (!canFocus(target)) {
                target = root;
                for (int component : path) {
                    if (!(target instanceof ViewGroup group)) { target = null; break; }
                    target = group.getChildAt(component);
                }
                if (!text.isEmpty() && (!canFocus(target) || !text.equals(caption(target)))) target = findCaption(root, text);
            }
            if (!canFocus(target) || !target.requestFocus()) return false;
            if (target instanceof AbsListView list && index >= 0) restoreItem(list);
            return true;
        }

        private void restoreItem(AbsListView list) {
            ListAdapter adapter = list.getAdapter();
            if (adapter == null || adapter.isEmpty()) return;
            int count = adapter.getCount();
            int selected = Math.min(index, count - 1);
            if (item != null && !item.equals(identity(adapter, selected))) {
                for (int candidate = 0; candidate < count; candidate++) {
                    if (item.equals(identity(adapter, candidate))) { selected = candidate; break; }
                }
            }
            if (!validItem(adapter, selected)) return;
            if (list instanceof ListView rows) rows.setSelectionFromTop(selected, offset);
            else list.setSelection(selected);
        }
    }

    private record ItemIdentity(long id, String key) {}

    private static boolean validItem(ListAdapter adapter, int position) {
        return adapter != null && position >= 0 && position < adapter.getCount() && adapter.isEnabled(position);
    }

    private static ItemIdentity identity(ListAdapter adapter, int position) {
        if (!validItem(adapter, position)) return null;
        try {
            if (adapter.hasStableIds()) {
                long id = adapter.getItemId(position);
                if (id != AdapterView.INVALID_ROW_ID) return new ItemIdentity(id, "");
            }
            String key = itemKey(adapter.getItem(position));
            return key.isEmpty() ? null : new ItemIdentity(AdapterView.INVALID_ROW_ID, key);
        } catch (IndexOutOfBoundsException changed) { return null; }
    }

    private static boolean canFocus(View view) {
        return view != null && view.isFocusable() && view.isEnabled() && view.isShown();
    }

    private static String caption(View view) {
        CharSequence description = view.getContentDescription();
        if (description != null) return description.toString();
        return view instanceof TextView label ? label.getText().toString() : "";
    }

    private static View findCaption(View root, String expected) {
        if (canFocus(root) && expected.equals(caption(root))) return root;
        if (root instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                View found = findCaption(group.getChildAt(index), expected);
                if (found != null) return found;
            }
        }
        return null;
    }

    interface KeyedItem { String focusKey(); }

    private static String itemKey(Object item) {
        if (item instanceof KeyedItem keyed) return keyed.focusKey();
        if (item instanceof MusicLibrary.Track track) return track.id;
        if (item instanceof org.json.JSONObject object) return object.optString("id");
        if (item instanceof LocalLyrics.Line line) return line.timeMs + ":" + line.text;
        return item instanceof CharSequence text ? text.toString() : "";
    }
}
