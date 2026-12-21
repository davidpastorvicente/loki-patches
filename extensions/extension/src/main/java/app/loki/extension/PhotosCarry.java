/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.loki.extension;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reads synced library metadata. Any unsupported write or uncertain verification keeps the original. */
public final class PhotosCarry {
    // Google Photos uses the same persisted type for private and shared albums.
    private static final int ALBUM_TYPE = 1;
    /** Partner sharing uses these envelopes; Photos itself does not treat them as albums. */
    private static final Set<String> PARTNER_SHARING = new HashSet<>(Arrays.asList(
            "photos_from_partner_album_media_key", "shared_with_partner_media_key"));
    private static final int REMOTE = 1, SHARED = 2, MEMBERSHIP = 4;

    private PhotosCarry() {
    }

    public static final class Album {
        public final String key;
        public final String name;
        final boolean shared;
        final boolean regular;

        Album(String key, String name, boolean shared, boolean regular) {
            this.key = key;
            this.name = name == null || name.trim().isEmpty() ? "Untitled album" : name;
            this.shared = shared;
            this.regular = regular;
        }
    }

    public static final class Metadata {
        public boolean favorite;
        private String mediaKey;
        private String remoteKey;
        String filename;
        private String description;
        private long cloudVersion;
        private boolean incompleteAlbums;
        private int unresolvedSources;
        private final Map<String, Album> albums = new LinkedHashMap<>();

        public List<Album> albums() {
            List<Album> ordered = new ArrayList<>();
            for (Album album : albums.values()) if (album.regular) ordered.add(album);
            Collections.sort(ordered, (a, b) -> a.name.compareToIgnoreCase(b.name));
            return ordered;
        }

        public boolean inAlbum(String key) {
            Album album = albums.get(key);
            return album != null && album.regular;
        }

        public boolean hasAlbums() {
            for (Album album : albums.values()) if (album.regular) return true;
            return false;
        }

        public boolean albumsIncomplete() {
            return incompleteAlbums;
        }
    }

    static Map<String, Metadata> read(SQLiteDatabase db, String key) {
        Map<String, Metadata> items = new HashMap<>();
        // A null value means Photos knows this key but it is not a visible album.
        Map<String, Album> collectionsByKey = new HashMap<>();
        Set<String> collections = PhotosLibrary.columns(db, "collections");
        Set<String> envelopes = PhotosLibrary.columns(db, "envelopes");
        String display = envelopes.contains("display_mode") ? "display_mode" : "0";
        try (Cursor c = db.rawQuery("SELECT media_key, title, type, is_hidden, " + display + " FROM envelopes", null)) {
            while (c.moveToNext()) {
                String keyValue = c.getString(0);
                String name = c.getString(1);
                Album album = c.getInt(2) == ALBUM_TYPE && c.getInt(3) == 0
                        ? new Album(keyValue, name, true, c.getInt(4) == 0 && name != null && !name.trim().isEmpty()) : null;
                collectionsByKey.put(keyValue, album);
            }
        }
        String title = collections.contains("title_text") ? "COALESCE(NULLIF(title_text, ''), title)" : "title";
        String envelope = collections.contains("associated_envelope_media_key") ? "associated_envelope_media_key" : "NULL";
        String deleted = collections.contains("is_soft_deleted") ? "is_soft_deleted" : "0";
        try (Cursor c = db.rawQuery("SELECT collection_media_key, " + title + ", " + envelope
                + ", type, is_hidden, " + deleted + " FROM collections", null)) {
            while (c.moveToNext()) {
                String keyValue = c.getString(0);
                Album album = null;
                if (c.getInt(3) == ALBUM_TYPE && c.getInt(4) == 0 && c.getInt(5) == 0) {
                    Album shared = collectionsByKey.get(c.getString(2));
                    String name = c.getString(1);
                    album = shared != null ? shared : new Album(keyValue, name, false, name != null && !name.trim().isEmpty());
                }
                collectionsByKey.put(keyValue, album);
            }
        }

        Set<String> remote = PhotosLibrary.columns(db, "remote_media");
        Set<String> media = PhotosLibrary.columns(db, "media");
        if (!remote.contains("is_favorite") && !media.contains("is_favorite")) {
            throw new IllegalStateException("Favorite state is unavailable");
        }
        String favorite = remote.contains("is_favorite") ? "r.is_favorite" : "m.is_favorite";
        String canonical = remote.contains("is_canonical") ? "r.is_canonical DESC, " : "";
        String remoteKey = remote.contains("remote_media_key")
                ? "COALESCE(NULLIF(r.remote_media_key, ''), r.media_key)" : "r.media_key";
        String version = remote.contains("version") ? "r.version" : "0";
        String filename = remote.contains("filename") ? "CASE WHEN TRIM(r.filename) <> '' THEN r.filename END" : "NULL";
        // Only the description the user typed. Photos keeps other captions separately and does not show them as one.
        String description = remote.contains("user_specified_caption") ? "r.user_specified_caption" : "NULL";
        String where = key != null ? " AND r.dedup_key = ?" : "";
        String[] args = key == null ? null : new String[]{key};
        Map<String, Metadata> byMediaKey = new HashMap<>();
        // The canonical cloud item is preferred to an album representation when targeting a write.
        try (Cursor c = db.rawQuery("SELECT r.dedup_key, r.media_key, " + remoteKey + ", r.collection_id, "
                + favorite + ", " + version + ", " + filename + ", " + description
                + " FROM remote_media r LEFT JOIN media m ON m.dedup_key = r.dedup_key"
                + " WHERE r.state = 0 AND COALESCE(r.trash_timestamp, 0) = 0" + where
                + " ORDER BY " + canonical + "(NULLIF(r.collection_id, '') IS NULL) DESC, r._id ASC", args)) {
            while (c.moveToNext()) {
                String dedupKey = c.getString(0);
                Metadata item = items.get(dedupKey);
                if (item == null) {
                    item = new Metadata();
                    items.put(dedupKey, item);
                }
                if (item.mediaKey == null) {
                    item.mediaKey = c.getString(1);
                    item.remoteKey = c.getString(2);
                    item.cloudVersion = c.getLong(5);
                    item.description = c.getString(7);
                }
                if (item.filename == null) item.filename = c.getString(6);
                item.favorite |= c.getInt(4) != 0;
                putAlbum(item, collectionsByKey, c.getString(3), REMOTE);
                byMediaKey.put(c.getString(1), item);
                byMediaKey.put(c.getString(2), item);
            }
        }
        // Another member's entry in a shared album does not put your separate library copy in that album, even when
        // both have the same content. Rows whose contributor or viewer is unknown are still counted.
        Set<String> sharedColumns = PhotosLibrary.columns(db, "shared_media");
        boolean knownOwners = sharedColumns.contains("owner_media_key") && envelopes.contains("viewer_actor_id");
        String others = knownOwners ? "NULLIF(s.owner_media_key, '') IS NOT NULL AND NULLIF(e.viewer_actor_id, '') IS NOT NULL"
                + " AND s.owner_media_key <> e.viewer_actor_id" : "0";
        try (Cursor c = db.rawQuery("SELECT s.dedup_key, s.media_key, s.collection_id, " + others + " FROM shared_media s"
                + (knownOwners ? " LEFT JOIN envelopes e ON e.media_key = s.collection_id" : "")
                + " WHERE s.state = 0" + (key == null ? "" : " AND s.dedup_key = ?"), args)) {
            while (c.moveToNext()) {
                Metadata item = items.get(c.getString(0));
                if (item == null || c.getInt(3) != 0) continue;
                putAlbum(item, collectionsByKey, c.getString(2), SHARED);
                byMediaKey.put(c.getString(1), item);
            }
        }
        if (key == null) {
            try (Cursor c = db.rawQuery("SELECT canonical_id, collection_id FROM item_collection_data", null)) {
                while (c.moveToNext()) {
                    Metadata item = byMediaKey.get(c.getString(0));
                    if (item != null) putAlbum(item, collectionsByKey, c.getString(1), MEMBERSHIP);
                }
            }
        } else {
            for (Map.Entry<String, Metadata> entry : byMediaKey.entrySet()) {
                if (entry.getKey() == null) continue;
                try (Cursor c = db.rawQuery("SELECT collection_id FROM item_collection_data WHERE canonical_id = ?",
                        new String[]{entry.getKey()})) {
                    while (c.moveToNext()) putAlbum(entry.getValue(), collectionsByKey, c.getString(0), MEMBERSHIP);
                }
            }
        }
        return items;
    }

    private static void putAlbum(Metadata item, Map<String, Album> albums, String key, int source) {
        if (key == null || key.trim().isEmpty() || PARTNER_SHARING.contains(key)) return;
        Album album = albums.get(key);
        if (album == null) {
            if (!albums.containsKey(key)) {
                // Cloud media includes references outside the album catalog. Only a dangling
                // reference in a sharing or membership table makes album membership uncertain.
                if (source != REMOTE) item.incompleteAlbums = true;
                item.unresolvedSources |= source;
            }
            return;
        }
        item.albums.put(album.key, album);
    }

    static boolean matches(Context context, int account, String original, String copy, long previousFavoriteVersion) {
        try (SQLiteDatabase db = PhotosFreeMove.open(context, account)) {
            Metadata source = requireItem(db, original);
            Metadata replacement = requireItem(db, copy);
            if (source.incompleteAlbums) throw new IllegalStateException("Some original album memberships could not be resolved");
            return (!source.favorite || (replacement.favorite && replacement.cloudVersion > previousFavoriteVersion))
                    && albumsToRestore(db, original, source, replacement).isEmpty();
        }
    }

    static Long favoriteVersionToReplace(Context context, int account, String original, String copy) {
        try (SQLiteDatabase db = PhotosFreeMove.open(context, account)) {
            Metadata source = requireItem(db, original);
            Metadata replacement = requireItem(db, copy);
            if (!source.favorite || replacement.favorite) return null;
            if (replacement.cloudVersion <= 0) throw new IllegalStateException("No cloud version to verify the favourite write");
            return replacement.cloudVersion;
        }
    }

    static final class DescriptionChange {
        final String remoteKey;
        final String before;
        final String after;
        final long cloudVersion;

        DescriptionChange(Metadata replacement, String description) {
            remoteKey = replacement.remoteKey;
            before = replacement.description;
            after = description;
            cloudVersion = replacement.cloudVersion;
        }
    }

    static DescriptionChange descriptionChange(Context context, int account, String original, String copy) {
        try (SQLiteDatabase db = PhotosFreeMove.open(context, account)) {
            if (!PhotosLibrary.columns(db, "remote_media").contains("user_specified_caption")) {
                throw new IllegalStateException("Google Photos descriptions are unavailable");
            }
            Metadata source = requireItem(db, original);
            Metadata replacement = requireItem(db, copy);
            return new DescriptionChange(replacement, source.description);
        }
    }

    static String checkOriginal(Context context, int account, String original) {
        try (SQLiteDatabase db = PhotosFreeMove.open(context, account)) {
            Metadata source = requireItem(db, original);
            if (source.incompleteAlbums) throw new IllegalStateException("Some original album memberships could not be resolved");
            for (Album album : source.albums.values()) {
                if (!album.regular) throw new IllegalStateException("Original is in an item share or special collection; original kept");
            }
            return source.filename;
        }
    }

    static void restoreAlbums(Context context, int account, String original, String copy) throws Exception {
        Metadata replacement;
        List<Album> albums;
        try (SQLiteDatabase db = PhotosFreeMove.open(context, account)) {
            Metadata source = requireItem(db, original);
            replacement = requireItem(db, copy);
            albums = albumsToRestore(db, original, source, replacement);
        }
        for (Album album : albums) {
            if (!album.regular) throw new IllegalStateException("A sharing-only collection cannot be restored automatically");
            PhotosInternals.addCopyToAlbum(context, account, album.key,
                    album.shared ? replacement.remoteKey : replacement.mediaKey, album.shared);
        }
    }

    private static List<Album> albumsToRestore(SQLiteDatabase db, String original, Metadata source, Metadata replacement) {
        Map<String, Album> missing = new LinkedHashMap<>(source.albums);
        missing.keySet().removeAll(replacement.albums.keySet());
        boolean sharedAlbumMissing = false;
        for (Album album : missing.values()) sharedAlbumMissing |= album.shared && album.regular;
        if (sharedAlbumMissing) {
            Set<String> shared = PhotosLibrary.columns(db, "shared_media");
            Set<String> envelopes = PhotosLibrary.columns(db, "envelopes");
            if (shared.contains("owner_media_key") && shared.contains("is_hidden") && envelopes.contains("viewer_actor_id")) {
                // Photos' shared-media owner and envelope viewer are actor IDs. A different actor's live,
                // visible row with the original dedup key survives trashing the viewer's library copy.
                String alive = shared.contains("trash_timestamp") ? " AND COALESCE(s.trash_timestamp, 0) = 0" : "";
                try (Cursor c = db.rawQuery("SELECT s.collection_id FROM shared_media s"
                        + " JOIN envelopes e ON e.media_key = s.collection_id"
                        + " WHERE s.dedup_key = ? AND s.state = 0 AND s.is_hidden = 0" + alive
                        + " AND NULLIF(s.owner_media_key, '') IS NOT NULL AND NULLIF(e.viewer_actor_id, '') IS NOT NULL"
                        + " AND s.owner_media_key <> e.viewer_actor_id", new String[]{original})) {
                    while (c.moveToNext()) {
                        String key = c.getString(0);
                        Album album = missing.get(key);
                        if (album != null && album.shared && album.regular) missing.remove(key);
                    }
                }
            }
        }
        return new ArrayList<>(missing.values());
    }

    private static Metadata requireItem(SQLiteDatabase db, String key) {
        Metadata result = read(db, key).get(key);
        if (result == null || result.mediaKey == null) throw new IllegalStateException("Cloud metadata is unavailable");
        return result;
    }

    /** Reports unresolved memberships and records for untitled or sharing-only collections. */
    public static String diagnostics(Context context, List<PhotosLibrary.Item> items) {
        Map<Integer, Map<String, List<PhotosLibrary.Item>>> accounts = new java.util.TreeMap<>();
        Map<String, String> labels = new java.util.TreeMap<>();
        String[] sources = {"remote_media", "shared_media", "item_collection_data"};
        int[] unresolved = new int[sources.length];
        int missing = 0;
        int unavailable = 0;
        for (PhotosLibrary.Item item : items) {
            if (item.metadata == null) {
                unavailable++;
                continue;
            }
            if (item.metadata.incompleteAlbums) missing++;
            for (int i = 0; i < sources.length; i++) if ((item.metadata.unresolvedSources & (1 << i)) != 0) unresolved[i]++;
            for (Album album : item.metadata.albums.values()) {
                if (album.regular) continue;
                labels.put(album.key, album.name);
                Map<String, List<PhotosLibrary.Item>> files = accounts.get(item.account);
                if (files == null) {
                    files = new HashMap<>();
                    accounts.put(item.account, files);
                }
                List<PhotosLibrary.Item> charged = files.get(album.key);
                if (charged == null) {
                    charged = new ArrayList<>();
                    files.put(album.key, charged);
                }
                charged.add(item);
            }
        }
        StringBuilder report = new StringBuilder("Loki charged-items album diagnostics\n"
                + "Local Google Photos records only. Includes file names and dates, but no account names, album IDs, URLs or photo contents.\n"
                + "A title of <NULL> or \"\" explains Loki's Untitled album label.\n");
        report.append("\nCharged items with unresolved album membership: ").append(missing)
                .append('/').append(items.size()).append('\n');
        report.append("Charged items whose metadata could not be read: ").append(unavailable).append('\n');
        for (int i = 0; i < sources.length; i++) {
            report.append("  ").append(sources[i]).append(" unmatched references: ").append(unresolved[i]).append(" items\n");
        }
        report.append("Unmatched remote_media references alone do not indicate album membership.\n");
        if (labels.isEmpty()) report.append("No untitled or sharing-only collections found for the charged items.\n");
        int untitled = 0;
        for (Map.Entry<String, String> label : labels.entrySet()) {
            if ("Untitled album".equals(label.getValue())) label.setValue("Untitled album (" + (++untitled) + ")");
        }
        for (Map.Entry<Integer, Map<String, List<PhotosLibrary.Item>>> account : accounts.entrySet()) {
            report.append("\nAccount slot ").append(account.getKey()).append('\n');
            try (SQLiteDatabase db = PhotosFreeMove.open(context, account.getKey())) {
                diagnosticRows(db, report, labels, account.getValue(), "collections", "collection_media_key",
                        "associated_envelope_media_key", "title_text", "title", "type", "is_hidden", "is_soft_deleted",
                        "composition_state2", "ongoing_collection_type", "ongoing_state", "display_mode", "audience", "total_items");
                diagnosticRows(db, report, labels, account.getValue(), "envelopes", "media_key", null,
                        "title", "type", "is_hidden", "is_joined", "show_in_sharing_tab", "can_link_share",
                        "is_collaborative", "ongoing_collection_type", "display_mode", "total_item_count");
            } catch (RuntimeException error) {
                report.append("Could not read album records for this account.\n");
            }
        }
        return report.toString();
    }

    private static void diagnosticRows(SQLiteDatabase db, StringBuilder report, Map<String, String> labels,
                                        Map<String, List<PhotosLibrary.Item>> files,
                                       String table, String keyColumn, String aliasColumn,
                                       String... fields) {
        Set<String> columns = PhotosLibrary.columns(db, table);
        List<String> selected = new ArrayList<>();
        selected.add(keyColumn);
        selected.add(columns.contains(aliasColumn) ? aliasColumn : "NULL");
        for (String field : fields) if (columns.contains(field)) selected.add(field);
        try (Cursor cursor = db.rawQuery("SELECT " + String.join(", ", selected) + " FROM " + table, null)) {
            while (cursor.moveToNext()) {
                String key = cursor.getString(0);
                if (!files.containsKey(key)) key = cursor.getString(1);
                List<PhotosLibrary.Item> matches = files.get(key);
                if (matches == null) continue;
                report.append('\n').append(labels.get(key)).append(" — ").append(table)
                        .append(" (charged items: ").append(matches.size()).append(")\n");
                for (int i = 2; i < selected.size(); i++) {
                    String value = cursor.getString(i);
                    report.append("  ").append(selected.get(i)).append(": ")
                            .append(value == null ? "<NULL>" : org.json.JSONObject.quote(value)).append('\n');
                }
                diagnosticFiles(db, report, key, matches);
            }
        }
    }

    private static void diagnosticFiles(SQLiteDatabase db, StringBuilder report, String key, List<PhotosLibrary.Item> charged) {
        report.append("  Charged files in Loki (name, date):\n");
        Set<String> seen = new java.util.HashSet<>();
        for (PhotosLibrary.Item item : charged) {
            seen.add(item.dedupKey);
            String storedName = diagnosticName(db, key, item.dedupKey);
            report.append("    ").append(org.json.JSONObject.quote(storedName != null ? storedName : item.name))
                    .append(storedName == null ? " (Loki display name)" : "").append(" — ")
                    .append(PhotosLibrary.day(item.time)).append('\n');
        }
        report.append("  Other files cached by Photos (name, date):\n");
        for (String table : new String[]{"shared_media", "remote_media"}) {
            Set<String> columns = PhotosLibrary.columns(db, table);
            if (!columns.contains("filename")) continue;
            String active = columns.contains("trash_timestamp") ? " AND COALESCE(trash_timestamp, 0) = 0" : "";
            try (Cursor cursor = db.rawQuery("SELECT dedup_key, filename, capture_timestamp FROM " + table
                    + " WHERE collection_id = ? AND state = 0" + active + " ORDER BY capture_timestamp", new String[]{key})) {
                while (cursor.moveToNext()) {
                    if (!seen.add(cursor.getString(0))) continue;
                    String name = cursor.getString(1);
                    report.append("    ").append(name == null || name.trim().isEmpty() ? "<filename unavailable>"
                            : org.json.JSONObject.quote(name)).append(" — ").append(PhotosLibrary.day(cursor.getLong(2))).append('\n');
                }
            }
        }
        if (seen.size() == charged.size()) report.append("    None found in the local cache.\n");
    }

    private static String diagnosticName(SQLiteDatabase db, String key, String dedupKey) {
        for (String table : new String[]{"shared_media", "remote_media"}) {
            if (!PhotosLibrary.columns(db, table).contains("filename")) continue;
            try (Cursor cursor = db.rawQuery("SELECT filename FROM " + table
                    + " WHERE dedup_key = ? AND state = 0 AND NULLIF(TRIM(filename), '') IS NOT NULL"
                    + " ORDER BY CASE WHEN collection_id = ? THEN 0 ELSE 1 END LIMIT 1", new String[]{dedupKey, key})) {
                if (cursor.moveToNext()) return cursor.getString(0);
            }
        }
        return null;
    }
}
