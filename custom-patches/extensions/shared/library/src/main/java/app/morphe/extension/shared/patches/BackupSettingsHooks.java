package app.morphe.extension.shared.patches;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.Environment;
import android.provider.MediaStore;
import app.morphe.extension.shared.Logger;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Bytecode hooks and initializers for default Google Photos backup settings.
 *
 * Guarantees by default on fresh install or upgrade:
 * 1. Daily data cap = Long.MAX_VALUE (Unlimited mobile data)
 * 2. Back up videos over data = true
 * 3. Back up while roaming = true
 * 4. Back up photos over data = true
 * 5. Device Camera folder is checked and automatically included in backup.
 * 6. Every folder under DCIM (Screenshots, Instagram, ...) is automatically
 *    included in backup by default.
 * 7. Preserves any manual changes the user makes in the UI: a folder the user
 *    turns off is never turned back on by this patch — only genuinely new
 *    DCIM folders are added later.
 */
public final class BackupSettingsHooks {
    private BackupSettingsHooks() {}

    private static final String BACKUP_PREFS_FILE = "photos.backup.backup_prefs";
    private static final String KEY_APPLIED = "morphe_backup_defaults_applied_v8";

    // Preference keys from APK disassembly (rzs enum)
    private static final String KEY_DAILY_DATA_CAP = "backup_prefs_daily_data_cap";
    private static final String KEY_USE_UNRESTRICTED_DATA = "use_unrestricted_data";
    private static final String KEY_HAS_UNRESTRICTED_DATA_OPTIONS = "has_unrestricted_data_options";
    private static final String KEY_BACKUP_WHEN_ROAMING = "backup_prefs_backup_when_roaming";
    private static final String KEY_USE_DATA_FOR_PHOTOS = "backup_prefs_use_data_for_photos";
    private static final String KEY_USE_DATA_FOR_VIDEOS = "backup_prefs_use_data_for_videos";
    private static final String KEY_LOCAL_BACKUP_FOLDERS = "photos.backup.backup_local_folders";
    // Bucket IDs this patch has auto-added so far. A folder the user turns off
    // stays in this set, so it is never re-added — only folders discovered
    // for the first time are added.
    private static final String KEY_AUTO_ADDED_FOLDERS = "morphe_auto_added_folders";

    // Pre-calculated bucket IDs for common Android /DCIM/Camera paths
    private static final Set<String> KNOWN_CAMERA_BUCKET_IDS = new HashSet<>();
    static {
        KNOWN_CAMERA_BUCKET_IDS.add("-1739773001"); // /storage/emulated/0/dcim/camera
        KNOWN_CAMERA_BUCKET_IDS.add("-1220927529"); // /storage/emulated/0/DCIM/Camera
        KNOWN_CAMERA_BUCKET_IDS.add("866175794");   // /sdcard/DCIM/Camera
        KNOWN_CAMERA_BUCKET_IDS.add("347330322");   // /sdcard/dcim/camera
        KNOWN_CAMERA_BUCKET_IDS.add("571434596");   // /storage/self/primary/DCIM/Camera
        KNOWN_CAMERA_BUCKET_IDS.add("52589124");    // /storage/self/primary/dcim/camera
        KNOWN_CAMERA_BUCKET_IDS.add("-847176570");  // /storage/emulated/legacy/DCIM/Camera
        KNOWN_CAMERA_BUCKET_IDS.add("-1366022042"); // /storage/emulated/legacy/dcim/camera
    }

    /**
     * Resolves all known and device-specific MediaStore bucket IDs for the Camera folder.
     */
    public static Set<String> resolveCameraBucketIds(Context context) {
        Set<String> set = new HashSet<>(KNOWN_CAMERA_BUCKET_IDS);
        if (context == null) return set;

        try {
            File dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
            if (dcim != null) {
                File cam = new File(dcim, "Camera");
                set.add(String.valueOf(cam.getAbsolutePath().hashCode()));
                set.add(String.valueOf(cam.getAbsolutePath().toLowerCase(Locale.US).hashCode()));
            }
        } catch (Throwable ignored) {}

        try {
            ContentResolver cr = context.getContentResolver();
            if (cr != null) {
                try (Cursor cursor = cr.query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        new String[] { MediaStore.Images.Media.BUCKET_ID },
                        MediaStore.Images.Media.BUCKET_DISPLAY_NAME + " = ? COLLATE NOCASE",
                        new String[] { "Camera" },
                        null)) {
                    if (cursor != null) {
                        int col = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_ID);
                        while (cursor.moveToNext()) {
                            String bId = cursor.getString(col);
                            if (bId != null && !bId.isEmpty()) {
                                set.add(bId);
                            }
                        }
                    }
                }

                try (Cursor cursor = cr.query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        new String[] { MediaStore.Video.Media.BUCKET_ID },
                        MediaStore.Video.Media.BUCKET_DISPLAY_NAME + " = ? COLLATE NOCASE",
                        new String[] { "Camera" },
                        null)) {
                    if (cursor != null) {
                        int col = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_ID);
                        while (cursor.moveToNext()) {
                            String bId = cursor.getString(col);
                            if (bId != null && !bId.isEmpty()) {
                                set.add(bId);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        return set;
    }

    /**
     * Resolves MediaStore bucket IDs for every folder under DCIM that currently
     * holds photos or videos (DCIM/Camera, DCIM/Screenshots, DCIM/Instagram, ...).
     * Uses RELATIVE_PATH, so no filesystem listing is needed (scoped-storage safe).
     * A folder with no media yet has no bucket ID — nothing to back up until
     * media appears; it is picked up automatically on the next call.
     */
    public static Set<String> resolveDcimBucketIds(Context context) {
        Set<String> set = new HashSet<>();
        if (context == null) return set;
        try {
            ContentResolver cr = context.getContentResolver();
            if (cr == null) return set;
            String selection = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
            String[] args = new String[] { "DCIM/%" };
            try (Cursor cursor = cr.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[] { MediaStore.Images.Media.BUCKET_ID },
                    selection, args, null)) {
                if (cursor != null) {
                    int col = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_ID);
                    if (col >= 0) {
                        while (cursor.moveToNext()) {
                            String bId = cursor.getString(col);
                            if (bId != null && !bId.isEmpty()) {
                                set.add(bId);
                            }
                        }
                    }
                }
            }
            try (Cursor cursor = cr.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[] { MediaStore.Video.Media.BUCKET_ID },
                    selection, args, null)) {
                if (cursor != null) {
                    int col = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_ID);
                    if (col >= 0) {
                        while (cursor.moveToNext()) {
                            String bId = cursor.getString(col);
                            if (bId != null && !bId.isEmpty()) {
                                set.add(bId);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return set;
    }

    /**
     * Called in BackupPreferences.Builder.<init>() to set default values for mobile data.
     */
    public static void initBackupPreferencesBuilder(Object builder) {
        if (builder == null) return;
        try {
            Class<?> clazz = builder.getClass();
            setFieldSilently(clazz, builder, "b", boolean.class, true); // has_unrestricted_data_options
            setFieldSilently(clazz, builder, "c", boolean.class, true); // use_unrestricted_data
            setFieldSilently(clazz, builder, "d", boolean.class, true); // use_data_for_photos
            setFieldSilently(clazz, builder, "e", boolean.class, true); // use_data_for_videos
            setFieldSilently(clazz, builder, "g", boolean.class, true); // backup_when_roaming
            setFieldSilently(clazz, builder, "f", long.class, Long.MAX_VALUE); // daily_data_cap
        } catch (Throwable t) {
            Logger.printException(() -> "Morphe: Error in initBackupPreferencesBuilder", t);
        }
    }

    /**
     * Seeds the default backup settings into SharedPreferences.
     */
    public static void seedDefaults(Context context) {
        if (context == null) return;
        try {
            SharedPreferences prefs = context.getSharedPreferences(BACKUP_PREFS_FILE, Context.MODE_PRIVATE);
            if (prefs.getBoolean(KEY_APPLIED, false)) {
                return;
            }

            Set<String> cameraBuckets = resolveCameraBucketIds(context);
            Set<String> dcimBuckets = resolveDcimBucketIds(context);
            Set<String> existingFolders = prefs.getStringSet(KEY_LOCAL_BACKUP_FOLDERS, null);
            Set<String> mergedFolders = new HashSet<>(cameraBuckets);
            mergedFolders.addAll(dcimBuckets);
            if (existingFolders != null) {
                mergedFolders.addAll(existingFolders);
            }
            // Remember everything this patch auto-added, so later runs only add
            // genuinely new folders and never re-add one the user removed.
            Set<String> autoAdded = new HashSet<>(cameraBuckets);
            autoAdded.addAll(dcimBuckets);

            SharedPreferences.Editor editor = prefs.edit();
            editor.putLong(KEY_DAILY_DATA_CAP, Long.MAX_VALUE);
            editor.putBoolean(KEY_USE_UNRESTRICTED_DATA, true);
            editor.putBoolean(KEY_HAS_UNRESTRICTED_DATA_OPTIONS, true);
            editor.putBoolean(KEY_BACKUP_WHEN_ROAMING, true);
            editor.putBoolean(KEY_USE_DATA_FOR_PHOTOS, true);
            editor.putBoolean(KEY_USE_DATA_FOR_VIDEOS, true);
            editor.putStringSet(KEY_LOCAL_BACKUP_FOLDERS, mergedFolders);
            editor.putStringSet(KEY_AUTO_ADDED_FOLDERS, autoAdded);
            editor.putBoolean(KEY_APPLIED, true);
            editor.commit(); // Synchronous commit to ensure immediate visibility

            Logger.printInfo(() -> "Morphe: Seeded backup defaults (Unlimited, Roaming, Photos+Videos, Camera+DCIM folders: " + mergedFolders.size() + ")");
        } catch (Throwable t) {
            Logger.printException(() -> "Morphe: Failed to seed backup defaults", t);
        }
    }

    /**
     * Hooked in BackupPreferencesStore.c() before return. Ensures default settings are present.
     */
    public static void wrapBackupPreferences(Object rzuObj, Object rzvStore) {
        if (rzuObj == null || rzvStore == null) return;
        try {
            Context context = getContextFromStore(rzvStore);
            if (context == null) return;

            SharedPreferences prefs = context.getSharedPreferences(BACKUP_PREFS_FILE, Context.MODE_PRIVATE);
            boolean defaultsApplied = prefs.getBoolean(KEY_APPLIED, false);

            Set<String> cameraBuckets = resolveCameraBucketIds(context);
            Set<String> dcimBuckets = resolveDcimBucketIds(context);
            Set<String> existingFolders = prefs.getStringSet(KEY_LOCAL_BACKUP_FOLDERS, null);
            Set<String> autoAdded = prefs.getStringSet(KEY_AUTO_ADDED_FOLDERS, null);
            if (autoAdded == null) {
                autoAdded = new HashSet<>();
            }

            // Only folders discovered for the first time are new. A folder the
            // user turned off is already in autoAdded, so it is never re-added.
            Set<String> newBuckets = new HashSet<>(dcimBuckets);
            newBuckets.removeAll(autoAdded);

            Set<String> mergedFolders = new HashSet<>(cameraBuckets);
            mergedFolders.addAll(newBuckets);
            if (existingFolders != null) {
                mergedFolders.addAll(existingFolders);
            }

            if (!defaultsApplied || !prefs.getBoolean(KEY_USE_DATA_FOR_PHOTOS, false) || !newBuckets.isEmpty()) {
                Set<String> newAutoAdded = new HashSet<>(autoAdded);
                newAutoAdded.addAll(cameraBuckets);
                newAutoAdded.addAll(dcimBuckets);

                SharedPreferences.Editor editor = prefs.edit();
                editor.putLong(KEY_DAILY_DATA_CAP, Long.MAX_VALUE);
                editor.putBoolean(KEY_USE_UNRESTRICTED_DATA, true);
                editor.putBoolean(KEY_HAS_UNRESTRICTED_DATA_OPTIONS, true);
                editor.putBoolean(KEY_BACKUP_WHEN_ROAMING, true);
                editor.putBoolean(KEY_USE_DATA_FOR_PHOTOS, true);
                editor.putBoolean(KEY_USE_DATA_FOR_VIDEOS, true);
                editor.putStringSet(KEY_LOCAL_BACKUP_FOLDERS, mergedFolders);
                editor.putStringSet(KEY_AUTO_ADDED_FOLDERS, newAutoAdded);
                editor.putBoolean(KEY_APPLIED, true);
                editor.commit();
            }

            Class<?> rzuClass = rzuObj.getClass();

            // Read effective values from SharedPreferences (with true/Unlimited as defaults)
            boolean useDataForPhotos = prefs.getBoolean(KEY_USE_DATA_FOR_PHOTOS, true);
            boolean useDataForVideos = prefs.getBoolean(KEY_USE_DATA_FOR_VIDEOS, true);
            boolean backupWhenRoaming = prefs.getBoolean(KEY_BACKUP_WHEN_ROAMING, true);
            long dataCap = prefs.getLong(KEY_DAILY_DATA_CAP, Long.MAX_VALUE);
            if (dataCap <= 0) {
                dataCap = Long.MAX_VALUE;
            }

            // Always enforce active fields on the in-memory rzuObj
            setFieldSilently(rzuClass, rzuObj, "c", boolean.class, true);
            setFieldSilently(rzuClass, rzuObj, "d", boolean.class, true);
            setFieldSilently(rzuClass, rzuObj, "e", boolean.class, useDataForPhotos);
            setFieldSilently(rzuClass, rzuObj, "f", boolean.class, useDataForVideos);
            setFieldSilently(rzuClass, rzuObj, "g", long.class, dataCap);
            setFieldSilently(rzuClass, rzuObj, "h", boolean.class, backupWhenRoaming);

            // Update folder set in rzuObj.s (photos.backup.backup_local_folders)
            try {
                Class<?> immutableSetClass = rzuClass.getClassLoader().loadClass("com.google.common.collect.ImmutableSet");
                Method copyOfMethod = null;
                for (Method m : immutableSetClass.getMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) &&
                            m.getReturnType().equals(immutableSetClass) &&
                            m.getParameterTypes().length == 1 &&
                            Collection.class.isAssignableFrom(m.getParameterTypes()[0])) {
                        copyOfMethod = m;
                        break;
                    }
                }
                if (copyOfMethod != null) {
                    Object newImmutableSet = copyOfMethod.invoke(null, mergedFolders);
                    Field sField = rzuClass.getDeclaredField("s");
                    sField.setAccessible(true);
                    sField.set(rzuObj, newImmutableSet);
                }
            } catch (Throwable ignored) {}

            // Also update rzvStore.e cached field
            try {
                Field eField = rzvStore.getClass().getDeclaredField("e");
                eField.setAccessible(true);
                eField.set(rzvStore, rzuObj);
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Logger.printException(() -> "Morphe: Error in wrapBackupPreferences", t);
        }
    }

    private static Context getContextFromStore(Object rzvStore) {
        if (rzvStore == null) return null;
        try {
            Field bField = rzvStore.getClass().getDeclaredField("b");
            bField.setAccessible(true);
            Object bVal = bField.get(rzvStore);
            if (bVal instanceof Context) {
                return (Context) bVal;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void setFieldSilently(Class<?> clazz, Object target, String name, Class<?> type, Object value) {
        try {
            Field f = clazz.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Throwable ignored) {}
    }
}
