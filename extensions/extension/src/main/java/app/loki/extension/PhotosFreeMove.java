/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.loki.extension;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.net.ssl.HttpsURLConnection;

/**
 * Move to free storage: re-uploads charged photos and videos so they stop counting against Google storage.
 *
 * Per item, in order, never skipping a check:
 * 1. Copy the file on this phone, or request the original through Photos' media provider if it is cloud-only.
 * 2. Verify resolution and preserve the original capture metadata before tagging the copy.
 * 3. Save it to Pictures/Loki free copies.
 * 4. Wait for Photos to index it, then start Photos' own "Back up now" for it.
 * 5. Wait until Google lists the copy with quota_charged_bytes = 0, and still 0 two minutes later.
 * 6. Check capture time and resolution, restore favorites, albums and descriptions, then move the old copy to Trash.
 * The first item runs alone; if its copy comes back charged, everything stops. Progress is kept in a file, so a
 * restart of Photos continues where it was.
 */
public final class PhotosFreeMove {
    private PhotosFreeMove() {
    }

    public static final String FOLDER = "Pictures/Loki free copies";
    private static final Pattern COLLISION_FOLDER = Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
    private static final Set<String> STAGING_FOLDERS = new HashSet<>(); // guarded by itself
    /** On (default): a photo that was on the phone stays on it, as the free copy, in its old folder under its old name. */
    public static final String KEEP = "photos_free_keep";
    private static final long INDEX_WAIT = 3 * 60_000L, SETTLE = 2 * 60_000L, UPLOAD_WAIT = 6 * 3600_000L, POLL = 5_000L;

    public static final int QUEUED = 0, COPIED = 1, INDEXED = 2, UPLOADING = 3, FREE = 4, DONE = 5, FAILED = 6;
    /**
     * Items in flight at once are bounded by their total size, so many small photos move together while large videos
     * go a few at a time, and by a count, which bounds the work of each pass over them.
     */
    static final long BATCH_BYTES = 1L << 30;
    static final int BATCH = 200;
    private static final int COPY_WORKERS = 6;
    private static final String ORIGINAL_TRASHED = "Old copy in Trash";
    private static final String MOTION_HEIF_KEPT = "This HEIC or HEIF is a Live Photo or motion photo; Loki cannot transfer both parts. Original kept";

    private static final String[] STEP = {"Waiting", "Copied", "Indexed by Photos", "Uploading", "Free copy confirmed",
            "Done", "Stopped"};

    public static String step(int state) {
        return STEP[Math.max(0, Math.min(STEP.length - 1, state))];
    }

    /** The label for a job: a done move whose old phone file still waits says so. */
    public static String step(Job j) {
        if (j.preparing && j.state == QUEUED) return "Copying";
        return j.state == DONE && j.local == 1 ? "Old phone file next" : step(j.state);
    }

    /** Work the background service should carry on with; none while the user has paused. */
    public static boolean hasWork(Context context) {
        synchronized (LOCK) {
            load(context);
            if (paused) return false;
            for (Job j : jobs) if (open(j)) return true;
        }
        return false;
    }

    /** Still has work: moving, or its old phone file still has to go. */
    public static boolean open(Job j) {
        return j.state < DONE || (j.state == DONE && j.local == 1);
    }

    public static final class Job {
        public int account;
        public String dedupKey;
        public String name;
        public String sourceUri;
        /** True when the original was only in Google Photos: the copy is removed from the phone once moved. */
        public boolean fromCloud;
        /** The original file on this phone, its folder (relative path) and name. */
        public String origUri, origPath, origName;
        /** 0 nothing to do, 1 old phone file waits to go to Trash, 2 finished. */
        public int local;
        public long bytes;
        public long chargedBytes;
        long sourceUtc, sourceWall;
        int sourceWidth, sourceHeight;
        boolean photoResolutionChecked;
        public boolean video;
        /** The available still is uploaded as delivered, with no format conversion or capture metadata edits. */
        boolean exportedStill;
        /** Checks the user chose to skip for this video (WAIVE_ flags), because Google only serves a different file. */
        int waived;
        public String mime;
        public String copyUri;
        public String copyKey;
        public long since;
        public int state;
        public String note = "";
        /** -1 if a favourite write may have started but its queue ID was not recorded. */
        long favoriteAction;
        long favoriteVersion = -1;
        /** -1 if a description write may have started but its queue ID was not recorded. */
        long descriptionAction;
        long descriptionVersion = -1;
        /** -1 if a capture-time write may have started but its queue ID was not recorded. */
        long dateAction;
        long dateVersion = -1;
        /** Written before issuing an edit, so resuming waits for the server instead of sending it again. */
        long locationEditStarted;
        /** When Photos found no place name for the original's pin; not saved, so a restart searches again. */
        long noPlaceFound;
        transient volatile boolean preparing;
        /** This pass: free copy re-checked, old Google copy goes to Trash in the batch call. */
        transient boolean readyToTrash;
        /** Time of the last metadata write or check that is still waiting for sync. */
        transient long metadataStarted;
        transient long favoriteSettled;
        transient long descriptionStarted;
        transient long descriptionSettled;
        transient long dateStarted;
        transient long dateSettled;

        JSONObject json() throws Exception {
            return new JSONObject().put("account", account).put("dedupKey", dedupKey).put("name", name)
                    .put("sourceUri", sourceUri).put("fromCloud", fromCloud)
                    .put("origUri", origUri).put("origPath", origPath).put("origName", origName).put("local", local).put("bytes", bytes).put("chargedBytes", chargedBytes)
                    .put("sourceUtc", sourceUtc).put("sourceWall", sourceWall)
                    .put("sourceWidth", sourceWidth).put("sourceHeight", sourceHeight)
                    .put("photoResolutionChecked", photoResolutionChecked)
                    .put("video", video).put("exportedStill", exportedStill).put("waived", waived)
                    .put("mime", mime).put("copyUri", copyUri)
                    .put("favoriteAction", favoriteAction).put("favoriteVersion", favoriteVersion)
                    .put("descriptionAction", descriptionAction).put("descriptionVersion", descriptionVersion)
                    .put("dateAction", dateAction).put("dateVersion", dateVersion)
                    .put("locationEditStarted", locationEditStarted)
                    .put("copyKey", copyKey).put("since", since).put("state", state).put("note", note);
        }

        static Job of(JSONObject o) {
            Job j = new Job();
            j.account = o.optInt("account");
            j.dedupKey = o.optString("dedupKey");
            j.name = o.optString("name");
            j.sourceUri = o.optString("sourceUri", null);
            j.fromCloud = o.optBoolean("fromCloud");
            j.origUri = o.optString("origUri", null);
            j.origPath = o.optString("origPath", null);
            j.origName = o.optString("origName", null);
            j.local = o.optInt("local");
            j.bytes = o.optLong("bytes");
            j.chargedBytes = o.optLong("chargedBytes");
            // Older jobs recorded the library's wall-clock timestamp, not a UTC instant.
            j.sourceUtc = o.optLong("sourceUtc");
            j.sourceWall = o.optLong("sourceWall");
            j.sourceWidth = o.optInt("sourceWidth");
            j.sourceHeight = o.optInt("sourceHeight");
            j.photoResolutionChecked = o.optBoolean("photoResolutionChecked");
            j.video = o.optBoolean("video");
            j.exportedStill = o.optBoolean("exportedStill");
            j.waived = o.optInt("waived", o.optBoolean("acceptConverted") ? WAIVE_SIZE : 0);
            j.mime = o.optString("mime", null);
            j.copyUri = o.optString("copyUri", null);
            j.copyKey = o.optString("copyKey", null);
            j.since = o.optLong("since");
            j.state = o.optInt("state");
            j.note = o.optString("note");
            if (j.note.startsWith(ORIGINAL_TRASHED + ": empty Trash")) j.note = ORIGINAL_TRASHED;
            j.favoriteAction = o.optLong("favoriteAction");
            j.favoriteVersion = o.optLong("favoriteVersion", -1);
            j.descriptionAction = o.optLong("descriptionAction");
            j.descriptionVersion = o.optLong("descriptionVersion", -1);
            j.dateAction = o.optLong("dateAction");
            j.dateVersion = o.optLong("dateVersion", -1);
            j.locationEditStarted = o.optLong("locationEditStarted");
            return j;
        }
    }

    private static final Object LOCK = new Object();
    private static List<Job> jobs;
    private static Thread worker;
    private static volatile boolean stop;
    /** Set when a re-uploaded copy came back charged: nothing more runs until the user starts again. */
    private static volatile String halted = "";
    /** After a halt, one item must be confirmed free again before more are prepared. */
    private static boolean unproven;
    /** Pause stays in effect until the user continues, retries or adds items, also across restarts. */
    private static boolean paused;

    private static File store(Context context) {
        File dir = new File(context.getFilesDir(), "loki");
        dir.mkdirs();
        return new File(dir, "photos_free_moves.json");
    }

    private static List<Job> load(Context context) {
        if (jobs != null) return jobs;
        List<Job> out = new ArrayList<>();
        try {
            File f = store(context);
            if (f.exists()) {
                byte[] data = new byte[(int) f.length()];
                try (InputStream in = new FileInputStream(f)) {
                    int read = 0;
                    while (read < data.length) {
                        int n = in.read(data, read, data.length - read);
                        if (n < 0) break;
                        read += n;
                    }
                }
                JSONObject root = new JSONObject(new String(data, "UTF-8"));
                halted = root.optString("halted");
                unproven = root.optBoolean("unproven");
                paused = root.optBoolean("paused");
                JSONArray list = root.optJSONArray("jobs");
                for (int i = 0; list != null && i < list.length(); i++) out.add(Job.of(list.getJSONObject(i)));
            }
        } catch (Throwable error) {
            LokiLog.note("photos free move: could not read progress: " + error);
            // Keep the unreadable file for diagnosis instead of overwriting it with an empty list, and stop until the
            // user starts again: unfinished items may still need their old copy handled.
            File f = store(context);
            f.renameTo(new File(f.getPath() + ".unreadable-" + System.currentTimeMillis()));
            out.clear();
            halted = "Stopped: Loki could not read its saved progress, so nothing more was moved. Check Photos "
                    + "for copies in " + FOLDER + " before starting again.";
            unproven = true;
        }
        jobs = out;
        return jobs;
    }

    private static boolean save(Context context) {
        try {
            JSONArray list = new JSONArray();
            for (Job j : jobs) list.put(j.json());
            File f = store(context), tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(new JSONObject().put("halted", halted).put("unproven", unproven).put("paused", paused)
                        .put("jobs", list).toString().getBytes("UTF-8"));
                out.getFD().sync();
            }
            if (!tmp.renameTo(f)) throw new IOException("Could not replace the progress file");
            return true;
        } catch (Throwable error) {
            LokiLog.note("photos free move: could not save progress: " + error);
            return false;
        }
    }

    /** A copy of the current list, for the page. */
    public static List<Job> snapshot(Context context) {
        synchronized (LOCK) {
            return new ArrayList<>(load(context));
        }
    }

    public static String halted(Context context) {
        synchronized (LOCK) {
            load(context);
            return halted;
        }
    }

    public static boolean running() {
        Thread t = worker;
        return t != null && t.isAlive();
    }

    /** Why Move to free cannot run here, or null when it can. */
    public static String unavailable(Context context) {
        if (!MenuInfo.on(context, "app.loki.menu.pixelspoof")) return "Needs the Unlimited backup (Pixel XL) patch";
        if (!LokiSwitches.get(context, PhotosDevice.KEY)) return "Turn on Unlimited backup (Pixel XL) first";
        if (!PhotosDevice.uploadsFree()) return "Restart Photos once: Unlimited backup was switched on after it started";
        if (!PhotosInternals.canUpload() || !PhotosInternals.canTrash()) {
            return "Not available in this Photos version (Photos' backup or trash task was not found while patching)";
        }
        return null;
    }

    /** Adds charged items whose original is on this phone, then starts. Returns how many were added. */
    public static int add(Context context, List<PhotosLibrary.Item> items) {
        int added = 0;
        synchronized (LOCK) {
            load(context);
            if (!halted.isEmpty()) unproven = true;
            halted = "";
            paused = false;
            for (PhotosLibrary.Item item : items) {
                Uri source = item.uri != null ? item.uri : item.cloudUri(context, "REQUIRE_ORIGINAL_BYTES");
                if (item.dedupKey == null || source == null) continue;
                boolean known = false;
                Job stopped = null;
                for (Job j : jobs) {
                    if (!j.dedupKey.equals(item.dedupKey)) continue;
                    if (j.state != FAILED) known = true;
                    else stopped = j;
                }
                if (known) continue;
                // Picked again after it stopped: retry that row rather than add a second one, which would upload
                // another copy next to a free copy the stopped row may already have.
                if (stopped != null) {
                    if (retryJob(context, stopped)) added++;
                    continue;
                }
                Job j = new Job();
                j.account = item.account;
                j.dedupKey = item.dedupKey;
                j.name = item.name;
                j.sourceUri = source.toString();
                j.fromCloud = item.uri == null;
                j.origUri = item.uri == null ? null : item.uri.toString();
                j.mime = item.mime == null || item.mime.isEmpty() ? null : item.mime;
                j.bytes = item.localBytes;
                j.chargedBytes = item.bytes;
                j.video = item.video;
                j.state = QUEUED;
                jobs.add(j);
                added++;
            }
            save(context);
        }
        start(context);
        PhotosFreeMoveService.start(context);
        return added;
    }

    /** Clears done rows only, keeping stopped ones to retry or check later. */
    public static void clearDone(Context context) {
        synchronized (LOCK) {
            load(context);
            List<Job> keep = new ArrayList<>();
            for (Job j : jobs) if (open(j) || j.state == FAILED) keep.add(j);
            jobs = keep;
            save(context);
        }
    }

    /** Clears done and stopped rows, keeping the ones still moving. */
    public static void clearAll(Context context) {
        synchronized (LOCK) {
            load(context);
            List<Job> keep = new ArrayList<>();
            for (Job j : jobs) {
                if (open(j)) keep.add(j);
                // A stopped item's staged file would otherwise stay in the staging folder with nothing tracking it.
                else if (j.state == FAILED) deleteCopy(context, j);
            }
            jobs = keep;
            save(context);
        }
    }

    /**
     * Stopped items go again: one whose free copy is already up only retries the old copy's Trash step; any other
     * starts over. Returns how many.
     */
    public static int retryStopped(Context context) {
        return retry(context, 0);
    }

    /** Goes again for the videos stopped on this check (a WAIVE_ flag), skipping it for them. */
    public static int acceptStopped(Context context, int waiver) {
        return retry(context, waiver);
    }

    private static int retry(Context context, int waiver) {
        int n = 0;
        synchronized (LOCK) {
            load(context);
            if (!halted.isEmpty()) unproven = true;
            halted = "";
            paused = false;
            for (Job j : jobs) {
                if (j.state != FAILED) continue;
                if (waiver != 0) {
                    if (acceptable(j) != waiver) continue;
                    j.waived |= waiver;
                }
                if (retryJob(context, j)) n++;
            }
            save(context);
        }
        start(context);
        PhotosFreeMoveService.start(context);
        return n;
    }

    /** Called under LOCK. Sends one stopped item again, see {@link #retryStopped}; false (with a note) if it must wait for the user. */
    private static boolean retryJob(Context context, Job j) {
        CloudCopy copy;
        String mediaKey = null;
        try (SQLiteDatabase db = open(context, j.account)) {
            copy = uploadedCopy(db, j);
            // The download address saved when the item was queued can hold an id Google no longer serves.
            if (j.fromCloud && copy == null) mediaKey = PhotosLibrary.mediaKey(db, j.dedupKey);
            if (copy != null && copy.chargedBytes == 0 && j.dateAction > 0) {
                CloudCopy original = readCloudCopy(db, j.dedupKey);
                if (original != null && !sameCaptureTime(original.captureUtc, original.captureWall, copy)
                        && !PhotosInternals.metadataActionPending(context, j.account, j.dateAction)) {
                    j.dateAction = 0;
                    j.dateVersion = -1;
                }
            }
        } catch (Exception error) {
            j.note = "Could not check the existing copy before retrying; original kept: " + PhotosInternals.root(error);
            return false;
        }
        if (copy != null && copy.chargedBytes == 0) {
            if (!hasCheckedSource(j) || j.favoriteAction < 0 || j.descriptionAction < 0 || j.dateAction < 0) {
                j.note = "The existing free copy cannot be verified. Move that copy to Trash before retrying; original kept";
                return false;
            }
            // The copy may have finished uploading after this item stopped, so wait the full settle time
            // before the second quota check.
            j.state = FREE;
            j.since = System.currentTimeMillis();
        } else if (copy != null) {
            j.note = "The new copy counts against your storage. Move it to Trash in Photos before retrying; "
                    + "original kept";
            return false;
        } else {
            // Start over with a new staged file instead of leaving the old one behind.
            deleteCopy(context, j);
            Uri source = PhotosLibrary.cloudUri(context, j.account, mediaKey, j.video, j.mime, "REQUIRE_ORIGINAL_BYTES");
            if (source != null) j.sourceUri = source.toString();
            j.state = QUEUED;
            j.copyUri = null;
            j.copyKey = null;
            j.exportedStill = false;
            j.favoriteAction = 0;
            j.favoriteVersion = -1;
            j.descriptionAction = 0;
            j.descriptionVersion = -1;
            j.dateAction = 0;
            j.dateVersion = -1;
            j.photoResolutionChecked = false;
        }
        j.note = "";
        j.metadataStarted = 0;
        j.favoriteSettled = 0;
        j.descriptionStarted = 0;
        j.descriptionSettled = 0;
        j.dateStarted = 0;
        j.locationEditStarted = 0;
        j.noPlaceFound = 0;
        j.dateSettled = 0;
        return true;
    }

    public static void stop() {
        stop = true;
        synchronized (LOCK) {
            LOCK.notifyAll();
        }
    }

    /** Stops the worker and keeps it stopped: the background service and restart job no longer start it. */
    public static void pause(Context context) {
        synchronized (LOCK) {
            load(context);
            paused = true;
            save(context);
        }
        stop();
    }

    public static void resume(Context context) {
        synchronized (LOCK) {
            load(context);
            paused = false;
            save(context);
        }
        start(context);
    }

    public static boolean paused(Context context) {
        synchronized (LOCK) {
            load(context);
            return paused;
        }
    }

    public static void start(Context context) {
        if (!relocated && !running()) {
            relocated = true;
            try {
                relocateEarlier(context.getApplicationContext());
            } catch (Throwable ignored) {
            }
            pruneCollisionFolders();
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            if (running()) return;
            load(app);
            if (!halted.isEmpty() || paused) return;
            boolean work = false;
            for (Job j : jobs) if (open(j)) work = true;
            if (!work) return;
            stop = false;
            worker = new Thread(() -> loop(app), "loki-photos-free-move");
            worker.start();
        }
    }

    // ---- worker -----------------------------------------------------------------------------------------------

    private static void loop(Context context) {
        ExecutorService copies = Executors.newFixedThreadPool(COPY_WORKERS,
                task -> new Thread(task, "loki-photos-copy"));
        List<CopyResult> completed = new ArrayList<>(); // guarded by LOCK
        try {
            while (!stop) {
                String why = unavailable(context);
                if (why != null) {
                    halt(context, why);
                    return;
                }
                List<Job> active = new ArrayList<>();
                boolean pending = false;
                boolean provenFree = false;
                synchronized (LOCK) {
                    recordCopies(context, completed);
                    for (Job j : jobs) {
                        if (j.state >= FREE && j.state != FAILED && !unproven) provenFree = true;
                        if (j.state == QUEUED) pending = true;
                        if (j.state > QUEUED && j.state < DONE) active.add(j);
                    }
                }
                boolean phoneFiles = finishPhoneFiles(context);
                if (active.isEmpty() && !pending) {
                    if (!phoneFiles) return;
                    sleep(30_000L);
                    continue;
                }
                // Resume an in-flight item before starting another when quota is still unproven.
                boolean deferred = !provenFree && active.size() > 1;
                if (deferred) {
                    active = java.util.Collections.singletonList(active.get(0));
                }
                boolean advanced = false;
                for (Job j : active) {
                    if (stop) break;
                    j.readyToTrash = false;
                    if (advance(context, j)) advanced = true;
                    if (!halted.isEmpty()) {
                        synchronized (LOCK) {
                            save(context);
                        }
                        return;
                    }
                }
                if (!stop) trashBatch(context, active);
                synchronized (LOCK) {
                    save(context);
                    if (stop) break;
                    queueCopies(context, copies, completed);
                    if (!advanced && completed.isEmpty()) LOCK.wait(POLL);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Throwable error) {
            LokiLog.error(context, "photos free move", error);
        } finally {
            stop = true;
            copies.shutdownNow();
            // Don't let a restarted coordinator stage the same item while a copy is still unwinding.
            boolean interrupted = Thread.interrupted();
            while (!copies.isTerminated()) {
                try {
                    copies.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
            synchronized (LOCK) {
                recordCopies(context, completed);
                for (Job j : jobs) j.preparing = false;
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Called under LOCK. Download slots are independent of Photos' upload queue. */
    private static void queueCopies(Context context, ExecutorService copies, List<CopyResult> completed) {
        int preparing = 0;
        int inFlight = 0;
        long inFlightBytes = 0;
        boolean provenFree = false;
        for (Job j : jobs) {
            if (j.preparing) preparing++;
            if (j.preparing || (j.state > QUEUED && j.state < DONE)) {
                inFlight++;
                inFlightBytes += size(j);
            }
            if ((j.state == FREE || j.state == DONE) && !unproven) provenFree = true;
        }
        int slots = Math.min(COPY_WORKERS - preparing, (provenFree ? BATCH : 1) - inFlight);
        for (Job j : jobs) {
            if (slots <= 0 || stop) break;
            if (j.state != QUEUED || j.preparing) continue;
            // An item larger than the whole budget still goes, alone.
            if (inFlight > 0 && inFlightBytes + size(j) > BATCH_BYTES) break;
            inFlight++;
            inFlightBytes += size(j);
            j.preparing = true;
            copies.execute(() -> {
                CopyResult result = prepareCopy(context, j);
                synchronized (LOCK) {
                    completed.add(result);
                    LOCK.notifyAll();
                }
            });
            slots--;
        }
    }

    /** The size of its copy on the phone: the local file's, or Google's when the original is only in the cloud. */
    private static long size(Job j) {
        return Math.max(j.bytes, j.chargedBytes);
    }

    private static final class CopyResult {
        final Job job;
        final Job prepared;
        final String failure;

        CopyResult(Job job, Job prepared, String failure) {
            this.job = job;
            this.prepared = prepared;
            this.failure = failure;
        }
    }

    private static CopyResult prepareCopy(Context context, Job job) {
        // The worker writes to a private job until its completed copy can be recorded atomically.
        Job prepared = new Job();
        prepared.account = job.account;
        prepared.dedupKey = job.dedupKey;
        prepared.name = job.name;
        prepared.sourceUri = job.sourceUri;
        prepared.fromCloud = job.fromCloud;
        prepared.origPath = job.origPath;
        prepared.origName = job.origName;
        prepared.video = job.video;
        prepared.exportedStill = job.exportedStill;
        prepared.waived = job.waived;
        prepared.mime = job.mime;
        try {
            checkCopyRunning();
            String filename = PhotosCarry.checkOriginal(context, prepared.account, prepared.dedupKey);
            if (filename != null) prepared.name = filename;
            copy(context, prepared);
            return new CopyResult(job, prepared, null);
        } catch (Throwable error) {
            boolean cancelled = stop || Thread.currentThread().isInterrupted();
            return new CopyResult(job, null, cancelled ? null : PhotosInternals.root(error));
        }
    }

    /** Called under LOCK by the coordinator before processing uploads or exiting. */
    private static void recordCopies(Context context, List<CopyResult> completed) {
        if (completed.isEmpty()) return;
        for (CopyResult result : completed) {
            Job job = result.job;
            Job prepared = result.prepared;
            if (prepared != null) {
                job.name = prepared.name;
                job.sourceUtc = prepared.sourceUtc;
                job.sourceWall = prepared.sourceWall;
                job.sourceWidth = prepared.sourceWidth;
                job.sourceHeight = prepared.sourceHeight;
                job.photoResolutionChecked = prepared.photoResolutionChecked;
                job.exportedStill = prepared.exportedStill;
                job.origPath = prepared.origPath;
                job.origName = prepared.origName;
                job.mime = prepared.mime;
                job.copyUri = prepared.copyUri;
                job.since = prepared.since;
                job.note = "";
                job.state = COPIED;
            } else if (result.failure != null) {
                fail(job, result.failure);
            }
            job.preparing = false;
        }
        completed.clear();
        save(context);
    }

    private static void halt(Context context, String why) {
        synchronized (LOCK) {
            halted = why;
            save(context);
        }
        LokiLog.note("photos free move: halted: " + why);
    }

    private static void fail(Job j, String why) {
        // The page saves the list under LOCK too; it must not save a state without its note.
        synchronized (LOCK) {
            j.state = FAILED;
            j.note = why;
        }
        LokiLog.note("photos free move: " + j.name + ": " + why);
    }

    /** One step for one item. Returns false while it is waiting on Photos or Google. */
    private static boolean advance(Context context, Job j) {
        long now = System.currentTimeMillis();
        try {
            if (j.state > QUEUED && j.state < DONE && !hasCheckedSource(j)) {
                fail(j, "This copy was prepared before capture-time and resolution checks; original kept. Retry to prepare a new copy");
                return true;
            }
            switch (j.state) {
                case COPIED: {
                    String key = indexedKey(context, j);
                    if (key == null) {
                        if (now - j.since > INDEX_WAIT) fail(j, "Photos did not pick up the copy in " + FOLDER);
                        return false;
                    }
                    if (key.equals(j.dedupKey)) {
                        if (j.exportedStill) discardStagedStill(context, j);
                        fail(j, "The copy matched the original; this file type cannot be re-uploaded as new");
                        return true;
                    }
                    j.copyKey = key;
                    j.state = INDEXED;
                    j.since = now;
                    return startUpload(context, j, now);
                }
                case INDEXED:
                    return startUpload(context, j, now);
                case UPLOADING: {
                    CloudCopy cloud = checkUploadProgress(context, j, now);
                    if (cloud == null) {
                        if (j.state != FAILED && now - j.since > UPLOAD_WAIT) {
                            fail(j, "Could not confirm the upload in Photos after 6 hours: " + j.note + "; original kept");
                        }
                        return j.state == FAILED;
                    }
                    if (cloud.chargedBytes > 0) {
                        fail(j, "Google charged the new copy too (" + PhotosLibrary.size(cloud.chargedBytes) + ")");
                        halt(context, "Stopped: the re-uploaded copy of " + j.name + " still counts against your storage, "
                                + "so nothing more was moved and the old copy was kept. Check Unlimited backup (Pixel XL).");
                        return true;
                    }
                    j.state = FREE;
                    j.since = now;
                    j.note = "";
                    synchronized (LOCK) {
                        unproven = false;
                    }
                    return true;
                }
                case FREE: {
                    // Give Photos' sync time to fill in Google's verdict, then check the copy once more.
                    if (now - j.since < SETTLE) return false;
                    String checkedKey = j.copyKey;
                    CloudCopy copy;
                    CloudCopy old;
                    boolean oldTrashed;
                    try (SQLiteDatabase db = open(context, j.account)) {
                        copy = uploadedCopy(db, j);
                        old = readCloudCopy(db, j.dedupKey);
                        oldTrashed = old == null && trashedOrDeleted(db, j.dedupKey);
                    }
                    // Pending jobs can resume after an update without going through staging again.
                    if (!j.exportedStill && old != null && old.motionPhoto && heifMime(j.name) != null) {
                        fail(j, MOTION_HEIF_KEPT);
                        return true;
                    }
                    if (copy == null || copy.chargedBytes > 0) {
                        fail(j, copy == null ? "The new copy is no longer in your library" : "Google charged the new copy too ("
                                + PhotosLibrary.size(copy.chargedBytes) + ")");
                        if (copy != null) halt(context, "Stopped: the re-uploaded copy of " + j.name + " counts against your "
                                + "storage, so nothing more was moved and the old copy was kept.");
                        return true;
                    }
                    if (!j.copyKey.equals(checkedKey)) {
                        j.since = now;
                        return true;
                    }
                    int originalWidth = old == null ? j.sourceWidth : old.width;
                    int originalHeight = old == null ? j.sourceHeight : old.height;
                    if (!checkCloudResolution(j, originalWidth, originalHeight, copy, now)) return j.state == FAILED;
                    if (needsExactStill(j) && !checkCloudStill(j, old, copy, now)) return j.state == FAILED;
                    if (!preserveCaptureTime(context, j, old, copy, now)) return j.state == FAILED;
                    if (old == null) {
                        if (oldTrashed) {
                            finishTransfer(context, j, "The old copy was already gone");
                        } else {
                            // Without the original's row, its favourite, albums, description and location cannot be checked.
                            fail(j, "Could not find the old copy in Photos, so its details could not be checked; "
                                    + "free copy kept, original not touched. If you deleted it yourself, clear this item");
                        }
                        return true;
                    }
                    if (!preserveMetadata(context, j, now)) return j.state == FAILED;
                    if (!preserveDescription(context, j, now)) return j.state == FAILED;
                    if (!preserveLocation(context, j, now)) return j.state == FAILED;
                    j.readyToTrash = true;
                    return false; // trashBatch moves the old Google copies to Trash together
                }
                default:
                    return true;
            }
        } catch (Throwable error) {
            fail(j, PhotosInternals.root(error));
            return true;
        }
    }

    private static CloudCopy checkUploadProgress(Context context, Job job, long now) {
        job.note = "Upload requested; waiting for Google Photos to report its status";
        try (SQLiteDatabase db = open(context, job.account)) {
            CloudCopy copy = uploadedCopy(db, job);
            if (copy != null) return copy;
            String indexed = indexedKey(db, job);
            if (job.dedupKey.equals(indexed)) {
                if (job.exportedStill) discardStagedStill(context, job);
                fail(job, "Google Photos matched the upload to the original instead of creating a new copy; original kept");
                return null;
            }
            PhotosLibrary.UploadProgress progress = PhotosLibrary.uploadProgress(db, indexed == null ? job.copyKey : indexed, now);
            if (progress != null) {
                // A manual retry can briefly retain the previous attempt's status in Photos' database.
                if (!progress.failed) job.note = progress.note;
                else if (now - job.since >= SETTLE) fail(job, progress.note + "; original kept");
                else job.note = "Waiting for Google Photos to update the retry status";
            }
        } catch (RuntimeException ignored) {
            // The Photos database can be briefly busy during backup. Try reading it again next pass.
        }
        return null;
    }

    private static boolean checkCloudResolution(Job job, int width, int height, CloudCopy copy, long now) {
        if (hasResolution(width, height) && hasResolution(copy.width, copy.height)) {
            boolean noDownsize = atLeastResolution(copy.width, copy.height, width, height, job.video ? VIDEO_ROUNDING : 0);
            boolean accepted = job.video && (job.waived & WAIVE_RESOLUTION) != 0;
            if (accepted || (noDownsize && (!needsExactStill(job) || atLeastResolution(width, height, copy.width, copy.height)))) {
                return true;
            }
            fail(job, "The free copy has " + (noDownsize ? "different" : "lower") + " resolution (" + resolution(copy.width, copy.height)
                    + " instead of " + resolution(width, height) + "); original kept");
        } else if (now - job.since >= SETTLE + INDEX_WAIT) {
            fail(job, "Could not verify the resolution; original kept");
        } else {
            job.note = "Waiting to verify the resolution on the free copy";
        }
        return false;
    }

    private static boolean needsExactStill(Job job) {
        return job.exportedStill || (job.fromCloud && !job.video && pngName(job.name));
    }

    private static boolean checkCloudStill(Job job, CloudCopy original, CloudCopy copy, long now) {
        boolean filenameMatches = job.name != null && job.name.equals(copy.filename);
        boolean gainMapPreserved = original == null || !original.hasHdrGainMap || copy.hasHdrGainMap;
        if (filenameMatches && gainMapPreserved) return true;
        String check = filenameMatches ? "Ultra HDR" : "the still's filename";
        if (now - job.since >= SETTLE + INDEX_WAIT) {
            fail(job, "Could not verify " + check + " on the free copy; original kept");
        } else {
            job.note = "Waiting to verify " + check + " on the free copy";
        }
        return false;
    }

    private static boolean preserveLocation(Context context, Job job, long now) throws Exception {
        CloudLocation expected;
        CloudLocation actual;
        try (SQLiteDatabase db = open(context, job.account)) {
            Set<String> columns = PhotosLibrary.columns(db, "remote_media");
            if (!columns.contains("latitude") || !columns.contains("longitude")
                    || !columns.contains("inferred_latitude") || !columns.contains("inferred_longitude")) {
                fail(job, "Google Photos location data is unavailable; original kept");
                return false;
            }
            expected = cloudLocation(db, columns, job.dedupKey);
            actual = cloudLocation(db, columns, job.copyKey);
        }
        if (job.locationEditStarted != 0) {
            // Only a server-backed explicit pin verifies an edit, even if a new estimate happens to match.
            if (expected != null && actual != null && !actual.estimated && expected.samePin(actual)) return true;
            if (now - job.locationEditStarted < INDEX_WAIT) {
                job.note = "Waiting for Google Photos to sync the location";
                return false;
            }
        } else if (expected == null ? actual == null : expected.matches(actual)) {
            return true;
        } else if (expected != null && !job.dedupKey.equals(job.copyKey) && PhotosInternals.hasMappedBindings(context)) {
            if (job.noPlaceFound != 0) {
                // The original's pin set on the free copy elsewhere (on the web, say) reaches this phone only with
                // Photos' next sync.
                if (now - job.noPlaceFound < INDEX_WAIT) return false;
                fail(job, "Could not set the location on the free copy to " + expected + ": Google Photos has no place "
                        + "name for it; original kept");
                return false;
            }
            try {
                job.note = "Finding the original location in Google Photos";
                Object edit = PhotosLocations.prepareEdit(context, job.account, expected.latitude, expected.longitude);
                checkCopyRunning();
                synchronized (LOCK) {
                    job.locationEditStarted = System.currentTimeMillis();
                    if (!save(context)) {
                        job.locationEditStarted = 0;
                        throw new IOException("Could not save location edit progress");
                    }
                }
                PhotosLocations.setCopyLocation(context, job.account, job.copyKey, edit);
                job.note = "Waiting for Google Photos to sync the location";
            } catch (PhotosLocations.NoPlaceException error) {
                job.noPlaceFound = now;
                job.note = "Google Photos has no place name for the original location; waiting in case the free "
                        + "copy gets it from a sync";
            } catch (Exception error) {
                if (!stop) fail(job, "Could not set the location on the free copy to " + expected + ": "
                        + PhotosInternals.root(error) + "; original kept");
            }
            return false;
        } else if (now - job.since < SETTLE + INDEX_WAIT) {
            job.note = "Waiting to verify the location on the free copy";
            return false;
        }
        fail(job, "Location differs: original " + (expected == null ? "has no location" : expected)
                + "; copy " + (actual == null ? "has no location" : actual) + "; original kept");
        return false;
    }

    private static CloudLocation cloudLocation(SQLiteDatabase db, Set<String> columns, String key) {
        String alive = columns.contains("trash_timestamp") ? " AND COALESCE(trash_timestamp, 0) = 0" : "";
        String canonical = columns.contains("is_canonical") ? "is_canonical DESC, " : "";
        CloudLocation estimate = null;
        try (Cursor cursor = db.rawQuery("SELECT latitude, longitude, inferred_latitude, inferred_longitude"
                + " FROM remote_media WHERE dedup_key = ? AND state = 0" + alive
                + " ORDER BY " + canonical + "(NULLIF(collection_id, '') IS NULL) DESC, _id ASC", new String[]{key})) {
            if (!cursor.moveToFirst()) throw new IllegalStateException("Could not read the cloud location; original kept");
            // An album representation can supply the coordinates when the canonical row has none.
            do {
                CloudLocation coordinates = CloudLocation.read(cursor, 0, 1, false);
                if (coordinates != null) return coordinates;
                if (estimate == null) estimate = CloudLocation.read(cursor, 2, 3, true);
            } while (cursor.moveToNext());
        }
        return estimate;
    }

    private static boolean preserveCaptureTime(Context context, Job job, CloudCopy old, CloudCopy copy, long now) {
        long original = old == null ? job.sourceUtc : old.captureUtc;
        long originalWall = old == null ? job.sourceWall : old.captureWall;
        // MP4 movie headers store whole seconds. A sub-second difference alone is not a date change.
        boolean matches = sameCaptureTime(original, originalWall, copy);
        try {
            if (job.dateAction < 0) throw new IllegalStateException("Capture time sync could not be tracked");
            if (job.dateAction > 0) {
                if (PhotosInternals.metadataActionPending(context, job.account, job.dateAction)) {
                    job.dateSettled = 0;
                } else {
                    if (job.dateSettled == 0) job.dateSettled = now;
                    if (now - job.dateSettled >= 2 * POLL && matches && copy.cloudVersion > job.dateVersion) return true;
                }
            } else if (matches) {
                return true;
            } else if (old != null && copy.cloudVersion > 0 && !job.copyKey.equals(job.dedupKey)
                    && PhotosCaptureDates.offset(originalWall, original) != null
                    && PhotosCaptureDates.offset(copy.captureWall, copy.captureUtc) != null) {
                synchronized (LOCK) {
                    job.dateAction = -1;
                    job.dateVersion = copy.cloudVersion;
                    if (!save(context)) throw new IOException("Could not save capture time sync progress");
                }
                long action = PhotosInternals.setCopyCaptureTime(context, job.account, job.copyKey, copy.captureUtc,
                        copy.captureWall, original, originalWall);
                synchronized (LOCK) {
                    job.dateAction = action;
                    if (!save(context)) {
                        job.dateAction = -1;
                        throw new IOException("Could not record capture time sync action");
                    }
                }
            }
        } catch (Exception error) {
            fail(job, "Could not preserve the capture date or timezone; original kept: " + PhotosInternals.root(error));
            return false;
        }
        if (job.dateStarted == 0) job.dateStarted = now;
        if (now - job.dateStarted >= INDEX_WAIT) {
            String details = original == 0 || copy.captureUtc == 0 || originalWall == 0 || copy.captureWall == 0 ? ""
                    : ": original " + PhotosCaptureDates.describe(originalWall, original)
                    + ", copy " + PhotosCaptureDates.describe(copy.captureWall, copy.captureUtc);
            fail(job, "Could not verify the capture date or timezone" + details + "; original kept");
        } else {
            job.note = job.dateAction > 0 ? "Waiting for Google Photos to sync the capture date and timezone"
                    : "Waiting to verify the capture date and timezone on the free copy";
        }
        return false;
    }

    private static boolean sameCaptureTime(long utc, long wall, CloudCopy copy) {
        return sameCaptureSecond(utc, copy.captureUtc) && sameCaptureSecond(wall, copy.captureWall);
    }

    private static boolean sameCaptureSecond(long original, long copy) {
        return original != 0 && copy != 0 && Math.floorDiv(original, 1000L) == Math.floorDiv(copy, 1000L);
    }

    private static boolean preserveMetadata(Context context, Job j, long now) {
        try {
            if (j.favoriteAction < 0) {
                fail(j, "Favourite sync could not be tracked; original kept");
                return false;
            }
            if (j.favoriteAction > 0) {
                if (PhotosInternals.metadataActionPending(context, j.account, j.favoriteAction)) {
                    j.favoriteSettled = 0;
                    if (j.metadataStarted == 0) j.metadataStarted = now;
                    if (now - j.metadataStarted >= INDEX_WAIT) fail(j, "Favourite sync did not finish; original kept");
                    return false;
                }
                if (j.favoriteSettled == 0) j.favoriteSettled = now;
                if (now - j.favoriteSettled < 2 * POLL) return false;
            }
            if (PhotosCarry.matches(context, j.account, j.dedupKey, j.copyKey, j.favoriteVersion)) {
                j.note = "Favorites and album memberships verified";
                return true;
            }
            if (j.metadataStarted == 0) {
                Long favoriteVersion = PhotosCarry.favoriteVersionToReplace(context, j.account, j.dedupKey, j.copyKey);
                if (favoriteVersion != null && j.favoriteAction == 0) {
                    synchronized (LOCK) {
                        j.favoriteAction = -1;
                        j.favoriteVersion = favoriteVersion;
                        if (!save(context)) throw new IOException("Could not save favourite sync progress");
                    }
                    long action = PhotosInternals.favoriteCopy(context, j.account, j.copyKey);
                    synchronized (LOCK) {
                        j.favoriteAction = action;
                        if (!save(context)) {
                            j.favoriteAction = -1;
                            throw new IOException("Could not record favourite sync action");
                        }
                    }
                    j.favoriteSettled = 0;
                }
                PhotosCarry.restoreAlbums(context, j.account, j.dedupKey, j.copyKey);
                j.metadataStarted = now;
                j.note = "Waiting for Google Photos to sync favorites and albums";
            } else if (now - j.metadataStarted >= INDEX_WAIT) {
                fail(j, "Could not verify favorites and albums on the free copy; original kept");
            }
        } catch (Exception error) {
            fail(j, "Could not preserve favorites and albums; original kept: " + PhotosInternals.root(error));
        }
        return false;
    }

    private static boolean preserveDescription(Context context, Job job, long now) {
        try {
            PhotosCarry.DescriptionChange change = PhotosCarry.descriptionChange(context, job.account, job.dedupKey, job.copyKey);
            if (job.descriptionAction == 0) {
                if (change.after == null || change.after.isEmpty() || change.after.equals(change.before)) return true;
                if (change.remoteKey == null || change.remoteKey.isEmpty() || change.cloudVersion <= 0) {
                    throw new IllegalStateException("The free copy has no cloud description record");
                }
                synchronized (LOCK) {
                    job.descriptionAction = -1;
                    job.descriptionVersion = change.cloudVersion;
                    if (!save(context)) throw new IOException("Could not save description sync progress");
                }
                long action = PhotosInternals.describeCopy(context, job.account, change);
                synchronized (LOCK) {
                    job.descriptionAction = action;
                    if (!save(context)) {
                        job.descriptionAction = -1;
                        throw new IOException("Could not record description sync action");
                    }
                }
            } else if (job.descriptionAction < 0) {
                throw new IllegalStateException("Description sync could not be tracked");
            } else if (PhotosInternals.metadataActionPending(context, job.account, job.descriptionAction)) {
                job.descriptionSettled = 0;
            } else {
                if (job.descriptionSettled == 0) job.descriptionSettled = now;
                if (now - job.descriptionSettled >= 2 * POLL && java.util.Objects.equals(change.after, change.before)
                        && change.cloudVersion > job.descriptionVersion) return true;
            }
            if (job.descriptionStarted == 0) job.descriptionStarted = now;
            if (now - job.descriptionStarted >= INDEX_WAIT) {
                fail(job, "Could not verify the description on the free copy; original kept");
            } else {
                job.note = "Waiting for Google Photos to sync the description";
            }
        } catch (Exception error) {
            fail(job, "Could not preserve the description; original kept: " + PhotosInternals.root(error));
        }
        return false;
    }

    private static boolean startUpload(Context context, Job job, long now) {
        if (stop) return false;
        if (job.exportedStill || heifMime(job.name) != null) {
            try (SQLiteDatabase db = open(context, job.account)) {
                CloudCopy original = readCloudCopy(db, job.dedupKey);
                if (original == null || (!job.exportedStill && original.motionPhoto)) {
                    fail(job, original == null ? "Could not check the original HEIC or HEIF before upload; original kept" : MOTION_HEIF_KEPT);
                    return true;
                }
                // An unchanged still can match an existing library item. Never edit that item as this job's copy.
                if (job.exportedStill && readCloudCopy(db, job.copyKey) != null) {
                    discardStagedStill(context, job);
                    fail(job, "The exported still matched an existing Google Photos item; original kept");
                    return true;
                }
            }
        }
        PhotosInternals.lastError = "";
        int started = PhotosInternals.backUpNow(context, job.account, java.util.Collections.singletonList(job.copyKey));
        if (started > 0) {
            job.state = UPLOADING;
            job.since = System.currentTimeMillis();
        } else if (now - job.since > INDEX_WAIT) {
            String why = PhotosInternals.lastError;
            fail(job, "Photos did not start uploading the copy" + (why.isEmpty() ? " (it found no library item for it)"
                    : ": " + why) + "; original kept");
        } else {
            return false;
        }
        return true;
    }

    private static void discardStagedStill(Context context, Job job) {
        deleteCopy(context, job);
        job.copyUri = null;
        job.copyKey = null;
    }

    /** One Move to trash per account for every item whose free copy passed both checks. */
    private static void trashBatch(Context context, List<Job> active) {
        java.util.Map<Integer, List<Job>> byAccount = new java.util.HashMap<>();
        for (Job j : active) {
            if (!j.readyToTrash) continue;
            List<Job> list = byAccount.get(j.account);
            if (list == null) byAccount.put(j.account, list = new ArrayList<>());
            list.add(j);
        }
        long now = System.currentTimeMillis();
        for (java.util.Map.Entry<Integer, List<Job>> e : byAccount.entrySet()) {
            List<String> keys = new ArrayList<>();
            for (Job j : e.getValue()) keys.add(j.dedupKey);
            boolean ok = PhotosInternals.trashCloudCopy(context, e.getKey(), keys);
            LokiLog.debug("photos free move: trash " + keys.size() + " old copies -> " + ok);
            for (Job j : e.getValue()) {
                j.readyToTrash = false;
                if (ok) {
                    finishTransfer(context, j, ORIGINAL_TRASHED);
                } else if (now - j.since > SETTLE + INDEX_WAIT) {
                    fail(j, "Free copy is up, but the old copy could not be trashed: " + PhotosInternals.lastError
                            + ". Delete the old one in Photos yourself.");
                }
            }
        }
    }

    private static void finishTransfer(Context context, Job j, String note) {
        // Not on the phone before: its free copy is backed up, so the download leaves the phone again.
        if (j.fromCloud) deleteCopy(context, j);
        // Set together under LOCK, so a page save never records DONE without the old phone file's next step.
        synchronized (LOCK) {
            j.state = DONE;
            j.note = note;
            // Otherwise the old phone file goes to Android's Trash next (a Loki page asks Android once for all).
            j.local = j.fromCloud ? 2 : 1;
        }
    }

    // ---- the old phone file ----------------------------------------------------------------------------------

    /**
     * The worker's part for old phone files: one that is now in Android's Trash (or gone) finishes its job. Asking
     * Android to trash them is a screen's job - Android's documented way is Activity.startIntentSenderForResult with
     * MediaStore.createTrashRequest - so the Loki pages do that while they are open.
     * Returns true while some old file still waits.
     */
    private static boolean finishPhoneFiles(Context context) {
        int finished = oldPhoneFilesTrashed(context);
        if (finished > 0) LokiLog.debug("photos free move: " + finished + " old phone files trashed, copies placed");
        synchronized (LOCK) {
            for (Job j : load(context)) if (j.local == 1) return true;
        }
        return false;
    }

    /** Old phone files of finished moves that still wait for Android's Trash. */
    public static List<Uri> oldPhoneFiles(Context context) {
        List<Uri> out = new ArrayList<>();
        synchronized (LOCK) {
            for (Job j : load(context)) {
                if (j.local == 1 && j.origUri != null && present(context, Uri.parse(j.origUri))) out.add(Uri.parse(j.origUri));
            }
        }
        return out;
    }

    /**
     * After Android's Trash request: every old file that is gone (or trashed) is finished - the free copy then takes
     * its folder and name, or leaves the phone when "Keep a copy on the phone" is off.
     */
    public static int oldPhoneFilesTrashed(Context context) {
        int done = 0;
        boolean keep = LokiSwitches.get(context, KEEP);
        synchronized (LOCK) {
            for (Job j : load(context)) {
                if (j.local != 1 || j.origUri == null || present(context, Uri.parse(j.origUri))) continue;
                if (keep) placeCopy(context, j);
                else deleteCopy(context, j);
                j.local = 2;
                done++;
            }
            save(context);
        }
        return done;
    }

    /** Still a visible file (not deleted, not in Android's Trash). */
    private static boolean present(Context context, Uri uri) {
        // Android still returns a trashed file when asked by its own URI, so the trash flag decides.
        try (Cursor c = context.getContentResolver().query(uri, new String[]{MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.IS_TRASHED}, null, null, null)) {
            return c != null && c.moveToFirst() && c.getInt(1) == 0;
        } catch (Throwable error) {
            // Unknown is treated as still there: the free copy never takes the old file's place on a guess.
            LokiLog.note("photos free move: could not check the old file: " + error);
            return true;
        }
    }

    /** The free copy moves into the original's folder under the original's name. */
    /**
     * Where the free copy goes: the original's folder when Android allows media there, otherwise the same folder
     * names under Pictures/ (photos) or Movies/ (videos). Android's MediaProvider keeps images under DCIM/ or
     * Pictures/ and videos under DCIM/, Movies/ or Pictures/ ("Primary directory Download not allowed"), so
     * Download/Quick Share/ becomes Pictures/Quick Share/ and a file straight in Download/ goes to Pictures/Download/.
     */
    static String target(String origPath, boolean video) {
        String path = origPath.endsWith("/") ? origPath : origPath + "/";
        String[] parts = path.split("/", 2);
        String top = parts[0];
        if (top.equals("DCIM") || top.equals("Pictures") || (video && top.equals("Movies"))) return path;
        String rest = parts.length > 1 ? parts[1] : "";
        return (video ? "Movies/" : "Pictures/") + (rest.isEmpty() ? top + "/" : rest);
    }

    private static void placeCopy(Context context, Job j) {
        if (j.copyUri == null || j.origPath == null) return;
        String where = target(j.origPath, j.video);
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, where);
            String name = j.origName;
            // A copy named for its real format keeps that extension; Android would append it to the old one.
            if (name != null && j.name != null && !name.equals(j.name) && stillBaseName(name).equals(stillBaseName(j.name))) {
                name = j.name;
            }
            if (name != null) values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            context.getContentResolver().update(Uri.parse(j.copyUri), values, null, null);
            pruneCollisionFolders();
            j.note = j.note + " \u00b7 now in " + where.replaceAll("/$", "");
        } catch (Throwable error) {
            j.note = j.note + " \u00b7 copy stays in " + FOLDER;
            LokiLog.note("photos free move: could not move the copy back: " + error);
        }
    }

    /** Copies earlier builds left in Loki's folder (originals in Download/ and the like) move to their mirror folder. */
    private static boolean relocated;

    private static void relocateEarlier(Context context) {
        boolean changed = false;
        synchronized (LOCK) {
            for (Job j : load(context)) {
                if (j.state != DONE || j.local != 2 || j.fromCloud || j.origPath == null || j.copyUri == null) continue;
                int at = j.note.indexOf(" \u00b7 copy is in " + FOLDER);
                if (at < 0) continue;
                j.note = j.note.substring(0, at);
                placeCopy(context, j);
                changed = true;
            }
            if (changed) save(context);
        }
    }

    private static void deleteCopy(Context context, Job j) {
        if (j.copyUri == null) return;
        try {
            context.getContentResolver().delete(Uri.parse(j.copyUri), null, null);
        } catch (Throwable error) {
            LokiLog.note("photos free move: could not remove the phone copy: " + error);
        } finally {
            pruneCollisionFolders();
        }
    }

    private static void pruneCollisionFolders() {
        synchronized (STAGING_FOLDERS) {
            File root = new File(Environment.getExternalStorageDirectory(), FOLDER);
            try {
                if (!OsConstants.S_ISDIR(Os.lstat(root.getPath()).st_mode)) return;
                String[] names = root.list();
                if (names == null) return;
                for (String name : names) {
                    if (!COLLISION_FOLDER.matcher(name).matches() || STAGING_FOLDERS.contains(name)) continue;
                    try {
                        File folder = new File(root, name);
                        if (!OsConstants.S_ISDIR(Os.lstat(folder.getPath()).st_mode)) continue;
                        // The trailing slash requires a directory. Android refuses the removal if it has any contents.
                        Os.remove(folder.getPath() + "/");
                    } catch (ErrnoException error) {
                        if (error.errno != OsConstants.ENOTEMPTY && error.errno != OsConstants.EEXIST
                                && error.errno != OsConstants.ENOENT && error.errno != OsConstants.ENOTDIR) {
                            LokiLog.note("photos free move: could not remove a staging folder: " + error);
                        }
                    }
                }
            } catch (ErrnoException error) {
                if (error.errno != OsConstants.ENOENT) LokiLog.note("photos free move: could not clean staging folders: " + error);
            } catch (SecurityException error) {
                LokiLog.note("photos free move: could not clean staging folders: " + error);
            }
        }
    }

    // ---- steps ------------------------------------------------------------------------------------------------

    private static void copy(Context context, Job j) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        String expectedHeifMime = heifMime(j.name);
        boolean cloudPng = j.fromCloud && !j.video && pngName(j.name);
        boolean retrieveOriginal = j.fromCloud && !j.video && (cloudPng || expectedHeifMime != null || j.exportedStill)
                && PhotosInternals.hasMappedBindings(context);
        boolean originalHasMotion;
        long originalSize, originalDuration;
        try (SQLiteDatabase db = open(context, j.account)) {
            CloudCopy original = readCloudCopy(db, j.dedupKey);
            if (original == null || original.captureUtc == 0) {
                throw new IOException("Could not read the original capture time; original kept");
            }
            if (!hasResolution(original.width, original.height)) {
                throw new IOException("Could not read the original resolution; original kept");
            }
            originalHasMotion = original.motionPhoto;
            originalSize = original.sizeBytes;
            originalDuration = original.duration;
            if (expectedHeifMime != null && originalHasMotion) {
                if (!retrieveOriginal) throw new IOException(MOTION_HEIF_KEPT);
                j.exportedStill = true;
            }
            j.sourceUtc = original.captureUtc;
            j.sourceWall = original.captureWall;
            if (PhotosCaptureDates.offset(j.sourceWall, j.sourceUtc) == null) {
                throw new IOException("Could not read the original capture timezone; original kept");
            }
            j.sourceWidth = original.width;
            j.sourceHeight = original.height;
        }
        Uri source = Uri.parse(j.sourceUri);
        if (j.fromCloud && j.video) source = originalVideoSource(source);
        if (!j.fromCloud && j.origPath == null) {
            try (Cursor c = resolver.query(source, new String[]{MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    j.origPath = c.getString(0);
                    j.origName = c.getString(1);
                }
            } catch (Throwable ignored) {
            }
        }
        if (j.mime == null && !j.fromCloud) j.mime = resolver.getType(source);
        if (j.mime == null) j.mime = j.video ? videoMime(j.name) : "image/jpeg";
        File stage = File.createTempFile("loki-free-", ".tmp", context.getCacheDir());
        File still = stage;
        try {
            try {
                downloadToStage(context, j, source, stage, retrieveOriginal);
            } catch (Exception originalError) {
                if (!cloudPng || !retrieveOriginal) throw originalError;
                checkCopyRunning();
                // Photos may only make its stored derivative available for a Storage Saver PNG.
                try {
                    downloadToStage(context, j, source, stage, false);
                } catch (Exception fallbackError) {
                    fallbackError.addSuppressed(originalError);
                    throw fallbackError;
                }
            }
            if (retrieveOriginal) still = stillFromDownload(context, stage, j.name, cloudPng);
            if (j.video) {
                verifyVideoResolution(stage, j, originalDuration, originalSize);
                if (j.fromCloud && (j.waived & WAIVE_SIZE) == 0) verifyVideoSize(stage, originalSize);
                PhotosVideoDates.writeCaptureTime(stage, j.sourceUtc);
            } else {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(still.getAbsolutePath(), bounds);
                if (!hasResolution(bounds.outWidth, bounds.outHeight)) {
                    throw new IOException("Could not read the photo resolution from the file; original kept");
                }
                verifyStagedResolution(j, bounds.outWidth, bounds.outHeight);
                verifyCompleteImage(still, bounds.outWidth, bounds.outHeight);
                usePhotoFormat(j, bounds.outMimeType, expectedHeifMime, cloudPng, retrieveOriginal, originalHasMotion);
                matchExtensionToFormat(j, still, bounds.outMimeType);
                if (needsExactStill(j) && !atLeastResolution(j.sourceWidth, j.sourceHeight, bounds.outWidth, bounds.outHeight)) {
                    throw new IOException("The downloaded still has different dimensions; original kept");
                }
                if (!j.exportedStill && "image/jpeg".equals(bounds.outMimeType) && !PhotosDedupBreaker.hasMultiPicture(stage)) {
                    // A gain-map JPEG keeps its EXIF; the capture-time check edits the copy in Photos if needed.
                    PhotosCaptureDates.writeJpegCaptureTime(stage, j.sourceWall, j.sourceUtc);
                }
                j.photoResolutionChecked = true;
            }
            if (!PhotosDedupBreaker.tag(still, "loki-free:" + j.dedupKey)) {
                throw new IOException("This file type cannot be tagged, so Google would match the old copy");
            }
            checkCopyRunning();
            j.copyUri = publish(context, still, j);
            j.since = System.currentTimeMillis();
        } finally {
            if (still != stage) still.delete();
            stage.delete();
        }
    }

    private static void usePhotoFormat(Job job, String actualMime, String expectedHeifMime, boolean cloudPng,
                                       boolean retrieveOriginal, boolean originalHasMotion) throws IOException {
        if (actualMime != null && actualMime.startsWith("image/")) job.mime = actualMime;
        if ((cloudPng || retrieveOriginal) && "image/jpeg".equals(actualMime)) {
            if (cloudPng && originalHasMotion) {
                throw new IOException("The downloaded JPEG does not include the original motion; original kept");
            }
            job.name = stillBaseName(job.name) + ".jpg";
            job.exportedStill = true;
        } else if (cloudPng) {
            if (!"image/png".equals(actualMime)) {
                throw new IOException("Photos did not provide PNG or JPEG (received " + actualMime + "); nothing uploaded, original kept");
            }
            job.exportedStill = false;
        } else if (expectedHeifMime != null || retrieveOriginal) {
            if (!"image/heic".equals(actualMime) && !"image/heif".equals(actualMime)) {
                throw new IOException("The original download did not provide HEIC or HEIF (received "
                        + actualMime + "); nothing uploaded, original kept");
            }
            // Android's MIME map distinguishes these extensions, even when its decoder doesn't.
            if (expectedHeifMime != null) {
                job.mime = expectedHeifMime;
            } else {
                job.name = stillBaseName(job.name) + ("image/heic".equals(job.mime) ? ".heic" : ".heif");
            }
        }
    }

    /**
     * Android appends the format's extension to a file named for another format, so a JPEG saved as .webp would
     * upload as .webp.jpg. Name the copy for the format its bytes are in, the way a PNG Google only serves as JPEG is.
     */
    private static void matchExtensionToFormat(Job job, File file, String actualMime) throws IOException {
        if (job.name == null || job.name.isEmpty() || actualMime == null) return;
        String heif = sniffHeifMime(file);
        if (heif != null && actualMime.startsWith("image/he") && heifMime(job.name) == null) {
            // A HEIC saved as .jpg: Android would append the real extension and the staged name would not match.
            job.name = stillBaseName(job.name) + ("image/heic".equals(heif) ? ".heic" : ".heif");
            job.mime = heif;
            return;
        }
        if (!actualMime.equals(sniffImageMime(file))) return;
        int dot = job.name.lastIndexOf('.');
        String named = dot <= 0 ? null : android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(job.name.substring(dot + 1).toLowerCase(Locale.ROOT));
        if (actualMime.equals(named)) return;
        String extension = "image/jpeg".equals(actualMime) ? "jpg"
                : android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(actualMime);
        if (extension != null) job.name = stillBaseName(job.name) + "." + extension;
    }

    /** HEIC or HEIF from the file-type box, which decoders report under one MIME type. */
    private static String sniffHeifMime(File file) throws IOException {
        byte[] head = new byte[12];
        int read = 0;
        try (InputStream in = new FileInputStream(file)) {
            for (int n; read < head.length && (n = in.read(head, read, head.length - read)) > 0; ) read += n;
        }
        if (read < 12 || head[4] != 'f' || head[5] != 't' || head[6] != 'y' || head[7] != 'p') return null;
        String brand = new String(head, 8, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (brand.equals("heic") || brand.equals("heix") || brand.equals("hevc") || brand.equals("hevx")) return "image/heic";
        if (brand.equals("heif") || brand.equals("mif1") || brand.equals("msf1")) return "image/heif";
        return null;
    }

    /** The format from the file's signature, for the formats whose signature is unambiguous. */
    private static String sniffImageMime(File file) throws IOException {
        byte[] head = new byte[12];
        int read = 0;
        try (InputStream in = new FileInputStream(file)) {
            for (int n; read < head.length && (n = in.read(head, read, head.length - read)) > 0; ) read += n;
        }
        if (read >= 3 && (head[0] & 0xff) == 0xff && (head[1] & 0xff) == 0xd8 && (head[2] & 0xff) == 0xff) return "image/jpeg";
        if (read >= 8 && (head[0] & 0xff) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G'
                && head[4] == '\r' && head[5] == '\n' && head[6] == 0x1a && head[7] == '\n') return "image/png";
        if (read >= 6 && head[0] == 'G' && head[1] == 'I' && head[2] == 'F' && head[3] == '8') return "image/gif";
        if (read >= 12 && head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P') return "image/webp";
        return null;
    }

    /** Android renames a file whose extension does not match its MIME type, so keep .mov and others as they are. */
    private static String videoMime(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        String mime = dot < 0 ? null : android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        return mime != null && mime.startsWith("video/") ? mime : "video/mp4";
    }

    private static String heifMime(String name) {
        String filename = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (filename.endsWith(".heic")) return "image/heic";
        if (filename.endsWith(".heif")) return "image/heif";
        return null;
    }

    private static boolean pngName(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".png");
    }

    private static String stillBaseName(String original) {
        int dot = original.lastIndexOf('.');
        return dot > 0 ? original.substring(0, dot) : original;
    }

    /** A Live Photo download can contain a still and a separate MOV. Never unpack archive paths. */
    private static File stillFromDownload(Context context, File download, String originalName, boolean png) throws IOException {
        try (InputStream in = new FileInputStream(download)) {
            if (in.read() != 'P' || in.read() != 'K' || in.read() != 3 || in.read() != 4) return download;
        }
        String base = stillBaseName(originalName);
        File still = null;
        try (ZipFile zip = new ZipFile(download)) {
            ZipEntry preferred = null;
            ZipEntry jpeg = null;
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                String leaf = name.substring(name.lastIndexOf('/') + 1);
                if (entry.isDirectory() || !base.equalsIgnoreCase(stillBaseName(leaf))) continue;
                if (png ? pngName(leaf) : heifMime(leaf) != null) {
                    if (preferred != null) throw new IOException("Photos returned more than one matching original still; original kept");
                    preferred = entry;
                } else if ((base + ".jpg").equalsIgnoreCase(leaf) || (base + ".jpeg").equalsIgnoreCase(leaf)) {
                    if (jpeg != null) throw new IOException("Photos returned more than one matching JPEG still; original kept");
                    jpeg = entry;
                }
            }
            ZipEntry selected = preferred != null ? preferred : jpeg;
            if (selected == null) throw new IOException("The download archive has no matching "
                    + (png ? "PNG" : "HEIF") + " or JPEG still; original kept");
            still = File.createTempFile("loki-still-", ".tmp", context.getCacheDir());
            try (InputStream in = zip.getInputStream(selected); OutputStream out = new FileOutputStream(still)) {
                copyDownloadBytes(in, out, selected.getSize());
            }
            return still;
        } catch (IOException error) {
            if (still != null) still.delete();
            throw error;
        }
    }

    private static void downloadToStage(Context context, Job job, Uri source, File stage, boolean retrieveOriginal) throws Exception {
        HttpsURLConnection connection = null;
        long expectedLength = -1;
        try {
            if (retrieveOriginal) {
                String link = PhotosInternals.originalPhotoDownloadUrl(context, job.account, source);
                URI original = URI.create(link);
                if (!"https".equalsIgnoreCase(original.getScheme()) || original.getHost() == null || original.getUserInfo() != null) {
                    throw new IOException("Photos did not provide an HTTPS original photo download");
                }
                connection = (HttpsURLConnection) original.toURL().openConnection();
                connection.setConnectTimeout(20_000);
                connection.setReadTimeout(60_000);
                connection.setRequestProperty("Accept-Encoding", "identity");
                int status = connection.getResponseCode();
                if (status != HttpsURLConnection.HTTP_OK) {
                    throw new IOException("Photos original photo download returned HTTP " + status);
                }
                expectedLength = contentLength(connection);
            }
            checkCopyRunning();
            android.content.res.AssetFileDescriptor file = null;
            if (connection == null) {
                // The same call openInputStream makes; it also reports the file's length when the provider knows it.
                file = context.getContentResolver().openAssetFileDescriptor(source, "r");
                if (file != null) expectedLength = file.getLength();
            }
            try (android.content.res.AssetFileDescriptor closing = file;
                 InputStream in = connection == null ? (file == null ? null : file.createInputStream()) : connection.getInputStream();
                 OutputStream out = new FileOutputStream(stage)) {
                if (in == null) throw new IOException(job.fromCloud ? "Photos could not download the original from Google"
                        : "The original could not be opened");
                copyDownloadBytes(in, out, expectedLength);
            }
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** The 64-bit Content-Length; URLConnection#getContentLength is an int and overflows above 2 GB. */
    private static long contentLength(HttpsURLConnection connection) {
        String header = connection.getHeaderField("Content-Length");
        try {
            return header == null ? -1 : Long.parseLong(header.trim());
        } catch (NumberFormatException error) {
            return -1;
        }
    }

    private static void copyDownloadBytes(InputStream in, OutputStream out, long expectedLength) throws IOException {
        byte[] buffer = new byte[1 << 18];
        int count;
        long copied = 0;
        while ((count = in.read(buffer)) != -1) {
            checkCopyRunning();
            out.write(buffer, 0, count);
            copied += count;
        }
        if (copied == 0) throw new IOException("The original is empty");
        if (expectedLength >= 0 && copied != expectedLength) {
            throw new IOException("The download was incomplete (" + copied + " of " + expectedLength + " bytes); original kept");
        }
    }

    static void checkCopyRunning() throws IOException {
        if (stop || Thread.currentThread().isInterrupted()) throw new IOException("Stopped");
    }

    private static Uri originalVideoSource(Uri source) {
        // Photos' video cache uses the inner URI, without the requested quality. Put original downloads
        // in a separate cache entry. The provider resolves the media key from the path, not the fragment.
        List<String> segments = source.getPathSegments();
        Uri.Builder request = source.buildUpon().path(null);
        for (int i = 0; i < segments.size(); i++) {
            String segment = segments.get(i);
            if (i == 2) segment = Uri.parse(segment).buildUpon().fragment("loki-original-video").build().toString();
            request.appendPath(segment);
        }
        return request.build();
    }

    private static void verifyVideoResolution(File stage, Job job, long originalDuration, long originalSize) throws IOException {
        MediaMetadataRetriever media = new MediaMetadataRetriever();
        int width, height;
        long duration;
        try {
            media.setDataSource(stage.getAbsolutePath());
            width = Integer.parseInt(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            height = Integer.parseInt(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            String length = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            duration = length == null ? 0 : Long.parseLong(length);
        } catch (RuntimeException error) {
            throw new IOException("Could not read the video resolution from the file; original kept", error);
        } finally {
            media.release();
        }
        verifyStagedResolution(job, width, height);
        // A download with exactly the original's byte count is the original file; Photos may list another length
        // for it, for example the video track's instead of the container's.
        boolean sameFile = originalSize > 0 && stage.length() == originalSize;
        if ((job.waived & WAIVE_LENGTH) == 0 && !sameFile && originalDuration > 0 && !sameDuration(duration, originalDuration)) {
            throw new IOException("The video is " + seconds(duration) + " long instead of " + seconds(originalDuration)
                    + "; nothing uploaded, original kept");
        }
    }

    /** Within a second or 1%. Photos' duration is read as milliseconds, or as seconds when it clearly is. */
    static boolean sameDuration(long fileMillis, long original) {
        if (fileMillis <= 0) return false;
        long tolerance = Math.max(1000, original / 100);
        if (Math.abs(fileMillis - original) <= tolerance) return true;
        return original < 100_000 && Math.abs(fileMillis - original * 1000) <= Math.max(1000, original * 10);
    }

    private static String seconds(long millis) {
        return String.format(Locale.ROOT, "%.1f s", millis / 1000.0);
    }

    /** Photos may offer a re-encoded stream at the same resolution; it would replace the original with less detail. */
    private static void verifyVideoSize(File stage, long originalSize) throws IOException {
        if (originalSize > 0 && stage.length() < originalSize - originalSize / 10) {
            throw new IOException("Photos downloaded " + PhotosLibrary.size(stage.length()) + " instead of the original "
                    + PhotosLibrary.size(originalSize) + ", " + CONVERTED_VIDEO + "; nothing uploaded, original kept");
        }
    }

    private static final String CONVERTED_VIDEO = "probably a converted video";
    private static final String OTHER_LENGTH = " long instead of ";

    /** Checks a video stopped on because Google only serves a different file, which the user can choose to accept. */
    public static final int WAIVE_SIZE = 1, WAIVE_LENGTH = 2, WAIVE_RESOLUTION = 4;

    /** The one check this stopped video failed and the user may still accept, or 0. */
    public static int acceptable(Job j) {
        if (j.state != FAILED || !j.video || !j.fromCloud) return 0;
        int kind = j.note.contains(CONVERTED_VIDEO) ? WAIVE_SIZE
                : j.note.contains(OTHER_LENGTH) ? WAIVE_LENGTH
                : j.note.contains("Photos downloaded ") && j.note.contains(" \u00d7 ") ? WAIVE_RESOLUTION : 0;
        return (j.waived & kind) == 0 ? kind : 0;
    }

    /** A full decode, so a cut-off or damaged download is not uploaded in place of the original. */
    private static void verifyCompleteImage(File still, int width, int height) throws IOException {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) return;
        int sample = Math.max(1, Math.max(width, height) / 2048);
        try {
            android.graphics.Bitmap bitmap = android.graphics.ImageDecoder.decodeBitmap(
                    android.graphics.ImageDecoder.createSource(still), (decoder, info, source) -> {
                        decoder.setTargetSampleSize(sample);
                        decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
                        decoder.setOnPartialImageListener(error -> false);
                    });
            bitmap.recycle();
        } catch (IOException | RuntimeException error) {
            throw new IOException("The downloaded photo is incomplete or damaged; nothing uploaded, original kept", error);
        }
    }

    private static void verifyStagedResolution(Job job, int width, int height) throws IOException {
        if ((job.waived & WAIVE_RESOLUTION) == 0
                && !atLeastResolution(width, height, job.sourceWidth, job.sourceHeight, job.video ? VIDEO_ROUNDING : 0)) {
            String source = job.fromCloud ? "Photos downloaded" : "The phone file is";
            throw new IOException(source + " " + resolution(width, height) + " instead of "
                    + resolution(job.sourceWidth, job.sourceHeight) + "; nothing uploaded, original kept");
        }
    }

    private static boolean hasResolution(int width, int height) {
        return width > 0 && height > 0;
    }

    private static boolean hasCheckedSource(Job job) {
        return job.sourceUtc != 0 && hasResolution(job.sourceWidth, job.sourceHeight)
                && (job.video || (job.sourceWall != 0 && job.photoResolutionChecked));
    }

    /** Video encoders round odd sizes (405 × 720 becomes 404 × 720), so a video may be one pixel short. */
    private static final int VIDEO_ROUNDING = 1;

    private static boolean atLeastResolution(int width, int height, int originalWidth, int originalHeight) {
        return atLeastResolution(width, height, originalWidth, originalHeight, 0);
    }

    private static boolean atLeastResolution(int width, int height, int originalWidth, int originalHeight, int slack) {
        // The library and the file can report the same rotated media with width and height swapped.
        return Math.min(width, height) + slack >= Math.min(originalWidth, originalHeight)
                && Math.max(width, height) + slack >= Math.max(originalWidth, originalHeight);
    }

    private static String resolution(int width, int height) {
        return width + " × " + height;
    }

    private static String publish(Context context, File stage, Job j) throws Exception {
        ContentValues values = new ContentValues();
        String name = j.name == null || j.name.isEmpty() ? (j.video ? "video.mp4" : "photo.jpg") : j.name;
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, j.mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        if (j.sourceUtc != 0) values.put(MediaStore.MediaColumns.DATE_TAKEN, j.sourceUtc);
        Uri collection = j.mime.startsWith("video/") ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        ContentResolver resolver = context.getContentResolver();
        Uri uri = resolver.insert(collection, values);
        if (uri == null) throw new IOException("Android refused to create the copy in " + FOLDER);
        String collisionFolder = null;
        try {
            String stagedName = stagedName(resolver, uri);
            if (!name.equals(stagedName)) {
                // A previous attempt or a different item may already use this name in the staging folder.
                if (resolver.delete(uri, null, null) != 1) throw new IOException("Could not remove the pending copy");
                uri = null;
                collisionFolder = UUID.randomUUID().toString();
                // The directory can exist before MediaStore writes the pending file.
                synchronized (STAGING_FOLDERS) {
                    STAGING_FOLDERS.add(collisionFolder);
                }
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER + "/" + collisionFolder);
                uri = resolver.insert(collection, values);
                requireStagedName(resolver, uri, name, j.mime);
            }
            try (OutputStream out = resolver.openOutputStream(uri); InputStream in = new FileInputStream(stage)) {
                if (out == null) throw new IOException("Could not write the copy");
                byte[] buffer = new byte[1 << 18];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    checkCopyRunning();
                    out.write(buffer, 0, n);
                }
            }
            checkCopyRunning();
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("Android could not publish the copy");
            // Publishing can rename a pending file when its final path is already taken.
            requireStagedName(resolver, uri, name, j.mime);
            return uri.toString();
        } catch (Exception e) {
            if (uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (RuntimeException error) {
                    e.addSuppressed(error);
                }
            }
            throw e;
        } finally {
            if (collisionFolder != null) {
                synchronized (STAGING_FOLDERS) {
                    STAGING_FOLDERS.remove(collisionFolder);
                }
                pruneCollisionFolders();
            }
        }
    }

    private static void requireStagedName(ContentResolver resolver, Uri uri, String name, String mime) throws IOException {
        String actual = uri == null ? null : stagedName(resolver, uri);
        if (!name.equals(actual)) {
            throw new IOException("Android could not keep the filename " + name + " (" + mime + "; returned "
                    + (actual == null ? "no filename" : actual) + "); nothing uploaded, original kept");
        }
    }

    private static String stagedName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            return cursor != null && cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    static SQLiteDatabase open(Context context, int account) {
        File file = context.getDatabasePath("gphotos" + account + ".db");
        return SQLiteDatabase.openDatabase(file.getAbsolutePath(), null,
                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING);
    }

    /** The copy's dedup key once Photos has indexed it (local_media and media rows both present). */
    private static String indexedKey(Context context, Job j) {
        try (SQLiteDatabase db = open(context, j.account)) {
            return indexedKey(db, j);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static String indexedKey(SQLiteDatabase db, Job j) {
        if (j.copyUri == null) return null;
        Uri uri = Uri.parse(j.copyUri);
        String id = uri.getLastPathSegment();
        String kind = j.mime != null && j.mime.startsWith("video/") ? "video" : "images";
        String primaryUri = "content://media/external_primary/" + kind + "/media/" + id;
        try (Cursor c = db.rawQuery("SELECT DISTINCT l.dedup_key FROM local_media l JOIN media m ON m.dedup_key = l.dedup_key "
                + "WHERE l.content_uri IN (?, ?) AND l.state = 0 LIMIT 2", new String[]{j.copyUri, primaryUri})) {
            if (!c.moveToFirst()) return null;
            String key = c.getString(0);
            return c.moveToNext() ? null : key;
        }
    }

    private static final class CloudCopy {
        final long chargedBytes, captureUtc, captureWall, cloudVersion;
        final int width, height;
        final boolean motionPhoto;
        final String filename;
        final boolean hasHdrGainMap;
        long sizeBytes, duration;

        CloudCopy(long chargedBytes, long captureUtc, long captureWall, int width, int height, long cloudVersion, boolean motionPhoto,
                  String filename, boolean hasHdrGainMap) {
            this.chargedBytes = chargedBytes;
            this.captureUtc = captureUtc;
            this.captureWall = captureWall;
            this.width = width;
            this.height = height;
            this.cloudVersion = cloudVersion;
            this.motionPhoto = motionPhoto;
            this.filename = filename;
            this.hasHdrGainMap = hasHdrGainMap;
        }
    }

    private static final class CloudLocation {
        final double latitude;
        final double longitude;
        final boolean estimated;

        CloudLocation(double latitude, double longitude, boolean estimated) {
            this.latitude = latitude;
            this.longitude = longitude;
            this.estimated = estimated;
        }

        static CloudLocation read(Cursor cursor, int latitude, int longitude, boolean estimated) {
            if (cursor.isNull(latitude) || cursor.isNull(longitude)) return null;
            double lat = cursor.getDouble(latitude);
            double lng = cursor.getDouble(longitude);
            if (!(Math.abs(lat) <= 90 && Math.abs(lng) <= 180) || (lat == 0 && lng == 0)) return null;
            return new CloudLocation(lat, lng, estimated);
        }

        boolean matches(CloudLocation other) {
            // Same tolerance as Photos' coordinate comparison, allowing for rounding in sync.
            return other != null && Math.abs(latitude - other.latitude) <= 0.000001
                    && Math.abs(longitude - other.longitude) <= 0.000001;
        }

        boolean samePin(CloudLocation other) {
            return Math.round(latitude * 1e7) == Math.round(other.latitude * 1e7)
                    && Math.round(longitude * 1e7) == Math.round(other.longitude * 1e7);
        }

        @Override public String toString() {
            return String.format(Locale.ROOT, "%.7f, %.7f", latitude, longitude);
        }
    }

    private static CloudCopy uploadedCopy(Context context, Job job) {
        if (job.copyKey == null && job.copyUri == null) return null;
        try (SQLiteDatabase db = open(context, job.account)) {
            return uploadedCopy(db, job);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static CloudCopy uploadedCopy(SQLiteDatabase db, Job job) {
        if (job.copyKey != null && !job.copyKey.equals(job.dedupKey)) {
            CloudCopy copy = readCloudCopy(db, job.copyKey);
            if (copy != null) return copy;
        }
        // Never reassign a tracked metadata action to another item.
        if (job.favoriteAction != 0 || job.descriptionAction != 0 || job.dateAction != 0) return null;
        // Photos can change a file's indexed key after syncing. Re-identify only the exact staging URI.
        String currentKey = indexedKey(db, job);
        if (currentKey == null || currentKey.equals(job.dedupKey) || currentKey.equals(job.copyKey)) return null;
        CloudCopy copy = readCloudCopy(db, currentKey);
        if (copy != null) job.copyKey = currentKey;
        return copy;
    }

    /** The original's cloud row is still there, but in Trash or deleted. */
    private static boolean trashedOrDeleted(SQLiteDatabase db, String dedupKey) {
        java.util.Set<String> columns = PhotosLibrary.columns(db, "remote_media");
        String trashed = columns.contains("trash_timestamp") ? " OR COALESCE(trash_timestamp, 0) <> 0" : "";
        try (Cursor c = db.rawQuery("SELECT 1 FROM remote_media WHERE dedup_key = ? AND (state <> 0" + trashed + ") LIMIT 1",
                new String[]{dedupKey})) {
            return c.moveToFirst();
        }
    }

    /** Photos stores a separate UTC instant and wall-clock capture timestamp. Only the former is suitable for MP4. */
    private static CloudCopy readCloudCopy(SQLiteDatabase db, String dedupKey) {
        java.util.Set<String> columns = PhotosLibrary.columns(db, "remote_media");
        String active = "state = 0"
                + (columns.contains("trash_timestamp") ? " AND COALESCE(trash_timestamp, 0) = 0" : "");
        String filter = "dedup_key = ? AND " + active;
        String canonical = columns.contains("is_canonical") ? "r.is_canonical DESC, " : "";
        String version = columns.contains("version") ? "r.version" : "0";
        String motion = columns.contains("is_micro_video")
                ? "(SELECT MAX(is_micro_video) FROM remote_media WHERE dedup_key = r.dedup_key AND " + active + ")" : "0";
        String filename = columns.contains("filename") ? "r.filename" : "NULL";
        String gainMap = columns.contains("gainmap_present") ? "r.gainmap_present" : "0";
        String sizeBytes = columns.contains("size_bytes") ? "r.size_bytes" : "0";
        String duration = columns.contains("duration") ? "r.duration" : "0";
        try (Cursor c = db.rawQuery("SELECT (SELECT MAX(COALESCE(quota_charged_bytes, 0)) FROM remote_media WHERE "
                + filter + "), m.utc_timestamp, r.capture_timestamp, r.width, r.height, " + version + ", " + motion
                + ", " + filename + ", " + gainMap + ", " + sizeBytes + ", " + duration
                + " FROM (SELECT * FROM remote_media WHERE " + filter
                + ") r LEFT JOIN media m ON m.dedup_key = r.dedup_key ORDER BY " + canonical
                + "(NULLIF(r.collection_id, '') IS NULL) DESC, r._id ASC LIMIT 1", new String[]{dedupKey, dedupKey})) {
            if (!c.moveToFirst()) return null;
            CloudCopy copy = new CloudCopy(c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3), c.getInt(4),
                    c.getLong(5), c.getInt(6) != 0, c.getString(7), c.getInt(8) > 0);
            copy.sizeBytes = c.isNull(9) ? 0 : c.getLong(9);
            copy.duration = c.isNull(10) ? 0 : c.getLong(10);
            return copy;
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
        }
    }

    /** One line per item, for Copy/Save report. */
    public static String report(Context context) {
        StringBuilder out = new StringBuilder("Move to free storage\n");
        String h = halted(context);
        if (!h.isEmpty()) out.append(h).append('\n');
        for (Job j : snapshot(context)) {
            out.append(String.format(Locale.ROOT, "%s \u00b7 %s \u00b7 %s%s%n", j.name, PhotosLibrary.size(j.chargedBytes),
                    step(j), j.note.isEmpty() ? "" : " \u00b7 " + j.note));
        }
        return out.toString().trim();
    }

    /** Small helper shared with the reader: does a table have a column. */
    static final class PhotosLibraryColumns {
        static boolean has(SQLiteDatabase db, String table, String column) {
            try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
                int name = c.getColumnIndex("name");
                while (c.moveToNext()) if (column.equals(c.getString(name))) return true;
            } catch (Throwable ignored) {
            }
            return false;
        }
    }
}
