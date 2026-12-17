package io.github.jartextsearch.index;

import java.util.Objects;

public final class JarSearchMatch {

    public final boolean isClass;
    public final String displayName;
    public final String packageOrDir;
    public final String className;
    public final String methodName;
    public final int lineNumber;
    public final String jarPath;
    public final String jarName;
    public final String entryPath;
    public final int weight;
    public final boolean isPriority;

    public JarSearchMatch(
            boolean isClass,
            String displayName,
            String packageOrDir,
            String className,
            String methodName,
            int lineNumber,
            String jarPath,
            String jarName,
            String entryPath,
            int weight,
            boolean isPriority
    ) {
        this.isClass = isClass;
        this.displayName = displayName;
        this.packageOrDir = packageOrDir;
        this.className = className;
        this.methodName = methodName;
        this.lineNumber = lineNumber;
        this.jarPath = jarPath;
        this.jarName = jarName;
        this.entryPath = entryPath;
        this.weight = weight;
        this.isPriority = isPriority;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof JarSearchMatch)) return false;
        JarSearchMatch that = (JarSearchMatch) o;
        return isClass == that.isClass
                && Objects.equals(jarPath, that.jarPath)
                && Objects.equals(entryPath, that.entryPath);
    }

    @Override
    public int hashCode() {
        return Objects.hash(isClass, jarPath, entryPath);
    }
}
