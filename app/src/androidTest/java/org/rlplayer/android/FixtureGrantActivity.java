package org.rlplayer.android;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.DocumentsContract;

/** Owns the test documents and issues read capabilities exclusively to the debug target. */
public final class FixtureGrantActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
        String target = "org.rlplayer.android.dev";
        if (getIntent().getBooleanExtra("cast_original_only", false)) {
            for (String id : FixtureDocuments.CAST_ORIGINAL_IDS) {
                grantUriPermission(target, DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, id),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            finish();
            return;
        }
        if (getIntent().getBooleanExtra("cue_only", false)) {
            try { FixtureDocuments.setCueRevision(this, getIntent().getIntExtra("cue_revision", 0)); }
            catch (java.io.IOException unavailable) { throw new IllegalStateException(unavailable); }
            grantUriPermission(target, FixtureDocuments.cueTree(), flags | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            finish();
            return;
        }
        if (getIntent().getBooleanExtra("lyrics_only", false)) {
            grantUriPermission(target, FixtureDocuments.lyricTree(), flags | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            finish();
            return;
        }
        if (getIntent().getBooleanExtra("cover_sidecar_only", false)) {
            int readTree = flags | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
            try {
                if (getIntent().getBooleanExtra("cover_sidecar_cleanup", false)) {
                    revokeUriPermission(target, FixtureDocuments.sidecarTree(), readTree);
                    FixtureDocuments.clearSidecarFiles(this);
                } else {
                    FixtureDocuments.showSidecarImages(this, getIntent().getBooleanExtra("cover_sidecar_images", false));
                    grantUriPermission(target, FixtureDocuments.sidecarTree(), readTree);
                }
            } catch (java.io.IOException unavailable) { throw new IllegalStateException(unavailable); }
            finish();
            return;
        }
        grantUriPermission(target, FixtureDocuments.tree(), flags | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        grantUriPermission(target, DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, FixtureDocuments.FIRST), flags);
        grantUriPermission(target, DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, FixtureDocuments.CAST_WAV),
                Intent.FLAG_GRANT_READ_URI_PERMISSION);
        grantUriPermission(target, DocumentsContract.buildDocumentUri(FixtureDocuments.AUTHORITY, FixtureDocuments.TAGGED_WAV),
                Intent.FLAG_GRANT_READ_URI_PERMISSION);
        finish();
    }
}
