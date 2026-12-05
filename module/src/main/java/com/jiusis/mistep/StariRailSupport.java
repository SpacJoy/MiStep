package com.jiusis.mistep;

import android.content.Context;
import android.content.pm.PackageManager;

/** Tells whether StariM RS is installed, so the rail mode is offered only when it can work. */
final class StariRailSupport {
    static final String PACKAGE = "com.stari.monitor.rs";

    static boolean installed(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
