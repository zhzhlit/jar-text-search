package io.github.jartextsearch.index;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootEvent;
import com.intellij.openapi.roots.ModuleRootListener;
import com.intellij.openapi.roots.OrderEnumerator;
import com.intellij.openapi.vfs.JarFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import io.github.jartextsearch.settings.JarTextSearchSettings;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.InputStream;
import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Project-scoped in-memory index of constant pool strings and resource texts across dependency JARs.
 * Uses a bounded LRU + SoftReference cache, per-JAR single-flight locking, and ZipFile reuse
 * to prevent memory spikes and UI freezes on large multi-module projects.
 */
@Service(Service.Level.PROJECT)
public final class JarSearchIndexService implements Disposable {

    private static final int MAX_RESOURCE_BYTES = 512 * 1024;
    /**
     * Soft cap on total cached characters (~48M chars = ~48-96 MB depending on compact strings).
     * Combined with SoftReference so JVM GC can reclaim entries immediately under memory pressure.
     */
    private static final long MAX_CACHE_CHARS = 48L * 1024L * 1024L;
    private static final long JAR_LIST_TTL_MS = 30_000L;
    private static final int LOCK_STRIPES = 64;

    private final Project project;
    private final Object cacheLock = new Object();
    private final LinkedHashMap<String, CacheSlot> jarCache = new LinkedHashMap<>(64, 0.75f, true);
    private long totalCachedChars = 0L;

    private final ReentrantLock[] jarLocks = new ReentrantLock[LOCK_STRIPES];
    private volatile ProjectJarsSnapshot cachedProjectJars;

    public JarSearchIndexService(@NotNull Project project) {
        this.project = project;
        for (int i = 0; i < LOCK_STRIPES; i++) {
            jarLocks[i] = new ReentrantLock();
        }
        project.getMessageBus().connect(this).subscribe(ModuleRootListener.TOPIC, new ModuleRootListener() {
            @Override
            public void rootsChanged(@NotNull ModuleRootEvent event) {
                cachedProjectJars = null;
            }
        });
    }

    public static JarSearchIndexService getInstance(@NotNull Project project) {
        return project.getService(JarSearchIndexService.class);
    }

    public void clearCache() {
        cachedProjectJars = null;
        synchronized (cacheLock) {
            jarCache.clear();
            totalCachedChars = 0L;
        }
    }

    @Override
    public void dispose() {
        clearCache();
    }

    public void search(
            @NotNull String rawQuery,
            @NotNull ProgressIndicator indicator,
            @NotNull Consumer<JarSearchMatch> consumer
    ) {
        String trimmed = rawQuery.trim();
        if (trimmed.isEmpty()) {
            return;
        }

        List<String> keywords = Arrays.stream(trimmed.split("&&"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (keywords.isEmpty() || !hasSufficientKeyword(keywords)) {
            return;
        }

        JarTextSearchSettings settings = JarTextSearchSettings.getInstance();
        boolean caseSensitive = settings.caseSensitive;
        boolean searchResources = settings.searchResources;
        List<String> priorityPrefixes = settings.getPriorityPrefixList();
        List<String> resourceExts = settings.getResourceExtensionList();
        String resourceExtsKey = String.join(",", resourceExts);
        List<String> excludeSuffixes = settings.getExcludeJarSuffixList();
        int maxResults = Math.max(20, settings.maxResults);

        List<File> jarFiles = getProjectJars(excludeSuffixes);
        Set<String> seenClasses = new HashSet<>();
        int emitted = 0;

        for (File jarFile : jarFiles) {
            indicator.checkCanceled();
            if (emitted >= maxResults) {
                break;
            }

            CachedJar cached = getOrIndexJar(jarFile, resourceExts, resourceExtsKey, indicator);
            if (cached == null || cached.entries.isEmpty()) {
                continue;
            }

            ZipFile lazyZip = null;
            try {
                for (CachedEntry entry : cached.entries) {
                    indicator.checkCanceled();
                    if (emitted >= maxResults) {
                        break;
                    }
                    if (!entry.isClass && !searchResources) {
                        continue;
                    }
                    if (!matchesAll(entry.text, keywords, caseSensitive)) {
                        continue;
                    }

                    if (entry.isClass) {
                        if (!seenClasses.add(entry.className)) {
                            continue;
                        }
                        String methodName = "";
                        int lineNumber = 1;
                        if (lazyZip == null) {
                            lazyZip = openZipQuietly(jarFile);
                        }
                        byte[] rawBytes = (lazyZip != null) ? readEntryBytes(lazyZip, entry.entryPath) : null;
                        if (rawBytes != null) {
                            ClassBytecodeLocator.MethodLocation loc =
                                    ClassBytecodeLocator.findMethodAndLine(rawBytes, keywords.get(0), caseSensitive);
                            if (loc != null) {
                                methodName = loc.methodName;
                                lineNumber = loc.lineNumber;
                            }
                        }

                        boolean isPriority = matchesPriority(entry.className, priorityPrefixes);
                        int weight = isPriority ? 1000 : 500;
                        String simpleName = entry.className;
                        String pkg = "";
                        int lastDot = entry.className.lastIndexOf('.');
                        if (lastDot > 0) {
                            pkg = entry.className.substring(0, lastDot);
                            simpleName = entry.className.substring(lastDot + 1);
                        }

                        consumer.accept(new JarSearchMatch(
                                true,
                                simpleName,
                                pkg,
                                entry.className,
                                methodName,
                                lineNumber,
                                jarFile.getAbsolutePath(),
                                jarFile.getName(),
                                entry.entryPath,
                                weight,
                                isPriority
                        ));
                        emitted++;
                    } else {
                        int lineNumber = ClassBytecodeLocator.findResourceLine(entry.text, keywords.get(0), caseSensitive);
                        String dir = "";
                        String fileName = entry.entryPath;
                        int slash = entry.entryPath.lastIndexOf('/');
                        if (slash >= 0) {
                            dir = entry.entryPath.substring(0, slash);
                            fileName = entry.entryPath.substring(slash + 1);
                        }
                        consumer.accept(new JarSearchMatch(
                                false,
                                fileName,
                                dir,
                                "",
                                "",
                                lineNumber,
                                jarFile.getAbsolutePath(),
                                jarFile.getName(),
                                entry.entryPath,
                                300,
                                false
                        ));
                        emitted++;
                    }
                }
            } finally {
                closeQuietly(lazyZip);
            }
        }
    }

    /**
     * Require at least 3 characters for ASCII queries (to avoid flooding on 2-letter prefixes),
     * while allowing 2-character queries containing non-ASCII characters (e.g. Chinese terms).
     */
    static boolean hasSufficientKeyword(List<String> keywords) {
        for (String kw : keywords) {
            if (kw.length() >= 3) {
                return true;
            }
            if (kw.length() == 2 && containsNonAscii(kw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                return true;
            }
        }
        return false;
    }

    private List<File> getProjectJars(List<String> excludeSuffixes) {
        String excludeKey = String.join(",", excludeSuffixes);
        long now = System.currentTimeMillis();
        ProjectJarsSnapshot snap = cachedProjectJars;
        if (snap != null && snap.excludeKey.equals(excludeKey) && (now - snap.timestampMs) < JAR_LIST_TTL_MS) {
            return snap.jarFiles;
        }
        List<File> collected = collectProjectJars(excludeSuffixes);
        cachedProjectJars = new ProjectJarsSnapshot(excludeKey, now, collected);
        return collected;
    }

    private List<File> collectProjectJars(List<String> excludeSuffixes) {
        return ReadAction.compute(() -> {
            if (project.isDisposed()) {
                return List.of();
            }
            VirtualFile[] roots = OrderEnumerator.orderEntries(project)
                    .librariesOnly()
                    .classes()
                    .getRoots();
            LinkedHashMap<String, File> unique = new LinkedHashMap<>();
            for (VirtualFile root : roots) {
                VirtualFile local = JarFileSystem.getInstance().getLocalByEntry(root);
                if (local == null) {
                    continue;
                }
                String path = local.getPath();
                if (!path.endsWith(".jar")) {
                    continue;
                }
                String name = local.getName();
                boolean excluded = false;
                for (String suffix : excludeSuffixes) {
                    if (name.endsWith(suffix)) {
                        excluded = true;
                        break;
                    }
                }
                if (excluded) {
                    continue;
                }
                File f = new File(path);
                if (f.isFile()) {
                    unique.putIfAbsent(f.getAbsolutePath(), f);
                }
            }
            return List.copyOf(unique.values());
        });
    }

    private @Nullable CachedJar getFromCache(String key, long mtime, String resourceExtsKey) {
        synchronized (cacheLock) {
            CacheSlot slot = jarCache.get(key);
            if (slot == null) {
                return null;
            }
            CachedJar cached = slot.ref.get();
            if (cached == null) {
                jarCache.remove(key);
                totalCachedChars = Math.max(0L, totalCachedChars - slot.charSize);
                return null;
            }
            if (cached.lastModified == mtime && cached.resourceExtsKey.equals(resourceExtsKey)) {
                return cached;
            }
            return null;
        }
    }

    private void putInCache(String key, CachedJar built) {
        synchronized (cacheLock) {
            CacheSlot old = jarCache.remove(key);
            if (old != null) {
                totalCachedChars = Math.max(0L, totalCachedChars - old.charSize);
            }
            Iterator<Map.Entry<String, CacheSlot>> it = jarCache.entrySet().iterator();
            while (it.hasNext() && totalCachedChars + built.totalChars > MAX_CACHE_CHARS) {
                Map.Entry<String, CacheSlot> eldest = it.next();
                totalCachedChars = Math.max(0L, totalCachedChars - eldest.getValue().charSize);
                it.remove();
            }
            jarCache.put(key, new CacheSlot(new SoftReference<>(built), built.totalChars));
            totalCachedChars += built.totalChars;
        }
    }

    private @Nullable CachedJar getOrIndexJar(
            File jarFile,
            List<String> resourceExts,
            String resourceExtsKey,
            ProgressIndicator indicator
    ) {
        String key = jarFile.getAbsolutePath();
        long mtime = jarFile.lastModified();
        CachedJar existing = getFromCache(key, mtime, resourceExtsKey);
        if (existing != null) {
            return existing;
        }

        ReentrantLock lock = jarLocks[(key.hashCode() & 0x7FFFFFFF) % LOCK_STRIPES];
        boolean locked = false;
        try {
            while (!locked) {
                indicator.checkCanceled();
                try {
                    locked = lock.tryLock(50, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    indicator.checkCanceled();
                    return null;
                }
            }

            // Double-check after acquiring per-JAR lock
            existing = getFromCache(key, mtime, resourceExtsKey);
            if (existing != null) {
                return existing;
            }

            List<CachedEntry> entries = new ArrayList<>();
            int charCount = 0;
            try (ZipFile zip = new ZipFile(jarFile)) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    indicator.checkCanceled();
                    ZipEntry ze = en.nextElement();
                    if (ze.isDirectory()) {
                        continue;
                    }
                    String name = ze.getName();
                    if (name.endsWith(".class")) {
                        try (InputStream in = zip.getInputStream(ze)) {
                            byte[] bytes = in.readAllBytes();
                            String text = ClassBytecodeLocator.extractSearchableText(bytes);
                            if (!text.isEmpty()) {
                                String className = name.substring(0, name.length() - 6).replace('/', '.');
                                entries.add(new CachedEntry(true, className, name, text));
                                charCount += text.length() + className.length() + name.length();
                            }
                        }
                    } else if (isResourceEntry(name, resourceExts) && ze.getSize() <= MAX_RESOURCE_BYTES) {
                        try (InputStream in = zip.getInputStream(ze)) {
                            byte[] bytes = in.readAllBytes();
                            if (bytes.length <= MAX_RESOURCE_BYTES) {
                                String text = new String(bytes, StandardCharsets.UTF_8);
                                entries.add(new CachedEntry(false, "", name, text));
                                charCount += text.length() + name.length();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                return null;
            }

            CachedJar built = new CachedJar(mtime, resourceExtsKey, entries, charCount);
            putInCache(key, built);
            return built;
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    private static @Nullable ZipFile openZipQuietly(File jarFile) {
        try {
            return new ZipFile(jarFile);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void closeQuietly(@Nullable ZipFile zip) {
        if (zip != null) {
            try {
                zip.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static byte @Nullable [] readEntryBytes(ZipFile zip, String entryPath) {
        try {
            ZipEntry ze = zip.getEntry(entryPath);
            if (ze == null) {
                return null;
            }
            try (InputStream in = zip.getInputStream(ze)) {
                return in.readAllBytes();
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isResourceEntry(String entry, List<String> resourceExts) {
        if (entry.startsWith("META-INF/maven/")) {
            return false;
        }
        if (entry.startsWith("META-INF/services/")) {
            return true;
        }
        for (String ext : resourceExts) {
            if (entry.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAll(String text, List<String> keywords, boolean caseSensitive) {
        for (String k : keywords) {
            if (!ClassBytecodeLocator.containsText(text, k, caseSensitive)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesPriority(String className, List<String> priorityPrefixes) {
        if (priorityPrefixes.isEmpty()) {
            return false;
        }
        for (String prefix : priorityPrefixes) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static final class ProjectJarsSnapshot {
        final String excludeKey;
        final long timestampMs;
        final List<File> jarFiles;

        ProjectJarsSnapshot(String excludeKey, long timestampMs, List<File> jarFiles) {
            this.excludeKey = excludeKey;
            this.timestampMs = timestampMs;
            this.jarFiles = jarFiles;
        }
    }

    private static final class CacheSlot {
        final SoftReference<CachedJar> ref;
        final int charSize;

        CacheSlot(SoftReference<CachedJar> ref, int charSize) {
            this.ref = ref;
            this.charSize = charSize;
        }
    }

    private static final class CachedJar {
        final long lastModified;
        final String resourceExtsKey;
        final List<CachedEntry> entries;
        final int totalChars;

        CachedJar(long lastModified, String resourceExtsKey, List<CachedEntry> entries, int totalChars) {
            this.lastModified = lastModified;
            this.resourceExtsKey = resourceExtsKey;
            this.entries = entries;
            this.totalChars = totalChars;
        }
    }

    private static final class CachedEntry {
        final boolean isClass;
        final String className;
        final String entryPath;
        final String text;

        CachedEntry(boolean isClass, String className, String entryPath, String text) {
            this.isClass = isClass;
            this.className = className;
            this.entryPath = entryPath;
            this.text = text;
        }
    }
}
