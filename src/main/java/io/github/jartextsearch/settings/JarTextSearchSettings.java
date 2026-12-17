package io.github.jartextsearch.settings;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.util.xmlb.XmlSerializerUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

@State(
        name = "JarTextSearchSettings",
        storages = @Storage("jarTextSearchSettings.xml")
)
public class JarTextSearchSettings implements PersistentStateComponent<JarTextSearchSettings> {

    /**
     * Comma or newline separated package prefixes that should be ranked first in search results.
     * Kept empty by default so users can configure their own company/internal package prefixes.
     */
    public String priorityPackagePrefixes = "";

    public boolean searchResources = true;

    public boolean caseSensitive = false;

    public String resourceExtensions =
            ".xml,.properties,.yml,.yaml,.factories,.components,.parent,.json,.txt,.conf";

    public String excludeJarSuffixes = "-sources.jar,-javadoc.jar,-tests.jar";

    public int maxResults = 200;

    public static JarTextSearchSettings getInstance() {
        return ApplicationManager.getApplication().getService(JarTextSearchSettings.class);
    }

    @Override
    public @Nullable JarTextSearchSettings getState() {
        return this;
    }

    @Override
    public void loadState(@NotNull JarTextSearchSettings state) {
        XmlSerializerUtil.copyBean(state, this);
    }

    public List<String> getPriorityPrefixList() {
        return splitList(priorityPackagePrefixes);
    }

    public List<String> getResourceExtensionList() {
        return splitList(resourceExtensions);
    }

    public List<String> getExcludeJarSuffixList() {
        return splitList(excludeJarSuffixes);
    }

    private static List<String> splitList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split("[,;\\r\\n]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }
}
