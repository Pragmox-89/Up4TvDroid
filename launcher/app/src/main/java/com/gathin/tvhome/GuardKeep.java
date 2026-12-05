package com.gathin.tvhome;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.UserManager;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;

/**
 * Keeps {@link HomeKeyService} on the accessibility list, the way a China-market TV needs it.
 *
 * TCL and Xiaomi start their own launcher at boot and force-stop a third-party one, which also
 * drops its accessibility service. {@link GuardRevival} is bound again by the system afterwards
 * and calls {@link #ensureHomeKey}. With {@code guard_off_in_standby} the service removes itself
 * while the screen is off: on a TCL tc8000 the power key never woke the set while an accessibility
 * service of this app stayed bound.
 */
final class GuardKeep {
    static final String ACTION = "com.gathin.tvhome.GUARD";
    private static final String PREFS = "guard";
    private static final String KEY_OFF = "off_in_standby";
    /** The user turned HomeKeyService off in Settings, and this process lived to see it. */
    private static final String KEY_USER_OFF = "user_off";

    private static BroadcastReceiver screenOn;
    /** Watches the enabled-accessibility list for the user's own on/off; set with the first ensureHomeKey. */
    private static boolean watching;
    /** Set around every write of the enabled list this helper makes, so the watcher does not count it. */
    private static boolean ownWrite;

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** True when the user turned HomeKeyService off in Settings and has not turned it back on. */
    private static boolean userTurnedOff(Context context) {
        return prefs(context).getBoolean(KEY_USER_OFF, false);
    }

    /** Is HomeKeyService on the enabled list right now? */
    private static boolean onList(Context context) {
        String list = Settings.Secure.getString(context.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (list == null || list.equals("null")) return false;
        ComponentName mine = new ComponentName(context, HomeKeyService.class);
        for (String entry : list.split(":")) {
            if (entry.isEmpty()) continue;
            if (mine.equals(ComponentName.unflattenFromString(entry))) return true;
        }
        return false;
    }

    /**
     * Records the user's own decision on the enabled list, the way ServiceRepair does with the service's
     * bind/unbind: Android unbinds the helper when the user turns it off in Settings while this process
     * keeps running, and nothing else says so; a force stop, in contrast, kills the process before any
     * change is seen, so it is never recorded and the helper is still put back. Writes of ours are marked,
     * so only a change nobody here made counts.
     */
    private static void watchList(Context app) {
        if (watching) return;
        watching = true;
        app.getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false,
                new ContentObserver(new Handler(Looper.getMainLooper())) {
                    @Override
                    public void onChange(boolean selfChange) {
                        if (ownWrite) {
                            ownWrite = false;
                            return;
                        }
                        // Turning it back on spends the earlier off just as being on the list does.
                        prefs(app).edit().putBoolean(KEY_USER_OFF, !onList(app)).apply();
                    }
                });
    }

    private GuardKeep() {
    }

    static boolean offInStandby(Context context) {
        UserManager users = context.getSystemService(UserManager.class);
        if (users != null && !users.isUserUnlocked()) return false;
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_OFF, false);
    }

    static void setOffInStandby(Context context, boolean off) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_OFF, off).commit();
    }

    /** Puts HomeKeyService back on the enabled list when standby exit is opted in. Other services stay. */
    static void ensureHomeKey(Context context) {
        // The helper may already be bound. Arming only inside onServiceConnected misses an opt-in
        // that arrives after that, so the first screen-off does nothing (Philips 65PUS8102).
        HomeKeyService.applyStandbyOptIn();
        if (!offInStandby(context)) return;
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) return;
        // Watching has to be live before this helper's first write of the list, and stays with the process.
        watchList(context.getApplicationContext());
        PowerManager power = context.getSystemService(PowerManager.class);
        // Still off: binding the helper again would sit on the power key. Wait for the screen.
        if (power != null && !power.isInteractive()) {
            watchScreenOn(context.getApplicationContext());
            return;
        }
        try {
            ComponentName mine = new ComponentName(context, HomeKeyService.class);
            String list = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            List<String> entries = new ArrayList<>();
            boolean found = false;
            if (list != null && !list.equals("null")) {
                for (String entry : list.split(":")) {
                    if (entry.isEmpty()) continue;
                    ComponentName name = ComponentName.unflattenFromString(entry);
                    if (mine.equals(name)) found = true;
                    entries.add(entry);
                }
            }
            // Back on the list by the user's own hand: an off recorded earlier is spent.
            if (found) {
                if (userTurnedOff(context)) prefs(context).edit().remove(KEY_USER_OFF).apply();
                return;
            }
            // The off was the user's decision, seen by a live process (watchList): theirs to undo, not
            // ours to put back.
            if (userTurnedOff(context)) return;
            entries.add(mine.flattenToShortString());
            ownWrite = true;
            Settings.Secure.putString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, String.join(":", entries));
            // The master switch governs EVERY service on the list, so writing 1 blindly turns back on the
            // services the user switched off (the general Accessibility switch, or another screen reader)
            // together with this one. Only a list ending up holding this helper alone proves the switch
            // was tied to it: disableSelf turns it to 0 when the helper was the last one, and turning it
            // back on then brings nothing else in. With other entries the switch stays as the user left it.
            if (entries.size() == 1 && Settings.Secure.getInt(context.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 1) == 0) {
                Settings.Secure.putInt(context.getContentResolver(),
                        Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
        } catch (RuntimeException ignored) {
            // Nothing of ours landed, so the mark has to go: it is not ours to spend.
            ownWrite = false;
            // The settings are the system's; a refusal leaves the helper as it was.
        }
    }

    /** Drops the service from the list and puts it back on the next SCREEN_ON. The process has to stay up. */
    static void stepOut(AccessibilityService service) {
        watchScreenOn(service.getApplicationContext());
        // disableSelf takes the helper off the list, and the watcher must not read that as the user's off.
        ownWrite = true;
        service.disableSelf();
    }

    private static void watchScreenOn(Context app) {
        if (screenOn != null) return;
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (screenOn != this) return;
                screenOn = null;
                try {
                    app.unregisterReceiver(this);
                } catch (RuntimeException ignored) {
                }
                ensureHomeKey(app);
            }
        };
        screenOn = receiver;
        app.registerReceiver(receiver, new IntentFilter(Intent.ACTION_SCREEN_ON));
    }
}
