package org.rlplayer.android;

import android.app.Application;
import android.content.res.Configuration;

public final class RlPlayerApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        UiStrings.synchronize(this);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        UiStrings.synchronize(this);
    }
}
