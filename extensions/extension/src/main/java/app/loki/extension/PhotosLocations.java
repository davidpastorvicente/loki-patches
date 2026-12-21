/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.loki.extension;

import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.text.style.CharacterStyle;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Photos' native Edit Location request for the mapped APK version. */
final class PhotosLocations {
    private PhotosLocations() {
    }

    static Object prepareEdit(Context context, int account, double latitude, double longitude)
            throws Exception {
        PhotosInternals.requireMetadataBindings(context);
        Object place = findPlace(context, account, latitude, longitude);
        // Places supplies the name, place ID and viewport. Use the original pin, not the place centre.
        return locationEdit(place, latitude, longitude);
    }

    static void setCopyLocation(Context context, int account, String copyKey, Object location) throws Exception {
        Class<?> requestFactory = Class.forName("anpf");
        Object factory = Proxy.newProxyInstance(requestFactory.getClassLoader(), new Class<?>[]{requestFactory},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                    if (!Collections.singletonList(copyKey).equals(args[1])) {
                        throw new IllegalStateException("Photos did not identify only the intended free copy");
                    }
                    return editRequest((Context) args[0], copyKey, location);
                });
        List<Object> media = PhotosInternals.allMedia(context, account, Collections.singletonList(copyKey));
        if (media.size() != 1) throw new IOException("Free copy has no media row");
        Class<?> editor = Class.forName("pvv");
        Object edit = editor.getConstructor(Context.class).newInstance(context);
        Future<?> result = (Future<?>) editor.getMethod("a", int.class, List.class, requestFactory, Executor.class)
                .invoke(edit, account, media, factory, (Executor) Runnable::run);
        // The native editor writes the server's returned location into Photos' database, after the RPC succeeds.
        Object edited = await(result, "location edit");
        if (Integer.valueOf(1).equals(edited)) return;
        // Photos' editor drops Google's reason. Send the same request once more directly to get it; if it goes
        // through this time, Photos' sync brings the new location in and the caller verifies it as usual.
        LokiLog.note("photos location edit: Photos returned " + edited + " for " + copyKey + "; sending it directly");
        Object request = Class.forName("anpg").getConstructor(Object.class, int.class)
                .newInstance(editRequest(context, copyKey, location), 0);
        Class<?> rpc = Class.forName("ckrj");
        Future<?> direct = (Future<?>) rpc.getMethod("a", Integer.class, Class.forName("cksh"), Executor.class)
                .invoke(service(context, rpc), account, request, (Executor) Runnable::run);
        try {
            await(direct, "location edit");
        } catch (java.util.concurrent.ExecutionException error) {
            throw new IOException("Google Photos rejected the location edit: " + PhotosInternals.root(error), error);
        }
    }

    private static Object findPlace(Context context, int account, double latitude, double longitude) throws Exception {
        Class<?> rpc = Class.forName("ckrj");
        Object lookup = Class.forName("apbq").getConstructor(double.class, double.class).newInstance(latitude, longitude);
        Future<?> response = (Future<?>) rpc.getMethod("a", Integer.class, Class.forName("cksh"), Executor.class)
                .invoke(service(context, rpc), account, lookup, (Executor) Runnable::run);
        Object geocode = get(await(response, "reverse geocoding"), "a");
        Object placeNames = get(geocode, "f");
        // A pin just outside the area Google gives its own place name (a coast, a town's edge) still belongs to it.
        Object nearest = null;
        float nearestDistance = NEAR_PLACE_METRES;
        if (placeNames != null) {
            for (Object name : (List<?>) get(placeNames, "b")) {
                String label = (String) get(name, "c");
                if (label.isEmpty()) continue;
                PhotosFreeMove.checkCopyRunning();
                List<?> candidates = searchPlaces(context, label, latitude, longitude);
                if (candidates == null) continue;
                for (Object candidate : candidates) {
                    if (covers(candidate, latitude, longitude)) return chosen(candidate, latitude, longitude, "covers");
                }
                LokiLog.debug("photos place search: \"" + label + "\" gave " + candidates.size()
                        + " places, none covering " + latitude + ", " + longitude + describe(candidates));
                for (Object candidate : candidates) {
                    if (!sameName(name(candidate), label.split(",")[0])) continue;
                    float distance = distance(candidate, latitude, longitude);
                    if (distance <= nearestDistance) {
                        nearest = candidate;
                        nearestDistance = distance;
                    }
                }
            }
        }
        if (nearest != null) return chosen(nearest, latitude, longitude, Math.round(nearestDistance) + " m away");
        LokiLog.debug("photos place search: no usable place name for " + latitude + ", " + longitude);
        throw new NoPlaceException();
    }

    /** Photos' place search has no place for the pin, so Photos' editor cannot set it. */
    static final class NoPlaceException extends IOException {
        NoPlaceException() {
            super("Google Photos' place search found no place covering the original coordinates");
        }
    }

    /** How far outside a place's area a pin can be and still use that place's name. */
    private static final float NEAR_PLACE_METRES = 5000;

    private static Object chosen(Object place, double latitude, double longitude, String why) throws Exception {
        LokiLog.debug("photos place search: using " + name(place) + " (" + why + ") for " + latitude + ", " + longitude);
        return place;
    }

    private static String name(Object place) throws Exception {
        return place.getClass().getMethod("b", CharacterStyle.class).invoke(place, (Object) null).toString();
    }

    /** "Portovenere" and "Porto Venere" are one name. */
    static boolean sameName(String a, String b) {
        String x = java.text.Normalizer.normalize(a, java.text.Normalizer.Form.NFD).replaceAll("[^\\p{L}\\p{N}]", "");
        String y = java.text.Normalizer.normalize(b, java.text.Normalizer.Form.NFD).replaceAll("[^\\p{L}\\p{N}]", "");
        return !x.isEmpty() && x.equalsIgnoreCase(y);
    }

    /** Metres from the pin to the place's area, or to its centre when it has no area. */
    private static float distance(Object place, double latitude, double longitude) throws Exception {
        Object viewport = get(place, "c");
        Object southwest = viewport == null ? null : get(viewport, "c");
        Object northeast = viewport == null ? null : get(viewport, "d");
        double toLatitude;
        double toLongitude;
        if (southwest != null && northeast != null) {
            double south = (int) get(southwest, "c") / 1e7, west = (int) get(southwest, "d") / 1e7;
            double north = (int) get(northeast, "c") / 1e7, east = (int) get(northeast, "d") / 1e7;
            // Not across the antimeridian: no place this check is for spans it.
            if (west > east) return Float.MAX_VALUE;
            toLatitude = Math.max(south, Math.min(north, latitude));
            toLongitude = Math.max(west, Math.min(east, longitude));
        } else {
            Object centre = get(place, "a");
            if (centre == null) return Float.MAX_VALUE;
            toLatitude = (double) get(centre, "a");
            toLongitude = (double) get(centre, "b");
        }
        float[] metres = new float[1];
        Location.distanceBetween(latitude, longitude, toLatitude, toLongitude, metres);
        return metres[0];
    }

    private static String describe(List<?> candidates) {
        if (candidates == null) return "";
        StringBuilder out = new StringBuilder();
        for (Object candidate : candidates) {
            try {
                Object viewport = get(candidate, "c");
                Object southwest = viewport == null ? null : get(viewport, "c");
                Object northeast = viewport == null ? null : get(viewport, "d");
                Object centre = get(candidate, "a");
                out.append("; ").append(name(candidate));
                if (southwest != null && northeast != null) {
                    out.append(" [").append((int) get(southwest, "c") / 1e7).append(',').append((int) get(southwest, "d") / 1e7)
                            .append(" - ").append((int) get(northeast, "c") / 1e7).append(',')
                            .append((int) get(northeast, "d") / 1e7).append(']');
                } else if (centre != null) {
                    out.append(" @").append(get(centre, "a")).append(',').append(get(centre, "b"));
                }
            } catch (Exception error) {
                out.append("; ?");
            }
        }
        return out.toString();
    }

    private static List<?> searchPlaces(Context context, String label, double latitude, double longitude) throws Exception {
        Class<?> callback = Class.forName("anqh");
        Class<?> search = Class.forName("anql");
        Class<?> queryBuilder = Class.forName("anqj");
        Object builder = queryBuilder.getConstructor().newInstance();
        Object bias = Class.forName("zlv").getConstructor(double.class, double.class, double.class, double.class)
                .newInstance(latitude, longitude, latitude, longitude);
        PhotosInternals.set(builder, "a", label);
        PhotosInternals.set(builder, "b", bias);
        Object query = queryBuilder.getMethod("a").invoke(builder);
        AtomicReference<List<?>> places = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        Object listener = Proxy.newProxyInstance(callback.getClassLoader(), new Class<?>[]{callback},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                    places.set((List<?>) args[1]);
                    finished.countDown();
                    return null;
                });
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Object lookup = search.getConstructor(Context.class, callback).newInstance(context, listener);
                search.getMethod("a", query.getClass()).invoke(lookup, query);
            } catch (Exception error) {
                failure.set(error);
                finished.countDown();
            }
        });
        try {
            if (!finished.await(20, TimeUnit.SECONDS)) throw new IOException("Google Photos timed out during place search");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Google Photos place search was interrupted", error);
        }
        if (failure.get() != null) throw failure.get();
        return places.get();
    }

    private static boolean covers(Object place, double latitude, double longitude) throws Exception {
        Object viewport = get(place, "c");
        Object southwest = get(viewport, "c");
        Object northeast = get(viewport, "d");
        if (southwest != null && northeast != null) {
            return contains(latitude, longitude, (int) get(southwest, "c") / 1e7, (int) get(southwest, "d") / 1e7,
                    (int) get(northeast, "c") / 1e7, (int) get(northeast, "d") / 1e7);
        }
        Object centre = get(place, "a");
        if (centre == null) return false;
        float[] distance = new float[1];
        Location.distanceBetween(latitude, longitude, (double) get(centre, "a"), (double) get(centre, "b"), distance);
        return distance[0] <= 100;
    }

    static boolean contains(double latitude, double longitude, double south, double west, double north, double east) {
        return latitude >= south && latitude <= north
                && (west <= east ? longitude >= west && longitude <= east : longitude >= west || longitude <= east);
    }

    private static Object locationEdit(Object place, double latitude, double longitude) throws Exception {
        Class<?> placeClass = place.getClass();
        String placeId = (String) placeClass.getMethod("c").invoke(place);
        if (placeId.isEmpty()) throw new IOException("Google Photos did not provide a place ID");
        String label = name(place);
        Object type = Class.forName("anpm").getMethod("a", List.class).invoke(null, get(place, "b"));
        Object display = message("cpjp", 5, label, get(type, "j"));
        int latitudeE7 = (int) Math.round(latitude * 1e7);
        int longitudeE7 = (int) Math.round(longitude * 1e7);
        Object point = message("cpjq", 3, latitudeE7, longitudeE7);
        Object viewport = get(place, "c");
        boolean hasViewport = get(viewport, "c") != null && get(viewport, "d") != null;
        return message("cpgj", hasViewport ? 31 : 27, 2, point, hasViewport ? viewport : null, display, placeId);
    }

    private static Object editRequest(Context context, String copyKey, Object location) throws Exception {
        Object key = message("cpke", 2, null, copyKey);
        Object edit = builder("csml");
        fill(edit, 3, key, location);
        Object request = builder("csmm");
        Class<?> clientInfo = Class.forName("aopr");
        fill(request, 2, null, clientInfo.getMethod("m").invoke(service(context, clientInfo)));
        request.getClass().getMethod("cK", Class.forName("cqun")).invoke(request, edit);
        return build(request);
    }

    private static Object service(Context context, Class<?> type) throws Exception {
        return Class.forName("cfhm").getMethod("e", Context.class, Class.class).invoke(null, context, type);
    }

    private static Object get(Object object, String field) throws Exception {
        return PhotosInternals.field(object.getClass(), field).get(object);
    }

    private static Object builder(String message) throws Exception {
        Class<?> type = Class.forName(message);
        return type.getMethod("createBuilder").invoke(PhotosInternals.field(type, "a").get(null));
    }

    private static Object message(String type, int presence, Object... fields) throws Exception {
        Object builder = builder(type);
        fill(builder, presence, fields);
        return build(builder);
    }

    private static void fill(Object builder, int presence, Object... fields) throws Exception {
        builder.getClass().getMethod("D").invoke(builder);
        Object value = get(builder, "b");
        PhotosInternals.set(value, "b", presence);
        for (int i = 0; i < fields.length; i++) {
            if (fields[i] != null) PhotosInternals.set(value, Character.toString((char) ('c' + i)), fields[i]);
        }
    }

    private static Object build(Object builder) throws Exception {
        return builder.getClass().getMethod("B").invoke(builder);
    }

    private static Object await(Future<?> result, String operation) throws Exception {
        try {
            return result.get(20, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            result.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Google Photos " + operation + " was interrupted", error);
        } catch (TimeoutException error) {
            result.cancel(true);
            throw new IOException("Google Photos timed out during " + operation, error);
        }
    }

    private static Object objectMethod(Object proxy, java.lang.reflect.Method method, Object[] args) {
        switch (method.getName()) {
            case "equals": return proxy == args[0];
            case "hashCode": return System.identityHashCode(proxy);
            default: return proxy.getClass().getName();
        }
    }
}
