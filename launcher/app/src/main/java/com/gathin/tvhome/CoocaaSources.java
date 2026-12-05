package com.gathin.tvhome;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.OperationCanceledException;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Inputs on Coocaa OS (Skyworth) TVs, which register nothing with TvInputManager. com.skyworth.tv lists
 * the sources its own Source panel shows (HDMI 1, HDMI 2, RF, AV), and switches to one and brings up its
 * player, as picking it in that panel does.
 */
final class CoocaaSources {

    // Parsed lazily (not as Uri constants) so the class can initialise in a plain JVM unit test, where
    // Uri.parse is not mocked; the pure parseAndSort/firstNonEmpty helpers carry the tested logic.
    private static final String LIST = "content://com.skyworth.tv.provider/system/source_list";
    // Some Coocaa builds answer nothing on the provider above but have the whole list on the SDK
    // authority next to it (the one METHOD already uses), where a projection is mandatory (#1351).
    private static final String LIST_SDK = "content://com.skyworth.tv.sdk.provider/system/source_list";
    private static final String METHOD = "content://com.skyworth.tv.sdk.provider/method";
    private static final String[] COLUMNS = {"sourceName", "sourceIndex", "displayName"};

    /**
     * How long a read may take. Both providers are another process, so the query can block for as long
     * as that process is stuck; a read past this is dropped (see {@link #read}) rather than holding up
     * whoever asked, which is what the main thread used to do.
     */
    private static final long TIMEOUT_MS = 2_500L;

    /**
     * A list younger than this is not read again. The sources follow the TV's ports and the vendor's
     * source panel, not what the user does, so a half-hour-old list is still the right one; the TTL is
     * what keeps a provider that gains a row (an app update, a firmware source switch) from staying
     * lost for the rest of the process's life, at the cost of one query per half hour at most.
     */
    private static final long FRESH_MS = 30 * 60 * 1000L;

    /** One reader: reads are serialised, and a second asker waits for the one in flight. */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    /** Only to cancel a read that has run too long; idle otherwise. */
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor();

    private static final Object LOCK = new Object();
    /** The list from the last read; empty until the first one lands. Never mutated after publishing. */
    private static volatile List<Source> cache = Collections.emptyList();
    /** True once a read has landed: a caller may use {@link #cached()} without waiting for a query. */
    private static volatile boolean loaded;
    /** elapsedRealtime of the last read. */
    private static volatile long readAt;
    /** A read is in flight; guarded by LOCK. */
    private static boolean reading;
    /** Who is waiting for the read in flight; by identity, so a caller that asks again runs once. */
    private static final Set<Runnable> WAITING = Collections.newSetFromMap(new IdentityHashMap<Runnable, Boolean>());

    static final class Source {
        /** HDMI, AV, VOD (the RF tuner), ... */
        final String name;
        final int index;
        final String label;

        Source(String name, int index, String label) {
            this.name = name;
            this.index = index;
            this.label = label;
        }
    }

    private CoocaaSources() {
    }

    /** True once a read has landed (or has run out of time): the cached list may be used without waiting. */
    static boolean ready() {
        return loaded;
    }

    /** The list from the last read; empty until the first one lands. Queries nothing. */
    static List<Source> cached() {
        return cache;
    }

    /**
     * Reads the list off the main thread and runs {@code done} on the main thread when a read lands.
     * Nothing is queried while the cached list is still fresh, and a read already in flight carries
     * every caller waiting on it, so N asks in a row cost one query. When nothing is read there is
     * nothing to wait for either, so a caller that only wants the list passes no {@code done}.
     */
    static void load(Context ctx, Handler main, Runnable done) {
        synchronized (LOCK) {
            if (reading) {
                if (done != null) WAITING.add(done);
                return;
            }
            if (loaded && SystemClock.elapsedRealtime() - readAt <= FRESH_MS) return;
            reading = true;
            if (done != null) WAITING.add(done);
        }
        Context app = ctx.getApplicationContext();   // the read outlives the asking Activity
        IO.execute(() -> read(app, main));
    }

    /** The asker is going away: nobody is waiting for the read in flight any more. */
    static void cancel() {
        synchronized (LOCK) {
            WAITING.clear();
        }
    }

    private static void read(Context app, Handler main) {
        final List<Source> result = readSafely(app);
        main.post(() -> {
            Runnable[] done;
            synchronized (LOCK) {
                reading = false;
                if (result != null) {
                    cache = result;
                    readAt = SystemClock.elapsedRealtime();
                }
                // A read that ran out of time is not an answer, so the previous list and its age stand:
                // the menu opens with what there was, and the next ask reads again instead of sitting on
                // a provider that did not answer until the TTL runs out.
                loaded = true;
                done = WAITING.toArray(new Runnable[0]);
                WAITING.clear();
            }
            for (Runnable r : done) r.run();
        });
    }

    /** The list, or an empty one when the read itself blew up: a provider that dies mid-read has no sources. */
    private static List<Source> readSafely(Context app) {
        try {
            return readOnce(app);
        } catch (RuntimeException broken) {
            return Collections.emptyList();
        }
    }

    /** The list, or null when the providers did not answer within {@link #TIMEOUT_MS}. */
    private static List<Source> readOnce(Context ctx) {
        CancellationSignal cancel = new CancellationSignal();
        ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> cancel.cancel(), TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try {
            return list(ctx, cancel);
        } catch (OperationCanceledException gone) {
            return null;
        } finally {
            watchdog.cancel(true);
        }
    }

    /** Both authorities in order (the SDK one only when the primary answered nothing), parsed and sorted. */
    private static List<Source> list(Context ctx, CancellationSignal cancel) {
        List<Object[]> primary = query(ctx, LIST, cancel);
        return parseAndSort(firstNonEmpty(primary, primary == null || primary.isEmpty() ? query(ctx, LIST_SDK, cancel) : null));
    }

    /** The provider's rows, or null when that authority answers nothing or fails. */
    private static List<Object[]> query(Context ctx, String uri, CancellationSignal cancel) {
        List<Object[]> rows = new ArrayList<>();
        try (Cursor c = ctx.getContentResolver().query(Uri.parse(uri), COLUMNS, null, null, null, cancel)) {
            if (c == null) return null;
            while (c.moveToNext()) {
                rows.add(new Object[]{c.getString(0), c.getInt(1), c.getString(2)});
            }
        } catch (OperationCanceledException gone) {
            throw gone;   // the read ran out of time: readOnce reports it as inconclusive
        } catch (RuntimeException e) {
            return null;
        }
        return rows;
    }

    /** The primary rows when it returned any, otherwise the fallback (which may itself be empty/null). */
    static List<Object[]> firstNonEmpty(List<Object[]> primary, List<Object[]> fallback) {
        if (primary != null && !primary.isEmpty()) return primary;
        return fallback == null ? Collections.emptyList() : fallback;
    }

    /** Drop nameless rows, default an empty label to the name, and order HDMI ports, then AV, then tuner. */
    static List<Source> parseAndSort(List<Object[]> rows) {
        List<Source> out = new ArrayList<>();
        if (rows != null) {
            for (Object[] row : rows) {
                String name = (String) row[0];
                String label = (String) row[2];
                if (name == null) continue;
                out.add(new Source(name, (Integer) row[1], label == null || label.isEmpty() ? name : label));
            }
        }
        Collections.sort(out, (a, b) -> a.name.equals(b.name) ? Integer.compare(a.index, b.index)
                : Integer.compare(rank(a.name), rank(b.name)));
        return out;
    }

    private static int rank(String name) {
        switch (name) {
            case "HDMI": return 0;
            case "AV": return 1;
            case "VOD": return 3;
            default: return 2;
        }
    }

    static boolean open(Context ctx, Source source) {
        Bundle extras = new Bundle();
        extras.putString("name", source.name);
        extras.putInt("index", source.index);
        try {
            Bundle ret = ctx.getContentResolver().call(Uri.parse(METHOD), "METHOD_GOTO_SOURCE", null, extras);
            return ret != null && ret.getBoolean("ret");
        } catch (RuntimeException e) {
            return false;
        }
    }
}
