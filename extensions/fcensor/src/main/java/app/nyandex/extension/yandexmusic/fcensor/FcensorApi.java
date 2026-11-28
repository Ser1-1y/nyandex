/*
 * Copyright 2026 Nyandex contributors.
 *
 * Nyandex: Yandex Music patches for Morphe Patcher.
 * Licensed under the GNU General Public License v3.0; see LICENSE and NOTICE.
 */

package app.nyandex.extension.yandexmusic.fcensor;

import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adds the list's releases to the app's API responses, like {@code processApi} of the desktop
 * addon: removed tracks and the list's albums appear on their artists' pages.
 *
 * <p>Called by the app's backend adapter after it converts a response. Its inner Retrofit call
 * holds the request factory, which knows the endpoint template ({@code artists/{artistId}/tracks}),
 * and the call arguments, the first of which is the artist id. Field and method names of Retrofit and the
 * DTOs are obfuscated, so everything is found by type or by {@code @SerializedName}.
 */
@SuppressWarnings("unused")
public final class FcensorApi {
    private static final String ARTIST_TRACKS = "artists/{artistId}/tracks";
    private static final String ARTIST_PREFIX = "artists/{artistId}/";
    private static final String TRACKS_URL = "https://api.music.yandex.net/tracks?track-ids=";

    private static final String[] HTTP_METHODS = {"GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"};

    /** Tracks of the catalog fetched for artist pages, by id; the API object as JSON. */
    private static final Map<String, String> FETCHED = new ConcurrentHashMap<>();

    private static volatile Class<?> serializedName;
    private static volatile Method serializedNameValue;

    private FcensorApi() {
    }

    /**
     * Called by the patched Retrofit call before it builds the HTTP request from its arguments.
     *
     * <p>A removed track gets a made-up album, and the app sends track ids as {@code track:album}
     * (likes, history, queues). Yandex rejects the made-up album id, so it is cut from every
     * track id in the arguments, including those inside request bodies.
     */
    public static void request(Object call) {
        if (call == null) {
            return;
        }
        try {
            for (Field field : call.getClass().getDeclaredFields()) {
                if (field.getType() != Object[].class || Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                Object[] arguments = (Object[]) field.get(call);
                if (arguments == null) continue;
                for (int i = 0; i < arguments.length; i++) {
                    arguments[i] = withoutSyntheticAlbums(arguments[i], 0);
                }
            }
        } catch (Throwable t) {
            Log.w(Fcensor.TAG, "Cannot clean a request", t);
        }
    }

    /** The value with made-up album ids cut from its track ids; objects are fixed in place. */
    @SuppressWarnings("unchecked")
    private static Object withoutSyntheticAlbums(Object value, int depth) throws Exception {
        if (value == null || depth > 3) return value;
        if (value instanceof String) return cleanTrackId((String) value);
        if (value instanceof List) {
            List<Object> list = (List<Object>) value;
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                Object fixed = withoutSyntheticAlbums(item, depth + 1);
                if (fixed != item) {
                    try {
                        list.set(i, fixed);
                    } catch (UnsupportedOperationException ignored) {
                    }
                }
            }
            return value;
        }
        if (value instanceof java.util.Collection) {
            for (Object item : (java.util.Collection<Object>) value) withoutSyntheticAlbums(item, depth + 1);
            return value;
        }
        String name = value.getClass().getName();
        if (name.startsWith("java.") || name.startsWith("android.") || value.getClass().isEnum()
                || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        for (Class<?> type = value.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                field.setAccessible(true);
                Object current = field.get(value);
                Object fixed = withoutSyntheticAlbums(current, depth + 1);
                if (fixed != current) field.set(value, fixed);
            }
        }
        return value;
    }

    /** {@code 123:3000000000000123} becomes {@code 123}; other strings stay the same object. */
    private static String cleanTrackId(String value) {
        int colon = value.indexOf(':');
        if (colon <= 0 || value.length() - colon < 17) return value;
        String album = value.substring(colon + 1);
        try {
            if (Long.parseLong(album) > Fcensor.SYNTHETIC_ALBUM_BASE) return value.substring(0, colon);
        } catch (NumberFormatException ignored) {
        }
        return value;
    }

    /** The patched Retrofit call passes itself and the parsed {@code retrofit2.Response}. */
    public static void response(Object call, Object response) {
        if (call == null || response == null || !Fcensor.enabled()) {
            return;
        }
        try {
            // The adapter keeps Retrofit's call, which has the arguments and the request factory.
            Object inner = call;
            for (Field field : call.getClass().getDeclaredFields()) {
                if (field.getType().getName().equals("retrofit2.Call") && !Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    Object value = field.get(call);
                    if (value != null) inner = value;
                }
            }
            Object[] arguments = null;
            String template = null;
            for (Field field : inner.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                Object value = field.get(inner);
                if (value instanceof Object[]) {
                    arguments = (Object[]) value;
                } else if (value != null && template == null) {
                    template = relativeUrl(value);
                }
            }
            if (template == null || !template.startsWith(ARTIST_PREFIX) || arguments == null
                    || arguments.length == 0 || !(arguments[0] instanceof String)) {
                return;
            }
            String artistId = (String) arguments[0];
            Object body = objectField(response);
            // The backend wrapper is read by its own adapter: its result is its only Object field.
            Object result = body != null ? objectField(body) : null;
            if (result == null) {
                return;
            }
            String releases = Fcensor.artists.get(artistId);
            if (releases == null) {
                return;
            }
            JSONObject inserts = new JSONObject(releases);
            if (template.startsWith(ARTIST_TRACKS)) {
                addTracks(result, inserts.optJSONArray("tracks"));
            } else if (template.contains("albums")) {
                addAlbums(result, inserts.optJSONArray("albums"));
            }
        } catch (Throwable t) {
            Log.w(Fcensor.TAG, "Cannot add the list's releases to a response", t);
        }
    }

    /**
     * The request factory's endpoint template: the factory is the object that holds the service
     * method, and the template is its String field that is not the HTTP method.
     */
    private static String relativeUrl(Object factory) throws Exception {
        if (factory instanceof String || factory.getClass().getName().startsWith("java.")) {
            return null;
        }
        boolean holdsMethod = false;
        for (Field field : factory.getClass().getDeclaredFields()) {
            holdsMethod |= field.getType() == Method.class;
        }
        if (!holdsMethod) {
            return null;
        }
        for (Field field : factory.getClass().getDeclaredFields()) {
            if (field.getType() != String.class || Modifier.isStatic(field.getModifiers())) continue;
            field.setAccessible(true);
            String value = (String) field.get(factory);
            if (value == null || value.contains("://")) continue;
            boolean method = false;
            for (String name : HTTP_METHODS) method |= name.equals(value);
            if (!method) return value;
        }
        return null;
    }

    /** The one instance field typed Object: the body of a response, the result of the wrapper. */
    private static Object objectField(Object response) throws Exception {
        for (Field field : response.getClass().getDeclaredFields()) {
            if (field.getType() == Object.class && !Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                return field.get(response);
            }
        }
        return null;
    }

    private static void addTracks(Object page, JSONArray inserts) throws Exception {
        Field listField = jsonFieldOf(page.getClass(), "tracks");
        if (listField == null || inserts == null || inserts.length() == 0 || !firstPage(page)) {
            return;
        }
        Type itemType = itemType(listField);
        List<Object> list = mutableList(page, listField);

        List<String> present = new ArrayList<>();
        for (Object item : list) present.add(item != null ? Fcensor.dtoId(item) : null);
        List<JSONObject> missing = new ArrayList<>();
        List<String> fetch = new ArrayList<>();
        for (int i = 0; i < inserts.length(); i++) {
            JSONObject insert = inserts.getJSONObject(i);
            String id = insert.getString("id");
            if (present.contains(id)) continue;
            missing.add(insert);
            if (!isListOnly(id) && !FETCHED.containsKey(id)) fetch.add(id);
        }
        if (missing.isEmpty()) return;
        fetchTracks(fetch);

        int added = 0;
        for (JSONObject insert : missing) {
            String id = insert.getString("id");
            String json = isListOnly(id) ? Fcensor.listTrack(id, null, null).toString() : FETCHED.get(id);
            if (json == null) continue;
            Object dto = Fcensor.gsonFromJson(json, itemType);
            if (dto == null) continue;
            insertAt(list, dto, insert.has("index") ? insert.getInt("index") : -1);
            added++;
        }
        if (added > 0) {
            adjustPager(page, added, list.size());
            Log.i(Fcensor.TAG, "Added " + added + " track(s) to an artist page");
        }
    }

    private static void addAlbums(Object page, JSONArray inserts) throws Exception {
        Field listField = jsonFieldOf(page.getClass(), "albums");
        if (listField == null || inserts == null || inserts.length() == 0 || !firstPage(page)) {
            return;
        }
        Type itemType = itemType(listField);
        List<Object> list = mutableList(page, listField);
        List<String> present = new ArrayList<>();
        for (Object item : list) present.add(item != null ? Fcensor.dtoId(item) : null);

        int added = 0;
        for (int i = 0; i < inserts.length(); i++) {
            JSONObject insert = inserts.getJSONObject(i);
            String id = insert.getString("id");
            if (present.contains(id)) continue;
            JSONObject album = Fcensor.albumJson(id);
            if (album == null) continue;
            album.remove("volumes");
            Object dto = Fcensor.gsonFromJson(album.toString(), itemType);
            if (dto == null) continue;
            insertAt(list, dto, insert.has("index") ? insert.getInt("index") : 0);
            added++;
        }
        if (added > 0) {
            adjustPager(page, added, list.size());
            Log.i(Fcensor.TAG, "Added " + added + " album(s) to an artist page");
        }
    }

    /** Ids from the list's own ranges, which the catalog does not have. */
    private static boolean isListOnly(String id) {
        try {
            return Long.parseLong(id) >= 600_000_000_000_000L;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /** The API's track objects of catalog tracks, fetched once per id, like the desktop addon. */
    private static void fetchTracks(List<String> ids) throws Exception {
        for (int start = 0; start < ids.size(); start += 50) {
            List<String> chunk = ids.subList(start, Math.min(ids.size(), start + 50));
            String body = Fcensor.httpGet(TRACKS_URL + URLEncoder.encode(TextUtils.join(",", chunk), "UTF-8"));
            if (body == null) return;
            JSONArray result = new JSONObject(body).optJSONArray("result");
            for (int i = 0; result != null && i < result.length(); i++) {
                JSONObject track = result.optJSONObject(i);
                if (track != null && track.has("id")) FETCHED.put(track.getString("id"), track.toString());
            }
        }
    }

    /** Like the desktop addon: a negative index counts from the end, -1 appends. */
    private static void insertAt(List<Object> list, Object item, int index) {
        int i = index < 0 ? list.size() + index + 1 : index;
        list.add(Math.max(0, Math.min(list.size(), i)), item);
    }

    /** Only the first page gets the inserts; a page without a pager is the whole list. */
    private static boolean firstPage(Object page) throws Exception {
        Object pager = jsonField(page, "pager");
        if (pager == null) return true;
        Object number = jsonField(pager, "page");
        return !(number instanceof Number) || ((Number) number).intValue() == 0;
    }

    /**
     * Counts the inserts in the total, so the app still loads every page of the server's list.
     * The page size stays: the app computes the next page from it, and a changed size makes it
     * request pages that never line up, without end.
     */
    private static void adjustPager(Object page, int added, int size) throws Exception {
        Object pager = jsonField(page, "pager");
        if (pager == null) return;
        Field total = jsonFieldOf(pager.getClass(), "total");
        if (total != null) {
            Object value = total.get(pager);
            if (value instanceof Number) total.set(pager, box(total.getType(), ((Number) value).intValue() + added));
        }
    }

    private static Object box(Class<?> type, int value) {
        return type == Long.class || type == long.class ? (Object) (long) value : (Object) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> mutableList(Object owner, Field field) throws Exception {
        Object value = field.get(owner);
        List<Object> list = value instanceof List ? new ArrayList<>((List<Object>) value) : new ArrayList<>();
        field.set(owner, list);
        return list;
    }

    private static Type itemType(Field field) {
        Type type = field.getGenericType();
        if (type instanceof ParameterizedType) {
            Type[] arguments = ((ParameterizedType) type).getActualTypeArguments();
            if (arguments.length == 1) return arguments[0];
        }
        throw new IllegalStateException("No item type for " + field);
    }

    private static Object jsonField(Object owner, String name) throws Exception {
        Field field = jsonFieldOf(owner.getClass(), name);
        return field != null ? field.get(owner) : null;
    }

    private static final Map<String, Field> FIELDS = new ConcurrentHashMap<>();
    private static final Field NONE;

    static {
        try {
            NONE = FcensorApi.class.getDeclaredField("FETCHED");
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The field of a class with the given JSON name, cached per class and name. */
    @SuppressWarnings("unchecked")
    private static Field jsonFieldOf(Class<?> type, String name) throws Exception {
        String key = type.getName() + '#' + name;
        Field cached = FIELDS.get(key);
        if (cached != null) return cached == NONE ? null : cached;
        if (serializedName == null) {
            serializedName = Class.forName("com.google.gson.annotations.SerializedName");
            serializedNameValue = serializedName.getMethod("value");
        }
        Field found = null;
        for (Class<?> current = type; current != null && found == null; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                Annotation annotation = field.getAnnotation((Class<? extends Annotation>) serializedName);
                if (annotation != null && name.equals(serializedNameValue.invoke(annotation))) {
                    field.setAccessible(true);
                    found = field;
                    break;
                }
            }
        }
        // Builds that keep the DTO field names have no annotations: Gson uses the names.
        for (Class<?> current = type; current != null && found == null; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (field.getName().equals(name) && !Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    found = field;
                    break;
                }
            }
        }
        FIELDS.put(key, found != null ? found : NONE);
        return found;
    }
}
