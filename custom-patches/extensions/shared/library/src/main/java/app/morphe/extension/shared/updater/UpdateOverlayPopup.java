package app.morphe.extension.shared.updater;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import app.morphe.extension.shared.Logger;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

/**
 * The update popup that appears WITHOUT opening the app — over the home
 * screen, or while the user is in any other app — the moment a background
 * check finds a new update.
 *
 * <p>Why an overlay window: Android 10+ forbids background activity
 * launches, so the background job cannot start a dialog Activity. A
 * high-priority notification with a full-screen intent does NOT solve it
 * either: when the phone is unlocked and in use it only shows as a
 * heads-up notification — it does not force the popup over the current app
 * (and on Android 14+ it needs USE_FULL_SCREEN_INTENT, which Play policy
 * reserves for calling/alarm apps). The only mechanism that guarantees the
 * popup is visible immediately, over whatever is on screen, is a
 * {@code TYPE_APPLICATION_OVERLAY} window — which needs the one-time
 * "Display over other apps" grant (SYSTEM_ALERT_WINDOW). That grant cannot
 * be bypassed in code: when the feature is enabled, the app detects the
 * missing permission and guides the user to Settings once
 * ({@link #maybePromptOverlayPermission}); by default the feature is off
 * and no prompt appears at all.</p>
 *
 * <p>Persistence: the popup keeps coming back until the update is actually
 * installed. "Later" (or Back, or tapping outside the card) is only a
 * snooze until the next background check cycle (6 hours) — and opening the
 * app always shows the in-app popup again from the verified file. An
 * ongoing (not swipe-dismissible) notification stays in the shade the whole
 * time. When the version check shows the update installed, the overlay and
 * the notification are both cleared.</p>
 *
 * <p>Install from the overlay works because apps holding
 * SYSTEM_ALERT_WINDOW are exempt from the Android 10+ background activity
 * launch restriction, so the package installer can be started from the
 * background job's process.</p>
 *
 * <p>Only platform APIs are used: no new library dependency, no foreground
 * service, no POST_NOTIFICATIONS.</p>
 */
public class UpdateOverlayPopup {

    private static final String PREFS_NAME = "morphe_updater";
    private static final String KEY_OVERLAY_PROMPT_LAST_MS = "overlay_prompt_last_ms";
    private static final String KEY_OVERLAY_PROMPT_APP_VERSION = "overlay_prompt_app_version";
    private static final String KEY_OVERLAY_SNOOZED_VERSION = "overlay_snoozed_version";
    private static final String KEY_OVERLAY_SNOOZED_UNTIL_MS = "overlay_snoozed_until_ms";
    // "Show updates over other apps" is OFF by default: the permission
    // prompt below only fires when the user has explicitly enabled the
    // overlay feature (opt-in). There is no settings toggle for it yet, so
    // the prompt never auto-fires — when Android has not granted the
    // permission, updates arrive through the in-app dialog + notification
    // instead, and the user is never nagged with a prompt whose Allow
    // button Android blocks ("App was denied access").
    private static final String KEY_OVERLAY_FEATURE_ENABLED = "overlay_feature_enabled";
    private static final long OVERLAY_PROMPT_MIN_INTERVAL_MS = 24L * 60L * 60L * 1000L; // 1 day
    // A forced prompt (an update is ready) never fires twice within this
    // window — the onCreate prompt and the update-ready prompt can otherwise
    // stack in the same cold start.
    private static final long OVERLAY_PROMPT_FORCE_DEDUP_MS = 5L * 60L * 1000L; // 5 minutes
    private static final long OVERLAY_SNOOZE_MS = 6L * 60L * 60L * 1000L; // 6 hours = one background cycle

    // Same Morphe teal as GitHubReleaseChecker (MORPHE_TEAL_DARK/LIGHT).
    private static final int MORPHE_TEAL_DARK = 0xFF4CDAC6;
    private static final int MORPHE_TEAL_LIGHT = 0xFF006A60;

    private static View currentOverlayView;
    private static WindowManager currentWindowManager;
    private static String currentOverlayVersion;

    /**
     * Whether the app may draw over other apps (SYSTEM_ALERT_WINDOW granted
     * in Settings). API 23+; the library minSdk is 26.
     */
    public static boolean canDrawOverlays(Context context) {
        try {
            return Settings.canDrawOverlays(context);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Whether the user explicitly enabled the "show updates over other
     * apps" overlay feature. OFF by default — the permission prompt in
     * {@link #maybePromptOverlayPermission} only fires when this is true.
     * The overlay popup itself additionally requires the SYSTEM_ALERT_WINDOW
     * grant ({@link #canDrawOverlays}), so a manually granted permission
     * still works even while the prompt stays off.
     */
    public static boolean isOverlayFeatureEnabled(Context context) {
        try {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_OVERLAY_FEATURE_ENABLED, false);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Opt-in for the overlay feature (a future settings toggle would call
     * this). Turning it on lets {@link #maybePromptOverlayPermission} ask
     * for the grant; turning it off silences the prompt again.
     */
    public static void setOverlayFeatureEnabled(Context context, boolean enabled) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_OVERLAY_FEATURE_ENABLED, enabled)
                    .apply();
        } catch (Exception ignored) {}
    }

    /**
     * This app's version code (longVersionCode on API 28+, versionCode
     * before that). -1 when it cannot be read; callers then fall back to
     * the plain time throttle instead of the per-version prompt.
     */
    private static long getAppVersionCode(Context context) {
        try {
            android.content.pm.PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return info.getLongVersionCode();
            }
            return info.versionCode;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Shows the "Install Update" popup over whatever is on screen. Safe to
     * call from any thread (the window is added on the main thread). No-op
     * if the permission is missing, if this version was snoozed, or if the
     * same popup is already showing.
     */
    public static void showOverlay(final Context appContext, final String newVersion, final File apkFile,
                                   final String currentVersion, final boolean isRebuild, final String assetName) {
        if (appContext == null || newVersion == null || apkFile == null) return;
        try {
            SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String snoozedVersion = prefs.getString(KEY_OVERLAY_SNOOZED_VERSION, null);
            long snoozedUntil = prefs.getLong(KEY_OVERLAY_SNOOZED_UNTIL_MS, 0);
            if (newVersion.equals(snoozedVersion) && System.currentTimeMillis() < snoozedUntil) {
                return; // snoozed until the next background cycle
            }
        } catch (Exception ignored) {}
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showOverlayOnMainThread(appContext, newVersion, apkFile, currentVersion, isRebuild, assetName);
        } else {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    showOverlayOnMainThread(appContext, newVersion, apkFile, currentVersion, isRebuild, assetName);
                }
            });
        }
    }

    private static void showOverlayOnMainThread(final Context appContext, final String newVersion,
                                                final File apkFile, final String currentVersion,
                                                final boolean isRebuild, final String assetName) {
        try {
            if (currentOverlayView != null) {
                if (newVersion.equals(currentOverlayVersion)) return; // already showing
                removeOverlayOnMainThread(); // a newer version superseded it
            }
            if (!canDrawOverlays(appContext)) return;
            WindowManager wm = (WindowManager) appContext.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;

            boolean isDark = (appContext.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            int teal = isDark ? MORPHE_TEAL_DARK : MORPHE_TEAL_LIGHT;
            int cardBg = isDark ? 0xFF2C2C2C : 0xFFFFFFFF;
            int titleColor = isDark ? 0xFFFFFFFF : 0xDE000000;
            int messageColor = isDark ? 0xCCFFFFFF : 0x8A000000;

            // Full-screen dim layer; tapping outside the card snoozes.
            final FrameLayout root = new FrameLayout(appContext);
            root.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            root.setBackgroundColor(0xB3000000); // 70% black dim
            root.setFocusableInTouchMode(true); // needed so BACK reaches the key listener below
            root.setOnKeyListener(new View.OnKeyListener() {
                @Override
                public boolean onKey(View v, int keyCode, KeyEvent event) {
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                        snoozeAndRemove(appContext, newVersion);
                        return true;
                    }
                    return false;
                }
            });
            root.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    snoozeAndRemove(appContext, newVersion);
                }
            });

            // Centered card — same title, message and teal buttons as the
            // in-app "Install Update" dialog.
            LinearLayout card = new LinearLayout(appContext);
            card.setOrientation(LinearLayout.VERTICAL);
            int pad = dp(appContext, 24);
            card.setPadding(pad, pad, pad, pad);
            GradientDrawable cardBgDrawable = new GradientDrawable();
            cardBgDrawable.setColor(cardBg);
            cardBgDrawable.setCornerRadius(dp(appContext, 16));
            card.setBackground(cardBgDrawable);
            card.setClickable(true); // taps on the card must not reach the root
            FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            int margin = dp(appContext, 24);
            cardLp.setMargins(margin, 0, margin, 0);
            card.setLayoutParams(cardLp);

            TextView titleView = new TextView(appContext);
            titleView.setText("Install Update");
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            titleView.setTypeface(null, Typeface.BOLD);
            titleView.setTextColor(titleColor);
            titleView.setPadding(0, 0, 0, dp(appContext, 8));
            card.addView(titleView);

            TextView messageView = new TextView(appContext);
            messageView.setText(GitHubReleaseChecker.buildUpdateMessage(appContext, newVersion, isRebuild));
            messageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            messageView.setTextColor(messageColor);
            card.addView(messageView);

            LinearLayout buttons = new LinearLayout(appContext);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            buttons.setGravity(Gravity.END);
            LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            buttonsLp.topMargin = dp(appContext, 16);
            buttons.setLayoutParams(buttonsLp);

            Button laterButton = new Button(appContext);
            laterButton.setText("Later");
            laterButton.setAllCaps(true);
            laterButton.setTextColor(teal);
            laterButton.setBackgroundColor(Color.TRANSPARENT);
            laterButton.setMinWidth(0);
            laterButton.setPadding(dp(appContext, 12), dp(appContext, 8), dp(appContext, 12), dp(appContext, 8));
            laterButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    snoozeAndRemove(appContext, newVersion);
                }
            });
            buttons.addView(laterButton);

            Button installButton = new Button(appContext);
            installButton.setText("Install");
            installButton.setAllCaps(true);
            installButton.setTextColor(teal);
            installButton.setBackgroundColor(Color.TRANSPARENT);
            installButton.setMinWidth(0);
            installButton.setPadding(dp(appContext, 12), dp(appContext, 8), dp(appContext, 12), dp(appContext, 8));
            installButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    clearSnooze(appContext);
                    removeOverlay();
                    // Background-safe: no dialog is shown from here; if
                    // "Install unknown apps" is missing, Settings opens.
                    GitHubReleaseChecker.installApk(appContext, apkFile);
                }
            });
            buttons.addView(installButton);

            card.addView(buttons);
            root.addView(card);

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            wm.addView(root, params);
            // Focus must be requested after the view is attached, or BACK
            // key events never reach the listener above.
            root.requestFocus();
            currentOverlayView = root;
            currentWindowManager = wm;
            currentOverlayVersion = newVersion;
        } catch (Exception e) {
            Logger.printException(() -> "Failed to show update overlay popup", e);
        }
    }

    /** Removes the overlay popup if it is showing. Safe from any thread. */
    public static void removeOverlay() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeOverlayOnMainThread();
        } else {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    removeOverlayOnMainThread();
                }
            });
        }
    }

    private static void removeOverlayOnMainThread() {
        if (currentOverlayView != null && currentWindowManager != null) {
            try {
                currentWindowManager.removeView(currentOverlayView);
            } catch (Exception ignored) {}
        }
        currentOverlayView = null;
        currentWindowManager = null;
        currentOverlayVersion = null;
    }

    /** "Later" (and Back / outside-tap): snooze this version until the next background cycle. */
    private static void snoozeAndRemove(Context context, String version) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_OVERLAY_SNOOZED_VERSION, version)
                    .putLong(KEY_OVERLAY_SNOOZED_UNTIL_MS, System.currentTimeMillis() + OVERLAY_SNOOZE_MS)
                    .apply();
        } catch (Exception ignored) {}
        removeOverlay();
    }

    private static void clearSnooze(Context context) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .remove(KEY_OVERLAY_SNOOZED_VERSION)
                    .remove(KEY_OVERLAY_SNOOZED_UNTIL_MS)
                    .apply();
        } catch (Exception ignored) {}
    }

    /**
     * Opt-in prompt, shown from the onCreate hook, asking the user to grant
     * "Display over other apps" in Settings so future updates can pop up
     * without opening the app — but only when the overlay feature has been
     * explicitly enabled; by default it never fires (see Default-OFF below).
     * This grant cannot be done in code — the user must tap Allow in
     * Settings once. Until it is granted, the popup still appears on the
     * next app open and the ongoing notification stays in the shade. No-op
     * if the feature is off, if already granted, or if prompted within the
     * last 24 hours.
     *
     * <p>Default-OFF: the prompt only fires when the user has explicitly
     * enabled the overlay feature ({@link #isOverlayFeatureEnabled}) — it
     * never auto-fires on a new version's first launch or when an update
     * is ready. When Android has not granted the permission, the option
     * stays off and updates arrive through the in-app dialog + the ongoing
     * notification instead; prompting anyway would only hit Android's "App
     * was denied access" restricted-settings block. The version the prompt
     * last fired for is still stored, so an enabled user who tapped Later
     * is not nagged again until the next version or the next day.</p>
     *
     * <p>Restricted settings (Android 13+): a sideloaded app cannot turn the
     * toggle on at all — Android shows "App was denied access" — until the
     * user first enables "Allow restricted settings" from the app's App info
     * screen (⋮ menu). No code can bypass that OS restriction, so this prompt
     * explains the step and offers an "App info" button that opens the app's
     * App info screen directly, next to the "Allow" button that opens the
     * overlay-permission page itself.</p>
     *
     * @param force when true (an update is ready), the 24-hour throttle is
     *              bypassed so the user is asked exactly when the grant
     *              matters; still skipped if a prompt fired within the last
     *              5 minutes, so the onCreate prompt and the update-ready
     *              prompt never stack in one cold start.
     */
    public static void maybePromptOverlayPermission(final Activity activity) {
        maybePromptOverlayPermission(activity, false);
    }

    public static void maybePromptOverlayPermission(final Activity activity, final boolean force) {
        if (activity == null || activity.isFinishing()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) return;
        // Default-OFF: when the overlay feature has not been explicitly
        // enabled, never prompt — not on a new version's first launch, not
        // even when an update is ready. If Android has not granted the
        // permission, the option stays off and updates arrive through the
        // in-app dialog + notification; prompting anyway would only hit
        // Android's "App was denied access" restricted-settings block.
        if (!isOverlayFeatureEnabled(activity)) return;
        try {
            if (canDrawOverlays(activity)) return;
            SharedPreferences prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            long lastPrompt = prefs.getLong(KEY_OVERLAY_PROMPT_LAST_MS, 0);
            if (force) {
                // An update is ready: bypass the 24-hour throttle, but never
                // fire twice within 5 minutes (the onCreate prompt and the
                // update-ready prompt would otherwise stack in one cold start).
                if (now - lastPrompt < OVERLAY_PROMPT_FORCE_DEDUP_MS) return;
            } else if (now - lastPrompt < OVERLAY_PROMPT_MIN_INTERVAL_MS) {
                // Routine onCreate prompt: 24-hour throttle, except on the
                // first launch of a new app version — prefs survive an
                // update, so without this the prompt would stay silent
                // after updating.
                long versionCode = getAppVersionCode(activity);
                long lastVersion = prefs.getLong(KEY_OVERLAY_PROMPT_APP_VERSION, -1);
                if (versionCode == -1 || versionCode == lastVersion) return;
            }
            prefs.edit().putLong(KEY_OVERLAY_PROMPT_LAST_MS, now)
                    .putLong(KEY_OVERLAY_PROMPT_APP_VERSION, getAppVersionCode(activity))
                    .apply();

            AlertDialog dialog = new AlertDialog.Builder(activity, GitHubReleaseChecker.getDialogTheme(activity))
                    .setTitle("Show updates over other apps")
                    .setMessage("To show the update popup immediately — even on the home screen or while you use another app — allow this app to 'Display over other apps'.\n\nIf Android shows 'App was denied access', first allow its restricted settings: open App info → ⋮ → 'Allow restricted settings', then turn the toggle on.\n\nYou only need to do this once. Until then, updates will only pop up when you open the app.")
                    .setPositiveButton("Allow", (d, which) -> {
                        try {
                            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + activity.getPackageName()));
                            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            activity.startActivity(intent);
                        } catch (Exception e) {
                            Logger.printException(() -> "Failed to open overlay permission settings", e);
                        }
                    })
                    .setNeutralButton("App info", (d, which) -> {
                        try {
                            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + activity.getPackageName()));
                            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            activity.startActivity(intent);
                        } catch (Exception e) {
                            Logger.printException(() -> "Failed to open app info settings", e);
                        }
                    })
                    .setNegativeButton("Later", null)
                    .setCancelable(true)
                    .show();
            GitHubReleaseChecker.styleDialogButtons(dialog);
        } catch (Exception e) {
            Logger.printException(() -> "Failed to prompt for overlay permission", e);
        }
    }

    private static int dp(Context context, int dp) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                context.getResources().getDisplayMetrics());
    }
}
