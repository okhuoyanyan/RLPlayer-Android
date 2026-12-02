package org.rlplayer.android;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.view.View;
import android.widget.ImageView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Binds only independent portraits; an album cover is never an artist image. */
final class ArtistPortraits {
    private static final int LIMIT = 8;
    private static final Map<ImageView, Binding> bindings = new WeakHashMap<>();
    private static final Map<String, Pending> pending = new LinkedHashMap<>();

    private static final class Pending {
        final List<WeakReference<ImageView>> views = new ArrayList<>();
        MetadataRepository.Request request;
    }

    private static final class Binding implements View.OnAttachStateChangeListener {
        final String name, key;
        boolean attempted;
        Binding(String name) { this.name = name; key = MetadataProvider.normalize(name); }
        @Override public void onViewAttachedToWindow(View view) {
            ImageView image = (ImageView) view;
            image.postDelayed(() -> {
                if (image.isAttachedToWindow() && bindings.get(image) == this) load(image, this);
            }, 90);
        }
        @Override public void onViewDetachedFromWindow(View view) { leave((ImageView) view, key); }
    }

    static List<String> credits(String credit) { return MetadataProvider.creditedArtists(credit); }

    static void bind(ImageView image, String artist) {
        Binding binding = new Binding(MetadataProvider.primaryArtist(artist));
        Binding old = bindings.put(image, binding);
        if (old != null) {
            image.removeOnAttachStateChangeListener(old);
            leave(image, old.key);
        }
        image.setTag(null); // Prevent a late bitmap decode for the former row.
        image.setContentDescription(binding.name.isEmpty() ? UiStrings.t("艺人头像占位") : UiStrings.f("%1$s · 艺人头像", binding.name));
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setImageDrawable(new Placeholder());
        if (!eligible(binding)) return;
        image.addOnAttachStateChangeListener(binding);
        if (image.isAttachedToWindow()) binding.onViewAttachedToWindow(image);
    }

    private static boolean eligible(Binding binding) {
        return !binding.key.isEmpty() && !binding.key.equals("未知艺人") && !binding.key.equals("unknown artist");
    }

    private static void leave(ImageView view, String key) {
        Pending job = pending.get(key);
        if (job == null) return;
        job.views.removeIf(item -> item.get() == null || item.get() == view);
        if (job.views.isEmpty()) {
            pending.remove(key);
            if (job.request != null) job.request.cancel();
        }
    }

    private static void load(ImageView image, Binding binding) {
        if (!eligible(binding) || !image.isAttachedToWindow() || !image.isShown()
                || !image.getGlobalVisibleRect(new android.graphics.Rect()) || image.getTag() instanceof Uri) return;
        String key = binding.key, name = binding.name;
        MetadataRepository repo = MetadataRepository.get(image.getContext());
        Uri cached = repo.cachedArtist(name).image;
        if (cached != null) { show(image, name, cached); return; }
        Pending running = pending.get(key);
        if (running != null) {
            running.views.removeIf(item -> item.get() == null || item.get() == image);
            if (running.views.size() < 24) running.views.add(new WeakReference<>(image));
            return;
        }
        if (binding.attempted) return;
        if (pending.size() >= LIMIT) return;
        binding.attempted = true;
        Pending job = new Pending();
        job.views.add(new WeakReference<>(image));
        pending.put(key, job);
        job.request = repo.lookupArtist(name, false, result -> {
            if (pending.get(key) != job) return;
            pending.remove(key);
            for (WeakReference<ImageView> target : job.views) {
                ImageView visible = target.get();
                Binding current = visible == null ? null : bindings.get(visible);
                if (current == null || !visible.isAttachedToWindow() || !key.equals(current.key)) continue;
                current.attempted = true;
                if (result.image != null) show(visible, name, result.image);
                else visible.setContentDescription(UiStrings.f("%1$s · 暂无可验证的头像", name));
            }
            for (Map.Entry<ImageView, Binding> entry : new ArrayList<>(bindings.entrySet())) {
                if (pending.size() >= LIMIT) break;
                ImageView visible = entry.getKey();
                if (visible != null) load(visible, entry.getValue());
            }
        });
    }

    private static void show(ImageView image, String name, Uri uri) {
        android.content.Context owner = image.getContext();
        while (owner instanceof android.content.ContextWrapper && !(owner instanceof MainActivity)) {
            android.content.Context next = ((android.content.ContextWrapper) owner).getBaseContext();
            if (next == owner) break;
            owner = next;
        }
        if (!(owner instanceof MainActivity)) return;
        ((MainActivity) owner).loadImage(image, uri);
        image.setContentDescription(UiStrings.f("%1$s · 艺人头像", name));
    }
    private static final class Placeholder extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        @Override public void draw(Canvas canvas) {
            float size = Math.min(getBounds().width(), getBounds().height());
            float x = getBounds().exactCenterX(), y = getBounds().exactCenterY();
            paint.setColor(0xff637f77); canvas.drawCircle(x, y, size * .47f, paint);
            paint.setColor(0xffd2e6dc); canvas.drawCircle(x, y - size * .12f, size * .11f, paint);
            canvas.drawRoundRect(x - size * .18f, y + size * .03f, x + size * .18f, y + size * .24f, size * .08f, size * .08f, paint);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
