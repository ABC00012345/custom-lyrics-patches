package app.customlyrics.extension;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads local .lrc files and returns Spotify's internal lyrics model.
 *
 * <p>The patch calls {@link #lyricsFor(String)} before Spotify asks its backend for
 * lyrics. A non-null return value is an RxJava {@code Single<dei>} created entirely
 * with reflection, so this extension does not need a compile-time dependency on
 * Spotify's (obfuscated) classes.</p>
 */
public final class LyricsHook {
    private static final String TAG = "SpotifyCustomLyrics";
    private static final long MAX_FILE_SIZE = 4L * 1024L * 1024L;

    private static final Pattern TRACK_ID = Pattern.compile(
            "(?:spotify:track:|open\\.spotify\\.com/track/)([A-Za-z0-9]+)");
    private static final Pattern RAW_TRACK_ID = Pattern.compile("^[A-Za-z0-9]{22}$");
    private static final Pattern TIMESTAMP = Pattern.compile(
            "\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]");
    private static final Pattern METADATA = Pattern.compile("^\\[([A-Za-z]+):([^\\]]*)\\]");
    private static final Pattern WORD_TIMESTAMP = Pattern.compile(
            "<(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?>");
    private static final Pattern LRC_EXTENSION = Pattern.compile("(?i).*\\.(lrc|txt)$");
    private static final String LOCAL_PREFIX = "spotify:local:";

    private static final Map<String, ParsedFile> CACHE = new HashMap<>();
    private static final Object CACHE_LOCK = new Object();

    private static volatile File lyricsDir;
    private static volatile File indexFile;
    private static volatile long indexStamp = Long.MIN_VALUE;
    private static volatile Map<String, String> index = Collections.emptyMap();
    private static volatile Map<String, String> indexLower = Collections.emptyMap();

    private LyricsHook() {
    }

    /** Called from the patched Spotify Application.onCreate(). */
    public static void initialize(Context context) {
        try {
            Context app = context.getApplicationContext();
            if (app == null) {
                app = context;
            }

            File base = app.getExternalFilesDir(null);
            if (base == null) {
                base = app.getFilesDir();
            }
            File dir = new File(base, "lyrics");
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "Could not create lyrics directory: " + dir);
            }
            lyricsDir = dir;
            indexFile = new File(dir, "index.txt");
            writeReadme(dir);
            Log.i(TAG, "Custom lyrics directory: " + dir.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "Failed to initialize custom lyrics", t);
        }
    }

    /**
     * Returns true when a custom lyrics file exists for this track URI, without
     * parsing the file. Used to let Spotify's lyrics UI open for tracks (such as
     * local files) that don't advertise the has_lyrics metadata flag.
     */
    public static boolean hasLyrics(String uri) {
        try {
            Lookup lookup = parseLookup(uri);
            return lookup != null && findLyricsFile(lookup) != null;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to check custom lyrics for " + uri, t);
            return false;
        }
    }

    /**
     * Returns an RxJava Single that emits Spotify's internal lyrics model, or null
     * when this track has no custom lyrics file.
     */
    public static Object lyricsFor(String uri) {
        try {
            Lookup lookup = parseLookup(uri);
            if (lookup == null) {
                return null;
            }

            File file = findLyricsFile(lookup);
            if (file == null) {
                return null;
            }

            Object dei = getParsedModel(file);
            if (dei == null) {
                return null;
            }

            Log.i(TAG, "Using custom lyrics " + file.getName() + " for " + uri);
            return singleJust(dei);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to build custom lyrics for " + uri, t);
            return null;
        }
    }

    /**
     * Builds the data element Spotify's Now Playing scroll card uses for lyrics.
     *
     * <p>Spotify normally creates this element from lyrics it has cached for the
     * track ID. Local files have no track ID, so the cache is empty and the card is
     * never added to the scroll list even though the lyrics line below the artwork
     * works. Returning the element here lets the card render our lyrics instead.</p>
     *
     * @param track Spotify's ContextTrack (kept as Object to avoid a compile-time
     *              dependency on Spotify classes)
     * @param key   playback key passed to the card provider
     * @return an RxJava Maybe emitting the card element, or null to let Spotify
     *         continue with its normal behaviour
     */
    public static Object lyricsCardElement(Object track, String key) {
        try {
            Object wrapped = buildCard(track, key);
            return wrapped == null ? null : maybeJust(wrapped);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to build custom lyrics card", t);
            return null;
        }
    }

    /**
     * Spotify's scroll card loader (p.cl40) skips every spotify:local: track and
     * returns an empty card list. For local tracks with a custom lyrics file this
     * returns a Single containing the lyrics card instead.
     *
     * @param event the loader's input event (p.wgy: field c = track, i = playback id)
     * @return a Single of Spotify's scroll result (p.nl20), or null for native handling
     */
    public static Object scrollResultFor(Object event) {
        try {
            Object track = event.getClass().getField("c").get(event);
            String key = (String) event.getClass().getField("i").get(event);
            String uri = (String) track.getClass().getMethod("uri").invoke(track);
            if (uri == null || !uri.startsWith(LOCAL_PREFIX)) {
                return null;
            }
            Object card = buildCard(track, key == null ? "" : key);
            if (card == null) {
                return null;
            }
            Class<?> resultClass = Class.forName("p.nl20");
            Class<?> trackClass = Class.forName("com.spotify.player.model.ContextTrack");
            Constructor<?> constructor = resultClass.getDeclaredConstructor(
                    trackClass, String.class, List.class, List.class,
                    Class.forName("p.hsl1"));
            Object result = constructor.newInstance(
                    track, null, Collections.singletonList(card),
                    Collections.emptyList(), null);
            Log.i(TAG, "Providing scroll cards for local track " + uri);
            return singleJust(result);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to build scroll result for local track", t);
            return null;
        }
    }

    private static Object buildCard(Object track, String key) {
        try {
            if (track == null) {
                return null;
            }
            Class<?> trackClass = track.getClass();
            String uri = (String) trackClass.getMethod("uri").invoke(track);
            Object model = modelFor(uri);
            if (model == null) {
                return null;
            }

            Map<?, ?> metadata = (Map<?, ?>) trackClass.getMethod("metadata").invoke(track);
            String title = stringValue(metadata.get("title"));
            String image = stringValue(metadata.get("image_url"));
            String artist = artistName(metadata);

            Class<?> deiClass = Class.forName("p.dei");
            Class<?> elementClass = Class.forName("p.rsi0");
            Constructor<?> constructor = elementClass.getDeclaredConstructor(
                    deiClass, String.class, String.class, String.class, String.class, String.class);
            Object element = constructor.newInstance(model, uri, title, artist, image, key);

            // Spotify's provider wraps the element in l1t0 (see p.yd10 case 14)
            // before it reaches the scroll list; our early return skips that step.
            Object wrapped = Class.forName("p.l1t0")
                    .getDeclaredConstructor(elementClass).newInstance(element);

            Log.i(TAG, "Using custom lyrics card for " + uri);
            return wrapped;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to build custom lyrics card", t);
            return null;
        }
    }

    /**
     * RxJava's Maybe.just is renamed by Spotify's obfuscation. Try the readable
     * name first (tests and un-obfuscated builds) and then the obfuscated one.
     */
    private static Object maybeJust(Object value) throws Exception {
        Class<?> maybeClass = Class.forName("io.reactivex.rxjava3.core.Maybe");
        try {
            return maybeClass.getMethod("just", Object.class).invoke(null, value);
        } catch (NoSuchMethodException ignored) {
            for (Method method : maybeClass.getMethods()) {
                if (java.lang.reflect.Modifier.isStatic(method.getModifiers())
                        && method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == Object.class
                        && maybeClass.isAssignableFrom(method.getReturnType())) {
                    return method.invoke(null, value);
                }
            }
            throw new NoSuchMethodException("Maybe.just");
        }
    }

    private static Object modelFor(String uri) throws Exception {
        Lookup lookup = parseLookup(uri);
        if (lookup == null) {
            return null;
        }
        File file = findLyricsFile(lookup);
        if (file == null) {
            return null;
        }
        return getParsedModel(file);
    }

    private static String stringValue(Object value) {
        return value instanceof String ? (String) value : "";
    }

    private static String artistName(Map<?, ?> metadata) {
        java.util.TreeMap<String, String> artists = new java.util.TreeMap<>();
        for (Map.Entry<?, ?> entry : metadata.entrySet()) {
            Object rawKey = entry.getKey();
            Object rawValue = entry.getValue();
            if (rawKey instanceof String
                    && ((String) rawKey).startsWith("artist_name")
                    && rawValue instanceof String) {
                String value = (String) rawValue;
                if (!value.trim().isEmpty()) {
                    artists.put((String) rawKey, value);
                }
            }
        }
        StringBuilder joined = new StringBuilder();
        for (String value : artists.values()) {
            if (joined.length() > 0) {
                joined.append(", ");
            }
            joined.append(value);
        }
        return joined.toString();
    }

    // region File lookup

    private static Lookup parseLookup(String uri) {
        if (uri == null) {
            return null;
        }
        String value = uri.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.startsWith(LOCAL_PREFIX)) {
            return parseLocalLookup(value);
        }

        Matcher matcher = TRACK_ID.matcher(value);
        String trackId = matcher.find()
                ? matcher.group(1)
                : (RAW_TRACK_ID.matcher(value).matches() ? value : null);
        if (trackId == null || trackId.isEmpty()) {
            return null;
        }

        LinkedHashSet<String> keys = new LinkedHashSet<>();
        keys.add(trackId);
        keys.add("spotify:track:" + trackId);
        keys.add(value);
        LinkedHashSet<String> bases = new LinkedHashSet<>();
        bases.add(trackId);
        return new Lookup(value, trackId, false, new ArrayList<>(keys), new ArrayList<>(bases));
    }

    private static Lookup parseLocalLookup(String value) {
        // Spotify local tracks use: spotify:local:<artist>:<album>:<title>:<duration>
        // Each metadata field is URL-encoded (spaces become '+', colons become %3A).
        String rest = value.substring(LOCAL_PREFIX.length());
        String[] parts = rest.split(":", -1);
        String artist = "";
        String album = "";
        String title = "";
        String duration = "";
        if (parts.length >= 4) {
            artist = decode(parts[0]);
            album = decode(parts[1]);
            if (parts.length == 4) {
                title = decode(parts[2]);
                duration = decode(parts[3]);
            } else {
                // Be forgiving if an unencoded colon slipped into the title.
                StringBuilder rawTitle = new StringBuilder(parts[2]);
                for (int i = 3; i < parts.length - 1; i++) {
                    rawTitle.append(':').append(parts[i]);
                }
                title = decode(rawTitle.toString());
                duration = decode(parts[parts.length - 1]);
            }
        } else if (parts.length == 3) {
            artist = decode(parts[0]);
            title = decode(parts[1]);
            duration = decode(parts[2]);
        } else if (parts.length == 2) {
            artist = decode(parts[0]);
            title = decode(parts[1]);
        } else if (parts.length == 1) {
            title = decode(parts[0]);
        }
        artist = artist.trim();
        album = album.trim();
        title = title.trim();
        duration = duration.trim();

        LinkedHashSet<String> keys = new LinkedHashSet<>();
        keys.add(value);
        keys.add(LOCAL_PREFIX + artist + ":" + album + ":" + title + ":" + duration);
        if (!artist.isEmpty() && !title.isEmpty()) {
            keys.add(artist + " - " + title);
            keys.add(title + " - " + artist);
        }
        if (!title.isEmpty()) {
            keys.add(title);
        }
        if (!artist.isEmpty() && !album.isEmpty() && !title.isEmpty()) {
            keys.add(artist + " - " + album + " - " + title);
        }
        if (!album.isEmpty() && !title.isEmpty()) {
            keys.add(album + " - " + title);
        }

        LinkedHashSet<String> bases = new LinkedHashSet<>();
        addLocalBases(bases, artist, title);
        addLocalBases(bases, title);
        addLocalBases(bases, artist, album, title);
        addLocalBases(bases, album, title);
        return new Lookup(value, null, true, new ArrayList<>(keys), new ArrayList<>(bases));
    }

    private static void addLocalBases(LinkedHashSet<String> bases, String... parts) {
        boolean empty = false;
        for (String part : parts) {
            if (part == null || part.isEmpty()) {
                empty = true;
                break;
            }
        }
        if (empty) {
            return;
        }
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                joined.append(" - ");
            }
            joined.append(parts[i]);
        }
        String base = joined.toString().trim();
        if (base.isEmpty()) {
            return;
        }
        bases.add(base);
        String sanitized = sanitizeFilename(base);
        if (!sanitized.isEmpty() && !sanitized.equals(base)) {
            bases.add(sanitized);
        }
    }

    private static String sanitizeFilename(String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '/' || c == '\\' || c == ':'
                    || c == '*' || c == '?' || c == '"' || c == '<' || c == '>'
                    || c == '|') {
                out.append('_');
            } else {
                out.append(c);
            }
        }
        String result = out.toString().trim();
        while (result.endsWith(".")) {
            result = result.substring(0, result.length() - 1).trim();
        }
        return result;
    }

    private static String decode(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (Throwable ignored) {
            return value;
        }
    }

    private static File findLyricsFile(Lookup lookup) {
        File dir = lyricsDir;
        if (dir == null || !dir.isDirectory()) {
            return null;
        }

        // index.txt: "trackId = relative/file.lrc" or "Artist - Title = file.lrc"
        String indexed = lookupIndex(lookup);
        if (indexed != null) {
            File file = new File(dir, indexed);
            if (file.isFile()) {
                return file;
            }
        }

        for (String base : lookup.fileBases) {
            for (String extension : new String[]{".lrc", ".txt"}) {
                File direct = new File(dir, base + extension);
                if (direct.isFile()) {
                    return direct;
                }
            }
        }

        // <trackId>/lyrics.lrc or any first .lrc/.txt in <trackId>/
        if (lookup.trackId != null) {
            File trackDir = new File(dir, lookup.trackId);
            if (trackDir.isDirectory()) {
                File preferred = new File(trackDir, "lyrics.lrc");
                if (preferred.isFile()) {
                    return preferred;
                }
                File[] files = trackDir.listFiles();
                if (files != null) {
                    for (File file : files) {
                        if (file.isFile() && LRC_EXTENSION.matcher(file.getName()).matches()) {
                            return file;
                        }
                    }
                }
            }
        }

        // Case-insensitive fallback for files copied from case-insensitive file systems.
        File[] files = dir.listFiles();
        if (files != null) {
            Set<String> wanted = new HashSet<>();
            for (String base : lookup.fileBases) {
                wanted.add((base + ".lrc").toLowerCase(Locale.ROOT));
                wanted.add((base + ".txt").toLowerCase(Locale.ROOT));
            }
            if (!wanted.isEmpty()) {
                for (File file : files) {
                    if (file.isFile()
                            && wanted.contains(file.getName().toLowerCase(Locale.ROOT))) {
                        return file;
                    }
                }
            }
        }

        return null;
    }

    private static String lookupIndex(Lookup lookup) {
        File file = indexFile;
        if (file == null || !file.isFile()) {
            return null;
        }

        long lastModified = file.lastModified();
        long length = file.length();
        long stamp = (lastModified << 20) ^ length;
        if (stamp != indexStamp) {
            synchronized (CACHE_LOCK) {
                if (stamp != indexStamp) {
                    Map<String, String> parsed = readIndex(file);
                    Map<String, String> lower = new HashMap<>();
                    for (Map.Entry<String, String> entry : parsed.entrySet()) {
                        lower.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
                    }
                    indexLower = lower;
                    index = parsed;
                    indexStamp = stamp;
                }
            }
        }

        Map<String, String> exactMap = index;
        Map<String, String> lowerMap = indexLower;
        for (String key : lookup.indexKeys) {
            String value = exactMap.get(key);
            if (value == null) {
                value = lowerMap.get(key.toLowerCase(Locale.ROOT));
            }
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static Map<String, String> readIndex(File file) {
        Map<String, String> result = new LinkedHashMap<>();
        try {
            String text = readText(file);
            for (String raw : text.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                    continue;
                }
                int separator = line.indexOf('=');
                if (separator < 0) {
                    separator = line.indexOf('|');
                }
                if (separator < 0) {
                    continue;
                }
                String key = line.substring(0, separator).trim();
                String value = line.substring(separator + 1).trim();
                if (!key.isEmpty() && !value.isEmpty()) {
                    result.put(key, value);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not read " + file, t);
        }
        return result;
    }

    private static void writeReadme(File dir) {
        File readme = new File(dir, "README.txt");
        if (readme.exists()) {
            try {
                String existing = readText(readme);
                if (!existing.startsWith("Spotify custom lyrics")) {
                    return;
                }
            } catch (Throwable ignored) {
                return;
            }
        }
        String text = "Spotify custom lyrics\n"
                + "=====================\n\n"
                + "Put LRC files in this folder (Android/data/com.spotify.music/files/lyrics).\n\n"
                + "Spotify tracks:\n"
                + "  Name the file after the Spotify track ID:\n"
                + "    6rqhFgbbKwnb9MLmUQDhG6.lrc\n"
                + "  The ID is the part after /track/ in a Spotify share link.\n\n"
                + "Local files:\n"
                + "  Name the file after the local track's artist and title:\n"
                + "    Artist - Title.lrc\n"
                + "  or just the title:\n"
                + "    Title.lrc\n"
                + "  or Artist - Album - Title.lrc\n\n"
                + "Optional index.txt in this folder maps any ID or name to a file:\n"
                + "    6rqhFgbbKwnb9MLmUQDhG6 = Queen - Bohemian Rhapsody.lrc\n"
                + "    Artist - Title = my-local-lyrics.lrc\n"
                + "    spotify:local:Artist:Album:Title:240 = my-local-lyrics.lrc\n\n"
                + "Supported: line-synced LRC ([mm:ss.xx] text), enhanced LRC with word\n"
                + "timestamps (<mm:ss.xx>), [offset:+/-ms], UTF-8 and UTF-16.\n\n"
                + "Open the lyrics view in Spotify to reload a file. If Spotify keeps showing\n"
                + "cached lyrics, force-stop Spotify or play another track and come back.\n";
        try (FileOutputStream out = new FileOutputStream(readme)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "Could not write " + readme, t);
        }
    }

    // endregion

    // region Parsing

    private static Object getParsedModel(File file) throws Exception {
        long modified = file.lastModified();
        long length = file.length();
        String path = file.getAbsolutePath();

        synchronized (CACHE_LOCK) {
            ParsedFile cached = CACHE.get(path);
            if (cached != null && cached.modified == modified && cached.length == length) {
                return cached.model;
            }
        }

        Object model = buildModel(parse(file));
        synchronized (CACHE_LOCK) {
            CACHE.put(path, new ParsedFile(modified, length, model));
        }
        return model;
    }

    private static ParsedLyrics parse(File file) throws IOException {
        if (file.length() > MAX_FILE_SIZE) {
            throw new IOException("Lyrics file is larger than 4 MB: " + file);
        }
        String text = readText(file);
        List<LyricLine> lines = new ArrayList<>();
        List<String> unsynced = new ArrayList<>();
        long offset = 0L;
        String language = "";

        for (String raw : text.split("\\r?\\n", -1)) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }

            Matcher metadata = METADATA.matcher(trimmed);
            while (metadata.find()) {
                String key = metadata.group(1).toLowerCase(Locale.ROOT);
                String value = metadata.group(2).trim();
                if ("offset".equals(key)) {
                    try {
                        offset = Long.parseLong(value.replace("+", ""));
                    } catch (NumberFormatException ignored) {
                        // Ignore malformed offsets.
                    }
                } else if ("la".equals(key) || "language".equals(key)) {
                    language = value;
                }
                trimmed = trimmed.substring(metadata.end()).trim();
                metadata = METADATA.matcher(trimmed);
            }
            if (trimmed.isEmpty()) {
                continue;
            }

            List<Long> times = new ArrayList<>();
            Matcher timestamp = TIMESTAMP.matcher(trimmed);
            while (timestamp.find()) {
                times.add(timestampToMs(timestamp));
            }

            if (times.isEmpty()) {
                String plain = WORD_TIMESTAMP.matcher(trimmed).replaceAll("").trim();
                if (!plain.isEmpty() && !plain.startsWith("[")) {
                    unsynced.add(plain);
                }
                continue;
            }

            WordTiming wordTiming = parseWordTiming(trimmed, offset);
            String content;
            List<Word> words = null;
            if (wordTiming != null) {
                content = wordTiming.text;
                words = wordTiming.words;
            } else {
                content = TIMESTAMP.matcher(trimmed).replaceAll("");
                content = WORD_TIMESTAMP.matcher(content).replaceAll("").trim();
            }
            if (content.isEmpty()) {
                content = "♪";
                words = null;
            }

            for (Long time : times) {
                lines.add(new LyricLine(time + offset, content, words));
            }
        }

        if (lines.isEmpty() && !unsynced.isEmpty()) {
            for (String line : unsynced) {
                lines.add(new LyricLine(0L, line, null));
            }
            return new ParsedLyrics(lines, false, false, language);
        }

        lines.sort(Comparator.comparingLong(line -> line.startMs));
        boolean syllable = false;
        for (LyricLine line : lines) {
            if (line.words != null && line.words.size() > 1) {
                syllable = true;
                break;
            }
        }
        return new ParsedLyrics(lines, true, syllable, language);
    }

    private static WordTiming parseWordTiming(String line, long offset) {
        Matcher matcher = WORD_TIMESTAMP.matcher(line);
        List<Long> starts = new ArrayList<>();
        List<String> segments = new ArrayList<>();
        int lastEnd = -1;
        while (matcher.find()) {
            if (lastEnd >= 0) {
                segments.add(line.substring(lastEnd, matcher.start()));
            }
            starts.add(timestampToMs(matcher) + offset);
            lastEnd = matcher.end();
        }
        if (starts.isEmpty()) {
            return null;
        }
        segments.add(line.substring(lastEnd));

        // Strip whitespace at the outer edges so the syllable character counts line
        // up with the text that is displayed for the line.
        String first = segments.get(0);
        int firstStart = 0;
        while (firstStart < first.length() && Character.isWhitespace(first.charAt(firstStart))) {
            firstStart++;
        }
        segments.set(0, first.substring(firstStart));
        String last = segments.get(segments.size() - 1);
        int lastEndTrim = last.length();
        while (lastEndTrim > 0 && Character.isWhitespace(last.charAt(lastEndTrim - 1))) {
            lastEndTrim--;
        }
        segments.set(segments.size() - 1, last.substring(0, lastEndTrim));

        StringBuilder textBuilder = new StringBuilder();
        List<Word> words = new ArrayList<>();
        for (int i = 0; i < starts.size(); i++) {
            String segment = segments.get(i);
            if (segment.isEmpty()) {
                continue;
            }
            int chars = segment.codePointCount(0, segment.length());
            long start = starts.get(i);
            long end;
            if (i + 1 < starts.size()) {
                end = Math.max(start + 1L, starts.get(i + 1));
            } else {
                end = start + Math.max(250L, chars * 75L);
            }
            words.add(new Word(start, chars, end));
            textBuilder.append(segment);
        }
        if (words.isEmpty()) {
            return null;
        }
        String text = textBuilder.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        return new WordTiming(text, words);
    }

    private static long timestampToMs(Matcher matcher) {
        long minutes = Long.parseLong(matcher.group(1));
        long seconds = Long.parseLong(matcher.group(2));
        String fraction = matcher.groupCount() >= 3 ? matcher.group(3) : null;
        long millis = 0L;
        if (fraction != null && !fraction.isEmpty()) {
            if (fraction.length() == 1) {
                millis = Long.parseLong(fraction) * 100L;
            } else if (fraction.length() == 2) {
                millis = Long.parseLong(fraction) * 10L;
            } else {
                millis = Long.parseLong(fraction.substring(0, 3));
            }
        }
        return minutes * 60_000L + seconds * 1_000L + millis;
    }

    private static String readText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return readText(in);
        }
    }

    private static String readText(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            if (out.size() > MAX_FILE_SIZE) {
                throw new IOException("Lyrics file is too large");
            }
        }
        byte[] bytes = out.toByteArray();
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.indexOf('\uFFFD') >= 0) {
            text = new String(bytes, StandardCharsets.ISO_8859_1);
        }
        return text;
    }

    // endregion

    // region Spotify model construction

    private static Object buildModel(ParsedLyrics parsed) throws Exception {
        Class<?> lineClass = Class.forName("p.ksi0");
        Class<?> wordClass = Class.forName("p.msi0");
        Class<?> providerClass = Class.forName("p.lsi0");
        Class<?> vocalRemovalClass = Class.forName("p.osi0");
        Class<?> lyricsClass = Class.forName("p.psi0");
        Class<?> colorsClass = Class.forName("p.mti0");
        Class<?> deiClass = Class.forName("p.dei");

        Constructor<?> lineCtor = lineClass.getDeclaredConstructor(
                long.class, String.class, ArrayList.class);
        Constructor<?> wordCtor = wordClass.getDeclaredConstructor(
                int.class, int.class, int.class);
        Constructor<?> providerCtor = providerClass.getDeclaredConstructor(
                String.class, String.class, String.class);
        Constructor<?> vocalRemovalCtor = vocalRemovalClass.getDeclaredConstructor(boolean.class);
        Constructor<?> lyricsCtor = lyricsClass.getDeclaredConstructor(
                List.class, int.class, List.class, String.class, boolean.class,
                providerClass, vocalRemovalClass, int.class, List.class);
        Constructor<?> colorsCtor = colorsClass.getDeclaredConstructor(
                int.class, int.class, int.class, int.class, int.class, boolean.class);
        Constructor<?> deiCtor = deiClass.getDeclaredConstructor(lyricsClass, colorsClass);

        ArrayList<Object> lines = new ArrayList<>(parsed.lines.size());
        for (LyricLine line : parsed.lines) {
            ArrayList<Object> words = new ArrayList<>();
            if (line.words != null) {
                for (Word word : line.words) {
                    words.add(wordCtor.newInstance(word.startMs, word.chars, word.endMs));
                }
            }
            lines.add(lineCtor.newInstance(line.startMs, line.text, words));
        }

        Object provider = providerCtor.newInstance("local-lrc", "Local LRC", "Custom lyrics");
        Object vocalRemoval = vocalRemovalCtor.newInstance(false);
        Object lyrics = lyricsCtor.newInstance(
                lines,
                parsed.synced ? (parsed.syllable ? 3 : 2) : 1,
                Collections.emptyList(),
                parsed.language,
                false,
                provider,
                vocalRemoval,
                1,
                Collections.emptyList());

        // Spotify's fallback dark palette. The background is intentionally dark so the
        // default lyrics card stays readable in both themes.
        Object colors = colorsCtor.newInstance(
                0xFF353535, 0xFF565656, 0xFFFFFFFF, 0xFFCDCDCD, 0xFF1ED760, true);

        return deiCtor.newInstance(lyrics, colors);
    }

    private static Object singleJust(Object value) throws Exception {
        Class<?> singleClass = Class.forName("io.reactivex.rxjava3.core.Single");
        Method just = singleClass.getMethod("just", Object.class);
        return just.invoke(null, value);
    }

    // endregion

    // region Model classes

    private static final class Lookup {
        final String rawUri;
        final String trackId;
        final boolean local;
        final List<String> indexKeys;
        final List<String> fileBases;

        Lookup(String rawUri, String trackId, boolean local,
                List<String> indexKeys, List<String> fileBases) {
            this.rawUri = rawUri;
            this.trackId = trackId;
            this.local = local;
            this.indexKeys = indexKeys;
            this.fileBases = fileBases;
        }
    }

    private static final class ParsedFile {
        final long modified;
        final long length;
        final Object model;

        ParsedFile(long modified, long length, Object model) {
            this.modified = modified;
            this.length = length;
            this.model = model;
        }
    }

    private static final class ParsedLyrics {
        final List<LyricLine> lines;
        final boolean synced;
        final boolean syllable;
        final String language;

        ParsedLyrics(List<LyricLine> lines, boolean synced, boolean syllable, String language) {
            this.lines = lines;
            this.synced = synced;
            this.syllable = syllable;
            this.language = language;
        }
    }

    private static final class LyricLine {
        final long startMs;
        final String text;
        final List<Word> words;

        LyricLine(long startMs, String text, List<Word> words) {
            this.startMs = startMs;
            this.text = text;
            this.words = words;
        }
    }

    private static final class Word {
        final int startMs;
        final int chars;
        final int endMs;

        Word(long startMs, int chars, long endMs) {
            this.startMs = (int) startMs;
            this.chars = chars;
            this.endMs = (int) endMs;
        }
    }

    private static final class WordTiming {
        final String text;
        final List<Word> words;

        WordTiming(String text, List<Word> words) {
            this.text = text;
            this.words = words;
        }
    }

    // endregion
}
