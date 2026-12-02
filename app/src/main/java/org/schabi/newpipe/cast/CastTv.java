package org.schabi.newpipe.cast;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.widget.Toast;

import org.schabi.newpipe.R;

/**
 * Turns off the television the cast was shown on, asking it to the app "Sky Glass Power", which
 * has to be installed and to know the address of the television.
 */
final class CastTv {

    private static final String PACKAGE = "io.github.spammino.skyglasspower";
    private static final String RECEIVER = PACKAGE + ".PowerReceiver";
    private static final String ACTION = PACKAGE + ".POWER";

    private CastTv() {
    }

    /**
     * Sends the power key of the television to the other app.
     *
     * @param context any context
     */
    static void powerOff(final Context context) {
        final Context appContext = context.getApplicationContext();
        try {
            appContext.getPackageManager().getPackageInfo(PACKAGE, 0);
        } catch (final PackageManager.NameNotFoundException e) {
            Toast.makeText(appContext, R.string.cast_tv_app_missing, Toast.LENGTH_LONG).show();
            return;
        }
        appContext.sendBroadcast(new Intent(ACTION)
                .setComponent(new ComponentName(PACKAGE, RECEIVER)));
    }
}
