package com.jiusis.mistep;

import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.FrameLayout;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Lends StariM RS's own monitor strip to the shortcut rail: the real view is moved into the
 * Mi Step top bar instead of redrawing the same numbers, and put back on release.
 */
final class StariRail {
    // StariM keeps this package unshrunk, so class and method names survive its release build.
    private static final String MONITOR_CLASS = "io.stari.monitor.next.systemui.MonitorStrip";
    private static final String SURFACE_CLASS = "io.stari.monitor.next.systemui.AttachedStatusBar";
    private static final String CONTROLLER_CLASS = "io.stari.monitor.next.systemui.HostController";
    private static final String OVERLAY_TITLE = "StariM RS";
    private static final long SWEEP_MS = 1500L;
    private static final long IDLE_MS = 5000L;
    // StariM only builds its strip once it is switched to status bar mode, which may happen long
    // after the workspace opens, so keep looking — just less often — instead of scanning flat out.
    private static final int EAGER_SWEEPS = 8;
    private static final int MAX_VISITS = 4000;

    private final Handler main;
    private final Consumer<String> log;
    private final Set<XC_MethodHook.Unhook> unhooks = new java.util.LinkedHashSet<>();

    private ViewGroup host;
    private View monitor;
    private ViewGroup origin;
    private ViewGroup.LayoutParams originParams;
    private boolean frozen;
    private boolean sweepPosted;
    private int misses;
    private final Runnable sweepTick = new Runnable() {
        @Override public void run() {
            sweepPosted = false;
            adopt();
        }
    };

    StariRail(Handler main, Consumer<String> log) {
        this.main = main;
        this.log = log;
    }

    /** Takes over StariM's strip into {@code container}, or gives it back when either is absent. */
    boolean sync(boolean wanted, ViewGroup container) {
        if (!wanted || container == null) {
            release();
            return false;
        }
        if (host != container) misses = 0;
        host = container;
        if (monitor != null && monitor.getParent() == container) return true;
        adopt();
        return monitor != null && monitor.getParent() == container;
    }

    void release() {
        ViewGroup borrowed = host;
        host = null;
        misses = 0;
        main.removeCallbacks(sweepTick);
        sweepPosted = false;
        View strip = monitor;
        ViewGroup back = origin;
        ViewGroup.LayoutParams params = originParams;
        monitor = null;
        origin = null;
        originParams = null;
        try {
            // StariM may have rebuilt its own strip meanwhile; a stale view must not be re-inserted.
            if (strip != null && strip.getParent() == borrowed) {
                borrowed.removeView(strip);
                strip.setTranslationY(0f);
                if (back != null && params != null) back.addView(strip, params);
                log.accept("stari rail released");
            }
        } catch (Throwable error) {
            log.accept("stari rail release failed: " + error);
        }
        // Let the re-attach events run first; StariM's own layout pass then owns the strip again.
        main.post(this::thaw);
    }

    private void adopt() {
        if (host == null) return;
        if (monitor != null && monitor.getParent() == host) return;
        if (monitor != null && monitor.getParent() == null) {
            // StariM rebuilt its strip; the old view is gone and cannot be put back.
            monitor = null;
            origin = null;
            originParams = null;
        }
        View found = monitor == null ? find() : monitor;
        if (found == null) {
            scheduleSweep();
            return;
        }
        ViewGroup parent = found.getParent() instanceof ViewGroup typed ? typed : null;
        if (monitor != found) {
            if (parent == null) {
                scheduleSweep();
                return;
            }
            freeze(found);
            origin = parent;
            originParams = found.getLayoutParams();
        }
        try {
            if (parent != null) parent.removeView(found);
            monitor = found;
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL);
            host.addView(found, params);
            found.setTranslationY(0f);
            found.setAlpha(1f);
            misses = 0;
            log.accept("stari rail adopted");
        } catch (Throwable error) {
            log.accept("stari rail adopt failed: " + error);
            scheduleSweep();
        }
    }

    private void scheduleSweep() {
        if (sweepPosted || host == null) return;
        sweepPosted = true;
        misses++;
        main.postDelayed(sweepTick, misses <= EAGER_SWEEPS ? SWEEP_MS : IDLE_MS);
    }

    /**
     * StariM drives the strip from its status bar handle: a per-frame position pass and a
     * reconcile pass that would detach anything it no longer finds in its own container.
     */
    private void freeze(View strip) {
        if (frozen) return;
        ClassLoader loader = strip.getClass().getClassLoader();
        frozen = true;
        hookMarker(loader, CONTROLLER_CLASS, "reconcile");
        hookMarker(loader, SURFACE_CLASS, "reposition");
    }

    private void hookMarker(ClassLoader loader, String type, String method) {
        try {
            Class<?> target = XposedHelpers.findClassIfExists(type, loader);
            if (target == null) return;
            for (XC_MethodHook.Unhook unhook : XposedBridge.hookAllMethods(target, method,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            if (frozen) param.setResult(null);
                        }
                    })) unhooks.add(unhook);
        } catch (Throwable error) {
            log.accept("stari rail freeze " + method + " unavailable: " + error);
        }
    }

    private void thaw() {
        if (!frozen) return;
        frozen = false;
        List<XC_MethodHook.Unhook> installed = new ArrayList<>(unhooks);
        unhooks.clear();
        for (XC_MethodHook.Unhook unhook : installed) {
            try { unhook.unhook(); } catch (Throwable ignored) {}
        }
        log.accept("stari rail control returned");
    }

    private View find() {
        List<View> windows;
        try { windows = WindowInspector.getGlobalWindowViews(); }
        catch (Throwable error) { return null; }
        for (View window : windows) {
            if (window == null) continue;
            if (isMonitor(window)) return window;
            WindowManager.LayoutParams params = window.getLayoutParams()
                    instanceof WindowManager.LayoutParams typed ? typed : null;
            if (params == null) continue;
            boolean statusBar = params.type == WindowManager.LayoutParams.TYPE_STATUS_BAR;
            if (!statusBar && !OVERLAY_TITLE.contentEquals(params.getTitle())) continue;
            View found = search(window);
            if (found != null) return found;
        }
        return null;
    }

    private View search(View root) {
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int visits = 0;
        while (!queue.isEmpty() && visits < MAX_VISITS) {
            View view = queue.poll();
            visits++;
            if (view != root && isMonitor(view)) return view;
            if (!(view instanceof ViewGroup group)) continue;
            for (int i = 0; i < group.getChildCount(); i++) queue.add(group.getChildAt(i));
        }
        return null;
    }

    private static boolean isMonitor(View view) {
        return MONITOR_CLASS.equals(view.getClass().getName());
    }
}
