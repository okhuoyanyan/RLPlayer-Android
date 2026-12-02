package org.rlplayer.android;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.IOException;
import java.io.InputStream;

final class CoverBitmap {
    private static final int MAX_EDGE = 2048;
    private static final int MAX_SOURCE_EDGE = 8192;

    private CoverBitmap() {}

    static byte[] fit(byte[] source) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(source, 0, source.length, options);
        int edge = Math.max(options.outWidth, options.outHeight);
        if (options.outWidth < 1 || options.outHeight < 1 || edge > MAX_SOURCE_EDGE) return null;
        if (edge <= MAX_EDGE) return source;

        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while ((edge + options.inSampleSize - 1) / options.inSampleSize > MAX_EDGE) options.inSampleSize *= 2;
        Bitmap picture = BitmapFactory.decodeByteArray(source, 0, source.length, options);
        if (picture == null) return null;
        try (java.io.ByteArrayOutputStream resized = new java.io.ByteArrayOutputStream()) {
            return picture.compress(Bitmap.CompressFormat.JPEG, 92, resized) ? resized.toByteArray() : null;
        } finally { picture.recycle(); }
    }

    static String fingerprint(Bitmap source) {
        int grid = 8;
        Bitmap small = Bitmap.createScaledBitmap(source, grid, grid, true);
        try {
            int[] pixels = new int[grid * grid];
            small.getPixels(pixels, 0, grid, 0, 0, grid, grid);
            StringBuilder key = new StringBuilder(pixels.length);
            for (int color : pixels) {
                int red = (color >>> 20) & 15, green = (color >>> 12) & 15, blue = (color >>> 4) & 15;
                key.append((char) ((red << 8) | (green << 4) | blue));
            }
            return key.toString();
        } finally {
            if (small != source) small.recycle();
        }
    }

    static Bitmap read(ContentResolver resolver, Uri uri, int longestEdge) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try {
            try (InputStream input = resolver.openInputStream(uri)) {
                if (input == null) return null;
                BitmapFactory.decodeStream(input, null, options);
            }
            if (options.outWidth < 1 || options.outHeight < 1) return null;
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > longestEdge) {
                options.inSampleSize *= 2;
            }
            options.inJustDecodeBounds = false;
            try (InputStream input = resolver.openInputStream(uri)) {
                return input == null ? null : BitmapFactory.decodeStream(input, null, options);
            }
        } catch (IOException | SecurityException | IllegalArgumentException error) {
            return null;
        }
    }
}
