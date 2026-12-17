package io.github.jartextsearch.index;

import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.OrderEnumerator;
import com.intellij.openapi.vfs.JarFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import io.github.jartextsearch.settings.JarTextSearchSettings;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Project-scoped in-memory index of constant pool strings and resource texts across dependency JARs.
 */
@Service(Service.Level.PROJECT)
public final class JarSearchIndexService {

    private static final int MAX_RESOURCE_BYTES = 512 * 1024;

    private final Project project;
    private final Map<String, CachedJar> jarCache = new ConcurrentHashMap<>();

    public JarSearchIndexService(@NotNull Project project) {
        this.project = project;
    }

    public static JarSearchIndexService getInstance(@NotNull Project project) {
        return project.getService(JarSearchIndexService.class);
    }

    public void clearCache() {
        jarCache.clear();
    }

    public void search(
            @NotNull String rawQuery,
            @NotNull ProgressIndicator indicator,
            @NotNull Consumer<JarSearchMatch> consumer
    ) {
        String trimmed = rawQuery.trim();
        if (trimmed.length() < 2) {
            return;
        }

        List<String> keywords = Arrays.stream(trimmed.split("&&"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (keywords.isEmpty()) {
            return;
        }

        JarTextSearchSettings settings = JarTextSearchSettings.getInstance();
        boolean caseSensitive = settings.caseSensitive;
        boolean searchResources = settings.searchResources;
        List<String> priorityPrefixes = settings.getPriorityPrefixList();
        List<String> resourceExts = settings.getResourceExtensionList();
        List<String> excludeSuffixes = settings.getExcludeJarSuffixList();
        int maxResults = Math.max(20, settings.maxResults);

        List<String> lowerKeywords = caseSensitive
                ? keywords
                : keywords.stream().map(k -> k.toLowerCase(Locale.ROOT)).toList();

        List<File> jarFiles = collectProjectJars(excludeSuffixes);
        Set<String> seenClasses = new HashSet<>();
        int emitted = 0;

        for (File jarFile : jarFiles) {
            indicator.checkCanceled();
            if (emitted >= maxResults) {
                break;
            }

            CachedJar cached = getOrIndexJar(jarFile, resourceExts, indicator);
            if (cached == null) {
                continue;
            }

            for (CachedEntry entry : cached.entries) {
                indicator.checkCanceled();
                if (emitted >= maxResults) {
                    break;
                }
                if (!entry.isClass && !searchResources) {
                    continue;
                }
                if (!matchesAll(entry, keywords, lowerKeywords, caseSensitive)) {
                    continue;
                }

                if (entry.isClass) {
                    if (!seenClasses.add(entry.className)) {
                        continue;
                    }
                    String methodName = "";
                    int lineNumber = 1;
                    byte[] rawBytes = readEntryBytes(jarFile, entry.entryPath);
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
        }
    }

    private List<File> collectProjectJars(List<String> excludeSuffixes) {
        return ReadAction.compute(() -> {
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
            return new ArrayList<>(unique.values());
        });
    }

    private CachedJar getOrIndexJar(File jarFile, List<String> resourceExts, ProgressIndicator indicator) {
        String key = jarFile.getAbsolutePath();
        long mtime = jarFile.lastModified();
        CachedJar existing = jarCache.get(key);
        if (existing != null && existing.lastModified == mtime) {
            return existing;
        }

        List<CachedEntry> entries = new ArrayList<>();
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
                        }
                    }
                } else if (isResourceEntry(name, resourceExts) && ze.getSize() <= MAX_RESOURCE_BYTES) {
                    try (InputStream in = zip.getInputStream(ze)) {
                        byte[] bytes = in.readAllBytes();
                        if (bytes.length <= MAX_RESOURCE_BYTES) {
                            String text = new String(bytes, StandardCharsets.UTF_8);
                            entries.add(new CachedEntry(false, "", name, text));
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            return null;
        }

        CachedJar built = new CachedJar(mtime, entries);
        jarCache.put(key, built);
        return built;
    }

    private static byte[] readEntryBytes(File jarFile, String entryPath) {
        try (ZipFile zip = new ZipFile(jarFile)) {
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

    private static boolean matchesAll(
            CachedEntry entry,
            List<String> keywords,
            List<String> lowerKeywords,
            boolean caseSensitive
    ) {
        String hay = caseSensitive ? entry.text : entry.lowerText;
        List<String> needles = caseSensitive ? keywords : lowerKeywords;
        for (String k : needles) {
            if (!hay.contains(k)) {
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

    private static final class CachedJar {
        final long lastModified;
        final List<CachedEntry> entries;

        CachedJar(long lastModified, List<CachedEntry> entries) {
            this.lastModified = lastModified;
            this.entries = entries;
        }
    }

    private static final class CachedEntry {
        final boolean isClass;
        final String className;
        final String entryPath;
        final String text;
        final String lowerText;

        CachedEntry(boolean isClass, String className, String entryPath, String text) {
            this.isClass = isClass;
            this.className = className;
            this.entryPath = entryPath;
            this.text = text;
            this.lowerText = text.toLowerCase(Locale.ROOT);
        }
    }
}
