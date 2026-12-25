/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.loki.extension;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The two Google Photos tasks Loki runs, exactly as Photos' own buttons run them:
 * - "Back up now": UploadInBackgroundManagerImpl$StartBackgroundUpload(account, media, MANUAL_BACKUP).
 * - "Move to trash": MoveToTrashActionWrapper(account, media group, REMOTE_ONLY, source) - only Google's copy.
 * Both take Photos' AllMedia handle (account, media._id, timestamp, type), built here from Photos' own database, and
 * load everything else themselves. Each task's body is called directly on Loki's worker thread, which is what Photos'
 * task runner does on its own background thread.
 */
public final class PhotosInternals {
    private PhotosInternals() {
    }

    static final String UPLOAD_TASK =
            "com.google.android.apps.photos.upload.background.full.UploadInBackgroundManagerImpl$StartBackgroundUpload";
    static final String TRASH_TASK = "com.google.android.apps.photos.trash.MoveToTrashActionWrapper";
    private static final String MAPPED_PHOTOS_VERSION = "8.4.0.1038368332";
    private static final String FAVORITES_TASK = "com.google.android.apps.photos.favorites.FavoritesTask";
    private static final String ADD_TO_ALBUM_TASK = "com.google.android.apps.photos.album.tasks.AddMediaToAlbumTask";
    private static final String ADD_TO_SHARED_ALBUM_TASK = "com.google.android.apps.photos.envelope.addmedia.AddMediaToEnvelopeTask";

    /** Why the last call failed, for the report. */
    public static volatile String lastError = "";

    public static boolean canUpload() {
        return PhotosNames.has("media", "result.status") && classOrNull(UPLOAD_TASK) != null;
    }

    public static boolean canTrash() {
        return PhotosNames.has("media", "result.status", "trash.source.class", "trash.source.method", "load.class",
                "load.method", "trash.features.class", "trash.features.field") && classOrNull(TRASH_TASK) != null;
    }

    private static Class<?> classOrNull(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable error) {
            return null;
        }
    }

    // ---- AllMedia ---------------------------------------------------------------------------------------------

    /** Photos' AllMedia for each dedup key that has a media row, in the order given. */
    static List<Object> allMedia(Context context, int account, Collection<String> dedupKeys) throws Exception {
        Class<?> media = Class.forName(PhotosNames.get("media"));
        Constructor<?> make = null;
        for (Constructor<?> c : media.getDeclaredConstructors()) {
            if (c.getParameterTypes().length == 7 && c.getParameterTypes()[0] == int.class) make = c;
        }
        if (make == null) throw new IllegalStateException("AllMedia constructor not found");
        make.setAccessible(true);
        Class<?>[] p = make.getParameterTypes();
        Constructor<?> id = p[1].getDeclaredConstructor(long.class);
        Constructor<?> time = p[2].getDeclaredConstructor(long.class, long.class);
        id.setAccessible(true);
        time.setAccessible(true);
        Object emptyFeatures = staticOfOwnType(p[5]);

        List<Object> out = new ArrayList<>();
        File file = context.getDatabasePath("gphotos" + account + ".db");
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null,
                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)) {
            for (String key : dedupKeys) {
                try (Cursor c = db.rawQuery("SELECT _id, utc_timestamp, timezone_offset, type FROM media WHERE dedup_key = ? LIMIT 1",
                        new String[]{key})) {
                    if (!c.moveToFirst()) continue;
                    Object type = mediaType(p[3], c.isNull(3) ? null : c.getString(3));
                    out.add(make.newInstance(account, id.newInstance(c.getLong(0)), time.newInstance(c.getLong(1), c.getLong(2)),
                            type, null, emptyFeatures, null));
                }
            }
        }
        return out;
    }

    /** Photos stores the type as its enum number (UNKNOWN 0, IMAGE 1, VIDEO 2, ...) or, in older rows, its name. */
    private static Object mediaType(Class<?> enumType, String stored) {
        Object[] all = enumType.getEnumConstants();
        if (all == null || all.length == 0) throw new IllegalStateException("media type is not an enum");
        if (stored != null) {
            try {
                int number = Integer.parseInt(stored.trim());
                if (number >= 0 && number < all.length) return all[number];
            } catch (NumberFormatException ignored) {
                for (Object value : all) if (((Enum<?>) value).name().equalsIgnoreCase(stored.trim())) return value;
            }
        }
        return all[0];
    }

    /** The one static field of an interface or class whose type is that class (Photos' empty FeatureSet). */
    private static Object staticOfOwnType(Class<?> type) throws Exception {
        for (Field f : type.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == type) {
                f.setAccessible(true);
                return f.get(null);
            }
        }
        throw new IllegalStateException("empty " + type.getName() + " not found");
    }

    /** The constant with this name: Enum.valueOf, or, should a build strip the enum's values(), its static fields. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumValue(Class<?> type, String name) {
        try {
            return Enum.valueOf((Class) type, name);
        } catch (Throwable ignored) {
            for (Field f : type.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || f.getType() != type) continue;
                try {
                    f.setAccessible(true);
                    Object value = f.get(null);
                    if (value instanceof Enum && ((Enum<?>) value).name().equals(name)) return value;
                } catch (Throwable skip) {
                    // not readable: not the one
                }
            }
            throw new IllegalStateException(type.getName() + "." + name + " not found");
        }
    }

    // ---- tasks ------------------------------------------------------------------------------------------------

    /** Runs the task's body (its one (Context) method that returns Photos' TaskResult) and returns true on 200. */
    private static boolean run(Context context, Object task) throws Exception {
        return taskResult(context, task) != null;
    }

    private static Object taskResult(Context context, Object task) throws Exception {
        Method body = null;
        for (Class<?> c = task.getClass(); c != null && body == null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers()) || m.getParameterTypes().length != 1
                        || m.getParameterTypes()[0] != Context.class) continue;
                if (hasField(m.getReturnType(), PhotosNames.get("result.status"))) {
                    body = m;
                    break;
                }
            }
        }
        if (body == null) throw new IllegalStateException("task body not found on " + task.getClass().getName());
        body.setAccessible(true);
        Object result = body.invoke(task, context);
        if (result == null) throw new IllegalStateException("task returned nothing");
        Field status = field(result.getClass(), PhotosNames.get("result.status"));
        int code = status.getInt(result);
        if (code == 200) return result;
        Exception error = null;
        for (Class<?> c = result.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Exception.class.isAssignableFrom(f.getType()) && !Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    error = (Exception) f.get(result);
                }
            }
        }
        lastError = "Photos answered " + code + (error == null ? "" : ": " + error);
        return null;
    }

    static void set(Object object, String name, Object value) throws Exception {
        field(object.getClass(), name).set(object, value);
    }

    // These argument layouts were checked against the installed 8.4.0.1038368332 APK.
    // A different release must be mapped and verified before enabling its write actions.
    static void requireMetadataBindings(Context context) throws Exception {
        if (!hasMappedBindings(context)) throw new IllegalStateException("Metadata writes are unsupported on this Photos version");
    }

    static boolean hasMappedBindings(Context context) throws Exception {
        return MAPPED_PHOTOS_VERSION.equals(context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName);
    }

    /** Same PrepareDownload request Photos uses for its Download button, rather than its image renderer. */
    static String originalPhotoDownloadUrl(Context context, int account, Uri source) throws Exception {
        requireMetadataBindings(context);
        List<String> segments = source.getPathSegments();
        Uri media = segments.size() > 2 ? Uri.parse(segments.get(2)) : Uri.EMPTY;
        List<String> mediaPath = media.getPathSegments();
        if (!"mediakey".equals(media.getScheme()) || mediaPath.size() != 1) {
            throw new IOException("Could not identify the original photo for download");
        }
        Method service = Class.forName("cfhm").getMethod("e", Context.class, Class.class);
        Class<?> resolverClass = Class.forName("apjg");
        Object keyResolver = service.invoke(null, context, resolverClass);
        String remoteKey = (String) resolverClass.getMethod("d", int.class, String.class).invoke(keyResolver, account, mediaPath.get(0));
        if (remoteKey == null || remoteKey.isEmpty()) throw new IOException("Photos could not find the original photo's cloud key");

        Class<?> downloaderClass = Class.forName("addn");
        Object downloader = service.invoke(null, context, downloaderClass);
        Class<?> optionsClass = Class.forName("adds");
        Object options = optionsClass.getConstructor(boolean.class).newInstance(false); // request the photo, not its motion video
        Object reason = enumValue(Class.forName("befo"), "PREPARE_DOWNLOAD");
        Future<?> download = (Future<?>) downloaderClass.getMethod("a", int.class, String.class, optionsClass,
                        Executor.class, Class.forName("befp"))
                .invoke(downloader, account, remoteKey, options, (Executor) Runnable::run, reason);
        try {
            String url = (String) download.get(60, TimeUnit.SECONDS);
            if (url == null || url.isEmpty()) throw new IOException("Photos did not provide an original photo download");
            return url;
        } catch (InterruptedException error) {
            download.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Original photo download was interrupted");
        } catch (TimeoutException error) {
            download.cancel(true);
            throw new IOException("Photos timed out preparing the original photo download");
        }
    }

    static long favoriteCopy(Context context, int account, String key) throws Exception {
        requireMetadataBindings(context);
        Class<?> strategy = Class.forName("vos");
        Constructor<?> constructor = Class.forName(FAVORITES_TASK)
                .getConstructor(int.class, Collection.class, boolean.class, strategy);
        List<Object> media = allMedia(context, account, Collections.singletonList(key));
        if (media.size() != 1) throw new IllegalStateException("Free copy has no media row");
        Object result = taskResult(context, constructor.newInstance(account, media, true, field(strategy, "a").get(null)));
        if (result == null) throw new IllegalStateException("Photos could not mark the free copy as a favourite");
        long actionId = taskBundle(result).getLong("LocalResult__action_id");
        if (actionId <= 0) throw new IllegalStateException("Photos did not provide a favourite sync action");
        return actionId;
    }

    static long describeCopy(Context context, int account, PhotosCarry.DescriptionChange change) throws Exception {
        requireMetadataBindings(context);
        // The caption editor uses this native action for backed-up items. Its queue ID lets us
        // distinguish an optimistic local edit from a description we've checked after sync.
        Class<?> builderClass = Class.forName("apae");
        Object builder = builderClass.getConstructor(Context.class).newInstance(context);
        set(builder, "b", account);
        set(builder, "c", true);
        set(builder, "d", change.before);
        set(builder, "e", change.remoteKey);
        set(builder, "f", change.after);
        Object task = builderClass.getMethod("a").invoke(builder);
        return queueMetadataAction(context, account, task, "description");
    }

    static long setCopyCaptureTime(Context context, int account, String dedupKey, long beforeUtc, long beforeWall,
                                   long afterUtc, long afterWall) throws Exception {
        requireMetadataBindings(context);
        Class<?> timestamp = Class.forName("ccwb");
        Constructor<?> createTimestamp = timestamp.getConstructor(long.class, long.class);
        Object before = createTimestamp.newInstance(beforeUtc, 1000L * (Math.floorDiv(beforeWall, 1000L) - Math.floorDiv(beforeUtc, 1000L)));
        Object after = createTimestamp.newInstance(afterUtc, 1000L * (Math.floorDiv(afterWall, 1000L) - Math.floorDiv(afterUtc, 1000L)));
        Object task = Class.forName("aowb").getMethod("a", Context.class, int.class, List.class, timestamp, timestamp)
                .invoke(null, context.getApplicationContext(), account, Collections.singletonList(dedupKey), before, after);
        return queueMetadataAction(context, account, task, "capture time");
    }

    private static long queueMetadataAction(Context context, int account, Object task, String label) throws Exception {
        Class<?> service = Class.forName("ohk");
        Object queue = Class.forName("cfhm").getMethod("e", Context.class, Class.class).invoke(null, context, service);
        Object result = service.getMethod("c", int.class, Class.forName("oie")).invoke(queue, account, task);
        Class<?> resultClass = Class.forName("ohw");
        if ((Boolean) resultClass.getMethod("b").invoke(result)) {
            throw new IllegalStateException("Photos could not set the " + label + " on the free copy");
        }
        android.os.Bundle details = (android.os.Bundle) resultClass.getMethod("a").invoke(result);
        long actionId = details.getLong("LocalResult__action_id");
        if (actionId <= 0) throw new IllegalStateException("Photos did not provide a sync action for the " + label);
        return actionId;
    }

    static boolean metadataActionPending(Context context, int account, long actionId) throws Exception {
        requireMetadataBindings(context);
        Class<?> service = Class.forName("ohk");
        Object queue = Class.forName("cfhm").getMethod("e", Context.class, Class.class).invoke(null, context, service);
        return (Boolean) Class.forName("ojz").getMethod("z", int.class, long.class).invoke(queue, account, actionId);
    }

    static void addCopyToAlbum(Context context, int account, String album, String key, boolean shared) throws Exception {
        requireMetadataBindings(context);
        Class<?> builderClass = Class.forName(shared ? "aieu" : "pit");
        Class<?> taskClass = Class.forName(shared ? ADD_TO_SHARED_ALBUM_TASK : ADD_TO_ALBUM_TASK);
        Object builder;
        if (shared) {
            builder = builderClass.getConstructor().newInstance();
            set(builder, "a", account);
            set(builder, "b", album);
            set(builder, "f", Collections.singletonList(key));
            set(builder, "g", new HashMap<>());
        } else {
            builder = builderClass.getConstructor(int.class).newInstance(account);
            set(builder, "b", album);
            set(builder, "d", Collections.singletonList(key));
        }
        Object task = builderClass.getMethod("a").invoke(builder);
        if (!taskClass.isInstance(task)) throw new IllegalStateException("Photos did not create an album task");
        Object result = taskResult(context, task);
        if (result == null || taskBundle(result).getInt(shared ? "added_media_count" : "num_added") != 1) {
            throw new IllegalStateException("Photos did not confirm adding the free copy to the album");
        }
    }

    private static android.os.Bundle taskBundle(Object result) throws Exception {
        for (Method method : result.getClass().getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == android.os.Bundle.class) {
                method.setAccessible(true);
                return (android.os.Bundle) method.invoke(result);
            }
        }
        throw new IllegalStateException("Photos task result has no details");
    }

    private static boolean hasField(Class<?> type, String name) {
        try {
            return name != null && field(type, name).getType() == int.class;
        } catch (Throwable error) {
            return false;
        }
    }

    static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }

    /**
     * Photos' "Back up now" for these items (MANUAL_BACKUP, the attribution of its own button). Returns how many were
     * handed over, or -1 when Photos refused.
     */
    public static int backUpNow(Context context, int account, Collection<String> dedupKeys) {
        try {
            context = context.getApplicationContext();
            if (!canUpload()) throw new IllegalStateException("not available in this Photos version");
            List<Object> media = allMedia(context, account, dedupKeys);
            if (media.isEmpty()) return 0;
            Class<?> task = Class.forName(UPLOAD_TASK);
            Constructor<?> make = null;
            for (Constructor<?> c : task.getDeclaredConstructors()) {
                int ints = 0, lists = 0, enums = 0;
                for (Class<?> t : c.getParameterTypes()) {
                    if (t == int.class) ints++;
                    else if (List.class.isAssignableFrom(t)) lists++;
                    else if (t.isEnum()) enums++;
                }
                if (ints == 1 && lists == 1 && enums == 1) make = c;
            }
            if (make == null) throw new IllegalStateException("StartBackgroundUpload constructor not found");
            make.setAccessible(true);
            Class<?>[] p = make.getParameterTypes();
            Object[] args = new Object[p.length];
            for (int i = 0; i < p.length; i++) {
                if (p[i] == int.class) args[i] = account;
                else if (List.class.isAssignableFrom(p[i])) args[i] = media;
                else if (p[i].isEnum()) args[i] = enumValue(p[i], "MANUAL_BACKUP");
                else args[i] = null; // the enclosing screen, which the task body does not read
            }
            boolean ok = run(context, make.newInstance(args));
            LokiLog.debug("photos: back up now " + media.size() + " -> " + ok);
            return ok ? media.size() : -1;
        } catch (Throwable error) {
            lastError = "Back up now failed: " + root(error);
            LokiLog.note("photos: " + lastError);
            return -1;
        }
    }

    /** Photos' "Move to trash" for Google's copy only (REMOTE_ONLY); files on the phone are left alone. */
    public static boolean trashCloudCopy(Context context, int account, Collection<String> dedupKeys) {
        try {
            context = context.getApplicationContext();
            if (!canTrash()) throw new IllegalStateException("not available in this Photos version");
            List<Object> media = allMedia(context, account, dedupKeys);
            if (media.size() != dedupKeys.size()) throw new IllegalStateException("some items have no media row");
            media = withTrashFeatures(context, media);
            Class<?> task = Class.forName(TRASH_TASK);
            Constructor<?> make = null;
            for (Constructor<?> c : task.getDeclaredConstructors()) {
                if (c.getParameterTypes().length == 4 && c.getParameterTypes()[0] == int.class) make = c;
            }
            if (make == null) throw new IllegalStateException("MoveToTrashActionWrapper constructor not found");
            Class<?>[] p = make.getParameterTypes();
            Object group = p[1].getDeclaredConstructor(Collection.class).newInstance(media);
            Object remoteOnly = enumValue(p[2], "REMOTE_ONLY");
            Method sourceOf = Class.forName(PhotosNames.get("trash.source.class"))
                    .getDeclaredMethod(PhotosNames.get("trash.source.method"), Context.class);
            sourceOf.setAccessible(true);
            Object source = sourceOf.invoke(null, context);
            make.setAccessible(true);
            boolean ok = run(context, make.newInstance(account, group, remoteOnly, source));
            LokiLog.debug("photos: trash cloud copy " + media.size() + " -> " + ok);
            return ok;
        } catch (Throwable error) {
            lastError = "Move to trash failed: " + root(error);
            LokiLog.note("photos: " + lastError);
            return false;
        }
    }

    /**
     * The items again, loaded by Photos' own loader with the data its trash code reads from each one (dedup key and
     * Google's copy) - what Photos' Trash button has on its items.
     */
    private static List<Object> withTrashFeatures(Context context, List<Object> media) throws Exception {
        Field spec = Class.forName(PhotosNames.get("trash.features.class")).getDeclaredField(PhotosNames.get("trash.features.field"));
        spec.setAccessible(true);
        Object request = spec.get(null);
        Method load = null;
        for (Method m : Class.forName(PhotosNames.get("load.class")).getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals(PhotosNames.get("load.method")) && p.length == 3 && p[0] == Context.class
                    && p[1] == List.class && p[2].isInstance(request)) load = m;
        }
        if (load == null) throw new IllegalStateException("Photos' media loader not found");
        load.setAccessible(true);
        Object loaded = load.invoke(null, context, media, request);
        if (!(loaded instanceof List) || ((List<?>) loaded).size() != media.size()) {
            throw new IllegalStateException("Photos loaded " + (loaded instanceof List ? ((List<?>) loaded).size() : 0)
                    + " of " + media.size() + " items");
        }
        return new ArrayList<>((List<?>) loaded);
    }

    static String root(Throwable error) {
        Throwable t = error;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
    }
}
